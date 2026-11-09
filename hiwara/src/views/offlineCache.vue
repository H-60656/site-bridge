<script setup lang="ts">
import type { InfiniteScrollLoadState } from '../types/infiniteScroll';
import { useRouter } from 'vue-router';
import { ref, computed, onActivated, onDeactivated, onMounted, onUnmounted } from 'vue';
import { useI18n } from 'vue-i18n';
import { SettingOne as iconDownloadSetup } from '@icon-park/vue-next';
import { useAutoStatusBar } from '../composables/useAutoStatusBar'
import {
  getDownloadCacheList,
  deleteDownloadCache,
  updateDownloadProgress,
  getAllDownloadCachePaths,
  updateDownloadFilePath,
  updateDownloadMetadata,
} from '../core/database'
import {
  getImageIwara,
  checkLocalFiles,
  moveLocalFiles,
  scanLocalVideos,
  describeVerdict,
  isPlayable,
  ensureProxyPort,
  ensureStorageReady,
  localFileUrl,
} from '../core/api'
import type { Integrity, LocalFile } from '../core/api'
import iwaraSVG from '../assets/svg/iwara.svg'
import { listen } from '@tauri-apps/api/event'
import { invoke } from '@tauri-apps/api/core'
import { showShortToast } from '../core/toast'
import { errorCodeOf, translateRustError } from '../core/rustError'
import { startMediaDownload } from '../core/downloadTask'
import { buildAria2Filename } from '../core/api'
import { useLongPress } from '../composables/useLongPress'
import loadingHuawu from '../component/loadingHuawu.vue'
import errorHuawu from '../component/errorHuawu.vue'

const { t } = useI18n();

defineOptions({
  name: 'OfflineCache'
})

const router = useRouter();

// 自动状态栏文字颜色自适应（根据 --color-primary-90 亮度判断）
useAutoStatusBar({ cssVar: '--color-primary-90' })

const goBack = () => {
  router.back();
}

const goToSetupDownload = () => {
  router.push('/setup/download');
}

// 定义列表项接口
interface CacheItem {
  id: string;
  title: string;
  img: string;
  author: string;
  viewNum: string;
  likeNum: string;
  longNum: string;
  isR18: boolean;
  ai: boolean;
  progress: number;
  status: string;
  cacheDate: string;
  filePath: string;
  // 下载完成时记录的大小，完整性检查拿它当参照
  fileSize: number;
  url?: string;
  // ===== 下载时顺带缓存的元数据 =====
  // body/tags 都空说明当时详情接口没拿到（旧记录也可能直接是 NULL），
  // 列表上会打一个「元数据缺失」的小记号。
  body: string;
  tags: string[];
  // 封面图的本地路径。有它就用本地转发地址显示缩略图，断网也能看见。
  coverLocalPath: string;
}

const videoCache = ref<CacheItem[]>([]);
const page = ref(0);
const pageSize = 15;
const videoIsLoading = ref(false);
const videoHasFinished = ref(false);

// 加载更多失败标记
const videoLoadMoreFailed = ref(false);

// 聚合状态：'failed' | 'empty' | 'loading' | 'success'
type ListState = 'failed' | 'empty' | 'loading' | 'success';
const videoState = ref<ListState>('loading');

// 暂停状态映射（从 Rust 后端查询）
const pauseStates = ref<Map<string, boolean>>(new Map())
// 队列位置映射（0=不在队列，>0=在第N位等待）
const queuePositions = ref<Map<string, number>>(new Map())

// 从 Rust 后端同步所有下载的真实状态
async function syncDownloadStates() {
  try {
    // 1. 获取当前所有活跃下载
    const activeDownloads = await invoke<Array<{ download_id: string; paused: boolean; cancelled: boolean }>>('get_active_downloads')
    const activeIds = new Set(activeDownloads.map(d => d.download_id))

    // 2. 更新暂停状态
    const newPauseStates = new Map<string, boolean>()
    for (const d of activeDownloads) {
      newPauseStates.set(d.download_id, d.paused)
    }

    // 3. 检查每个 'downloading' 项的真实状态
    const newQueuePositions = new Map<string, number>()
    const updates: Promise<void>[] = []

    for (const item of videoCache.value) {
      // 'paused' 状态由前端管理，恢复其暂停标记后跳过
      if (item.status === 'paused') {
        newPauseStates.set(item.id, true)
        continue
      }
      if (item.status === 'downloading') {
        if (activeIds.has(item.id)) {
          // 活跃下载中，保留 downloading
          continue
        }
        // 不在活跃列表，检查是否在等待队列中
        try {
          const pos = await invoke<number>('get_queue_position', { downloadId: item.id })
          if (pos > 0) {
            newQueuePositions.set(item.id, pos)
          } else {
            // 既不在活跃也不在队列 —— 正常情况下 Rust 侧启动时会从
            // `download_queue.json` 恢复队列（见 lib.rs 的 restore_queue），
            // 走到这里说明那条记录在落盘之前就被杀了（如强制停止）。
            //
            // 关键：**不要**删掉已经下到一半的文件。Rust 的 download_inner
            // 会带 `Range: bytes=<已有字节>-` 接着续，删了就等于每次崩溃都从头再来。
            //
            // 路径兜底与 retryDownload 保持一致：老记录可能没有 file_path（那还是
            // 「未开始下载」时就被杀掉的），这时按标准命名重建，别拿 id 当裸文件名
            // 丢进进程工作目录 —— 那样下完之后用户永远找不到这个文件。
            const restorePath =
              item.filePath || buildAria2Filename(item.title, item.id, item.author, '.mp4')

            if (item.url) {
              const setup = (await import('../core/store')).setupStore()
              const maxConcurrent = setup.maxConcurrentDownloads || 2
              // 目录不可写就别恢复下载了，直接标失败让用户去授权（否则会无限重试失败）
              if (setup.videoSavePath && !(await ensureStorageReady(setup.videoSavePath))) {
                videoCache.value = videoCache.value.map(i =>
                  i.id === item.id ? { ...i, status: 'failed', progress: 0 } : i
                )
                updates.push(updateDownloadProgress(item.id, 0, 'failed'))
                continue
              }
              // 下载地址指向本地转发服务，先确保端口就绪（否则这个任务必然失败）
              await ensureProxyPort()
              invoke<string>('download_video', {
                url: item.url,
                filePath: restorePath,
                downloadId: item.id,
                maxConcurrent,
              }).then((result) => {
                if (result === 'queued') {
                  invoke<number>('get_queue_position', { downloadId: item.id }).then(qpos => {
                    if (qpos > 0) {
                      queuePositions.value.set(item.id, qpos)
                      queuePositions.value = new Map(queuePositions.value)
                    }
                  })
                }
                // 进度交给 Rust 的 download-progress 事件刷新（续传会从已有字节数
                // 接着涨），这里不要硬写 0 —— 那会让界面从 0% 闪一下再跳回去。
                updateDownloadProgress(item.id, item.progress, 'downloading')
              }).catch((e) => {
                console.error(`恢复下载 ${item.id} 失败:`, e)
                videoCache.value = videoCache.value.map(i =>
                  i.id === item.id ? { ...i, status: 'failed', progress: 0 } : i
                )
                updates.push(updateDownloadProgress(item.id, 0, 'failed'))
              })
            } else {
              console.warn(`下载 ${item.id} 无下载链接且不在队列中，标记为失败`)
              videoCache.value = videoCache.value.map(i =>
                i.id === item.id ? { ...i, status: 'failed', progress: 0 } : i
              )
              updates.push(updateDownloadProgress(item.id, 0, 'failed'))
            }
          }
        } catch {
          // 查询失败，保守处理
        }
      }
    }

    pauseStates.value = newPauseStates
    queuePositions.value = newQueuePositions
    await Promise.allSettled(updates)
  } catch (error) {
    console.error('同步下载状态失败:', error)
  }
}
// 封面图片地址缓存
//
// 两个 Map 语义完全不同，别混：
//   · coverUrls      存 getImageIwara 拿回来的 `blob:` URL。**这个 blob 不是本页
//                    创建的** —— 它是 `core/api/iwara.ts` 里那份 LRU 缓存
//                    （120 条 / 32MB）的对象，引用计数归那份缓存管。本页只是
//                    借用句柄，所以离开页面时**只清引用、绝不 revoke**：
//                    一 revoke，缓存里那条记录还在但 blob 已死，之后任何页面
//                    命中它都是裂图，直到进程重启。
//   · localCoverUrls 存本地转发服务的 `http://127.0.0.1:<port>/local?...`。
//                    背后是磁盘上的一张图，压根没有「释放」这回事。
// 两者都只做 clear()，真正的 blob 回收统一走 `releaseImageCache()`。
const coverUrls = ref<Map<string, string>>(new Map())
const localCoverUrls = ref<Map<string, string>>(new Map())

