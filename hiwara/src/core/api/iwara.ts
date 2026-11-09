import { invoke } from '@tauri-apps/api/core';
import type { QueryParams, RequestHeaders } from './base';

const referersArr = [
  'https://www.iwara.tv/',
  'https://www.iwara.ai/',
];
const xSiteArr = ['www.iwara.tv', 'www.iwara.ai'];

/**
 * 上游响应体（已解析成对象/数组/字符串）。
 *
 * 这里用 `any` 是**有意的、且只此一处**：Iwara 没有公开的 OpenAPI，前端只按字段名
 * 取值，没有任何契约测试。写成 `unknown` 会让下面 40+ 个调用点全部退化成断言（等于
 * 把 `any` 搬到每个调用点）；写成具体接口则是没有依据的猜测，反倒会骗过 tsc。
 * 将来若有 schema，从这里替换成真实接口即可，下游自动受益。
 */
// eslint-disable-next-line @typescript-eslint/no-explicit-any
export type IwaraPayload = any;

/** 统一的 iwara 响应形状。`T` 供将来在调用点收窄（`getVideoInfo<MyShape>(...)`）。 */
export interface IwaraResponse<T = IwaraPayload> {
  ok: boolean;
  status: number;
  data: T;
}

/** Rust 侧 `send_https_request` 系列的返回体。 */
interface RawHttpsResponse {
  status: number;
  headers: Record<string, string>;
  data: string;
}

/**
 * 上游返回非 2xx 时抛的错误。
 *
 * 必须带状态码：登录接口在密码错时回 400、在连续尝试时回 429，这两种都是
 * 「服务器明确答复了」，和连不上完全是两回事。原来只抛一个字符串，
 * 调用方没法区分，界面只能一律显示「网络错误」，用户根本不知道是密码错还是被限流。
 * body 也一并带上：上游的错误原因在 `{"message":"errors.invalidLogin"}` 里。
 */
export class HttpStatusError extends Error {
  readonly status: number;
  readonly body: IwaraPayload;

  constructor(status: number, body?: IwaraPayload) {
    super(`Request failed with status ${status}`);
    this.name = 'HttpStatusError';
    this.status = status;
    this.body = body;
  }
}

/**
 * 把上游响应体解析成 JSON/文本。上游对错误也用 `application/json` 回，
 * 所以解析逻辑与成功时相同，只是状态码不同。
 */
function parseBody(response: RawHttpsResponse): IwaraPayload {
  const contentType = response.headers?.['Content-Type'] || response.headers?.['content-type'];
  if (contentType && contentType.includes('application/json')) {
    try {
      return JSON.parse(response.data);
    } catch (e) {
      console.warn('Failed to parse JSON response:', e);
      return response.data;
    }
  }
  return response.data;
}


/**
 * 根据 isAI 参数动态获取 referer 和 xSite
 * isAI = false → iwara.tv (索引0)
 * isAI = true  → iwara.ai (索引1)
 */
function getRefererAndSite(isAI: boolean): { referer: string; xSite: string } {
  const index = isAI ? 1 : 0;
  return {
    referer: referersArr[index],
    xSite: xSiteArr[index],
  };
}

