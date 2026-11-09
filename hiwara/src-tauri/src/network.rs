use flate2::read::GzDecoder;
use once_cell::sync::Lazy;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::io::Read;
use std::sync::Mutex;
// 原本这里是 `use tauri_plugin_http::reqwest;`（= reqwest + rustls）。
// 换成 wreq 是因为同一套请求头下 rustls 拿不到 200：Cloudflare 的 bot 评分
// 看 ClientHello 特征（表现为 403 / 挑战页，不是断连接），rustls 默认握手被拦，
// BoringSSL 系（wreq / curl）能过。详见 resolver.rs 的模块文档 —— 那里同时记录了
// 一个曾被写错、后经实测推翻的「按 JA3/JA4 硬切断」结论，别照着它推理。
// 引入处理 deflate 和 brotli 所需的库
use brotli::Decompressor as BrotliDecoder;
use flate2::read::ZlibDecoder;

// ---------------------------------------------------------------------------
// 共享 HTTP client
//
// 以前每个命令都自己 `client_builder()...build()` 一次。`wreq::Client` 内部是
// `Arc<...>` 包着一个连接池，每请求新建一个等于把池子扔掉：没有连接复用，也没有
// TLS session 复用 —— BoringSSL 完整握一次手是几百毫秒，列表页一屏几十个请求就是
// 几十次白握手。缓存一个常驻 client，这些开销全省下来。
//
// 为什么缓存要带 key：`proxy::detect()` 是在启动后的 async 任务里才把代理写进
// `proxy::current()` 的。如果只在启动瞬间建一次 client，那个 client 会永远记住
// 「没有代理」，之后检测到的代理完全不起作用。所以 key 用当前代理 URL（无代理时
// 为空串），代理一变就重建。
// ---------------------------------------------------------------------------

/// 接口用 client：30 秒总超时 / 15 秒建连超时。
static API_CLIENT: Lazy<Mutex<CachedClient>> = Lazy::new(|| Mutex::new(CachedClient::default()));

/// 取流用 client：建连只给 6 秒（候选要赛跑，慢的那个不值得等）。
///
/// 单独一份是为了不跟接口请求抢连接池，且超时语义完全不同。
static STREAM_CLIENT: Lazy<Mutex<CachedClient>> = Lazy::new(|| Mutex::new(CachedClient::default()));

/// 下载用 client：**没有任何总超时**，建连给 15 秒。
///
/// 又开一份而不是直接借 `stream_client()`，两个理由：
///
/// 1. 建连超时语义不同。取流那边的 6 秒是「几个候选 IP 赛跑，慢的不值得等」，
///    而大文件下载是单发长任务，网络差的时候（移动数据、弱 WiFi）一次 TCP+TLS
///    握手花掉 6 秒以上完全可能，借过来会把本来能下成的任务判死。
/// 2. 连接池不该混。一部片子会长时间占着一两条连接，跟播放器的取流请求挤在同一个
///    池子里只会互相拖慢；分开以后各自的空闲连接数也各管各的。
static DOWNLOAD_CLIENT: Lazy<Mutex<CachedClient>> =
    Lazy::new(|| Mutex::new(CachedClient::default()));

#[derive(Default)]
struct CachedClient {
    /// 建这个 client 时的代理标识（空串＝无代理）。
    proxy_key: String,
    client: Option<wreq::Client>,
}

/// 当前代理的标识，用作缓存 key。
fn proxy_key() -> String {
    crate::proxy::current()
        .map(|spec| spec.url)
        .unwrap_or_default()
}

fn shared_client(
    slot: &'static Lazy<Mutex<CachedClient>>,
    timeout: Option<std::time::Duration>,
    connect_timeout: std::time::Duration,
) -> Result<wreq::Client, String> {
    let key = proxy_key();
    let mut cached = crate::lock_util::lock(slot);
    if cached.proxy_key == key {
        if let Some(client) = cached.client.as_ref() {
            return Ok(client.clone());
        }
    }
    let mut builder = crate::resolver::client_builder().connect_timeout(connect_timeout);
    if let Some(total) = timeout {
        builder = builder.timeout(total);
    }
    let client = builder
        .build()
        .map_err(|e| format!("Failed to build HTTP client: {}", e))?;
    cached.proxy_key = key;
    cached.client = Some(client.clone());
    Ok(client)
}

/// 接口请求共用的 client（`send_https_request*` 等命令都走这里）。
pub fn api_client() -> Result<wreq::Client, String> {
    shared_client(
        &API_CLIENT,
        Some(std::time::Duration::from_secs(30)),
        std::time::Duration::from_secs(15),
    )
}

