//! 127.0.0.1 上的极简视频转发服务。
//!
//! 为什么单单视频要本地服务：其他所有请求（列表、详情、图片）都走
//! `invoke(...)` → Rust reqwest，那里能套上 `resolver.rs` 的 DNS 覆盖。
//! 但 `<video src="...">` 是 **WebView 原生播放器**去取的，完全绕开 Rust ——
//! 它用的是系统 DNS，而系统 DNS 把 `*.iwara.tv` 污染到了 Facebook / Twitter 段，
//! 播放必然失败。所以这里在本地起一个只会转发视频字节的小服务，让 `<video>`
//! 指向 `http://127.0.0.1:PORT/stream?url=...`，实际取流由 Rust 完成。
//!
//! 手写 HTTP 而不是引 axum/hyper：依赖已经够多了，而这里只要处理一种请求
//! （GET /stream?url=...，带 Range）。整个实现百来行，比多拖两个框架轻。
//!
//! 请求量很小：一次播放只有几个请求（首帧 + 每次 seek 一个 Range）。

use once_cell::sync::Lazy;
use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};

/// 实际监听到的端口。前端通过 `local_proxy_port` 命令取它。
static PROXY_PORT: OnceLock<u16> = OnceLock::new();

/// 允许通过 `/local?path=` 读出去的根目录。**可以有多条**：用户可能把视频和
/// 插画放在两个完全不同的地方（`video_save_path` / `image_save_path` 是两项设置）。
///
/// 这两个值只存在于前端 SQLite 的 `setup` 表里，Rust 侧看不到，所以由前端在启动
/// 时与设置变更时通过 `set_local_roots` 命令下发。存放的是**规范化之后的绝对路径**。
static LOCAL_ROOTS: Lazy<Mutex<Vec<PathBuf>>> = Lazy::new(|| Mutex::new(Vec::new()));

/// 允许回显 CORS 的来源。
///
/// 以前这里是 `Access-Control-Allow-Origin: *`：等于告诉浏览器里任何一个网页
/// 「你可以随便读这个 127.0.0.1 端口上的内容」。虽然本机端口本身还要求视频/图片
/// 扩展名，但没有必要把门开成这样 —— 这个端口只服务自己这一个 WebView，
/// 以及桌面开发时的 vite dev server。
const CORS_ORIGINS: &[&str] = &[
    "https://tauri.localhost",
    "http://tauri.localhost",
    "tauri://localhost",
    "http://localhost:1420",
    "http://127.0.0.1:1420",
];

/// 前端下发白名单根目录。
///
/// 传空数组就是清空白名单（回到「只校验扩展名」的降级态）。不存在的目录会被丢掉
/// —— 用户换了目录但还没建出来时，留着它只会让每次请求都 canonicalize 失败。
#[tauri::command]
pub fn set_local_roots(roots: Vec<String>) {
    let mut normalized: Vec<PathBuf> = Vec::with_capacity(roots.len());
    for root in roots {
        let text = root.trim();
        if text.is_empty() {
            continue;
        }
        let candidate = PathBuf::from(text);
        match std::fs::canonicalize(&candidate) {
            Ok(real) => {
                if real.is_dir() && !normalized.contains(&real) {
                    normalized.push(real);
                } else if !real.is_dir() {
                    eprintln!("[local] 忽略非目录的根：{}", candidate.display());
                }
            }
            // 目录还不存在（用户刚填了路径没建）—— 只记一行，不阻塞。
            Err(e) => eprintln!("[local] 忽略无法解析的根 {}：{e}", candidate.display()),
        }
    }

    let count = normalized.len();
    for root in &normalized {
        eprintln!("[local] 放行根目录：{}", root.display());
    }
    *crate::lock_util::lock(&LOCAL_ROOTS) = normalized;
    eprintln!("[local] 本地文件白名单已更新，共 {count} 个根");
}

