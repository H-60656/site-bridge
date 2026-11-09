<script setup lang="ts">
import { ref, onMounted, onUnmounted, inject, watch, nextTick } from 'vue'
import { useI18n } from 'vue-i18n'
import { lockPortraitOnMobile, lockLandscape } from '../../plugins/useOrientation'
import { enterImmersive, exitImmersive } from '../../plugins/immersive'
import {
  setScreenBrightness,
  getScreenBrightness,
  setVolume,
  getVolume,
  setKeepScreenOn
} from '../../plugins/screenControl'
import controlFullscreen from './controlFullscreen.vue';
import control from './control.vue';
import { getImageIwara } from '../../core/api';
import { ai, setupStore } from '../../core/store';
import {
  claimPlayback,
  releasePlayback,
  isActivePlayback,
  isSuperseded
} from './playbackOwner'

// 获取 store 实例
const aiStore = ai();
const setup = setupStore();
const { t } = useI18n();

// 定义 props
const props = defineProps<{
  poster?: string
  src?: string
  title?: string
  server?: string // 服务器名称
  videoFiles?: Array<{ id: string; name: string; server: string; type: string; view: string; download: string }> // 视频文件列表
  currentDefinitionIndex?: number // 当前选中的清晰度索引
  isRefreshingServer?: boolean // 是否正在切换服务器
  isLike?: boolean // 是否已点赞
  vid?: string // 视频ID
  likeNum?: number // 点赞数
  username?: string // 作者用户名（用于下载文件名）
  authorName?: string // 作者昵称（用于下载记录）
  playNum?: number // 播放数
  initialTime?: number // 起播位置（秒）：断点续播用，0 表示从头播
}>()

// 定义 emits
const emit = defineEmits<{
  (e: 'refreshServer'): void // 刷新服务器列表
  (e: 'definition-change', index: number): void // 切换清晰度
  (e: 'ended'): void // 视频播放结束
  (e: 'like', isLiked: boolean): void // 点赞状态变化
  (e: 'retry'): void // 用户点了「重新加载」，交给父组件重新取流地址
  (e: 'progress', payload: { currentTime: number; duration: number }): void // 播放进度上报（已节流）
}>()

const localPosterUrl = ref<string>(''); // 本地存储的poster URL
const videoSrc = ref<string>(''); // 视频源地址

// 监听 poster prop 变化
watch(() => props.poster, async (newPoster) => {
  if (newPoster) {
    try {
      // 注意：**不要**在这里 revoke 旧的 localPosterUrl。
      // `getImageIwara` 返回的 blob URL 归 `core/api/iwara.ts` 里的 LRU 缓存所有
      // （120 条 / 32MB 上限，由它统一 revoke），调用方只是借用一个句柄。
      // 以前这里是「谁取谁负责释放」的模型，换成缓存之后 revoke 就变成了
      // double-free：缓存里那条记录还在，但 blob 已经被解掉了，下次任何人
      // （包括本组件的另一次 watch、offlineCache 页面的封面）命中缓存都会拿到
      // 一个失效 URL，图片永久裂图直到进程重启。
      const blobUrl = await getImageIwara(newPoster, aiStore.value);
      localPosterUrl.value = blobUrl;
    } catch (error) {
      console.error('Failed to load poster:', error);
      localPosterUrl.value = '';
    }
  }
}, { immediate: true });

// 监听 src prop 变化
watch(() => props.src, (newSrc) => {
  if (newSrc) {
    videoSrc.value = newSrc;
    videoEnded.value = false; // 切换源时重置结束状态
    isState.value = 'loading' // 新源开始加载
    // src 动态变更后尝试自动播放（不能用 HTML autoplay 属性，因为初始化时已被空 src 消耗）
    if (setup.autoPlay) {
      nextTick(() => {
        autoPlayVideo();
      });
    }
  }
}, { immediate: true });

const fullscreenState = ref(false); // 内部维护的全屏状态
const videoPlayerRef = ref<HTMLElement | null>(null); // 播放器元素
const videoRef = ref<HTMLVideoElement | null>(null);  // 视频元素
const isPlaying = ref(false); // 播放状态
const progress = ref<number>(0);  // 实际播放进度（由 timeupdate 驱动）
const displayProgress = ref<number>(0) // 显示进度（与播放进度解耦，用于进度条显示和用户交互）
const isSeeking = ref(false) // 是否正在拖拽/滑动进度中
const buffered = ref<number>(0);  // 已缓冲
const currentTime = ref<string>('00:00'); // 当前时间
const totalTime = ref<string>('00:00'); // 总时长
const isLoading = ref(false); // 缓冲加载状态
const isState = ref<'failed' | 'empty' | 'loading' | 'success'>('empty'); // 视频加载状态
const metadataLoaded = ref(false); // 是否已经播放过（用于控制自动隐藏）
const videoEnded = ref(false); // 视频是否播放完成

// ===== 倍速播放状态机 =====
// 常规倍速的取值范围，控制层只会从这里列出的档位里选
const RATE_MIN = 0.5
const RATE_MAX = 2
// 长按临时加速的速率：控制层通过 speed-change 传 3 进来，靠「> RATE_MAX」区分。
// 注意它是**临时态**，绝不能落到 setup 表里（否则长按一次，下次进播放器就是 3×）
const RATE_BOOST = 3

// ===== 倍速记忆（A6-2）=====
// 初值来自 setup 表里上次用户选定的档位，而不是硬编码 1×。
// store 的 loadSetupFromDatabase 已经过滤掉 NULL / 越界脏值，这里再 clamp 一次：
// 播放器有可能在 store 加载完成前就被挂载（刷新后直接落在播放页），那种时刻读到
// 的是默认 1；将来 store 默认值写坏也不会把 3× 带进常规档位。
const initialPlaybackRate = Math.min(RATE_MAX, Math.max(RATE_MIN, setup.playbackRate ?? 1))
const playbackRate = ref(initialPlaybackRate) // 用户选定的倍速（0.5 / 0.75 / 1 / 1.25 / 1.5 / 2）
let rateBeforeBoost = initialPlaybackRate // 进入长按加速前的用户倍速，用于结束加速时恢复
const isBoosting = ref(false) // 是否正处于长按 3× 临时加速中

// 亮度/音量 - 页面生命周期内保存的原始亮度值
const originalBrightness = ref<number>(-1)

