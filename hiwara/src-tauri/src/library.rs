//! 本地缓存文件库：扫描、完整性检查、批量移动。
//!
//! 为什么需要独立于数据库：
//!   * 用户可能重装过 App、换过下载目录，磁盘上留着一堆数据库里没有记录的文件
//!     （「孤儿文件」）。这些文件本身是好的，不该被当成不存在。
//!   * 反过来，数据库里记着「已完成」的文件也可能被外部删掉、被清理软件截断，
//!     播放时才发现打不开。所以要有一次真实的大小核对。
//!
//! 完整性判据刻意做得便宜：只比文件大小与数据库记录的 `file_size`，外加一次
//! 64 字节的文件头嗅探，不做哈希。视频动辄几百 MB，全量哈希既慢又费电；而截断、
//! 空文件、错误页落盘这几种最常见的损坏，大小 + 文件头就够发现了。

use std::io::Read;
use std::path::{Path, PathBuf};

use serde::Serialize;

use crate::errors;
use crate::storage;

/// 扫描到的一个视频文件。
#[derive(Debug, Clone, Serialize)]
pub struct LocalFile {
    /// 绝对路径
    pub path: String,
    /// 文件名（含扩展名）
    pub name: String,
    /// 字节数
    pub size: u64,
    /// 修改时间（Unix 秒）；取不到是 0
    pub modified: u64,
}

/// 完整性检查结论。
#[derive(Debug, Clone, Serialize)]
pub struct Integrity {
    pub path: String,
    /// `ok` / `missing` / `empty` / `truncated` / `size_mismatch` / `unreadable` / `not_video`
    pub verdict: String,
    /// 磁盘上的实际大小；文件不存在是 0
    pub actual: u64,
    /// 期望大小（数据库记录的）；未知是 0
    pub expected: u64,
    /// 给用户看的一句话
    pub detail: String,
}

/// 递归扫描目录下的视频文件。
///
/// 只往下一层子目录探（`Movies/iwara` 这种结构通常不深），避免在用户误选了
/// `/storage/emulated/0` 时把整个手机翻一遍 —— 那种情况扫描本身就是灾难。
pub fn scan(dir: &str, max_depth: usize) -> Result<Vec<LocalFile>, String> {
    let root = Path::new(dir);
    if !root.is_dir() {
        return Err(errors::detail(errors::E_DIR_NOT_FOUND, format!("目录不存在：{dir}")));
    }

    let mut found = Vec::new();
    walk(root, 0, max_depth, &mut found);
    // 新的排前面，和离线缓存页的排序习惯一致。
    found.sort_by(|a, b| b.modified.cmp(&a.modified).then_with(|| a.name.cmp(&b.name)));
    Ok(found)
}

/// 哪些目录名不要往下走。
///
/// 用户把扫描根设成 `/storage/emulated/0` 时，按 README 说的「只在深度 2 以内」照样会
/// 撞上这些：`.thumbnails`（系统缩略图缓存，几万个小文件）、`Android/data` 与
/// `Android/obb`（App 私有区，读一个 entry 都要过 SELinux）、`LOST.DIR`（分区损坏
/// 恢复出来的垃圾）。它们里面不可能有我们认的视频，但每进一个都要一次 `read_dir`
/// + 每项一次 `stat`，在手机上就是几秒的白等。
///
/// 只过滤**目录**，文件不过滤 —— 文件名以 `.` 开头也可能是个正常视频，
/// 拦下来没有收益。
fn is_skipped_dir(name: &str) -> bool {
    if name.starts_with('.') {
        return true;
    }
    name.eq_ignore_ascii_case("android")
        || name.eq_ignore_ascii_case("lost.dir")
        || name.eq_ignore_ascii_case("lost+found")
}

fn walk(dir: &Path, depth: usize, max_depth: usize, out: &mut Vec<LocalFile>) {
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        let Ok(meta) = entry.metadata() else {
            continue;
        };
        if meta.is_dir() {
            // 系统/隐藏目录整棵子树都不进（见 is_skipped_dir）。
            let skip = path
                .file_name()
                .and_then(|name| name.to_str())
                .map(is_skipped_dir)
                .unwrap_or(false);
            if !skip && depth < max_depth {
                walk(&path, depth + 1, max_depth, out);
            }
            continue;
        }
        if !storage::is_video(&path) {
            continue;
        }
        let modified = meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
            .map(|d| d.as_secs())
            .unwrap_or(0);
        out.push(LocalFile {
            path: path.to_string_lossy().to_string(),
            name: path
                .file_name()
                .and_then(|n| n.to_str())
                .unwrap_or("")
                .to_string(),
            size: meta.len(),
            modified,
        });
    }
}

/// 低于这个大小的「视频」不可能是真的视频，直接判不完整。
///
/// 拿它兜住「记录里没有期望大小」的情况：以前 `expected == 0` 时任何非空文件
/// 都判 `ok`，于是上游断流写下的几百字节文件永远显示「已完成」。真实视频哪怕
/// 只有几秒也远超 64 KB。
const MIN_PLAUSIBLE_VIDEO_BYTES: u64 = 64 * 1024;

/// 图片的对应下限。插画下载也进这张表（见 `storage::IMAGE_EXTS` 的说明），
/// 拿视频的 64 KB 卡会把缩略图、小尺寸插画全判成坏文件。
const MIN_PLAUSIBLE_IMAGE_BYTES: u64 = 512;

/// 文件头嗅探结论。
///
/// 带 `PartialEq` 是为了能在单元测试里直接 `assert_eq!`；`Copy` 是因为它被当作
/// 值传来传去，没有堆上的东西。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum HeadKind {
    /// 认得出的视频容器
    Video,
    /// 认得出的图片容器
    Image,
    /// 认出来了，但不是视频（多半是下载到了错误页 / JSON 报错）
    NotVideo(&'static str),
    /// 字节太少，连容器头都不完整
    TooShort,
}

