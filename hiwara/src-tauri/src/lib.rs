use std::collections::HashSet;
use std::path::Path;
use std::sync::Mutex;
use std::time::Instant;
use tauri::Emitter;
use tauri::Manager;

// 单个下载任务（含完整状态）
//
// 需要序列化：进程被杀（Android 后台回收）之后队列得能自己长回来，否则用户
// 切出去看个视频回来，所有下载就都学会「人间蒸发」了。
#[derive(Clone, Debug, serde::Serialize, serde::Deserialize)]
struct DownloadTask {
    url: String,
    file_path: String,
    download_id: String,
    paused: bool,
    cancelled: bool,
}

// 单一有序队列：位置决定优先级
// 前 max_concurrent 个非暂停、非取消的项为活跃下载
static DOWNLOAD_QUEUE: once_cell::sync::Lazy<Mutex<Vec<DownloadTask>>> =
    once_cell::sync::Lazy::new(|| Mutex::new(Vec::new()));

// 已生成 execute_download 任务的 download_id 集合（避免重复启动）
static ACTIVE_DOWNLOADS: once_cell::sync::Lazy<Mutex<HashSet<String>>> =
    once_cell::sync::Lazy::new(|| Mutex::new(HashSet::new()));

// 队列落盘路径（首次使用时解析，之后复用）
static QUEUE_STATE_FILE: once_cell::sync::Lazy<Mutex<Option<std::path::PathBuf>>> =
    once_cell::sync::Lazy::new(|| Mutex::new(None));

// 恢复队列时用的并发度。前端启动后会立刻用真实设置重新调度，
// 这个默认值只负责让「进程刚起来、前端还没就绪」的那段时间不做傻事。
const RESTORE_CONCURRENCY: usize = 2;

// 当前的并发上限。
//
// 为什么要有这个全局值：并发上限是用户设置项，可它散在十几个命令的参数里
// 传来传去（download_video / pause / unpause / cancel / resume 都带一份）。
// 一旦某个调用点传了个旧值，调度就会按那个旧值算空位 —— 表现为「设置里明明
// 写着 5，实际永远只跑 2 个」。启动时的队列恢复更明显：那时前端还没起来，
// restore_queue 只能用 RESTORE_CONCURRENCY，之后没有任何人去纠正它。
// 现在所有命令入口都先把值记到这里，调度一律按这里的值算。
static MAX_CONCURRENT: once_cell::sync::Lazy<Mutex<usize>> =
    once_cell::sync::Lazy::new(|| Mutex::new(RESTORE_CONCURRENCY));

/// 记下用户设的并发上限（0 视为无效，忽略）。
fn remember_concurrency(requested: usize) {
    if requested == 0 {
        return;
    }
    let mut slot = crate::lock_util::lock(&MAX_CONCURRENT);
    *slot = requested;
}

/// 取当前生效的并发上限。传入值只在全局值还没被设过时兜底。
fn effective_concurrency(requested: usize) -> usize {
    let stored = *crate::lock_util::lock(&MAX_CONCURRENT);
    if stored == 0 {
        requested.max(1)
    } else {
        stored
    }
}

/// 队列状态文件路径。
fn queue_state_path(app: &tauri::AppHandle) -> Option<std::path::PathBuf> {
    let mut slot = crate::lock_util::lock(&QUEUE_STATE_FILE);
    if let Some(path) = slot.as_ref() {
        return Some(path.clone());
    }
    let dir = app.path().app_data_dir().ok()?;
    std::fs::create_dir_all(&dir).ok()?;
    let path = dir.join("download_queue.json");
    *slot = Some(path.clone());
    Some(path)
}

/// 把当前队列写到磁盘。任何改动队列的地方都要调它。
///
/// 这里刻意吞掉错误：持久化失败不该让下载本身失败，最多是下次重启丢队列。
fn save_queue(app: &tauri::AppHandle) {
    let Some(path) = queue_state_path(app) else {
        return;
    };
    let snapshot = {
        let queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
        queue.clone()
    };
    let Ok(text) = serde_json::to_string_pretty(&snapshot) else {
        return;
    };
    // 先写临时文件再 rename，避免写到一半被杀留下半个 JSON
    let tmp = path.with_extension("json.tmp");
    if std::fs::write(&tmp, text).is_ok() {
        let _ = std::fs::rename(&tmp, &path);
    }
}

/// 启动时把上次的队列读回来。
///
/// 两个必须处理的细节：
///   1. 下载地址大多是 `http://127.0.0.1:<port>/stream?...`，而转发服务的端口
///      每次启动可能变，所以要把端口改写成当前的，否则续传必然连不上。
///   2. 上次正在下的项要回到队列里重新排队（不是留在「活跃」状态），
///      由 `process_queue` 按并发度重新调度。
fn restore_queue(app: &tauri::AppHandle) -> usize {
    let Some(path) = queue_state_path(app) else {
        return 0;
    };
    let Ok(text) = std::fs::read_to_string(&path) else {
        return 0;
    };
    let Ok(tasks) = serde_json::from_str::<Vec<DownloadTask>>(&text) else {
        // 文件坏了就当没有，别让启动卡住
        let _ = std::fs::remove_file(&path);
        return 0;
    };

    let port = crate::stream_proxy::port();
    let mut restored = 0usize;
    {
        let mut queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
        for mut task in tasks {
            if task.cancelled {
                continue;
            }
            if queue.iter().any(|t| t.download_id == task.download_id) {
                continue;
            }
            task.url = rebase_local_url(&task.url, port);
            queue.push(task);
            restored += 1;
        }
    }

    if restored > 0 {
        process_queue(app, RESTORE_CONCURRENCY);
    }
    restored
}

/// 把 loopback 下载地址里的端口换成当前转发服务的端口。
fn rebase_local_url(url: &str, port: u16) -> String {
    if port == 0 || !crate::resolver::is_local_url(url) {
        return url.to_string();
    }
    let Ok(mut parsed) = url::Url::parse(url) else {
        return url.to_string();
    };
    if parsed.set_port(Some(port)).is_err() {
        return url.to_string();
    }
    parsed.to_string()
}

/// 后台保活开关：有任务在跑就顶起 Android 的前台服务，否则撤掉。
///
/// 关键点是「由 Rust 驱动」而不是由前端页面驱动。以前下载状态全靠离线缓存页
/// 的监听器维护，用户一离开那个页面就没人管了 —— 而 Android 恰恰是在应用退回
/// 后台（也就是离开页面）之后才开始冻结进程。开关放在这里，队列一动就同步，
/// 与界面在哪个路由完全无关。
fn sync_download_service(app: &tauri::AppHandle) {
    // 锁序照旧：先 QUEUE 后 ACTIVE，与 process_queue / download_video 保持一致。
    // 两个锁虽然是分开取的，但保持同一顺序能让「以后有人把它们合并成一个块」
    // 的时候不会凭空造出 ABBA。
    let pending = {
        let queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
        queue.iter().filter(|t| !t.cancelled && !t.paused).count()
    };
    let running = {
        let active = crate::lock_util::lock(&ACTIVE_DOWNLOADS);
        active.len()
    };

    let text = if running > 0 {
        format!("{running} 个任务下载中")
    } else if pending > 0 {
        format!("{pending} 个任务排队中")
    } else {
        String::new()
    };

    let payload = tauri_plugin_device::DownloadServiceRequest {
        active: running > 0 || pending > 0,
        // 标题不写「视频」：插画下载走的是同一个命令、同一个队列，
        // 通知栏上写「正在缓存视频」会跟实际内容对不上。
        title: Some("正在缓存".to_string()),
        text: Some(text),
        progress: None,
    };

    let handle = app.clone();
    // 插件调用要落到主线程：JNI 侧拿 Activity 做 startForegroundService，
    // 在 tokio 工作线程上调容易撞上没有 looper 的线程。
    let _ = handle.clone().run_on_main_thread(move || {
        use tauri_plugin_device::DeviceExt;
        if let Err(e) = handle.device().set_download_service(payload) {
            eprintln!("[download] 后台保活开关失败：{e}");
        }
    });
}


