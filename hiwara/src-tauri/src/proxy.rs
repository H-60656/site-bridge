//! 本地代理探测：如果这台设备上正跑着能用的代理，就让所有 iwara 请求走它。
//!
//! 为什么需要这一层：App 自带的 DNS 覆写与 TLS 栈只是**保底手段**，它们靠硬编码
//! 的种子 IP 兜住被污染的网络。但用户的机器上往往已经跑着 Clash / v2ray 之类，
//! 那种情况下走代理又稳又快，也没必要再用种子 IP 去猜。所以启动时先找一圈，
//! 找得到就切过去，找不到就保持原样（直连 + DNS 覆写）——找不到不是错误。
//!
//! 探测顺序按「可信度 -> 猜测」排：
//!   1. 环境变量 `ALL_PROXY` / `HTTPS_PROXY` / `HTTP_PROXY`（桌面端最常见，
//!      也是唯一「有人显式配置过」的来源，优先级最高）
//!   2. 本机常见代理端口（Clash 7890/7897/7891、v2ray 10808/10809、
//!      Clash 混合口 8889，以及几个发行版常用的 8080/2080/20171/33210/4780）
//!
//! 关键在于**不接受「端口能连上」作为判据**：很多软件的端口开着但没配节点，
//! 或者被别的程序占用。这里的判据是「经它转发后，`api.iwara.tv` 真的回 200」，
//! 也就是拿真实业务端点做健康检查，连不上就换下一个。
//!
//! TUN 模式（Clash 的虚拟网卡）不需要在这里命中：它接管了系统路由与 DNS，
//! 直连本来就会经过它，走的是 `dns` 模块那条路。所以「检测不到代理」并不代表
//! 没在用代理。

use std::sync::Mutex;
use std::time::Duration;

use once_cell::sync::Lazy;

/// 一个已被验证可用的代理。
#[derive(Clone, Debug)]
pub struct ProxySpec {
    /// 形如 `http://127.0.0.1:7890`。
    pub url: String,
    /// 从哪儿发现的，只用于日志与排查。
    pub source: String,
}

static ACTIVE: Lazy<Mutex<Option<ProxySpec>>> = Lazy::new(|| Mutex::new(None));

/// 健康检查用的真实端点。选 `/videos?limit=1` 是因为它同时考验了
/// DNS、TLS 握手、Cloudflare 放行和业务鉴权（匿名可访问），一个 200 就说明
/// 整条链路都通。
const PROBE_URL: &str = "https://api.iwara.tv/videos?limit=1";

const USER_AGENT: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) \
     AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

/// 桌面端常见代理端口。安卓上这些基本不会命中（手机上代理多半是 TUN 或
/// WiFi 里填的系统代理），但探测成本很低，留着不碍事。
const COMMON_PORTS: &[u16] = &[
    7890,  // Clash for Windows / Clash Verge 默认
    7897,  // Clash Verge Rev 默认
    7891,  // Clash 的 socks 口（若开了混合模式也会是 http）
    10808, // v2rayN / v2rayA 默认 http
    10809, // v2rayN 的 socks 口
    8889,  // Clash 的 mixed-port 常见备选
    8080,  // 通用
    2080,  // v2rayA 旧默认
    20171, // v2rayN 旧默认
    33210, // 某些机场客户端
    4780,  // 老式 http 代理
];

/// 当前生效的代理（没探测到就是 `None`，表示直连）。
pub fn current() -> Option<ProxySpec> {
    ACTIVE.lock().ok().and_then(|guard| guard.clone())
}

fn set(spec: Option<ProxySpec>) {
    if let Ok(mut guard) = ACTIVE.lock() {
        *guard = spec;
    }
}

/// 补全 scheme。`127.0.0.1:7890` 这种写法在环境变量里很常见。
fn normalize(value: &str) -> String {
    let trimmed = value.trim();
    if trimmed.contains("://") {
        trimmed.to_string()
    } else {
        format!("http://{}", trimmed)
    }
}

/// 候选清单，按可信度排序（先环境变量，再端口猜测）。
fn candidates() -> Vec<ProxySpec> {
    let mut out: Vec<ProxySpec> = Vec::new();

    // 1. 环境变量。大小写两种写法都收 —— Linux/macOS 习惯全大写，
    //    但不少客户端只设小写那份。
    for key in [
        "ALL_PROXY",
        "all_proxy",
        "HTTPS_PROXY",
        "https_proxy",
        "HTTP_PROXY",
        "http_proxy",
    ] {
        let Ok(raw) = std::env::var(key) else {
            continue;
        };
        if raw.trim().is_empty() {
            continue;
        }
        // socks 需要 wreq 的 socks feature，我们没开，跳过免得误导。
        if raw.trim().starts_with("socks") {
            continue;
        }
        let url = normalize(&raw);
        if out.iter().any(|item| item.url == url) {
            continue;
        }
        out.push(ProxySpec {
            url,
            source: format!("环境变量 {}", key),
        });
    }

    // 2. Android 的 WiFi 里填的代理。它的地址多半不是 127.0.0.1（比如电脑上
    //    跑的 Clash 共享给手机），所以必须单独读，端口扫描覆盖不到。
    if let Some(spec) = android_system_proxy() {
        if !out.iter().any(|item| item.url == spec.url) {
            out.push(spec);
        }
    }

    // 3. 本机常见端口。
    for port in COMMON_PORTS {
        let url = format!("http://127.0.0.1:{}", port);
        if out.iter().any(|item| item.url == url) {
            continue;
        }
        out.push(ProxySpec {
            url,
            source: format!("127.0.0.1:{}(常见端口)", port),
        });
    }

    out
}

