import { fetch } from '@tauri-apps/plugin-http';

/**
 * 通用 HTTP 封装（走 @tauri-apps/plugin-http，不受 WebView CORS 限制）。
 *
 * 注意：Iwara 站点的业务请求**不走这里**，而是走 ./iwara.ts 的
 * getSendRequestIwara → Rust 侧 wreq+BoringSSL（Cloudflare 看 ClientHello 指纹）。
 * 这个文件目前唯一的生产调用点是 src/views/setup/about.vue 的「检查更新」
 * （打 GitHub releases API）。
 */

export type RequestHeaders = Record<string, string>;

/** 查询参数：只接受能被 URLSearchParams 直接字符串化的原始类型。 */
export type QueryParams = Record<string, string | number | boolean | null | undefined>;

/** 统一响应形状。`T` 是解析后的 body 类型，调用方按需收窄。 */
export interface ApiResponse<T = unknown> {
  ok: boolean;
  status: number;
  statusText: string;
  data: T;
}

function buildQueryString(query: QueryParams): string {
  const queryParams = new URLSearchParams();
  Object.keys(query).forEach(key => {
    if (query[key] !== undefined && query[key] !== null) {
      queryParams.append(key, String(query[key]));
    }
  });
  return queryParams.toString();
}

/**
 * 按 content-type 解析响应体。
 * 声明 JSON 但实际解析失败时退回纯文本 —— 这是原来的容错行为，别改成抛错。
 */
async function readResponseBody(response: Response): Promise<unknown> {
  const contentType = response.headers.get('content-type');
  if (contentType && contentType.includes('application/json')) {
    try {
      return await response.json();
    } catch (e) {
      console.warn('Failed to parse JSON response:', e);
      return await response.text();
    }
  }
  return await response.text();
}

// 发送GET请求（通用）
export async function getSendRequest<T = unknown>(
  url: string,
  headers?: RequestHeaders,
  query?: QueryParams
): Promise<ApiResponse<T>> {
  try {
    // 构建查询字符串
    let finalUrl = url;
    if (query) {
      const queryString = buildQueryString(query);
      if (queryString) {
        finalUrl += `?${queryString}`;
      }
    }
    // 合并默认头信息和用户传入的头信息
    const requestHeaders: RequestHeaders = {
      'Content-Type': 'application/json',
      ...(headers || {}),
    };
    const response = await fetch(finalUrl, {
      method: 'GET',
      headers: requestHeaders,
    });
    if (!response.ok) {
      throw new Error(`HTTP error! status: ${response.status}`);
    }
    const data = (await readResponseBody(response)) as T;
    return {
      ok: response.ok,
      status: response.status,
      statusText: response.statusText,
      data,
    };
  } catch (error) {
    console.error('GET request failed:', error);
    throw error;
  }
}

// 发送POST请求（通用）
export async function postSendRequest<T = unknown>(
  url: string,
  headers?: RequestHeaders,
  body?: unknown
): Promise<ApiResponse<T>> {
  try {
    // 合并默认头信息和用户传入的头信息
    const requestHeaders: RequestHeaders = {
      'Content-Type': 'application/json',
      ...(headers || {}),
    };
    const response = await fetch(url, {
      method: 'POST',
      headers: requestHeaders,
      body: body ? JSON.stringify(body) : undefined,
    });
    const data = (await readResponseBody(response)) as T;
    return {
      ok: response.ok,
      status: response.status,
      statusText: response.statusText,
      data,
    };
  } catch (error) {
    console.error('POST request failed:', error);
    throw error;
  }
}

// 发送DELETE请求（通用）
export async function deleteRequest<T = unknown>(
  url: string,
  headers?: RequestHeaders
): Promise<ApiResponse<T>> {
  try {
    // 合并默认头信息和用户传入的头信息
    const requestHeaders: RequestHeaders = {
      'Content-Type': 'application/json',
      ...(headers || {}),
    };

    const response = await fetch(url, {
      method: 'DELETE',
      headers: requestHeaders,
    });

    const data = (await readResponseBody(response)) as T;
    return {
      ok: response.ok,
      status: response.status,
      statusText: response.statusText,
      data,
    };
  } catch (error) {
    console.error('DELETE request failed:', error);
    throw error;
  }
}
