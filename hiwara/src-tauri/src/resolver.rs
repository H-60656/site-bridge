//! iwara 主机的 DNS 解析层 + 全 App 统一的客户端构造入口。
//!
//! ## 为什么不能直接用系统 DNS
//!
//! 本机（以及大量国内线路）对 `*.iwara.tv` 的 DNS 是**被污染**的。实测：
//!   * `files.iwara.tv` → `157.240.18.18`（Facebook 的地址）
//!   * `i.iwara.tv`     → `128.242.240.253`
//!   * `hime.iwara.tv`  → `45.77.186.255` / `199.59.149.207`（Twitter 段）
//!     这些地址连上去必然超时。
//!
//! ## 解析顺序（「尽量不硬编码」的落地）
//!
//! 1. **DoT**（`dns::resolve`，走 `1.1.1.1:853`）—— 唯一能拿到未污染答案的通道，
//!    本轮实测 20/20 成功。这是主路径。
//! 2. **同 /24 邻段探测**（`dns::neighbors`）—— DoT 的答案也可能指向一台已经下线
//!    的边缘（实测 `bailu` 的 DoT 给 `62.210.95.208`，真正活着的是同段的 `.211`）。
//!    所以把邻居一并塞进候选表，让上层逐个试。
//! 3. **内置种子表**（`SEED_*`）—— 只有前两步都空时才用，纯兜底。这张表是早期
//!    写死的，**覆盖不全且会过期**（其中 `5.61.209.181` 现在已经连 443 都不通），
//!    所以它排在最后，不再是主力。
//!
//! ## 为什么用 wreq（BoringSSL）而不是 reqwest（rustls）
//!
//! 先把一个**曾经写错、已实测推翻**的结论记在这里，免得后来人重走弯路：
//! 开发期一度观察到 `api.iwara.tv` 对本机所有客户端回 `os error 10054`
//! （TCP RST），并据此写成「Cloudflare 按 JA3/JA4 硬切断，只有 BoringSSL 能过」。
//! **这是错的。** 那批 RST 是高频探测把自己打成临时封禁所致：同一份代码
//! 静默一阵后重跑，wreq 连续 10 次全 200，100 秒 soak 24 次只有 1 次是
//! connect timeout（不是 RST）。所以 RST 不等于指纹判定，别拿它当结论。
//!
//! 真正稳定可复现的差别只有一条 —— **同一 URL、同一套请求头下的状态码**：
//!   * 不带 User-Agent → 403（Cloudflare 机器人规则，任何 TLS 栈都一样）
//!   * OpenSSL 默认 TLS1.2+1.3 → 403；同一客户端只开 TLS1.3 → 200
//!   * rustls（reqwest 默认 TLS1.2+1.3）→ 403
//!   * BoringSSL（wreq 默认）/ LibreSSL(curl) → 200
//!
//! 也就是说 Cloudflare 的 bot 评分**确实看 ClientHello 特征**（协议版本、
//! 扩展形状），但表现是「403 / 挑战页」，不是断连接。rustls 当前拿不到 200，
//! 而 wreq 的默认握手稳定拿得到 —— 这是保留 wreq 的唯一理由，属于工程选择，
//! 不是「非 BoringSSL 不可」的原理性结论。哪天 rustls 能过了，换回去也行。

use std::net::{IpAddr, SocketAddr};
use wreq::dns::{Addrs, Name, Resolve, Resolving};

/// Cloudflare 边缘的**兜底**种子（`api` / `www` 在这后面）。
/// 正常情况下 DoT 会给出真实地址，这两个只在前两步都失败时才用上。
const SEED_CLOUDFLARE_IPS: &[&str] = &["104.20.28.232", "172.66.170.170"];

/// 裸 IP 的**兜底**种子。早期写死的 7 个地址，覆盖不全且会过期
/// （`5.61.209.181` 现已不通），保留它只是为了让 DoT 完全不可用时还有一手。
const SEED_CDN_IPS: &[&str] = &[
    "5.61.209.181",
    "151.115.89.180",
    "151.115.90.3",
    "151.115.97.14",
    "62.210.95.208",
    "51.158.63.130",
    "62.210.173.43",
];

/// 邻段探测的半径。`4` = 每个地址最多再看同段上下各 4 个，即 9 个候选。
/// 实测这个范围足够覆盖「DoT 给的边缘刚好下线」的情况，又不至于把候选表撑爆。
const NEIGHBOR_SPAN: u8 = 4;

fn parse_ips(list: &[&str]) -> Vec<IpAddr> {
    list.iter().filter_map(|s| s.parse().ok()).collect()
}

