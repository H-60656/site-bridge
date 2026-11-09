/**
 * 播放权的唯一 owner（模块级，所有播放器实例共享）。
 *
 * 播放页在过渡动画里可能短暂出现两个 <video>（旧页退场、新页入场），而
 * keep-alive 历史上还会把多个播放页实例长期留在后台。若放任每个 <video>
 * 各自 play()，就会出现「两个视频同时出声」。
 *
 * 这里把「当前谁在播放」收成进程内唯一一份状态：任何 <video> 触发 play 时
 * 先来抢占，抢占会暂停并标记上一个播放者，保证同一时刻最多一个视频出声，
 * 也让「屏幕常亮」这类全局副作用有单一归属（旧实例不再误关新实例的常亮）。
 *
 * 必须是模块级状态：放在 <script setup> 里会变成每个实例各持一份，反而失去
 * 唯一 owner 的意义。
 */
let current: HTMLVideoElement | null = null
const superseded = new WeakSet<HTMLVideoElement>()

/** 抢占播放权：登记新播放者，暂停并标记上一个播放者。 */
export function claimPlayback(el: HTMLVideoElement): void {
  const previous = current
  // 先把播放权交给新实例，再停旧的；这样旧实例随后触发的 pause 回调里
  // isActivePlayback(old) 已是 false，不会去关掉新实例刚申请的常亮。
  current = el
  // 抢占成功即不再被「取代」：只有后来再次走到 play 事件（且未被取代）才能
  // 重新登记。自动兜底（autoPlayVideo / loadeddata）会先在 isSuperseded 处返回，
  // 不会把已被取代的旧实例又点着。
  superseded.delete(el)
  if (previous && previous !== el) {
    superseded.add(previous)
    previous.pause()
  }
}

/**
 * 撤销登记。仅当 el 仍是当前播放者时清空并返回 true；被后来者抢占的旧实例
 * 返回 false 且不动 current（新实例的播放权要保留）。
 */
export function releasePlayback(el: HTMLVideoElement): boolean {
  if (current === el) {
    current = null
    return true
  }
  return false
}

/** el 是否是当前播放者（用于决定谁能收全局屏幕常亮）。 */
export function isActivePlayback(el: HTMLVideoElement | null): boolean {
  return el !== null && current === el
}

/** el 是否已被后来者抢占（抢占后的旧实例不应再自行起播）。 */
export function isSuperseded(el: HTMLVideoElement): boolean {
  return superseded.has(el)
}