/// 下载视频文件到本地（支持队列）
#[tauri::command]
async fn download_video(
    app: tauri::AppHandle,
    url: String,
    file_path: String,
    download_id: String,
    max_concurrent: usize,
) -> Result<String, String> {
    // 下载地址多半是 `http://127.0.0.1:<port>/stream?...`，而前端手里那份 URL
    // 往往是上次启动时写进数据库的 —— 端口早就是过去式了，照原样发出去必然
    // 连不上（表现为「一点下载就失败」，日志里连上游请求都没有）。
    // 在这里统一改写成当前转发服务端口：所有调用方（播放页、离线缓存页、
    // 重启恢复）都会经过这个入口，一处修好就全好了。
    let url = rebase_local_url(&url, crate::stream_proxy::port());

    // 用户设的并发上限记进全局，后面所有调度都按它算（见 MAX_CONCURRENT 的说明）。
    remember_concurrency(max_concurrent);
    let max_concurrent = effective_concurrency(max_concurrent);

    // 1. 检查是否已在队列中（防重复入队）
    //
    // 锁序固定成「先 QUEUE 后 ACTIVE」，与 process_queue 一致。以前这里是先
    // ACTIVE 再 QUEUE，两条路径并发时就是教科书式的 ABBA 死锁 —— 表现是界面
    // 上点下载毫无反应，Rust 侧却没有任何报错。
    let already_queued = {
        let queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
        queue.iter().any(|t| t.download_id == download_id)
    };

    if already_queued {
        let is_active = {
            let active = crate::lock_util::lock(&ACTIVE_DOWNLOADS);
            active.contains(&download_id)
        };
        if is_active {
            return Ok("downloading".to_string());
        }
        // 更新 url 和 file_path（可能前台传了更新的路径）
        {
            let mut queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
            if let Some(task) = queue.iter_mut().find(|t| t.download_id == download_id) {
                task.url = url;
                task.file_path = file_path;
            }
        }
        save_queue(&app);
        // 顺手补一次调度：这个任务可能是「失败后重试」进来的，而它此刻还挂在
        // 队列里（上次没跑完就断了）。不调 process_queue 的话，它只能等别的任务
        // 收尾时才被想起 —— 而那时队列可能已经空了，界面就一直停在排队中。
        // 调度完再回报真实状态，别让前端按「排队中」显示一个其实已经在跑的任务。
        process_queue(&app, max_concurrent);
        let now_active = {
            let active = crate::lock_util::lock(&ACTIVE_DOWNLOADS);
            active.contains(&download_id)
        };
        return Ok(if now_active { "downloading" } else { "queued" }.to_string());
    }

    // 2. 加入队列末尾
    {
        let mut queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
        queue.push(DownloadTask {
            // url / file_path 到此已无后续使用，直接移交所有权，少两次 String 拷贝。
            url,
            file_path,
            download_id: download_id.clone(),
            paused: false,
            cancelled: false,
        });
    }
    save_queue(&app);

    // 3. 尝试启动下载（若还有空余槽位）
    //
    // 口径与 process_queue 对齐：看真实活跃数，不看自己在队列里的位置。
    // 「检查 + 占用槽位」放在同一个 ACTIVE 临界区里完成 —— 分开做的话，两个
    // 前端同时点下载（比如插画批量下载一次发好几个）会各自读到「还没满」，
    // 于是一起越过上限。
    let started = {
        let mut active = crate::lock_util::lock(&ACTIVE_DOWNLOADS);
        if active.len() < max_concurrent && !active.contains(&download_id) {
            active.insert(download_id.clone());
            true
        } else {
            false
        }
    };

    // 队列一有动静就把后台保活顶起来：真正需要它的时候，用户往往已经离开页面了。
    sync_download_service(&app);

    if started {
        // 两个值在这一分支之后都不再使用，直接 move 进 spawn，不必先 clone 一份。
        tokio::task::spawn(async move {
            let _ = execute_download(app, download_id, max_concurrent).await;
        });
        Ok("downloading".to_string())
    } else {
        let _ = app.emit("download-queued", serde_json::json!({
            "download_id": download_id
        }));
        Ok("queued".to_string())
    }
}

/// 更新并发上限并立刻重新调度。
///
/// 给设置页用：用户把并发从 2 调到 5，光写数据库没用 —— Rust 侧的队列不会自己
/// 变宽，非得有人拿着新值再走一遍调度，排队的任务才会真的被拉起来。
#[tauri::command]
fn set_download_concurrency(app: tauri::AppHandle, max_concurrent: usize) -> usize {
    remember_concurrency(max_concurrent);
    let value = effective_concurrency(max_concurrent);
    process_queue(&app, value);
    value
}

/// 处理队列：在并发上限内，把排队中最靠前的任务拉起来
///
/// 判断「还能不能再起一个」用的是**真实活跃数**，不是队列位置。以前按位置数
/// 槽位，暂停一个任务时它被挪到 `max_concurrent` 位，于是排在它后面的任务被
/// 当成「前面只有一个在跑」而提前拉起 —— 而那个被暂停的任务此刻其实还在跑
/// （要等下载循环读完手上那一块才退出），实际并发生生超了用户设的上限。
/// 从队列里挑出本批应当启动的任务 id（纯函数，无锁、无 IO，便于单测）。
///
/// 规则：跳过已暂停/已取消/已在活跃集合里的项，按队列顺序取，最多取
/// `max_concurrent - active.len()` 个。队列位置即优先级，所以顺序必须保持。
fn pick_start_candidates(
    queue: &[DownloadTask],
    active: &HashSet<String>,
    max_concurrent: usize,
) -> Vec<String> {
    let mut slots = max_concurrent.saturating_sub(active.len());
    let mut to_start: Vec<String> = Vec::new();
    if slots == 0 {
        return to_start;
    }
    for task in queue.iter() {
        if task.cancelled || task.paused {
            continue;
        }
        if active.contains(&task.download_id) {
            continue;
        }
        to_start.push(task.download_id.clone());
        slots -= 1;
        if slots == 0 {
            break;
        }
    }
    to_start
}

fn process_queue(app: &tauri::AppHandle, max_concurrent: usize) {
    // 这里**只读**全局上限，不往里写：调用来源里混着一堆历史快照
    // （比如两分钟前就 spawn 好的那个任务，收尾时手里还攥着当时的旧值）。
    // 让它们回写全局，就会出现「用户刚把并发调到 5，一个旧任务收尾时又给改回 2」。
    // 真正代表用户意图的入口（download_video / *_download / set_download_concurrency）
    // 才调 remember_concurrency。
    let max_concurrent = effective_concurrency(max_concurrent);
    let to_start: Vec<String> = {
        // 锁序：先 QUEUE 后 ACTIVE（见 download_video 里的说明）
        let queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
        let active = crate::lock_util::lock(&ACTIVE_DOWNLOADS);
        pick_start_candidates(&queue, &active, max_concurrent)
    };

    for id in to_start {
        let mut active = crate::lock_util::lock(&ACTIVE_DOWNLOADS);
        // 再确认一次上限：挑候选和真正占位之间，别的路径（download_video、
        // 另一个 process_queue）可能已经把槽位占了。不复查的话，两个调度器
        // 各自按同一份旧快照算出「还剩一个位」，就会一起再拉起任务。
        if active.len() >= max_concurrent {
            break;
        }
        if active.contains(&id) { continue; }
        active.insert(id.clone());
        drop(active);
        let app_clone = app.clone();
        tokio::task::spawn(async move {
            let _ = execute_download(app_clone, id, max_concurrent).await;
        });
    }

    // 这里是所有「开始下载」的唯一出口（含启动时从磁盘恢复队列那条路），
    // 所以保活也必须在这里顶一次 —— 否则用户重启后直接切到后台，前台服务
    // 从来没被点起来，下载照样会被系统冻结。
    sync_download_service(app);
}

/// 执行单个下载任务（由 tokio::spawn 异步运行）
async fn execute_download(
    app: tauri::AppHandle,
    download_id: String,
    max_concurrent: usize,
) -> Result<String, String> {
    // 从队列中获取下载参数
    let (url, file_path) = {
        let queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
        let task = queue.iter().find(|t| t.download_id == download_id);
        match task {
            Some(t) => (t.url.clone(), t.file_path.clone()),
            // cancel_download 已移除队列项，视为已取消
            None => {
                return Err(errors::detail(
                    errors::E_DOWNLOAD_CANCELLED,
                    "下载已取消（已从队列移除）",
                ))
            }
        }
    };

    let result = download_inner(&app, &url, &file_path, &download_id).await;

    // 根据结果处理队列和事件
    match &result {
        Ok((final_path, written, total)) => {
            // 下载完成 → 从队列移除
            remove_from_queue(&download_id);
            save_queue(&app);
            // 这里上报的是**落盘后核对过的真实字节数**，不再是写死的 0/0。
            // 前端拿 `total` 写进 file_size，完整性检查才有可信参照。
            let _ = app.emit("download-progress", serde_json::json!({
                "download_id": download_id,
                "downloaded": written, "total": total,
                "speed": 0, "percentage": 100,
                "status": "completed", "file_path": final_path
            }));
        }
        Err(e) => {
            if errors::is(e, errors::E_DOWNLOAD_PAUSED) {
                // 暂停让出：任务留在队列里（paused 标记已由 pause_download 置上），
                // 等用户点恢复时再由 process_queue 重新拉起，从已有字节续传。
                let _ = app.emit("download-paused", serde_json::json!({
                    "download_id": download_id
                }));
            } else {
                // 失败或取消 → 从队列移除
                remove_from_queue(&download_id);
                save_queue(&app);
                let status = if errors::is(e, errors::E_DOWNLOAD_CANCELLED) {
                    "cancelled"
                } else {
                    "failed"
                };
                let _ = app.emit("download-failed", serde_json::json!({
                    "download_id": download_id, "error": e, "status": status
                }));
            }
        }
    }

    // 清理活跃标记
    {
        let mut active = crate::lock_util::lock(&ACTIVE_DOWNLOADS);
        active.remove(&download_id);
    }

    // 启动队列中下一个待下载任务
    process_queue(&app, max_concurrent);

    // 这个任务已经收尾 —— 无论成功、失败还是暂停让出，活跃集合都变了，
    // 通知栏的文案得跟着改（全部停下时要撤掉前台服务）。
    sync_download_service(&app);

    result.map(|(final_path, _written, _total)| final_path)
}

