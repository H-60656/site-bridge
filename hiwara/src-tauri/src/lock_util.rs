//! 毒化安全的 Mutex 取锁。
//!
//! 为什么需要它：`std::sync::Mutex` 的毒化语义是「持锁的那次操作 panic 了，所以你
//! 拿到的数据可能只改了一半」。对下载队列这类场景，这个顾虑几乎不成立 —— 队列里
//! 放的是一串 `DownloadTask`，即使上一次修改中途 panic，最坏也就是少一条/多一条，
//! 不会出现悬垂指针，照常可用。而 `.lock().unwrap()` 的代价是**一次 panic 永久
//! 毒化这把锁**：之后每一个下载命令都会在 unwrap 上再 panic 一次，用户看到的是
//! 「应用还开着，但所有下载按钮都点不动了」，只能杀进程重开。
//!
//! 同项目的 `dns.rs` 用的是 `lock().ok()?`，那里可以返回错误所以安全；但 `lib.rs`
//! 里的 33 处锁散在 33 个签名各异的函数里，改成 `?` 会牵动全部签名，风险远大于
//! 收益。折中方案就是这里：忽略毒化标记，直接把内部数据取出来继续用。
//!
//! ```ignore
//! let queue = crate::lock_util::lock(&DOWNLOAD_QUEUE);
//! ```
use std::sync::{Mutex, MutexGuard};

/// 取锁，并在锁被毒化时继续使用内部数据（而不是 panic）。
pub fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}