/// 取流共用的 client（`stream_proxy` 的普通候选走这里）。
///
/// **刻意不设总超时**：`Client::timeout` 管的是「从发出请求到响应体读完」的整段，
/// 一部片子要传几分钟，设了就等于每到时间把播放掐断。原来那处也只用
/// `connect_timeout`，这里保持一致；「多久没回响应头算失败」由 stream_proxy 自己
/// 用 `tokio::time::timeout` 兜着。
///
/// 注意：`client_builder_pinned(host, ip)` 那种「按 host+ip 钉死解析」的 client
/// 是每个 host/ip 组合一份，没法全局复用，仍然按需创建。
pub fn stream_client() -> Result<wreq::Client, String> {
    shared_client(&STREAM_CLIENT, None, std::time::Duration::from_secs(6))
}

/// 下载共用的 client（`lib.rs::download_inner` 走这里）。
///
/// 同样**不设总超时**：下载和取流一样是按分钟计的长任务，`Client::timeout` 一设
/// 就等于给每部片子埋了个定时炸弹。建连给 15 秒（和接口池一致）而不是取流池的
/// 6 秒 —— 6 秒是「几个候选 IP 赛跑、慢的不值得等」那个场景的取舍，下载只有一发，
/// 弱网下一次握手超过 6 秒是常事，用 6 秒等于把本来能下成的任务判死。
///
/// 只适用于**远端的、等价于 `resolver::client_builder()` 的** URL。本地回环
/// 目标（`http://127.0.0.1:<port>/...`）不能进这个池子：池子里的 client 是按
/// `client_builder()` 建的，无代理时会挂 `IwaraResolver` 的 DNS 覆盖，而且
/// （有代理时）挂着代理 —— 对本地转发服务两者都是错的。那条分支请继续用
/// `resolver::client_builder_for(url)` 现建。
pub fn download_client() -> Result<wreq::Client, String> {
    shared_client(&DOWNLOAD_CLIENT, None, std::time::Duration::from_secs(15))
}

#[derive(Debug, Deserialize)]
pub struct RequestParams {
    url: String,
    #[serde(default)]
    method: String,
    #[serde(default)]
    headers: Option<HashMap<String, String>>,
    #[serde(default)]
    body: Option<String>,
}

#[derive(Serialize)]
pub struct HttpResponse {
    status: u16,
    headers: HashMap<String, String>,
    data: String,
}

#[derive(Serialize)]
pub struct BinaryHttpResponse {
    status: u16,
    headers: HashMap<String, String>,
    data: Vec<u8>, // 二进制数据
}

/// 默认的浏览器样式请求头。
///
/// 抽出来是因为 `send_https_request` / `send_https_request_binary` /
/// `fetch_media_bytes` 三个命令原来各自抄了完全相同的一份，改一处漏两处是迟早的事。
/// 抽完后这三处的实际请求头与原来逐项一致（顺序由 HashMap 决定，与取值无关）。
fn default_headers() -> HashMap<String, String> {
    let mut headers = HashMap::new();
    headers.insert("Accept".to_string(), "*/*".to_string());
    headers.insert("Accept-Language".to_string(), "en-US,en;q=0.9".to_string());
    headers.insert(
        "Accept-Encoding".to_string(),
        "gzip, deflate, br".to_string(),
    );
    headers.insert("Connection".to_string(), "keep-alive".to_string());
    headers.insert("Upgrade-Insecure-Requests".to_string(), "1".to_string());
    headers.insert("User-Agent".to_string(), "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36".to_string());
    headers
}