// 切换暂停/恢复（按下载ID）
async function togglePause(downloadId: string) {
  try {
    const inQueue = await invoke<boolean>('is_in_queue', { downloadId })
    const isActivePaused = await invoke<boolean>('is_paused', { downloadId })
    const isActiveTask = await invoke<boolean>('is_downloading', { downloadId })
    // 从 DB 获取当前项的信息（用于恢复）
    const cacheItem = videoCache.value.find(i => i.id === downloadId)

    // 优先处理前端管理的暂停状态（DB/内存中 status 明确为 paused）
    if (cacheItem?.status === 'paused') {
      const setup = (await import('../core/store')).setupStore()
      const maxConcurrent = setup.maxConcurrentDownloads || 2
      if (inQueue) {
        // 已在队列中（暂停让出后未移除队列）→ 直接恢复（设 paused=false）
        const result = await invoke<string>('resume_download', {
          downloadId,
          maxConcurrent,
        })
        pauseStates.value.set(downloadId, false)
        queuePositions.value.delete(downloadId)
        if (result === 'queued') {
          queuePositions.value.set(downloadId, 1)
          showShortToast(t('player.cacheQueued'))
        }
        videoCache.value = videoCache.value.map(item =>
          item.id === downloadId ? { ...item, status: 'downloading', progress: 0 } : item
        )
      } else {
        // 不在队列中（如应用重启后）→ 重新加入下载队列
        // 目录不可写就先别加，标失败等用户授权
        if (setup.videoSavePath && !(await ensureStorageReady(setup.videoSavePath))) {
          videoCache.value = videoCache.value.map(item =>
            item.id === downloadId ? { ...item, status: 'failed', progress: 0 } : item
          )
          await updateDownloadProgress(downloadId, 0, 'failed')
          showShortToast(t('player.cacheStorageDenied'))
          return
        }
        // 下载地址是本地转发服务，端口没起来时发出去必然失败
        await ensureProxyPort()
        const result = await invoke<string>('download_video', {
          url: cacheItem?.url || '',
          // 与 retryDownload 同款兜底：没有落库路径时按标准命名重建，
          // 而不是拿 id 当裸文件名落到进程工作目录里。
          filePath:
            cacheItem?.filePath ||
            buildAria2Filename(cacheItem?.title || downloadId, downloadId, cacheItem?.author || '', '.mp4'),
          downloadId,
          maxConcurrent,
        })
        pauseStates.value.set(downloadId, false)
        queuePositions.value.delete(downloadId)
        if (result === 'queued') {
          queuePositions.value.set(downloadId, 1)
          showShortToast(t('player.cacheQueued'))
        }
        videoCache.value = videoCache.value.map(item =>
          item.id === downloadId ? { ...item, status: 'downloading', progress: 0 } : item
        )
      }
    } else if (isActivePaused) {
      // Rust 端已标记暂停但下载循环尚未让出 → 取消暂停信号
      const setup = (await import('../core/store')).setupStore()
      await invoke('unpause_download', {
        downloadId,
        maxConcurrent: setup.maxConcurrentDownloads || 2,
      })
      pauseStates.value.set(downloadId, false)
    } else if (isActiveTask) {
      // 有活跃 execute_download 任务正在运行 → 暂停下载
      const setup = (await import('../core/store')).setupStore()
      const maxConcurrent = setup.maxConcurrentDownloads || 2
      await invoke('pause_download', { downloadId, maxConcurrent })
      pauseStates.value.set(downloadId, true)
    } else if (inQueue) {
      // 在等待队列中（有 spawned task=false，即尚未开始下载）→ 取消排队，标记暂停
      const setup = (await import('../core/store')).setupStore()
      await invoke('cancel_download', {
        downloadId,
        maxConcurrent: setup.maxConcurrentDownloads || 2,
      })
      queuePositions.value.delete(downloadId)
      pauseStates.value.set(downloadId, true)
      videoCache.value = videoCache.value.map(item =>
        item.id === downloadId ? { ...item, status: 'paused', progress: 0 } : item
      )
      updateDownloadProgress(downloadId, 0, 'paused')
      showShortToast(t('offlineCache.cachePaused'))
    } else if (cacheItem) {
      // 兜底：项在 DB 中但不在 Rust 内存队列（如重启后 syncDownloadStates 尚未执行完）
      // 标记为暂停，等待 syncDownloadStates 的恢复流程处理
      pauseStates.value.set(downloadId, true)
      videoCache.value = videoCache.value.map(item =>
        item.id === downloadId ? { ...item, status: 'paused', progress: 0 } : item
      )
      updateDownloadProgress(downloadId, 0, 'paused')
    }
    pauseStates.value = new Map(pauseStates.value)
    queuePositions.value = new Map(queuePositions.value)
  } catch (e) {
    console.error('切换暂停状态失败:', e)
  }
}

// 加载远程封面（走 getImageIwara 二进制代理，拿回来的是 blob URL）
async function loadRemoteCover(item: CacheItem) {
  if (!item.img || coverUrls.value.has(item.id)) return
  try {
    const url = await getImageIwara(item.img, item.ai)
    coverUrls.value.set(item.id, url)
    coverUrls.value = new Map(coverUrls.value)
  } catch {
    coverUrls.value.set(item.id, '')
    coverUrls.value = new Map(coverUrls.value)
  }
}

// 加载封面图片。
//
// 顺序是「本地优先」：下载时封面已经落到视频同目录了，用本地转发地址显示
// 既快又能在断网时用 —— 这正是 A4 批的目的。本地路径不存在（老记录没这列、
// 或者图片条目还没下完）才回退到原来的远程代理。
//
// 故意不 await 远程那一步的失败：远程拉不到时 coverUrls 里存 ''，模板会
// 退回 item.img 直接当 src 用。
async function loadCover(item: CacheItem) {
  if (item.coverLocalPath && !localCoverUrls.value.has(item.id)) {
    try {
      const url = await localFileUrl(item.coverLocalPath)
      localCoverUrls.value.set(item.id, url)
      localCoverUrls.value = new Map(localCoverUrls.value)
    } catch (e) {
      console.warn('生成本地封面地址失败:', e)
    }
  }
  // 本地封面已经在手，就不用再为同一张图跑一次网络请求（离线时那次请求
  // 还要等到超时才放弃）。
  if (localCoverUrls.value.has(item.id)) return
  await loadRemoteCover(item)
}

// 本地封面打不开时（文件被删 / 图片条目还没下完 / 转发服务没起来）退回远程。
//
// 这一步不能省：`coverLocalPath` 只是一个「应该在那」的断言，磁盘不认账。
async function handleCoverError(item: CacheItem) {
  if (!localCoverUrls.value.has(item.id)) return
  localCoverUrls.value.delete(item.id)
  localCoverUrls.value = new Map(localCoverUrls.value)
  // 已经有 blob 封面（或已判定远程失败）就不再回头拉一遍，否则 src 一变
  // 又会触发一次 error，来回打转。
  if (!coverUrls.value.has(item.id)) await loadRemoteCover(item)
}

// 模板里用哪个地址：本地 > 远程 blob > 远程原链 > 空
function coverSrc(item: CacheItem): string {
  return localCoverUrls.value.get(item.id) || coverUrls.value.get(item.id) || item.img || ''
}

// 批量加载封面
function loadCovers(items: CacheItem[]) {
  items.forEach(item => loadCover(item))
}

// 元数据缺失判定：简介和标签一个都没存下来。
//
// 这两样都来自详情接口；下载时接口没返回过（或者记录是这次升级之前录的，
// 两个字段直接是 NULL）就会出现。判据只要「都没值」—— 有简介没标签也算
// 拿到了元数据，不该打记号。
function isMetadataMissing(item: CacheItem): boolean {
  const noBody = !item.body || item.body.trim() === ''
  const noTags = !item.tags || item.tags.length === 0
  return noBody && noTags
}

// 对话框状态
const deleteDialog = ref(false);
const deleteTargetId = ref<string | null>(null);
const stopDialog = ref(false);
const stopTargetId = ref<string | null>(null);

// 加载更多数据
const loadMoreData = async ({ done }: InfiniteScrollLoadState = { done: () => {} }) => {
  if (videoIsLoading.value || videoHasFinished.value) return

  videoIsLoading.value = true

  try {
    const res = await getDownloadCacheList(page.value, pageSize)
    if (res.length > 0) {
      if (page.value === 0 && videoState.value === 'loading') {
        videoState.value = 'success'
      }
      videoCache.value = [...videoCache.value, ...res]
      loadCovers(res)
      // 顺手静默量一遍新加载这批的文件大小（不阻塞列表渲染，不弹任何提示）
      void runSilentIntegrityCheck(res.map(item => item.id))
      page.value++
      done('ok')
    } else {
      videoHasFinished.value = true
      if (page.value === 0 && videoState.value === 'loading') {
        videoState.value = 'empty'
      }
      done('empty')
    }
  } catch (error) {
    console.error('加载缓存列表失败:', error)
    showShortToast(t('offlineCache.loadFailed'))
    if (page.value === 0 && videoState.value === 'loading') {
      videoState.value = 'failed'
    } else {
      videoLoadMoreFailed.value = true
    }
    done('error')
  } finally {
    videoIsLoading.value = false
  }
}

// 弹出停止确认（按下载ID）
const confirmStop = (id: string) => {
  stopTargetId.value = id
  stopDialog.value = true
}

// 取消停止
const cancelStop = () => {
  stopDialog.value = false
  stopTargetId.value = null
}

// 执行停止下载（按下载ID）
async function confirmStopDownload() {
  if (!stopTargetId.value) return
  const targetItem = videoCache.value.find(i => i.id === stopTargetId.value)
  try {
    const setup = (await import('../core/store')).setupStore()
    await invoke('cancel_download', {
      downloadId: stopTargetId.value,
      maxConcurrent: setup.maxConcurrentDownloads || 2,
    })
  } catch (e) {
    console.error('取消下载命令失败:', e)
  }
  // 清理可能残留的局部文件（队列中的项没有执行中的任务来清理文件）
  if (targetItem?.filePath) {
    invoke('remove_file', { filePath: targetItem.filePath }).catch(() => {})
  }
  try {
    await updateDownloadProgress(stopTargetId.value, 0, 'cancelled')
  } catch (e) {
    console.error('更新数据库状态失败:', e)
  }
  // 同步更新内存状态（无论 DB 是否成功）
  videoCache.value = videoCache.value.map(item =>
    item.id === stopTargetId.value ? { ...item, status: 'cancelled', progress: 0 } : item
  )
  showShortToast(t('player.cacheCancelled'))
  stopDialog.value = false
  stopTargetId.value = null
}

// 重试下载（直接重新下载）
/**
 * 给「还没有本地封面」的条目补一张，发车即走（不 await）。
 *
 * 只补视频条目：插画条目的封面就是它自己的原图，下载完成后天然就在文件上，
 * 不需要额外的 sidecar。老记录（这次升级之前下的）没有 cover_local_path，
 * 重下一次正好顺手补齐，比让用户看到永久裂图强。
 *
 * 一切失败都只 warn：封面是锦上添花，绝不能让重下失败。
 */
function backfillCover(id: string, item: CacheItem, targetPath: string) {
  if (item.coverLocalPath || !item.img) return
  const sep = Math.max(targetPath.lastIndexOf('/'), targetPath.lastIndexOf('\\'))
  // 没有目录（Android 上 filePath 可能就是裸文件名）时干脆不补：
  // 否则封面会落到进程工作目录，一个用户永远找不到的地方。
  if (sep < 0) return
  const dot = targetPath.lastIndexOf('.')
  const base = dot > sep ? targetPath.slice(0, dot) : targetPath
  const coverPath = `${base}.cover.jpg`
  invoke<string>('download_asset', { url: item.img, filePath: coverPath })
    .then(async () => {
      await updateDownloadMetadata(id, { coverLocalPath: coverPath })
      videoCache.value = videoCache.value.map(i =>
        i.id === id ? { ...i, coverLocalPath: coverPath } : i
      )
      localCoverUrls.value.delete(id)
      localCoverUrls.value = new Map(localCoverUrls.value)
      void loadCover({ ...item, coverLocalPath: coverPath })
    })
    .catch(e => console.warn('补封面失败（不影响下载）:', e))
}