/// 单次连接的超时。原来是 15 秒 —— 那时候是串行试，一个死地址就要等 15 秒；
/// 现在改成并发赛跑，每个候选可以用更短的预算，死了就换别人上，不用干等。
const CONNECT_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(6);

/// 相邻候选发起请求的错开间隔。
///
/// 不是「全都不管不顾一起打」：绝大多数情况下第一个候选就是对的，立刻就能出字节；
/// 只有它半天没反应时才让第二、第三个上。实测 250ms 足够让真命中的那个先赢。
const HEDGE_DELAY: std::time::Duration = std::time::Duration::from_millis(250);

/// 最多同时排几个候选。候选表里通常有 DoT 结果 + 同段邻居 + 兜底种子，
/// 全排上会打出几十个连接，既浪费也容易触发对端限流。
const MAX_CANDIDATES: usize = 8;

const UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 \
                  (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

/// 从请求头 `Origin` 里挑出我们愿意回显的那个来源。
///
/// 命中就回显这一条，不命中就一条 CORS 头都不发（**不回 `*`**）。`<video>` 吃同源
/// 或跨源媒体本来就不需要 CORS 头，所以收紧不会影响播放；真要读响应体的脚本
/// （比如离线封面图走 `fetch`）才是受益者，而那些脚本只可能来自自家前端。
fn allowed_origin(origin: Option<&str>) -> Option<&'static str> {
    let value = origin?.trim();
    CORS_ORIGINS
        .iter()
        .find(|candidate| candidate.eq_ignore_ascii_case(value))
        .copied()
}

pub fn port() -> u16 {
    PROXY_PORT.get().copied().unwrap_or(0)
}

/// 启动本地转发服务，返回端口。
///
/// 端口从 18766 起顺序试，撞上了就换下一个（理论上遇不到，但要能自愈）。
pub async fn start() -> Result<u16, String> {
    let mut last_err = String::from("没有可用端口");
    for candidate in 18766u16..18786u16 {
        match TcpListener::bind(("127.0.0.1", candidate)).await {
            Ok(listener) => {
                let _ = PROXY_PORT.set(candidate);
                tokio::spawn(async move {
                    // 监听器本身出问题时没必要忙等，`while let` 在 accept 报错时
                    // 直接退出循环。
                    while let Ok((stream, _)) = listener.accept().await {
                        tokio::spawn(async move {
                            let _ = handle(stream).await;
                        });
                    }
                });
                return Ok(candidate);
            }
            Err(exc) => last_err = format!("绑定 127.0.0.1:{} 失败: {}", candidate, exc),
        }
    }
    Err(last_err)
}

/// 合法目标主机：只放行 iwara 的域名，避免这个本地端口变成任意 URL 的开放代理。
fn is_allowed(host: &str) -> bool {
    host == "iwara.tv"
        || host == "iwara.ai"
        || host.ends_with(".iwara.tv")
        || host.ends_with(".iwara.ai")
}

/// 极简百分号解码（`url` 查询参数里的 target 是 encodeURIComponent 过的）。
fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out: Vec<u8> = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'%' if i + 2 < bytes.len() => {
                let hex = std::str::from_utf8(&bytes[i + 1..i + 3]).unwrap_or("");
                match u8::from_str_radix(hex, 16) {
                    Ok(value) => {
                        out.push(value);
                        i += 3;
                    }
                    Err(_) => {
                        out.push(bytes[i]);
                        i += 1;
                    }
                }
            }
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            other => {
                out.push(other);
                i += 1;
            }
        }
    }
    String::from_utf8_lossy(&out).to_string()
}

/// 从查询串里取一个参数（值已解码）。
fn query_param(query: &str, key: &str) -> Option<String> {
    for pair in query.split('&') {
        if pair.is_empty() {
            continue;
        }
        let (name, value) = match pair.split_once('=') {
            Some((n, v)) => (n, v),
            None => (pair, ""),
        };
        if name == key {
            return Some(percent_decode(value));
        }
    }
    None
}

