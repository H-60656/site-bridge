<script setup lang="ts">
import { ref, watch, onMounted, onUnmounted, computed } from 'vue'
import { useI18n } from 'vue-i18n'
import Hammer from 'hammerjs'
import { exitImmersive } from '../../plugins/immersive'
import { lockPortraitOnMobile } from '../../plugins/useOrientation'
import { getNetworkInfo, getBatteryInfo } from '../../plugins/deviceInfo'
import { likeVideo, unlikeVideo, buildAria2Filename } from '../../core/api'
import { ai, setupStore } from '../../core/store'
import { showShortToast } from '../../core/toast'
import { startMediaDownload } from '../../core/downloadTask'
import customRange from './customRange.vue'

const { t } = useI18n()
const aiStore = ai()

// Props - 接收父组件传递的数据
const props = defineProps<{
  isPlaying: boolean
  progress: number
  buffered: number
  currentTime: string
  totalTime: string
  videoElement: HTMLVideoElement | null
  metadataLoaded?: boolean // 是否已经播放过
  title?: string // 视频标题
  server?: string // 服务器名称
  videoFiles?: Array<{ id: string; name: string; server: string; type: string; view: string; download: string }> // 视频文件列表
  currentDefinitionIndex?: number // 当前选中的清晰度索引
  videoEnded?: boolean // 视频是否播放完成
  isRefreshingServer?: boolean // 是否正在切换服务器
  isLike?: boolean // 是否已点赞
  vid?: string // 视频ID
  likeNum?: number // 点赞数
  username?: string // 作者用户名（用于下载文件名）
  authorName?: string // 作者昵称（用于下载记录）
  poster?: string // 视频封面
  playNum?: number // 播放数
  playbackRate?: number // 父组件持有的当前倍速（默认 1）
  controlsLocked?: boolean // 控制栏是否被锁定（锁定后所有手势/点击失效，只留解锁按钮）
  scaleMode?: 'contain' | 'cover' | 'fill' // 父组件持有的当前画面比例档位
}>()

// 当前选中清晰度对应的下载链接
const currentDownloadUrl = computed(() => {
  if (!props.videoFiles || props.currentDefinitionIndex === undefined) return ''
  return props.videoFiles[props.currentDefinitionIndex]?.download || ''
})

// 下载缓存（只负责发起下载，管理在离线缓存页）——参考 info.vue
const isDownloading = ref(false)

async function downloadVideo() {
  if (isDownloading.value) return
  if (!props.vid) {
    showShortToast(t('common.fetchDownloadFailed'))
    return
  }
  const download = currentDownloadUrl.value
  if (!download) {
    showShortToast(t('common.fetchDownloadFailed'))
    return
  }
  const vid = props.vid

  const setup = setupStore()

  // 只有真的置过守卫才复位。判重命中 / 目录不可写这两条在原手写版里根本没置位
  // （guard 之前就 return 了），若在这里无条件复位，会把另一次并发点击正在持有
  // 的守卫提前清掉。
  let guardRaised = false

  try {
    // 判重 / 目录可写校验 / 落库 / 提示 / 等端口 / 发起下载都在公共实现里，
    // 这里只交代「怎么算文件名、带哪些元数据」。
    await startMediaDownload({
      downloadId: vid,
      url: download,
      saveDir: setup.videoSavePath,
      filename: buildAria2Filename(
        props.title || '',
        vid,
        props.username || '',
        '.mp4',
      ),
      // 与原实现一致：`setup` 是 store，原代码是在 invoke 前一刻才读
      // `setup.maxConcurrentDownloads`，所以这里传函数而不是快照值。
      maxConcurrent: () => setup.maxConcurrentDownloads,
      cache: {
        title: props.title || '',
        author: props.authorName || '',
        coverUrl: props.poster || '',
        // 与原实现一致：这里的「集数」恒为 0、isR18 恒为 false。
        longNum: 0,
        viewNum: props.playNum || 0,
        likeNum: props.likeNum || 0,
        isR18: false,
        ai: aiStore.value,
      },
      t,
      // 判重与目录校验都过了才置守卫 —— 与原实现的置位时刻一致。
      onChecksPassed: () => {
        guardRaised = true
        isDownloading.value = true
      },
    })
  } finally {
    if (guardRaised) isDownloading.value = false
  }
}

// Emits - 向父组件事件
const emit = defineEmits<{
  (e: 'exit'): void
  (e: 'togglePlay'): void
  (e: 'progressChange', value: number): void
  (e: 'progressChangeEnd'): void
  (e: 'gesture', event: { type: string; value?: number; isEnd?: boolean }): void
  (e: 'replay'): void
  (e: 'refreshServer'): void // 刷新服务器列表
  (e: 'definitionChange', index: number): void // 切换清晰度
  (e: 'like', isLiked: boolean): void // 点赞状态变化
  (e: 'speedChange', rate: number): void // 倍速变化（3 表示长按临时加速）
  (e: 'toggleLock'): void // 请求父组件切换控制栏锁定状态
  (e: 'cycleScaleMode'): void // 请求父组件切到下一档画面比例
}>()

// 锁定状态：父组件是唯一持有者，这里只读 props
const locked = () => props.controlsLocked === true

// 画面比例三档的短标签。文案走 locale（player.scaleContain / scaleCover / scaleFill），
// 中文「适应 / 裁剪 / 拉伸」比 contain/cover/fill 对普通用户更有意义。
const SCALE_LABEL_KEY: Record<'contain' | 'cover' | 'fill', string> = {
  contain: 'player.scaleContain',
  cover: 'player.scaleCover',
  fill: 'player.scaleFill'
}

const scaleLabel = computed(() => t(SCALE_LABEL_KEY[props.scaleMode ?? 'contain']))

// 本地进度状态，用于UI实时更新
const localProgress = ref(props.progress)

// 监听父组件传来的progress变化，同步到本地
watch(() => props.progress, (newVal) => {
  localProgress.value = newVal
})

// ===== 倍速播放：右侧倍速抽屉 =====
// 可选档位（纯数字文案，不需要 i18n）
const RATE_OPTIONS = [0.5, 0.75, 1, 1.25, 1.5, 2]
const showSpeedDrawer = ref(false)

const currentRate = computed(() => props.playbackRate ?? 1)

const formatRate = (rate: number) => `${rate}×`

const isCurrentRate = (rate: number) => Math.abs(currentRate.value - rate) < 0.001