// ===== 重试策略：指数退避 + 不可重试码 =====
//
// 「点了就立刻再发一次」的问题不是慢，而是**看不出区别**：磁盘满、缺权限、上游
// 断流全都是同一秒失败、同一个文案，用户连点五次，屏幕上闪过五次「缓存失败」，
// 什么信息也没多出来。这里做三件事：
//
//   1. 失败后进入冷却，时间按 2 的幂增长（3s → 6s → 12s → 24s → 48s，封顶 60s）；
//      冷却期内点重试直接告诉他还有几秒，不发请求。
//   2. 区分「再试一次可能就好」和「再试一百次也一样」。后者（磁盘满、没权限、
//      目标不是文件、上游回的不是媒体）直接给最长冷却，避免用户白点。
//   3. 下载真的完成才清零计数 —— 成功一次就把「这货老是失败」的印象抹掉。
//
// 计数只活在内存里：进程重启后历史无从考证，而且重置成 0 恰是用户期望
// （重新打开 App 再试一次）。落库反而会让「上次失败过」变成永久包袱。
const RETRY_BASE_DELAY_MS = 3_000
const RETRY_MAX_DELAY_MS = 60_000
const RETRY_MAX_ATTEMPTS = 5

// 判据来自 `src-tauri/src/errors.rs` 的码表。列在这里的都是「条件不变就不会好」：
// 磁盘满 / 权限缺失 / 目标路径不是普通文件 / 上游回的不是媒体 / 换不出 URL。
// 反过来 `E_DOWNLOAD_REQUEST`、`E_READ_STREAM`、`E_DOWNLOAD_TRUNCATED`、
// `E_PROXY_NOT_READY`、5xx 都属于「网络或时序问题」，值得退避后再试。
const NON_RETRYABLE_CODES = new Set<string>([
  'E_CREATE_DIR',
  'E_OPEN_FILE',
  'E_CREATE_FILE',
  'E_WRITE_FILE',
  'E_FLUSH_FILE',
  'E_SYNC_FILE',
  'E_STORAGE_NO_SETTINGS_PAGE',
  'E_STORAGE_NOT_NEEDED',
  'E_DIR_NOT_FOUND',
  'E_DOWNLOAD_NOT_MEDIA',
  'E_DOWNLOAD_NOT_A_FILE',
  'E_DOWNLOAD_CLIENT_BUILD',
])

interface RetryState {
  /** 连续失败次数（成功一次归零） */
  attempts: number
  /** 冷却结束的时刻戳；0 表示没在冷却 */
  nextAt: number
}

const retryStates = ref<Map<string, RetryState>>(new Map())
// 只为驱动倒计时重新渲染：模板里的剩余秒数是用 Date.now() 现算的，
// 没有这个 tick 计数器就不会更新。
const retryTick = ref(0)
let retryTicker: ReturnType<typeof setInterval> | null = null

function stopRetryTicker() {
  if (retryTicker) {
    clearInterval(retryTicker)
    retryTicker = null
  }
}

// 只在真的有冷却项时才跑定时器，空闲时不留一个每秒醒来的 interval
function ensureRetryTicker() {
  if (retryTicker) return
  retryTicker = setInterval(() => {
    retryTick.value++
    const now = Date.now()
    let cooling = false
    for (const state of retryStates.value.values()) {
      if (state.nextAt > now) {
        cooling = true
        break
      }
    }
    if (!cooling) stopRetryTicker()
  }, 1000)
}

/** 剩余冷却秒数（向上取整）；0 表示现在就能重试。 */
function retryRemaining(id: string): number {
  // 读一下 tick 建立响应式依赖，否则倒计时不会刷新
  void retryTick.value
  const state = retryStates.value.get(id)
  if (!state || !state.nextAt) return 0
  const remaining = state.nextAt - Date.now()
  return remaining > 0 ? Math.ceil(remaining / 1000) : 0
}

/** 记一次失败，算出下一次可重试的时间。 */
function noteRetryFailure(id: string, error: unknown, forceNonRetryable = false) {
  const code = errorCodeOf(error)
  const attempts = (retryStates.value.get(id)?.attempts ?? 0) + 1

  let delay: number
  if (forceNonRetryable || (code !== '' && NON_RETRYABLE_CODES.has(code))) {
    // 这类错误退避多久都一样，直接给封顶值，别让它一秒一次地撞墙
    delay = RETRY_MAX_DELAY_MS
  } else if (attempts >= RETRY_MAX_ATTEMPTS) {
    delay = RETRY_MAX_DELAY_MS
  } else {
    // 3s, 6s, 12s, 24s …（第一次失败就等 3 秒，别一上来罚太重）
    delay = Math.min(RETRY_BASE_DELAY_MS * 2 ** (attempts - 1), RETRY_MAX_DELAY_MS)
  }

  retryStates.value.set(id, { attempts, nextAt: Date.now() + delay })
  retryStates.value = new Map(retryStates.value)
  ensureRetryTicker()
}

/** 下载真的完成：把失败计数清掉。 */
function noteRetrySuccess(id: string) {
  if (!retryStates.value.has(id)) return
  retryStates.value.delete(id)
  retryStates.value = new Map(retryStates.value)
}

/** 现在能不能重试；不能就返回给用户看的原因，能就返回空串。 */
function retryBlockReason(id: string): string {
  const remaining = retryRemaining(id)
  if (remaining <= 0) return ''
  return t('offlineCache.retryIn', { seconds: remaining })
}

// ===== 重下 =====
//
// 这条路径原是手写的第三份下载流程（另两份在 player/info.vue 与
// image/info.vue），因此漏掉了公共 helper 里的几件事：
//   · 落库时把 longNum/viewNum/likeNum/isR18 全传 0/false —— 而
//     `upsertDownloadCache` 的 ON CONFLICT 分支会把这些列一起覆盖，于是重下一次，
//     播放量、点赞数、R18 标记全被抹成零；
//   · 没有判重 —— 连点两下会发两条 download_video 抢同一个 downloadId，
//     界面却已经把状态改成了 downloading，从此和真实状态对不上；
//   · 失败一律弹「缓存失败」—— 磁盘满、缺「所有文件访问权限」、上游断流
//     在用户眼里一模一样，没法自助。
// 现在统一走 startMediaDownload，差异全部走参数。错误原因由
// `translateRustError` 按 Rust 的 31 个错误码取文案（24 份语言包都齐）。

// 正在重下的条目。判重之外再加一道本页级的闸：连点时第二次 invoke 还没回来，
// Rust 侧的 is_downloading 也可能还没置位（invoke 在飞），两边都拦不住。
const retryingIds = new Set<string>()

async function retryDownload(id: string) {
  const item = videoCache.value.find(i => i.id === id)
  if (!item || !item.url) return
  if (retryingIds.has(id)) return

  // 冷却期内不发请求，但要让用户知道为什么没动静
  const blocked = retryBlockReason(id)
  if (blocked) {
    showShortToast(blocked)
    return
  }

  retryingIds.add(id)

  const markFailed = () => {
    videoCache.value = videoCache.value.map(i =>
      i.id === id ? { ...i, status: 'failed', progress: 0 } : i
    )
  }

  // 立即更新内存状态，别让用户以为点击没生效
  videoCache.value = videoCache.value.map(i =>
    i.id === id ? { ...i, status: 'downloading', progress: 0 } : i
  )

  try {
    const setup = (await import('../core/store')).setupStore()
    const saveDir = setup.videoSavePath

    // 上一次下到的可能是错误页（HTML / JSON / m3u8）。这种情况下**不能**续传：
    // download_inner 看到文件非空就会带 `Range: bytes=<已有>-`，服务器若好心回
    // 206，那些垃圾字节就被当成视频开头永久留在文件里了。
    // 完整性问题里只有 truncated 值得续（缺的是尾巴），其余一律从零来。
    // 注意：`truncated` 之外的脏文件连「文件已丢失/损坏」的判定记录一起清掉，
    // 否则重下过程中列表还挂着上一次的「文件已丢失」文案。
    const known = integrityMap.value.get(id)
    if (known && known.verdict !== 'ok' && known.verdict !== 'truncated' && item.filePath) {
      await invoke('remove_file', { filePath: item.filePath }).catch(() => {})
    }
    if (known) clearIntegrity(id)

    const status = await startMediaDownload({
      downloadId: item.id,
      url: item.url,
      saveDir,
      // 有落库路径就原样沿用：重新拼文件名会让同一个作品落到第二个文件上，
      // 续传的 Range 从头开始（旧文件白下），磁盘上还多一份副本。
      existingFilePath: item.filePath || undefined,
      // 没有落库路径（老记录、用户换过目录）时按标准命名重建，
      // 而不是拿 id 当裸文件名丢进进程工作目录。
      filename: buildAria2Filename(item.title, item.id, item.author, '.mp4'),
      // 并发上限在 invoke 前一刻才读（setup 是响应式 store，晚读拿到的是最新值），
      // 跟播放页的 `() => setupStore().maxConcurrentDownloads` 等价。
      maxConcurrent: () => setup.maxConcurrentDownloads || 2,
      // 元数据原样透传。这里以前是 0/0/0/false，重下一次就把列表上的
      // 播放量、点赞数、R18 标记一起清零了。
      cache: {
        title: item.title,
        author: item.author,
        coverUrl: item.img,
        longNum: Number(item.longNum) || 0,
        viewNum: Number(item.viewNum) || 0,
        likeNum: Number(item.likeNum) || 0,
        isR18: item.isR18,
        ai: item.ai,
      },
      t,
      // 失败原因按错误码取文案：磁盘满 / 权限 / 断流各自说清楚
      describeFailure: error => translateRustError(error, t, 'player.cacheFailed'),
      // helper 的 catch 分支已经落库 + 弹过 toast，这里只负责算下一次什么时候能再试
      onFailure: error => noteRetryFailure(id, error),
      // 补封面要用 helper 算好的最终路径（可能刚被 resolve_file_path 改过），
      // 别在外面自己再拼一次。
      afterCacheDetached: filePath => backfillCover(id, item, filePath),
    })

    if (status === 'queued') {
      // 加入等待队列，之后由 download-progress 事件更新进度和状态
      showShortToast(t('player.cacheQueued'))
    } else if (status === 'duplicate') {
      // 其实已经在下载 / 排队中：保持 downloading 才是对的，别回退成失败
      queuePositions.value = new Map(queuePositions.value)
    } else if (status === 'storage-denied') {
      // helper 已经弹过 player.cacheStorageDenied；失败态是 helper 唯一不落库的分支
      markFailed()
      await updateDownloadProgress(id, 0, 'failed')
      // 没进 helper 的 catch，重试计数得自己记；权限类属于不可重试
      noteRetryFailure(id, '', true)
    } else if (status === 'cancelled') {
      videoCache.value = videoCache.value.map(i =>
        i.id === id ? { ...i, status: 'cancelled', progress: 0 } : i
      )
    } else {
      // 'failed'：helper 已落库 + 已按错误码弹过具体原因
      markFailed()
    }
  } catch (e) {
    console.error('重试下载失败:', e)
    markFailed()
    await updateDownloadProgress(item.id, 0, 'failed')
    noteRetryFailure(id, e)
    showShortToast(translateRustError(e, t, 'player.cacheFailed'))
  } finally {
    retryingIds.delete(id)
  }
}

