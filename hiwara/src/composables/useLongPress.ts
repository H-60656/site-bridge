import { ref, onUnmounted } from 'vue'

/**
 * 长按手势（触屏 & 鼠标通用）。
 *
 * 用法：
 *   const longPress = useLongPress<CacheItem>((item) => enterSelect(item.id))
 *   // 模板里
 *   <div v-bind="longPress.handlers(item)" @click="onClick(item)">
 *
 * 为什么不用 @long-press：vuetify 的 v-list-item 没有这个事件，而且我们需要
 * 「长按之后把随之而来的 click 吞掉」，避免顺带触发播放。
 */
export interface LongPressOptions {
  /** 判定为长按的时长（毫秒） */
  delay?: number
  /** 手指/鼠标移动超过这个像素就当成滚动，取消计时 */
  moveThreshold?: number
}

export interface LongPressHandlers {
  onPointerdown: (event: PointerEvent) => void
  onPointermove: (event: PointerEvent) => void
  onPointerup: (event: PointerEvent) => void
  onPointercancel: (event: PointerEvent) => void
  onPointerleave: (event: PointerEvent) => void
}

export function useLongPress<T>(
  onLongPress: (payload: T) => void,
  options: LongPressOptions = {}
) {
  const delay = options.delay ?? 500
  const moveThreshold = options.moveThreshold ?? 10

  // 长按触发后置 true，下一次 click 处理函数开头调用 consumeClickSuppression() 消费掉
  const suppressClick = ref(false)

  let timer: ReturnType<typeof setTimeout> | null = null
  let startX = 0
  let startY = 0
  let activePointerId: number | null = null

  function clearTimer() {
    if (timer !== null) {
      clearTimeout(timer)
      timer = null
    }
    activePointerId = null
  }

  /** click 处理函数开头调用：返回 true 表示这次 click 是长按带来的，应当忽略 */
  function consumeClickSuppression(): boolean {
    if (!suppressClick.value) return false
    suppressClick.value = false
    return true
  }

  /**
   * 放弃当前这一轮手势：清掉待触发的计时器，并把紧接着的那次 click 标记为吞掉。
   *
   * 用在 contextmenu 上：Android 触摸长按除了我们的计时器，还会额外抛一次
   * contextmenu —— 两条路都想改选择模式，会互相打架（一个进一个退）。
   * 所以 contextmenu 先叫停计时器，同时维持「下个 click 别播放」。
   */
  function cancel() {
    clearTimer()
    suppressClick.value = true
  }

  function handlers(payload: T): LongPressHandlers {
    return {
      onPointerdown(event: PointerEvent) {
        // 只响应主键/触摸，右键交给 contextmenu
        if (event.button !== 0) return
        clearTimer()
        // 上一次长按如果没有跟来 click（比如手指移出了元素），残留的标记会
        // 吞掉这一次正常点击 —— 新的按下必然意味着新的一轮手势，先清掉。
        suppressClick.value = false
        startX = event.clientX
        startY = event.clientY
        activePointerId = event.pointerId
        timer = setTimeout(() => {
          timer = null
          suppressClick.value = true
          onLongPress(payload)
        }, delay)
      },
      onPointermove(event: PointerEvent) {
        if (activePointerId === null || event.pointerId !== activePointerId) return
        if (
          Math.abs(event.clientX - startX) > moveThreshold ||
          Math.abs(event.clientY - startY) > moveThreshold
        ) {
          // 手指在滚动，这不是长按
          clearTimer()
        }
      },
      onPointerup() {
        clearTimer()
      },
      onPointercancel() {
        clearTimer()
      },
      onPointerleave() {
        clearTimer()
      },
    }
  }

  onUnmounted(clearTimer)

  return { suppressClick, consumeClickSuppression, cancel, handlers }
}