/// 从队列中移除指定下载
fn remove_from_queue(download_id: &str) {
    let mut queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
    queue.retain(|d| d.download_id != download_id);
}

/// 低于这个大小的「视频」不可能是真的，直接判失败。
///
/// 用来兜住「上游提前断流」：那种情况下 HTTP 层面是干净的 EOF，流式读取只会
/// 拿到 None，看不出任何异常，只有落到磁盘的字节数能说明问题。
const MIN_VIDEO_BYTES: u64 = 64 * 1024;

/// 图片的对应下限。同一个 `download_video` 命令也承接插画下载（见
/// `src/component/image/info.vue`），图片按视频的 64 KB 卡会把小图全判失败。
const MIN_IMAGE_BYTES: u64 = 1024;

/// 素材（封面缩略图这类附属小图）的落盘下限。
///
/// 取的是 `library.rs` 里判断完整性用的那个数量级（那边 `MIN_PLAUSIBLE_IMAGE_BYTES`
/// 是 private，这里没有为了一个常量去改那个文件的可见性）：比它还小的「图片」
/// 只可能是错误页碎片或占位符。
const MIN_ASSET_BYTES: u64 = 512;

/// 从 `Content-Range: bytes 100-999/1000` 里取出总长 1000。
fn content_range_total(response: &wreq::Response) -> Option<u64> {
    let value = response.headers().get("content-range")?.to_str().ok()?;
    let total = value.rsplit('/').next()?.trim();
    if total == "*" {
        return None;
    }
    total.parse().ok()
}

fn human_bytes(bytes: u64) -> String {
    const UNITS: [&str; 4] = ["B", "KB", "MB", "GB"];
    let mut value = bytes as f64;
    let mut unit = 0;
    while value >= 1024.0 && unit < UNITS.len() - 1 {
        value /= 1024.0;
        unit += 1;
    }
    if unit == 0 {
        format!("{bytes} B")
    } else {
        format!("{value:.1} {}", UNITS[unit])
    }
}