/// 读文件头，判断它到底是不是一个视频容器。
///
/// 这一步很便宜（只读 64 字节），但能挡掉一整类问题：Cloudflare 的 403 页面、
/// 代理返回的 JSON 错误体、`<html>` 挑战页 —— 它们都会被当成「下载成功」写进
/// 缓存目录，只有靠嗅探才能发现。
fn sniff_head(path: &Path) -> HeadKind {
    let mut file = match std::fs::File::open(path) {
        Ok(f) => f,
        Err(_) => return HeadKind::TooShort,
    };
    let mut buf = [0u8; 64];
    let filled = match file.read(&mut buf) {
        Ok(n) => n,
        Err(_) => return HeadKind::TooShort,
    };
    sniff_head_bytes(&buf[..filled])
}

/// 判断逻辑的纯字节版：只吃「文件头前若干个字节」，不碰文件系统。
///
/// 拆出来是为了能测 —— 这套魔数表是全仓最容易写错顺序的地方（`ftyp` 的 brand
/// 分流、HTML 与 `#EXTM3U` 的先后），以前一条测试都没有，改一个判断顺序没人能
/// 发现。`sniff_head` 只负责开文件读 64 字节，判定全在这里。
fn sniff_head_bytes(head: &[u8]) -> HeadKind {
    if head.len() < 12 {
        return HeadKind::TooShort;
    }

    // MP4 / MOV / M4V / 3GP：第 4 字节起是 `ftyp` box
    //
    // 但 ISO-BMFF 这个家族里还混着 AVIF / HEIC 这类**图片**，它们的 brand 摆在
    // 第 8..12 字节，所以必须先按 brand 分辨，再落到「一律当视频」的兜底。
    if &head[4..8] == b"ftyp" {
        let brand = &head[8..12];
        if brand == b"avif" || brand == b"avis" || brand == b"heic" || brand == b"heix" || brand == b"mif1" {
            return HeadKind::Image;
        }
        return HeadKind::Video;
    }
    // Matroska / WebM 的 EBML 头
    if head[..4] == [0x1A, 0x45, 0xDF, 0xA3] {
        return HeadKind::Video;
    }
    // FLV
    if &head[..3] == b"FLV" {
        return HeadKind::Video;
    }
    // AVI：RIFF....AVI␠
    if &head[..4] == b"RIFF" && head.len() >= 12 && &head[8..12] == b"AVI " {
        return HeadKind::Video;
    }
    // ASF / WMV
    if head[..4] == [0x30, 0x26, 0xB2, 0x75] {
        return HeadKind::Video;
    }
    // MPEG-PS 的 pack start code
    if head[..4] == [0x00, 0x00, 0x01, 0xBA] {
        return HeadKind::Video;
    }
    // ---- 图片容器：插画下载跟视频共用同一张缓存表 ----
    //
    // 这一段必须排在 MPEG-TS 之前。`GIF87a` / `GIF89a` 的首字节是 'G' == 0x47，
    // 正好等于 TS 的同步字节；旧顺序下每个 GIF 都被 TS 分支吃掉判成 `Video`
    // （缓冲区只有 64 字节，永远凑不满 189，第二个同步字节校验也就形同虚设）。
    // 两者首字节之外再无交集（JPEG 0xFF / PNG 0x89 / RIFF / BM 都不是 0x47），
    // 所以只把图片块前移，不影响其它格式的判定。
    //
    // JPEG：SOI 标记
    if head[..3] == [0xFF, 0xD8, 0xFF] {
        return HeadKind::Image;
    }
    // PNG
    if head[..8] == [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A] {
        return HeadKind::Image;
    }
    // GIF87a / GIF89a
    if &head[..6] == b"GIF87a" || &head[..6] == b"GIF89a" {
        return HeadKind::Image;
    }
    // WebP：RIFF....WEBP
    if &head[..4] == b"RIFF" && &head[8..12] == b"WEBP" {
        return HeadKind::Image;
    }
    // BMP
    if &head[..2] == b"BM" {
        return HeadKind::Image;
    }

    // MPEG-TS：每 188 字节一个 0x47 同步字节。
    //
    // 放在图片块之后（`GIF87a` 的首字节 'G' 就是 0x47，见上）。另外注意这里的
    // 「第二个同步字节」校验在当前实现下永远不会执行 —— `sniff_head` 只读 64
    // 字节，`head.len()` 恒 ≤ 64 < 189，所以实际判据就是首字节 == 0x47。
    // 保持宽松是有意的：以 0x47 开头的其它容器没有，误判成本只是「当成视频」，
    // 而漏判会让一个能播的 TS 流被当垃圾。
    if head[0] == 0x47 && (head.len() < 189 || head[188] == 0x47) {
        return HeadKind::Video;
    }

    // 剩下的按「明显是文本」认。视频容器头不可能以这些字节开头。
    let first = head[0];
    if first == b'<' {
        // XML 声明 `<?xml` 也走这里 —— 它必然以 `<` 开头，不必单列分支
        // （曾经有一支 `starts_with(b"<?xml")`，永远不可达，已删）。
        return HeadKind::NotVideo("HTML/XML");
    }
    if first == b'{' || first == b'[' {
        return HeadKind::NotVideo("JSON");
    }
    if head.starts_with(b"#EXTM3U") {
        return HeadKind::NotVideo("HLS 播放列表");
    }

    HeadKind::TooShort
}