async fn handle(mut stream: TcpStream) -> std::io::Result<()> {
    // 读请求头。8 KB 足够 —— 只有请求行和几个头部。
    let mut buf = Vec::with_capacity(2048);
    let mut chunk = [0u8; 1024];
    loop {
        let n = stream.read(&mut chunk).await?;
        if n == 0 {
            return Ok(());
        }
        buf.extend_from_slice(&chunk[..n]);
        if buf.windows(4).any(|w| w == b"\r\n\r\n") || buf.len() > 8192 {
            break;
        }
    }

    let text = String::from_utf8_lossy(&buf);
    let mut lines = text.split("\r\n");
    let request_line = lines.next().unwrap_or("");

    let mut parts = request_line.split_whitespace();
    let _method = parts.next().unwrap_or("GET");
    let target = parts.next().unwrap_or("/");

    // Range 必须透传，否则拖进度条会退化成从头整段下载。
    // Origin 一并记下来：CORS 只对命中白名单的来源回显，不再一律 `*`。
    let mut range_header: Option<String> = None;
    let mut origin_header: Option<String> = None;
    for line in lines {
        if line.is_empty() {
            break;
        }
        if let Some((name, value)) = line.split_once(':') {
            if name.eq_ignore_ascii_case("range") {
                range_header = Some(value.trim().to_string());
            } else if name.eq_ignore_ascii_case("origin") {
                origin_header = Some(value.trim().to_string());
            }
        }
    }
    let cors_origin = allowed_origin(origin_header.as_deref());

    let (path, query) = match target.split_once('?') {
        Some((p, q)) => (p, q),
        None => (target, ""),
    };

    // 探活端点：前端启动时可以确认服务起来了。
    if path == "/health" {
        return write_simple(&mut stream, 200, "text/plain", b"ok").await;
    }

    // 本地文件端点：播放已缓存好的视频时用它，完全不出网。
    //
    // 为什么不让 `<video>` 直接吃 `file:///...`：Android 的 WebView 对 `file://`
    // 限制很多（跨源、被 `allowFileAccess` 挡住、`asset://localhost` 又不认外部
    // 路径），而且没法透传 Range。走这个端点跟在线播放是同一条代码路径，
    // 拖动进度条、断点续播的行为完全一致。
    if path == "/local" {
        return serve_local(&mut stream, query, range_header.as_deref(), cors_origin).await;
    }

    if path != "/stream" {
        return write_simple(&mut stream, 404, "text/plain", b"not found").await;
    }

    let url = match query_param(query, "url") {
        Some(u) => u,
        None => return write_simple(&mut stream, 400, "text/plain", b"missing url").await,
    };
    let site = query_param(query, "site").unwrap_or_else(|| "www.iwara.tv".to_string());

    let parsed = match url::Url::parse(&url) {
        Ok(u) => u,
        Err(_) => return write_simple(&mut stream, 400, "text/plain", b"bad url").await,
    };
    let host = parsed.host_str().unwrap_or("").to_string();
    if !is_allowed(&host) {
        return write_simple(&mut stream, 400, "text/plain", b"host not allowed").await;
    }

    // 逐个候选 IP 试 —— 但改成**并发赛跑**，不是串行等。
    //
    // 为什么不能只交给 DNS 覆盖就够了：不同花名 CDN 主机只认特定边缘 IP，
    // 钉错了上游会回 **454**（带 Range 也一样），而 454 在 HTTP 语义里是
    // 「正常响应」，连接层没失败，客户端不会自己换地址。实测
    // `5.61.209.181` 对 `jade.iwara.tv` 一律 454，换 `151.115.89.180` 立刻 206。
    // 所以这里自己遍历一遍，拿到第一个真正能出字节的就用。
    //
    // 为什么不再串行：候选里有「DoT 结果 + 同段邻居 + 兜底种子」，一旦命中的那个
    // 排在后面、前面的又都是死地址，串行会一个接一个等超时（原实现 7 个候选 ×
    // 15 秒 ≈ 105 秒），用户看到的就是「点了播放一直转圈最后失败」。现在按
    // HEDGE_DELAY 错开发起、谁先出字节谁赢，其余立刻取消；总体上限由
    // CONNECT_TIMEOUT 兜住。
    let candidates = crate::resolver::candidates_for(&host).await;
    let tries: Vec<Option<std::net::IpAddr>> = if candidates.is_empty() {
        vec![None] // 非 iwara 主机（理论上进不来，兜底）
    } else {
        candidates.into_iter().take(MAX_CANDIDATES).map(Some).collect()
    };

    let (response, upstream_headers, status) =
        match race_candidates(&host, &parsed, &site, range_header.clone(), tries).await {
            Ok(found) => found,
            Err((code, note)) => {
                // 全试完了还不行 —— 把最后一次的状态码如实回给播放器，便于排查。
                let msg = format!("所有候选边缘都失败了（{}）", note);
                return write_simple(&mut stream, code, "text/plain", msg.as_bytes()).await;
            }
        };

    let status = match wreq::StatusCode::from_u16(status) {
        Ok(s) => s,
        Err(_) => response.status(),
    };


    // 组装响应头。只转发播放器需要的几个，其余（缓存/安全类）丢掉。
    let mut head = format!("HTTP/1.1 {} {}\r\n", status.as_u16(), status.canonical_reason().unwrap_or("OK"));

    let relay = [
        "content-type",
        "content-length",
        "content-range",
        "accept-ranges",
        "etag",
        "last-modified",
    ];
    for name in relay {
        if let Some(value) = upstream_headers.get(name) {
            if let Ok(v) = value.to_str() {
                head.push_str(&format!("{}: {}\r\n", name, v));
            }
        }
    }

    // 没有长度时靠关连接来界定边界（CDN 一般都给 content-length，这是兜底）。
    if !upstream_headers.contains_key("content-length") {
        head.push_str("Connection: close\r\n");
    }
    // CORS 只对自家来源回显，其余一律不发（播放器取媒体不需要它）。
    if let Some(origin) = cors_origin {
        head.push_str(&format!("Access-Control-Allow-Origin: {origin}\r\n"));
        head.push_str("Vary: Origin\r\n");
    }
    head.push_str("\r\n");

    stream.write_all(head.as_bytes()).await?;

    // 流式转发，边收边发。
    //
    // 这里刻意**不**把上游的错误吞掉：以前是 `Err(_) => break`，静默收工，
    // 于是「声明了 Content-Length 却只发了几百字节就关连接」变成了一种常态。
    // 下载侧读到干净的 EOF，以为下完了 —— 用户看到的就是「几百 B 却显示完成」。
    // 现在至少把真实原因打出来，并且把已发送字节数与声明长度对上账。
    use futures_util::StreamExt;
    let declared: Option<u64> = upstream_headers
        .get("content-length")
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.parse().ok());
    let mut sent: u64 = 0;
    let mut body = response.bytes_stream();
    let mut client_gone = false;
    while let Some(chunk) = body.next().await {
        match chunk {
            Ok(bytes) => {
                if let Err(e) = stream.write_all(&bytes).await {
                    // 播放器主动断开（seek / 关闭）是正常现象，不值得报警。
                    eprintln!("[stream] 客户端提前断开（已发 {sent} 字节）：{e}");
                    client_gone = true;
                    break;
                }
                sent += bytes.len() as u64;
            }
            Err(e) => {
                eprintln!(
                    "[stream] 上游中途断流：已转发 {sent} 字节{}，原因：{e}",
                    declared
                        .map(|d| format!(" / 声明 {d}"))
                        .unwrap_or_default()
                );
                break;
            }
        }
    }

    if !client_gone {
        if let Some(total) = declared {
            if sent < total {
                eprintln!("[stream] 响应不完整：只转发 {sent} 字节，声明 {total}");
            }
        }
    }

    let _ = stream.flush().await;
    // 声明了长度却发不满时，直接关连接 —— 客户端会把它当成「响应不完整」而报错，
    // 而不是当成正常结束。这比让下游自己去猜要可靠。
    let _ = stream.shutdown().await;
    Ok(())
}

