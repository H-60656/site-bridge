/**
 * 接口地址解析。
 *
 * 本改版不依赖任何外部服务器：所有请求都由 App 自己的 Rust 层发出，那里
 * 对 `*.iwara.tv` 做了 DNS 承载（见 `src-tauri/src/dns.rs` 与 `resolver.rs`），
 * 把被污染的系统 DNS 换成 DoT 查到的真实边缘地址。
 *
 * 于是这里的「基址」不再可配置，就是官方域名本身 —— 47 处
 * `` `${apiBase()}/videos` `` 拼出来仍是 `https://api.iwara.tv/videos`，
 * 与原版完全一致，只是实际解析由 Rust 接管。
 */

/** 官方接口基址。 */
export const API_ROOT = 'https://api.iwara.tv';

/** 视频字节的本地转发端口（由 Rust 在启动时告知）。 */
let proxyPort = 0;

/** 端口还在路上的时候，别让每个调用方都各自开一轮重试。 */
let pending: Promise<number> | null = null;

/** 重试次数 × 间隔 = 最长愿意等多久（30 × 800ms = 24 秒）。 */
const RETRY_TIMES = 30;
const RETRY_INTERVAL = 800;

/**
 * 取本地转发端口。
 *
 * **必须能重试**：早期版本只 `invoke` 一次，失败就把 `proxyPort` 永久留在 0，
 * 于是 `proxiedStream()` 静默退回直连 CDN —— 那条路在 DNS 被污染的网络里必然
 * 失败，用户只会看到「加载失败」，而日志里什么线索都没有。现在改成最多等 24 秒，
 * 并且并发调用共享同一个 Promise，避免同时开出几十轮 `invoke`。
 *
 * 拿到之后不再重试：端口一旦绑定就不会变（Rust 侧是 `OnceLock`）。
 */
export async function ensureProxyPort(): Promise<number> {
  if (proxyPort > 0) {
    return proxyPort;
  }
  if (pending) {
    return pending;
  }

  pending = (async () => {
    for (let attempt = 0; attempt < RETRY_TIMES; attempt += 1) {
      try {
        const { invoke } = await import('@tauri-apps/api/core');
        const port = await invoke<number>('local_proxy_port');
        if (port > 0) {
          proxyPort = port;
          return proxyPort;
        }
      } catch (error) {
        // Rust 侧此时可能还没绑好端口，继续等下一轮。
        if (attempt === 0) {
          console.warn('[stream] 本地转发端口尚未就绪，重试中', error);
        }
      }
      await new Promise((resolve) => setTimeout(resolve, RETRY_INTERVAL));
    }
    console.error(
      '[stream] 本地转发服务一直没起来，视频将退回直连（多半播不了）',
    );
    return 0;
  })();

  try {
    return await pending;
  } finally {
    pending = null;
  }
}

/** 同步取端口，供模板/计算属性用（没就绪时返回 0）。 */
export function currentProxyPort(): number {
  return proxyPort;
}

/**
 * 官方接口基址。
 *
 * 保留函数形态是因为 5 个 api 模块里有几十处 `` `${apiBase()}/xxx` ``，
 * 改成常量要动 40 多个调用点，没有必要。
 */
export function apiBase(): string {
  return API_ROOT;
}


/** 视频字节入口：本地服务。 */
export function streamBase(): string {
  return proxyPort > 0 ? `http://127.0.0.1:${proxyPort}/stream` : '';
}

/**
 * 把上游返回的协议相对地址（`//hime.iwara.tv/view?...`）包装成可播放地址。
 *
 * 必须走本地转发：`<video>` 由 WebView 原生播放器取流，它用的是系统 DNS，
 * 而系统 DNS 把 `*.iwara.tv` 污染到了 Facebook / Twitter 的网段。本地服务
 * 收到请求后由 Rust 去取，DNS 才走 DoT。Range 也由它透传，拖进度条不会
 * 退化成从头整段下载。
 *
 * 端口还没就绪时**顺手补一次异步重试**：播放页可能是冷启动后直接进来的，
 * 这时 `ensureProxyPort()` 那次等待可能刚好用完。补这一次能自愈，比让用户
 * 退出重进强。返回的空串在 `proxiedStream` 里会被当作「等一等再说」。
 */
export function proxiedStream(protocolRelative: string, site: string): string {
  if (!protocolRelative) {
    return '';
  }
  const url = protocolRelative.startsWith('//')
    ? `https:${protocolRelative}`
    : protocolRelative;

  if (proxyPort <= 0) {
    // 再抢救一次（不阻塞当前渲染）。
    void ensureProxyPort();
    // 转发服务还没就绪：退回直连。多半播不了，但不至于白屏。
    return url;
  }
  return `${streamBase()}?url=${encodeURIComponent(url)}&site=${encodeURIComponent(site)}`;
}

/**
 * 丢掉 Rust 侧的 DNS 缓存。
 *
 * 播放失败时「重新加载」必须先调它：缓存 10 分钟，而 iwara 的边缘 IP 会漂，
 * 拿着已经下线的旧地址重试只会再失败一次 —— 用户看到的正是「按钮没反应，
 * 只能退出去重进」。清掉缓存后下一次请求会重新走 DoT。
 */
export async function resetDnsCache(): Promise<void> {
  try {
    const { invoke } = await import('@tauri-apps/api/core');
    await invoke<string>('reset_dns_cache');
  } catch (error) {
    // 清缓存失败不影响重试本身，只是可能又拿到旧地址。
    console.warn('[dns] 清空缓存失败', error);
  }
}
