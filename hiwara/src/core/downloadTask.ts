// 发起「下载 / 缓存」的公共流程。
//
// 播放页（player/info.vue）、全屏控制栏（player/controlFullscreen.vue）、插画页
// （image/info.vue）原本各抄了一份逐字相同的流程：
//
//   判重（is_downloading / is_in_queue）→ 目录可写校验 → 写缓存记录
//   → 附加动作（简介/标签/封面）→ toast → 等代理端口 → 发起 Rust 下载
//
// 三份实现只在「保存目录 / 文件名 / downloadId / 附带的元数据」上不同，于是一处
// 修 bug 就得改三遍（比如下面「按错误码判取消」那段）。这个模块把共同骨架收成
// 一次实现，差异全部走参数。
//
// 刻意**不**收进来的东西：
//   - `isDownloading` 这类组件局部 UI 状态。helper 不持有 Vue ref，也不该知道
//     「点一下要禁用按钮」这种界面细节。
//   - 参数非空校验（`props.download` / `props.vid` / `props.images` 是否为空）。
//     那属于「这次点击到底有没有意义」，各家语义不同，留在调用方。
//   - toast 文案的翻译。本仓没有全局 `t`（见 core/i18n.ts），沿用
//     `translateRustError(error, t, fallbackKey)` 的做法，由调用方把 `t` 传进来。

import { invoke } from '@tauri-apps/api/core'
import { ensureProxyPort, ensureStorageReady } from './api'
import { upsertDownloadCache, updateDownloadProgress } from './database'
import { isRustError, RustErrorCode } from './rustError'
import { showShortToast } from './toast'

/**
 * 一次发起的结果。
 *
 * 视频两处用完就丢；插画页要按张统计，所以必须能区分「真的发出去了」和
 * 「因为已在队列里被跳过」—— 循环末尾的提示全靠这个。
 */
export type MediaDownloadStatus =
  /** 已落库，并且已经把任务交给了 Rust */
  | 'queued'
  /** 已经在下载 / 排队中，本次什么都没做 */
  | 'duplicate'
  /** 目标目录不可写（Android 11+ 没拿到「所有文件访问权限」） */
  | 'storage-denied'
  /** 用户主动取消，不算失败 */
  | 'cancelled'
  /** 其它失败 */
  | 'failed'

/**
 * 落库字段，与 `upsertDownloadCache` 的前九个入参一一对应（第十个 `url` 复用
 * 顶层的 `url`）。helper 只做透传，不做任何归一化。
 */
export interface DownloadCacheMeta {
  /** 标题：视频是作品标题，插画带上 `(3/12)` 这类序号 */
  title: string
  /** 作者昵称（落库用，不是文件名用的 username） */
  author: string
  /** 封面地址（插画条目的封面就是图片自身） */
  coverUrl: string
  /**
   * 第五个参数。视频是「集数」，当前两个视频调用点恒传 0（原本就是硬编码，
   * 不是笔误）；插画传的是**图片总数**，语义与视频不同。两者都按原值透传。
   */
  longNum: number
  viewNum: number
  likeNum: number
  isR18: boolean
  /** 是否 AI 站点的内容 */
  ai: boolean
}

export interface StartMediaDownloadOptions {
  /** 缓存记录主键，同时是 is_downloading / is_in_queue / download_video 的 downloadId */
  downloadId: string
  /** 下载直链。缓存记录的 url 与 download_video 的 url 用的都是这一个值 */
  url: string
  /** 保存目录。空值表示用户没配目录，此时 filePath 就是裸文件名 */
  saveDir?: string
  /**
   * 文件名（已 sanitize）。filePath 由 helper 拼成 `${saveDir}/${filename}`。
   * 传了 `existingFilePath` 时可以不填（会被忽略）。
   */
  filename?: string
  /**
   * 已经确定好的完整路径，用于「重下已有记录」：离线缓存页的 `file_path`
   * 早就落库了，必须原样沿用 —— 重新拼一次文件名会让同一个作品落到另一个
   * 文件上，续传（`Range`）也就断了，磁盘上还会多出一份重复文件。
   *
   * 优先级高于 `saveDir + filename`：给了它就不再拼路径。
   */
  existingFilePath?: string
  /**
   * 并发上限，透传给 download_video 的 maxConcurrent。
   * 也可以传函数：播放页原先是在 `invoke` 前一刻才读 `setupStore()
   * .maxConcurrentDownloads`（而不是进入函数时），传函数能保住这个读取时刻。
   */
  maxConcurrent: number | (() => number)
  /** 落库字段 */
  cache: DownloadCacheMeta
  /** i18n 的 t。本仓没有全局 t，必须由调用方传（同 translateRustError 的做法） */
  t: (key: string) => string

