/**
 * 接口地址常量（兼容层）。
 *
 * 真正的基址由 `endpoint.ts` 决定。这里只做转发，避免旧引用炸掉。
 */
export {
  apiBase,
  streamBase,
  proxiedStream,
  ensureProxyPort,
  currentProxyPort,
  API_ROOT,
} from './endpoint';

/** 官方接口基址（静态形态，便于阅读）。 */
export const API_URL = 'https://api.iwara.tv';

/** @deprecated 仓库里没有任何调用点。 */
export const FILESQ_URL = 'https://filesq.iwara.tv';