// 点开之前确认这条的文件状态是「已知的」。
// 刚进页面就点第一条时，静默检查可能还在排队，记录里什么都没有；
// 这时候补量一条（单文件，很便宜），免得把用户送进一个播不了的播放页。
// 返回 true 表示已确认文件丢失/损坏，调用方应该走重下而不是播放。
async function ensureFileStateKnown(item: CacheItem): Promise<boolean> {
  if (integrityMap.value.has(item.id) || !item.filePath) return false
  try {
    const [result] = await checkLocalFiles([
      { path: item.filePath, expectedSize: item.fileSize || 0 },
    ])
    if (result) setIntegrity(item.id, result)
  } catch (error) {
    // 量不出来不当成坏文件，交给播放页自己判断
    console.warn('打开前检查文件失败:', error)
    return false
  }
  return isFileLost(item)
}

// 点击列表项
async function handleItemClick(item: CacheItem) {
  // 长按刚刚触发过选择模式：这次 click 是长按的尾巴，吞掉，别顺带播放
  if (consumeClickSuppression()) return
  // 多选模式下点击只用来勾选，不要触发播放/重试
  if (selectionMode.value) {
    toggleSelected(item.id)
    return
  }
  if (item.status === 'completed') {
    // 已经量过、且文件明显坏了（被删/被清/被截断）→ 直接重新下载，
    // 别让用户点进播放页才看到一个空播放器。
    const lost = await ensureFileStateKnown(item)
    const integrity = integrityMap.value.get(item.id)
    if (lost || (integrity && !isPlayable(integrity))) {
      if (integrity) showShortToast(describeVerdict(integrity))
      void retryDownload(item.id)
      return
    }
    // 已完成且文件健在 → 走内置播放器（支持离线起播）
    playCacheVideo(item)
  } else if (item.status === 'failed' || item.status === 'cancelled') {
    // 失败/已停止 → 重新下载
    void retryDownload(item.id)
  }
  // 下载中 → 无反应
}

// 桌面端：右键 = 进入多选（并 preventDefault 掉系统菜单）
// Android 触摸长按也会抛一次 contextmenu，先 cancel 掉手势计时器，
// 否则计时器随后再触发一次，会把刚进的选择模式又退掉。
function handleItemContextMenu(item: CacheItem) {
  longPress.cancel()
  if (!selectionMode.value) {
    enterSelectionMode()
  }
  // 右键那一下顺便把这一项勾上，符合「右键点谁就选谁」的直觉
  if (!selectedIds.value.has(item.id)) {
    toggleSelected(item.id)
  }
}

// Ctrl / Meta + 点击 = 勾选（桌面端等价手势）
// 参数类型放成 `MouseEvent | KeyboardEvent`：Vuetify 的 `v-list-item` 点击回调
// 签名就是这么宽的（键盘激活也算 click），只写成 `MouseEvent` 在 strict 下过不去。
// 两者都有 `ctrlKey` / `metaKey`，逻辑不用改。
function handleItemClickWithModifier(event: MouseEvent | KeyboardEvent, item: CacheItem) {
  if (event.ctrlKey || event.metaKey) {
    if (!selectionMode.value) enterSelectionMode()
    toggleSelected(item.id)
    return
  }
  handleItemClick(item)
}

// 弹出删除确认
const confirmRemove = (id: string) => {
  deleteTargetId.value = id
  deleteDialog.value = true
}

// 取消删除
const cancelDelete = () => {
  deleteDialog.value = false
  deleteTargetId.value = null
}

// 执行删除（含清理封面URL和文件）
const removeCache = async () => {
  if (!deleteTargetId.value) return
  const targetItem = videoCache.value.find(i => i.id === deleteTargetId.value)
  try {
    // coverUrls 里存的是 getImageIwara 返回的 blob URL，**所有权在 core/api/iwara.ts
    // 的 LRU 缓存**（120 条 / 32MB，由它自己按淘汰和 releaseImageCache() 统一 revoke）。
    // 这里只把自己的引用摘掉，绝对不能 revokeObjectURL —— 那会把缓存里还活着的那条
    // 记录的 blob 解掉，之后任何人（含本页重新加载、播放器 poster）命中缓存都拿到
    // 失效 URL，裂图直到进程重启。localCoverUrls 里是 http://127.0.0.1/... 的
    // 转发地址，同样不是本页创建的对象。
    coverUrls.value.delete(deleteTargetId.value)
    coverUrls.value = new Map(coverUrls.value)
    localCoverUrls.value.delete(deleteTargetId.value)
    localCoverUrls.value = new Map(localCoverUrls.value)

    // 清理磁盘文件
    if (targetItem?.filePath) {
      await invoke('remove_file', { filePath: targetItem.filePath }).catch(() => {})
    }
    // 顺手清掉缓存下来的封面图，否则用户「删了缓存」磁盘上还留着缩略图。
    // 插画条目的 coverLocalPath 就是它自己的原图（上面已经删过），重复删一次
    // 只会报个文件不存在，被 catch 吃掉，无害。
    if (targetItem?.coverLocalPath && targetItem.coverLocalPath !== targetItem.filePath) {
      await invoke('remove_file', { filePath: targetItem.coverLocalPath }).catch(() => {})
    }

    await deleteDownloadCache(deleteTargetId.value)
    videoCache.value = videoCache.value.filter(item => item.id !== deleteTargetId.value)
    // 删除后列表为空 → 切换到空状态
    if (videoCache.value.length === 0) {
      videoState.value = 'empty'
      videoHasFinished.value = true
    }
    showShortToast(t('offlineCache.deleteSuccess'))
  } catch (error) {
    console.error('删除缓存失败:', error)
    showShortToast(t('offlineCache.deleteFailed'))
  } finally {
    deleteDialog.value = false
    deleteTargetId.value = null
  }
}

// 播放缓存视频
const playCacheVideo = (item: CacheItem) => {
  router.push(`/player/${item.id}`)
}

// ===== 完整性检查 =====
//
// 数据库里的「已完成」只是过去的断言：文件可能被系统清理、被别的工具改过，
// 也可能下载时被中断却留下了进度 100%。所以这里真去磁盘上量一遍大小。
const integrityMap = ref<Map<string, Integrity>>(new Map())

// 静默检查的节流参数（声明放在使用点之前，clearIntegrity 也要读它）
// 一次最多量 SILENT_CHECK_LIMIT 条，避免列表很长时一进页面就卡住；
// 刚量过的条目记时间戳：onMounted 与 onActivated 在首次进入时会连续触发两次
// reloadFromDB，没有这道去重就会把同一批文件量两遍。
const SILENT_CHECK_LIMIT = 60
const SILENT_RECHECK_MS = 10_000
const silentCheckedAt = new Map<string, number>()
let silentCheckRunning = false
// 检查进行中被新请求撞上时，把请求攒在这里，等这一轮结束再补
const silentCheckPending = new Set<string>()
let silentCheckHasFullRequest = false

function setIntegrity(id: string, value: Integrity) {
  integrityMap.value.set(id, value)
  integrityMap.value = new Map(integrityMap.value)
}

// 清掉某条目的完整性记录（重下 / 移动之后调用）
function clearIntegrity(id: string) {
  // 顺带把「刚量过」的时间戳也忘了，重下完成后要能立刻重新量
  silentCheckedAt.delete(id)
  if (!integrityMap.value.has(id)) return
  integrityMap.value.delete(id)
  integrityMap.value = new Map(integrityMap.value)
}

// 检查一批（下载刚完成时按 id 精确复核一条）
async function checkIntegrity(ids?: string[]) {
  const targets = (ids
    ? videoCache.value.filter(item => ids.includes(item.id))
    : videoCache.value
  ).filter(item => item.filePath)

  if (!targets.length) return

  try {
    const results = await checkLocalFiles(
      targets.map(item => ({ path: item.filePath, expectedSize: item.fileSize || 0 }))
    )
    results.forEach(result => {
      const owner = targets.find(item => item.filePath === result.path)
      if (owner) setIntegrity(owner.id, result)
    })
  } catch (error) {
    console.error('完整性检查失败:', error)
  }
}

// 静默版：翻页/激活时在后台串行量一遍，不弹对话框也不弹 toast，
// 只把结论写进 integrityMap，让列表项自己变红。
async function runSilentIntegrityCheck(ids?: string[]) {
  // 上一轮还没量完就翻页了：别丢掉这批 id（丢了第二页永远量不到），
  // 先记下，等当前这轮在 finally 里收尾时补一轮。
  if (silentCheckRunning) {
    if (ids) ids.forEach(id => silentCheckPending.add(id))
    else silentCheckHasFullRequest = true
    return
  }
  const now = Date.now()
  const targets = (ids
    ? videoCache.value.filter(item => ids.includes(item.id))
    : videoCache.value
  )
    .filter(item => item.filePath && item.status === 'completed')
    .filter(item => {
      const last = silentCheckedAt.get(item.id)
      return !last || now - last > SILENT_RECHECK_MS
    })
    .slice(0, SILENT_CHECK_LIMIT)

  if (!targets.length) {
    // 这一批都是刚量过的，但仍可能有别的批次在排队，交给 flush 统一处理
    flushPendingSilentCheck()
    return
  }

  silentCheckRunning = true
  try {
    // 串行：一条一条量，把 IO 摊开，避免和封面加载抢带宽/句柄
    for (const item of targets) {
      const result = await checkLocalFiles([
        { path: item.filePath, expectedSize: item.fileSize || 0 },
      ])
      if (result[0]) setIntegrity(item.id, result[0])
      silentCheckedAt.set(item.id, Date.now())
    }
  } catch (error) {
    // 静默检查失败不打扰用户，下次激活会再试
    console.warn('后台完整性检查失败:', error)
  } finally {
    silentCheckRunning = false
    flushPendingSilentCheck()
  }
}

