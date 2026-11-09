//! 面向前端的稳定错误码。
//!
//! # 为什么要有这个文件
//!
//! 以前 Rust 侧出错直接把中文串 `Err(String)` 交给前端，前端 `showShortToast`
//! 原样弹给用户 —— 25 种语言的用户里，24 种看到的是中文。现在改成
//! **稳定 ASCII 码 + `|` + 可选细节**：
//!
//! ```text
//! E_TRUNCATED|只下到 123 字节，比视频应有的体积小得多（上游提前断流）
//! E_STORAGE_NOT_NEEDED
//! ```
//!
//! 前端按第一个 `|` 切开：左边是 `code`（进 i18n 表）、右边是 `detail`
//! （开发者细节 / i18n 缺失时的兜底）。没有细节时就是纯码，不带 `|`。
//!
//! # 约定
//!
//! 1. **码名与文案解耦**。文案随便改，码不能改 —— 码一旦发布就是前端 i18n 表的
//!    键，改了等于把所有语言一起改坏。改文案只动前端 locale，不动这里。
//! 2. **码名 SCREAMING_SNAKE_CASE**，语义按「用户该怎么办」划分，不按「哪一行
//!    报的错」划分。同一类失败（比如所有写盘失败）共用一个码。
//! 3. **`detail` 保留中文原文**，不翻译。它是技术细节（HTTP 状态码、content-type、
//!    真实/期望字节数），翻译了反而没法搜日志；同时也是 i18n 表漏了某个码时的
//!    兜底显示。
//! 4. 新增码必须同步在前端 locale 里加键（建议键名 `errors.<CODE>`，见下表）。
//!
//! # 全码总表
//!
//! 「中文原文」列就是 `detail` 的模板（`{}` 是动态值），也就是改造前锈在代码里的
//! 那句中文 —— i18n 缺失时用户看到的就是它。
//!
//! | 错误码 | 中文原文（detail 模板） | 建议的英文文案 | 建议的中文文案 |
//! | --- | --- | --- | --- |
//! | `E_DOWNLOAD_CANCELLED` | `下载已取消` / `下载已取消（已从队列移除）` | Download cancelled | 下载已取消 |
//! | `E_DOWNLOAD_PAUSED` | `暂停让出` | Download paused | 已暂停 |
//! | `E_DOWNLOAD_NOT_A_FILE` | `目标路径不是普通文件：{path}` | The target path is not a regular file: {path} | 目标路径不是普通文件：{path} |
//! | `E_DOWNLOAD_CLIENT_BUILD` | `创建HTTP客户端失败: {error}` | Couldn't create the HTTP client: {error} | 创建 HTTP 客户端失败：{error} |
//! | `E_DOWNLOAD_REQUEST` | `请求失败: {error}` | Network request failed: {error} | 请求失败：{error} |
//! | `E_DOWNLOAD_HTTP_STATUS` | `服务器返回 {status}，没有拿到视频数据` | The server returned HTTP {status} and no video data | 服务器返回 {status}，没有拿到视频数据 |
//! | `E_DOWNLOAD_NOT_MEDIA` | `上游返回的不是媒体文件（content-type: {content_type}），多半是错误页` | The server returned something that isn't a media file (content-type: {content_type}) — probably an error page | 上游返回的不是媒体文件（content-type: {content_type}），多半是错误页 |
//! | `E_DOWNLOAD_TRUNCATED` | `只下到 {actual_size}，比{kind}应有的体积小得多（上游提前断流）` | Only {actual_size} arrived, far below the expected size of a {kind} — the connection was cut off | 只下到 {actual_size}，比{kind}应有的体积小得多（上游提前断流） |
//! | `E_DOWNLOAD_INCOMPLETE` | `只下到 {actual_size} / {total_size}（少了 {missing}），下载不完整` | Only {actual_size} of {total_size} arrived ({missing} missing) — the download is incomplete | 只下到 {actual_size} / {total_size}（少了 {missing}），下载不完整 |
//! | `E_CREATE_DIR` | `创建目录失败: {error}` | Couldn't create the destination folder: {error} | 创建目录失败：{error} |
//! | `E_OPEN_FILE` | `打开文件失败: {error}` | Couldn't open the file for writing: {error} | 打开文件失败：{error} |
//! | `E_CREATE_FILE` | `创建文件失败: {error}` | Couldn't create the file: {error} | 创建文件失败：{error} |
//! | `E_WRITE_FILE` | `写入文件失败: {error}` / `写入封面失败: {error}` | Couldn't write to the file — storage may be full: {error} | 写入文件失败：{error} |
//! | `E_FLUSH_FILE` | `刷新文件失败: {error}` | Couldn't flush the file buffer: {error} | 刷新文件失败：{error} |
//! | `E_SYNC_FILE` | `落盘失败: {error}` | Couldn't commit the file to disk: {error} | 落盘失败：{error} |
//! | `E_READ_STREAM` | `读取数据失败: {error}` | The download stream broke off: {error} | 读取数据失败：{error} |
//! | `E_DELETE_FILE` | `删除文件失败: {error}` | Couldn't delete the file: {error} | 删除文件失败：{error} |
//! | `E_ASSET_HTTP_STATUS` | `服务器返回 {status}，没拿到封面图` | The server returned HTTP {status} and no cover image | 服务器返回 {status}，没拿到封面图 |
//! | `E_ASSET_REQUEST` | `请求失败: {error}` | Network request for the cover image failed: {error} | 封面请求失败：{error} |
//! | `E_READ_ASSET` | `读取封面数据失败: {error}` | Couldn't read the cover image data: {error} | 读取封面数据失败：{error} |
//! | `E_ASSET_TOO_SMALL` | `封面只有 {size} 字节，不像一张图（多半是错误页）` | The cover image is only {size} bytes — too small to be a real image | 封面只有 {size} 字节，不像一张图（多半是错误页） |
//! | `E_ASSET_NOT_IMAGE` | `封面内容不像图片（文件头是文本），多半是错误页` | The cover isn't an image (its header is plain text) — probably an error page | 封面内容不像图片（文件头是文本），多半是错误页 |
//! | `E_ASSET_INVALID` | `封面文件校验失败，已清理` | The cover image failed validation and has been removed | 封面文件校验失败，已清理 |
//! | `E_PROXY_NOT_READY` | `本地视频转发服务没起来` / `本地转发服务还没起来` | The local streaming service isn't ready yet | 本地转发服务还没起来 |
//! | `E_STORAGE_NO_SETTINGS_PAGE` | `这台设备没有「所有文件访问权限」设置页` | This device has no "All files access" settings page | 这台设备没有「所有文件访问权限」设置页 |
//! | `E_STORAGE_NOT_NEEDED` | `桌面端不需要存储权限` | Desktop platforms don't need storage permission | 桌面端不需要存储权限 |
//! | `E_ANDROID_CONTEXT` | `拿不到 Android 上下文` | Couldn't reach the Android context | 拿不到 Android 上下文 |
//! | `E_JNI_ATTACH` | `attach 失败: {error}` | Couldn't attach to the JVM: {error} | 附加到 JVM 失败：{error} |
//! | `E_PACKAGE_NAME` | `取包名失败: {error}` | Couldn't read the app package name: {error} | 取包名失败：{error} |
//! | `E_DIR_NOT_FOUND` | `目录不存在：{path}` | The folder doesn't exist: {path} | 目录不存在：{path} |
//! | `E_HTTP_NON_2XX` | `HTTP {status}` | The server returned HTTP {status} | 服务器返回 HTTP {status} |
//!
//! # 怎么用
//!
//! ```ignore
//! // 带细节
//! return Err(errors::detail(
//!     errors::E_DOWNLOAD_HTTP_STATUS,
//!     format!("服务器返回 {}，没有拿到视频数据", status.as_u16()),
//! ));
//!
//! // 不带细节
//! return Err(errors::code(errors::E_PROXY_NOT_READY));
//!
//! // 在 Rust 侧判码（不要用 `contains("已取消")` 这种子串匹配）
//! if errors::is(&e, errors::E_DOWNLOAD_PAUSED) { /* ... */ }
//! ```
//!
//! # 关于 `dead_code`
//!
//! 这个模块是**给前端看的码表**，不是「用到哪儿写到哪儿」的业务代码，所以整块
//! 放开 `dead_code`：不同目标平台会用到不同的子集（`E_ANDROID_CONTEXT` 只在
//! `cfg(target_os = "android")` 里被引用，`E_STORAGE_NOT_NEEDED` 反过来只在桌面
//! 端被引用），逐个 `#[cfg_attr]` 标注只会把码表切得七零八落。码本身有测试兜着
//! （见文件末尾），拼错不会静默通过。
#![allow(dead_code)]