/// 让候选边缘赛跑，返回第一个真正出字节的响应。
///
/// 淘汰规则：`200` / `206` 算成功，其余一切（`454` / `403` / `5xx` / 连接错误）
/// 都算这个候选不行，继续等别人。`454` 尤其要留意 —— 它表示「IP 与这台 CDN 主机
/// 不匹配」，是**正常响应**，连接层没失败，所以不能靠客户端自己换地址。
async fn race_candidates(
    host: &str,
    parsed: &url::Url,
    site: &str,
    range: Option<String>,
    tries: Vec<Option<std::net::IpAddr>>,
) -> Result<(wreq::Response, wreq::header::HeaderMap, u16), (u16, String)> {
    let mut set = tokio::task::JoinSet::new();

    for (index, candidate) in tries.iter().copied().enumerate() {
        let host = host.to_string();
        let target = parsed.as_str().to_string();
        let site = site.to_string();
        let range = range.clone();

        set.spawn(async move {
            // 排后面的晚点再发：正常情况下第一个就够了，没必要一上来就群殴。
            if index > 0 {
                let delay = HEDGE_DELAY * index as u32;
                tokio::time::sleep(delay).await;
            }
            try_candidate(&host, &target, &site, range.as_deref(), candidate).await
        });
    }

    let mut last_status: u16 = 0;
    let mut last_note = String::from("没有候选");

    while let Some(joined) = set.join_next().await {
        match joined {
            // 赢了 —— 剩下还在飞的立刻取消，别继续占着连接。
            Ok(Ok((response, headers, status, _label))) => {
                set.abort_all();
                return Ok((response, headers, status));
            }
            Ok(Err((code, note))) => {
                last_status = code;
                last_note = note;
            }
            Err(e) => {
                last_status = 502;
                last_note = format!("候选任务异常退出：{e}");
            }
        }
    }

    Err((if last_status == 0 { 502 } else { last_status }, last_note))
}