// 打开倍速抽屉时暂停自动隐藏，关闭后恢复
const toggleSpeedDrawer = () => {
  // 锁定态不允许打开倍速抽屉
  if (locked()) return
  showSpeedDrawer.value = !showSpeedDrawer.value
  if (showSpeedDrawer.value) {
    // 与清晰度抽屉互斥，避免两个抽屉叠在一起
    showDrawer.value = false
    clearHideTimer()
  } else {
    resetHideTimer()
  }
}

const closeSpeedDrawer = () => {
  if (!showSpeedDrawer.value) return
  showSpeedDrawer.value = false
  resetHideTimer()
}

const selectSpeed = (rate: number) => {
  emit('speedChange', rate)
  closeSpeedDrawer()
}

// ===== 长按 3× 临时加速 =====
const LONG_PRESS_MS = 500 // 长按判定时长
const LONG_PRESS_MOVE_TOLERANCE = 10 // 位移超过 10px 视为滑动，取消长按
const BOOST_RATE = 3 // 长按期间的临时倍速

let longPressTimer: number | null = null
// 长按结束后解除「吞掉 click」状态的兜底定时器（pointercancel 时浏览器可能不再发 click）
let longPressClickResetTimer: number | null = null
// 长按刚触发过 → 紧随其后的一次 click 要被吞掉
const longPressActive = ref(false)
// 3× 是否已经真正下发给父组件（普通变量，不需要响应式）
let boostApplied = false
// 按下时的坐标与倍速，用于位移判定与释放后恢复
let pressStartX = 0
let pressStartY = 0
let pressBaseRate = 1

const clearLongPressTimer = () => {
  if (longPressTimer !== null) {
    clearTimeout(longPressTimer)
    longPressTimer = null
  }
}

const clearLongPressClickReset = () => {
  if (longPressClickResetTimer !== null) {
    clearTimeout(longPressClickResetTimer)
    longPressClickResetTimer = null
  }
}

// 恢复长按前的速率（仅当加速确实生效过）
const restoreRateAfterBoost = () => {
  if (!boostApplied) return
  boostApplied = false
  emit('speedChange', pressBaseRate)
}

// 取消长按（尚未触发时只是清定时器；已触发则按需恢复速率）
const cancelLongPress = (restoreRate = false) => {
  clearLongPressTimer()
  if (restoreRate) restoreRateAfterBoost()
}

// 结束一次长按交互：恢复速率，但保留 longPressActive 让随后的 click 被吞掉
const finishLongPress = () => {
  clearLongPressTimer()
  restoreRateAfterBoost()
  if (!longPressActive.value) return
  clearLongPressClickReset()
  longPressClickResetTimer = window.setTimeout(() => {
    longPressActive.value = false
    longPressClickResetTimer = null
  }, 400)
}

// 位移超过阈值即取消长按
const handleLongPressMove = (event: PointerEvent) => {
  if (longPressTimer === null && !boostApplied) return
  const deltaX = Math.abs(event.clientX - pressStartX)
  const deltaY = Math.abs(event.clientY - pressStartY)
  if (deltaX <= LONG_PRESS_MOVE_TOLERANCE && deltaY <= LONG_PRESS_MOVE_TOLERANCE) return
  // 已经加速过的先恢复速率，避免滑动中一直 3×
  cancelLongPress(true)
}

// 指针抬起/取消：结束长按
const handleLongPressEnd = () => {
  window.removeEventListener('pointermove', handleLongPressMove)
  window.removeEventListener('pointerup', handleLongPressEnd)
  window.removeEventListener('pointercancel', handleLongPressEnd)
  finishLongPress()
}

// 指针离开中间区域：同样结束本次长按
// 注意这里**不能**立刻把 longPressActive 置 false：触摸设备上 pointerleave 会排在 click 之前，
// 提前清掉标志会让长按后的 click 漏过去（变成暂停/播放）。交给 finishLongPress 的 400ms 兜底清理。
const handleLongPressLeave = () => {
  if (longPressTimer === null && !boostApplied && !longPressActive.value) return
  window.removeEventListener('pointermove', handleLongPressMove)
  window.removeEventListener('pointerup', handleLongPressEnd)
  window.removeEventListener('pointercancel', handleLongPressEnd)
  finishLongPress()
}

// 开始一次长按检测（pointerdown 时调用）
const startLongPress = (event: PointerEvent) => {
  // 锁定态不响应长按 3× 加速
  if (locked()) return
  // 元数据未就绪 / 已播放完毕时不响应；只处理主键（右键、中键忽略）
  if (!props.metadataLoaded || props.videoEnded) return
  if (event.button !== 0) return

  clearLongPressTimer()
  clearLongPressClickReset()
  longPressActive.value = false
  boostApplied = false
  pressStartX = event.clientX
  pressStartY = event.clientY
  // 记录长按前的速率，松开后按它恢复（而不是硬编码 1×）
  pressBaseRate = currentRate.value

  window.addEventListener('pointermove', handleLongPressMove)
  window.addEventListener('pointerup', handleLongPressEnd)
  window.addEventListener('pointercancel', handleLongPressEnd)

  longPressTimer = window.setTimeout(() => {
    longPressTimer = null
    longPressActive.value = true
    boostApplied = true
    // 3× 由父组件识别（>2 视为长按临时加速）
    emit('speedChange', BOOST_RATE)
    // 加速期间控制栏保持可见
    clearHideTimer()
  }, LONG_PRESS_MS)
}

// 监听 videoEnded：播放完成后常显控件，重播后恢复自动隐藏
watch(() => props.videoEnded, (ended) => {
  if (ended) {
    showControl.value = true
    clearHideTimer()
  } else {
    resetHideTimer()
  }
})

// 监听锁定状态：
// 上锁 → 强制显示控制栏（否则如果锁的瞬间控制栏正好是隐藏的，解锁按钮就看不见了，
//        而 .touch 层又会因为锁定而不响应单击，用户被彻底锁死），关掉两个抽屉，停掉自动隐藏；
// 解锁 → 恢复正常自动隐藏。
watch(() => props.controlsLocked, (isLocked) => {
  if (isLocked) {
    showDrawer.value = false
    showSpeedDrawer.value = false
    showControl.value = true
    clearHideTimer()
  } else {
    resetHideTimer()
  }
})

// 控制栏显示状态
const showControl = ref(true)
// console.log('[controlFullscreen.vue] 初始化 showControl:', showControl.value)