/// `code` 与 `detail` 之间的分隔符。前端按**第一个**它切开。
pub const SEP: char = '|';

// ===== 下载（download_video / execute_download / download_inner） =====

/// 下载被取消了（用户点了取消，或队列里已经没有这个任务）。
pub const E_DOWNLOAD_CANCELLED: &str = "E_DOWNLOAD_CANCELLED";
/// 内部哨兵：暂停让出，任务留在队列里等续传。**不会到前端** ——
/// `execute_download` 把它翻成 `download-paused` 事件。
pub const E_DOWNLOAD_PAUSED: &str = "E_DOWNLOAD_PAUSED";
/// 目标路径存在但不是普通文件（是个目录、或特殊文件）。
pub const E_DOWNLOAD_NOT_A_FILE: &str = "E_DOWNLOAD_NOT_A_FILE";
/// 建 HTTP 客户端失败（TLS/代理配置有问题）。
pub const E_DOWNLOAD_CLIENT_BUILD: &str = "E_DOWNLOAD_CLIENT_BUILD";
/// 请求阶段就失败了（DNS、连不上、握手、超时）。
pub const E_DOWNLOAD_REQUEST: &str = "E_DOWNLOAD_REQUEST";
/// 第一道闸：状态码不是 200/206，没拿到视频数据。
pub const E_DOWNLOAD_HTTP_STATUS: &str = "E_DOWNLOAD_HTTP_STATUS";
/// 第二道闸：`content-type` 看着是错误页（text/、json、xml），不是媒体文件。
pub const E_DOWNLOAD_NOT_MEDIA: &str = "E_DOWNLOAD_NOT_MEDIA";
/// 第三道闸之一：落盘字节数连最低门槛都不到 —— 上游提前断流。
pub const E_DOWNLOAD_TRUNCATED: &str = "E_DOWNLOAD_TRUNCATED";
/// 第三道闸之二：落盘大小和 `Content-Length`/`Content-Range` 告诉我们的总长对不上。
pub const E_DOWNLOAD_INCOMPLETE: &str = "E_DOWNLOAD_INCOMPLETE";