// 手势基准值（非 ref，不需要响应式）
// 手势开始时读取系统当前亮度/音量作为基准，后续用 deltaPercent 做偏移
let gestureBrightnessBase: number | null = null
let gestureVolumeBase: number | null = null

// ===== 亮度/音量手势节流 =====
// panmove 一秒能来几十次，每次都直接打 setScreenBrightness / setVolume 太重（一次滑动就是
// 几十次 IPC）。这里只节流「中间过程」的 IPC：60ms 内的重复帧合并成最后一帧，
// 松手（isEnd）那一次无条件补发，否则最终值会丢，画面亮度和系统实际值对不上。
const GESTURE_APPLY_THROTTLE_MS = 60
let lastBrightnessApplyAt = 0
let lastVolumeApplyAt = 0
// 被节流挡下的最新值，isEnd 时补发一次
let pendingBrightness: number | null = null
let pendingVolume: number | null = null

// ===== 屏幕常亮（播放期间不锁屏）=====
// 播放中调 setKeepScreenOn(true)，暂停/结束/退出时置 false。
//
// 兜底：桌面端与部分 WebView 没有插件命令，此时改用 Screen Wake Lock API；
// 它会在页面不可见时被浏览器自动释放，所以每次从后台回来都要重新申请一次
// （见 visibilitychange 监听）。
let wakeLockSentinel: WakeLockSentinel | null = null
let keepScreenOnWanted = false

const releaseWakeLock = () => {
  const sentinel = wakeLockSentinel
  wakeLockSentinel = null
  if (sentinel) {
    void sentinel.release().catch(() => {
      // 已经释放过会 reject，忽略
    })
  }
}

const acquireWakeLock = async () => {
  if (wakeLockSentinel) return
  try {
    if (typeof navigator === 'undefined' || !navigator.wakeLock) return
    const sentinel = await navigator.wakeLock.request('screen')
    // request 是异步的：等待期间可能已经暂停/卸载（releaseWakeLock 已把
    // keepScreenOnWanted 置 false），这时立刻归还刚拿到的锁，别再挂成当前 sentinel。
    if (!keepScreenOnWanted) {
      void sentinel.release().catch(() => {
        // 已释放过会 reject，忽略
      })
      return
    }
    wakeLockSentinel = sentinel
    // 只清「自己」：旧 sentinel 延迟触发 release 时，不能把后来新申请的
    // sentinel 置 null（否则下一次 request 会被已经不存在引用挡住）。
    sentinel.addEventListener('release', () => {
      if (wakeLockSentinel === sentinel) {
        wakeLockSentinel = null
      }
    })
  } catch (e) {
    console.warn('[videoPlayer] Screen Wake Lock 申请失败:', e)
  }
}

const applyKeepScreenOn = async (enabled: boolean) => {
  // 进程级的屏幕常亮只有一个 owner。过渡期里正退场的旧 <video> 会触发
  // pause/ended，若不拦住，它那句 setKeepScreenOn(false) 会把刚入场的新实例
  // 刚申请的常亮关掉（窗口标志是全局布尔值，没有引用计数）。
  if (!isActivePlayback(videoRef.value)) {
    if (!enabled) {
      keepScreenOnWanted = false
      releaseWakeLock()
    }
    return
  }
  keepScreenOnWanted = enabled
  const handledByPlugin = await setKeepScreenOn(enabled)
  if (!enabled) {
    releaseWakeLock()
    return
  }
  // 插件没接管（桌面端 / 命令缺失）才走 Web API，否则两条路一起开会重复持锁
  if (!handledByPlugin) {
    await acquireWakeLock()
  }
}

const handleVisibilityChange = () => {
  // 页面重新可见时浏览器已回收 wake lock，需要再申请一次。
  // 只有当前播放 owner 才能动全局常亮：被抢占的旧实例不应在切回前台时抢锁。
  if (keepScreenOnWanted && isPlaying.value && isActivePlayback(videoRef.value)) {
    void applyKeepScreenOn(true)
  }
}

// ===== 画面比例（object-fit）=====
// 只做 CSS 层的 object-fit 三档，不做需要 transform 的 16:9 / 4:3 裁切档位。
// 刻意不持久化：每次进播放器都回到 contain，避免上次留下的 cover 把画面/字幕切掉，
// 让人以为是播放出错。
type ScaleMode = 'contain' | 'cover' | 'fill'
const SCALE_MODE_ORDER: ScaleMode[] = ['contain', 'cover', 'fill']
const scaleMode = ref<ScaleMode>('contain')

const setScaleMode = (mode: ScaleMode) => {
  scaleMode.value = mode
}

// 控制栏按钮点击时在 contain → cover → fill → contain 之间循环
const cycleScaleMode = () => {
  const index = SCALE_MODE_ORDER.indexOf(scaleMode.value)
  scaleMode.value = SCALE_MODE_ORDER[(index + 1) % SCALE_MODE_ORDER.length]
}

// ===== 控制栏锁定 =====
// 躺床上看视频时手指乱碰会跳进度，锁定后只保留一个解锁按钮，所有手势/点击都不响应。
// 同样不持久化：组件销毁即恢复未锁定，退出播放器不该背着锁定状态。
const controlsLocked = ref(false)

const handleToggleLock = () => {
  controlsLocked.value = !controlsLocked.value
  if (controlsLocked.value) {
    // 锁定瞬间收尾：万一正冻结在长按 3× / 拖拽进度 / 亮度音量滑动中间，
    // 别把这些脏状态带进锁定态（锁定后 isEnd 会被短路掉，再也没人来收尾）
    stopBoost()
    isSeeking.value = false
    gestureBrightnessBase = null
    gestureVolumeBase = null
    pendingBrightness = null
    pendingVolume = null
    // 锁定层盖在手势提示之上（z-index 40 > 21），残留的提示气泡清掉更干净
    hideGestureMessage()
  }
}

// 手势操作消息显示
const gestureMessage = ref<string>('')
let showMessageTimer: number | null = null  // 改为 let，允许重新赋值
const isSliding = ref(false) // 标记是否正在滑动

// 显示手势消息（滑动时使用）
const showGestureMessageTemporary = (message: string) => {
  gestureMessage.value = message
  isSliding.value = true
}

// 隐藏手势消息
const hideGestureMessage = () => {
  gestureMessage.value = ''
  isSliding.value = false
  if (showMessageTimer !== null) {
    clearTimeout(showMessageTimer)
    showMessageTimer = null
  }
}

