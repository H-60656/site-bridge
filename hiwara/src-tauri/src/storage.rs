//! 存储位置与权限。
//!
//! 背景：默认下载目录在 Android 上是 `/storage/emulated/0/Movies/iwara`（见
//! 前端 `database.ts` 的 `getSetupData()`）。这个路径在 targetSdk 33+ 上属于
//! scoped storage，**普通文件 API 写不进去**：
//!   * `WRITE_EXTERNAL_STORAGE` 在 API 30 起就完全失效（manifest 里只到 29）
//!   * `requestLegacyExternalStorage` 只对 API ≤ 29 生效
//!   * SAF 目录授权（`OpenDocumentTree`）只能通过 `DocumentFile`/`ContentResolver`
//!     访问，**用 `std::fs` 按路径读写依然是被拒绝的**
//!
//! 所以要真正往 `Movies/iwara` 里写，只有一条路：申请
//! `MANAGE_EXTERNAL_STORAGE`（「所有文件访问权限」）。它在 Android 11+ 上
//! 不能通过运行时弹窗授予，只能跳到系统设置页由用户手动打开，
//! 用 `Environment.isExternalStorageManager()` 判断是否已授予。
//!
//! 桌面端（Windows/macOS/Linux）不存在这个概念，`writable()` 就是一个
//! 真实的写测试。

use std::path::{Path, PathBuf};

/// 认作「视频」的扩展名。扫描目录、判断要不要走本地播放都靠它。
pub const VIDEO_EXTS: &[&str] = &[
    "mp4", "mkv", "webm", "avi", "mov", "flv", "3gp", "m4v", "mpg", "mpeg", "ts", "wmv",
];

/// 是否是可播放的视频文件（按扩展名）。
pub fn is_video(path: &Path) -> bool {
    path.extension()
        .and_then(|e| e.to_str())
        .map(|e| VIDEO_EXTS.contains(&e.to_ascii_lowercase().as_str()))
        .unwrap_or(false)
}

/// 认作「图片」的扩展名。
///
/// 离线缓存里不只有视频：插画下载（`src/component/image/info.vue`）走的是同一个
/// `download_video` 命令与同一张 `download_cache` 表。完整性检查如果一律按视频的
/// 体积门槛与容器头去判，正常的图片会被判成「下载不完整」。
pub const IMAGE_EXTS: &[&str] = &[
    "jpg", "jpeg", "png", "gif", "webp", "bmp", "avif", "heic", "heif", "jfif",
];

/// 是否是图片文件（按扩展名）。
pub fn is_image(path: &Path) -> bool {
    path.extension()
        .and_then(|e| e.to_str())
        .map(|e| IMAGE_EXTS.contains(&e.to_ascii_lowercase().as_str()))
        .unwrap_or(false)
}

/// 目标路径的父目录是否真的能写。
///
/// 判据不是「路径存在」，而是**真写一个探针文件再删掉** —— 存在但只读、
/// 存在但被 scoped storage 挡住，两种情况都会让下载在写第一个 chunk 时
/// 才报错，那时候进度条已经动过了，用户看到的是「下着下着失败」。
pub fn writable(path: &str) -> bool {
    if path.trim().is_empty() {
        return false;
    }
    let dir = PathBuf::from(path);
    // 允许传入文件路径 —— 取它所在的目录。
    let dir = if dir.extension().is_some() { dir.parent().map(|p| p.to_path_buf()).unwrap_or(dir) } else { dir };

    if std::fs::create_dir_all(&dir).is_err() {
        return false;
    }

    let probe = dir.join(format!(".hiwara_write_probe_{}", std::process::id()));
    match std::fs::write(&probe, b"1") {
        Ok(_) => {
            let _ = std::fs::remove_file(&probe);
            true
        }
        Err(_) => false,
    }
}

/// 存储状态，给前端做引导。
#[derive(Debug, Clone, serde::Serialize)]
pub struct StorageStatus {
    /// 传进来的路径（原样回显）
    pub path: String,
    /// 是否真的能写（已做写测试）
    pub writable: bool,
    /// 当前平台是否是 Android
    pub android: bool,
    /// Android 上是否已获得「所有文件访问权限」；桌面端恒为 true
    pub all_files_access: bool,
    /// 给用户看的一句话
    pub detail: String,
}

/// 检查某个路径当前的存储状态。
pub fn status(path: &str) -> StorageStatus {
    let android = cfg!(target_os = "android");
    let all_files_access = query_all_files_access();
    let writable = writable(path);

    let detail = if writable {
        "目录可写".to_string()
    } else if android && !all_files_access {
        "没有「所有文件访问权限」，写不进这个目录。请在系统设置里允许访问所有文件。"
            .to_string()
    } else if android {
        "已获得所有文件访问权限，但仍写不进这个目录 —— 路径可能不存在或所在存储已卸载。"
            .to_string()
    } else {
        "目录不可写 —— 检查路径是否存在、是否有写权限。".to_string()
    };

    StorageStatus {
        path: path.to_string(),
        writable,
        android,
        all_files_access,
        detail,
    }
}

// ===== Android 专用 =====

#[cfg(target_os = "android")]
mod platform {
    use jni::objects::{JObject, JValue};

    use crate::errors;

    /// 拿到 (JavaVM, Activity)。tao 在启动时通过 ndk-context 注册过。
    fn android_ctx() -> Option<(jni::JavaVM, JObject<'static>)> {
        let ctx = ndk_context::android_context();
        let vm = unsafe { jni::JavaVM::from_raw(ctx.vm().cast()) }.ok()?;
        let activity = unsafe { JObject::from_raw(ctx.context() as jni::sys::jobject) };
        Some((vm, activity))
    }