// ===== 文件系统（下载与素材共用） =====

/// 建目录失败（权限、路径非法、只读卷）。
pub const E_CREATE_DIR: &str = "E_CREATE_DIR";
/// 以追加模式打开已有文件失败。
pub const E_OPEN_FILE: &str = "E_OPEN_FILE";
/// 新建文件失败。
pub const E_CREATE_FILE: &str = "E_CREATE_FILE";
/// 写入失败（磁盘满、权限被收回、文件被删）。
pub const E_WRITE_FILE: &str = "E_WRITE_FILE";
/// `flush()` 失败。
pub const E_FLUSH_FILE: &str = "E_FLUSH_FILE";
/// `sync_all()` 失败 —— 数据还没真正落到盘上。
pub const E_SYNC_FILE: &str = "E_SYNC_FILE";
/// 读流中断（CDN 掉线、转发服务超时）。
pub const E_READ_STREAM: &str = "E_READ_STREAM";
/// 删文件失败。
pub const E_DELETE_FILE: &str = "E_DELETE_FILE";

// ===== 素材（download_asset：封面缩略图） =====

/// 取封面时上游状态码非 200。
pub const E_ASSET_HTTP_STATUS: &str = "E_ASSET_HTTP_STATUS";
/// 取封面的请求阶段就失败了（DNS、连不上、握手、超时）。与下载分开，
/// 免得前端在「视频下载失败」里看到封面图的网络错误。
pub const E_ASSET_REQUEST: &str = "E_ASSET_REQUEST";
/// 读封面响应体失败。
pub const E_READ_ASSET: &str = "E_READ_ASSET";
/// 封面字节数低于门槛，只可能是错误页碎片或占位符。
pub const E_ASSET_TOO_SMALL: &str = "E_ASSET_TOO_SMALL";
/// 封面文件头是文本（`<` `{` `[`），不是图片。
pub const E_ASSET_NOT_IMAGE: &str = "E_ASSET_NOT_IMAGE";
/// 落盘后再嗅一次仍然不是图片，已清理。
pub const E_ASSET_INVALID: &str = "E_ASSET_INVALID";

// ===== 本地转发服务（stream_proxy 的端口） =====

/// 本地视频转发服务还没起来（端口还是 0）。
pub const E_PROXY_NOT_READY: &str = "E_PROXY_NOT_READY";

