<script setup lang="ts">
import { ref, computed, watch, onMounted, onUnmounted } from 'vue'
import { useI18n } from 'vue-i18n'
import Hammer from 'hammerjs'
import customRange from './customRange.vue'

// Props - 接收父组件传递的数据
const props = defineProps<{
  isPlaying: boolean
  progress: number
  buffered: number
  currentTime: string
  totalTime: string
  metadataLoaded?: boolean // 是否已经播放过
  videoEnded?: boolean // 视频是否播放完成
  playbackRate?: number // 父组件持有的当前倍速（默认 1）
  controlsLocked?: boolean // 控制栏是否被锁定（锁定后所有手势/点击失效，只留解锁按钮）
  scaleMode?: 'contain' | 'cover' | 'fill' // 父组件持有的当前画面比例档位
}>()

// Emits - 向父组件事件
const emit = defineEmits<{
  (e: 'togglePlay'): void
  (e: 'progressChange', value: number): void
  (e: 'progressChangeEnd'): void
  (e: 'enterFullscreen'): void
  (e: 'goBack'): void
  (e: 'goHome'): void
  (e: 'gesture', event: { type: string; value?: number; isEnd?: boolean }): void
  (e: 'replay'): void
  (e: 'speedChange', rate: number): void // 倍速变化（3 表示长按临时加速）
  (e: 'toggleLock'): void // 请求父组件切换控制栏锁定状态
  (e: 'cycleScaleMode'): void // 请求父组件切到下一档画面比例
}>()

// 锁定状态：父组件是唯一持有者，这里只读 props
const locked = () => props.controlsLocked === true

const { t } = useI18n()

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

// ===== 倍速播放：弹出式速率条 =====
// 可选档位（纯数字文案，不需要 i18n）
const RATE_OPTIONS = [0.5, 0.75, 1, 1.25, 1.5, 2]
const showSpeedBar = ref(false)

const currentRate = computed(() => props.playbackRate ?? 1)

const formatRate = (rate: number) => `${rate}×`

const isCurrentRate = (rate: number) => Math.abs(currentRate.value - rate) < 0.001

// 打开/关闭速率条
const toggleSpeedBar = () => {
  // 锁定态不允许打开倍速条
  if (locked()) return
  showSpeedBar.value = !showSpeedBar.value
  if (showSpeedBar.value) {
    // 打开时暂停自动隐藏倒计时，否则用户还没选完控制栏就消失了
    clearHideTimer()
  } else {
    resetHideTimer()
  }
}

// 关闭速率条（背景点击/选完档位），恢复自动隐藏
const closeSpeedBar = () => {
  if (!showSpeedBar.value) return
  showSpeedBar.value = false
  resetHideTimer()
}

// 选择档位：通知父组件并收起速率条
const selectSpeed = (rate: number) => {
  emit('speedChange', rate)
  closeSpeedBar()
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
  // 锁定态不响应长按加速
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

// 控制栏显示状态
const showControl = ref(true)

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
  // console.log('[control.vue] showControlBar 被调用')
  showControl.value = true
  resetHideTimer()
}

// 隐藏控制栏
const hideControlBar = () => {
  // console.log('[control.vue] hideControlBar 被调用')
  // 锁定态绝不允许隐藏：锁定时屏幕上只剩一个解锁按钮，一旦连它一起隐藏，
  // 而 .touch 层又因为锁定不响应单击，用户就再也解不开了（致命）。
  // 正常情况下 resetHideTimer 在锁定态已经不再挂定时器，这里是第二道保险。
  if (locked()) return
  showControl.value = false
  // 倍速条跟随控制栏一起收起，避免控制栏重新出现时它还是打开状态
  showSpeedBar.value = false
  clearHideTimer()
}