#[tauri::command]
pub async fn send_https_request(params: RequestParams) -> Result<HttpResponse, String> {
    // 走统一的客户端构造入口：resolver 里对 *.iwara.tv 做了 DNS 覆盖，
    // 否则系统 DNS 会把 files / i / 花名 CDN 解析到 Facebook、Twitter 的网段，
    // 连上去必然超时。api / www 在多数网络解析正常，但也会一起走种子表。
    let client = api_client()?;

    // 默认使用GET方法
    let method = if params.method.is_empty() {
        wreq::Method::GET
    } else {
        match params.method.to_uppercase().as_str() {
            "GET" => wreq::Method::GET,
            "POST" => wreq::Method::POST,
            "PUT" => wreq::Method::PUT,
            "DELETE" => wreq::Method::DELETE,
            "PATCH" => wreq::Method::PATCH,
            _ => wreq::Method::GET,
        }
    };

    let mut request_builder = client.request(method, &params.url);

    // 设置默认的浏览器样式头部
    let mut final_headers = default_headers();

    // 如果用户提供了自定义头部，则覆盖默认值或追加
    if let Some(headers) = params.headers {
        for (key, value) in headers {
            final_headers.insert(key, value);
        }
    }

    // 应用所有头部
    for (key, value) in final_headers {
        request_builder = request_builder.header(&key, value);
    }

    // 添加请求体
    if let Some(body) = params.body {
        request_builder = request_builder.body(body);
    }

    let response = request_builder
        .send()
        .await
        .map_err(|e| format!("Request failed: {}", e))?;

    let status = response.status().as_u16();
    let mut response_headers = HashMap::new();

    for (name, value) in response.headers() {
        if let Ok(value_str) = value.to_str() {
            response_headers.insert(name.to_string(), value_str.to_string());
        }
    }

    let raw_bytes = response
        .bytes()
        .await
        .map_err(|e| format!("Failed to read response body as bytes: {}", e))?;

    // 检查内容编码并根据不同的压缩方式进行解码
    let data = decode_response_body(raw_bytes.to_vec(), &response_headers)?; // 这里添加 .to_vec()

    Ok(HttpResponse {
        status,
        headers: response_headers,
        data,
    })
}

// 解码响应体的辅助函数
fn decode_response_body(
    raw_bytes: Vec<u8>,
    response_headers: &HashMap<String, String>,
) -> Result<String, String> {
    let content_encoding = response_headers
        .get("content-encoding")
        .map(|s| s.as_str())
        .unwrap_or("");

    if content_encoding.contains("gzip") || content_encoding.contains("x-gzip") {
        // 解压缩gzip数据
        let mut decoder = GzDecoder::new(&raw_bytes[..]);
        let mut decoded_data = String::new();
        decoder
            .read_to_string(&mut decoded_data)
            .map_err(|e| format!("Failed to decompress gzip data: {}", e))?;
        Ok(decoded_data)
    } else if content_encoding.contains("deflate") {
        // 解压缩deflate数据
        let mut decoder = ZlibDecoder::new(&raw_bytes[..]);
        let mut decoded_data = String::new();
        decoder
            .read_to_string(&mut decoded_data)
            .map_err(|e| format!("Failed to decompress deflate data: {}", e))?;
        Ok(decoded_data)
    } else if content_encoding.contains("br") {
        // 解压缩brotli数据
        let mut decoder = BrotliDecoder::new(&raw_bytes[..], 4096);
        let mut decoded_data = Vec::new();
        decoder
            .read_to_end(&mut decoded_data)
            .map_err(|e| format!("Failed to decompress brotli data: {}", e))?;
        String::from_utf8(decoded_data)
            .map_err(|e| format!("Failed to convert decompressed brotli data to UTF-8: {}", e))
    } else {
        // 如果没有压缩，则直接转换为字符串（raw_bytes 到这里已是最后一次使用，直接移交所有权）
        String::from_utf8(raw_bytes)
            .map_err(|e| format!("Failed to convert response to UTF-8: {}", e))
    }
}

#[tauri::command]
pub async fn send_https_request_binary(
    params: RequestParams,
) -> Result<BinaryHttpResponse, String> {
    // 走统一的客户端构造入口：resolver 里对 *.iwara.tv 做了 DNS 覆盖，
    // 否则系统 DNS 会把 files / i / 花名 CDN 解析到 Facebook、Twitter 的网段，
    // 连上去必然超时。api / www 在多数网络解析正常，但也会一起走种子表。
    let client = api_client()?;

    // 默认使用GET方法
    let method = if params.method.is_empty() {
        wreq::Method::GET
    } else {
        match params.method.to_uppercase().as_str() {
            "GET" => wreq::Method::GET,
            "POST" => wreq::Method::POST,
            "PUT" => wreq::Method::PUT,
            "DELETE" => wreq::Method::DELETE,
            "PATCH" => wreq::Method::PATCH,
            _ => wreq::Method::GET,
        }
    };

    let mut request_builder = client.request(method, &params.url);

    // 设置默认的浏览器样式头部
    let mut final_headers = default_headers();

    // 如果用户提供了自定义头部，则覆盖默认值或追加
    if let Some(headers) = params.headers {
        for (key, value) in headers {
            final_headers.insert(key, value);
        }
    }

    // 应用所有头部
    for (key, value) in final_headers {
        request_builder = request_builder.header(&key, value);
    }

    // 添加请求体
    if let Some(body) = params.body {
        request_builder = request_builder.body(body);
    }

    let response = request_builder
        .send()
        .await
        .map_err(|e| format!("Request failed: {}", e))?;

    let status = response.status().as_u16();
    let mut response_headers = HashMap::new();

    for (name, value) in response.headers() {
        if let Ok(value_str) = value.to_str() {
            response_headers.insert(name.to_string(), value_str.to_string());
        }
    }

    let data = response
        .bytes()
        .await
        .map_err(|e| format!("Failed to read response body as bytes: {}", e))?
        .to_vec(); // 转换为Vec<u8>

    Ok(BinaryHttpResponse {
        status,
        headers: response_headers,
        data,
    })
}