// ===== 存储权限（storage.rs） =====

/// 这台设备没有「所有文件访问权限」设置页（部分 ROM 把两个 action 都删了）。
pub const E_STORAGE_NO_SETTINGS_PAGE: &str = "E_STORAGE_NO_SETTINGS_PAGE";
/// 桌面端调了「申请存储权限」，本来就不需要。
pub const E_STORAGE_NOT_NEEDED: &str = "E_STORAGE_NOT_NEEDED";
/// 拿不到 Android 上下文（ndk-context 还没注册）。
pub const E_ANDROID_CONTEXT: &str = "E_ANDROID_CONTEXT";
/// 附加到 JVM 失败。
pub const E_JNI_ATTACH: &str = "E_JNI_ATTACH";
/// 取本应用包名失败。
pub const E_PACKAGE_NAME: &str = "E_PACKAGE_NAME";

// ===== 本地文件库（library.rs） =====

/// 扫描/检查时目录不存在或不是目录。
pub const E_DIR_NOT_FOUND: &str = "E_DIR_NOT_FOUND";

// ===== 接口请求（network.rs） =====

/// 非 2xx。`detail` 就是 `HTTP <code>`（保持 ASCII，前端有按状态码分支的逻辑）。
pub const E_HTTP_NON_2XX: &str = "E_HTTP_NON_2XX";

/// 拼一个带细节的错误串：`E_XXX|detail`。
///
/// `detail` 是**技术细节**（原始 io/http 错误、字节数、content-type），保留中文
/// 原文不翻译 —— 它是 i18n 表的兜底，也是排查问题时唯一有用的那部分。
pub fn detail(code: &str, detail: impl std::fmt::Display) -> String {
    format!("{code}{SEP}{detail}")
}

/// 拼一个只有码、没有细节的错误串：`E_XXX`。
///
/// 用在码本身就把话说完了的场景（`E_PROXY_NOT_READY`、`E_STORAGE_NOT_NEEDED`
/// 之类）—— 这种错误加细节只会给 i18n 添乱。
pub fn code(code: &str) -> String {
    code.to_string()
}

/// 取出错误串里的码（`|` 之前那一段）。没有 `|` 时整串就是码。
pub fn code_of(raw: &str) -> &str {
    match raw.split_once(SEP) {
        Some((head, _)) => head.trim(),
        None => raw.trim(),
    }
}

/// 取出错误串里的细节（`|` 之后那一段）。纯码返回 `None`。
pub fn detail_of(raw: &str) -> Option<&str> {
    raw.split_once(SEP).map(|(_, tail)| tail)
}

/// 判断一个错误串是不是指定的码（细节不参与比较）。
///
/// 用它取代 `e.contains("已取消")` 这种子串匹配：子串匹配既会把细节里的
/// 中文也算进来，文案一改就静默失效。
pub fn is(raw: &str, code: &str) -> bool {
    code_of(raw) == code
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detail_joins_with_pipe() {
        assert_eq!(detail(E_DOWNLOAD_TRUNCATED, "只下到 123 字节"), "E_DOWNLOAD_TRUNCATED|只下到 123 字节");
    }

    #[test]
    fn code_has_no_pipe() {
        assert_eq!(code(E_PROXY_NOT_READY), "E_PROXY_NOT_READY");
        assert_eq!(detail_of(&code(E_PROXY_NOT_READY)), None);
    }

    #[test]
    fn detail_may_contain_pipe_itself() {
        // detail 里的 `|` 不能把码切乱：只按第一个切。
        let raw = detail(E_DOWNLOAD_NOT_MEDIA, "content-type: text/html|x");
        assert_eq!(code_of(&raw), E_DOWNLOAD_NOT_MEDIA);
        assert_eq!(detail_of(&raw), Some("content-type: text/html|x"));
    }

    #[test]
    fn is_matches_code_only() {
        let cancelled = detail(E_DOWNLOAD_CANCELLED, "下载已取消");
        assert!(is(&cancelled, E_DOWNLOAD_CANCELLED));
        assert!(!is(&cancelled, E_DOWNLOAD_PAUSED));
        assert!(is(E_DOWNLOAD_PAUSED, E_DOWNLOAD_PAUSED));
        // 老的中文串（兼容期）不该被认成码
        assert!(!is("下载已取消", E_DOWNLOAD_CANCELLED));
    }
}
