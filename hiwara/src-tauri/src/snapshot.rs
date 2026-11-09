//! 从 GitHub 上发布的快照里取 iwara 边缘主机的地址。
//!
//! ## 这是什么 / 为什么需要
//!
//! 光靠设备自己查 DoT 有两个问题：
//!
//!   1. **慢**。每台没见过的花名主机都要现查一次（实测 0.2~1.3 秒），一次播放
//!      涉及 filesq + 好几台 CDN，叠加起来就是「点了播放要等好几秒」。而且是
//!      每台新设备、每次冷启动都要重来。
//!   2. **查不全**。`filesq.iwara.tv` 的 DoT 答案实测会给出已经下线的地址
//!      （`5.61.209.181` 现在 443 都不通），得靠同 /24 邻居探测补，能补到的
//!      有限。
//!
//! 所以这里再叠一层：一个 GitHub Actions 每小时在境外把 iwara 的 32 条视频扫
//! 一遍，抽出用到的花名主机、查好 A 记录、**逐台验活**，发布成一份 JSON。
//! App 启动时拉下来当「外置种子表」。
//!
//! 仓库：<https://github.com/H-60656/hiwara-endpoints>
//!
//! ## 为什么不用 GitHub API / 为什么有镜像
//!
//! 实测（国内线路）：`github.com` 直接超时，`raw.githubusercontent.com` 能通
//! （0.46s），但偶尔也会被干扰。所以按顺序试三个地址，任一成功就停：
//!
//!   1. `raw.githubusercontent.com` —— 通的时候最快
//!   2. `ghproxy.net` —— 实测 1.2s，可用
//!   3. `gh-proxy.com` —— 实测 1.2s，可用
//!
//! 三个都失败**不是错误**：DoT 那条主路径还在，种子表也还在。
//!
//! ## 数据怎么用
//!
//! 只把快照当作「解析结果的初始缓存」写进 `dns.rs` 的缓存。这样：
//!
//!   * 命中缓存的主机不再查 DoT（快）
//!   * 缓存 10 分钟过期后自动回落到 DoT（不会长期用陈旧地址）
//!   * 某台主机在快照里没有（新上的花名），照常走 DoT（不会漏）
//!
//! 换句话说：**快照是加速与兜底，不是唯一来源**。这条设计线很重要 —— 快照
//! 可能滞后一小时，也可能哪天 Actions 挂了。

use serde::Deserialize;
use std::net::IpAddr;

/// 三个镜像，按实测速度排序。
const MIRRORS: &[&str] = &[
    "https://raw.githubusercontent.com/H-60656/hiwara-endpoints/main/endpoints.json",
    "https://ghproxy.net/https://raw.githubusercontent.com/H-60656/hiwara-endpoints/main/endpoints.json",
    "https://gh-proxy.com/https://raw.githubusercontent.com/H-60656/hiwara-endpoints/main/endpoints.json",
];

/// 拉取超时。这是启动路径上的可选优化，不能拖慢启动。
const FETCH_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(6);

/// `endpoints.json` 的形状。
///
/// ```json
/// {
///   "schema": 1,
///   "generated_at": "2026-11-03T03:17:00Z",
///   "source": "https://github.com/H-60656/hiwara-endpoints",
///   "sampled_videos": 32,
///   "hosts": { "herta.iwara.tv": { "ips": ["151.115.90.4"], "seen": 3 } },
///   "api": { "api.iwara.tv": ["104.20.28.232", "172.66.170.170"] }
/// }
/// ```
#[derive(Debug, Deserialize)]
struct Snapshot {
    /// 版本号。认不出就不认，免得以后字段变了静默用错数据。
    schema: u32,
    #[serde(default)]
    hosts: std::collections::HashMap<String, HostEntry>,
    #[serde(default)]
    api: std::collections::HashMap<String, Vec<String>>,
}

#[derive(Debug, Deserialize)]
struct HostEntry {
    #[serde(default)]
    ips: Vec<String>,
}

/// 解析出的条目数（给日志用）。
pub struct Loaded {
    pub hosts: usize,
    pub api: usize,
    pub mirror: &'static str,
}

/// 拉快照并把结果灌进 DNS 缓存。
///
/// 返回 `Err` 只表示「这次没拿到」，调用方打一行日志就可以继续 —— 不影响
/// DoT 主路径。
///
/// 注意这里用的是**带 DNS 覆盖的客户端**（`crate::resolver::client_builder`）：
/// `raw.githubusercontent.com` 在国内线路也可能被污染，得靠同一套 DoT 解析
/// 才能连上。这也是为什么这个函数要放在 `resolver` 之后调用。
pub async fn load() -> Result<Loaded, String> {
    let mut last = String::from("没有可用的镜像");

    for mirror in MIRRORS {
        let result = try_mirror(mirror).await;
        match result {
            Ok(loaded) => return Ok(loaded),
            Err(e) => last = format!("{mirror} → {e}"),
        }
    }

    Err(last)
}

async fn try_mirror(mirror: &'static str) -> Result<Loaded, String> {
    let client = crate::resolver::client_builder()
        .timeout(FETCH_TIMEOUT)
        .connect_timeout(FETCH_TIMEOUT)
        .build()
        .map_err(|e| format!("建客户端失败：{e}"))?;

    let response = client
        .get(mirror)
        .header("User-Agent", "hiwara/0.3.7")
        .send()
        .await
        .map_err(|e| format!("请求失败：{e}"))?;

    if !response.status().is_success() {
        return Err(format!("HTTP {}", response.status().as_u16()));
    }

    let body = response.text().await.map_err(|e| format!("读响应失败：{e}"))?;
    let snapshot: Snapshot =
        serde_json::from_str(&body).map_err(|e| format!("JSON 解析失败：{e}"))?;

    if snapshot.schema != 1 {
        return Err(format!("不认识的 schema = {}", snapshot.schema));
    }

    let mut hosts = 0usize;
    for (host, entry) in &snapshot.hosts {
        let ips = parse_ips(&entry.ips);
        if ips.is_empty() {
            continue;
        }
        crate::dns::seed(host, &ips);
        hosts += 1;
    }

    let mut api = 0usize;
    for (host, raw) in &snapshot.api {
        let ips = parse_ips(raw);
        if ips.is_empty() {
            continue;
        }
        crate::dns::seed(host, &ips);
        api += 1;
    }

    if hosts == 0 && api == 0 {
        return Err("快照里没有任何可用条目".to_string());
    }

    Ok(Loaded {
        hosts,
        api,
        mirror,
    })
}

/// 把字符串列表转成 IP 列表，跳过解不出来的（快照是外部数据，不能假设干净）。
fn parse_ips(raw: &[String]) -> Vec<IpAddr> {
    raw.iter()
        .filter_map(|text| text.trim().parse::<IpAddr>().ok())
        .collect()
}
