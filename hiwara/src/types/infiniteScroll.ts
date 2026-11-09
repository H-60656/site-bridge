/**
 * Vuetify `v-infinite-scroll` 的 `@load` 载荷。
 *
 * 为什么不直接 import Vuetify 的类型：`VInfiniteScroll.d.ts` 里
 * `type InfiniteScrollSlot = {...}` 和 `type InfiniteScrollStatus = ...`
 * 都**没有 export**（只有 `VInfiniteScroll` 组件本体对外），所以拿不到。
 * 这里按 `VInfiniteScroll.d.ts` 的 SlotOverloads 声明收窄成本项目真正用到的两个字段：
 *   · `done(status)` —— 每条分支都必须调一次，否则滚动条不再触发下一页
 *   · `side` —— 触发方向，本项目的处理函数都不用（保留可选，避免调用点被迫解构）
 *
 * Vuetify 升级后若改了这个载荷，`vue-tsc` 会在所有 `@load` 绑定处报错，
 * 改这一处即可，不用逐个文件追。
 */
export type InfiniteScrollStatus = 'ok' | 'empty' | 'loading' | 'error';

export interface InfiniteScrollLoadState {
  side?: 'start' | 'end' | 'both';
  done: (status: InfiniteScrollStatus) => void;
}