// ---------------------------------------------------------------------------
// 图片等二进制资源：返回 `tauri::ipc::Response`
//
// 为什么另开一条命令而不是改 send_https_request_binary：后者把图片塞进
// `Vec<u8>` 再让它走 `Serialize`，序列化结果是 JSON 数字数组
// （`[137,80,78,71,...]`），一个字节变三到四个字符。一张 200 KB 的封面在 IPC 上
// 就是 ~700 KB 的文本，Android WebView 还要再 JSON.parse 一遍。留着旧命令不动
// 是为了留一条随时可回滚的路径。
//
// `tauri::ipc::Response::new(Vec<u8>)` 走的是 `InvokeResponseBody::Raw`：
// 桌面端由 custom protocol 以 `ArrayBuffer` 交付，Android 端走 Channel→fetch
// 或 `new Uint8Array([...]).buffer`，两条路在前端拿到的都是 ArrayBuffer，
// 完全跳过 JSON 序列化。
//
// 关于 Content-Type：`tauri::ipc::Response` 只有 body，带不了 headers，
// 所以用 4 字节小端 u32 的 MIME 码做前缀（0=unknown 1=jpeg 2=png 3=gif
// 4=webp 5=bmp 6=avif 7=heic），前端读前 4 字节查表后 slice(4)。
// 选它而不是「前端嗅探字节头」，是因为嗅探逻辑要写在 22 个调用点共用的
// 前端模块里做一次判断，放到 Rust 侧只在一次请求里做一次，前端只需一次
// 定长读取 + 查表，不会出现两处嗅探实现漂移。
// ---------------------------------------------------------------------------

/// MIME 码（与前端 `iwara.ts` 的 `MIME_BY_CODE` 表一一对应，改一处就要改另一处）。
///
/// 用枚举而不是散落的 `const MIME_*: u8`，让 `sniff_mime` 的返回值只可能是这八个之一，
/// 也把「4 字节前缀里那个 u32」的取值域收在一处。
#[repr(u8)]
#[derive(Clone, Copy)]
enum MimeCode {
    Unknown = 0,
    Jpeg = 1,
    Png = 2,
    Gif = 3,
    Webp = 4,
    Bmp = 5,
    Avif = 6,
    Heic = 7,
}

impl MimeCode {
    /// 转成写入 4 字节前缀的 u32。
    fn as_u32(self) -> u32 {
        u32::from(self as u8)
    }
}

/// 从字节魔数推断图片类型，识别不出再退回 URL 扩展名。
///
/// 刻意不 import `crate::library` 的同类逻辑：那个文件不归本批次改动管。
fn sniff_mime(bytes: &[u8], url: &str) -> MimeCode {
    if bytes.starts_with(b"\xFF\xD8\xFF") {
        return MimeCode::Jpeg;
    }
    if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        return MimeCode::Png;
    }
    if bytes.starts_with(b"GIF87a") || bytes.starts_with(b"GIF89a") {
        return MimeCode::Gif;
    }
    if bytes.len() >= 12 && bytes.starts_with(b"RIFF") && &bytes[8..12] == b"WEBP" {
        return MimeCode::Webp;
    }
    if bytes.starts_with(b"BM") {
        return MimeCode::Bmp;
    }
    // ISO-BMFF：第 4..8 字节是 "ftyp"，紧跟 4 字节 brand 区分 avif / heic 家族。
    if bytes.len() >= 12 && &bytes[4..8] == b"ftyp" {
        let brand = &bytes[8..12];
        if brand == b"avif" || brand == b"avis" {
            return MimeCode::Avif;
        }
        if brand == b"heic"
            || brand == b"heix"
            || brand == b"hevc"
            || brand == b"hevx"
            || brand == b"heim"
            || brand == b"heis"
            || brand == b"mif1"
            || brand == b"msf1"
        {
            return MimeCode::Heic;
        }
    }

    // 魔数没命中（比如服务端回了 WebP 内容却是别的前缀），退回扩展名。
    let lower = url.to_ascii_lowercase();
    let path = lower
        .split(['?', '#'])
        .next()
        .map(|s| s.rsplit(['/', '\\']).next().unwrap_or(s))
        .unwrap_or("");
    if path.ends_with(".jpg") || path.ends_with(".jpeg") {
        MimeCode::Jpeg
    } else if path.ends_with(".png") {
        MimeCode::Png
    } else if path.ends_with(".gif") {
        MimeCode::Gif
    } else if path.ends_with(".webp") {
        MimeCode::Webp
    } else if path.ends_with(".bmp") {
        MimeCode::Bmp
    } else if path.ends_with(".avif") {
        MimeCode::Avif
    } else if path.ends_with(".heic") || path.ends_with(".heif") {
        MimeCode::Heic
    } else {
        MimeCode::Unknown
    }
}