  /**
   * 是否在 helper 里做目录可写校验，默认 true。
   * 插画页传 false：它在循环外校验一次就够 —— 一个作品几十张图，逐张校验既
   * 重复也没意义（目录要么能写要么不能写）。见 `ensureDownloadDir`。
   */
  checkStorage?: boolean
  /** 判重命中时是否弹 `player.alreadyCaching`，默认 true（插画页静默跳过） */
  toastOnDuplicate?: boolean
  /** 落库与附加动作完成后是否弹 `player.cacheQueued`，默认 true */
  toastOnQueued?: boolean
  /** 非取消类失败时是否弹提示，默认 true */
  toastOnFailed?: boolean
  /**
   * 失败提示的文案来源，默认 `t('player.cacheFailed')`。
   *
   * 离线缓存页传 `error => translateRustError(error, t, 'player.cacheFailed')`，
   * 这样「磁盘满 / 权限被拒 / 上游断流」能各自给出原因，而不是一律「缓存失败」。
   * 只在 `toastOnFailed` 为真时被调用。
   */
  describeFailure?: (error: unknown) => string
  /**
   * 非取消类失败时回调一次（在落库与 toast 之前）。
   *
   * 调用方用它做重试计数/退避判断：拿到原始 error 才能按错误码区分「可重试」
   * （网络、断流）与「不可重试」（磁盘满、权限、源不是媒体文件）。
   */
  onFailure?: (error: unknown) => void
  /**
   * 发起前是否 `await ensureProxyPort()`，默认 true。
   * 插画页原本就没有这一步（整组图逐张等端口会把下载串行化），保持原样。
   */
  awaitProxyPort?: boolean

  /** 只影响 console.error 的前缀，便于按来源区分日志，不改变流程 */
  logs?: {
    invokeFailed?: string
    cacheFailed?: string
  }

  /**
   * 判重与目录校验都通过、即将落库时调用一次。
   *
   * 调用方用它来置自己的 UI 守卫（`isDownloading = true`）。放在这里而不是调用
   * 前，是为了让置位时刻与原先手写时完全一致 —— 连「两次点击挨得很近时第二下
   * 会不会被挡住」这种时序细节都不变。
   */
  onChecksPassed?: () => void

  /**
   * 落库之后、toast 之前执行，**会 await**。视频/插画的简介与标签写在这里；
   * 它们各自内部已兜了 try，写失败不该挡住下载。
   */
  afterCache?: (filePath: string) => Promise<void> | void
  /**
   * 紧接着 `afterCache` 执行，**不 await**（视频封面的 download_asset 走这里）。
   *
   * 故意不等：封面只是附属品，等它回来等于让「点下载」凭空多一次网络往返，
   * 而正片完全可以和它并行。
   */
  afterCacheDetached?: (filePath: string) => void
}

/**
 * 确认目标目录真能写，不能写就弹 `player.cacheStorageDenied`。
 *
 * 不拦的话会一直下到写第一个 chunk 才失败，用户只看到「下着下着就断了」
 * （Android 11+ 缺「所有文件访问权限」时必现）。
 *
 * 返回 true 表示可以继续；没配目录（`saveDir` 为空）也算可以继续。
 */
export async function ensureDownloadDir(
  saveDir: string | undefined,
  t: (key: string) => string,
): Promise<boolean> {
  if (!saveDir) return true
  if (await ensureStorageReady(saveDir)) return true
  showShortToast(t('player.cacheStorageDenied'))
  return false
}

