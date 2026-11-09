/**
 * Rust 侧错误码的解析与本地化。
 *
 * 背景：`src-tauri/src/errors.rs` 把原来的中文 `Err("...")` 换成了
 * `E_<CODE>|<detail>`（见那个文件的顶部码表）。这么做的目的是让用户看到的
 * 错误文案能跟着 i18n 走，而不是锈死在某一种语言的 Rust 源码里。
 *
 * 但**码本身是给程序看的，不能直接弹给用户**。改造前那种
 * `showShortToast(String(error))` 现在会弹出一串
 * `E_DOWNLOAD_TRUNCATED|只下到 123 字节，比视频应有的体积小得多（上游提前断流）`，
 * 既没翻译、又把内部实现细节糊到脸上。所以所有「把 Rust 错误给用户看」的地方
 * 都要先过这里。
 *
 * 设计取舍：
 * - **只按第一个 `|` 切**。detail 里会再出现 `|`（`E_DOWNLOAD_NOT_MEDIA` 的
 *   content-type、io 错误串），按最后一个切会把码切坏。
 * - **detail 只进 console，不上屏**。它存在的意义是排查（原始 io 错误、字节数），
 *   不是给用户读的。上屏文案一律走 i18n，缺键时回退到通用「操作失败」。
 * - **认不出的串原样返回**。可能是 JS 侧自己抛的普通 Error（`TypeError: xxx`），
 *   那些不是 Rust 错误码，按原样显示的噪音小于显示「未知错误」。
 */

/** 错误码与细节的分隔符。必须与 `src-tauri/src/errors.rs` 的 `SEP` 保持一致。 */
const CODE_SEPARATOR = '|';

/** 认不出码时的 i18n 回退键。 */
const FALLBACK_KEY = 'common.error';

/**
 * 一个已解析的 Rust 错误。
 *
 * `code` 为空串表示「这不是一个错误码，是别的什么串」（比如 JS 抛的 TypeError）。
 */
export interface ParsedRustError {
  /** 形如 `E_DOWNLOAD_TRUNCATED`；非错误码时为空串。 */
  code: string;
  /** `|` 之后的原始细节，可能为空串。**不要上屏。** */
  detail: string;
  /** 原始输入，便于调用方自己兜底。 */
  raw: string;
}

/**
 * 把 Rust 的 `E_XXX|detail` 拆成码与细节。
 *
 * 判据是「第一段长得像错误码」：全大写字母/数字/下划线，且以 `E_` 开头。
 * 这样既不会把 `Some|error` 之类误判成错误码，也能正确处理纯码（无 `|` 时
 * `detail` 为空串）。
 */
export function parseRustError(error: unknown): ParsedRustError {
  const raw = stringifyError(error);
  const separatorIndex = raw.indexOf(CODE_SEPARATOR);

  // 纯码：整串就是一个码（`E_PROXY_NOT_READY` 这种）。
  if (separatorIndex < 0) {
    return isErrorCode(raw)
      ? { code: raw.trim(), detail: '', raw }
      : { code: '', detail: '', raw };
  }

  const head = raw.slice(0, separatorIndex).trim();
  if (!isErrorCode(head)) {
    // 形如 `a|b` 但不是错误码：整串当普通消息。
    return { code: '', detail: '', raw };
  }

  return { code: head, detail: raw.slice(separatorIndex + 1), raw };
}

/**
 * 把任意抛出物转成字符串。
 *
 * `String(error)` 对 `Error` 会得到 `Error: message`，而 Rust 侧的错误是纯字符串，
 * 所以优先取 `.message`；它已经带前缀时（`Error: E_XXX|...`）也要能救回来。
 */
function stringifyError(error: unknown): string {
  if (typeof error === 'string') return error;
  if (error instanceof Error) return error.message;
  if (error && typeof error === 'object' && 'message' in error) {
    const message = (error as { message?: unknown }).message;
    if (typeof message === 'string') return message;
  }
  try {
    return String(error);
  } catch {
    // Symbol 之类 `String()` 也可能炸。
    return '';
  }
}