// Drawer 显示状态
const showDrawer = ref(false)

// 自动隐藏定时器
let hideTimer: number | null = null

// 点击计数和定时器（用于区分单击/双击）
let clickTimer: number | null = null
let clickCount = 0
// 双击后重置 clickCount 的定时器，防止后续单击被阻塞
let doubleTapResetTimer: number | null = null
// 上次点击时间戳，用于过滤硬件噪声导致的假双击（如 10ms 间隔的触点抖动）
let lastClickTime = 0
// 根据设备是否支持触摸初始化指针类型，避免手机等触摸设备被误判为 mouse，
// 否则单次点击会被当作鼠标单击而 emit('togglePlay')（暂停），
// 而不是切换控制栏显示。
const pointerType = ref<'mouse' | 'touch' | 'pen'>(
  typeof window !== 'undefined' && (('ontouchstart' in window) || navigator.maxTouchPoints > 0) ? 'touch' : 'mouse'
)

// Hammer.js 实例
let hammerMiddle: InstanceType<typeof Hammer> | null = null
let hammerTouch: InstanceType<typeof Hammer> | null = null

// 显示控制栏并重置自动隐藏定时器
const showControlBar = () => {
  // console.log('[controlFullscreen.vue] showControlBar 被调用')
  showControl.value = true
  resetHideTimer()
}

// 隐藏控制栏
const hideControlBar = () => {
  // console.log('[controlFullscreen.vue] hideControlBar 被调用')
  // 锁定态绝不允许隐藏：锁定时屏幕上只剩一个解锁按钮，一旦连它一起隐藏，
  // 而 .touch 层又因为锁定不响应单击，用户就再也解不开了（致命）。
  // 正常情况下 resetHideTimer 在锁定态已经不挂定时器，这里是第二道保险。
  if (locked()) return
  showControl.value = false
  showDrawer.value = false // 隐藏控制栏时也隐藏 drawer
  showSpeedDrawer.value = false // 倍速抽屉同样收起
  clearHideTimer()
}

// 重置自动隐藏定时器
const resetHideTimer = () => {
  // console.log('[controlFullscreen.vue] resetHideTimer 被调用, pointerType:', pointerType.value)
  clearHideTimer()

  // 锁定态停掉自动隐藏计时器：锁定时屏幕只剩一个解锁按钮，
  // 如果 5 秒后连它一起隐藏，用户就永远解不开了（致命）。
  if (locked()) {
    return
  }

  // 抽屉打开期间不启动自动隐藏（鼠标移动会反复调用本函数，必须在这里拦住）
  if (showDrawer.value || showSpeedDrawer.value) {
    return
  }

  // 如果视频还没有开始播放过，不设置自动隐藏
  if (!props.metadataLoaded) {
    // console.log('[controlFullscreen.vue] 视频未播放，不自动隐藏')
    return
  }

  // 播放完成后常显控件，不自动隐藏
  if (props.videoEnded) {
    return
  }

  hideTimer = window.setTimeout(() => {
    // 鼠标和触摸设备都自动隐藏
    // console.log('[controlFullscreen.vue] 5秒后自动隐藏控制栏')
    hideControlBar()
  }, 5000)
}

// 清除自动隐藏定时器
const clearHideTimer = () => {
  if (hideTimer !== null) {
    clearTimeout(hideTimer)
    hideTimer = null
  }
}

// 内部状态
const currentSystemTime = ref<string>('')
type NetworkType = 'wifi' | 'cellular' | 'ethernet' | 'other' | 'none' | 'unknown' | 'loading'
const networkState = ref<NetworkType>('loading')
const batteryLevel = ref<number | 'none'>('none')
const isCharging = ref(false)

// 格式化当前系统时间
const formatCurrentTime = (): string => {
  const now = new Date()
  const hours = now.getHours().toString().padStart(2, '0')
  const minutes = now.getMinutes().toString().padStart(2, '0')
  return `${hours}:${minutes}`
}

// 更新系统时间
const updateSystemTime = () => {
  currentSystemTime.value = formatCurrentTime()
}

let timeInterval: number | undefined

// 获取网络信息
const fetchNetworkInfo = async () => {
  const timeoutMs = 5000
  const timeoutPromise = new Promise<never>((_, reject) => {
    setTimeout(() => reject(new Error('获取网络信息超时')), timeoutMs)
  })

  try {
    const msg = await Promise.race([getNetworkInfo(), timeoutPromise])
    networkState.value = msg.networkType
  } catch (error) {
    console.error('获取网络信息失败:', error)
    networkState.value = 'unknown'
  }
}

// 获取设备电量
const fetchBatteryInfo = async () => {
  const timeoutMs = 5000
  const timeoutPromise = new Promise<never>((_, reject) => {
    setTimeout(() => reject(new Error('获取设备电量信息超时')), timeoutMs)
  })
  try {
    const msg = await Promise.race([getBatteryInfo(), timeoutPromise])
    batteryLevel.value = msg.level
    isCharging.value = msg.isCharging
  } catch (error) {
    console.error('获取设备电量信息失败:', error)
    batteryLevel.value = 'none'
  }
}

// 退出全屏
const handleExitFullscreen = async () => {
  // console.log('[controlFullscreen.vue] handleExitFullscreen 被调用')
  try {
    if (document.fullscreenElement) {
      await document.exitFullscreen()
      exitImmersive()
      lockPortraitOnMobile()
    }
  } catch (err) {
    console.error('退出全屏失败:', err)
  }
  emit('exit')
  resetHideTimer()
}

// 初始化 Hammer.js
const initHammer = () => {
  const middleElement = document.querySelector('.control-fullscreen .middle')
  const touchElement = document.querySelector('.touch')

  if (!middleElement || !touchElement) return

  // 为 .middle 创建 Hammer 实例
  hammerMiddle = new Hammer(middleElement as HTMLElement)
  setupHammerGestures(hammerMiddle)

  // 为 .touch 创建 Hammer 实例
  hammerTouch = new Hammer(touchElement as HTMLElement)
  setupHammerGestures(hammerTouch)
}

// 销毁 Hammer 实例
const destroyHammer = () => {
  if (hammerMiddle) {
    hammerMiddle.destroy()
    hammerMiddle = null
  }
  if (hammerTouch) {
    hammerTouch.destroy()
    hammerTouch = null
  }
}