// 把排队期间攒下的请求补跑一轮（一次就好：下一轮自身还会再 flush）
function flushPendingSilentCheck() {
  if (silentCheckRunning) return
  if (!silentCheckPending.size && !silentCheckHasFullRequest) return
  const ids = silentCheckHasFullRequest ? undefined : [...silentCheckPending]
  silentCheckPending.clear()
  silentCheckHasFullRequest = false
  void runSilentIntegrityCheck(ids)
}

// 列表项上要显示的完整性提示（没问题就不占位）
function integrityHint(item: CacheItem): string {
  const result = integrityMap.value.get(item.id)
  if (!result || result.verdict === 'ok') return ''
  return describeVerdict(result)
}

function integrityBroken(item: CacheItem): boolean {
  const result = integrityMap.value.get(item.id)
  return !!result && !isPlayable(result)
}

// 本地文件没了/坏了：列表上不能继续显示「缓存完成」，改成明确的丢失提示
function isFileLost(item: CacheItem): boolean {
  if (item.status !== 'completed') return false
  const result = integrityMap.value.get(item.id)
  if (!result) return false
  return (
    result.verdict === 'missing' ||
    result.verdict === 'empty' ||
    result.verdict === 'size_mismatch' ||
    result.verdict === 'truncated' ||
    result.verdict === 'not_video' ||
    result.verdict === 'unreadable'
  )
}

// 丢失/损坏的具体文案：完全没了和「不完整」分开说，用户才知道要不要重下
function fileLostText(item: CacheItem): string {
  const result = integrityMap.value.get(item.id)
  if (!result) return ''
  if (result.verdict === 'missing') return t('offlineCache.fileLost')
  return t('offlineCache.fileIncomplete')
}

// ===== 多选与批量移动 =====
const selectionMode = ref(false)
const selectedIds = ref<Set<string>>(new Set())
const moveDialog = ref(false)
const moveBusy = ref(false)
const moveDestDir = ref('')

function enterSelectionMode() {
  selectionMode.value = true
}

function exitSelectionMode() {
  selectionMode.value = false
  selectedIds.value = new Set()
}

// 长按任意条目：没在多选里就进去；已经在多选里就退出去
const longPress = useLongPress<CacheItem>((item) => {
  if (selectionMode.value) {
    exitSelectionMode()
    return
  }
  enterSelectionMode()
  // 长按的那一项顺手勾上，省一次点击
  if (!selectedIds.value.has(item.id)) toggleSelected(item.id)
})
const consumeClickSuppression = longPress.consumeClickSuppression

function toggleSelected(id: string) {
  const next = new Set(selectedIds.value)
  if (next.has(id)) next.delete(id)
  else next.add(id)
  selectedIds.value = next
}

function selectedItems(): CacheItem[] {
  return videoCache.value.filter(item => selectedIds.value.has(item.id) && item.filePath)
}

// 调系统目录选择器（Android 走插件，桌面走 dialog）
async function pickDestDir(): Promise<string | null> {
  try {
    if (/android/i.test(navigator.userAgent)) {
      const result = await invoke<{ path?: string }>('plugin:device|pick_folder', {
        payload: { initialPath: moveDestDir.value || undefined },
      })
      return result?.path ?? null
    }
    const { open } = await import('@tauri-apps/plugin-dialog')
    return (await open({ directory: true, multiple: false })) as string | null
  } catch (error) {
    console.error('选择目录失败:', error)
    return null
  }
}

async function chooseDestDir() {
  const picked = await pickDestDir()
  if (picked) moveDestDir.value = picked
}

/**
 * 把封面文件搬到视频的新目录，返回封面在新目录里的路径（失败返回 null）。
 *
 * 封面是视频的「sidecar」：文件名由视频路径派生（`<视频名去扩展名>.cover.jpg`），
 * 所以视频一搬，封面路径就必须跟着重算，否则本地封面永远 404。
 * 复用 Rust 的 move_local_files（单个文件也是一批），不另开命令。
 *
 * 注意传进来的是**视频的新路径**：`item.filePath` 在调用点已经被改成新值了，
 * 但 items 数组里那份快照还是旧路径，不能指望它。
 */
async function moveCoverSidecar(coverPath: string, newFilePath: string): Promise<string | null> {
  const sep = Math.max(newFilePath.lastIndexOf('/'), newFilePath.lastIndexOf('\\'))
  if (sep < 0) return null
  const destDir = newFilePath.slice(0, sep)
  try {
    const [outcome] = await moveLocalFiles([coverPath], destDir)
    // 搬不动就返回 null，调用方保留原值：封面文件本身没坏，只是留在了旧目录，
    // 列表里它会回退到远程封面，不会裂图。
    return outcome?.ok ? outcome.to : null
  } catch (e) {
    console.warn('移动封面失败:', e)
    return null
  }
}

// 执行批量移动：搬文件 + 回写数据库里的新路径
async function runMove() {
  const items = selectedItems()
  if (!items.length || !moveDestDir.value) return

  moveBusy.value = true
  try {
    const outcomes = await moveLocalFiles(
      items.map(item => item.filePath),
      moveDestDir.value
    )

    let okCount = 0
    for (const outcome of outcomes) {
      if (!outcome.ok) {
        console.warn('移动失败:', outcome.from, outcome.detail)
        continue
      }
      okCount++
      // 路径变了，数据库里那条记录也得跟着改，否则下次点开直接 404
      const owner = items.find(item => item.filePath === outcome.from)
      if (owner) {
        await updateDownloadFilePath(owner.id, outcome.to)
        videoCache.value = videoCache.value.map(item =>
          item.id === owner.id ? { ...item, filePath: outcome.to } : item
        )
        // 原来的完整性结论是按旧路径量的，清掉让它按新路径重新算
        clearIntegrity(owner.id)

        // 封面跟着视频一起搬。不搬的话它在旧目录里成了孤儿：新目录下的本地
        // 转发地址直接 404，用户会看到封面在批量移动之后突然集体裂掉。
        //
        // 插画条目的 coverLocalPath 就是 filePath 本身（条目封面=原图），已经
        // 跟着上面搬过了，只要把路径字段同步成新值。
        if (owner.coverLocalPath) {
          const movedCover =
            owner.coverLocalPath === owner.filePath
              ? outcome.to
              : await moveCoverSidecar(owner.coverLocalPath, outcome.to)
          if (movedCover && movedCover !== owner.coverLocalPath) {
            await updateDownloadMetadata(owner.id, { coverLocalPath: movedCover }).catch(() => {})
            videoCache.value = videoCache.value.map(item =>
              item.id === owner.id ? { ...item, coverLocalPath: movedCover } : item
            )
            // 本地转发地址是按旧路径生成的，作废重取
            localCoverUrls.value.delete(owner.id)
            localCoverUrls.value = new Map(localCoverUrls.value)
            void loadCover({ ...owner, filePath: outcome.to, coverLocalPath: movedCover })
          }
        }
      }
    }

    showShortToast(
      okCount === outcomes.length
        ? t('offlineCache.moveSuccess', { count: okCount })
        : t('offlineCache.movePartial', { ok: okCount, total: outcomes.length })
    )
    moveDialog.value = false
    exitSelectionMode()
  } catch (error) {
    console.error('批量移动失败:', error)
    showShortToast(t('offlineCache.moveFailed'))
  } finally {
    moveBusy.value = false
  }
}

// ===== 扫描磁盘上「库里没记录」的孤儿文件 =====
//
// 换过保存目录、重装过应用、或者手工拷进来一批视频时，磁盘上有文件但库里
// 没有对应记录 —— 这些文件在列表里看不到，也就没法播放/移动。这里把它们捞出来。
const orphanDialog = ref(false)
const orphanBusy = ref(false)
const orphanFiles = ref<LocalFile[]>([])
const orphanSelected = ref<Set<string>>(new Set())
// 上次静默扫描的时间戳：每次激活都会想扫一遍，但目录很大时全盘扫很贵，
// 所以加个节流窗口，来回切页面不会反复扫。
const ORPHAN_SCAN_THROTTLE_MS = 30_000
let lastOrphanScanAt = 0

/**
 * 扫一遍磁盘上的孤儿文件。
 * silent = true：进页面时后台跑，不弹对话框、不弹 toast，只把结果塞进 orphanFiles，
 *              由页面顶部那行小字自己决定要不要露出来。
 * silent = false：用户主动打开清单时跑，保留原有的 toast 反馈和弹窗行为。
 */
async function runOrphanScan(silent: boolean) {
  if (!silent) {
    orphanDialog.value = true
  }
  orphanBusy.value = true
  orphanFiles.value = []
  orphanSelected.value = new Set()
  try {
    const setup = (await import('../core/store')).setupStore()
    const dir = setup.videoSavePath
    if (!dir) {
      // 没设保存目录就没得扫，静默跳过
      if (!silent) {
        showShortToast(t('offlineCache.noSavePath'))
        orphanDialog.value = false
      }
      return
    }
    const [scanned, known] = await Promise.all([
      scanLocalVideos(dir, 3),
      getAllDownloadCachePaths(),
    ])
    const knownPaths = new Set(known.map(entry => entry.filePath.replace(/\\/g, '/')))
    orphanFiles.value = scanned.filter(
      file => !knownPaths.has(file.path.replace(/\\/g, '/'))
    )
    if (!silent && !orphanFiles.value.length) {
      showShortToast(t('offlineCache.noOrphan'))
    }
  } catch (error) {
    console.error('扫描本地文件失败:', error)
    if (!silent) showShortToast(t('offlineCache.scanFailed'))
  } finally {
    orphanBusy.value = false
    lastOrphanScanAt = Date.now()
  }
}

// 静默扫描：每次页面激活都跑，但同一个节流窗口内不重复扫
async function runSilentOrphanScan() {
  if (orphanBusy.value) return
  if (Date.now() - lastOrphanScanAt < ORPHAN_SCAN_THROTTLE_MS) return
  await runOrphanScan(true)
}

// 顶部那行小字被点开时：清单已经在 orphanFiles 里了，直接开弹窗；
// 万一是空手点进来的（比如扫描被节流跳过），再补一次带反馈的扫描。
function openOrphanDialog() {
  if (orphanBusy.value) {
    orphanDialog.value = true
    return
  }
  orphanDialog.value = true
  if (!orphanFiles.value.length) {
    void runOrphanScan(false)
  }
}

