import type { App, ComponentPublicInstance } from 'vue'
import { showShortToast } from './toast'
import { persist as persistErrorLog } from './errorLog'

/**
 * 前端全局错误处理。
 *
 * 背景：在这之前整个 `src` 里没有任何 `app.config.errorHandler` /
 * `unhandledrejection` / `window.onerror`，组件渲染炸了就是白屏，Promise 拒绝
 * 了就是「点了没反应」，用户和开发者都拿不到任何线索。Rust 侧的
 * `tauri-plugin-log` 已经开了 `LevelFilter::Info`，但前端一条都进不去 —— 这里
 * 至少保证 `console.error` 有内容、用户有一句轻提示、诊断时能翻到最近 20 条。
 *
 * 设计约束（都是踩过的坑）：
 *   - **处理函数里绝对不能抛**。任何一次 throw 都会变成「错误的错误」，在
 *     `error` 事件的回调里抛还会递归触发自己。所有对外部值的读取都走
 *     `safeMessage` / `safeStack`，整体再套一层 try/catch。
 *   - **去重 + 节流是刚需**。Vue 渲染函数抛错会在一帧里重复抛几十次，一个
 *     toast 不加节流能直接把 Vuetify snackbar 刷成常驻。
 *   - **不改 locale、不硬编码中文**：用户可见文案用纯 ASCII 英文兜底，
 *     等 i18n key 统一落地后替换（见 FALLBACK_TOAST_TEXT 上的 TODO）。
 */

/**
 * 用户可见的兜底文案。
 *
 * TODO 待 i18n key `common.unexpectedError` 落地后替换。
 * 现在刻意不用中文：三份 `src/locale/*.json` 正在别的任务里改，而且其余 21 种
 * 语言也还没这个 key，硬塞中文只会造出 21 种语言的「半截中文界面」。
 */
const FALLBACK_TOAST_TEXT = 'Something went wrong'

/** 同一 `message + info` 的去重窗口（毫秒） */
const DEDUPE_WINDOW_MS = 5_000

/** 用户可见 toast 的全局节流间隔（毫秒） */
const TOAST_THROTTLE_MS = 10_000

/** 内存里最多保留多少条错误供诊断 */
const MAX_RECENT_ERRORS = 20

/** 去重表最多记多少个签名，超过就先修剪过期项 */
const MAX_SIGNATURES = 64

export type GlobalErrorSource = 'vue' | 'promise' | 'window'

export interface GlobalErrorRecord {
  /** 自增 id，便于按顺序引用 */
  id: number
  /** 错误来源：Vue 组件 / 未处理的 Promise 拒绝 / window 未捕获异常 */
  source: GlobalErrorSource
  /** 规范化后的错误消息（永远是非空字符串） */
  message: string
  /** 堆栈（有就带上，生产环境也保留在缓存里，只是不打到控制台） */
  stack?: string
  /** Vue 给的 `'render'` / `'setup'` / `'watcher'` 等；其它来源是固定标记 */
  info?: string
  /** 出错组件名（可能没有） */
  component?: string
  /** 毫秒时间戳 */
  timestamp: number
}

// ---------------------------------------------------------------------------
// 模块级状态
// ---------------------------------------------------------------------------

let installed = false
/** 装 handler 的那个 app，卸载时要把 errorHandler 还原成装之前的值 */
let installedApp: App | null = null
/** 装之前 app.config.errorHandler 的原值（一般是 undefined） */
let previousErrorHandler: App['config']['errorHandler'] = undefined

let nextErrorId = 1
const recentErrors: GlobalErrorRecord[] = []

/** signature -> 上次上报的毫秒时间戳 */
const signatureTimestamps = new Map<string, number>()

let lastToastAt = 0

// ---------------------------------------------------------------------------
// 取值工具：全部对「任意值」容错，且自己不抛
// ---------------------------------------------------------------------------

/**
 * 把任意值安全地变成一句人话。
 *
 * 不能用 `reason.message` 直接取（reason 可能是字符串、null、数字、Symbol、
 * 甚至带 getter 的 Proxy），也不能用 `'' + value`（遇到 Symbol 直接抛
 * TypeError）。所以按类型分派，最后整体兜一层。
 */