// 配置 Hammer 手势
const setupHammerGestures = (mc: InstanceType<typeof Hammer>) => {
  // 启用所有需要的手势
  mc.get('pan').set({ direction: Hammer.DIRECTION_ALL })
  mc.get('tap').set({ taps: 2, posThreshold: 150 }) // 双击，位置容差约 1cm²（~150px @300DPI），避免手指晃动导致识别失败

  // 记录起始位置和状态
  let startX = 0
  let startY = 0
  let startProgress = 0
  let isPanning = false
  let panType: 'seek' | 'brightness' | 'volume' | null = null // 记录本次滑动的类型

  // 处理 pan 开始
  mc.on('panstart', (ev: HammerInput) => {
    // 锁定态：Hammer 会抢在父组件 handleGestureEvent 之前改动本地 UI 状态，必须在这里先短路
    if (locked()) return

    // Hammer 判定为滑动 → 立刻取消长按（否则长按 3× 会与亮度/音量/进度手势打架）
    cancelLongPress(true)

    // 只在触摸屏上响应，且元数据加载完成才能操作
    if (pointerType.value !== 'touch' || !props.metadataLoaded) return

    isPanning = true
    startX = ev.center.x
    startY = ev.center.y
    startProgress = localProgress.value

    // 默认先假设为左右滑动（进度调整）
    panType = 'seek'

    // console.log('[controlFullscreen.vue] panstart', { x: startX, y: startY, initialPanType: panType })
  })

  // 处理 pan 移动
  mc.on('panmove', (ev: HammerInput) => {
    // 锁定态：不更新 localProgress、不发 gesture
    if (locked()) return

    // 第一次定向移动就取消长按（panstart 已取消一次，这里兜底 Hammer 阈值前的位移）
    if (longPressTimer !== null || boostApplied) {
      cancelLongPress(true)
    }

    // 只在触摸屏上响应，且元数据加载完成才能操作
    if (pointerType.value !== 'touch' || !isPanning || !panType || !props.metadataLoaded) return

    const deltaX = ev.center.x - startX
    const deltaY = ev.center.y - startY
    const elementWidth = (ev.target as HTMLElement).offsetWidth
    const elementHeight = (ev.target as HTMLElement).offsetHeight

    // 在第一次有明显移动时，根据初始滑动方向确定最终的操作类型
    // 角度死区系数：K=1.73（≈30°），滑动方向与轴夹角 < 30° 才被确认
    // 避免垂直滑动中微小水平偏移被误判为 seek
    const DIRECTION_THRESHOLD = 1.73
    if (panType === 'seek' && (Math.abs(deltaX) > 5 || Math.abs(deltaY) > 5)) {
      // 根据初始的主要滑动方向确定类型，之后不再改变
      if (Math.abs(deltaX) > Math.abs(deltaY) * DIRECTION_THRESHOLD) {
        // 初始是左右滑动 → 进度调整
        panType = 'seek'
        // console.log('[controlFullscreen.vue] 确定为左右滑动 - 进度调整')
      } else if (Math.abs(deltaY) > Math.abs(deltaX) * DIRECTION_THRESHOLD) {
        // 初始是上下滑动 → 触控区域四等分，最左1/4亮度，最右1/4音量
        const sectionWidth = elementWidth / 4
        if (startX < sectionWidth) {
          // 最左边四分之一区域 → 亮度
          panType = 'brightness'
        } else if (startX > elementWidth - sectionWidth) {
          // 最右边四分之一区域 → 音量
          panType = 'volume'
        } else {
          // 中间区域（1/4 ~ 3/4）垂直滑动不触发操作
          panType = null
        }
        // console.log('[controlFullscreen.vue] 确定为上下滑动', { panType })
      }
      // 死区：两个条件都不满足，保持 panType = 'seek' 等待更多数据
    }

    // 根据确定的类型执行相应操作（之后无论怎么滑动都不会改变类型）
    if (panType === 'seek') {
      // 左右滑动 - 调整视频进度
      const deltaProgress = (deltaX / elementWidth) * 100
      let newProgress = startProgress + deltaProgress
      newProgress = Math.max(0, Math.min(100, newProgress))

      emit('gesture', { type: 'seek', value: newProgress, isEnd: false })
      localProgress.value = newProgress
    } else if (panType === 'brightness') {
      // 左边上下滑动 - 调整亮度
      const deltaPercent = -(deltaY / elementHeight) * 100
      emit('gesture', { type: 'brightness', value: deltaPercent, isEnd: false })
    } else if (panType === 'volume') {
      // 右边上下滑动 - 调整音量
      const deltaPercent = -(deltaY / elementHeight) * 100
      emit('gesture', { type: 'volume', value: deltaPercent, isEnd: false })
    }
  })

  // 处理 pan 结束
  mc.on('panend', () => {
    // 锁定态：只清理本地状态，不发 isEnd（父组件也会短路，这里不重复发更干净）
    if (locked()) {
      isPanning = false
      panType = null
      return
    }

    if (pointerType.value !== 'touch' || !props.metadataLoaded) return

    isPanning = false

    // 发送滑动结束信号
    if (panType) {
      emit('gesture', { type: panType, isEnd: true })
    }

    // 重置类型
    panType = null
  })

  // 处理双击
  mc.on('doubletap', (ev: HammerInput) => {
    // 锁定态：边缘双击快进/快退、中间双击暂停 全部不响应
    if (locked()) return

    // 只在触摸屏上响应，且元数据加载完成才能操作
    if (pointerType.value !== 'touch' || !props.metadataLoaded) return

    const elementWidth = (ev.target as HTMLElement).offsetWidth
    const tapX = ev.center.x

    // 定义边缘区域为屏幕两端各 3cm（CSS 单位：1cm = 96/2.54 px ≈ 37.8px，3cm ≈ 113.4px）。
    // 使用固定物理距离而非百分比，避免全面屏/超宽屏手机上左右判定区域过大。
    const edgeThreshold = (3 * 96) / 2.54
    const isLeftEdge = tapX < edgeThreshold
    const isRightEdge = tapX > (elementWidth - edgeThreshold)

    // 根据点击位置触发不同操作
    if (isLeftEdge) {
      // 左边边缘双击 - 快退10s
      // console.log('[controlFullscreen.vue] 左边边缘双击 - 快退')
      emit('gesture', { type: 'rewind' })
    } else if (isRightEdge) {
      // 右边边缘双击 - 快进10s
      // console.log('[controlFullscreen.vue] 右边边缘双击 - 快进')
      emit('gesture', { type: 'forward' })
    } else {
      // 中间区域双击 - 播放/暂停
      // console.log('[controlFullscreen.vue] 中间区域双击 - 播放/暂停')
      emit('togglePlay')
      resetHideTimer()
    }

    // 阻止后续 DOM click 触发新的单击定时器
    // Hammer 处理原始 touch 事件比 DOM click 快，
    // 必须将 clickCount 设为 >=2，否则后续 DOM click 会将它从 0 加回 1 重新启动定时器
    if (clickTimer) {
      clearTimeout(clickTimer)
      clickTimer = null
    }
    clickCount = 2
    // 延迟重置 clickCount，使后续单击恢复正常
    // 等待第 2 个 DOM click 过去（~300ms）后清除阻塞状态
    if (doubleTapResetTimer !== null) {
      clearTimeout(doubleTapResetTimer)
    }
    doubleTapResetTimer = window.setTimeout(() => {
      clickCount = 0
      doubleTapResetTimer = null
    }, 350)
  })
}