/// 实际下载逻辑。
///
/// 成功时返回 `(落盘路径, 实际字节数, 总字节数)`。返回值里的字节数不是「估个
/// 大概」——它们是落盘之后从文件系统读回来的真实大小，前端拿它写数据库，之后
/// 完整性检查才有可信的参照。
async fn download_inner(
    app: &tauri::AppHandle,
    url: &str,
    file_path: &str,
    download_id: &str,
) -> Result<(String, u64, u64), String> {
    let original_path = Path::new(file_path);
    use std::io::Write;

    if original_path.exists() && !original_path.is_file() {
        return Err(errors::detail(
            errors::E_DOWNLOAD_NOT_A_FILE,
            format!("目标路径不是普通文件：{file_path}"),
        ));
    }

    // 检查是否存在可续传的局部文件
    let had_partial = original_path.exists()
        && std::fs::metadata(original_path).map(|m| m.len()).unwrap_or(0) > 0;

    // 续传前先验一下「已有那半截到底是什么」。
    //
    // 典型场景：上一次请求被 Cloudflare 挡了，回了一个 5xx 或挑战页，旧版本会把它
    // 原样落盘（那时还不校验状态码）。用户点重试，这里看到文件非空就带上
    // `Range: bytes=<html 的长度>-`，服务器老老实实回 206，于是那段 HTML 就永久
    // 留在了视频文件开头 —— 大小对得上、播放器却打不开，完整性检查也说不清。
    // 认出来不是媒体文件就直接删掉，从 0 再来。
    if had_partial && crate::library::looks_like_error_body(original_path) {
        eprintln!("[download] 已有的半截文件不是媒体（多半是上次的错误页），删掉重下：{file_path}");
        let _ = std::fs::remove_file(original_path);
    }
    let existing_size = if original_path.exists() {
        std::fs::metadata(original_path).map(|m| m.len()).unwrap_or(0)
    } else {
        0
    };

    // 构建 HTTP 请求（续传时加 Range 头）
    //
    // 下载同样要套 DNS 覆盖，否则视频 CDN 主机解析到污染地址直接失败。
    // 但下载目标常常是**本机转发服务**（`http://127.0.0.1:<port>/stream?...`，
    // 由 `rebase_local_url` 改写成当前端口）—— 那种情况既不该走代理，也不该套
    // DNS 覆盖，所以按 URL 分流。
    //
    // 分流判据只有一条：`resolver::is_local_url(url)`。
    //
    //   · 为真（127.0.0.1 / localhost / ::1 / 0.0.0.0）→ 保留原来「现建一个裸
    //     builder」的路径。`client_builder_for` 对本地 URL 返回的是
    //     `wreq::Client::builder()`，**故意**不挂代理、不挂 IwaraResolver；这跟
    //     共享池里那个按 `client_builder()` 建出来的 client 不等价。本地 URL 进
    //     池子会有两个后果：有代理时请求被绕去代理（CONNECT 到 127.0.0.1 基本
    //     必挂），无代理时套上远端域名专用的 DNS 覆盖（本地回环不需要、也不该走
    //     自定义解析）。代价是每次现建一个 client —— 本地转发只有这一个用途，
    //     次数等于下载数，不是热路径。
    //
    //   · 为假（所有正常远端 URL）→ `client_builder_for(url)` 内部就是原样返回
    //     `client_builder()`，和 `network` 共享池的构造**完全等价**，可以复用：
    //     代理变了池子会按 `proxy_key` 自动重建，连接池与 TLS 会话也就都能复用
    //     （BoringSSL 完整握一次手是几百毫秒，一集片子省一次）。
    //     这里必须用 `download_client()` 而**不是** `api_client()`：后者带 30 秒
    //     总超时，大文件下到一半就会被掐断。
    let is_local_target = crate::resolver::is_local_url(url);
    let client = if is_local_target {
        crate::resolver::client_builder_for(url)
            .build()
            .map_err(|e| {
                errors::detail(errors::E_DOWNLOAD_CLIENT_BUILD, format!("创建HTTP客户端失败: {e}"))
            })?
    } else {
        crate::network::download_client()?
    };

    // UA 在**请求级**给（wreq 里请求头覆盖 client 默认头，见 ConfigServiceLayer）。
    // 共享 client 一旦 build 完就不能再改 default headers，所以不能像原来那样把
    // UA 挂在 builder 上；挂请求头上两条分支发出去的 UA 也完全一致。
    let mut request = client
        .get(url)
        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36");
    let try_resume = existing_size > 0;
    if try_resume {
        request = request.header("Range", format!("bytes={}-", existing_size));
    }

    let response = request
        .send()
        .await
        .map_err(|e| errors::detail(errors::E_DOWNLOAD_REQUEST, format!("请求失败: {e}")))?;

    // ---- 第一道闸：状态码 ----
    //
    // 以前这里完全不校验状态码：上游 403/454/502 的错误页会被当成视频正文
    // 原样写进缓存目录，结果就是「只下了几百字节却报告完成」。
    let status = response.status();
    let is_partial = status == wreq::StatusCode::PARTIAL_CONTENT;

    // 416 = 请求的区间从文件末尾之后开始。对我们来说只有一个合理解释：
    // 文件其实早就下完了，只是「完成」那个事件没送到前端（应用恰好在那一刻
    // 被杀），于是数据库里还挂着 downloading，重启后又来续一次。
    // 这时 416 的 `Content-Range: bytes */<总长>` 正好能确认这一点 —— 总长等于
    // 已有字节数就说明一个字节都不缺，直接按完成上报，别把它记成失败。
    if status == wreq::StatusCode::RANGE_NOT_SATISFIABLE && existing_size > 0 {
        let declared_total = response
            .headers()
            .get("content-range")
            .and_then(|v| v.to_str().ok())
            .and_then(|v| v.rsplit('/').next())
            .and_then(|v| v.trim().parse::<u64>().ok());
        if declared_total == Some(existing_size) {
            eprintln!("[download] 文件已是完整大小（{}），按完成处理", human_bytes(existing_size));
            return Ok((file_path.to_string(), existing_size, existing_size));
        }
    }

    if status != wreq::StatusCode::OK && !is_partial {
        return Err(errors::detail(
            errors::E_DOWNLOAD_HTTP_STATUS,
            format!("服务器返回 {}，没有拿到视频数据", status.as_u16()),
        ));
    }

    // ---- 第二道闸：content-type ----
    //
    // Cloudflare 的挑战页、代理的 JSON 报错都是 HTTP 200，只能靠类型分辨。
    // 注意用「拉黑明显不是媒体的类型」而不是「白名单只放 video」：这个命令
    // 同时承接插画下载（`image/info.vue` 传的是 `i.iwara.tv/image/...`），
    // CDN 还可能回 `application/mp4`、`application/vnd.apple.mpegurl` 之类。
    let content_type = response
        .headers()
        .get("content-type")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_ascii_lowercase();
    let is_error_page = content_type.starts_with("text/")
        || content_type.starts_with("application/json")
        || content_type.starts_with("application/xml")
        || content_type.starts_with("application/xhtml")
        || content_type.starts_with("application/problem+json");
    if is_error_page {
        return Err(errors::detail(
            errors::E_DOWNLOAD_NOT_MEDIA,
            format!("上游返回的不是媒体文件（content-type: {content_type}），多半是错误页"),
        ));
    }
    // 图片走同一套落盘逻辑，但体积门槛得另算 —— 拿视频的 64 KB 卡小图会
    // 把它们全判成「下载不完整」。判断依据取两边：响应的 content-type，以及
    // 目标文件名的扩展名（有些 CDN 干脆不回 content-type）。
    let looks_like_image = content_type.starts_with("image/")
        || crate::storage::is_image(Path::new(file_path));
    let min_bytes = if looks_like_image { MIN_IMAGE_BYTES } else { MIN_VIDEO_BYTES };

    // 确定最终文件名和初始偏移量
    let (final_path, initial_offset) = if try_resume && is_partial {
        // 续传：使用原路径，从已有大小处继续
        (file_path.to_string(), existing_size)
    } else {
        // 新下载或服务器不支持续传 → 用 resolve_file_path 避免覆盖
        //
        // 但要先把那份「本来想续传却没续成」的半截文件删掉：它已经不可能再被
        // 续上传（服务器不支持 Range），留着只会变成磁盘上的孤儿，还会让
        // `resolve_file_path` 多造一份 `.1` 副本。
        if try_resume {
            let _ = std::fs::remove_file(original_path);
        }
        (resolve_file_path(file_path), 0u64)
    };

    let path = Path::new(&final_path);

    // 总长优先从 Content-Range 里读：206 时 Content-Length 只是**这一段**的长度，
    // 直接拿来当总量会让进度条永远停在 50% 附近。
    let mut total_size = match content_range_total(&response) {
        Some(total) => total,
        None => {
            let content_length = response.content_length().unwrap_or(0);
            if is_partial {
                existing_size + content_length
            } else {
                content_length
            }
        }
    };
    let mut downloaded: u64 = initial_offset;
    let mut last_emit_time = Instant::now();
    // 瞬时速度要用「上一次 emit 时的字节数与时刻」算，不能用总平均值 ——
    // 平均速度会把刚起速的几十 KB/s 一直拖到下载结束，用户看到的数字是假的。
    let mut last_emit_bytes: u64 = initial_offset;
    let mut final_result: Result<(), String> = Ok(());

    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)
            .map_err(|e| errors::detail(errors::E_CREATE_DIR, format!("创建目录失败: {e}")))?;
    }

    // 续传用追加模式，新下载用创建模式。
    // 判据用 initial_offset 而不是 is_partial：万一上游在没带 Range 的情况下
    // 也回了 206（见过这种不守规矩的 CDN），is_partial 为真但文件是新建的，
    // 用 append 模式打开会因为文件不存在直接失败。
    let mut file: std::fs::File = if initial_offset > 0 {
        std::fs::OpenOptions::new()
            .append(true)
            .open(path)
            .map_err(|e| errors::detail(errors::E_OPEN_FILE, format!("打开文件失败: {e}")))?
    } else {
        std::fs::File::create(path)
            .map_err(|e| errors::detail(errors::E_CREATE_FILE, format!("创建文件失败: {e}")))?
    };

    let mut stream = response.bytes_stream();
    use futures_util::StreamExt;

    while let Some(chunk_result) = stream.next().await {
        // 从单一队列检查当前任务的暂停/取消状态
        {
            let queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
            if let Some(task) = queue.iter().find(|t| t.download_id == download_id) {
                if task.cancelled {
                    drop(queue);
                    let _ = std::fs::remove_file(path);
                    return Err(errors::code(errors::E_DOWNLOAD_CANCELLED));
                }
                if task.paused {
                    // 暂停让出：不删除文件，返回特殊标记
                    // 先把已经写好的部分落盘，否则暂停时丢掉最后几秒的数据
                    let _ = file.flush();
                    let _ = file.sync_data();
                    return Err(errors::code(errors::E_DOWNLOAD_PAUSED));
                }
            } else {
                // 队列中找不到该任务（如 cancel_download 已将其移除）→ 视为取消
                drop(queue);
                let _ = std::fs::remove_file(path);
                return Err(errors::code(errors::E_DOWNLOAD_CANCELLED));
            }
        }

        let chunk = match chunk_result {
            Ok(chunk) => chunk,
            Err(e) => {
                // 读流中断（CDN 掉线、转发服务超时等）：把已写部分落盘后上报，
                // 不要留一个缓冲区里还挂着数据的半截文件。
                // 半截文件保留在磁盘上 —— 重试时能接着 Range 续，不必从 0 再来。
                let _ = file.flush();
                let _ = file.sync_data();
                final_result =
                    Err(errors::detail(errors::E_READ_STREAM, format!("读取数据失败: {e}")));
                break;
            }
        };
        if let Err(e) = file.write_all(&chunk) {
            final_result =
                Err(errors::detail(errors::E_WRITE_FILE, format!("写入文件失败: {e}")));
            break;
        }

        downloaded += chunk.len() as u64;

        let elapsed = last_emit_time.elapsed();
        if elapsed.as_millis() >= 500 || downloaded == chunk.len() as u64 {
            // 瞬时速度 = 这一段区间的字节数 / 这一段区间的秒数
            let window_secs = elapsed.as_secs_f64();
            let speed = if window_secs > 0.0 {
                ((downloaded - last_emit_bytes) as f64 / window_secs) as u64
            } else {
                0
            };
            last_emit_bytes = downloaded;

            let _ = app.emit("download-progress", serde_json::json!({
                "download_id": download_id,
                "downloaded": downloaded,
                "total": total_size,
                "speed": speed,
                "percentage": if total_size > 0 {
                    ((downloaded as f64 / total_size as f64 * 100.0) as u32).min(100)
                } else { 0 },
                "file_path": final_path
            }));
            last_emit_time = Instant::now();
        }
    }

    // 收尾：把缓冲区刷到磁盘再关文件。
    // 少了这一步，进程被杀/立刻退出时最后几秒的数据会留在缓冲区里，
    // 文件大小和数据库记录对不上（也就是完整性检查报「截断」的那种情况）。
    if final_result.is_ok() {
        if let Err(e) = file.flush() {
            final_result = Err(errors::detail(errors::E_FLUSH_FILE, format!("刷新文件失败: {e}")));
        } else if let Err(e) = file.sync_all() {
            final_result = Err(errors::detail(errors::E_SYNC_FILE, format!("落盘失败: {e}")));
        }
    } else {
        let _ = file.flush();
        let _ = file.sync_data();
    }
    drop(file);

    // ---- 第三道闸：字节数自查 ----
    //
    // 这是最关键的一道。上游中途断流时 `bytes_stream` 只会返回 None（干净的
    // EOF），循环照常结束，`final_result` 还是 Ok —— 于是几百字节的文件被
    // 报告成「下载完成」。这里拿磁盘上的真实大小跟自己记录的总长对一遍。
    if final_result.is_ok() {
        let actual = std::fs::metadata(path).map(|m| m.len()).unwrap_or(0);
        match check_download_size(actual, total_size, min_bytes, looks_like_image) {
            // 上游没给总长时用实际大小补上，让上报的数字自洽
            Ok(effective_total) => total_size = effective_total,
            Err(e) => final_result = Err(e),
        }
    }

    final_result.map(|_| (final_path.clone(), downloaded.max(total_size), total_size))
}

/// 落盘后核对字节数（纯函数，便于单测）。
///
/// 返回 Ok(生效的总长度)：上游没给 `Content-Length` 时（`total_size == 0`）
/// 用磁盘上的实际大小补齐。返回 Err 就是这次下载**没真的成功**，
/// 调用方必须把它当成失败上报，不能因为 HTTP 层干净就报「完成」。
///
/// 两道判据的顺序有讲究：
/// 1. 先看「比最小合理体积还小」—— 上游提前断流时会留下几百字节，此时
///    `total_size` 往往还是 0（没收到 Content-Length），只靠相等比较会把
///    它判成成功。
/// 2. 再看「与声称的总长不等」—— 截断、写盘失败、磁盘满都会走到这里。
fn check_download_size(
    actual: u64,
    total_size: u64,
    min_bytes: u64,
    looks_like_image: bool,
) -> Result<u64, String> {
    if actual < min_bytes {
        return Err(errors::detail(
            errors::E_DOWNLOAD_TRUNCATED,
            format!(
                "只下到 {} 字节，比{}应有的体积小得多（上游提前断流）",
                human_bytes(actual),
                if looks_like_image { "图片" } else { "视频" }
            ),
        ));
    }
    if total_size == 0 {
        // 上游没给总长，至少让上报的数字自洽。
        return Ok(actual);
    }
    if actual != total_size {
        let missing = total_size.saturating_sub(actual);
        return Err(errors::detail(
            errors::E_DOWNLOAD_INCOMPLETE,
            format!(
                "只下到 {} / {}（少了 {}），下载不完整",
                human_bytes(actual),
                human_bytes(total_size),
                human_bytes(missing)
            ),
        ));
    }
    Ok(total_size)
}