    /// `Environment.isExternalStorageManager()`（API 30+）。
    ///
    /// API 30 以下没有这个方法，直接当「已授予」处理 —— 那些版本靠
    /// `WRITE_EXTERNAL_STORAGE` + `requestLegacyExternalStorage` 就能写。
    pub(super) fn all_files_access() -> bool {
        let Some((vm, _activity)) = android_ctx() else {
            return false;
        };
        let Ok(mut env) = vm.attach_current_thread() else {
            return false;
        };
        let Ok(class) = env.find_class("android/os/Environment") else {
            return true; // 类都找不到，只可能是老系统
        };
        match env.call_static_method(class, "isExternalStorageManager", "()Z", &[]) {
            Ok(value) => value.z().unwrap_or(false),
            // NoSuchMethodError 会走到这里 —— 老系统没有这个方法。
            Err(_) => true,
        }
    }

    /// 跳到「所有文件访问权限」设置页。
    ///
    /// 优先用只针对本应用的 `ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION`
    /// （有的 ROM 没有这个页面），失败再退到列出所有应用的
    /// `ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION`。
    pub(super) fn open_all_files_settings() -> Result<(), String> {
        let (vm, activity) = android_ctx()
            .ok_or_else(|| errors::code(errors::E_ANDROID_CONTEXT))?;
        let mut env = vm
            .attach_current_thread()
            .map_err(|e| errors::detail(errors::E_JNI_ATTACH, format!("attach 失败: {e}")))?;

        let package = env
            .call_method(&activity, "getPackageName", "()Ljava/lang/String;", &[])
            .map_err(|e| errors::detail(errors::E_PACKAGE_NAME, format!("取包名失败: {e}")))?
            .l()
            .map_err(|e| errors::detail(errors::E_PACKAGE_NAME, format!("取包名失败: {e}")))?;

        // FLAG_ACTIVITY_NEW_TASK —— Activity 上下文其实不需要，但加上无害。
        const FLAG_NEW_TASK: i32 = 0x1000_0000;

        for action in [
            "android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION",
            "android.settings.MANAGE_ALL_FILES_ACCESS_PERMISSION",
        ] {
            let Some(intent) = build_intent(&mut env, action, Some(&package)) else {
                continue;
            };
            let _ = env.call_method(
                &intent,
                "addFlags",
                "(I)Landroid/content/Intent;",
                &[JValue::Int(FLAG_NEW_TASK)],
            );
            // 这个 action 这台机器上不存在就走下一个候选，存在就直接成功返回。
            let started = env
                .call_method(
                    &activity,
                    "startActivity",
                    "(Landroid/content/Intent;)V",
                    &[JValue::Object(&intent)],
                )
                .is_ok();
            if started {
                return Ok(());
            }
        }
        Err(errors::code(errors::E_STORAGE_NO_SETTINGS_PAGE))
    }

    /// 造一个 `Intent(action)`，必要时 `.setData(Uri.parse("package:<pkg>"))`。
    fn build_intent<'a>(
        env: &mut jni::JNIEnv<'a>,
        action: &str,
        package: Option<&JObject<'a>>,
    ) -> Option<JObject<'a>> {
        let action_str = env.new_string(action).ok()?;
        let intent_class = env.find_class("android/content/Intent").ok()?;
        let intent = env
            .new_object(
                &intent_class,
                "(Ljava/lang/String;)V",
                &[JValue::Object(&action_str)],
            )
            .ok()?;

        if let Some(package) = package {
            // 先把包名读成 Rust String，再去造新的 Java 字符串：
            // `new_string` 要可变借用 `env`，不能和 `get_string` 的借用叠在同一个表达式里。
            let package_name = env
                .call_method(package, "toString", "()Ljava/lang/String;", &[])
                .ok()
                .and_then(|value| value.l().ok())
                .and_then(|name| {
                    let jname = jni::objects::JString::from(name);
                    env.get_string(&jname)
                        .ok()
                        .map(|s| s.to_string_lossy().to_string())
                });

            // 拼 "package:" + 包名，"package:com.foo" 让设置页直接定位到本应用
            let target = match package_name {
                Some(name) if !name.is_empty() => match env.new_string(format!("package:{}", name)) {
                    Ok(s) => s,
                    Err(_) => env.new_string("package:").ok()?,
                },
                _ => env.new_string("package:").ok()?,
            };

            let uri_class = env.find_class("android/net/Uri").ok()?;
            let uri = env
                .call_static_method(
                    uri_class,
                    "parse",
                    "(Ljava/lang/String;)Landroid/net/Uri;",
                    &[JValue::Object(&target)],
                )
                .ok()?
                .l()
                .ok()?;
            let _ = env.call_method(
                &intent,
                "setData",
                "(Landroid/net/Uri;)Landroid/content/Intent;",
                &[JValue::Object(&uri)],
            );
        }

        Some(intent)
    }
}

#[cfg(target_os = "android")]
fn query_all_files_access() -> bool {
    platform::all_files_access()
}

#[cfg(target_os = "android")]
pub fn open_permission_settings() -> Result<(), String> {
    platform::open_all_files_settings()
}

#[cfg(not(target_os = "android"))]
fn query_all_files_access() -> bool {
    true
}

#[cfg(not(target_os = "android"))]
pub fn open_permission_settings() -> Result<(), String> {
    Err(crate::errors::code(crate::errors::E_STORAGE_NOT_NEEDED))
}