/**
 * 发起一次下载 / 缓存：判重 → 目录校验 → 落库 → 附加动作 → toast → 等代理端口
 * → 把任务交给 Rust（不等待下载完成）。
 *
 * 全程不抛异常：失败按 `isRustError(..., DOWNLOAD_CANCELLED)` 分开处理，用户
 * 主动取消只弹 `player.cacheCancelled`，不当成失败。
 */
export async function startMediaDownload(
  options: StartMediaDownloadOptions,
): Promise<MediaDownloadStatus> {
  const {
    downloadId,
    url,
    saveDir,
    filename,
    existingFilePath,
    maxConcurrent,
    cache,
    t,
    checkStorage = true,
    toastOnDuplicate = true,
    toastOnQueued = true,
    toastOnFailed = true,
    describeFailure,
    awaitProxyPort = true,
    logs = {},
    onChecksPassed,
    onFailure,
    afterCache,
    afterCacheDetached,
  } = options

  const { invokeFailed = '发起下载失败:', cacheFailed = '缓存失败:' } = logs

  const readMaxConcurrent = () =>
    typeof maxConcurrent === 'function' ? maxConcurrent() : maxConcurrent

  // 检查是否已在下载队列中或等待队列中
  try {
    const [inDownloading, inQueue] = await Promise.all([
      invoke<boolean>('is_downloading', { downloadId }),
      invoke<boolean>('is_in_queue', { downloadId }),
    ])
    if (inDownloading || inQueue) {
      if (toastOnDuplicate) showShortToast(t('player.alreadyCaching'))
      return 'duplicate'
    }
  } catch { /* 忽略检查错误 */ }

  // 已有记录用落库的完整路径，避免同一个作品被重新拼出第二个文件名：
  // 那会让续传的 `Range` 从头开始（旧文件白下），磁盘上还会多一份副本。
  const filePath = existingFilePath ?? (saveDir ? `${saveDir}/${filename ?? downloadId}` : (filename ?? downloadId))

  if (checkStorage && !(await ensureDownloadDir(saveDir, t))) {
    return 'storage-denied'
  }

  // 判重与目录校验都过了，调用方可以置自己的 UI 守卫了。
  if (onChecksPassed) onChecksPassed()

  try {
    // 写入数据库（离线缓存页根据此记录展示状态）
    await upsertDownloadCache(
      downloadId,
      cache.title,
      cache.author,
      cache.coverUrl,
      cache.longNum,
      cache.viewNum,
      cache.likeNum,
      cache.isR18,
      cache.ai,
      url,
    )

    if (afterCache) await afterCache(filePath)

    if (afterCacheDetached) afterCacheDetached(filePath)

    if (toastOnQueued) showShortToast(t('player.cacheQueued'))

    // 下载地址指向本地转发服务（http://127.0.0.1:<port>/stream?url=...）。端口
    // 还没起来就发出去，Rust 会连到一个没人监听的端口，这个任务必然失败，而且
    // 用户只会看到「缓存失败」。
    if (awaitProxyPort) await ensureProxyPort()

    // 发起 Rust 下载，传入 download_id 实现并发隔离，不等待完成
    invoke('download_video', {
      url,
      filePath,
      downloadId,
      maxConcurrent: readMaxConcurrent(),
    }).catch((e) => {
      console.error(invokeFailed, e)
      updateDownloadProgress(downloadId, 0, 'failed')
    })

    return 'queued'
  } catch (error) {
    // Rust 侧回 `E_DOWNLOAD_CANCELLED|下载已取消`，靠子串匹配中文会静默失效
    // （码化之后那句话只是 detail，理论上还可能被翻译/调整），必须按码判。
    if (isRustError(error, RustErrorCode.DOWNLOAD_CANCELLED)) {
      showShortToast(t('player.cacheCancelled'))
      return 'cancelled'
    }

    console.error(cacheFailed, error)
    // 先把原始 error 交出去，调用方才能按错误码区分可重试 / 不可重试
    if (onFailure) {
      try {
        onFailure(error)
      } catch (hookError) {
        console.error('onFailure 回调抛了异常（已忽略）:', hookError)
      }
    }
    await updateDownloadProgress(downloadId, 0, 'failed')
    if (toastOnFailed) {
      const message = describeFailure
        ? describeFailure(error)
        : t('player.cacheFailed')
      showShortToast(message)
    }
    return 'failed'
  }
}