/// 处理文件名冲突：若文件已存在，追加 .1 .2 ...
fn resolve_file_path(original: &str) -> String {
    let path = Path::new(original);
    if !path.exists() {
        return original.to_string();
    }

    let parent = path.parent().unwrap_or_else(|| Path::new(""));
    let stem = path.file_stem().and_then(|s| s.to_str()).unwrap_or("file");
    let ext = path.extension().and_then(|s| s.to_str()).map(|e| format!(".{}", e)).unwrap_or_default();

    for i in 1..1000 {
        let new_name = format!("{}.{}{}", stem, i, ext);
        let new_path = parent.join(&new_name);
        if !new_path.exists() {
            return new_path.to_string_lossy().to_string();
        }
    }
    original.to_string() // 兜底
}

/// 暂停下载：标记暂停，把槽位让给后面的任务
#[tauri::command]
fn pause_download(app: tauri::AppHandle, download_id: String, max_concurrent: usize) {
    {
        let mut queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
        if let Some(task) = queue.iter_mut().find(|d| d.download_id == download_id) {
            task.paused = true;
        }
    }
    save_queue(&app);
    // 这几个命令的参数来自前端设置页，代表用户意图，顺手记进全局（与
    // download_video / set_download_concurrency 一致），这样即便前端还没
    // 调过 set_download_concurrency，调度口径也是对的。
    remember_concurrency(max_concurrent);
    // 槽位是否让出，由这个任务的下载循环决定（它要读完手上那一块才会退出）。
    // 那之后 execute_download 会自己调 process_queue 把下一个顶上去，所以这里
    // 只需再点一次，覆盖「任务其实已经退出、只是没人来补位」的空档。
    //
    // 注意别再按队列位置挪动任务了：以前把暂停项搬到第 max_concurrent 位，
    // 目的是让它别再算进「前几个」里；可现在补位是按真实活跃数算的，位置挪动
    // 唯一的效果是让恢复后的任务排到别人后面，白等一轮。
    process_queue(&app, max_concurrent);
    // 暂停可能让全部任务都停下来 —— 没有活跃任务就该撤掉前台服务，
    // 否则通知栏会一直挂着一条「正在缓存」的假消息。
    sync_download_service(&app);
}

/// 取消暂停信号（用于下载循环尚未让出时的快速取消暂停）
#[tauri::command]
fn unpause_download(app: tauri::AppHandle, download_id: String, max_concurrent: usize) {
    {
        let mut queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
        if let Some(task) = queue.iter_mut().find(|d| d.download_id == download_id) {
            task.paused = false;
        }
    }
    save_queue(&app);
    remember_concurrency(max_concurrent);
    // 这个任务可能从来没被拉起来过（暂停时就只是个队列项），光清标记不会让它
    // 开始下载 —— 必须走一次调度。原来这里只清标记，于是「暂停一个还没轮到
    // 的任务、再恢复」会让它永远停在排队里，界面显示「下载中」却毫无进展。
    process_queue(&app, max_concurrent);
    sync_download_service(&app);
}

/// 取消指定下载：标记取消并从队列移除
#[tauri::command]
fn cancel_download(app: tauri::AppHandle, download_id: String, max_concurrent: usize) {
    {
        let mut queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
        if let Some(task) = queue.iter_mut().find(|d| d.download_id == download_id) {
            task.cancelled = true;
        }
    }
    remove_from_queue(&download_id);
    save_queue(&app);
    remember_concurrency(max_concurrent);
    // 取消把槽位空出来了，排队的任务该往上补。这里不能干等下载循环收尾：
    // 被取消的任务要读完手上那一块才退出，慢速连接上可能好几秒。
    process_queue(&app, max_concurrent);
    sync_download_service(&app);
}

/// 恢复下载（用于前端从暂停态恢复）：设为非暂停，触发队列处理
#[tauri::command]
async fn resume_download(
    app: tauri::AppHandle,
    download_id: String,
    max_concurrent: usize,
) -> Result<String, String> {
    {
        let mut queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
        if let Some(task) = queue.iter_mut().find(|d| d.download_id == download_id) {
            task.paused = false;
        }
    }
    save_queue(&app);
    remember_concurrency(max_concurrent);
    process_queue(&app, max_concurrent);
    // 恢复之后队列里又有活儿了，把后台保活重新顶起来。
    sync_download_service(&app);
    // 检查是否已在活跃区启动
    let active = crate::lock_util::lock(&ACTIVE_DOWNLOADS);
    if active.contains(&download_id) {
        Ok("downloading".to_string())
    } else {
        Ok("queued".to_string())
    }
}

/// 检查指定下载是否正有活跃任务（在 DOWNLOADS 中）
#[tauri::command]
fn is_downloading(download_id: String) -> bool {
    let active = crate::lock_util::lock(&ACTIVE_DOWNLOADS);
    active.contains(&download_id)
}

/// 检查指定下载是否已暂停
#[tauri::command]
fn is_paused(download_id: String) -> bool {
    let queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
    queue.iter().find(|d| d.download_id == download_id).map(|t| t.paused).unwrap_or(false)
}

/// 获取所有活跃下载（即有 execute_download 任务运行的）
#[tauri::command]
fn get_active_downloads() -> Vec<serde_json::Value> {
    // 锁序与其他函数保持一致：先 QUEUE 后 ACTIVE。
    let queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
    let active = crate::lock_util::lock(&ACTIVE_DOWNLOADS);
    active.iter().map(|id| {
        // 之前这里 paused / cancelled 都是写死的，前端拿不到真实状态：
        // 暂停时它靠自己维护的 Map 猜，一旦应用重启就全丢。现在照实返回。
        let (paused, cancelled) = queue
            .iter()
            .find(|t| t.download_id == *id)
            .map(|t| (t.paused, t.cancelled))
            .unwrap_or((false, false));
        serde_json::json!({
            "download_id": id,
            "paused": paused,
            "cancelled": cancelled,
        })
    }).collect()
}

/// 获取当前活跃下载数量（ACTIVE_DOWNLOADS 集合大小）
#[tauri::command]
fn get_download_count() -> usize {
    let active = crate::lock_util::lock(&ACTIVE_DOWNLOADS);
    active.len()
}

/// 获取队列长度（含所有状态的任务）
#[tauri::command]
fn get_queue_length() -> usize {
    let queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
    queue.len()
}

/// 获取指定下载在队列中的位置（1-indexed，0=不在队列）
#[tauri::command]
fn get_queue_position(download_id: String) -> usize {
    let queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
    for (i, item) in queue.iter().enumerate() {
        if item.download_id == download_id {
            return i + 1;
        }
    }
    0
}

/// 删除指定路径的文件（用于清理应用重启后残留的未完成下载文件）
#[tauri::command]
fn remove_file(file_path: String) -> Result<(), String> {
    let path = std::path::Path::new(&file_path);
    if path.exists() {
        std::fs::remove_file(path)
            .map_err(|e| errors::detail(errors::E_DELETE_FILE, format!("删除文件失败: {e}")))
    } else {
        Ok(())
    }
}

/// 检查队列中是否有指定下载
#[tauri::command]
fn is_in_queue(download_id: String) -> bool {
    let queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
    queue.iter().any(|d| d.download_id == download_id)
}

mod errors;

mod network;
use network::{
    delete_https_request, get_https_request, post_https_request, send_https_request,
    send_https_request_binary,
};

mod lock_util;

mod resolver;
mod dns;
mod stream_proxy;
use stream_proxy::set_local_roots;
mod proxy;
mod snapshot;
mod storage;
mod library;

mod webview;
use webview::{inject_webview_script, inject_webview_initialization_script};

/// 本地视频转发服务的端口。前端用它拼 `<video src>`。
///
/// 服务在 `run()` 里起，理论上前端问的时候已经就绪；这里仍等一下，
/// 免得拿到 0 拼出坏地址。
#[tauri::command]
async fn local_proxy_port() -> Result<u16, String> {
    for _ in 0..150 {
        let port = stream_proxy::port();
        if port != 0 {
            return Ok(port);
        }
        tokio::time::sleep(std::time::Duration::from_millis(20)).await;
    }
    Err(errors::code(errors::E_PROXY_NOT_READY))
}

/// 当前网络策略的简短描述，给设置页/排查用。
#[tauri::command]
fn network_status() -> String {
    proxy::describe()
}