/** 是否形如一个错误码：`E_` 开头，之后全是大写字母、数字、下划线。 */
function isErrorCode(value: string): boolean {
  return /^E_[A-Z0-9_]+$/.test(value.trim());
}

/**
 * 取一个错误串的错误码，没有就返回空串。
 *
 * 给「只关心是不是某个特定错误」的调用方用，省得自己解构。
 */
export function errorCodeOf(error: unknown): string {
  return parseRustError(error).code;
}

/**
 * 判断错误串是不是指定的码（细节不参与比较）。
 *
 * 取代 `String(error).includes('已取消')` 这种子串匹配 —— 那套判据在错误码化
 * 之后会静默失效（中文细节还在，但判断逻辑本该看码），而且文案一改就坏。
 */
export function isRustError(error: unknown, code: string): boolean {
  const parsed = parseRustError(error);
  return parsed.code !== '' && parsed.code === code;
}

/**
 * 把错误翻译成给用户看的一句话。
 *
 * `t` 传 i18n 的翻译函数（`useI18n()` 的 `t`）。优先查 `errors.<CODE>`；
 * 查不到就用 `fallbackKey`；连 fallback 都没有（理论上不会）就返回空串，
 * 让调用方自己决定要不要弹。
 *
 * **细节一律不上屏**，只在有码时顺手打到 console —— 排查时能拿到原始 io 错误，
 * 用户界面上又不会出现 `E_` 这种东西。
 */
export function translateRustError(
  error: unknown,
  t: (key: string) => string,
  fallbackKey: string = FALLBACK_KEY,
): string {
  const parsed = parseRustError(error);

  // 不是错误码：可能是 JS 自己抛的（TypeError / 网络层报错），原样显示更有用。
  if (parsed.code === '') return parsed.raw;

  if (parsed.detail) {
    console.warn(`[error] ${parsed.code}: ${parsed.detail}`);
  }

  const key = `errors.${parsed.code}`;
  const translated = t(key);
  // vue-i18n 缺键时会把 key 原样返回，据此判断有没有译到。
  if (translated && translated !== key) return translated;

  return t(fallbackKey);
}

/**
 * 常见错误码的常量表，供前端 `isRustError` 判据用。
 *
 * 只列**前端真的会判**的那几个：全部 31 个码在 `errors.rs` 里，前端不需要镜像
 * 整张表（那会变成两处维护）。需要新的就从 `errors.rs` 里抄一个过来。
 */
export const RustErrorCode = {
  /** 用户主动停止。UI 上不该算「失败」，也不该弹错误 toast。 */
  DOWNLOAD_CANCELLED: 'E_DOWNLOAD_CANCELLED',
  /** 上游提前断流：只下到一部分就 EOF。 */
  DOWNLOAD_TRUNCATED: 'E_DOWNLOAD_TRUNCATED',
  /** 服务器返回非 200/206。 */
  DOWNLOAD_HTTP_STATUS: 'E_DOWNLOAD_HTTP_STATUS',
  /** 拿到的不是媒体（错误页/HTML/JSON）。 */
  DOWNLOAD_NOT_MEDIA: 'E_DOWNLOAD_NOT_MEDIA',
  /** 本地转发服务没起来。 */
  PROXY_NOT_READY: 'E_PROXY_NOT_READY',
  /** 这台设备没有「所有文件访问权限」设置页（部分 ROM 把两个 action 都删了）。 */
  STORAGE_NO_SETTINGS_PAGE: 'E_STORAGE_NO_SETTINGS_PAGE',
  /** 桌面端调了「申请存储权限」，本来就不需要。 */
  STORAGE_NOT_NEEDED: 'E_STORAGE_NOT_NEEDED',
} as const;