function safeMessage(value: unknown): string {
  try {
    if (typeof value === 'string') return value
    if (value === null) return 'null'
    if (value === undefined) return 'undefined'
    if (typeof value === 'symbol') return value.toString()
    if (
      typeof value === 'number' ||
      typeof value === 'boolean' ||
      typeof value === 'bigint'
    ) {
      return String(value)
    }
    // 对象/函数：优先 message 字段（Error、DOMException、部分自定义 reject 都靠它）
    const maybeMessage = (value as { message?: unknown }).message
    if (typeof maybeMessage === 'string' && maybeMessage.length > 0) {
      return maybeMessage
    }
    try {
      const json = JSON.stringify(value)
      if (typeof json === 'string' && json.length > 0) return json
    } catch {
      /* 循环引用 / 含 BigInt / toJSON 自己抛，走下面的兜底 */
    }
    return Object.prototype.toString.call(value)
  } catch {
    return 'Unknown error'
  }
}

/** 安全取堆栈；没有或取不到就返回 undefined */
function safeStack(value: unknown): string | undefined {
  try {
    if (value === null || typeof value !== 'object') return undefined
    const stack = (value as { stack?: unknown }).stack
    return typeof stack === 'string' && stack.length > 0 ? stack : undefined
  } catch {
    return undefined
  }
}

/** 从 Vue 组件实例上抠名字：`$options.name`（具名组件）或 `__name`（script setup） */
function componentNameOf(instance: ComponentPublicInstance | null | undefined): string | undefined {
  try {
    if (!instance) return undefined
    const options = instance.$options as unknown as
      | { name?: unknown; __name?: unknown }
      | null
      | undefined
    if (!options) return undefined
    if (typeof options.name === 'string' && options.name.length > 0) return options.name
    if (typeof options.__name === 'string' && options.__name.length > 0) return options.__name
    return undefined
  } catch {
    return undefined
  }
}

// ---------------------------------------------------------------------------
// 上报
// ---------------------------------------------------------------------------

/** 清理去重表里已经过期的签名，防止长时间运行时 map 无限膨胀 */
function pruneSignatures(now: number): void {
  signatureTimestamps.forEach((timestamp, signature) => {
    if (now - timestamp >= DEDUPE_WINDOW_MS) signatureTimestamps.delete(signature)
  })
  // 极端情况：64 个签名全是同一毫秒进来的（连环报错），整表清空重来
  if (signatureTimestamps.size >= MAX_SIGNATURES) signatureTimestamps.clear()
}

/** 弹一句不打断的短 toast；全局 10 秒一次，且自己绝不抛 */
function notifyUser(now: number): void {
  if (now - lastToastAt < TOAST_THROTTLE_MS) return
  lastToastAt = now
  try {
    // showShortToast 是 async 的，失败要走 .catch，否则这里会造出一个新的
    // unhandledrejection，直接把我们自己的 handler 打回环。
    void showShortToast(FALLBACK_TOAST_TEXT).catch(() => {
      /* 弹提示失败就算了，不能反过来影响错误处理 */
    })
  } catch {
    /* Vuetify/插件还没就绪时同步抛，忽略 */
  }
}

/**
 * 统一上报入口：去重 → 记缓存 → 打控制台 → 提示用户。
 *
 * 任何一步都不允许把异常抛出去，所以整体包在 try/catch 里。
 */
function report(
  source: GlobalErrorSource,
  rawError: unknown,
  info?: string,
  component?: string,
): void {
  try {
    const now = Date.now()
    const message = safeMessage(rawError)
    const signature = `${message}::${info ?? ''}`

    // 5 秒内同一条错误只处理一次（不去重的话一个渲染循环能刷几百行）
    const lastSeen = signatureTimestamps.get(signature)
    if (lastSeen !== undefined && now - lastSeen < DEDUPE_WINDOW_MS) return
    if (signatureTimestamps.size >= MAX_SIGNATURES) pruneSignatures(now)
    signatureTimestamps.set(signature, now)

    const record: GlobalErrorRecord = {
      id: nextErrorId++,
      source,
      message,
      stack: safeStack(rawError),
      info,
      component,
      timestamp: now,
    }
    recentErrors.push(record)
    if (recentErrors.length > MAX_RECENT_ERRORS) {
      recentErrors.splice(0, recentErrors.length - MAX_RECENT_ERRORS)
    }

    // 落库（脱敏在 errorLog.ts 内做）。fire-and-forget：report 必须保持同步、
    // 永不抛出，落库失败也不能影响 toast / 控制台这些既有行为。
    // initDatabase() 在 main.ts 里早于 installGlobalErrorHandlers() 就 await 过了，
    // 所以表在这里必然已存在。
    void persistErrorLog(record).catch(() => {})

    // 开发环境打完整堆栈方便定位，生产只打一行 message 免得刷屏
    if (import.meta.env.DEV) {
      console.error(`[error:${source}]`, message, {
        info,
        component,
        stack: record.stack,
        raw: rawError,
      })
    } else {
      console.error(`[error:${source}]`, message)
    }

    notifyUser(now)
  } catch {
    /* 上报本身失败也不允许冒泡 */
  }
}