// 发送GET请求(iwara)
export async function getSendRequestIwara<T = IwaraPayload>(
  url: string,
  isAI: boolean,
  headers?: RequestHeaders,
  query?: QueryParams
): Promise<IwaraResponse<T>> {
  try {
    // 构建查询字符串
    let finalUrl = url;
    if (query) {
      const queryParams = new URLSearchParams();
      Object.keys(query).forEach(key => {
        const value = query[key];
        if (value !== undefined && value !== null) {
          queryParams.append(key, String(value));
        }
      });
      const queryString = queryParams.toString();
      if (queryString) {
        finalUrl += `?${queryString}`;
      }
    }

    // 合并默认头信息和用户传入的头信息
    const { referer, xSite } = getRefererAndSite(isAI);
    const requestHeaders: Record<string, string> = {
      'Content-Type': 'application/json',
      'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36',
      'Referer': referer,
      'X-Site': xSite,
      'Accept-Encoding': 'gzip, deflate, br', // 支持压缩编码
      ...(headers || {}),
    };

    // 交给 Rust 侧发：那边做了 iwara 主机的 DNS 覆盖（系统 DNS 被污染到假地址），
    // 并且用的是能过 Cloudflare 的 TLS 栈。
    const response = await invoke<RawHttpsResponse>('get_https_request', {
      url: finalUrl,
      headers: requestHeaders
    });

    // 检查响应状态
    if (response.status < 200 || response.status >= 300) {
      throw new HttpStatusError(response.status, parseBody(response));
    }

    // 解析响应体（成功与失败共用同一套解析逻辑）
    const data = parseBody(response) as T;
    return {
      ok: response.status >= 200 && response.status < 300,
      status: response.status,
      data: data,
    };
  } catch (error) {
    console.error('GET request failed:', error);
    throw error;
  }
}

// 发送POST请求(iwara) 
export async function postSendRequestIwara<T = IwaraPayload>(
  url: string,
  isAI: boolean,
  headers?: RequestHeaders,
  body?: unknown
): Promise<IwaraResponse<T>> {
  try {
    // 合并默认头信息和用户传入的头信息
    const { referer, xSite } = getRefererAndSite(isAI);
    const requestHeaders: Record<string, string> = {
      'Content-Type': 'application/json',
      'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36',
      'Referer': referer,
      'X-Site': xSite,
      'Accept-Encoding': 'gzip, deflate, br', // 支持压缩编码
      ...(headers || {}),
    };

    // 使用我们创建的自定义网络请求命令，模拟浏览器请求
    const response = await invoke<RawHttpsResponse>('post_https_request', {
      url,
      headers: requestHeaders,
      body: body ? JSON.stringify(body) : undefined
    });

    // 检查响应状态
    if (response.status < 200 || response.status >= 300) {
      throw new HttpStatusError(response.status, parseBody(response));
    }

    // 解析响应体（成功与失败共用同一套解析逻辑）
    const data = parseBody(response) as T;
    return {
      ok: response.status >= 200 && response.status < 300,
      status: response.status,
      data: data,
    };
  } catch (error) {
    console.error('POST request failed:', error);
    throw error;
  }
}

// 发送DELETE请求(iwara) 
export async function deleteSendRequestIwara<T = IwaraPayload>(
  url: string,
  isAI: boolean,
  headers?: RequestHeaders
): Promise<IwaraResponse<T>> {
  try {
    // 合并默认头信息和用户传入的头信息
    const { referer, xSite } = getRefererAndSite(isAI);
    const requestHeaders: Record<string, string> = {
      'Content-Type': 'application/json',
      'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36',
      'Referer': referer,
      'X-Site': xSite,
      'Accept-Encoding': 'gzip, deflate, br', // 支持压缩编码
      ...(headers || {}),
    };

    // 使用我们创建的自定义网络请求命令，模拟浏览器请求
    const response = await invoke<RawHttpsResponse>('delete_https_request', {
      url,
      headers: requestHeaders
    });

    // 检查响应状态
    if (response.status < 200 || response.status >= 300) {
      throw new HttpStatusError(response.status, parseBody(response));
    }

    // 解析响应体（成功与失败共用同一套解析逻辑）
    const data = parseBody(response) as T;
    return {
      ok: response.status >= 200 && response.status < 300,
      status: response.status,
      data: data,
    };
  } catch (error) {
    console.error('DELETE request failed:', error);
    throw error;
  }
}

/**
 * Rust `network::fetch_media_bytes` 返回体前 4 字节是小端 u32 的 MIME 码，
 * 与 `network.rs` 里的 `enum MimeCode` 一一对应（0=unknown 走下面的兜底）。
 * 改一处就要改另一处。
 */