// 记录指针类型
const handlePointerDown = (event: PointerEvent) => {
  // 锁定态：不记录指针类型、不启动长按（startLongPress 内部也有一道守卫）
  if (locked()) return
  pointerType.value = event.pointerType as 'mouse' | 'touch' | 'pen'
  // 同时启动长按检测（鼠标/触摸/触控笔一视同仁）
  startLongPress(event)
  // console.log('[controlFullscreen.vue] pointerdown 事件, pointerType:', pointerType.value)
}

// 处理中间区域点击
const handleMiddleClick = () => {
  // console.log('[controlFullscreen.vue] handleMiddleClick 被调用, 当前 clickCount:', clickCount, 'pointerType:', pointerType.value)

  // 锁定态：单击双击全不响应，否则锁定时点一下画面也会暂停/退全屏
  if (locked()) return

  // 长按刚触发过：这一次 click 必须被吞掉，否则会误触发暂停/播放或切换控制栏
  if (longPressActive.value) {
    longPressActive.value = false
    clearLongPressClickReset()
    return
  }

  // 过滤硬件噪声导致的假双击：相邻 click 间隔 < 100ms 视为触点抖动，忽略
  // 人手最快双击间隔约 150ms，100ms 阈值足够安全
  const now = Date.now()
  if (now - lastClickTime < 100) {
    return
  }
  lastClickTime = now

  clickCount++

  if (clickCount === 1) {
    // console.log('[controlFullscreen.vue] 检测到第一次点击，设置250ms延迟')
    clickTimer = window.setTimeout(() => {
      // console.log('[controlFullscreen.vue] 250ms后执行单击逻辑')
      if (pointerType.value === 'mouse') {
        // 鼠标单击：暂停/播放
        // console.log('[controlFullscreen.vue] 鼠标单击 - 触发 togglePlay')
        emit('togglePlay')
      } else if (pointerType.value === 'touch') {
        // 触摸单击：切换控制栏显示
        // console.log('[controlFullscreen.vue] 触摸单击 - 切换控制栏, 当前状态:', showControl.value)
        if (showControl.value) {
          hideControlBar()
        } else {
          showControlBar()
        }
      }
      clickCount = 0
      clickTimer = null
    }, 250)
  } else if (clickCount === 2) {
    // 双击
    // console.log('[controlFullscreen.vue] 检测到双击')
    if (clickTimer) {
      clearTimeout(clickTimer)
      clickTimer = null
      // console.log('[controlFullscreen.vue] 清除单击定时器')
    }

    if (pointerType.value === 'mouse') {
      // 鼠标双击：退出全屏
      // console.log('[controlFullscreen.vue] 鼠标双击 - 退出全屏')
      handleExitFullscreen()
    } else if (pointerType.value === 'touch') {
      // 触摸双击：由 Hammer.js 的 doubletap 全权处理，此处不再重复触发
      // 仅需确认单击定时器已被清除（防止单击逻辑执行）
    }

    clickCount = 0
  }
}

// 鼠标移动时显示控制栏
const handleMouseMove = () => {
  if (pointerType.value === 'mouse') {
    // console.log('[controlFullscreen.vue] 鼠标移动 - 显示控制栏')
    showControlBar()
  }
}

// 切换播放/暂停
const handleTogglePlay = () => {
  // console.log('[controlFullscreen.vue] handleTogglePlay 被调用')
  emit('togglePlay')
  resetHideTimer()
}

// 进度条变化 - 直接更新本地值并触发事件
const handleProgressChange = (value: number) => {
  // console.log('[controlFullscreen.vue] 进度条变化:', value)
  localProgress.value = value
  emit('progressChange', value)
  resetHideTimer()
}

// 处理进度条拖动结束
const handleProgressChangeEnd = () => {
  // console.log('[controlFullscreen.vue] 进度条拖动结束')
  emit('progressChangeEnd')
}

// 刷新服务器列表
const handleRefreshServer = () => {
  // console.log('[controlFullscreen.vue] 刷新服务器列表')
  emit('refreshServer')
}

// 点赞操作进行中状态
const isLiking = ref(false)

// 点赞/取消点赞
const clickLike = () => {
  // 如果正在执行点赞操作或没有视频ID，直接返回
  if (isLiking.value || !props.vid) return

  isLiking.value = true

  if (props.isLike) {
    // 取消点赞
    emit('like', false)
    unlikeVideo(props.vid, aiStore.value).then((res) => {
      if (res.ok && res.status === 204) {
        showShortToast(t('common.unliked'))
      } else {
        showShortToast(t('common.unlikeFailed'))
        emit('like', true)
      }
    }).catch((error) => {
      console.error('取消点赞请求失败:', error)
      showShortToast(t('common.unlikeFailed'))
      emit('like', true)
    }).finally(() => {
      isLiking.value = false
    })
  } else {
    // 点赞
    emit('like', true)
    likeVideo(props.vid, aiStore.value).then((res) => {
      if (res.ok && res.status === 201) {
        showShortToast(t('common.liked'))
      } else {
        showShortToast(t('common.likeFailed'))
        emit('like', false)
      }
    }).catch((error) => {
      console.error('点赞请求失败:', error)
      showShortToast(t('common.likeFailed'))
      emit('like', false)
    }).finally(() => {
      isLiking.value = false
    })
  }
}