// 重置自动隐藏定时器
const resetHideTimer = () => {
  // console.log('[control.vue] resetHideTimer 被调用, pointerType:', pointerType.value)
  clearHideTimer()

  // 锁定态停掉自动隐藏计时器：锁定时屏幕只剩一个解锁按钮，
  // 如果 5 秒后连它一起隐藏，用户就永远解不开了（致命）。
  if (locked()) {
    return
  }

  // 倍速条打开期间不启动自动隐藏（鼠标移动会反复调用本函数，必须在这里拦住）
  if (showSpeedBar.value) {
    return
  }

  // 如果视频还没有开始播放过，不设置自动隐藏
  if (!props.metadataLoaded) {
    // console.log('[control.vue] 视频未播放，不自动隐藏')
    return
  }

  // 播放完成后常显控件，不自动隐藏
  if (props.videoEnded) {
    return
  }

  hideTimer = window.setTimeout(() => {
    // 鼠标和触摸设备都自动隐藏
    // console.log('[control.vue] 5秒后自动隐藏控制栏')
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

// 监听 metadataLoaded 变化，如果从未播放变为已播放，则启动自动隐藏
watch(() => props.metadataLoaded, (newVal) => {
  if (newVal && showControl.value) {
    // 视频第一次播放后，如果控制栏正在显示，启动自动隐藏
    resetHideTimer()
  }
})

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
//        而 .touch 层又会因为锁定而不响应单击，用户被彻底锁死），关掉倍速条，停掉自动隐藏；
// 解锁 → 恢复正常自动隐藏。
watch(() => props.controlsLocked, (isLocked) => {
  if (isLocked) {
    showSpeedBar.value = false
    showControl.value = true
    clearHideTimer()
  } else {
    resetHideTimer()
  }
})

// 组件挂载时启动自动隐藏
onMounted(() => {
  resetHideTimer()
  initHammer()
})

// 组件卸载时清除定时器和 Hammer 实例
onUnmounted(() => {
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
  destroyHammer()
})

// 初始化 Hammer.js
const initHammer = () => {
  const middleElement = document.querySelector('.control .middle')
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

    // console.log('[control.vue] panstart', { x: startX, y: startY, initialPanType: panType })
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
        // console.log('[control.vue] 确定为左右滑动 - 进度调整')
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
        // console.log('[control.vue] 确定为上下滑动', { panType })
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

  // 处理双击（非全屏模式）
  // 已按需求取消左右边缘双击快进/快退10s，双击统一为播放/暂停
  mc.on('doubletap', () => {
    // 锁定态：双击不播放/暂停
    if (locked()) return

    // 只在触摸屏上响应，且元数据加载完成才能操作
    if (pointerType.value !== 'touch' || !props.metadataLoaded) return

    // 双击 - 播放/暂停
    emit('togglePlay')
    resetHideTimer()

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
  // console.log('[control.vue] pointerdown 事件, pointerType:', pointerType.value)
}

// 处理中间区域点击
const handleMiddleClick = () => {
  // 锁定态：单击不再切换控制栏/暂停，否则锁定时点一下画面也会动
  if (locked()) return

  // 长按刚触发过：这一次 click 必须被吞掉，否则会误触发暂停/播放或切换控制栏
  if (longPressActive.value) {
    longPressActive.value = false
    clearLongPressClickReset()
    return
  }

  // 视频元数据未加载完成时不处理点击
  if (!props.metadataLoaded)
    return

  // 过滤硬件噪声导致的假双击：相邻 click 间隔 < 100ms 视为触点抖动，忽略
  // 人手最快双击间隔约 150ms，100ms 阈值足够安全
  const now = Date.now()
  if (now - lastClickTime < 100) {
    return
  }
  lastClickTime = now

  clickCount++
  if (clickCount === 1) {
    // 单击
    clickTimer = window.setTimeout(() => {
      if (pointerType.value === 'mouse') {
        // 鼠标单击：暂停/播放
        emit('togglePlay')
      } else if (pointerType.value === 'touch') {
        // 触摸单击：切换控制栏显示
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
    if (clickTimer) {
      clearTimeout(clickTimer)
      clickTimer = null
    }

    if (pointerType.value === 'mouse') {
      // 鼠标双击：全屏
      emit('enterFullscreen')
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
    // console.log('[control.vue] 鼠标移动 - 显示控制栏')
    showControlBar()
  }
}

// 切换播放/暂停
const handleTogglePlay = () => {
  // console.log('[control.vue] handleTogglePlay 被调用')
  emit('togglePlay')
  resetHideTimer()
}

// 进度条变化 - 直接更新本地值并触发事件
const handleProgressChange = (value: number) => {
  // console.log('[control.vue] 进度条变化:', value)
  localProgress.value = value
  emit('progressChange', value)
  resetHideTimer()
}

// 处理进度条拖动结束
const handleProgressChangeEnd = () => {
  // console.log('[control.vue] 进度条拖动结束')
  emit('progressChangeEnd')
}

// 进入全屏
const handleEnterFullscreen = () => {
  // console.log('[control.vue] handleEnterFullscreen 被调用')
  if (locked()) return
  emit('enterFullscreen')
  resetHideTimer()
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
</script>

<template>
  <!-- 锁定态整个控制栏隐藏（v-show 保留 DOM，initHammer 依赖的 .middle 仍可 querySelector 到），
       屏幕上只留 .lock-overlay 里的解锁按钮 -->
  <div class="control" v-show="showControl && !controlsLocked" @mousemove="handleMouseMove">
    <!-- 顶部栏 -->
    <div class="top">
      <div>
        <span class="btn" @click="$emit('goBack')">
          <font-awesome-icon icon="fa-solid fa-angle-left" />
        </span>
        <span class="btn" @click="$emit('goHome')">
          <font-awesome-icon icon="fa-regular fa-house" />
        </span>
      </div>
      <div></div>
      <div>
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
        <!-- 功能未实现 -->
        <!-- <span class="btn">
          <font-awesome-icon icon="fa-solid fa-picture-in-picture" />
        </span>
        <span class="btn">
          <font-awesome-icon icon="fa-solid fa-tv" />
        </span>
        <span class="btn">
          <font-awesome-icon icon="fa-solid fa-ellipsis-vertical" />
        </span> -->
      </div>
    </div>
    <!-- 中间区域 -->
    <div class="middle" :class="{ 'middle-disabled': videoEnded }" @pointerdown="handlePointerDown"
      @pointerleave="handleLongPressLeave" @click="handleMiddleClick"></div>
    <!-- 重新播放按钮（播放完成时显示，在控制栏内部） -->
    <div v-if="videoEnded" class="replay-button" @click="emit('replay')">
      <font-awesome-icon icon="fa-solid fa-rotate-right" />
      <span>{{ t('player.replay') }}</span>
    </div>
    <!-- 底部控制栏 - 只有在视频已经播放过后才显示 -->
    <div class="bottom" v-if="metadataLoaded">
      <div>
        <span class="btn" @click="handleTogglePlay">
          <font-awesome-icon v-if="isPlaying" icon="fa-solid fa-pause" />
          <font-awesome-icon v-else icon="fa-solid fa-play" />
        </span>
      </div>
      <div class="progress">
        <customRange v-model="localProgress" :buffered="buffered" :min="0" :max="100"
          @update:modelValue="handleProgressChange" @change="handleProgressChangeEnd" />
      </div>
      <div class="time">
        {{ currentTime }}/{{ totalTime }}
      </div>
      <div>
        <span class="btn rate-btn" @click="toggleSpeedBar">
          {{ formatRate(currentRate) }}
        </span>
        <span class="btn" @click="handleEnterFullscreen">
          <font-awesome-icon icon="fa-solid fa-expand" />
        </span>
      </div>
    </div>
    <!-- 倍速选择条：自己管理显示/隐藏，不用 v-dialog（避免 Vuetify overlay 层级问题） -->
    <div v-if="showSpeedBar" class="speed-mask" @click="closeSpeedBar"></div>
    <div v-if="showSpeedBar" class="speed-bar">
      <span v-for="rate in RATE_OPTIONS" :key="rate" class="speed-item" :class="{ active: isCurrentRate(rate) }"
        @click.stop="selectSpeed(rate)">
        {{ formatRate(rate) }}
      </span>
    </div>
  </div>
  <div class="touch" v-show="!showControl && !controlsLocked" @pointerdown="handlePointerDown"
    @pointerleave="handleLongPressLeave" @click="handleMiddleClick" @mousemove="handleMouseMove"></div>
  <!-- 当控制栏隐藏时显示底部进度指示条 -->
  <div class="progress-indicator" v-show="!showControl && metadataLoaded && !controlsLocked">
    <div class="progress-indicator-bar" :style="{ width: localProgress + '%' }"></div>
  </div>
  <!-- 锁定态唯一可见的交互元素：解锁按钮。
       刻意放在 .control 之外、用独立的 z-index —— 它不能受 showControl 控制，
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
.control {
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

    >div:nth-child(2) {
      flex: 1;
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

  .bottom {
    position: relative;
    z-index: 5;
    display: flex;

    .progress {
      flex: 1;
      padding: 0 6px;
      display: flex;
      align-items: center;
      justify-content: center;
    }

    .time {
      display: flex;
      align-items: center;
      justify-content: center;
      font-size: 0.9rem;
      padding: 0 6px;
    }
  }

  .btn {
    display: inline-flex;
    margin: 4px;
    width: 40px;
    height: 40px;
    justify-content: center;
    align-items: center;
    font-size: 1.2rem;
    cursor: pointer;
    user-select: none;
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

// 倍速按钮：文字比图标宽，单独放宽（选择器需压过 .control .btn 的固定宽度）
.control .btn.rate-btn {
  width: auto;
  min-width: 44px;
  padding: 0 6px;
  font-size: 0.95rem;
  font-weight: 600;
  letter-spacing: 0.5px;
}

// 画面比例按钮：显示当前档位文字（contain / cover / fill），宽度自适应
.control .btn.scale-btn {
  width: auto;
  min-width: 44px;
  padding: 0 8px;
  font-size: 0.75rem;
  font-weight: 600;
  letter-spacing: 0.5px;
  text-transform: uppercase;
  opacity: 0.85;
}

// 锁定态的独占交互层：铺满整个播放器，物理上吃掉所有触摸/点击（下层控制栏完全收不到事件），
// 屏幕正中只留一个解锁按钮。放在 .control 之外、z-index 高于控制栏（40 > .control 的 20 与 .touch 的 25），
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

// 倍速选择条的透明遮罩：点空白处关闭
.speed-mask {
  position: absolute;
  top: 0;
  left: 0;
  width: 100%;
  height: 100%;
  z-index: 28;
  background: transparent;
}

// 横向速率选择条，浮在全屏按钮上方
.speed-bar {
  position: absolute;
  right: 8px;
  bottom: 56px;
  z-index: 29;
  display: flex;
  flex-direction: row;
  align-items: center;
  padding: 4px 6px;
  border-radius: 20px;
  background: rgba(20, 20, 20, 0.9);
  backdrop-filter: blur(10px);
  box-shadow: 0 2px 12px rgba(0, 0, 0, 0.5);

  .speed-item {
    padding: 4px 8px;
    font-size: 0.85rem;
    white-space: nowrap;
    border-radius: 12px;
    cursor: pointer;
    color: rgba(255, 255, 255, 0.8);
    user-select: none;

    &.active {
      color: #fff;
      background: rgba(0, 121, 107, 0.9);
      font-weight: 600;
    }
  }
}

// 控制栏隐藏时的底部进度指示条
.progress-indicator {
  position: absolute;
  bottom: 0;
  left: 0;
  width: 100%;
  height: 2px;
  z-index: 24;
  background: rgba(255, 255, 255, 0.15);
  pointer-events: none;

  .progress-indicator-bar {
    height: 100%;
    background: #00796B;
    transition: width 0.1s linear;
  }
}
</style>