const MIME_BY_CODE: Record<number, string> = {
  1: 'image/jpeg',
  2: 'image/png',
  3: 'image/gif',
  4: 'image/webp',
  5: 'image/bmp',
  6: 'image/avif',
  7: 'image/heic',
};
const DEFAULT_IMAGE_MIME = 'image/jpeg';
const MIME_PREFIX_BYTES = 4;

/** 缓存条目上限：按条目数淘汰。 */
const IMAGE_CACHE_MAX_ENTRIES = 120;
/** 缓存总字节上限（32 MB）。 */
const IMAGE_CACHE_MAX_BYTES = 32 * 1024 * 1024;

interface ImageCacheEntry {
  objectUrl: string;
  size: number;
}

/**
 * 已取到的图片对象 URL。Map 的迭代顺序是插入顺序，拿来当 LRU 用：
 * 命中时 delete 再 set 把该条目挪到末尾，「最旧」就是 `keys().next()`。
 */
const imageCache = new Map<string, ImageCacheEntry>();
let imageCacheBytes = 0;

/** 同一 url 的并发请求去重：第二个调用方复用第一个的 Promise。 */
const inFlightImages = new Map<string, Promise<string>>();

/**
 * 按条目数 + 总字节双上限淘汰，超限就从头（最久未使用）开始淘汰。
 * 淘汰时必须 revoke，否则缓存本身就成了泄漏源。
 *
 * `size > 1` 的守卫：刚插进来的那张是「最久未使用」链表的尾巴，正常情况下不会被
 * 选中；但如果单张图本身就超过字节预算，不设守卫就会立刻把它自己淘汰掉、
 * revoke 掉正要返回给调用方的那条 URL，界面直接拿到一张破图。留着单条超限条目
 * 内存上界仍是「一张图」，比返回坏 URL 划算。
 */
function trimImageCache(): void {
  while (
    imageCache.size > 1 &&
    (imageCache.size > IMAGE_CACHE_MAX_ENTRIES ||
      imageCacheBytes > IMAGE_CACHE_MAX_BYTES)
  ) {
    const oldest = imageCache.keys().next();
    if (oldest.done) return;
    const entry = imageCache.get(oldest.value);
    imageCache.delete(oldest.value);
    if (entry) {
      imageCacheBytes -= entry.size;
      URL.revokeObjectURL(entry.objectUrl);
    }
  }
}

/**
 * 清空图片缓存并释放所有对象 URL。
 *
 * **危险接口**：revoke 之后，所有仍然持有这些 URL 的组件（被 keep-alive 缓存着的
 * 页面实例，见 `src/App.vue:192`）会立刻变成裂图，且无法自愈 —— 缓存已空，
 * 但组件不会重新取图。因此只在「能确认没有实例再引用它们」的时机调用
 * （整页 reload 之前），不要接在 logout() 上。详见 `src/core/api/index.ts` 的说明。
 */
export function releaseImageCache(): void {
  for (const entry of imageCache.values()) {
    URL.revokeObjectURL(entry.objectUrl);
  }
  imageCache.clear();
  imageCacheBytes = 0;
  inFlightImages.clear();
}

/**
 * 带超时的图片请求(iwara)
 *
 * 走 `fetch_media_bytes`（Rust 侧返回 `tauri::ipc::Response`，前端直接拿到
 * ArrayBuffer）而不是 `send_https_request_binary`：后者把字节塞进 JSON 数字数组，
 * 一张 200 KB 的封面在 IPC 上要过 ~700 KB 文本。旧命令保留在 Rust 侧做回滚路径。
 *
 * 失败不写缓存（避免把一次网络错误永久固化），但成功的对象 URL 会进 LRU 缓存，
 * 随后 `releaseImageCache()` 才能统一回收。
 */