/// 已有文件是不是「明显不是媒体」的东西（错误页、JSON 报错、HLS 清单）。
///
/// 给下载侧续传前用：看到半截文件就带 `Range` 接着下是很危险的 —— 如果那半截
/// 其实是上次 403 留下的 HTML，服务器会安静地回 206，垃圾字节就成了文件开头。
/// 只有能确定「压根不是媒体」才返回 true，认不出的（`TooShort` / 认不出的容器头）
/// 一律当可续传，避免把正常的超大视频切成两半重下。
pub fn looks_like_error_body(path: &Path) -> bool {
    matches!(sniff_head(path), HeadKind::NotVideo(_))
}

/// 检查单个文件的完整性。
///
/// `expected` 传数据库里记录的 `file_size`，未知就传 0。
pub fn check(path: &str, expected: u64) -> Integrity {
    let p = Path::new(path);
    let meta = match std::fs::metadata(p) {
        Ok(m) => m,
        Err(e) => {
            let verdict = if e.kind() == std::io::ErrorKind::NotFound {
                "missing"
            } else {
                "unreadable"
            };
            return Integrity {
                path: path.to_string(),
                verdict: verdict.to_string(),
                actual: 0,
                expected,
                detail: if verdict == "missing" {
                    "文件不存在".to_string()
                } else {
                    format!("读不到文件信息：{e}")
                },
            };
        }
    };

    if !meta.is_file() {
        return Integrity {
            path: path.to_string(),
            verdict: "unreadable".to_string(),
            actual: 0,
            expected,
            detail: "这个路径不是普通文件".to_string(),
        };
    }

    let actual = meta.len();
    if actual == 0 {
        return Integrity {
            path: path.to_string(),
            verdict: "empty".to_string(),
            actual,
            expected,
            detail: "文件是空的（0 字节），多半是下载刚开始就中断了".to_string(),
        };
    }

    // 文件头先嗅一遍：不管有没有期望大小，落盘的都得像个视频。
    // 这一步能独立抓出「下载到了错误页」这种大小对不上的情况。
    //
    // 缓存表里不只有视频 —— 插画下载走的是同一个命令、同一张表，所以把「认得出
    // 的图片容器」也算合格，只是体积门槛按图片来。此前一律按视频判，正常的小图
    // 会被判成「下载不完整」。
    let is_image_path = storage::is_image(p);
    let min_bytes = if is_image_path {
        MIN_PLAUSIBLE_IMAGE_BYTES
    } else {
        MIN_PLAUSIBLE_VIDEO_BYTES
    };
    let head_recognized = match sniff_head(p) {
        HeadKind::Video => true,
        HeadKind::Image => true,
        HeadKind::NotVideo(kind) => {
            return Integrity {
                path: path.to_string(),
                verdict: "not_video".to_string(),
                actual,
                expected,
                detail: format!(
                    "下到的不是媒体文件（{}，{}）—— 多半是服务器/代理返回了错误页，删掉重下",
                    kind,
                    human_size(actual)
                ),
            };
        }
        // 认不出容器头可能是冷门封装，不能据此判坏；但如果体积也小得离谱，
        // 那就是「刚开头就断了」。
        HeadKind::TooShort => {
            if actual < min_bytes {
                return Integrity {
                    path: path.to_string(),
                    verdict: "truncated".to_string(),
                    actual,
                    expected,
                    detail: format!(
                        "只有 {}，连文件头都不完整 —— 下载刚开头就断了",
                        human_size(actual)
                    ),
                };
            }
            false
        }
    };

    // 期望大小未知时，只能用「像不像一个完整文件」来兜底。
    //
    // 以前这里直接返回 ok，于是上游断流写下的几百字节文件永远显示「已完成」，
    // 完整性检查也查不出来。宁可判成不确定，让用户能点重试。
    let (verdict, detail) = verdict_for(actual, expected, min_bytes, head_recognized);
    Integrity {
        path: path.to_string(),
        verdict: verdict.to_string(),
        actual,
        expected,
        detail,
    }
}

/// 「实际大小 vs 期望大小」这一段的判定，纯函数：不碰文件系统、不看文件头。
///
/// 拆出来是为了可测 —— 这里的 `expected == 0`（记录里没有大小）分支是最容易
/// 写反的地方：早先的版本对它无条件返回 `ok`，于是上游断流留下的几百字节文件
/// 永远显示「已完成」。`check()` 只负责 stat + 嗅头，把三个数喂进来。
///
/// `head_recognized` 只影响 `ok` 时的文案（认得出容器头就说得更肯定），不参与
/// 判好坏的决策 —— 认不出容器头也可能是冷门封装，不能据此判坏。
fn verdict_for(
    actual: u64,
    expected: u64,
    min_bytes: u64,
    head_recognized: bool,
) -> (&'static str, String) {
    if expected == 0 {
        if actual < min_bytes {
            return (
                "truncated",
                format!(
                    "只有 {}，远小于应有的体积 —— 下载多半中途断了，建议重下",
                    human_size(actual)
                ),
            );
        }
        let detail = if head_recognized {
            format!(
                "文件头可识别、大小 {}（没有记录可对照，仅确认容器可播）",
                human_size(actual)
            )
        } else {
            format!(
                "大小 {}，没认出的容器头（没有记录可对照，仅确认非空）",
                human_size(actual)
            )
        };
        return ("ok", detail);
    }

    if actual < expected {
        return (
            "truncated",
            format!(
                "只下到 {}，少了 {} —— 补下这一段就能继续用",
                human_size(actual),
                human_size(expected - actual)
            ),
        );
    }

    if actual > expected {
        return (
            "size_mismatch",
            format!(
                "比记录大 {}（记录 {}，实际 {}）—— 可能是续传时重复写入，建议重新下载",
                human_size(actual - expected),
                human_size(expected),
                human_size(actual)
            ),
        );
    }

    ("ok", format!("大小一致（{}）", human_size(actual)))
}

/// 批量移动的结果。
#[derive(Debug, Clone, Serialize)]
pub struct MoveOutcome {
    pub from: String,
    pub to: String,
    pub ok: bool,
    pub detail: String,
}