/// 丢掉 DNS 缓存，让下一次请求重新用 DoT 解析。
///
/// 「重新加载」按钮会先调这个：播放失败常常是因为缓存里那台边缘 IP 已经下线，
/// 不丢缓存的话重试只是把同一个死地址再用一次，用户看到的就是「点了没反应」。
#[tauri::command]
fn reset_dns_cache() -> String {
    dns::flush();
    "已清空 DNS 缓存".to_string()
}

// ===== 存储与本地文件 =====

/// 检查某个目录当前是否真的能写，附带 Android 的「所有文件访问权限」状态。
#[tauri::command]
fn storage_status(path: String) -> storage::StorageStatus {
    storage::status(&path)
}

/// 跳到「所有文件访问权限」设置页（仅 Android 有意义）。
#[tauri::command]
fn open_storage_settings() -> Result<(), String> {
    storage::open_permission_settings()
}

/// 扫出目录里实际存在的视频文件。
///
/// 用途有二：
///   1. 离线缓存页显示「磁盘上有、但数据库里没记录」的孤儿文件
///      （重装 App、换过下载目录都会留下这种文件，它们本身是好的）
///   2. 批量移动时把孤儿文件一起选中搬走
#[tauri::command]
fn scan_local_videos(dir: String, max_depth: Option<usize>) -> Result<Vec<library::LocalFile>, String> {
    library::scan(&dir, max_depth.unwrap_or(2))
}

/// 检查单个缓存文件的完整性。
///
/// `expected_size` 传数据库里记录的 `file_size`，不知道就传 0（只确认存在且非空）。
#[tauri::command]
fn check_local_file(path: String, expected_size: Option<u64>) -> library::Integrity {
    library::check(&path, expected_size.unwrap_or(0))
}

/// 批量检查完整性。前端可以一次把整页缓存项丢进来，省掉几百次 invoke。
#[tauri::command]
fn check_local_files(items: Vec<CheckRequest>) -> Vec<library::Integrity> {
    items
        .into_iter()
        .map(|item| library::check(&item.path, item.expected_size.unwrap_or(0)))
        .collect()
}

#[derive(serde::Deserialize)]
struct CheckRequest {
    path: String,
    expected_size: Option<u64>,
}

/// 批量把文件搬到另一个目录。返回每一项的结果，中途失败不影响后面的。
#[tauri::command]
fn move_local_files(paths: Vec<String>, dest_dir: String) -> Vec<library::MoveOutcome> {
    paths
        .into_iter()
        .map(|path| library::move_one(&path, &dest_dir))
        .collect()
}

/// 下载一个「素材」文件（目前只有封面缩略图）到指定路径。
///
/// 为什么不复用 `download_video`：那条路会**进下载队列、受并发上限约束、按
/// download_id 一路 emit 进度事件**。封面是元数据的附属物，塞进队列的话
/// 用户会在离线缓存页看到一堆「封面.jpg 下载中」，而 `src/core/downloads.ts`
/// 的全局监听还会拿它的 download_id 去 `updateDownloadProgress`（更新 0 行）。
/// 所以这里是一条完全独立的、静默的一次性请求：
///
///   · 不碰 `DOWNLOAD_QUEUE` / `ACTIVE_DOWNLOADS`，不 emit 任何事件；
///   · 目标文件已存在且看着像张图就直接返回，不重复下载（封面基本不变，
///     同一视频重下时不该为一张缩略图再跑一遍网络）；
///   · 用 `download_client()` 而不是 `api_client()` —— 后者 30 秒总超时会掐断。
#[tauri::command]
async fn download_asset(url: String, file_path: String) -> Result<String, String> {
    let path = Path::new(&file_path);

    // 已经下过就直接交差。判据不止「存在」：上一轮可能留下一张 403 的 HTML，
    // 那玩意儿大小也过得了 >0 的检查，落地之后前端拿到的是一个打不开的封面。
    if path.is_file() {
        let existing = std::fs::metadata(path).map(|m| m.len()).unwrap_or(0);
        if existing >= MIN_ASSET_BYTES && !crate::library::looks_like_error_body(path) {
            return Ok(file_path);
        }
        // 太小或明显是错误页：删掉重下，别让坏文件永久占据这个位置。
        let _ = std::fs::remove_file(path);
    }

    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)
            .map_err(|e| errors::detail(errors::E_CREATE_DIR, format!("创建目录失败: {e}")))?;
    }

    // UA / Referer 都按请求给：封面来自 `i.iwara.tv`，缺 Referer 时 CDN 会回 403，
    // 拿到的就是一张错误页图片（体积几百字节，肉眼在列表里只表现为裂图）。
    let client = crate::network::download_client()?;
    let response = client
        .get(&url)
        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
        .header("Referer", "https://www.iwara.tv/")
        .header("Accept", "image/avif,image/webp,image/png,image/jpeg,image/*;q=0.8,*/*;q=0.5")
        .send()
        .await
        .map_err(|e| errors::detail(errors::E_ASSET_REQUEST, format!("请求失败: {e}")))?;

    let status = response.status();
    if status != wreq::StatusCode::OK {
        return Err(errors::detail(
            errors::E_ASSET_HTTP_STATUS,
            format!("服务器返回 {}，没拿到封面图", status.as_u16()),
        ));
    }

    let bytes = response
        .bytes()
        .await
        .map_err(|e| errors::detail(errors::E_READ_ASSET, format!("读取封面数据失败: {e}")))?;

    if (bytes.len() as u64) < MIN_ASSET_BYTES {
        return Err(errors::detail(
            errors::E_ASSET_TOO_SMALL,
            format!("封面只有 {} 字节，不像一张图（多半是错误页）", bytes.len()),
        ));
    }

    // 落盘前先按文件头认一遍：Cloudflare 的挑战页、代理的 JSON 报错都是
    // HTTP 200，只有嗅探才分得出来。这里不复用 `looks_like_error_body`
    // ——它要的是磁盘上的文件，而我们手里只有内存里的字节。
    let head = &bytes[..bytes.len().min(64)];
    let is_text = head
        .first()
        .map(|b| *b == b'<' || *b == b'{' || *b == b'[')
        .unwrap_or(true);
    if is_text {
        return Err(errors::code(errors::E_ASSET_NOT_IMAGE));
    }

    std::fs::write(path, &bytes)
        .map_err(|e| errors::detail(errors::E_WRITE_FILE, format!("写入封面失败: {e}")))?;

    // 写完再审一遍磁盘上的东西：字节校验通过不代表能打开，缺一个字节的 JPEG
    // 同样会让 <img> 裂掉。这一步很便宜（只读文件头 64 字节）。
    if crate::library::looks_like_error_body(path) {
        let _ = std::fs::remove_file(path);
        return Err(errors::code(errors::E_ASSET_INVALID));
    }

    Ok(file_path)
}

/// 本地文件要用的播放地址。前端拼 `<video src>` 时用。
///
/// 拿到 0 说明转发服务还没起来，前端应该先 `await ensureProxyPort()`。
#[tauri::command]
fn local_file_url(path: String) -> Result<String, String> {
    let port = stream_proxy::port();
    if port == 0 {
        return Err(errors::code(errors::E_PROXY_NOT_READY));
    }
    Ok(format!(
        "http://127.0.0.1:{}/local?path={}",
        port,
        urlencode(&path)
    ))
}

/// 把错误日志文本另存到用户选的目录里，返回完整路径。
///
/// 文件名由 Rust 自己生成（`hiwara-errors-<epoch>.log`），前端只传目录，
/// 不传任意目标路径 —— 这样这条命令不会被拿去覆盖别的文件。
/// 与 download_asset 同一信任模型（自家前端从 SAF/系统对话框拿到的目录）。
/// 复用现有 E_CREATE_DIR / E_WRITE_FILE 两个码，不新增码、不动 24 份 locale 错误表。
#[tauri::command]
fn save_error_log(directory: String, content: String) -> Result<String, String> {
    let dir = std::path::Path::new(&directory);
    std::fs::create_dir_all(dir)
        .map_err(|e| errors::detail(errors::E_CREATE_DIR, format!("创建目录失败: {e}")))?;

    let epoch = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let path = dir.join(format!("hiwara-errors-{epoch}.log"));

    std::fs::write(&path, content.as_bytes())
        .map_err(|e| errors::detail(errors::E_WRITE_FILE, format!("写入日志失败: {e}")))?;

    Ok(path.to_string_lossy().into_owned())
}