/// 该主机名是否归我们接管。
fn is_iwara_host(host: &str) -> bool {
    host == "iwara.tv"
        || host == "iwara.ai"
        || host.ends_with(".iwara.tv")
        || host.ends_with(".iwara.ai")
}

/// 哪些主机在 Cloudflare 后面（其余都是裸边缘上的内容主机）。
fn is_cloudflare_host(host: &str) -> bool {
    matches!(
        host,
        "api.iwara.tv" | "www.iwara.tv" | "iwara.tv" | "api.iwara.ai" | "www.iwara.ai" | "iwara.ai"
    )
}

/// 兜底种子表（首选池在前、另一个池垫后）。
fn seed_candidates(host: &str) -> Vec<IpAddr> {
    let (first, second) = if is_cloudflare_host(host) {
        (SEED_CLOUDFLARE_IPS, SEED_CDN_IPS)
    } else {
        (SEED_CDN_IPS, SEED_CLOUDFLARE_IPS)
    };
    let mut ips = parse_ips(first);
    ips.extend(parse_ips(second));
    ips
}

/// 给一个 iwara 主机名挑候选 IP，按可信度排序：
/// DoT 真实地址 → 它们的同段邻居 → 内置种子表。
///
/// 这是**异步**的（要发 DoT 查询）。`stream_proxy` 会 await 它拿到完整候选表再
/// 并发试；`IwaraResolver` 也在自己的 future 里调用它。
pub async fn candidates_for(host: &str) -> Vec<IpAddr> {
    let host = host.to_ascii_lowercase();
    if !is_iwara_host(&host) {
        return Vec::new();
    }

    let mut out: Vec<IpAddr> = Vec::new();

    // 1. DoT 查到的真实地址。
    match crate::dns::resolve(&host).await {
        Ok(ips) => {
            for ip in ips {
                if !out.contains(&ip) {
                    out.push(ip);
                }
            }
        }
        Err(reason) => {
            eprintln!("[dns] {host} 的 DoT 查询失败：{reason}，改用兜底");
        }
    }

    // 2. 同 /24 邻居（只对 DoT 拿到的地址展开，不对种子表展开 —— 种子里那些
    //    地址本来就是历史残留，再展开邻居只是浪费时间）。
    let resolved = out.clone();
    for ip in resolved {
        for neighbor in crate::dns::neighbors(ip, NEIGHBOR_SPAN) {
            if !out.contains(&neighbor) {
                out.push(neighbor);
            }
        }
    }

    // 3. 内置种子表兜底。
    for ip in seed_candidates(&host) {
        if !out.contains(&ip) {
            out.push(ip);
        }
    }

    out
}

/// 自定义解析器：iwara 主机走 DoT（+ 邻居 + 种子），其余主机走系统 DNS。
pub struct IwaraResolver;

impl Resolve for IwaraResolver {
    fn resolve(&self, name: Name) -> Resolving {
        let host = name.as_str().to_ascii_lowercase();

        if !is_iwara_host(&host) {
            return system_lookup(host);
        }

        Box::pin(async move {
            let ips = candidates_for(&host).await;
            if ips.is_empty() {
                return Err(Box::new(std::io::Error::new(
                    std::io::ErrorKind::NotFound,
                    "没有可用的解析结果",
                )) as Box<dyn std::error::Error + Send + Sync>);
            }
            // 直接返回惰性迭代器，省掉一次中间 Vec 的分配与拷贝。
            Ok(Box::new(ips.into_iter().map(|ip| SocketAddr::new(ip, 443))) as Addrs)
        })
    }
}

/// 系统 DNS 查询（同步部分，丢进阻塞线程池）。
async fn system_lookup_sync(host: String) -> Result<Vec<SocketAddr>, std::io::Error> {
    tokio::task::spawn_blocking(move || {
        use std::net::ToSocketAddrs;
        (host.as_str(), 443u16)
            .to_socket_addrs()
            .map(|iter| iter.collect::<Vec<SocketAddr>>())
    })
    .await
    .map_err(|e| std::io::Error::other(e.to_string()))?
}

/// 纯系统 DNS 的解析路径（非 iwara 主机用）。
fn system_lookup(host: String) -> Resolving {
    Box::pin(async move {
        let addrs = system_lookup_sync(host)
            .await
            .map_err(|e| Box::new(e) as Box<dyn std::error::Error + Send + Sync>)?;
        Ok(Box::new(addrs.into_iter()) as Addrs)
    })
}