/// 把一个文件搬到目标目录。
///
/// 同卷优先 `rename`（瞬时、不耗流量）；跨卷会退化成复制 + 删除，这里显式
/// 处理这种情况，因为 `/storage/emulated/0` 与内部存储经常不在同一文件系统。
///
/// 目标目录已有同名文件时**不覆盖**，自动改名加 `_1`、`_2`…… —— 用户要的是
/// 「搬过去」，不是「把旧的顶掉」。
pub fn move_one(from: &str, dest_dir: &str) -> MoveOutcome {
    let src = PathBuf::from(from);
    if !src.is_file() {
        return MoveOutcome {
            from: from.to_string(),
            to: String::new(),
            ok: false,
            detail: "源文件不存在".to_string(),
        };
    }

    let dest_root = PathBuf::from(dest_dir);
    if std::fs::create_dir_all(&dest_root).is_err() {
        return MoveOutcome {
            from: from.to_string(),
            to: String::new(),
            ok: false,
            detail: "创建目标目录失败（可能是没有存储权限）".to_string(),
        };
    }

    let dest = unique_target(&dest_root, &src);

    // 先试 rename（同卷瞬时）。
    if std::fs::rename(&src, &dest).is_ok() {
        return MoveOutcome {
            from: from.to_string(),
            to: dest.to_string_lossy().to_string(),
            ok: true,
            detail: "已移动".to_string(),
        };
    }

    // 跨卷：复制再删。这里不检查剩余空间，复制失败会如实报错。
    match std::fs::copy(&src, &dest) {
        Ok(_) => {
            if std::fs::remove_file(&src).is_err() {
                return MoveOutcome {
                    from: from.to_string(),
                    to: dest.to_string_lossy().to_string(),
                    ok: true,
                    detail: "已复制到目标位置，但删除原文件失败（两份都在）".to_string(),
                };
            }
            MoveOutcome {
                from: from.to_string(),
                to: dest.to_string_lossy().to_string(),
                ok: true,
                detail: "已移动（跨存储）".to_string(),
            }
        }
        Err(e) => MoveOutcome {
            from: from.to_string(),
            to: String::new(),
            ok: false,
            detail: format!("复制失败：{e}"),
        },
    }
}

/// 在目标目录里找一个不冲突的文件名。
fn unique_target(dir: &Path, src: &Path) -> PathBuf {
    let stem = src.file_stem().and_then(|s| s.to_str()).unwrap_or("file");
    let ext = src
        .extension()
        .and_then(|e| e.to_str())
        .map(|e| format!(".{e}"))
        .unwrap_or_default();

    let direct = dir.join(format!("{stem}{ext}"));
    if !direct.exists() {
        return direct;
    }

    for i in 1..10000 {
        let candidate = dir.join(format!("{stem}_{i}{ext}"));
        if !candidate.exists() {
            return candidate;
        }
    }
    direct
}

fn human_size(bytes: u64) -> String {
    const UNITS: [&str; 5] = ["B", "KB", "MB", "GB", "TB"];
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

/// 从路径里取扩展名对应的大致 MIME，供本地播放用。
pub fn mime_for(path: &str) -> &'static str {
    match Path::new(path)
        .extension()
        .and_then(|e| e.to_str())
        .unwrap_or("")
        .to_ascii_lowercase()
        .as_str()
    {
        "webm" => "video/webm",
        "mkv" => "video/x-matroska",
        "mov" => "video/quicktime",
        "avi" => "video/x-msvideo",
        "flv" => "video/x-flv",
        "3gp" => "video/3gpp",
        "m4v" => "video/x-m4v",
        "mpg" | "mpeg" => "video/mpeg",
        "ts" => "video/mp2t",
        "wmv" => "video/x-ms-wmv",
        _ => "video/mp4",
    }
}