/// 极简百分号编码 —— 只保留 RFC 3986 的 unreserved。
fn urlencode(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for byte in input.as_bytes() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(*byte as char);
            }
            _ => out.push_str(&format!("%{:02X}", byte)),
        }
    }
    out
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let app = tauri::Builder::default()
        .setup(|app| {
            let handle = app.handle().clone();

            // 本地视频转发服务必须**第一个**起，而且不能被任何网络探测挡住。
            //
            // 曾经的写法是「先探测代理 + 验系统 DNS，再起转发服务」，两条 spawn 独立
            // 但都在同一个 runtime 上：代理探测最坏要试十几个端口、每个都等满超时，
            // 转发服务就被推迟了。而前端 `ensureProxyPort()` 只等 3 秒 —— 一旦超时，
            // 前端拿到的端口永久是 0，`proxiedStream()` 会静默退回直连 CDN，播放
            // 必然失败，界面还只显示「加载失败」，完全看不出原因。
            //
            // 起服务只是 `TcpListener::bind`，微秒级，先做它零成本。
            let boot_handle = handle;
            tauri::async_runtime::spawn(async move {
                if let Err(exc) = stream_proxy::start().await {
                    eprintln!("本地视频转发服务启动失败: {}", exc);
                }

                // 队列恢复必须等端口就绪：上次的下载地址都是
                // `http://127.0.0.1:<旧端口>/stream?...`，端口换了就得改写，
                // 否则续传会连到一个不存在的服务上，直接失败。
                let restored = restore_queue(&boot_handle);
                if restored > 0 {
                    eprintln!("[download] 已恢复 {restored} 个未完成的下载任务");
                }
            });

            // 网络自检放在后面，慢慢来也来得及：它的结论只影响「走代理还是直连」
            // 与「优先快照还是 DoT」，不阻塞播放链路。
            //
            // 次序：① 先看有没有现成代理（有就整个走它，又快又不用猜）
            //      ② 拉 GitHub 上的边缘主机快照，灌进 DNS 缓存
            //         （省掉逐台现查 DoT 的几秒等待）
            //      ③ 打印一条自检结论，方便排查
            tauri::async_runtime::spawn(async {
                proxy::detect().await;

                match snapshot::load().await {
                    Ok(loaded) => eprintln!(
                        "[net] 快照已载入：{} 台边缘主机 + {} 个接口地址（来源 {}）",
                        loaded.hosts, loaded.api, loaded.mirror
                    ),
                    Err(e) => eprintln!("[net] 快照不可用（{e}），全部走 DoT"),
                }

                let probe = resolver::describe_resolution("api.iwara.tv").await;
                eprintln!("[net] {probe}");
            });
            Ok(())
        })
        // 日志插件放在最前面，才能接住后续插件初始化阶段的输出。
        // 对现在的代码零侵入：既有的 eprintln! 仍照原样工作，
        // 以后想改成 log::info! 也不用再动插件链。
        //
        // 级别钉死在 Info：插件默认是 Trace，而 wry/sqlx/hyper 这些依赖都会往
        // log 里打字，Trace 会把输出刷爆，在手机上等于白白耗电。
        //
        // **只留 Stdout，显式清掉默认的 LogDir 目标**。原因不是省那点空间，而是
        // 启动可靠性：`acquire_logger` 里的 `app_handle.path().app_log_dir()?` 一旦
        // 失败（Android 上日志目录不可写、或 app_log_dir 按 identifier 拼出来的路径
        // 被 ROM 的存储策略挡掉），`?` 会让插件的 setup 返回 Err —— 那是**整个应用
        // 起不来**，而不是丢几条日志。Stdout 在 Android 上本来就走 logcat
        // （`cfg(target_os = "android")` 分支是 android_logger::log），adb logcat
        // 照样能看；桌面端仍进终端。用文件换这点便利不值得拿启动成功率去赌。
        .plugin(
            tauri_plugin_log::Builder::new()
                .level(tauri_plugin_log::log::LevelFilter::Info)
                .clear_targets()
                .target(tauri_plugin_log::Target::new(
                    tauri_plugin_log::TargetKind::Stdout,
                ))
                .build(),
        )
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_http::init())
        .plugin(tauri_plugin_sql::Builder::new().build())
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_process::init())
        .plugin(tauri_plugin_opener::init())
        .plugin(tauri_plugin_device::init())
        .plugin(tauri_plugin_mwebview::init())
        .invoke_handler(tauri::generate_handler![
            greet,
            test,
            download_video,
            cancel_download,
            pause_download,
            resume_download,
            unpause_download,
            set_download_concurrency,
            is_downloading,
            is_paused,
            get_active_downloads,
            get_download_count,
            get_queue_length,
            get_queue_position,
            remove_file,
            is_in_queue,
            send_https_request,
            get_https_request,
            post_https_request,
            delete_https_request,
            send_https_request_binary,
            // 图片二进制专用：走 tauri::ipc::Response 回原始字节，跳过 JSON 数字数组。
            // 用全路径写，避免再动上面 use network::{...} 的名单。
            network::fetch_media_bytes,
            local_proxy_port,
            network_status,
            reset_dns_cache,
            storage_status,
            open_storage_settings,
            scan_local_videos,
            check_local_file,
            check_local_files,
            move_local_files,
            local_file_url,
            download_asset,
            save_error_log,
            set_local_roots,
            inject_webview_script,
            inject_webview_initialization_script
        ])
        .build(tauri::generate_context!())
        .expect("error while building tauri application");

    // 退出前把队列落盘。
    //
    // 不这么做的话，Android 上「从最近任务里划掉」或系统回收就是彻底失忆：
    // 下载到一半的文件留在磁盘上，队列却没了，前端下次打开只能当成孤儿重下。
    app.run(|app_handle, event| {
        if matches!(
            event,
            tauri::RunEvent::ExitRequested { .. } | tauri::RunEvent::Exit
        ) {
            save_queue(app_handle);
        }
    });
}

#[tauri::command]
fn greet(name: &str) -> String {
    format!("Hello, {}! You've been greeted from Rust!", name)
}

#[tauri::command]
fn test() -> String {
    "RUST\u{4ee3}\u{7801}\u{6d4b}\u{8bd5}".to_string()
}

// ===========================================================================
// 单测：只覆盖 `lib.rs` 里**不依赖 Tauri 运行时**的纯函数。
//
// 这个文件里绝大部分逻辑都缠在 `AppHandle` / 全局 `Mutex` / 真实网络与文件系统上，
// 拿不到 AppHandle 就没法测。所以下面只挑真正纯的那几个：
//   · `human_bytes`     —— 进度文案的唯一格式化入口
//   · `urlencode`       —— 本地转发 URL 的 path 编码（编错就是 404 或路径穿越）
//   · `rebase_local_url`—— 续传/重下时把上一次跑出来的端口纠回当前端口
//   · `resolve_file_path` —— 落盘时防覆盖（重名要能生成 `.1` / `.2`）
//
// 刻意不测 `effective_concurrency` / `remember_concurrency`：它们读写的是进程级
// `static MAX_CONCURRENT`，多个测试并行跑会互相污染，而 cargo test 默认多线程。
// ===========================================================================
#[cfg(test)]
mod tests {
    use super::{human_bytes, rebase_local_url, resolve_file_path, urlencode};

    #[test]
    fn human_bytes_keeps_raw_bytes_below_one_kib() {
        assert_eq!(human_bytes(0), "0 B");
        assert_eq!(human_bytes(1), "1 B");
        // 1023 必须还是 B —— 差一就跳到 "1.0 KB" 会让「不到 1 KB」的进度看起来像下完了
        assert_eq!(human_bytes(1023), "1023 B");
    }

    #[test]
    fn human_bytes_switches_unit_at_each_step() {
        assert_eq!(human_bytes(1024), "1.0 KB");
        assert_eq!(human_bytes(1536), "1.5 KB");
        assert_eq!(human_bytes(1024 * 1024), "1.0 MB");
        assert_eq!(human_bytes(1024 * 1024 * 1024), "1.0 GB");
        // 超过 GB 不再进位（UNITS 只有 4 档），继续用 GB 表示
        assert_eq!(human_bytes(2 * 1024 * 1024 * 1024), "2.0 GB");
    }

    #[test]
    fn urlencode_passes_unreserved_characters_through() {
        assert_eq!(urlencode("aZ09-_.~"), "aZ09-_.~");
        assert_eq!(urlencode(""), "");
    }

    #[test]
    fn urlencode_percent_encodes_everything_else() {
        assert_eq!(urlencode(" "), "%20");
        assert_eq!(urlencode("/"), "%2F");
        assert_eq!(urlencode("?"), "%3F");
        assert_eq!(urlencode("#"), "%23");
        assert_eq!(urlencode("&"), "%26");
        // 十六进制必须大写，否则同一个路径会生成两种 URL，缓存键对不上
        assert_eq!(urlencode("\u{7f}"), "%7F");
        // 多字节字符按 UTF-8 逐字节编码（"中" = E4 B8 AD）
        assert_eq!(urlencode("\u{4e2d}"), "%E4%B8%AD");
    }

    #[test]
    fn rebase_local_url_rewrites_only_the_port_of_local_urls() {
        // 本地转发地址：端口换成当前端口，path 与 query 原样保留
        assert_eq!(
            rebase_local_url("http://127.0.0.1:1234/stream?url=https%3A%2F%2Fx", 5678),
            "http://127.0.0.1:5678/stream?url=https%3A%2F%2Fx"
        );
        // 远端地址一个字节都不能动（它要直连 CDN，改端口等于改目标）
        assert_eq!(
            rebase_local_url("https://cdn.iwara.tv/video/abc/index.m3u8", 5678),
            "https://cdn.iwara.tv/video/abc/index.m3u8"
        );
    }