// 显示手势消息（双击等需要延迟隐藏的操作）
const showGestureMessageDelayed = (message: string) => {
  gestureMessage.value = message
  isSliding.value = false
  // 清除之前的定时器
  if (showMessageTimer !== null) {
    clearTimeout(showMessageTimer)
  }
  // 1.5秒后隐藏消息
  showMessageTimer = window.setTimeout(() => {
    gestureMessage.value = ''
  }, 1500)
}

// 格式化时间
const formatTime = (seconds: number): string => {
  const mins = Math.floor(seconds / 60);
  const secs = Math.floor(seconds % 60);
  return `${mins.toString().padStart(2, '0')}:${secs.toString().padStart(2, '0')}`;
};

// ===== 播放进度上报（断点续播）=====
// 只节流 emit，不节流 timeupdate 本身 —— 进度条 UI 依赖 timeupdate 的实时刷新
const PROGRESS_POSITION_STEP = 5      // 位置差 ≥ 5 秒就上报（对齐 AniCh 的 5s 阈值）
const PROGRESS_INTERVAL_MS = 15000    // 或距上次上报已过 15 秒（播放中兜底）
const RESUME_TAIL_GUARD = 3           // 距片尾 3 秒内不 seek，避免「一点开就播完」

let lastEmitPosition = -1
let lastEmitAt = 0

// 更新视频时间
const updateTime = () => {
  if (!videoRef.value) return;
  const current = videoRef.value.currentTime;
  const duration = videoRef.value.duration;

  progress.value = duration ? (current / duration) * 100 : 0;
  // 非拖拽状态才同步显示进度，拖拽/滑动中由用户控制
  if (!isSeeking.value) {
    displayProgress.value = progress.value
  }
  currentTime.value = formatTime(current);
  totalTime.value = formatTime(duration || 0);

  // 更新缓冲进度
  if (videoRef.value.buffered.length > 0) {
    const bufferedEnd = videoRef.value.buffered.end(videoRef.value.buffered.length - 1);
    buffered.value = duration ? (bufferedEnd / duration) * 100 : 0;
  }

  // 进度上报：位置走了 5 秒以上，或距上次上报超过 15 秒
  if (Number.isFinite(duration) && duration > 0 && Number.isFinite(current)) {
    // 起播基准还没建立就先补一次（metadata 里拿不到 duration 时兜底）：
    // 不先把基准定到断点/0，第一次上报会带着 0 秒把库里已有的断点冲掉
    if (!hasAppliedInitialTime) applyInitialTime()
    const movedEnough = Math.abs(current - lastEmitPosition) >= PROGRESS_POSITION_STEP
    const waitedEnough = Date.now() - lastEmitAt >= PROGRESS_INTERVAL_MS
    if (movedEnough || waitedEnough) {
      lastEmitPosition = current
      lastEmitAt = Date.now()
      emit('progress', { currentTime: current, duration })
    }
  }
};

// 播放结束：既有的「结束态」状态更新 + 顺手做一次「看完」上报
//
// 播到片尾该算看完：写库时 position 会被归零，下次点进来从头播，而不是
// seek 到片尾然后立刻又结束。这里用命名函数，onUnmounted 才能真的解绑。
const handleEnded = () => {
  isPlaying.value = false
  videoEnded.value = true
  // 播完就该按系统休眠策略走，否则停在片尾一直亮着
  void applyKeepScreenOn(false)
  // `?.duration` 的类型是 `number | undefined`；`Number.isFinite` 在 TS 里不是
  // 类型守卫，不会把 `undefined` 排掉，所以先落成局部常量再判。
  const endedDuration = videoRef.value?.duration
  if (endedDuration !== undefined && Number.isFinite(endedDuration) && endedDuration > 0) {
    lastEmitPosition = endedDuration
    lastEmitAt = Date.now()
    emit('progress', { currentTime: endedDuration, duration: endedDuration })
  }
  emit('ended')
}

// 把当前播放位置补报一次。timeupdate 在暂停/销毁后就不再触发，
// 若用户正好在「距上次上报不足 5 秒」的位置离开，最后这几秒就会丢。
// 补报只要求位置有推进（≥1 秒），比常规的 5 秒阈值宽松，成本只有一次 UPDATE。
const flushProgress = () => {
  const el = videoRef.value
  if (!el) return
  const duration = el.duration
  const current = el.currentTime
  if (!Number.isFinite(duration) || duration <= 0 || !Number.isFinite(current)) return
  if (Math.abs(current - lastEmitPosition) < 1) return
  lastEmitPosition = current
  lastEmitAt = Date.now()
  emit('progress', { currentTime: current, duration })
}

// 暂停：除了同步播放状态，顺手把当前位置补报一次
const handlePause = () => {
  isPlaying.value = false
  // 暂停即恢复系统休眠策略：暂停后用户可能就走开了，
  // 此时还常亮是最费电的一种状态
  void applyKeepScreenOn(false)
  flushProgress()
}

// 切换播放/暂停
const togglePlay = () => {
  if (!videoRef.value) return;
  if (isPlaying.value) {
    videoRef.value.pause();
    isPlaying.value = false // pause 是同步操作，直接翻转
  } else {
    isPlaying.value = true // 乐观更新，先显示播放状态
    startPlayback(videoRef.value).catch(() => {
      // play() 被浏览器阻止（如自动播放策略），回滚状态
      isPlaying.value = false
    })
  }
};

// 把当前倍速写到底层 <video>（长按加速期间用 3×，不污染用户选定值）
const syncVideoRate = () => {
  if (!videoRef.value) return
  videoRef.value.playbackRate = isBoosting.value ? RATE_BOOST : playbackRate.value
}

/**
 * 所有主动起播都必须走这里：先向模块级 owner 登记，再调用 play()。
 * claimPlayback 会暂停并标记上一个播放者，因此过渡期里新旧两个 <video>
 * 同时在 DOM 时，也不会出现两条音轨。
 */
const startPlayback = (el: HTMLVideoElement): Promise<void> => {
  claimPlayback(el)
  return el.play()
}