function toggleOrphan(path: string) {
  const next = new Set(orphanSelected.value)
  if (next.has(path)) next.delete(path)
  else next.add(path)
  orphanSelected.value = next
}

function selectAllOrphans() {
  if (orphanSelected.value.size === orphanFiles.value.length) {
    orphanSelected.value = new Set()
  } else {
    orphanSelected.value = new Set(orphanFiles.value.map(file => file.path))
  }
}

// 把选中的孤儿文件搬到目标目录（就一件事：归拢到统一位置）
async function moveOrphans() {
  const paths = [...orphanSelected.value]
  if (!paths.length || !moveDestDir.value) return

  orphanBusy.value = true
  try {
    const outcomes = await moveLocalFiles(paths, moveDestDir.value)
    const okCount = outcomes.filter(outcome => outcome.ok).length
    showShortToast(
      okCount === outcomes.length
        ? t('offlineCache.moveSuccess', { count: okCount })
        : t('offlineCache.movePartial', { ok: okCount, total: outcomes.length })
    )
    orphanDialog.value = false
  } catch (error) {
    console.error('移动孤立文件失败:', error)
    showShortToast(t('offlineCache.moveFailed'))
  } finally {
    orphanBusy.value = false
  }
}

function formatSize(bytes: number): string {
  if (bytes >= 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024 * 1024)).toFixed(1)} GB`
  if (bytes >= 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
  if (bytes >= 1024) return `${(bytes / 1024).toFixed(0)} KB`
  return `${bytes} B`
}

// 按日期分组数据
const groupedVideoCache = computed(() => {
  const grouped: Record<string, CacheItem[]> = {}
  const today = new Date().toISOString().split('T')[0]

  videoCache.value.forEach(item => {
    const date = item.cacheDate || today
    if (!grouped[date]) {
      grouped[date] = []
    }
    grouped[date].push(item)
  })

  return grouped
})

const videoListView = ref()
let videoScrollTop = 0
let unlistenProgress: (() => void) | null = null

function handleVideoScroll(event: Event): void {
  videoScrollTop = (event.target as HTMLElement).scrollTop
}

// 监听下载进度和完成/失败/排队事件
//
// 注意这里**只更新界面状态**，不写数据库：落库由 core/downloads.ts 的全局
// 监听器负责。它随应用启动就装好了，不会因为用户离开这个页面而失效 ——
// 而在页面上再写一份的话，两边会互相覆盖（比如页面以为还是 downloading，
// 全局已经写了 completed），重启后看到的状态就是随机的。
async function setupProgressListener() {
  // 下载进度
  const unlisten1 = await listen<{ download_id: string; downloaded: number; total: number; percentage: number; file_path?: string }>(
    'download-progress',
    (event) => {
      const { download_id, percentage, file_path, total } = event.payload
      const isComplete = percentage >= 100
      // 收到进度 → 不在暂停状态
      pauseStates.value.set(download_id, false)
      pauseStates.value = new Map(pauseStates.value)
      // 收到进度 → 不在等待队列中
      queuePositions.value.delete(download_id)
      queuePositions.value = new Map(queuePositions.value)
      // 按 download_id 精确匹配
      videoCache.value = videoCache.value.map(item => {
        if (item.id === download_id) {
          return {
            ...item,
            progress: percentage,
            status: item.status === 'downloading' ? (isComplete ? 'completed' : 'downloading') : item.status,
            // 只要有 file_path 就更新（暂停恢复后需要磁盘路径）
            filePath: file_path ? file_path : item.filePath,
            // total 是服务器声明的完整大小：记下来，完整性检查才有参照物
            fileSize: total && total > 0 ? total : item.fileSize
          }
        }
        return item
      })
      // 下载刚完成 → 立刻量一遍大小，别等用户点开才发现文件是坏的
      if (isComplete) {
        // 成功一次就把「老是失败」的账清掉，下次点重试不用等冷却
        noteRetrySuccess(download_id)
        void checkIntegrity([download_id])
      }
    }
  )

  // 下载失败事件（Rust 端在 download_video 出错时发射）
  const unlisten2 = await listen<{ download_id: string; error: string; status: string }>(
    'download-failed',
    (event) => {
      const { download_id, error: failReason, status: newStatus } = event.payload
      const resolvedStatus = newStatus || 'failed'
      videoCache.value = videoCache.value.map(item => {
        if (item.id === download_id) {
          // cancelled 是主动停止，无条件接受（可能覆盖 'downloading' 竞态）
          if (resolvedStatus === 'cancelled') {
            return { ...item, status: 'cancelled', progress: 0 }
          }
          // failed 只覆盖仍在 'downloading' 的项
          if (item.status === 'downloading') {
            return { ...item, status: 'failed', progress: 0 }
          }
        }
        return item
      })
      queuePositions.value.delete(download_id)
      queuePositions.value = new Map(queuePositions.value)
      // 失败原因得让用户看见。「只下了几百字节就报完成」那种 bug 之所以难察觉，
      // 就是因为以前这里把原因吞掉了，界面上只剩一个进度条归零。
      // 主动停止不算失败，不必打扰。
      //
      // Rust 侧现在回的是 `E_XXX|中文细节`，不能原样弹给用户 —— 那既没翻译、也把
      // 内部实现糊到脸上。`translateRustError` 会查 `errors.<CODE>` 文案，查不到
      // 就退到通用的「操作失败」，细节只进 console。
      if (resolvedStatus !== 'cancelled' && failReason) {
        showShortToast(translateRustError(failReason, t))
      }
      // 失败有两条路能走到：一是 startMediaDownload 的 catch（那里已由 onFailure
      // 记过账），二是下载已经跑起来、中途被 Rust 判死走事件。后者原来不计，
      // 于是「网络断了三次之后点重试还能立刻发车」—— 退避只在第一次 invoke
      // 就失败时才生效。这里补记一次，两条路的冷却口径就一致了。
      // 主动停止（cancelled）不算失败，不记。
      if (resolvedStatus !== 'cancelled') {
        noteRetryFailure(download_id, failReason || '')
      }
    }
  )

  // 下载排队事件（首次加入等待队列时）
  const unlisten3 = await listen<{ download_id: string }>(
    'download-queued',
    (event) => {
      const { download_id } = event.payload
      // 查询实际队列位置
      invoke<number>('get_queue_position', { downloadId: download_id }).then(pos => {
        if (pos > 0) {
          queuePositions.value.set(download_id, pos)
          queuePositions.value = new Map(queuePositions.value)
        }
      })
    }
  )

  // 下载暂停事件（暂停让出槽位）
  const unlisten4 = await listen<{ download_id: string }>(
    'download-paused',
    (event) => {
      const { download_id } = event.payload
      // 检查是否已被用户取消暂停（竞态保护）
      if (!pauseStates.value.get(download_id)) return
      pauseStates.value.set(download_id, true)
      pauseStates.value = new Map(pauseStates.value)
      videoCache.value = videoCache.value.map(i =>
        i.id === download_id ? { ...i, status: 'paused' } : i
      )
    }
  )

  // 合并清理函数
  unlistenProgress = () => {
    unlisten1()
    unlisten2()
    unlisten3()
    unlisten4()
  }
}

// 刷新数据
const refreshData = async () => {
  videoCache.value = []
  page.value = 0
  videoHasFinished.value = false
  videoLoadMoreFailed.value = false
  videoState.value = 'loading'
  await loadMoreData()
  await syncDownloadStates()
}

// 点击错误状态刷新
const handleErrorClick = () => {
  refreshData()
}

// 组件卸载时只清本地引用，不 revoke。
//
// 这一点容易搞反：coverUrls 里确实是 `blob:` URL，但它们是
// `getImageIwara` 从 `core/api/iwara.ts` 的 LRU 缓存里借出来的句柄，
// blob 的生命周期由那份缓存管（淘汰 / releaseImageCache 时统一 revoke）。
// 页面卸载时 revoke 一次，缓存里那条记录仍然在，但 blob 已经死了 ——
// 下次任何页面命中它都是裂图。localCoverUrls 里是 `http://127.0.0.1/...`
// 的转发地址，本来就不是本页创建的对象。
onUnmounted(() => {
  coverUrls.value.clear()
  localCoverUrls.value.clear()
  // 退避定时器是 setInterval，不清掉就一直在后台每秒醒来
  stopRetryTicker()
})

// 从数据库重新加载数据（先确保监听器就绪，再加载数据）
async function reloadFromDB() {
  videoCache.value = []
  page.value = 0
  videoHasFinished.value = false
  videoState.value = 'loading'
  // 先等待监听器就绪，避免进度事件丢失
  await setupProgressListener()
  await loadMoreData()
  // 从 Rust 后端同步真实下载状态（活跃列表 + 队列位置）
  await syncDownloadStates()
  // 首屏数据到位后，后台静默扫一遍磁盘孤儿（完整性检查已由 loadMoreData 每页静默触发）。
  // 不弹窗不弹 toast，结论只体现在顶部那行小字上。
  void runSilentOrphanScan()
}

onMounted(() => {
  reloadFromDB()
})

onActivated(() => {
  // 重新加载数据 + 监听（onDeactivated 会清理监听器）
  reloadFromDB()
  if (videoListView.value && videoListView.value.$el) {
    videoListView.value.$el.scrollTop = videoScrollTop
  }
})

onDeactivated(() => {
  if (unlistenProgress) {
    unlistenProgress()
    unlistenProgress = null
  }
})

// 顶部固定栏的高度不是常数：多选工具条、孤儿入口都是按需出现的，
// 实测它的高度再喂给列表的 padding-top，别让第一项被压在栏下面。
// 用 ResizeObserver 而不是写死数字：安全区高度、字号、多一行少一行都会变。
const topBarEl = ref<HTMLElement | null>(null)
const topBarHeight = ref(60)

let topBarObserver: ResizeObserver | null = null

onMounted(() => {
  const el = topBarEl.value
  if (!el) return
  topBarHeight.value = el.offsetHeight
  // observe() 会立刻回调一次，之后多选工具条/孤儿入口增删都能跟到
  topBarObserver = new ResizeObserver(() => {
    if (topBarEl.value) topBarHeight.value = topBarEl.value.offsetHeight
  })
  topBarObserver.observe(el)
})

onUnmounted(() => {
  topBarObserver?.disconnect()
  topBarObserver = null
})

const listTopPadding = computed(() => `${topBarHeight.value}px`)
</script>