/// 打一个候选边缘。成功时把响应原封不动交回去（body 还没读，供上面流式转发）。
async fn try_candidate(
    host: &str,
    target: &str,
    site: &str,
    range: Option<&str>,
    candidate: Option<std::net::IpAddr>,
) -> Result<(wreq::Response, wreq::header::HeaderMap, u16, String), (u16, String)> {
    let label = candidate
        .map(|ip| ip.to_string())
        .unwrap_or_else(|| host.to_string());

    // 走统一客户端 —— TLS 栈（BoringSSL）在这里定，DNS 也在这里覆盖。
    //
    // 没有指定 IP 的那次（`candidate == None`，靠 resolver 自己解析）用共享 client：
    // 同一个 host 反复播同一部片子时，连接与 TLS session 都能复用。
    // 钉了 IP 的不能共享 —— 每个 host+ip 组合的解析结果都不一样，只能各建一个。
    let client = match candidate {
        Some(ip) => crate::resolver::client_builder_pinned(host, ip)
            .connect_timeout(CONNECT_TIMEOUT)
            .build()
            .map_err(|e| (502, format!("{label}: client build failed: {e}")))?,
        None => crate::network::stream_client()
            .map_err(|e| (502, format!("{label}: {e}")))?,
    };

    let mut request = client
        .get(target)
        .header("User-Agent", UA)
        .header("Referer", format!("https://{site}/"))
        .header("X-Site", site)
        .header("Accept", "video/mp4,video/*;q=0.9,*/*;q=0.8");

    if let Some(value) = range {
        request = request.header("Range", value);
    }

    // connect_timeout 只管建连，这里再套一层总预算，把「连上了但不回响应头」也覆盖掉。
    let sent = tokio::time::timeout(CONNECT_TIMEOUT, request.send())
        .await
        .map_err(|_| (504, format!("{label}: 等待响应头超时")))?;

    match sent {
        Ok(response) => {
            let status = response.status().as_u16();
            if status == 200 || status == 206 {
                let headers = response.headers().clone();
                Ok((response, headers, status, label))
            } else {
                Err((status, format!("{label}: {status}")))
            }
        }
        Err(e) => Err((502, format!("{label}: {e}"))),
    }
}