// ===== 长按加速的安全兜底 =====
// 控制层依赖自己的 pointerup/pointercancel/pointerleave 发回「恢复速率」的 speedChange。
// 但某些 WebView 在长按时会弹系统文本选择菜单并直接吞掉 pointer 事件，此时子组件的恢复路径
// 永远不会触发，isBoosting 就会永久停在 true（视频一直是 3×）。所以在父组件侧再兜一层：
//   兜底一：window 上挂 pointerup/pointercancel，手指只要抬起过一次就恢复；
//   兜底二：连 pointer 事件都不来时，用看门狗定时器强制收尾。
const BOOST_WATCHDOG_MS = 30000
let boostWatchdogTimer: number | null = null

// 设置常规倍速：clamp 到 [0.5, 2]，同步状态并落到 <video>
//
// 这里是**唯一**的持久化入口：只有用户主动选档位（speed-change <= RATE_MAX）才会
// 走到这儿，所以 setup.playbackRate 里永远不可能出现长按的 3×。
// 关键顺序：先假设「这是用户选择」，再排除掉由 stopBoost() 触发的恢复调用 ——
// 恢复路径的 rate 等于 rateBeforeBoost（用户原来的档位），写库本身不会错，
// 但它每次长按都会重复写一遍，且一旦 rateBeforeBoost 被别的分支改脏就会把脏值
// 落库。所以用 persist 开关显式区分两条路径，而不是靠比较数值猜测。
const setPlaybackRate = (rate: number, persist = true) => {
  const clamped = Math.min(RATE_MAX, Math.max(RATE_MIN, rate))
  // 手动选档位时结束长按加速态（例如加速过程中打开了倍速条）
  isBoosting.value = false
  playbackRate.value = clamped
  rateBeforeBoost = clamped
  // 这是退加速的另一条路径，兜底监听/看门狗一并摘掉，避免泄漏
  removeBoostFallbackListeners()
  syncVideoRate()
  if (persist) {
    // 写回 store 并落库。不 await：倍速是 UI 即时反馈，等一次 SQLite 写入再变画面
    // 会有明显延迟；updateSetting 内部整体 try/catch，失败只打日志不影响播放。
    void setup.updateSetting('playbackRate', clamped)
  }
}

// 摘掉兜底监听与看门狗定时器（两条退出路径 + 卸载时都要调，保证成对）
const removeBoostFallbackListeners = () => {
  window.removeEventListener('pointerup', stopBoost)
  window.removeEventListener('pointercancel', stopBoost)
  if (boostWatchdogTimer !== null) {
    clearTimeout(boostWatchdogTimer)
    boostWatchdogTimer = null
  }
}

// 长按 3× 临时加速：进入时记住当前用户倍速
const startBoost = () => {
  if (isBoosting.value) return
  rateBeforeBoost = playbackRate.value
  isBoosting.value = true
  syncVideoRate()
  // 先摘再挂，保证多次进入加速态也不会重复注册
  removeBoostFallbackListeners()
  window.addEventListener('pointerup', stopBoost)
  window.addEventListener('pointercancel', stopBoost)
  boostWatchdogTimer = window.setTimeout(() => {
    boostWatchdogTimer = null
    // 30s 还没收到 pointerup/pointercancel → 认为事件被系统吞了，强制恢复
    stopBoost()
  }, BOOST_WATCHDOG_MS)
}

// 结束长按加速：恢复到长按前的倍速
const stopBoost = () => {
  removeBoostFallbackListeners()
  if (!isBoosting.value) return
  isBoosting.value = false
  playbackRate.value = rateBeforeBoost
  syncVideoRate()
}

// 控制层 speed-change 的统一入口：
//   > RATE_MAX（即 3）→ 长按临时加速（**不落库**）
//   <= RATE_MAX      → 常规档位（同时结束加速态）
//
// 注意还有第三条「隐形」路径：长按松手时控制层会 emit 一次 pressBaseRate 把倍速
// 恢复到长按前的值，它同样 <= RATE_MAX，会和「用户主动选档位」撞在同一个分支里。
// 这时候 isBoosting 还是 true，且 rate 恰好等于 rateBeforeBoost —— 用它来识别
// 恢复路径并跳过落库（值本来就在库里，没必要为一次长按多写一次 SQLite，
// 也避免 rateBeforeBoost 万一被改脏时把脏值写进去）。
const handleSpeedChange = (rate: number) => {
  if (rate > RATE_MAX) {
    startBoost()
    return
  }
  // 三个条件同时成立才算「恢复」：正在加速态、值等于进加速前的档位、且这个档位
  // 已经在 store 里了（写库等于空操作）。第三个条件是为了兜住极端时序 —— 万一
  // store 加载失败导致 store 与页面初值不一致，用户在这个状态下真的选了档位，
  // 也不能因为「看着像恢复」就把这次真实选择丢掉。
  const isBoostRestore = isBoosting.value
    && Math.abs(rate - rateBeforeBoost) < 0.001
    && Math.abs(rate - setup.playbackRate) < 0.001
  setPlaybackRate(rate, !isBoostRestore)
}

// 自动播放视频（先静音启动，成功后再取消静音）
const autoPlayVideo = async () => {
  const el = videoRef.value
  if (!el || !setup.autoPlay) return;
  // 已被后来者抢占的旧实例不能再被 loadeddata / src watcher 自动点着，
  // 否则过渡期或缓存残留会重新形成双音轨。
  if (isSuperseded(el)) return

  // 先静音，满足 WebView 自动播放策略
  el.muted = true;
  // 自动播放前把倍速落回去（新源加载后 <video> 的 playbackRate 已回默认 1）
  syncVideoRate();

  try {
    await startPlayback(el);
    // 自动播放成功 → 取消静音，用户听到声音。
    // 若等待 play() 期间已被新实例抢占，保持静音并立刻暂停，避免旧片出声。
    if (isSuperseded(el)) {
      el.muted = true
      el.pause()
      return
    }
    el.muted = false;
  } catch {
    // 自动播放被 WebView 阻止，保持静音或等待用户交互
  }
};

// 进度条变化（拖动过程中）
const onProgressChange = (value: number) => {
  if (!videoRef.value || !videoRef.value.duration) return
  // 标记正在拖拽，阻止 timeupdate 覆盖显示进度
  isSeeking.value = true
  // 仅更新显示进度，不跳转视频（松手后才跳转）
  displayProgress.value = value
  const newTime = (value / 100) * videoRef.value.duration
  // 显示当前时间消息（使用临时显示，等待 change 事件来隐藏）
  showGestureMessageTemporary(`${formatTime(newTime)}`)
}