// ---------------------------------------------------------------------------
// 单元测试
//
// 这一批只测**纯逻辑**：魔数判定（`sniff_head_bytes`）、错误页判定、目录过滤、
// 以及「实际/期望大小 → verdict」的判定表。不碰网络、不需要 AppHandle、不依赖
// Android 路径。
//
// 有两处会真实落盘（`sniff_head` / `looks_like_error_body` 的签名收 `&Path`，
// 没法绕开）：只在系统临时目录里写几个几十字节的小文件，用完立刻删。相比「不测
// 这两个函数」的代价，这点副作用可以接受 —— 它们是整个下载链路的守门人。
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU32, Ordering};

    /// 把一段前缀补零到 64 字节，模拟 `sniff_head` 读到的缓冲区。
    fn pad(prefix: &[u8]) -> Vec<u8> {
        let mut buf = prefix.to_vec();
        buf.resize(64, 0);
        buf
    }

    /// MP4 系列：`....ftyp<brand>`。
    fn ftyp(brand: &[u8; 4]) -> Vec<u8> {
        let mut buf = vec![0x00, 0x00, 0x00, 0x18];
        buf.extend_from_slice(b"ftyp");
        buf.extend_from_slice(brand);
        buf.extend_from_slice(&[0x00, 0x00, 0x00, 0x00]); // minor_version
        pad(&buf)
    }

    fn temp_path(tag: &str) -> PathBuf {
        static SEQ: AtomicU32 = AtomicU32::new(0);
        let n = SEQ.fetch_add(1, Ordering::Relaxed);
        let mut path = std::env::temp_dir();
        path.push(format!(
            "hiwara-test-{}-{}-{}.bin",
            std::process::id(),
            tag,
            n
        ));
        path
    }

    // ---- sniff_head_bytes：容器魔数 ----

    /// 防的回归：`ftyp` 家族被一律当视频。AVIF / HEIC 的 brand 摆在 8..12 字节，
    /// 若丢掉 brand 分流，下载的插画会被判成「视频」并通过视频的体积门槛，
    /// 或者反过来 —— 图片嗅探失效后 `check()` 会拿图片去撞 64 KB 的视频下限。
    #[test]
    fn sniff_ftyp_brands_split_video_from_image() {
        // 视频品牌
        assert_eq!(sniff_head_bytes(&ftyp(b"mp42")), HeadKind::Video);
        assert_eq!(sniff_head_bytes(&ftyp(b"isom")), HeadKind::Video);
        assert_eq!(sniff_head_bytes(&ftyp(b"qt  ")), HeadKind::Video);
        assert_eq!(sniff_head_bytes(&ftyp(b"3gp4")), HeadKind::Video);
        // 图片品牌（同属 ISO-BMFF，最容易混进来的那一类）
        assert_eq!(sniff_head_bytes(&ftyp(b"avif")), HeadKind::Image);
        assert_eq!(sniff_head_bytes(&ftyp(b"avis")), HeadKind::Image);
        assert_eq!(sniff_head_bytes(&ftyp(b"heic")), HeadKind::Image);
        assert_eq!(sniff_head_bytes(&ftyp(b"heix")), HeadKind::Image);
        assert_eq!(sniff_head_bytes(&ftyp(b"mif1")), HeadKind::Image);
    }

    /// 防的回归：其它视频封装（MKV/WebM、FLV、AVI、ASF、MPEG-PS、MPEG-TS）的
    /// 判定被删掉或被前面的分支抢先匹配 —— 这些格式全是「能播的」，判错会直接
    /// 让完整性检查把好文件报成坏文件。
    #[test]
    fn sniff_recognizes_non_mp4_video_containers() {
        // Matroska / WebM 的 EBML 头
        assert_eq!(
            sniff_head_bytes(&pad(&[0x1A, 0x45, 0xDF, 0xA3, 0x01, 0x00, 0x00, 0x00])),
            HeadKind::Video
        );
        // FLV
        assert_eq!(
            sniff_head_bytes(&pad(b"FLV\x01\x05\x00\x00\x00\x09")),
            HeadKind::Video
        );
        // AVI：RIFF....AVI␠
        let mut avi = b"RIFF".to_vec();
        avi.extend_from_slice(&[0x24, 0x00, 0x00, 0x00]);
        avi.extend_from_slice(b"AVI ");
        assert_eq!(sniff_head_bytes(&pad(&avi)), HeadKind::Video);
        // ASF / WMV
        assert_eq!(
            sniff_head_bytes(&pad(&[0x30, 0x26, 0xB2, 0x75, 0x8E, 0x66, 0xCF, 0x11])),
            HeadKind::Video
        );
        // MPEG-PS 的 pack start code
        assert_eq!(
            sniff_head_bytes(&pad(&[0x00, 0x00, 0x01, 0xBA, 0x44, 0x00, 0x04, 0x00])),
            HeadKind::Video
        );
        // MPEG-TS：第 0 字节是 0x47 就够（缓冲区不足 189 时不再验证第二个同步字节）
        assert_eq!(sniff_head_bytes(&pad(&[0x47, 0x40, 0x00, 0x10])), HeadKind::Video);
    }

    /// 防的回归：图片魔数被漏掉或顺序被打乱（比如 WebP 的 `RIFF` 被 AVI 分支
    /// 抢先吃掉）。插画下载跟视频共用同一张缓存表，图片认不出来就会被
    /// `check()` 判成 `not_video`，用户看到的是「下到的不是媒体文件」。
    #[test]
    fn sniff_recognizes_image_containers() {
        // JPEG
        assert_eq!(
            sniff_head_bytes(&pad(&[0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46])),
            HeadKind::Image
        );
        // PNG
        assert_eq!(
            sniff_head_bytes(&pad(&[0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A])),
            HeadKind::Image
        );
        // GIF87a / GIF89a
        assert_eq!(
            sniff_head_bytes(&pad(b"GIF87a\x01\x00\x01\x00")),
            HeadKind::Image
        );
        assert_eq!(
            sniff_head_bytes(&pad(b"GIF89a\x01\x00\x01\x00")),
            HeadKind::Image
        );
        // WebP：RIFF....WEBP（注意必须不能落到 AVI 分支）
        let mut webp = b"RIFF".to_vec();
        webp.extend_from_slice(&[0x24, 0x00, 0x00, 0x00]);
        webp.extend_from_slice(b"WEBP");
        assert_eq!(sniff_head_bytes(&pad(&webp)), HeadKind::Image);
        // BMP
        assert_eq!(
            sniff_head_bytes(&pad(b"BM\x36\x00\x00\x00\x00\x00")),
            HeadKind::Image
        );
    }

    /// 防的回归：错误页被当媒体放行。这是下载链路最贵的一类 bug —— 上游回
    /// 200 + HTML，HTTP 层面完全正常，只有魔数能看出来。若这几条判成
    /// `Video`/`TooShort`，`looks_like_error_body` 就不会删掉那截 HTML，
    /// 续传时垃圾字节会永久留在文件开头。
    #[test]
    fn sniff_flags_html_json_and_hls_as_not_video() {
        assert_eq!(
            sniff_head_bytes(&pad(b"<!DOCTYPE html><html><head>")),
            HeadKind::NotVideo("HTML/XML")
        );
        // 不带 doctype 的裸标签也算
        assert_eq!(
            sniff_head_bytes(&pad(b"<html><body>403 Forbidden")),
            HeadKind::NotVideo("HTML/XML")
        );
        // JSON 错误体（代理或网关常见）
        assert_eq!(
            sniff_head_bytes(&pad(b"{\"detail\":\"forbidden\"}")),
            HeadKind::NotVideo("JSON")
        );
        assert_eq!(
            sniff_head_bytes(&pad(b"[{\"id\":\"abc\"}]")),
            HeadKind::NotVideo("JSON")
        );
        // HLS 播放列表：200 + text/plain，大小也可能过门槛
        assert_eq!(
            sniff_head_bytes(&pad(b"#EXTM3U\n#EXT-X-VERSION:3\n")),
            HeadKind::NotVideo("HLS 播放列表")
        );
        // XML 声明：以 `<` 开头，走的是同一条 HTML/XML 判定
        assert_eq!(
            sniff_head_bytes(&pad(b"<?xml version=\"1.0\"?>")),
            HeadKind::NotVideo("HTML/XML")
        );
    }

    /// 防的回归：短缓冲区越界 / 短文件被当成「可播」。少于 12 字节连 `ftyp`
    /// 的 brand 都放不下，任何「猜一个容器」都是错的；`TooShort` 在 `check()`
    /// 里配合体积门槛会判 `truncated`，这才是正确结果。
    #[test]
    fn sniff_returns_too_short_below_twelve_bytes() {
        assert_eq!(sniff_head_bytes(&[]), HeadKind::TooShort);
        assert_eq!(sniff_head_bytes(b"FLV"), HeadKind::TooShort);
        assert_eq!(sniff_head_bytes(b"RIFF\x00\x00\x00\x00"), HeadKind::TooShort);
        assert_eq!(sniff_head_bytes(&[0u8; 11]), HeadKind::TooShort);
        // 恰好 12 字节就够判 ftyp 了
        assert_eq!(sniff_head_bytes(&ftyp(b"mp42")[..12]), HeadKind::Video);
        // 认不出的头（既不是已知容器也不是文本）→ TooShort，由调用侧按体积兜底
        assert_eq!(
            sniff_head_bytes(&pad(&[0xDE, 0xAD, 0xBE, 0xEF, 0x11, 0x22, 0x33, 0x44])),
            HeadKind::TooShort
        );
    }

    /// 防的回归：`sniff_head` 的文件读取层（开文件 / 读 64 字节 / 截断）写坏。
    /// 纯字节版正确不代表这段正确 —— 比如把 `filled` 误写成 `buf.len()`，短文件
    /// 就会被当成长文件、尾巴全是零。
    #[test]
    fn sniff_head_reads_from_disk_and_reports_short_files() {
        let html = temp_path("html");
        std::fs::write(&html, b"<html><body>503 Service Unavailable</body></html>").unwrap();
        assert_eq!(sniff_head(&html), HeadKind::NotVideo("HTML/XML"));

        let tiny = temp_path("tiny");
        std::fs::write(&tiny, b"RIFF").unwrap();
        assert_eq!(sniff_head(&tiny), HeadKind::TooShort);

        let mp4 = temp_path("mp4");
        std::fs::write(&mp4, ftyp(b"mp42")).unwrap();
        assert_eq!(sniff_head(&mp4), HeadKind::Video);

        // 打不开的路径必须安全退化成 TooShort（不能 panic，也不能当媒体）
        let missing = temp_path("missing");
        let _ = std::fs::remove_file(&missing);
        assert_eq!(sniff_head(&missing), HeadKind::TooShort);

        for p in [&html, &tiny, &mp4] {
            let _ = std::fs::remove_file(p);
        }
    }

    /// 防的回归：续传判据反了。`looks_like_error_body` 只在**确定不是媒体**时
    /// 返回 true —— 若把 `TooShort`（短但未知）也算进去，正常的超大视频下到一半
    /// 被暂停后再重试，会先把几百 MB 的进度删掉从 0 再来。
    #[test]
    fn looks_like_error_body_only_true_for_recognized_text() {
        let html = temp_path("err-html");
        std::fs::write(&html, b"{\"error\":\"403\"}").unwrap();
        assert!(looks_like_error_body(&html), "JSON 错误体必须判成错误页");

        let good = temp_path("err-good");
        std::fs::write(&good, ftyp(b"isom")).unwrap();
        assert!(!looks_like_error_body(&good), "正常 MP4 头不该判成错误页");

        let short = temp_path("err-short");
        std::fs::write(&short, b"FLV\x01").unwrap();
        assert!(
            !looks_like_error_body(&short),
            "认不出的短文件是 TooShort，必须当可续传，否则会白删进度"
        );

        for p in [&html, &good, &short] {
            let _ = std::fs::remove_file(p);
        }
    }

    // ---- is_skipped_dir：扫描时的目录过滤 ----

    /// 防的回归：把 Android 系统目录当成媒体目录往下走。扫描根设成
    /// `/storage/emulated/0` 时，进 `Android/data` 每读一个 entry 都要过 SELinux，
    /// 用户看到的是「扫描卡了十几秒」。
    #[test]
    fn is_skipped_dir_skips_android_system_dirs_case_insensitively() {
        assert!(is_skipped_dir("Android"));
        assert!(is_skipped_dir("android"));
        assert!(is_skipped_dir("ANDROID"));
        // 大小写混写在真实设备上很常见（部分 ROM 会写成 Android/data 之外的怪形式）
        assert!(is_skipped_dir("aNdRoId"));
        // LOST.DIR 靠 eq_ignore_ascii_case("lost.dir") 命中，不是靠 `.` 前缀
        assert!(is_skipped_dir("LOST.DIR"));
        assert!(is_skipped_dir("lost.dir"));
        assert!(is_skipped_dir("lost+found"));
        assert!(is_skipped_dir("LOST+FOUND"));
    }

    /// 防的回归：过滤规则写宽了。`.` 开头的隐藏目录（`.thumbnails`、
    /// `.trash`）要跳，但正常的媒体目录一个都不能误伤 —— 误伤的后果是用户的
    /// 片子直接从「本地库」里消失。
    #[test]
    fn is_skipped_dir_keeps_normal_media_dirs() {
        assert!(is_skipped_dir(".thumbnails"));
        assert!(is_skipped_dir(".trash"));
        assert!(is_skipped_dir("."));
        assert!(is_skipped_dir(".."));

        assert!(!is_skipped_dir("Movies"));
        assert!(!is_skipped_dir("iwara"));
        assert!(!is_skipped_dir("DCIM"));
        assert!(!is_skipped_dir("Pictures"));
        assert!(!is_skipped_dir("Download"));
        // 只是「长得像」的名字不能被跳
        assert!(!is_skipped_dir("AndroidX"));
        assert!(!is_skipped_dir("lost"));
        assert!(!is_skipped_dir("my-lost+found-backup"));
    }

    // ---- verdict_for：完整性判定表 ----

    /// 防的回归：`expected == 0` 时无条件判 ok。这是修复过的一个真 bug ——
    /// 上游断流写下的几百字节文件，因为数据库里没有期望大小，永远显示「已完成」，
    /// 完整性检查也查不出来。现在小文件必须落到 `truncated`。
    #[test]
    fn verdict_without_expected_size_still_catches_tiny_files() {
        let min_video = MIN_PLAUSIBLE_VIDEO_BYTES;
        // 几百字节的「视频」→ 截断
        assert_eq!(
            verdict_for(300, 0, min_video, false).0,
            "truncated",
            "没有期望大小时，小得离谱的文件必须判截断"
        );
        // 正好等于门槛 → ok（边界不能差一）
        assert_eq!(verdict_for(min_video, 0, min_video, true).0, "ok");
        assert_eq!(verdict_for(min_video - 1, 0, min_video, true).0, "truncated");
        // 正常体积 → ok；认不认得出容器头只改文案，不改判定
        assert_eq!(verdict_for(10 * 1024 * 1024, 0, min_video, true).0, "ok");
        assert_eq!(verdict_for(10 * 1024 * 1024, 0, min_video, false).0, "ok");
        assert_ne!(
            verdict_for(10 * 1024 * 1024, 0, min_video, true).1,
            verdict_for(10 * 1024 * 1024, 0, min_video, false).1,
            "认得出容器头时文案应当更肯定（这两条信息对用户意义不同）"
        );
        // 图片门槛单独一套：512 字节的小图必须放行
        assert_eq!(
            verdict_for(800, 0, MIN_PLAUSIBLE_IMAGE_BYTES, true).0,
            "ok",
            "小图片不能被视频的 64 KB 门槛误杀"
        );
        assert_eq!(
            verdict_for(100, 0, MIN_PLAUSIBLE_IMAGE_BYTES, true).0,
            "truncated"
        );
    }

    /// 防的回归：截断/超长的方向判反。`actual < expected` 是「还能补下」，
    /// `actual > expected` 是「续传重复写入」，两者给用户的建议完全不同
    /// （补下 vs 重下），搞反等于把人引到错的操作上。
    #[test]
    fn verdict_compares_actual_against_expected() {
        let min = MIN_PLAUSIBLE_VIDEO_BYTES;
        assert_eq!(verdict_for(5000, 10000, min, true).0, "truncated");
        assert_eq!(verdict_for(9999, 10000, min, true).0, "truncated");
        assert_eq!(verdict_for(10000, 10000, min, true).0, "ok");
        assert_eq!(verdict_for(10001, 10000, min, true).0, "size_mismatch");
        // 大文件也走同一套比较，不能被体积门槛截胡
        let big = 800 * 1024 * 1024;
        assert_eq!(verdict_for(big, big, min, true).0, "ok");
        assert_eq!(verdict_for(big - 1, big, min, true).0, "truncated");
        assert_eq!(verdict_for(big + 1, big, min, true).0, "size_mismatch");
        // 差值方向要出现在文案里（少了 / 比记录大）
        assert!(verdict_for(1000, 5000, min, true).1.contains("少了"));
        assert!(verdict_for(9000, 5000, min, true).1.contains("比记录大"));
    }

    // ---- check()：真落盘的分支 ----
    //
    // `verdict_for` 只管「实际 vs 期望」那一段纯逻辑，`check()` 前半段还有一串
    // 早退分支（stat 失败 / 不是普通文件 / 0 字节 / 嗅头判非媒体 / 头都不完整）
    // 从来没被测过。这些分支的代价都很实在：`missing` 与 `unreadable` 决定前端
    // 弹「文件已丢失」还是「读不了」，`empty` 与 `truncated` 决定要不要重下。
    //
    // 只用 `std::env::temp_dir()` 下的临时文件，不碰网络、不碰 AppHandle。

    /// 写一个临时文件并返回路径。调用方负责删。
    fn write_temp(tag: &str, bytes: &[u8]) -> PathBuf {
        let path = temp_path(tag);
        std::fs::write(&path, bytes).expect("写临时文件");
        path
    }

    /// 生成一个「认得出是视频且够大」的字节串：`ftyp` 头 + 补零到指定大小。
    fn mp4_of_size(size: usize) -> Vec<u8> {
        let mut buf = ftyp(b"mp42");
        assert!(size >= buf.len(), "目标大小连头都放不下");
        buf.resize(size, 0);
        buf
    }

    /// 防的回归：文件不存在时被判成 `unreadable`（读不了）而不是 `missing`（丢了）。
    ///
    /// 两者的 UI 语义完全不同：`missing` 才该显示「文件已丢失，可重新下载」，
    /// `unreadable`（比如权限问题）让用户重下也是白搭。早期靠 `e.kind() ==
    /// NotFound` 区分，这条把那个判据钉住。
    #[test]
    fn check_reports_missing_for_absent_path() {
        let path = temp_path("check-missing");
        let _ = std::fs::remove_file(&path); // 确保不存在

        let r = check(&path.to_string_lossy(), 1000);
        assert_eq!(r.verdict, "missing");
        assert_eq!(r.actual, 0);
        assert_eq!(r.expected, 1000, "expected 要原样带回，前端靠它算差值");
    }

    /// 防的回归：把目录当成「读不了」而不是 panic 或误判成空文件。
    #[test]
    fn check_reports_unreadable_for_directory() {
        let dir = temp_path("check-dir");
        std::fs::create_dir_all(&dir).expect("建临时目录");

        let r = check(&dir.to_string_lossy(), 1000);
        assert_eq!(r.verdict, "unreadable");
        assert_eq!(r.actual, 0);

        let _ = std::fs::remove_dir(&dir);
    }

    /// 防的回归：0 字节文件被判成 `empty`（下载刚开头就断了），
    /// 而不是滑进后面的嗅头逻辑变成 `truncated` 或干脆 `ok`。
    #[test]
    fn check_reports_empty_for_zero_byte_file() {
        let path = write_temp("check-empty", b"");

        let r = check(&path.to_string_lossy(), 0);
        assert_eq!(r.verdict, "empty");
        assert_eq!(r.actual, 0, "0 字节必须如实报 0");

        let _ = std::fs::remove_file(&path);
    }

    /// 防的回归：**下到了错误页但体积对得上**这种最难发现的情况。
    ///
    /// Cloudflare 挑战页、代理返回的 JSON 报错都会是 HTTP 200 + 完整 body，
    /// 大小校验完全拦不住。`check()` 靠嗅头单独抓：只要头是 HTML，即便
    /// `expected` 恰好等于 `actual`，也必须判 `not_video` 而不是 `ok`。
    #[test]
    fn check_reports_not_video_even_when_size_matches() {
        // 造一个「长得像一个正常大小视频」的 HTML 错误页
        let mut body = b"<!DOCTYPE html><html><body>Just a moment...</body></html>".to_vec();
        body.resize(MIN_PLAUSIBLE_VIDEO_BYTES as usize + 4096, b' ');
        let path = write_temp("check-html", &body);
        let size = body.len() as u64;

        // 期望大小**故意**与真实大小一致 —— 大小校验这时是完全无能的
        let r = check(&path.to_string_lossy(), size);
        assert_eq!(
            r.verdict, "not_video",
            "大小对得上但内容是 HTML，必须判 not_video"
        );
        assert_eq!(r.actual, size);
        assert!(
            r.detail.contains("不是媒体文件"),
            "文案要说明是错误页，实际：{}",
            r.detail
        );

        let _ = std::fs::remove_file(&path);
    }

    /// 防的回归：比容器头还短的文件被判成「下载刚开头就断了」。
    ///
    /// 这类文件够不着 `sniff_head` 的完整判定（`HeadKind::TooShort`），若不看
    /// 体积就会 `head_recognized = false` 一路走到 `verdict_for`，在
    /// `expected == 0` 时被当成「认不出的冷门封装」放过去。
    #[test]
    fn check_reports_truncated_for_file_shorter_than_header() {
        let path = write_temp("check-tiny", b"\x00\x00\x00\x18ftyp");

        let r = check(&path.to_string_lossy(), 0);
        assert_eq!(r.verdict, "truncated");
        assert_eq!(r.actual, 8, "`\\x00\\x00\\x00\\x18ftyp` 正好 8 字节");
        assert!(
            r.detail.contains("下载刚开头就断了"),
            "文案要指明断在开头，实际：{}",
            r.detail
        );

        let _ = std::fs::remove_file(&path);
    }

    /// 正向用例：一个完整的 mp4 且大小与记录一致，必须判 `ok`。
    ///
    /// 有这条才能说明上面那些「必须判坏」的断言不是靠「什么都判坏」蒙过去的。
    #[test]
    fn check_accepts_complete_mp4() {
        let body = mp4_of_size(MIN_PLAUSIBLE_VIDEO_BYTES as usize + 8192);
        let size = body.len() as u64;
        let path = write_temp("check-ok", &body);

        let r = check(&path.to_string_lossy(), size);
        assert_eq!(r.verdict, "ok");
        assert_eq!(r.actual, size);
        assert_eq!(r.expected, size);

        let _ = std::fs::remove_file(&path);
    }

    /// 防的回归：`actual > expected` 被判成 `truncated`（方向搞反）。
    ///
    /// 续传重复写入会让文件比记录大，文案给的应是「重下」而不是「继续补下」。
    #[test]
    fn check_reports_size_mismatch_when_file_grew() {
        let body = mp4_of_size(MIN_PLAUSIBLE_VIDEO_BYTES as usize + 8192);
        let size = body.len() as u64;
        let path = write_temp("check-grown", &body);

        let r = check(&path.to_string_lossy(), size - 4096);
        assert_eq!(r.verdict, "size_mismatch");
        assert_eq!(r.actual, size);

        let _ = std::fs::remove_file(&path);
    }

    /// 正向用例：**小图片**（远低于视频的 64 KB 门槛）只要头认得出就判 `ok`。
    ///
    /// 这是插画下载的必经路径：走的是同一个 `check()`、同一张缓存表。早期一律
    /// 按视频门槛判，导致每一张正常的小图都被标成「下载不完整」。
    #[test]
    fn check_accepts_small_image_with_image_extension() {
        let mut body = vec![0xFF, 0xD8, 0xFF, 0xE0]; // JPEG SOI + APP0
        body.resize(2048, 0);
        let mut path = temp_path("check-jpeg");
        path.set_extension("jpg");
        std::fs::write(&path, &body).expect("写临时图片");

        let r = check(&path.to_string_lossy(), body.len() as u64);
        assert_eq!(
            r.verdict, "ok",
            "2 KB 的 JPEG 不该被视频的 64 KB 门槛误杀"
        );

        let _ = std::fs::remove_file(&path);
    }
}