/// 取图片等二进制资源，body = 4 字节 MIME 码（小端 u32）+ 原始字节。
///
/// 非 2xx 直接 `Err("E_HTTP_NON_2XX|HTTP <code>")`：这条命令只服务「拿到图片」
/// 这一个用途，把状态码交回前端毫无意义（前端拿到非图片字节也渲染不出来）。
/// `detail` 刻意保持 `HTTP <code>` 这个老形状 —— 前端有按状态码子串分支的重试
/// 逻辑（`String(error.message).includes('301')`），带上码前缀也不影响匹配。
#[tauri::command]
pub async fn fetch_media_bytes(params: RequestParams) -> Result<tauri::ipc::Response, String> {
    // 和 send_https_request* 走同一个池子：resolver 对 *.iwara.tv / CDN 做了 DNS 覆盖。
    let client = api_client()?;

    // 默认使用GET方法
    let method = if params.method.is_empty() {
        wreq::Method::GET
    } else {
        match params.method.to_uppercase().as_str() {
            "GET" => wreq::Method::GET,
            "POST" => wreq::Method::POST,
            "PUT" => wreq::Method::PUT,
            "DELETE" => wreq::Method::DELETE,
            "PATCH" => wreq::Method::PATCH,
            _ => wreq::Method::GET,
        }
    };

    let url = params.url;
    let mut request_builder = client.request(method, &url);

    // 默认头（与原来三处内联的那份逐项一致）+ 调用方覆盖
    let mut final_headers = default_headers();
    if let Some(headers) = params.headers {
        for (key, value) in headers {
            final_headers.insert(key, value);
        }
    }
    for (key, value) in final_headers {
        request_builder = request_builder.header(&key, value);
    }
    if let Some(body) = params.body {
        request_builder = request_builder.body(body);
    }

    let response = request_builder
        .send()
        .await
        .map_err(|e| format!("Request failed: {}", e))?;

    let status = response.status().as_u16();
    if !(200..300).contains(&status) {
        return Err(crate::errors::detail(
            crate::errors::E_HTTP_NON_2XX,
            format!("HTTP {status}"),
        ));
    }

    // 图片不解压：CDN 不会对 image/* 用 gzip/br，`send_https_request_binary`
    // 同样是直接取 bytes 交给前端；只有文本命令 `send_https_request` 才走
    // `decode_response_body`。
    let data = response
        .bytes()
        .await
        .map_err(|e| format!("Failed to read response body as bytes: {}", e))?;

    let code = sniff_mime(&data, &url);

    // 4 字节前缀 + 原始字节，一次分配到位。
    let mut body = Vec::with_capacity(data.len() + 4);
    body.extend_from_slice(&code.as_u32().to_le_bytes());
    body.extend_from_slice(&data);

    Ok(tauri::ipc::Response::new(body))
}

#[tauri::command]
pub async fn get_https_request(
    url: String,
    headers: Option<HashMap<String, String>>,
) -> Result<HttpResponse, String> {
    send_https_request(RequestParams {
        url,
        method: "GET".to_string(),
        headers,
        body: None,
    })
    .await
}

#[tauri::command]
pub async fn post_https_request(
    url: String,
    body: Option<String>,
    headers: Option<HashMap<String, String>>,
) -> Result<HttpResponse, String> {
    send_https_request(RequestParams {
        url,
        method: "POST".to_string(),
        headers,
        body,
    })
    .await
}

#[tauri::command]
pub async fn delete_https_request(
    url: String,
    headers: Option<HashMap<String, String>>,
) -> Result<HttpResponse, String> {
    send_https_request(RequestParams {
        url,
        method: "DELETE".to_string(),
        headers,
        body: None,
    })
    .await
}