/// 把 `\\?\C:\...` 这种 Windows 扩展长度前缀去掉，只为了日志好读。
fn for_display(path: &std::path::Path) -> String {
    let text = path.to_string_lossy().to_string();
    match text.strip_prefix(r"\\?\") {
        Some(rest) => rest.to_string(),
        None => text,
    }
}

/// 路径里有没有 `..`。
///
/// 哪怕白名单校验已经拦住了越界，这里也要先挡一道：白名单依赖 `canonicalize`，
/// 而 `canonicalize` 要求目标存在；万一哪天白名单被清空退化成「只校验扩展名」，
/// `..` 就是唯一还站在前面的那道门。
fn has_parent_dir(path: &std::path::Path) -> bool {
    path.components()
        .any(|component| matches!(component, std::path::Component::ParentDir))
}

/// 判断一个真实路径是否落在任一白名单根之下。
///
/// 返回 `Ok(())` 表示放行；`Err(reason)` 里的 reason 直接进日志/响应体。
fn check_within_roots(real: &std::path::Path) -> Result<(), String> {
    let roots = crate::lock_util::lock(&LOCAL_ROOTS);
    if roots.is_empty() {
        // 白名单还没下发（前端启动早期、或用户从没配置过）。
        //
        // 这里**有意**退化成「只校验扩展名 + 拒绝 `..`」，而不是拒绝一切：
        // 一旦拒绝，前端哪次没及时调 `set_local_roots`，整个离线播放就全挂，
        // 用户看到的是「下载好的视频打不开」。这是过渡态的取舍，等前端稳定下发
        // 之后可以把这个分支改成返回 403。
        return Err("__no_roots__".to_string());
    }
    for root in roots.iter() {
        if real.starts_with(root) {
            return Ok(());
        }
    }
    Err(format!(
        "路径不在允许的根目录下（{}）",
        roots
            .iter()
            .map(|root| for_display(root))
            .collect::<Vec<_>>()
            .join("、")
    ))
}

/// 按扩展名给 Content-Type。
///
/// 视频沿用 `library::mime_for`（那是对外一致的默认 `video/mp4`）；图片必须自己给，
/// 因为 `mime_for` 对图片会落到默认分支、回成 `video/mp4` —— 浏览器拿到这个类型
/// 不会当图片渲染，离线封面图就白搭了。
fn mime_of(path: &str, file_path: &std::path::Path) -> &'static str {
    if crate::storage::is_image(file_path) {
        match file_path
            .extension()
            .and_then(|e| e.to_str())
            .unwrap_or("")
            .to_ascii_lowercase()
            .as_str()
        {
            "png" => return "image/png",
            "gif" => return "image/gif",
            "webp" => return "image/webp",
            "bmp" => return "image/bmp",
            "avif" => return "image/avif",
            "heic" | "heif" => return "image/heic",
            _ => return "image/jpeg",
        }
    }
    crate::library::mime_for(path)
}