// 进度条拖动结束（松开鼠标/手指）
const onProgressChangeEnd = () => {
  // 将显示进度同步到实际播放进度
  if (videoRef.value?.duration) {
    const newTime = (displayProgress.value / 100) * videoRef.value.duration
    videoRef.value.currentTime = newTime
  }
  isSeeking.value = false
  // 立即隐藏消息
  hideGestureMessage()
}

// 进入全屏
const enterFullscreen = async () => {
  if (!videoPlayerRef.value) return;
  try {
    // 进入沉浸式（等待完成，避免与 requestFullscreen 竞态导致系统栏重新弹出）
    try {
      await enterImmersive();
    } catch (e) {
      console.error('进入沉浸模式失败:', e);
    }
    // 锁定屏幕为横向
    lockLandscape();
    // 请求全屏
    await videoPlayerRef.value.requestFullscreen();
    // Android 返回键由 App.vue 的 onBackButtonPress 统一拦截，不再插入假历史状态
  } catch (err) {
    console.error('进入全屏失败:', err);
  }
};

// 退出全屏（由子组件调用或内部逻辑触发）
const exitFullscreen = async () => {
  try {
    // 如果当前处于全屏状态，则退出
    if (document.fullscreenElement) {
      await document.exitFullscreen();
      exitImmersive();
      lockPortraitOnMobile();
    }
  } catch (err) {
    console.error('退出全屏失败:', err);
  }
};

// 处理子组件触发的退出全屏逻辑
const handleExitFullscreen = async () => {
  await exitFullscreen();
  fullscreenState.value = false;
};

// 处理服务器刷新
const handleRefreshServer = () => {
  // console.log('[videoPlayer.vue] 触发服务器刷新')
  emit('refreshServer')
}

// 处理清晰度切换
const handleDefinitionChange = (index: number) => {
  // console.log('[videoPlayer.vue] 触发清晰度切换:', index)
  emit('definition-change', index)
}
// 监听全屏状态变化 (处理 ESC 键、手势退出、App.vue 返回键拦截触发的退出等情况)
const handleFullscreenChange = () => {
  // 仅同步状态，不操作路由（Android 返回键由 App.vue 的 onBackButtonPress 统一拦截）
  fullscreenState.value = !!document.fullscreenElement;
};

// 响应 App.vue 返回键拦截：完整退出全屏（含沉浸模式恢复、横屏恢复）
const handlePlayerExitFullscreen = () => {
  exitFullscreen();
};

const goBack = inject<() => void>('goBack');
const goHome = inject<() => void>('goHome');

// 起播 seek 只做一次：之后再触发 loadedmetadata（换清晰度 / 换服务器 / reload）
// 不能又把人拽回上次的断点，否则用户手动拖到的位置会被反复冲掉
let hasAppliedInitialTime = false

// 尝试把播放位置挪到断点。元数据没就绪（duration 还拿不到）时直接返回，
// 等 watcher / 下一次 loadedmetadata 再来
const applyInitialTime = () => {
  // 只做一次：换清晰度 / 换服务器 / 重试加载都会再触发 loadedmetadata，
  // 那时用户可能已经看了十分钟，再拽回断点等于把进度吞掉
  if (hasAppliedInitialTime) return
  const el = videoRef.value
  if (!el) return
  const duration = el.duration
  if (!Number.isFinite(duration) || duration <= 0) return
  const target = props.initialTime ?? 0
  if (target > 0 && target < duration - RESUME_TAIL_GUARD) {
    // seek 之后重新同步一次倍速：个别 WebView 在 seek 时会重置 playbackRate
    el.currentTime = target
    syncVideoRate()
    hasAppliedInitialTime = true
  } else if (target > 0) {
    // 断点落在片尾保护区（库里的写入侧已归零，这里兜住历史脏数据）：
    // 也算「已经处理过」，不必每次 loadedmetadata 再试一遍
    hasAppliedInitialTime = true
  } else {
    // target 仍是 0 —— 很可能父组件查库还没回来（离线降级路径里 src 先赋值、
    // 断点后才 await 到）。**这里刻意不锁定标记**，否则那条路径的续播会被丢掉；
    // 只把上报基准对齐当前播放位置，避免首次 timeupdate 拿 0 秒冲掉库里的断点。
    lastEmitPosition = el.currentTime
    lastEmitAt = Date.now()
    return
  }
  // seek 之后把上报基准重置到实际起播点：否则首次 timeupdate 会拿 0 秒
  // 把这个作品已有的断点冲掉
  lastEmitPosition = el.currentTime
  lastEmitAt = Date.now()
}

// initialTime 可能比 src 晚到（父组件要先查库才拿到断点），metadata 早就
// 加载完了也不会再触发 loadedmetadata，所以补一条监听兜住这个时序
watch(() => props.initialTime, () => {
  if (!hasAppliedInitialTime) applyInitialTime()
})

// 元数据加载完成（命名函数，onUnmounted 才能真的解绑）
const handleLoadedMetadata = () => {
  updateTime();
  metadataLoaded.value = true;
  // 重新应用倍速：换源/切清晰度/换服务器/reload() 之后，<video> 的 playbackRate
  // 会回到默认 1，这里统一兜底一次（长按加速中也按加速态写）
  syncVideoRate();
  // 断点续播：放在 syncVideoRate 之后，保证 seek 用当前倍速起播
  applyInitialTime()
}

// ===== <video> 事件处理器（命名函数，onUnmounted 里必须用同一引用才能摘掉）=====
// 以前这里全是内联匿名箭头，卸载时又 new 一批匿名箭头去 removeEventListener，
// 引用根本对不上；播放页不再被缓存后每次进出都会新建实例，残留监听会累积。
const handleLoadStart = () => {
  isLoading.value = true
  isState.value = 'loading'
}
const handleVideoError = () => {
  // 没有实际视频源时忽略 error（空 src 加载会被浏览器报 error）
  if (!videoSrc.value) return
  isLoading.value = false
  isState.value = 'failed'
  console.error('[videoPlayer] 视频加载失败')
}
const handleSuspend = () => {
  // 缓存数据足够播放，浏览器暂停加载：目前无需额外动作
}
const handleStalled = () => {
  // 网络波动：目前由 isLoading / waiting 组合表达，无需额外动作
}
const handlePlay = () => {
  const el = videoRef.value
  if (!el) return
  // HTML 的 autoplay 属性是独立于 startPlayback() 的起播路径，play 事件是
  // 唯一能兜住它的地方。已被抢占的旧实例若在这里又 claim，会反过来把新
  // 实例暂停，所以先判 isSuperseded 并立刻按停。
  if (isSuperseded(el)) {
    el.muted = true
    el.pause()
    return
  }
  claimPlayback(el)
  isPlaying.value = true
  videoEnded.value = false
  // 播放期间不锁屏；暂停/结束会关掉，所以这里每次都重新申请
  void applyKeepScreenOn(true)
}
const handleLoadedData = () => {
  // 兜底：如果 src watcher 中因视频未加载而 play() 失败，这里重试
  autoPlayVideo()
}
const handleWaiting = () => {
  isLoading.value = true // 数据不足，显示加载指示器
}
const handlePlaying = () => {
  isLoading.value = false // 从缓冲恢复，隐藏加载指示器
}
const handleCanPlayThrough = () => {
  isLoading.value = false // 已缓冲足够，隐藏加载指示器
  if (isState.value === 'loading') {
    isState.value = 'success'
  }
}

