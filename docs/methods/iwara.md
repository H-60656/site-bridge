# iwara.tv（`iwara/`）方法卡

**阻塞形态**：DNS 污染（系统解析把 `*.iwara.tv` 指到 Facebook / Twitter 段）+ Cloudflare
反爬挑战（普通 Python 的 TLS 指纹被判成机器人，返回 `403` + `cf-mitigated: challenge`）。

**这一站的特殊性**：**两个手段必须同时用** —— 只修 DNS 仍被 Cloudflare 拦，只冒充
TLS 指纹也解析不到地址。它是「手段之间不是替代关系而是串联关系」的最好例子。

## 四层各做了什么

| 层 | 现象 | 手段 | 可复用的结论 |
| --- | --- | --- | --- |
| ① DNS | 系统 DNS 与所有能连上的 DoH（`doh.pub` / alidns / 360）都给污染答案；`cloudflare-dns.com` / `dns.google` / `dns.quad9.net` 在这条链路上根本连不上 | 一张实测的种子 IP 表 `SEED_IPS` + `SEED_HOSTS`（服务主机用对应的 IP）；DoH 只当**补充**候选 | **DoH 不是万能药**：如果 DoH 端点本身在墙外，它救不了任何人。先测「DoH 端点能不能连」，再决定是否依赖它 |
| ② IP | 污染地址 100% 超时，真实边缘可用 | 种子池 + 裸 TCP 可达性探测（`_tcp_reachable`）+ 单 IP 固定（`CurlOpt.RESOLVE`）+ 404 换 IP（`mark_ip_dead` 后重试） | ① 「CDN 边缘按内容路由」意味着**换 IP 往往照样能取到同一份内容** —— 这是借道池方法的物理基础；② 视频 CDN 的花名主机（`firefly` / `bailu` / …）不在种子表里，此时整池都是候选；③ `CurlOpt.RESOLVE` **只认一条**记录，所以「一 host 一 IP 一个会话」，不能塞候选列表 |
| ③ TLS | TLS 指纹被判成机器人 | `curl_cffi` 的 `impersonate="chrome"`（`DEFAULT_IMPERSONATE`）；可选再叠 ECH（`IWARA_BRIDGE_ECH=1`，默认关） | **反爬与封锁是两种病**：前者看指纹（要冒充浏览器），后者看明文 SNI（要 ECH/无 SNI）或 IP。症状也不同：反爬是 `403` + 挑战页，封锁是握手 RST |
| ④ 应用 | 直链是带签名的 MP4 | 浏览器头 + `X-Version` 签名 `sha1("{file uuid}_{expires}_{salt}")`，双盐（`SALT_CURRENT` 现行、`SALT_LEGACY` 回退）；登录可选 | 盐会轮换，所以要做**双盐 + 自动回退**，而不是硬编码一个；`SOURCE_PREFERENCE = ("Source", "540", "360", "preview")` 说明「原画优先」也要有降级梯度 |

## 结论里哪些可复用

- **ECH 只对 Cloudflare 后面的主机有效**：`ECH_HOSTS = (API_HOST, SITE, "iwara.tv")`。
  `files` / `filesq` / `i` 与各花名视频主机是 Let's Encrypt 证书、不在 CF 后面，
  给它们开 ECH 会得到 `60: SSL certificate problem: Hostname mismatch`。
  **「整站都开 ECH」是错的，要按主机判断。**
- **`curl_cffi` 的 ECH 不需要动态库**（走 libcurl 的 `CURLOPT_ECH`），
  与 Pixiv 那条「ctypes 调 OpenSSL + 自带 `openssl-libs/`」形成两种成本对比：
  能用 `curl_cffi` 就别自己搭传输层。
- **可达性探测要「浅」**：`_tcp_reachable` 只建 TCP，不发 TLS —— 这样它不会被
  SNI 判据拦（E-Hentai 那张卡里同样的技巧救了整条链路）。
- **失败要能静默降级**：`_prepare_auth` 换不出 access token 时只记 `auth_error`
  并退回匿名，因为「iwara 的绝大部分内容匿名就能看」。
  **可选能力失效不该让整站不可用。**
- **静态分析报告不可信，实测优先**：对 iwara 的静态报告至少三处与实测不符 ——
  `thumbnail` 字段是**整数帧号**不是路径；`subscribed=true` 匿名下**被静默忽略**；
  R18 内容**不需要登录**。
- **「名字像总数」不是判据**：`/api/videos` 的 `count` 实测恒等于
  `page*limit+len+1`，跟着页码涨 —— 所以本项目对外统一成 `count` = 本页条数、
  `total` = 总数（没有就 `null`）。判据是**跨页是否恒定**。

## 脆弱点（什么现象说明方法失效了）

- 种子 IP 全部不可达（`pick_ip` 抛错 / `probe_any` 全失败）→ 边缘换了机房，重扫种子表。
- Cloudflare 升级挑战判定（指纹库跟不上）→ 全线 `403` + `cf-mitigated`。
  此时先升 `curl_cffi`，别改业务代码。
- `X-Version` 校验失败 → 直链 403/404；换盐（看上游客户端版本更新）。
- DoH 端点集体失效 → 只剩种子表可用（这本来就是主路径，不影响）。

## 对应代码

- `iwara/client.py` —— 种子池、探测、指纹、双盐签名、直链解析、Range 探测
  （`SALT_CURRENT` / `SEED_IPS` / `SEED_HOSTS` / `ECH_HOSTS` / `pick_ip` /
  `mark_ip_dead` / `probe_any` / `x_version` / `_call_with_ip_retry`）
- `iwara/ech.py` —— 取 Cloudflare 的 ECHConfigList 交给 libcurl
- `iwara/tokens.py` —— 登录态落盘（`data/iwara_tokens.json`）
- `iwara/envcheck.py` —— 分层自检：依赖 / `api.iwara.tv` / ECH / 登录态

## 修订记录

- 2026-11-09 首版：从各站点的代码与实测注释归纳而成，数字与 IP 沿用当时的实测记录。
