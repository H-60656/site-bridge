import { listen } from '@tauri-apps/api/event'
import { invoke } from '@tauri-apps/api/core'
import { updateDownloadProgress } from './database'

/**
 * 下载事件的**全局**监听器。
 *
 * 为什么要单独搞一份而不是留在离线缓存页里：以前四个 `listen(...)` 全挂在
 * `offlineCache.vue` 的生命周期上（onActivated 装、onDeactivated 卸），而
 * Android 恰恰是在用户离开这个页面之后才开始冻结/回收进程 —— 也就是说，
 * 下载真正在后台跑的那段时间，没有任何人在听事件、没有任何人写数据库：
 *
 *   - 下载完成 → `download-progress{percentage:100}` 没人收 → 库里永远停在
 *     `downloading` 与旧的进度上，回来一看还在「下载中」；
 *   - 下载失败 → `download-failed` 没人收 → 用户完全不知道；
 *   - 重启后前端只能按「既不在活跃列表也不在队列」去猜，猜错了就重下。
 *
 * 现在这层监听在 `main.ts` 里随应用启动装一次、整个进程只装一次，与路由、
 * 与页面可见性都无关。页面那边只负责把同一份状态投影到界面上。
 */

type ProgressPayload = {
  download_id: string
  downloaded: number
  total: number
  speed: number
  percentage: number
  file_path?: string
}

type FailedPayload = {
  download_id: string
  error: string
  status: string
}

let started = false
let unlisteners: Array<() => void> = []
/** 每个任务最后一次写库的进度，用来做 2% 节流（避免每个 chunk 一次 UPDATE） */
const lastPersistedProgress = new Map<string, number>()

/**
 * 装全局下载监听。重复调用是安全的（第二次直接返回）。
 */
export async function startDownloadTracking(): Promise<void> {
  if (started) return
  started = true

  try {
    const offProgress = await listen<ProgressPayload>('download-progress', (event) => {
      const { download_id, percentage, file_path, total } = event.payload
      // total 是服务器声明的完整大小，落进 file_size 后完整性检查才有参照物。
      // 为 0 时不写，避免把已有的正确值覆盖成 0（见 updateDownloadProgress 的
      // `fileSize` 可选参数）。
      const size = total && total > 0 ? total : 0

      if (percentage >= 100) {
        // 完成：这一次必须写，否则重启后这条记录永远停在 downloading。
        lastPersistedProgress.delete(download_id)
        void updateDownloadProgress(
          download_id,
          percentage,
          'completed',
          file_path || undefined,
          size > 0 ? size : undefined,
        ).catch((e) => console.error('[download] 写完成状态失败', download_id, e))
        return
      }

      // 中途进度：每涨 2% 写一次就够了，chunk 级写入会把 SQLite 打满。
      const last = lastPersistedProgress.get(download_id)
      if (last !== undefined && Math.abs(percentage - last) < 2) return
      lastPersistedProgress.set(download_id, percentage)
      void updateDownloadProgress(
        download_id,
        percentage,
        'downloading',
        file_path || undefined,
        size > 0 ? size : undefined,
      ).catch((e) => console.error('[download] 写进度失败', download_id, e))
    })
    unlisteners.push(offProgress)

    const offFailed = await listen<FailedPayload>('download-failed', (event) => {
      const { download_id, status } = event.payload
      const resolved = status === 'cancelled' ? 'cancelled' : 'failed'
      lastPersistedProgress.delete(download_id)
      void updateDownloadProgress(download_id, 0, resolved).catch((e) =>
        console.error('[download] 写失败状态失败', download_id, e),
      )
    })
    unlisteners.push(offFailed)

    const offPaused = await listen<{ download_id: string }>('download-paused', (event) => {
      const { download_id } = event.payload
      // 竞态保护：事件发出去之后用户可能已经点了恢复。真去问一遍 Rust
      // 队列里的当前状态，只在确实仍是暂停时才落库。
      void invoke<boolean>('is_paused', { downloadId: download_id })
        .then((stillPaused) => {
          if (!stillPaused) return
          lastPersistedProgress.delete(download_id)
          return updateDownloadProgress(download_id, 0, 'paused')
        })
        .catch((e) => console.error('[download] 写暂停状态失败', download_id, e))
    })
    unlisteners.push(offPaused)

    // `download-queued` 不需要落库：排队位置是易变状态，重启后由
    // syncDownloadStates 重新问一遍就是准的。
  } catch (error) {
    started = false
    console.error('[download] 安装全局下载监听失败', error)
  }
}

/** 卸掉全局监听（只在真正要退出应用时用；正常使用不该调） */
export function stopDownloadTracking(): void {
  unlisteners.forEach((off) => {
    try {
      off()
    } catch {
      /* ignore */
    }
  })
  unlisteners = []
  started = false
}