<template>
  <div id="offlineCacheView">
    <div class="top" ref="topBarEl">
      <div class="topBar">
        <div class="goback" @click="goBack">
          <font-awesome-icon icon="fa-solid fa-angle-left" />
        </div>
        <div class="label">
          {{ t('offlineCache.title') }}
        </div>
        <div class="setup-btn" @click="goToSetupDownload">
          <iconDownloadSetup theme="outline" :size="24" />
        </div>
      </div>
      <!-- 轻量入口：静默扫描发现磁盘上有库里没记录的文件时才会出现 -->
      <div v-if="orphanFiles.length > 0" class="orphan-chip" @click="openOrphanDialog">
        {{ t('offlineCache.orphanFound', { count: orphanFiles.length }) }}
      </div>
      <!-- 工具条：只在多选模式出现（移动 / 退出）。其余操作都走手势与自动检查 -->
      <div v-if="selectionMode" class="toolbar">
        <v-btn variant="text" size="small" :disabled="!selectedIds.size" @click="moveDialog = true">
          {{ t('offlineCache.moveSelected', { count: selectedIds.size }) }}
        </v-btn>
        <v-btn variant="text" size="small" @click="exitSelectionMode">
          {{ t('offlineCache.exitSelect') }}
        </v-btn>
      </div>
    </div>

    <!-- 加载状态 -->
    <div v-if="videoState === 'loading'" class="loading">
      <loadingHuawu>{{ t('offlineCache.loading') }}</loadingHuawu>
    </div>

    <!-- 加载失败状态 -->
    <div v-else-if="videoState === 'failed'" class="loading" @click="handleErrorClick">
      <errorHuawu>{{ t('offlineCache.loadFailed') }}</errorHuawu>
    </div>

    <!-- 空数据状态 -->
    <div v-else-if="videoState === 'empty'" class="loading" @click="handleErrorClick">
      <errorHuawu>{{ t('offlineCache.noCache') }}</errorHuawu>
    </div>

    <!-- 成功加载状态 -->
    <v-infinite-scroll v-else ref="videoListView" color="#00796B" @load="loadMoreData" :disabled="videoHasFinished"
      @scroll="handleVideoScroll" class="list-view" :style="{ paddingTop: listTopPadding }">
      <div v-for="(groupItems, date) in groupedVideoCache" :key="date" class="date-group">
        <div class="date-header">{{ date === new Date().toISOString().split('T')[0] ? t('offlineCache.today') : date }}</div>
        <v-list lines="two" class="pa-0">
          <v-list-item v-for="item in groupItems" :key="item.id" class="list-item"
            v-bind="longPress.handlers(item)" @click="handleItemClickWithModifier($event, item)"
            @contextmenu.prevent="handleItemContextMenu(item)">
            <template v-slot:prepend>
              <input v-if="selectionMode" type="checkbox" class="select-box"
                :checked="selectedIds.has(item.id)" @click.stop="toggleSelected(item.id)" />
              <v-img :src="coverSrc(item)" :alt="item.title" aspect-ratio="4/3" width="106.7" height="80" cover
                class="rounded" @error="handleCoverError(item)">
                <template v-slot:placeholder>
                  <div class="cover-placeholder">
                    <img :src="iwaraSVG" class="placeholder-img" />
                  </div>
                </template>
              </v-img>
            </template>
            <div class="list-content">
              <div class="list-title">
                {{ item.title }}
                <!-- 元数据缺失记号：简介和标签都没存下来（下载时详情接口没拿到，
                     或者是这次升级之前的老记录）。图标本身只用符号，读屏与长按提示
                     走 title / aria-label，文案取 offlineCache.metadataMissing。 -->
                <span v-if="isMetadataMissing(item)" class="meta-missing"
                  :title="t('offlineCache.metadataMissing')" :aria-label="t('offlineCache.metadataMissing')">?</span>
              </div>
              <div class="list-subtitle">{{ item.author }}</div>
              <!-- 完整性有异常时才显示，正常不占位。
                   已经判定「文件丢失/不完整」的条目下面会单独写状态，这里不重复一遍。 -->
              <div v-if="!isFileLost(item) && integrityHint(item)" class="integrity-hint"
                :class="{ broken: integrityBroken(item) }">
                {{ integrityHint(item) }}
              </div>
              <div class="cache-progress-container">
                <v-progress-linear
                  :model-value="item.status === 'completed' ? 100 : item.progress"
                  :color="item.status === 'failed' || isFileLost(item) ? '#FF3D00' : '#00796B'"
                  height="4"
                  rounded
                ></v-progress-linear>
                <div class="cache-progress-text">
                  <template v-if="isFileLost(item)">
                    <!-- 本地文件没了/坏了：不能再说「缓存完成」，给明确文案 + 重下按钮 -->
                    <div class="downloading-info">
                      <span class="status-lost">{{ fileLostText(item) }}</span>
                    </div>
                    <div class="downloading-actions">
                      <span class="action-btn retry-btn redownload-btn" @click.stop="retryDownload(item.id)">
                        {{ t('offlineCache.redownload') }}
                      </span>
                      <span class="delete-btn" @click.stop="confirmRemove(item.id)">
                        <font-awesome-icon icon="fa-solid fa-trash-can" />
                      </span>
                    </div>
                  </template>
                  <template v-else-if="item.status === 'completed'">
                    <span class="status-completed">{{ t('offlineCache.cacheComplete') }}</span>
                    <span class="delete-btn" @click.stop="confirmRemove(item.id)">
                      <font-awesome-icon icon="fa-solid fa-trash-can" />
                    </span>
                  </template>
                  <template v-else-if="item.status === 'failed'">
                    <div class="downloading-info">
                      <span class="status-failed">{{ t('offlineCache.cacheFailed') }}</span>
                      <!-- 退避冷却中：把「还要等几秒」写在失败文案旁边，
                           省得用户连点五次都只看到同一个「缓存失败」 -->
                      <span v-if="retryRemaining(item.id) > 0" class="retry-countdown">
                        {{ t('offlineCache.retryIn', { seconds: retryRemaining(item.id) }) }}
                      </span>
                    </div>
                    <div class="downloading-actions">
                      <span class="action-btn retry-btn" @click.stop="retryDownload(item.id)">
                        <font-awesome-icon icon="fa-solid fa-rotate" />
                      </span>
                      <span class="delete-btn" @click.stop="confirmRemove(item.id)">
                        <font-awesome-icon icon="fa-solid fa-trash-can" />
                      </span>
                    </div>
                  </template>
                  <template v-else-if="item.status === 'cancelled'">
                    <div class="downloading-info">
                      <span class="status-cancelled">{{ t('offlineCache.cacheCancelled') }}</span>
                    </div>
                    <div class="downloading-actions">
                      <span class="action-btn retry-btn" @click.stop="retryDownload(item.id)">
                        <font-awesome-icon icon="fa-solid fa-rotate" />
                      </span>
                      <span class="delete-btn" @click.stop="confirmRemove(item.id)">
                        <font-awesome-icon icon="fa-solid fa-trash-can" />
                      </span>
                    </div>
                  </template>
                  <template v-else>
                    <div class="downloading-info">
                      <span class="progress-text">{{ item.progress }}%</span>
                      <span v-if="pauseStates.get(item.id)" class="paused-text">{{ t('offlineCache.cachePaused') }}</span>
                      <span v-else-if="queuePositions.get(item.id)" class="queued-text">{{ t('offlineCache.cacheQueued') }}</span>
                    </div>
                    <div class="downloading-actions">
                      <span class="action-btn pause-btn" @click.stop="togglePause(item.id)">
                        <font-awesome-icon :icon="(pauseStates.get(item.id) || queuePositions.get(item.id) || item.status === 'paused') ? 'fa-solid fa-play' : 'fa-solid fa-pause'" />
                      </span>
                      <span class="action-btn cancel-btn" @click.stop="confirmStop(item.id)">
                        <font-awesome-icon icon="fa-solid fa-stop" />
                      </span>
                    </div>
                  </template>
                </div>
              </div>
            </div>
          </v-list-item>
        </v-list>
      </div>
    </v-infinite-scroll>

    <!-- 批量移动对话框 -->
    <v-dialog v-model="moveDialog" max-width="360" scrim="transparent">
      <v-card>
        <v-card-title>{{ t('offlineCache.moveTitle') }}</v-card-title>
        <v-card-text>
          <div class="move-desc">{{ t('offlineCache.moveDesc', { count: selectedItems().length }) }}</div>
          <div class="move-path" @click="chooseDestDir">
            {{ moveDestDir || t('offlineCache.chooseDir') }}
          </div>
        </v-card-text>
        <v-divider></v-divider>
        <v-card-actions class="justify-end">
          <v-btn variant="text" @click="moveDialog = false">{{ t('offlineCache.cancel') }}</v-btn>
          <v-btn variant="text" color="#00796B" :loading="moveBusy" :disabled="!moveDestDir || !selectedIds.size"
            @click="runMove">
            {{ t('offlineCache.confirmMove') }}
          </v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>

    <!-- 磁盘孤儿文件对话框 -->
    <v-dialog v-model="orphanDialog" max-width="420" scrim="transparent">
      <v-card>
        <v-card-title>{{ t('offlineCache.orphanTitle') }}</v-card-title>
        <v-card-text class="orphan-body">
          <div v-if="orphanBusy" class="orphan-loading">{{ t('offlineCache.loading') }}</div>
          <template v-else>
            <div class="orphan-desc">{{ t('offlineCache.orphanDesc', { count: orphanFiles.length }) }}</div>
            <div v-if="orphanFiles.length" class="orphan-actions">
              <v-btn variant="text" size="small" @click="selectAllOrphans">
                {{ orphanSelected.size === orphanFiles.length ? t('offlineCache.selectNone') : t('offlineCache.selectAll') }}
              </v-btn>
              <v-btn variant="text" size="small" @click="chooseDestDir">
                {{ t('offlineCache.moveDest') }}
              </v-btn>
            </div>
            <div class="orphan-path" v-if="moveDestDir">{{ moveDestDir }}</div>
            <div class="orphan-list">
              <div v-for="file in orphanFiles" :key="file.path" class="orphan-item"
                @click="toggleOrphan(file.path)">
                <input type="checkbox" :checked="orphanSelected.has(file.path)" @click.stop="toggleOrphan(file.path)" />
                <div class="orphan-info">
                  <div class="orphan-name">{{ file.name }}</div>
                  <div class="orphan-size">{{ formatSize(file.size) }}</div>
                </div>
              </div>
            </div>
          </template>
        </v-card-text>
        <v-divider></v-divider>
        <v-card-actions class="justify-end">
          <v-btn variant="text" @click="orphanDialog = false">{{ t('offlineCache.close') }}</v-btn>
          <v-btn variant="text" color="#00796B" :loading="orphanBusy"
            :disabled="!orphanSelected.size || !moveDestDir" @click="moveOrphans">
            {{ t('offlineCache.confirmMove') }}
          </v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>

    <!-- 删除确认对话框 -->
    <v-dialog v-model="deleteDialog" max-width="320" scrim="transparent">
      <v-card>
        <v-card-title>
          {{ t('offlineCache.deleteTitle') }}
        </v-card-title>
        <v-card-text>
          {{ t('offlineCache.deleteConfirm') }}
        </v-card-text>
        <v-divider></v-divider>
        <v-card-actions class="justify-end">
          <v-btn variant="text" @click="cancelDelete">
            {{ t('offlineCache.cancel') }}
          </v-btn>
          <v-btn variant="text" color="#00796B" @click="removeCache">
            {{ t('offlineCache.confirmDelete') }}
          </v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>

    <!-- 停止下载确认对话框 -->
    <v-dialog v-model="stopDialog" max-width="320" scrim="transparent">
      <v-card>
        <v-card-title>
          {{ t('offlineCache.stopTitle') }}
        </v-card-title>
        <v-card-text>
          {{ t('offlineCache.stopConfirm') }}
        </v-card-text>
        <v-divider></v-divider>
        <v-card-actions class="justify-end">
          <v-btn variant="text" @click="cancelStop">
            {{ t('offlineCache.cancel') }}
          </v-btn>
          <v-btn variant="text" color="#00796B" @click="confirmStopDownload">
            {{ t('offlineCache.confirmStop') }}
          </v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>
  </div>