// 格式化清晰度文本
const definitionTextFormat = (text: string): string => {
  // 如果输入是数字，返回值后面加个P
  if (!isNaN(Number(text))) {
    return `${text}P`;
  }
  // 如果输入是Source，返回原画
  if (text === 'Source') {
    return '原画';
  }
  // 其他情况返回原文本
  return text;
}

// 过滤并排序视频文件列表
const sortedVideoFiles = computed(() => {
  if (!props.videoFiles) return [];

  // 先过滤掉 preview
  const filtered = props.videoFiles.filter(file => file.name.toLowerCase() !== 'preview');

  // 排序函数
  return filtered.sort((a, b) => {
    // Source(原画)排最后
    if (a.name === 'Source' && b.name !== 'Source') return 1;
    if (a.name !== 'Source' && b.name === 'Source') return -1;

    // 都是数字类型,按数值大小排序
    const aNum = Number(a.name);
    const bNum = Number(b.name);
    if (!isNaN(aNum) && !isNaN(bNum)) {
      return aNum - bNum;
    }

    // 其他情况保持原顺序
    return 0;
  });
});

// 获取排序后文件在原数组中的索引
const getOriginalIndex = (file: { id: string }) => {
  if (!props.videoFiles) return -1;
  return props.videoFiles.findIndex(f => f.id === file.id);
};

// 切换清晰度
const selectDefinition = (index: number) => {
  // 如果选择的清晰度与当前相同,则不执行切换
  if (index === props.currentDefinitionIndex) {
    showDrawer.value = false;
    return;
  }

  // 触发事件通知父组件
  emit('definitionChange', index);
  showDrawer.value = false;
}

// 切换 drawer 显示状态
const toggleDrawer = () => {
  // 锁定态不允许打开清晰度抽屉
  if (locked()) return
  showDrawer.value = !showDrawer.value
  // 如果打开了 drawer，清除自动隐藏定时器，防止控制栏自动隐藏
  if (showDrawer.value) {
    // 与倍速抽屉互斥
    showSpeedDrawer.value = false
    clearHideTimer()
  } else {
    // 如果关闭了 drawer，重新启动自动隐藏定时器
    resetHideTimer()
  }
}

// 请求父组件切换锁定状态（锁定态下这是唯一可点的按钮）
const handleToggleLock = () => {
  emit('toggleLock')
}

// 请求父组件切到下一档画面比例
const handleCycleScaleMode = () => {
  if (locked()) return
  emit('cycleScaleMode')
  resetHideTimer()
}

onMounted(() => {
  // console.log('[controlFullscreen.vue] 组件已挂载')
  fetchNetworkInfo()
  fetchBatteryInfo()
  updateSystemTime()
  timeInterval = setInterval(updateSystemTime, 1000)
  // 启动自动隐藏定时器
  resetHideTimer()
  // 初始化 Hammer.js
  initHammer()
})

onUnmounted(() => {
  // console.log('[controlFullscreen.vue] 组件即将卸载')
  clearInterval(timeInterval)
  clearHideTimer()
  if (clickTimer !== null) {
    clearTimeout(clickTimer)
    clickTimer = null
  }
  if (doubleTapResetTimer !== null) {
    clearTimeout(doubleTapResetTimer)
    doubleTapResetTimer = null
  }
  // 长按相关定时器与 window 监听必须一并清理，否则实例销毁后仍会回调
  clearLongPressTimer()
  clearLongPressClickReset()
  window.removeEventListener('pointermove', handleLongPressMove)
  window.removeEventListener('pointerup', handleLongPressEnd)
  window.removeEventListener('pointercancel', handleLongPressEnd)
  // 销毁 Hammer 实例
  destroyHammer()
})
</script>