/// 直接把磁盘上的文件当媒体流发出去，支持 Range。
///
/// 入参 `path` 是绝对路径（前端从数据库的 `file_path` 拿）。安全上有四道关：
/// ① 显式拒绝含 `..` 的路径；② 必须是普通文件；③ 扩展名必须是视频或图片；
/// ④ 真实路径（解析掉符号链接之后）必须落在 `LOCAL_ROOTS` 里某个根目录之下。
/// 少了最后一条，这个本地端口就变成了「随便读手机上任何文件」的接口。
async fn serve_local(
    stream: &mut TcpStream,
    query: &str,
    range_header: Option<&str>,
    cors_origin: Option<&'static str>,
) -> std::io::Result<()> {
    let path = match query_param(query, "path") {
        Some(p) => p,
        None => return write_simple(stream, 400, "text/plain", b"missing path").await,
    };

    let file_path = std::path::Path::new(&path);

    // ① `..` 一律不认。合法请求的路径是数据库里的绝对路径，不会带这个。
    if has_parent_dir(file_path) {
        eprintln!("[local] 拒绝含 .. 的路径：{path}");
        return write_simple(stream, 403, "text/plain", b"path traversal rejected").await;
    }

    if !file_path.is_file() {
        return write_simple(stream, 404, "text/plain", b"file not found").await;
    }
    // ③ 视频或图片。图片是给离线封面图用的（`getImageIwara` 会拿本地封面做预览）。
    if !crate::storage::is_video(file_path) && !crate::storage::is_image(file_path) {
        return write_simple(stream, 403, "text/plain", b"not a media file").await;
    }

    // ④ 白名单。canonicalize 会一并解析掉符号链接与 `..`，Windows 上还会统一成
    // `\\?\` 前缀形式 —— 根目录那侧也是同样的形式，所以 starts_with 能直接比。
    let Ok(real) = std::fs::canonicalize(file_path) else {
        return write_simple(stream, 404, "text/plain", b"file not found").await;
    };
    match check_within_roots(&real) {
        Ok(()) => {}
        Err(reason) if reason == "__no_roots__" => {
            // 见 check_within_roots 的注释：过渡态，降级但不锁死功能。
            eprintln!("[local] 白名单为空，仅按扩展名放行：{}", for_display(&real));
        }
        Err(reason) => {
            eprintln!("[local] 拒绝 {path}：{reason}");
            return write_simple(stream, 403, "text/plain", b"path not allowed").await;
        }
    }

    let Ok(meta) = std::fs::metadata(&real) else {
        return write_simple(stream, 404, "text/plain", b"file not found").await;
    };
    let total = meta.len();
    let mime = mime_of(&path, &real);

    // 解析 Range。只支持最常见的 `bytes=start-` 与 `bytes=start-end`；
    // 多段范围（`bytes=0-1,5-9`）直接忽略，整段返回 —— 播放器基本不用。
    let parsed_range = range_header.and_then(|value| parse_range(value, total));

    let (status, start, end) = match parsed_range {
        Some((start, end)) => (206u16, start, end),
        None => (200u16, 0u64, total.saturating_sub(1)),
    };

    // CORS 头按来源动态拼，不命中就整条不发。
    let cors_line = cors_origin
        .map(|origin| format!("Access-Control-Allow-Origin: {origin}\r\nVary: Origin\r\n"))
        .unwrap_or_default();

    if total == 0 {
        // 空文件：回 200 + 长度 0，让播放器立刻报错而不是卡住。
        let head = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: {}\r\nContent-Length: 0\r\n\
             {}Connection: close\r\n\r\n",
            mime, cors_line
        );
        stream.write_all(head.as_bytes()).await?;
        let _ = stream.flush().await;
        let _ = stream.shutdown().await;
        return Ok(());
    }

    let length = end.saturating_sub(start) + 1;
    let mut head = format!(
        "HTTP/1.1 {} {}\r\nContent-Type: {}\r\nContent-Length: {}\r\nAccept-Ranges: bytes\r\n",
        status,
        if status == 206 { "Partial Content" } else { "OK" },
        mime,
        length
    );
    if status == 206 {
        head.push_str(&format!("Content-Range: bytes {}-{}/{}\r\n", start, end, total));
    }
    head.push_str(&cors_line);
    head.push_str("\r\n");
    stream.write_all(head.as_bytes()).await?;

    // 用 tokio 的异步文件读，避免在大文件上阻塞 runtime 线程。
    let file = match tokio::fs::File::open(&real).await {
        Ok(f) => f,
        Err(_) => return write_simple(stream, 500, "text/plain", b"open failed").await,
    };
    let mut reader = tokio::io::BufReader::with_capacity(256 * 1024, file);

    if start > 0 {
        use tokio::io::AsyncSeekExt;
        if reader.seek(std::io::SeekFrom::Start(start)).await.is_err() {
            return write_simple(stream, 500, "text/plain", b"seek failed").await;
        }
    }

    // 分块拷贝：一次 256 KB，够快又不会一次吃掉大内存。
    let mut remaining = length;
    let mut sent: u64 = 0;
    let mut buf = vec![0u8; 256 * 1024];
    while remaining > 0 {
        let want = std::cmp::min(remaining, buf.len() as u64) as usize;
        let read = match reader.read(&mut buf[..want]).await {
            Ok(0) => {
                // 文件在中途被截断/删掉了。行为保持不变（收工），但要留痕：
                // 下游拿到的是「短于 Content-Length 的响应」，客户端会报不完整，
                // 日志里得能对上账，否则又是一桩「假完成」的无头案。
                eprintln!(
                    "[local] 提前读到 EOF：已发 {sent} / 共 {length} 字节（{}）",
                    for_display(&real)
                );
                break;
            }
            Ok(n) => n,
            Err(e) => {
                // 读失败多半是播放器已经断开，直接收工 —— 但原因要留下。
                eprintln!("[local] 读文件出错（已发 {sent} / 共 {length} 字节）：{e}");
                break;
            }
        };
        if stream.write_all(&buf[..read]).await.is_err() {
            // 播放器 seek / 关页面时会主动断开，属于正常现象。
            break;
        }
        sent += read as u64;
        remaining -= read as u64;
    }

    let _ = stream.flush().await;
    let _ = stream.shutdown().await;
    Ok(())
}