</template>

<style lang="scss" scoped>
@use '../assets/mixins' as *;

#offlineCacheView {
  display: flex;
  flex-direction: column;
  background-color: var(--color-bg-page);
  height: 100%;
}

.top {
  backdrop-filter: blur(10px);
  position: fixed;
  top: 0;
  width: 100%;
  z-index: 400;

  .topBar {
    padding-top: env(safe-area-inset-top, 0);
    height: calc(env(safe-area-inset-top, 0) + 60px);
    background-color: var(--color-primary-90);
    color: var(--color-text-on-primary);
    display: flex;
    align-items: center;
    user-select: none;

    .goback {
      padding: 0 16px;
      height: 100%;
      display: flex;
      align-items: center;
      cursor: pointer;

      svg {
        font-size: 1.5rem;
        color: white;
      }

      &:active {
        opacity: 0.7;
      }
    }

    .label {
      font-size: 1.2rem;
      font-weight: 500;
      flex: 1;
    }

    .setup-btn {
      padding: 0 16px;
      height: 100%;
      display: flex;
      align-items: center;
      cursor: pointer;

      svg {
        font-size: 1.3rem;
        color: white;
      }

      &:active {
        opacity: 0.7;
      }
    }
  }
}

.loading {
  height: 100vh;
  display: flex;
  flex-direction: column;
  justify-content: center;
  align-items: center;
}

.list-view {
  // padding-top 由模板上的 listTopPadding 内联给（顶部栏高度是动态的，量出来才算得准）
  $bottom: calc(env(safe-area-inset-bottom, 0));
  height: 100vh;
  padding-bottom: $bottom;
  overflow: auto;

  // 隐藏 Vuetify 内建的 "No more" 提示
  :deep(.v-infinite-scroll__side) {
    display: none;
  }

  .date-header {
    padding: 12px 16px 8px;
    background-color: var(--color-bg-section-alt);
    font-size: 0.8rem;
    color: var(--color-text-muted);
    font-weight: 500;
  }

  .list-item {
    border-bottom: 1px solid var(--color-border-light);
    padding: 8px 16px;
    background-color: var(--color-bg-card);
    cursor: pointer;
    // 长按用来进多选：按住时别让浏览器顺手选中文字/弹系统菜单
    user-select: none;
    -webkit-user-select: none;
    -webkit-touch-callout: none;

    .list-content {
      flex: 1;
      min-width: 0;
      margin: 0 16px;

      .list-title {
        font-weight: 500;
        font-size: 1rem;
        color: var(--color-text-primary);
        white-space: nowrap;
        overflow: hidden;
        text-overflow: ellipsis;

        // 元数据缺失记号：一个安静的小问号，跟在标题后面。
        // 用 inline-flex + 固定圆角方块而不是字符本身，是为了在不同字体下
        // 形状稳定（某些字体的 '?' 又高又细，看着像标点错误）。
        .meta-missing {
          display: inline-flex;
          align-items: center;
          justify-content: center;
          width: 14px;
          height: 14px;
          margin-left: 4px;
          border-radius: 50%;
          font-size: 0.68rem;
          font-weight: 600;
          line-height: 1;
          color: var(--color-text-muted);
          border: 1px solid var(--color-text-muted);
          opacity: 0.6;
          vertical-align: text-top;
        }
      }

      .list-subtitle {
        font-size: 0.8rem;
        color: var(--color-text-muted);
        white-space: nowrap;
        overflow: hidden;
        text-overflow: ellipsis;
        margin-top: 4px;
      }

      .cache-progress-container {
        margin-top: 8px;

        .cache-progress-text {
          font-size: 0.7rem;
          color: var(--color-text-muted);
          text-align: right;
          margin-top: 4px;
          display: flex;
          justify-content: space-between;
          align-items: center;

          .status-completed { color: var(--color-primary); }
          .status-failed { color: var(--color-like-active); }
          // 文件已丢失 / 不完整：和「失败」区分开，用更重的红
          .status-lost {
            color: var(--color-like-active);
            font-weight: 500;
          }

          .delete-btn {
            cursor: pointer;
            padding: 2px 6px;
            color: var(--color-text-muted-light);
            &:hover { color: var(--color-primary); }
          }

          .action-btn {
            cursor: pointer;
            padding: 2px 6px;
            font-size: 0.8rem;
          }

          .retry-btn {
            color: var(--color-retry-btn);
            &:hover { opacity: 0.7; }
          }

          // 退避倒计时：跟在「缓存失败」后面的一行小字，不抢主文案的位置
          .retry-countdown {
            color: var(--color-text-muted);
            font-size: 0.7rem;
            margin-left: 6px;
          }

          // 「重新下载」是有文字的按钮，得比图标按钮更显眼
          .redownload-btn {
            font-weight: 500;
            padding: 2px 8px;
            border: 1px solid currentColor;
            border-radius: 4px;
            line-height: 1.4;
          }

          .pause-btn {
            color: var(--color-text-muted-light);
            &:hover { color: var(--color-primary); }
          }

          .cancel-btn {
            color: var(--color-text-muted-light);
            &:hover { color: var(--color-primary); }
          }

          .downloading-info {
            display: flex;
            align-items: center;
            gap: 8px;
            .progress-text { font-weight: 500; }
            .paused-text { color: var(--color-text-muted); font-size: 0.7rem; margin-left: 4px; }
            .queued-text { color: var(--color-primary); font-size: 0.7rem; margin-left: 4px; }
          }

          .downloading-actions {
            display: flex;
            align-items: center;
            gap: 2px;
          }
        }
      }
    }
  }

}

.cover-placeholder {
  width: 100%;
  height: 100%;
  background-color: var(--color-bg-placeholder);
  display: flex;
  justify-content: center;
  align-items: center;

  .placeholder-img {
    width: 40px;
  }
}

// ===== 顶部孤儿入口（静默扫描发现文件才会出现） =====
.orphan-chip {
  padding: 4px 12px 6px;
  background-color: var(--color-primary-90);
  color: var(--color-text-on-primary);
  font-size: 0.72rem;
  text-align: center;
  cursor: pointer;
  user-select: none;

  &:active {
    opacity: 0.7;
  }
}

// ===== 多选工具条 =====
.toolbar {
  display: flex;
  flex-wrap: wrap;
  gap: 2px;
  padding: 0 8px 4px;
  background-color: var(--color-primary-90);

  :deep(.v-btn) {
    text-transform: none;
    color: var(--color-text-on-primary);
    font-size: 0.78rem;
    min-width: auto;
    padding: 0 10px;
  }
}

// 列表项左侧的多选框
.select-box {
  margin-right: 10px;
  width: 18px;
  height: 18px;
  accent-color: var(--color-primary);
  flex-shrink: 0;
}

// 完整性异常提示（正常时不渲染）
.integrity-hint {
  font-size: 0.72rem;
  color: var(--color-text-muted);
  margin-top: 4px;
  line-height: 1.3;

  &.broken {
    color: var(--color-like-active);
  }
}

// ===== 批量移动 / 孤儿文件对话框 =====
.move-desc {
  font-size: 0.85rem;
  color: var(--color-text-primary);
  margin-bottom: 12px;
}

.move-path {
  border: 1px dashed var(--color-border-setting);
  border-radius: 6px;
  padding: 10px;
  font-size: 0.78rem;
  color: var(--color-text-muted);
  word-break: break-all;
  cursor: pointer;

  &:active {
    opacity: 0.7;
  }
}

.orphan-body {
  max-height: 55vh;
  overflow-y: auto;
}

.orphan-loading {
  text-align: center;
  padding: 24px 0;
  color: var(--color-text-muted);
  font-size: 0.85rem;
}

.orphan-desc {
  font-size: 0.85rem;
  color: var(--color-text-primary);
  margin-bottom: 8px;
}

.orphan-actions {
  display: flex;
  gap: 4px;
  flex-wrap: wrap;

  :deep(.v-btn) {
    text-transform: none;
    font-size: 0.76rem;
    min-width: auto;
    padding: 0 8px;
  }
}

.orphan-path {
  font-size: 0.72rem;
  color: var(--color-text-muted);
  margin: 6px 0;
  word-break: break-all;
}

.orphan-list {
  margin-top: 8px;
  border-top: 1px solid var(--color-border-light);
}

.orphan-item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 2px;
  border-bottom: 1px solid var(--color-border-light);
  cursor: pointer;

  input[type='checkbox'] {
    width: 16px;
    height: 16px;
    accent-color: var(--color-primary);
    flex-shrink: 0;
  }

  .orphan-info {
    min-width: 0;
    flex: 1;
  }

  .orphan-name {
    font-size: 0.8rem;
    color: var(--color-text-primary);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .orphan-size {
    font-size: 0.7rem;
    color: var(--color-text-muted);
    margin-top: 2px;
  }
}
</style>
