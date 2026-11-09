export async function sha256(text: string): Promise<string> {
  const buffer = new TextEncoder().encode(text);
  const hash = await crypto.subtle.digest('SHA-256', buffer);
  return Array.from(new Uint8Array(hash))
    .map(b => b.toString(16).padStart(2, '0'))
    .join('');
}
export async function sha1(text: string): Promise<string> {
  const buffer = new TextEncoder().encode(text);
  const hash = await crypto.subtle.digest('SHA-1', buffer);
  return Array.from(new Uint8Array(hash))
    .map(b => b.toString(16).padStart(2, '0'))
    .join('');
}
// 这里原本还有一个 md5()，实现是 `crypto.subtle.digest('MD5', ...)`。
// 它在任何浏览器/WebView 里都必然抛 NotSupportedError：SubtleCrypto 的算法白名单
// （W3C Web Crypto § 5.2）只有 SHA-1 / SHA-256 / SHA-384 / SHA-512，MD5 从来没进过
// 标准，主流实现也确实都不支持。它一直没暴露只是因为全仓库没有任何调用点。
//
// 本轮直接删掉，而不是补一个纯 TS 的 MD5：
//   · 零调用点，留着就是一颗「看着能用、一调就炸」的定时炸弹；
//   · MD5 本身在安全场景早已弃用（碰撞可构造），新代码不该再用它做任何摘要。
// 若将来真的需要 MD5（例如对接某个只认 MD5 签名的老接口），请优先考虑改用
// sha256()；确实必须 MD5 时，用 RFC 1321 的纯 TS 实现，**不要**再走 SubtleCrypto。