onMounted(async () => {
  // 挂载/卸载监听
  document.addEventListener('fullscreenchange', handleFullscreenChange);
  window.addEventListener('player-exit-fullscreen', handlePlayerExitFullscreen);
  // 从后台切回来时 Wake Lock 已被浏览器回收，要重新申请（命名函数，能真的解绑）
  document.addEventListener('visibilitychange', handleVisibilityChange);

  // 绑定视频事件（全部用同一个命名函数引用，onUnmounted 才能真的摘掉）
  if (videoRef.value) {
    const el = videoRef.value
    el.addEventListener('loadstart', handleLoadStart)
    el.addEventListener('error', handleVideoError)
    el.addEventListener('suspend', handleSuspend)
    el.addEventListener('stalled', handleStalled)
    el.addEventListener('play', handlePlay)
    el.addEventListener('pause', handlePause)
    el.addEventListener('ended', handleEnded)
    el.addEventListener('timeupdate', updateTime)
    el.addEventListener('loadedmetadata', handleLoadedMetadata)
    el.addEventListener('loadeddata', handleLoadedData)
    el.addEventListener('waiting', handleWaiting)
    el.addEventListener('playing', handlePlaying)
    el.addEventListener('canplaythrough', handleCanPlayThrough)
    // 初始化总时长
    if (el.duration) {
      totalTime.value = formatTime(el.duration);
    }
  }

  // 保存进入页面时的原始屏幕亮度，用于离开时恢复
  try {
    originalBrightness.value = await getScreenBrightness()
  } catch (e) {
    console.warn('[videoPlayer] 获取原始亮度失败:', e)
  }
});

onUnmounted(() => {
  document.removeEventListener('fullscreenchange', handleFullscreenChange);
  window.removeEventListener('player-exit-fullscreen', handlePlayerExitFullscreen);
  document.removeEventListener('visibilitychange', handleVisibilityChange);

  const el = videoRef.value
  // 先交还播放权再停：这样下面的 pause() 不会再让本实例被当成 active owner，
  // 也不会出现「旧实例卸载、常亮被关掉」误伤已经接管的新实例。
  const wasActive = el ? releasePlayback(el) : false

  // 清理事件监听（与 onMounted 同一批命名函数引用，必须真能摘掉）。
  // 放在清 src / load() 之前：空 src 会同步触发 error/emptied，
  // 监听还挂着就会在退出时误报一次「视频加载失败」。
  if (el) {
    el.removeEventListener('loadstart', handleLoadStart)
    el.removeEventListener('error', handleVideoError)
    el.removeEventListener('suspend', handleSuspend)
    el.removeEventListener('stalled', handleStalled)
    el.removeEventListener('play', handlePlay)
    el.removeEventListener('pause', handlePause)
    el.removeEventListener('ended', handleEnded)
    el.removeEventListener('timeupdate', updateTime)
    el.removeEventListener('loadedmetadata', handleLoadedMetadata)
    el.removeEventListener('loadeddata', handleLoadedData)
    el.removeEventListener('waiting', handleWaiting)
    el.removeEventListener('playing', handlePlaying)
    el.removeEventListener('canplaythrough', handleCanPlayThrough)
    // 显式停播并释放解码器：Android WebView 只把 DOM 摘掉并不保证立刻让出
    // 音频通道，清 src + load() 才能让旧片的解码器/音轨真正释放。
    // 先补报当前位置：播放页不再被 keep-alive 缓存，「退出即销毁」，
    // 若最后几秒不足 5 秒阈值又没触发过 pause，就必须在这里落库，
    // 否则返回同一个视频时断点会回退。
    flushProgress()
    el.pause()
    el.removeAttribute('src')
    el.load()
  }

  // 常亮是进程级（FLAG_KEEP_SCREEN_ON / WakeLock）：只有仍是 owner 的实例
  // 卸载时才有权关掉。被后来者抢占的旧实例卸载发生在过渡动画之后，
  // 若这里无条件 setKeepScreenOn(false) 会把新实例刚申请的常亮一起关掉。
  keepScreenOnWanted = false
  releaseWakeLock()
  if (wasActive) {
    void setKeepScreenOn(false)
  }
  // 长按加速的兜底监听/看门狗必须摘干净：引用的是同一个命名函数与同一个定时器句柄。
  removeBoostFallbackListeners();
  // 不 revoke localPosterUrl：它来自 getImageIwara 的 LRU 缓存，所有权在缓存那边。
  // 在这里释放会让缓存里留一条指向已失效 blob 的记录，之后任何人命中都是裂图。
  // 只把本地引用清掉即可。
  localPosterUrl.value = '';
  // 恢复原始屏幕亮度（-1.0 表示系统默认，让系统接管）
  try {
    setScreenBrightness(originalBrightness.value)
  } catch (e) {
    console.warn('[videoPlayer] 恢复亮度失败:', e)
  }
});