/// 解析 `Range: bytes=...`，返回 `(start, end)`（闭区间）。
///
/// 越界、非法、多段都返回 `None`，调用方按整段返回 —— 这比直接报 416 更宽容，
/// 播放器拿到整段最多是多下一点，不会卡死。
fn parse_range(value: &str, total: u64) -> Option<(u64, u64)> {
    let rest = value.trim().strip_prefix("bytes=")?;
    if rest.contains(',') {
        return None;
    }
    let (start_text, end_text) = rest.split_once('-')?;

    let (start, end) = if start_text.trim().is_empty() {
        // `bytes=-500`：最后 500 字节
        let want: u64 = end_text.trim().parse().ok()?;
        if want == 0 || total == 0 {
            return None;
        }
        let start = total.saturating_sub(want);
        (start, total - 1)
    } else {
        let start: u64 = start_text.trim().parse().ok()?;
        let end = if end_text.trim().is_empty() {
            total.saturating_sub(1)
        } else {
            end_text.trim().parse::<u64>().ok()?.min(total.saturating_sub(1))
        };
        (start, end)
    };

    if start > end || start >= total {
        return None;
    }
    Some((start, end))
}

async fn write_simple(
    stream: &mut TcpStream,
    status: u16,
    content_type: &str,
    body: &[u8],
) -> std::io::Result<()> {
    let head = format!(
        "HTTP/1.1 {} {}\r\nContent-Type: {}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        status,
        if status == 200 { "OK" } else { "Error" },
        content_type,
        body.len()
    );
    stream.write_all(head.as_bytes()).await?;
    stream.write_all(body).await?;
    let _ = stream.flush().await;
    let _ = stream.shutdown().await;
    Ok(())
}