/// 读 Android 的系统代理设置（设置 -> 网络 -> WiFi -> 修改网络 -> 高级 -> 代理）。
///
/// 走 `ConnectivityManager.getDefaultProxy()`，拿到的 `ProxyInfo` 里
/// `getHost()` / `getPort()` 就是用户在 WiFi 里填的那一对。安卓上这是**唯一**
/// 能让「电脑上的代理共享给手机用」生效的路径 —— 那种情况下地址是局域网 IP，
/// 127.0.0.1 的端口扫描永远扫不到。
///
/// 桌面端直接返回 `None`：那边的代理全靠环境变量，已经在 `candidates()` 里收过。
///
/// 注意 `getDefaultProxy()` 在部分 ROM 上会返回 `null` 或空 host（表示「未设置代理」），
/// 这两种情况都按「没探测到」处理，不报错。
#[cfg(target_os = "android")]
fn android_system_proxy() -> Option<ProxySpec> {
    use jni::objects::{JObject, JString, JValue};

    // ndk-context 由 tao 在启动 Activity 时初始化，这里只是取回来用。
    let ctx = ndk_context::android_context();
    let vm = unsafe { jni::JavaVM::from_raw(ctx.vm().cast()) }.ok()?;
    let mut env = vm.attach_current_thread().ok()?;

    // ndk_context 存的是 *mut c_void，里面本来就是 jobject，这里按 jobject 重新解释。
    let context = unsafe { JObject::from_raw(ctx.context() as jni::sys::jobject) };

    // Activity.getSystemService("connectivity") -> ConnectivityManager
    let service_name = env.new_string("connectivity").ok()?;
    let manager = env
        .call_method(
            &context,
            "getSystemService",
            "(Ljava/lang/String;)Ljava/lang/Object;",
            &[JValue::Object(&service_name)],
        )
        .ok()?
        .l()
        .ok()?;
    if manager.is_null() {
        return None;
    }

    // ConnectivityManager.getDefaultProxy() -> ProxyInfo | null
    let info = env
        .call_method(&manager, "getDefaultProxy", "()Landroid/net/ProxyInfo;", &[])
        .ok()?
        .l()
        .ok()?;
    if info.is_null() {
        return None;
    }

    // ProxyInfo.getHost() -> String | null
    let host_obj = env
        .call_method(&info, "getHost", "()Ljava/lang/String;", &[])
        .ok()?
        .l()
        .ok()?;
    if host_obj.is_null() {
        return None;
    }
    let jstr = JString::from(host_obj);
    let java_str = env.get_string(&jstr).ok()?;
    let host = java_str.to_str().ok()?.trim().to_string();
    if host.is_empty() {
        return None;
    }

    // ProxyInfo.getPort() -> int（未设置时是 0）
    let port = env
        .call_method(&info, "getPort", "()I", &[])
        .ok()?
        .i()
        .ok()?;
    if !(1..=65535).contains(&port) {
        return None;
    }

    let url = normalize(&format!("http://{host}:{port}"));
    Some(ProxySpec {
        url,
        source: format!("Android 系统代理 {host}:{port}"),
    })
}

#[cfg(not(target_os = "android"))]
fn android_system_proxy() -> Option<ProxySpec> {
    None
}

/// 经该代理打一次真实端点，200 才算可用。
async fn probe(spec: &ProxySpec) -> bool {
    let Ok(proxy) = wreq::Proxy::all(spec.url.as_str()) else {
        return false;
    };
    let Ok(client) = wreq::Client::builder()
        .proxy(proxy)
        .timeout(Duration::from_secs(8))
        .connect_timeout(Duration::from_secs(4))
        .build()
    else {
        return false;
    };

    match client
        .get(PROBE_URL)
        .header("User-Agent", USER_AGENT)
        .header("Referer", "https://www.iwara.tv/")
        .header("X-Site", "www.iwara.tv")
        .send()
        .await
    {
        Ok(response) => response.status().as_u16() == 200,
        Err(_) => false,
    }
}

/// 启动时调一次：找到就把全局状态设上，找不到就保持直连。
///
/// 返回最终生效的代理，方便日志里打一行说明。
pub async fn detect() -> Option<ProxySpec> {
    for spec in candidates() {
        if probe(&spec).await {
            eprintln!("[proxy] 使用代理 {}（来源：{}）", spec.url, spec.source);
            set(Some(spec.clone()));
            return Some(spec);
        }
    }

    eprintln!("[proxy] 没找到可用代理，保持直连");
    set(None);
    None
}

/// 给前端/排查用的简短描述。
pub fn describe() -> String {
    match current() {
        Some(spec) => format!("代理 {}（{}）", spec.url, spec.source),
        None => "直连（未探测到可用代理）".to_string(),
    }
}