// 处理子组件的手势事件
const handleGestureEvent = async (event: { type: string; value?: number; isEnd?: boolean }) => {
  // console.log('[videoPlayer.vue] 收到手势事件:', event)

  // 控制栏锁定：所有手势一律不响应（seek/rewind/forward 也不放行）。
  // 必须是第一行短路 —— 锁定的意义就是「手指乱碰也不改任何東西」。
  if (controlsLocked.value) return

  if (!videoRef.value) return

  switch (event.type) {
    case 'brightness': {
      if (event.isEnd) {
        // 松手：把被节流挡下的最后一帧补发出去。
        // 不补的话画面亮度会停在倒数第二帧，和手指最终位置对不上，
        // 下次进播放器读到的系统亮度也是错的。
        if (pendingBrightness !== null) {
          setScreenBrightness(pendingBrightness)
          pendingBrightness = null
        }
        lastBrightnessApplyAt = 0
        // 滑动结束，重置基准值，隐藏消息
        gestureBrightnessBase = null
        hideGestureMessage()
      } else if (event.value !== undefined) {
        // 第一帧：读取系统当前亮度作为基准
        if (gestureBrightnessBase === null) {
          const sysBrightness = await getScreenBrightness()
          // sysBrightness: -1(系统默认) → 当作 100; 0.0~1.0 → 映射为 0~100
          gestureBrightnessBase = sysBrightness < 0 ? 100 : Math.round(sysBrightness * 100)
        }
        // deltaPercent(event.value) 是相对位移，叠加到基准值上得到绝对值
        const absolute = gestureBrightnessBase + event.value
        const clamped = Math.max(0, Math.min(100, Math.round(absolute)))
        const normalized = clamped / 100 // 转为 0.0~1.0
        const now = Date.now()
        if (now - lastBrightnessApplyAt < GESTURE_APPLY_THROTTLE_MS) {
          // 节流窗口内的中间帧：只记下最新值，等下一帧或松手(isEnd)时再打 IPC
          pendingBrightness = normalized
        } else {
          lastBrightnessApplyAt = now
          pendingBrightness = null
          setScreenBrightness(normalized)
          showGestureMessageTemporary(t('player.brightness', { n: clamped }))
        }
      }
      break
    }
    case 'volume': {
      if (event.isEnd) {
        // 松手：补发被节流挡下的最后一帧（同亮度，理由见上）
        if (pendingVolume !== null) {
          setVolume(pendingVolume)
          pendingVolume = null
        }
        lastVolumeApplyAt = 0
        // 滑动结束，重置基准值，隐藏消息
        gestureVolumeBase = null
        hideGestureMessage()
      } else if (event.value !== undefined) {
        // 第一帧：读取系统当前音量作为基准
        if (gestureVolumeBase === null) {
          const sysVolume = await getVolume()
          // sysVolume: 0.0~1.0 → 映射为 0~100
          gestureVolumeBase = Math.round(sysVolume * 100)
        }
        // deltaPercent(event.value) 是相对位移，叠加到基准值上得到绝对值
        const absolute = gestureVolumeBase + event.value
        const clamped = Math.max(0, Math.min(100, Math.round(absolute)))
        const normalized = clamped / 100 // 转为 0.0~1.0
        const now = Date.now()
        if (now - lastVolumeApplyAt < GESTURE_APPLY_THROTTLE_MS) {
          pendingVolume = normalized
        } else {
          lastVolumeApplyAt = now
          pendingVolume = null
          setVolume(normalized)
          showGestureMessageTemporary(t('player.volume', { n: clamped }))
        }
      }
      break
    }
    case 'seek':
      // 调整视频进度（滑动中仅更新显示，松手后才跳转）
      if (event.isEnd) {
        // 滑动结束：将显示进度同步到实际播放
        if (videoRef.value?.duration) {
          const newTime = (displayProgress.value / 100) * videoRef.value.duration
          videoRef.value.currentTime = newTime
        }
        isSeeking.value = false
        // 立即隐藏消息
        hideGestureMessage()
      } else if (event.value !== undefined) {
        // 滑动中，标记正在滑动，仅更新显示进度
        isSeeking.value = true
        displayProgress.value = event.value
        if (videoRef.value.duration) {
          const newTime = (event.value / 100) * videoRef.value.duration
          showGestureMessageTemporary(`${formatTime(newTime)} / ${totalTime.value}`)
        }
      }
      break
    case 'rewind':
      // 快退10秒 - 双击操作，延迟隐藏
      videoRef.value.currentTime = Math.max(0, videoRef.value.currentTime - 10)
      // 立即刷新进度显示：加载/暂停/缓冲中 timeupdate 不会触发，进度条会滞后于实际播放进度
      updateTime()
      showGestureMessageDelayed(t('player.rewind10s'))
      break
    case 'forward':
      // 快进10秒 - 双击操作，延迟隐藏
      videoRef.value.currentTime = Math.min(videoRef.value.duration, videoRef.value.currentTime + 10)
      // 立即刷新进度显示
      updateTime()
      showGestureMessageDelayed(t('player.forward10s'))
      break
  }
}

// 重新播放视频
const replay = () => {
  if (!videoRef.value) return;
  videoEnded.value = false;
  videoRef.value.currentTime = 0;
  // replay 不会重新加载源，playbackRate 本身不会丢；这里再显式同步一次，
  // 保证「结束态下改过倍速」等边缘情况下播放起点的倍速是正确的
  syncVideoRate();
  isPlaying.value = true // 乐观更新
  // 重播也是一次「主动起播」：必须走 owner 登记，否则用户手动重播的旧实例
  // 会绕过仲裁，和新实例同时出声。
  startPlayback(videoRef.value).catch(() => {
    // play() 被浏览器阻止，回滚状态
    isPlaying.value = false
  })
  // 用户主动重播 = 从头看，必须把库里的断点清掉：
  // 否则下次进来又会 seek 回旧位置（他刚说了要从头看）
  const replayDuration = videoRef.value.duration
  if (Number.isFinite(replayDuration) && replayDuration > 0) {
    lastEmitPosition = 0
    lastEmitAt = Date.now()
    emit('progress', { currentTime: 0, duration: replayDuration })
  }
};

// 视频加载失败后重试
//
// 这里**不能**只调 videoRef.load()：失败往往是流地址本身废了（本地转发服务
// 那一轮候选边缘全失败、或者 DNS 缓存里的 IP 正好下线），同一个 URL 再 load
// 一次还是失败，用户看到的就是「按钮没反应，只能退出去重进」。
//
// 所以交给父组件重新取一次流地址（会重新走 x-version → 清晰度清单 → 重新
// 解析 IP），父组件更新 :src 后 watcher 自然把状态切回 loading。
const handleRetry = () => {
  if (!videoRef.value) return
  isState.value = 'loading'
  isLoading.value = true
  emit('retry')
}