    #[test]
    fn rebase_local_url_is_noop_when_port_is_zero() {
        // 端口 0 = 转发服务还没起来，此时改端口只会得到必然连不上的地址
        assert_eq!(
            rebase_local_url("http://127.0.0.1:1234/local?path=x", 0),
            "http://127.0.0.1:1234/local?path=x"
        );
    }

    #[test]
    fn rebase_local_url_returns_input_when_unparsable() {
        assert_eq!(rebase_local_url("not a url at all", 5678), "not a url at all");
    }

    #[test]
    fn resolve_file_path_returns_path_when_nothing_exists() {
        let dir = std::env::temp_dir().join("hiwara_resolve_empty");
        let _ = std::fs::create_dir_all(&dir);
        let target = dir.join("movie.mp4");
        let _ = std::fs::remove_file(&target);
        // 不存在的路径原样返回（不能凭空加 .1）
        assert_eq!(resolve_file_path(&target.to_string_lossy()), target.to_string_lossy());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn resolve_file_path_appends_index_before_extension() {
        let dir = std::env::temp_dir().join("hiwara_resolve_existing");
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let target = dir.join("movie.mp4");
        std::fs::write(&target, b"x").unwrap();

        // 已存在 → 生成 movie.1.mp4（序号插在扩展名之前，不是 movie.mp4.1）
        let first = resolve_file_path(&target.to_string_lossy());
        assert_eq!(first, dir.join("movie.1.mp4").to_string_lossy());
        assert!(!std::path::Path::new(&first).exists());

        // 再占一个 → 应该是 movie.2.mp4
        std::fs::write(&first, b"x").unwrap();
        let second = resolve_file_path(&target.to_string_lossy());
        assert_eq!(second, dir.join("movie.2.mp4").to_string_lossy());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn resolve_file_path_handles_files_without_extension() {
        let dir = std::env::temp_dir().join("hiwara_resolve_noext");
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let target = dir.join("noext");
        std::fs::write(&target, b"x").unwrap();

        let resolved = resolve_file_path(&target.to_string_lossy());
        assert_eq!(resolved, dir.join("noext.1").to_string_lossy());

        let _ = std::fs::remove_dir_all(&dir);
    }

    // ---- 队列调度（pick_start_candidates）----
    //
    // 这几个测试针对的是「假完成 / 卡队列 / 超并发」三件真实踩过的事：
    // 队列调度一旦算错，表现是「点了下载但一直 0%」或者「同时跑了 6 个下载」，
    // 而这在真机上很难复现、更难定位。纯函数化之后就能钉死这些不变量。

    fn task(id: &str, paused: bool, cancelled: bool) -> super::DownloadTask {
        super::DownloadTask {
            url: format!("https://example.test/{id}"),
            file_path: format!("/tmp/{id}.mp4"),
            download_id: id.to_string(),
            paused,
            cancelled,
        }
    }

    fn active_of(ids: &[&str]) -> std::collections::HashSet<String> {
        ids.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn pick_starts_in_queue_order() {
        // 队列位置即优先级：必须严格按顺序取，不能因为 HashSet 迭代顺序而乱
        let queue = vec![task("a", false, false), task("b", false, false), task("c", false, false)];
        let picked = super::pick_start_candidates(&queue, &active_of(&[]), 2);
        assert_eq!(picked, vec!["a".to_string(), "b".to_string()]);
    }

    #[test]
    fn pick_skips_paused_and_cancelled_without_consuming_a_slot() {
        // 暂停/取消的项如果占掉槽位，用户会看到「并发是 2，但只有一个在跑，
        // 队列里明明还有可下载的」—— 所以 continue 必须在扣槽位之前
        let queue = vec![
            task("a", true, false),
            task("b", false, true),
            task("c", false, false),
            task("d", false, false),
        ];
        let picked = super::pick_start_candidates(&queue, &active_of(&[]), 2);
        assert_eq!(picked, vec!["c".to_string(), "d".to_string()]);
    }

    #[test]
    fn pick_never_reselects_an_already_active_task() {
        // 重复 spawn 同一个 download_id 会让同一个文件被两个任务同时写，
        // 表现是文件内容交错、完整性检查永远不过
        let queue = vec![task("a", false, false), task("b", false, false)];
        let picked = super::pick_start_candidates(&queue, &active_of(&["a"]), 2);
        assert_eq!(picked, vec!["b".to_string()]);
    }

    #[test]
    fn pick_respects_remaining_slots() {
        // 上限 3、已有 2 个在跑 → 这一轮只能再起 1 个
        let queue = vec![task("a", false, false), task("b", false, false), task("c", false, false)];
        let picked = super::pick_start_candidates(&queue, &active_of(&["x", "y"]), 3);
        assert_eq!(picked, vec!["a".to_string()]);
    }

    #[test]
    fn pick_returns_nothing_when_slots_are_full() {
        // 并发已满：必须返回空，且不能因为 saturating_sub 下溢而算出巨大的 slots
        let queue = vec![task("a", false, false)];
        let picked = super::pick_start_candidates(&queue, &active_of(&["x", "y"]), 2);
        assert!(picked.is_empty());

        // 活跃数超过上限（用户把并发从 5 调到 2，而 5 个还在跑）同样不能启动新的
        let picked = super::pick_start_candidates(&queue, &active_of(&["x", "y", "z"]), 2);
        assert!(picked.is_empty());
    }

    #[test]
    fn pick_handles_empty_queue() {
        assert!(super::pick_start_candidates(&[], &active_of(&[]), 4).is_empty());
    }

    // ---- 落盘后字节校验（check_download_size）----
    //
    // 这一组直接对应上一轮修的那个「假完成」故障：几百字节的文件被报成下载完成。
    // 当时的三处成因之一就是这里「EOF 即成功、从不比对总长」。

    const VIDEO_MIN: u64 = super::MIN_VIDEO_BYTES;
    const IMAGE_MIN: u64 = super::MIN_IMAGE_BYTES;

    #[test]
    fn size_check_accepts_exact_match() {
        assert_eq!(super::check_download_size(8_000_000, 8_000_000, VIDEO_MIN, false), Ok(8_000_000));
    }

    #[test]
    fn size_check_rejects_upstream_cut_without_content_length() {
        // 最关键的一条：上游提前断流时 total 常常是 0（没收到 Content-Length）。
        // 旧逻辑只比「相等」，0 和几百字节的相等关系根本不存在 —— 直接报成功。
        let err = super::check_download_size(300, 0, VIDEO_MIN, false).unwrap_err();
        assert!(super::errors::is(&err, super::errors::E_DOWNLOAD_TRUNCATED), "实际: {err}");
    }

    #[test]
    fn size_check_rejects_short_file_even_when_total_is_unknown() {
        let err = super::check_download_size(VIDEO_MIN - 1, 0, VIDEO_MIN, false).unwrap_err();
        assert!(super::errors::is(&err, super::errors::E_DOWNLOAD_TRUNCATED), "实际: {err}");
        // 正好到门槛就算过（边界值不能被差一判掉）
        assert!(super::check_download_size(VIDEO_MIN, 0, VIDEO_MIN, false).is_ok());
    }

    #[test]
    fn size_check_reports_incomplete_when_smaller_than_claimed() {
        // 有 Content-Length 但没下满：截断 / 写盘失败 / 磁盘满
        let err = super::check_download_size(5_000_000, 8_000_000, VIDEO_MIN, false).unwrap_err();
        assert!(super::errors::is(&err, super::errors::E_DOWNLOAD_INCOMPLETE), "实际: {err}");
    }

    #[test]
    fn size_check_reports_incomplete_when_file_grew() {
        // 比声称的更大同样算不完整（上一轮踩过：曾经只判 `<`，把这种情况当成功）
        let err = super::check_download_size(9_000_000, 8_000_000, VIDEO_MIN, false).unwrap_err();
        assert!(super::errors::is(&err, super::errors::E_DOWNLOAD_INCOMPLETE), "实际: {err}");
    }

    #[test]
    fn size_check_backfills_total_when_upstream_omitted_it() {
        // 没给总长且文件够大 → 用实际大小当总长，否则前端进度条永远算不出 100%
        assert_eq!(super::check_download_size(8_000_000, 0, VIDEO_MIN, false), Ok(8_000_000));
    }

    #[test]
    fn size_check_uses_the_stricter_image_floor_for_images() {
        // 插画门槛低得多：2 KB 的 JPEG 合法，但同样的体积当视频就是垃圾
        assert!(super::check_download_size(2048, 0, IMAGE_MIN, true).is_ok());
        assert!(super::check_download_size(2048, 0, VIDEO_MIN, false).is_err());
        // 图片侧比自己的门槛还小照样拒
        assert!(super::check_download_size(IMAGE_MIN - 1, 0, IMAGE_MIN, true).is_err());
    }
}