// ---------------------------------------------------------------------------
// 三个 handler（必须是稳定的模块级引用，卸载时才能 removeEventListener）
// ---------------------------------------------------------------------------

/** `unhandledrejection`：reason 是任意值，一律交给 safeMessage 兜；不 preventDefault */
function handleUnhandledRejection(event: PromiseRejectionEvent): void {
  try {
    report('promise', event.reason, 'unhandledrejection')
  } catch {
    /* ignore */
  }
}

/**
 * `error`：只处理 ErrorEvent。
 *
 * 资源加载失败（`<img>` / `<script>` / `<link>`）在冒泡阶段到不了 window，
 * 但真跑起来仍可能碰到被捕获阶段转发过来的普通 Event，用 instanceof 挡掉，
 * 避免把「一张图 404」也弹成「出了点问题」。
 */
function handleWindowError(event: ErrorEvent): void {
  try {
    if (!(event instanceof ErrorEvent)) return

    const rawMessage = typeof event.message === 'string' ? event.message : ''
    // ResizeObserver 的循环告警是浏览器噪音（布局抖动常见），不是我们的 bug
    if (rawMessage.includes('ResizeObserver')) return

    const location = `${event.filename || ''}:${event.lineno ?? 0}:${event.colno ?? 0}`
    // event.error 有就是真 Error（带 stack）；没有（跨域脚本等）就退回 message。
    // 注意 `??` 和 `||` 不能混写，中间必须显式加括号。
    const rawError: unknown = event.error ?? (rawMessage || 'Unknown error')
    report('window', rawError, location)
  } catch {
    /* ignore */
  }
}

// ---------------------------------------------------------------------------
// 安装 / 卸载
// ---------------------------------------------------------------------------

/**
 * 装全局错误处理。**幂等**：第二次调用直接返回，不会重复挂监听、不会把
 * 自己的 errorHandler 包成自己的 previous。
 *
 * 必须在 `app.mount()` 之前调用，否则挂载阶段的错误会漏掉。
 */
export function installGlobalErrorHandlers(app: App): void {
  if (installed) return
  installed = true
  installedApp = app

  // 记下原值：万一将来别处也装了 errorHandler，卸载时能还原回去而不是抹成空
  previousErrorHandler = app.config.errorHandler
  app.config.errorHandler = (err, instance, info) => {
    try {
      report('vue', err, typeof info === 'string' ? info : '', componentNameOf(instance))
    } catch {
      /* ignore */
    }
  }

  if (typeof window !== 'undefined') {
    window.addEventListener('unhandledrejection', handleUnhandledRejection)
    window.addEventListener('error', handleWindowError)
  }
}

/** 卸掉全局错误处理并还原 app.config.errorHandler（正常使用不该调，测试/热重载用） */
export function uninstallGlobalErrorHandlers(): void {
  if (!installed) return
  installed = false

  try {
    if (installedApp) installedApp.config.errorHandler = previousErrorHandler
  } catch {
    /* ignore */
  }
  installedApp = null
  previousErrorHandler = undefined

  if (typeof window !== 'undefined') {
    window.removeEventListener('unhandledrejection', handleUnhandledRejection)
    window.removeEventListener('error', handleWindowError)
  }

  signatureTimestamps.clear()
}

/**
 * 取最近 20 条错误（按时间正序），返回副本，调用方改不到内部数组。
 *
 * 只放内存，**不写 localStorage**：错误信息里可能带文件名、URL 甚至 token，
 * 落盘既有隐私问题也有配额问题。
 */
export function getRecentErrors(): GlobalErrorRecord[] {
  return recentErrors.slice()
}

/** 清空错误缓存（排查完手动收尾用） */
export function clearRecentErrors(): void {
  recentErrors.length = 0
}