export async function getImageIwara(url: string, isAI: boolean, timeout: number = 15000): Promise<string> {
  const cacheKey = `${isAI ? 'ai' : 'tv'}:${url}`;

  const cached = imageCache.get(cacheKey);
  if (cached) {
    // 命中即挪到末尾，维持 LRU 语义。
    imageCache.delete(cacheKey);
    imageCache.set(cacheKey, cached);
    return cached.objectUrl;
  }

  // 列表里同一作者头像会重复出现，这里复用进行中的那个请求。
  const pending = inFlightImages.get(cacheKey);
  if (pending) return pending;

  // 记下自己这条 Promise，finally 里用它判断「表里那一条还是不是我」。
  // 用 const 容器存而不是 `let self`：闭包里要读、外层要写，而 `const request`
  // 在闭包里直接引用会被 TS 判成 TS2454（used before being assigned）——
  // 实际上 finally 最早也要等首个 await 之后才跑，此时 request 早已赋值，
  // 但类型系统看不到这层时序。容器换个属性名就能绕开且语义更明确。
  const selfRef: { promise?: Promise<string> } = {};

  const request = (async (): Promise<string> => {
    let timer: ReturnType<typeof setTimeout> | undefined;
    try {
      const timeoutPromise = new Promise<never>((_, reject) => {
        timer = setTimeout(() => reject(new Error(`图片请求超时(${timeout}ms): ${url}`)), timeout);
      });

      const fetchImagePromise = (async (): Promise<ArrayBuffer> => {
        const { referer, xSite } = getRefererAndSite(isAI);
        // 构建请求头
        const headers: Record<string, string> = {
          'Accept': 'image/webp,image/apng,image/*,*/*;q=0.8',
          'Referer': referer,
          'X-Site': xSite,
          'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36'
        };
        // 图片直接交给 Rust 取：`files.iwara.tv` / `i.iwara.tv` 被系统 DNS 污染到
        // Facebook 的网段，Rust 侧的 resolver 会把它们指向实测可用的边缘 IP。
        // 该命令成功时只回图片字节，非 2xx 由 Rust 侧 reject 成 `HTTP <code>`。
        const raw: ArrayBuffer = await invoke('fetch_media_bytes', {
          params: {
            url,
            method: 'GET',
            headers
          }
        });
        if (!(raw instanceof ArrayBuffer) || raw.byteLength <= MIME_PREFIX_BYTES) {
          throw new Error(`图片响应为空或格式异常: ${url}`);
        }
        return raw;
      })();

      const raw = await Promise.race([fetchImagePromise, timeoutPromise]);

      // 前 4 字节是 MIME 码，其余是图片原始字节。
      const mimeCode = new DataView(raw, 0, MIME_PREFIX_BYTES).getUint32(0, true);
      const type = MIME_BY_CODE[mimeCode] || DEFAULT_IMAGE_MIME;
      // slice 得到独立的 ArrayBuffer，Blob 直接吃它，不再 new Uint8Array 拷一遍。
      const imageBytes = raw.slice(MIME_PREFIX_BYTES);
      const blob = new Blob([imageBytes], { type });
      const objectUrl = URL.createObjectURL(blob);

      imageCache.set(cacheKey, { objectUrl, size: imageBytes.byteLength });
      imageCacheBytes += imageBytes.byteLength;
      trimImageCache();

      return objectUrl;
    } catch (error) {
      console.error('GET image failed:', error);
      throw error;
    } finally {
      // 成功路径也必须清：原来这个 15s 定时器从不取消，每取一张图就留一个
      // 到点必定触发的 timer（Promise 已 settle，reject 被 race 吞掉，timer 仍占着）。
      if (timer !== undefined) clearTimeout(timer);
      // 只删自己那一条：releaseImageCache() 会清空整表，清空之后同一个 key
      // 可能已经起了新请求，无条件 delete 会把新那条抹掉、失去去重。
      if (selfRef.promise !== undefined && inFlightImages.get(cacheKey) === selfRef.promise) {
        inFlightImages.delete(cacheKey);
      }
    }
  })();

  selfRef.promise = request;
  inFlightImages.set(cacheKey, request);
  return request;
}