/// 本机回环地址一律不进代理。
///
/// 视频转发服务跑在 `127.0.0.1:<port>`，内置下载是去**它**要字节的。如果这时把
/// 代理挂在客户端上，wreq 会真的去 `CONNECT 127.0.0.1:18766` —— wreq 的
/// `Matcher::intercept` 里没有任何「loopback 自动直连」的特殊分支（见
/// `wreq-0.16.3/src/proxy/matcher.rs` 的 `intercept` / `NoProxy::contains`），
/// 于是请求被塞进代理隧道，下载 100% 失败。这里显式把它们排除掉。
const LOCAL_NO_PROXY: &str = "127.0.0.1,localhost,::1";

/// 给代理挂一个「回环直连」白名单。
fn with_local_bypass(proxy: wreq::Proxy) -> wreq::Proxy {
    proxy.no_proxy(wreq::NoProxy::from_string(LOCAL_NO_PROXY))
}

/// 全 App 统一的客户端构造入口 —— 这样代理、DNS 覆盖与选定的 TLS 栈不会漏掉任何一处。
///
/// 若探测到可用代理，就**只挂代理不覆盖 DNS**：请求是经 `CONNECT` 隧道出去的，
/// 域名交给代理去解析，本机再自作主张钉 IP 反而会把隧道指到错的地方。
///
/// 换成 wreq 的原因见模块文档：同一套请求头下 rustls 拿不到 200（403 / 挑战页），
/// BoringSSL 系（wreq / curl）能过。这里不显式设置 emulate —— 实测 wreq 的默认
/// 握手就已经稳定 200，多配反而可能把能过的握手改坏。
pub fn client_builder() -> wreq::ClientBuilder {
    let base = wreq::Client::builder();

    if let Some(spec) = crate::proxy::current() {
        if let Ok(proxy) = wreq::Proxy::all(spec.url.as_str()) {
            return base.proxy(with_local_bypass(proxy));
        }
    }

    base.dns_resolver(std::sync::Arc::new(IwaraResolver))
}

/// 针对具体 URL 的客户端构造：目标是本机回环时，代理和 DNS 覆盖**都不该生效**。
///
/// 本地转发服务本身就是这套网络逻辑的一部分（`stream_proxy` 内部另有自己的客户端
/// 去连 CDN），从这里再绕一圈代理毫无意义，而且会如上所述直接失败。
pub fn client_builder_for(url: &str) -> wreq::ClientBuilder {
    if is_local_url(url) {
        return wreq::Client::builder();
    }
    client_builder()
}

/// 粗判一个 URL 是否指向本机回环（不引入 url 解析失败的处理复杂度，够用即可）。
pub fn is_local_url(url: &str) -> bool {
    let lower = url.to_ascii_lowercase();
    let Some(rest) = lower.split("://").nth(1) else {
        return false;
    };
    // 去掉 userinfo 与路径，只留 authority。
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    let host = authority.rsplit('@').next().unwrap_or(authority);
    let host = if let Some(stripped) = host.strip_prefix('[') {
        // IPv6 字面量形如 [::1]:18766
        stripped.split(']').next().unwrap_or(stripped)
    } else {
        host.split(':').next().unwrap_or(host)
    };
    matches!(host, "127.0.0.1" | "localhost" | "::1" | "0.0.0.0")
}

/// 把一个主机名临时钉到指定 IP 的客户端构造入口（流代理逐个 IP 重试时用）。
///
/// 有代理时不钉 IP —— 让代理自己解析，逐 IP 遍历只在直连时有意义。
///
/// 注意 `resolve` 要求域名是 `'static`，传 `&str` 会报 E0521，所以这里收
/// `String` 再交给它。
pub fn client_builder_pinned(host: &str, ip: IpAddr) -> wreq::ClientBuilder {
    let base = wreq::Client::builder();

    if let Some(spec) = crate::proxy::current() {
        if let Ok(proxy) = wreq::Proxy::all(spec.url.as_str()) {
            return base.proxy(with_local_bypass(proxy));
        }
    }

    base.resolve(host.to_string(), SocketAddr::new(ip, 443))
}

/// 一条便于日志阅读的解析摘要（启动时打一行，看当前走的是哪条路）。
pub async fn describe_resolution(host: &str) -> String {
    match crate::dns::resolve(host).await {
        Ok(ips) => {
            let list: Vec<String> = ips.iter().map(|ip| ip.to_string()).collect();
            format!("{host} → DoT 解析成功：[{}]", list.join(", "))
        }
        Err(reason) => format!("{host} → DoT 不可用（{reason}），将使用兜底种子"),
    }
}