<template>
  <!-- 锁定态整个控制层隐藏（v-show 保留 DOM，initHammer 依赖的 .middle 仍可 querySelector 到），
       屏幕上只留 .lock-overlay 里的解锁按钮 -->
  <div class="control-fullscreen" v-show="showControl && !controlsLocked" @mousemove="handleMouseMove">
    <!-- 顶部栏 -->
    <div class="top">
      <div>
        <span class="btn" @click="handleExitFullscreen">
          <font-awesome-icon icon="fa-solid fa-angle-left" />
        </span>
      </div>
      <div class="title">
        <div class="title-text">
          {{ title || '未知标题' }}
        </div>
      </div>
      <div class="status">
        <span v-if="networkState === 'wifi'">
          <font-awesome-icon icon="fa-solid fa-wifi" />
          WiFi
        </span>
        <span v-else-if="networkState === 'cellular'">
          <font-awesome-icon icon="fa-solid fa-signal" />
          移动数据
        </span>
        <span v-else-if="networkState === 'ethernet'">
          <font-awesome-icon icon="fa-solid fa-ethernet" />
          有线连接
        </span>
        <span v-else-if="networkState === 'other'">
          <font-awesome-icon icon="fa-solid fa-network-wired" />
          其他
        </span>
        <span v-else-if="networkState === 'none'">
          <font-awesome-icon icon="fa-solid fa-wifi" />
          <span style="position: relative;left: -1.25rem;width: 0;display: inline-block;">
            <font-awesome-icon icon="fa-solid fa-slash" />
          </span>
          无网络
        </span>
        <span v-else-if="networkState === 'unknown'">
          <font-awesome-icon icon="fa-solid fa-network-wired" />
          未知网络
        </span>
        <span v-if="batteryLevel != 'none'">
          <font-awesome-icon v-if="batteryLevel >= 100" icon="fa-solid fa-battery-full"
            :style="{ color: isCharging ? '#00E676' : 'auto' }" />
          <font-awesome-icon v-else-if="batteryLevel >= 60 && batteryLevel < 100"
            icon="fa-solid fa-battery-three-quarters" :style="{ color: isCharging ? '#00E676' : 'auto' }" />
          <font-awesome-icon v-else-if="batteryLevel >= 40 && batteryLevel < 60" icon="fa-solid fa-battery-half"
            :style="{ color: isCharging ? '#00E676' : 'auto' }" />
          <font-awesome-icon v-else-if="batteryLevel >= 20 && batteryLevel < 40" icon="fa-solid fa-battery-quarter"
            :style="{ color: isCharging ? '#00E676' : 'auto' }" />
          <font-awesome-icon v-else-if="batteryLevel < 20" icon="fa-solid fa-battery-empty"
            :style="{ color: isCharging ? '#00E676' : '#FF3D00' }" />
          <span v-if="isCharging"
            style="position: relative;left: -1.1rem;top:-0.1rem;width: 0;display: inline-block;color:#FFFF00;font-size: 0.8rem;">
            <font-awesome-icon icon="fa-solid fa-bolt" />
          </span>
        </span>
        <span>{{ currentSystemTime }}</span>
      </div>
      <div>
        <span class="btn" :class="{ liked: props.isLike }" @click="clickLike">
          <font-awesome-icon v-if="props.isLike" icon="fa-solid fa-heart" />
          <font-awesome-icon v-else icon="fa-regular fa-heart" />
        </span>
        <span class="btn">
          <font-awesome-icon icon="fa-regular fa-camera" />
        </span>
        <span class="btn" @click="downloadVideo">
          <font-awesome-icon icon="fa-solid fa-download" />
        </span>
        <!-- 画面比例（contain → cover → fill 循环），文案走 player.scaleContain/Cover/Fill -->
        <span
          class="btn scale-btn"
          :title="t('player.scaleMode')"
          :aria-label="t('player.scaleMode')"
          @click="handleCycleScaleMode"
          >{{ scaleLabel }}</span
        >
        <!-- 控制栏锁定入口：躺床上看视频时防止手指乱碰跳进度 -->
        <span
          class="btn"
          :title="t('player.lockControls')"
          :aria-label="t('player.lockControls')"
          @click="handleToggleLock"
        >
          <font-awesome-icon icon="fa-solid fa-lock" />
        </span>
        <span class="btn">
          <font-awesome-icon icon="fa-solid fa-ellipsis-vertical" />
        </span>
      </div>
    </div>

    <!-- 重新播放按钮（播放完成时显示，在控制栏内部） -->
    <div v-if="videoEnded" class="replay-button" @click="emit('replay')">
      <font-awesome-icon icon="fa-solid fa-rotate-right" />
      <span>{{ t('player.replay') }}</span>
    </div>
    <!-- 中间区域 -->
    <div class="middle" :class="{ 'middle-disabled': videoEnded }" @pointerdown="handlePointerDown"
      @pointerleave="handleLongPressLeave" @click="handleMiddleClick"></div>

    <!-- 进度条 -->
    <div class="progress">
      <customRange v-model="localProgress" :buffered="buffered" :min="0" :max="100"
        @update:modelValue="handleProgressChange" @change="handleProgressChangeEnd" />
    </div>

    <!-- 底部控制栏 -->
    <div class="bottom">
      <div>
        <span class="btn" @click="handleTogglePlay">
          <font-awesome-icon v-if="isPlaying" icon="fa-solid fa-pause" />
          <font-awesome-icon v-else icon="fa-solid fa-play" />
        </span>
      </div>
      <div class="time">
        {{ currentTime }}/{{ totalTime }}
      </div>
      <div class="space"></div>
      <div class="text-btn">
        <span @click="!props.isRefreshingServer && handleRefreshServer()"
              :class="{ 'text-btn-disabled': props.isRefreshingServer }">
          <template v-if="props.isRefreshingServer">
            <v-progress-circular :size="16" :width="2" color="inherit" indeterminate />
          </template>
          <template v-else>
            <font-awesome-icon icon="fa-solid fa-server" />{{ server || 'hiwara' }}
          </template>
        </span>
        <span @click="toggleDrawer">
          <font-awesome-icon icon="fa-solid fa-film" />{{ definitionTextFormat(videoFiles?.[currentDefinitionIndex ||
            0]?.name || '1080P') }}
        </span>
        <!-- 倍速入口：纯数字文案，始终显示 -->
        <span @click="toggleSpeedDrawer" :class="{ 'text-btn-active': showSpeedDrawer }">
          {{ formatRate(currentRate) }}
        </span>
      </div>
      <div>
        <span class="btn" @click="handleExitFullscreen">
          <font-awesome-icon icon="fa-solid fa-compress" />
        </span>
      </div>
    </div>

    <!-- 右侧Drawer -->
    <div class="drawer" :class="{ 'drawer-open': showDrawer }">
      <div class="drawer-header">
        <span class="drawer-title">{{ t('player.selectDefinition') }}</span>
        <span class="btn" @click="toggleDrawer">
          <font-awesome-icon icon="fa-solid fa-xmark" />
        </span>
      </div>
      <v-divider></v-divider>
      <div class="drawer-content">
        <div v-for="file in sortedVideoFiles" :key="file.id" class="definition-item"
          :class="{ active: getOriginalIndex(file) === currentDefinitionIndex }"
          @click="selectDefinition(getOriginalIndex(file))">
          <font-awesome-icon icon="fa-solid fa-film" />
          <span class="definition-text">{{ definitionTextFormat(file.name) }}</span>
          <font-awesome-icon v-if="getOriginalIndex(file) === currentDefinitionIndex" icon="fa-solid fa-check"
            class="check-icon" />
        </div>
      </div>
    </div>

    <!-- 右侧倍速 Drawer（照清晰度抽屉的模式复制，独立状态） -->
    <div class="drawer speed-drawer" :class="{ 'drawer-open': showSpeedDrawer }">
      <div class="drawer-header">
        <!-- 标题直接用当前速率（纯数字 + ×），不引入新文案 -->
        <span class="drawer-title">{{ formatRate(currentRate) }}</span>
        <span class="btn" @click="toggleSpeedDrawer">
          <font-awesome-icon icon="fa-solid fa-xmark" />
        </span>
      </div>
      <v-divider></v-divider>
      <div class="drawer-content">
        <div v-for="rate in RATE_OPTIONS" :key="rate" class="definition-item"
          :class="{ active: isCurrentRate(rate) }" @click="selectSpeed(rate)">
          <span class="definition-text">{{ formatRate(rate) }}</span>
          <font-awesome-icon v-if="isCurrentRate(rate)" icon="fa-solid fa-check" class="check-icon" />
        </div>
      </div>
    </div>
  </div>
  <div class="touch" v-show="!showControl && !controlsLocked" @pointerdown="handlePointerDown"
    @pointerleave="handleLongPressLeave" @click="handleMiddleClick" @mousemove="handleMouseMove"></div>
  <!-- 锁定态唯一可见的交互元素：解锁按钮。
       刻意放在 .control-fullscreen 之外、用独立的 z-index —— 它不能受 showControl 控制，
       否则一旦控制栏隐藏，解锁按钮跟着消失，用户就再也解不开了。 -->
  <!-- 只有按钮本身可点：整层不绑 click —— 躺床上乱碰手指也不该顺手把锁解开 -->
  <div class="lock-overlay" v-show="controlsLocked">
    <span
      class="lock-btn"
      :title="t('player.unlockControls')"
      :aria-label="t('player.unlockControls')"
      @click="handleToggleLock"
    >
      <font-awesome-icon icon="fa-solid fa-lock-open" />
    </span>
  </div>
