import { getUserToken } from '../database';
import { token as store_token } from '../store';
import { logout } from '../auth';
import { apiBase } from './endpoint';
import { HttpStatusError, postSendRequestIwara } from './iwara';
import type { IwaraResponse } from './iwara';

/**
 * 解码 JWT payload（base64url -> JSON）
 */
/** JWT payload 里本文件唯一用到的字段。 */
interface JwtPayload {
  exp?: number;
}

function decodeJwtPayload(token: string): JwtPayload | null {
  try {
    const parts = token.split('.');
    if (parts.length !== 3) return null;
    const base64 = parts[1].replace(/-/g, '+').replace(/_/g, '/');
    const padding = '='.repeat((4 - base64.length % 4) % 4);
    const decoded = atob(base64 + padding);
    return JSON.parse(decoded);
  } catch {
    return null;
  }
}

/**
 * 检查 JWT token 是否已过期
 */
function isTokenExpired(token: string): boolean {
  const payload = decodeJwtPayload(token);
  if (!payload || typeof payload.exp !== 'number') return true;
  return Date.now() >= payload.exp * 1000;
}

// 登录
export async function login(email: string, password: string): Promise<IwaraResponse> {
  const path = `${apiBase()}/user/login`;
  const body = {
    email,
    password
  };
  try {
    const response = await postSendRequestIwara(path, false, undefined, body);
    return response;
  } catch (error) {
    // 登录是唯一「4xx 属于正常业务结果」的接口：密码错回 400、试太勤回 429。
    // 把这些还原成普通返回值，让调用方按 status 分支给出准确提示，
    // 而不是一律落到 catch 里显示成「网络错误」。
    if (error instanceof HttpStatusError && error.status >= 400 && error.status < 500) {
      return {
        ok: false,
        status: error.status,
        data: error.body,
      };
    }
    console.error('Login failed:', error);
    throw error;
  }
}

// 获取accessToken（自动检测过期并刷新，refreshToken过期则退出登录）
export async function getAccessToken(): Promise<string> {
  // 1. 检查缓存的 accessToken 是否仍然有效
  const cachedToken = store_token().value
  if (cachedToken && !isTokenExpired(cachedToken)) {
    return cachedToken
  }

  // 2. 缓存中无有效 token，用 refreshToken 向 API 重新获取
  const path = `${apiBase()}/user/token`;
  const refreshToken = await getUserToken()
  const headers = {
    Authorization: `Bearer ${refreshToken}`,
  };

  try {
    const response = await postSendRequestIwara(path, false, headers);
    // `accessToken` 是上游 JSON 里的字段，没有 schema 可依（见 iwara.ts 的 IwaraPayload 注释）。
    const accessToken: string = response.data?.accessToken ?? '';
    store_token().set(accessToken);
    return accessToken;
  } catch (error) {
    console.error('Get access token failed:', error);
    // 非 2xx 会以 HttpStatusError 抛出并带 status。4xx 说明 refreshToken 本身
    // 已失效（过期时上游回 403 而不是 401），此时应当退出登录让用户重新登录；
    // 5xx 或连不上则保留登录态，下次再试。
    //
    // 用 `instanceof` 而不是去正则匹配 `String(error)`：后者依赖 `HttpStatusError`
    // 构造时拼的那句英文文案（`Request failed with status ${status}`），谁改一下
    // 措辞或换个 Error 子类，这里就静默失效 —— 而失效的后果是 token 已过期却
    // 不登出，用户卡在「看着像已登录、但任何请求都 403」的状态里。
    const expired = error instanceof HttpStatusError && error.status >= 400 && error.status < 500;
    if (expired) {
      await logout();
    }
    throw error;
  }
}