// 供父组件在「重新取到了同一个 URL」时直接驱动底层重载（props 没变化，
// watcher 不会触发，需要我们主动 load 一次）
const reloadSource = () => {
  if (!videoRef.value) return
  isState.value = 'loading'
  isLoading.value = true
  // 主动 load 会重置 playbackRate，先记下当前值，loadedmetadata 处理器里会再兜底应用一次
  syncVideoRate()
  videoRef.value.load()
  syncVideoRate()
}

defineExpose({ replay, reloadSource, setPlaybackRate, playbackRate, scaleMode, setScaleMode, cycleScaleMode });
</script>

<template>
  <div class="video-player" ref="videoPlayerRef">
    <!-- 不在此处绑定点击暂停：控制层(control/controlFullscreen)已全屏覆盖并统一处理单击/双击，
         若视频本身再绑定 @click="togglePlay"，首次点击（尤其控制栏隐藏时）会被误判为暂停 -->
    <video ref="videoRef" :src="videoSrc" :autoplay="setup.autoPlay" playsinline :style="{ objectFit: scaleMode }"
      :poster="setup.autoPlay ? '../../static/img/transparent.png' : (localPosterUrl || '../../static/img/transparent.png')"></video>
    <!-- 视频暗色遮罩（播放完成时显示） -->
    <div v-if="videoEnded" class="black-overlay"></div>
    <!-- 缓冲加载指示器（底层，与手势提示解耦，可同时显示） -->
    <div v-if="isLoading" class="msg-view msg-loading">
      <v-progress-circular color="#00796B" bg-color="#ffffff66" :size="70" :width="7"
        indeterminate></v-progress-circular>
    </div>
    <!-- 视频加载失败提示（样式与重新播放按钮保持一致） -->
    <div v-if="isState === 'failed'" class="fail-view">
      <div class="fail-text">{{ t('player.videoLoadFailed') }}</div>
      <div class="fail-retry" @click="handleRetry">
        <font-awesome-icon icon="fa-solid fa-rotate-right" />
        <span>{{ t('player.reload') }}</span>
      </div>
    </div>
    <!-- 手势操作消息显示（顶层，位于加载转圈之上） -->
    <div v-if="gestureMessage" class="msg-view msg-gesture">
      <div class="msg">{{ gestureMessage }}</div>
    </div>
    <!-- 使用 fullscreenState 控制显示 -->
    <controlFullscreen v-if="fullscreenState" :is-playing="isPlaying" :progress="displayProgress" :buffered="buffered"
      :current-time="currentTime" :total-time="totalTime" :video-element="videoRef" :metadataLoaded="metadataLoaded"
      :title="props.title" :server="props.server" :video-files="props.videoFiles"
      :current-definition-index="props.currentDefinitionIndex" @exit="handleExitFullscreen" @toggle-play="togglePlay"
      @progress-change="onProgressChange" @progress-change-end="onProgressChangeEnd" @gesture="handleGestureEvent"
      :is-refreshing-server="props.isRefreshingServer" @refresh-server="handleRefreshServer"
      @definition-change="handleDefinitionChange" @replay="replay"
      :video-ended="videoEnded" :is-like="props.isLike" :vid="props.vid" :like-num="props.likeNum"
      :username="props.username" :author-name="props.authorName" :poster="props.poster" :play-num="props.playNum"
      :playback-rate="playbackRate" @speed-change="handleSpeedChange"
      :controls-locked="controlsLocked" @toggle-lock="handleToggleLock"
      :scale-mode="scaleMode" @cycle-scale-mode="cycleScaleMode"
      @like="(val: boolean) => emit('like', val)" />
    <control v-else :is-playing="isPlaying" :progress="displayProgress" :buffered="buffered" :current-time="currentTime"
      :total-time="totalTime" :metadataLoaded="metadataLoaded" @toggle-play="togglePlay" @progress-change="onProgressChange"
      @progress-change-end="onProgressChangeEnd" @enter-fullscreen="enterFullscreen" @go-back="goBack" @go-home="goHome"
      @gesture="handleGestureEvent" @replay="replay" :video-ended="videoEnded"
      :playback-rate="playbackRate" @speed-change="handleSpeedChange"
      :controls-locked="controlsLocked" @toggle-lock="handleToggleLock"
      :scale-mode="scaleMode" @cycle-scale-mode="cycleScaleMode" />
  </div>
</template>

<style lang="scss" scoped>
.video-player {
  background-color: #000;
  overflow: hidden;
  position: relative;
  width: 100%;

  video {
    width: 100%;
    height: 100%;
    // object-fit 由内联样式 :style="{ objectFit: scaleMode }" 控制（contain/cover/fill 三档可切），
    // 这里不要再写死，否则和内联样式打架，后来人也会误以为只有 contain 一种
  }

  .black-overlay {
    height: 100%;
    width: 100%;
    position: absolute;
    background-color: rgba(0, 0, 0, 0.5);
    top: 0;
    left: 0;
    z-index: 10;
  }

  .msg-view {
    height: 100%;
    width: 100%;
    position: absolute;
    top: 0;
    left: 0;
    z-index: 20;
    display: flex;
    align-items: center;
    justify-content: center;
    pointer-events: none; // 确保点击事件可以穿透到视频

    // 加载转圈在底层
    &.msg-loading {
      z-index: 18;
    }

    // 手势操作提示在顶层
    &.msg-gesture {
      z-index: 21;
    }

    .msg {
      color: #fff;
      background-color: rgba(0, 0, 0, 0.4);
      display: flex;
      align-items: center;
      justify-content: center;
      width: 100px;
      height: 40px;
      border-radius: 8px;
    }
  }
}

// 视频加载失败（样式与重新播放按钮保持一致）
.fail-view {
  position: absolute;
  top: 50%;
  left: 50%;
  transform: translate(-50%, -50%);
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 12px;
  color: #fff;
  z-index: 3;

  .fail-text {
    font-size: 0.9rem;
    opacity: 0.8;
  }

  .fail-retry {
    display: flex;
    flex-direction: row;
    align-items: center;
    justify-content: center;
    gap: 8px;
    cursor: pointer;
    user-select: none;
    background: none;
    border: none;
    padding: 12px 16px;
    color: #fff;

    svg {
      font-size: 1.4rem;
    }

    span {
      font-size: 0.9rem;
    }

    &:active {
      opacity: 0.7;
    }
  }
}
</style>