</template>

<style lang="scss" scoped>
.control-fullscreen {
  user-select: none;
  height: 100%;
  width: 100%;
  position: absolute;
  top: 0;
  left: 0;
  z-index: 20;
  display: flex;
  flex-direction: column;
  color: #fff;
  background: linear-gradient(to bottom, rgba(0, 0, 0, 0.4), transparent 20%, transparent 80%, rgba(0, 0, 0, 0.4));

  .top {
    position: relative;
    z-index: 5;
    display: flex;
    padding: 16px 16px 0 16px;

    .title {
      font-size: 1.1rem;
      flex: 1;
      display: flex;
      align-items: center;
      justify-content: start;
      overflow: hidden;
      min-width: 0;

      .title-text {
        width: 100%;
        overflow: hidden;
        text-overflow: ellipsis;
        white-space: nowrap;
      }
    }

    .status {
      display: grid;
      grid-auto-flow: column;
      gap: 6px;
      padding: 0 4px;
      align-items: center;
      font-size: 1rem;
    }
  }

  .middle {
    flex: 1;
    cursor: pointer;
    touch-action: none; // 阻止默认触摸行为，让 Hammer.js 接管

    &.middle-disabled {
      pointer-events: none;
    }
  }

  .progress {
    padding: 0 16px;
  }

  .bottom {
    position: relative;
    z-index: 5;
    display: flex;
    padding: 0 16px 16px 16px;

    .time {
      display: flex;
      align-items: center;
      justify-content: start;
      padding-left: 4px;
      width: 100px;
    }

    .space {
      flex: 1;
    }

    .text-btn {
      display: flex;
      align-items: center;
      justify-content: center;

      span {
        display: inline-flex;
        align-items: center;
        gap: 4px;
        padding: 0 4px;
        cursor: pointer;
        user-select: none;
      }

      .text-btn-disabled {
        opacity: 0.5;
        pointer-events: none;
        min-width: 60px;
        justify-content: center;
      }

      // 倍速入口用纯数字文案，不需要图标；打开抽屉时高亮
      .text-btn-active {
        color: #00796B;
        font-weight: 600;
      }
    }
  }

  .btn {
    display: inline-flex;
    margin: 4px;
    width: 40px;
    height: 40px;
    justify-content: center;
    align-items: center;
    font-size: 1.4rem;
    cursor: pointer;
    user-select: none;

    &.liked {
      color: #FF1744;
    }

    // 画面比例按钮：显示当前档位文字（contain / cover / fill），宽度自适应
    &.scale-btn {
      width: auto;
      min-width: 44px;
      padding: 0 8px;
      font-size: 0.75rem;
      font-weight: 600;
      letter-spacing: 0.5px;
      text-transform: uppercase;
      opacity: 0.85;
    }
  }

  .drawer {
    background-color: rgba(0, 0, 0, 0.4);
    position: absolute;
    top: 0px;
    right: -280px;
    height: 100%;
    width: 280px;
    transition: right 0.3s ease-in-out;
    z-index: 30;
    display: flex;
    flex-direction: column;
    backdrop-filter: blur(10px);

    &.drawer-open {
      right: 0;
    }

    .drawer-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      padding: 16px;

      .drawer-title {
        font-size: 1.1rem;
        font-weight: bold;
      }
    }

    .drawer-content {
      flex: 1;
      overflow-y: auto;
      padding: 8px 0;

      .definition-item {
        display: flex;
        align-items: center;
        padding: 12px 16px;
        cursor: pointer;
        user-select: none;
        gap: 12px;
        transition: background-color 0.2s;

        &:hover {
          background-color: rgba(255, 255, 255, 0.1);
        }

        &.active {
          background-color: rgba(0, 121, 107, 0.3);
        }

        .definition-text {
          flex: 1;
        }

        .check-icon {
          color: #00796B;
        }
      }
    }
  }

  // 倍速抽屉直接复用清晰度抽屉的结构与样式，只补一个更窄的宽度
  .speed-drawer {
    width: 200px;
    right: -200px;

    &.drawer-open {
      right: 0;
    }
  }
}

.replay-button {
  position: absolute;
  top: 50%;
  left: 50%;
  transform: translate(-50%, -50%);
  display: flex;
  flex-direction: row;
  align-items: center;
  justify-content: center;
  gap: 8px;
  color: #fff;
  cursor: pointer;
  user-select: none;
  z-index: 3;
  background: none;
  border: none;
  padding: 12px 16px;
}

.replay-button svg {
  font-size: 1.4rem;
}

.replay-button span {
  font-size: 0.9rem;
}

.touch {
  height: 100%;
  width: 100%;
  position: absolute;
  top: 0;
  left: 0;
  z-index: 25;
  cursor: pointer;
  touch-action: none; // 阻止默认触摸行为，让 Hammer.js 接管
}

// 锁定态的独占交互层：铺满整个播放器，物理上吃掉所有触摸/点击（下层控制栏完全收不到事件），
// 屏幕正中只留一个解锁按钮。放在 .control-fullscreen 之外、z-index 高于控制栏（40 > .touch 的 25），
// 这样即使 showControl 被外部置为 false，解锁按钮也依然在。
.lock-overlay {
  position: absolute;
  top: 0;
  left: 0;
  width: 100%;
  height: 100%;
  z-index: 40;
  display: flex;
  align-items: center;
  justify-content: center;
  touch-action: none; // 锁定态没必要响应任何默认手势

  // 只有这一个按钮可点：整层不绑 click，躺床上乱碰也不该顺手把锁解开
  .lock-btn {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    width: 64px;
    height: 64px;
    border-radius: 50%;
    font-size: 1.6rem;
    color: #fff;
    background: rgba(20, 20, 20, 0.55);
    backdrop-filter: blur(6px);
    user-select: none;
    cursor: pointer;
  }
}
</style>