# E-Hentai（`ehviewer/`）方法卡

**阻塞形态**：按 **TLS ClientHello 里的明文 SNI** 封锁 —— 与目标 IP 无关。
决定性证据：把 `SNI=e-hentai.org` 打到 `github.com` 的 IP 上，照样被 RST。
所以换 IP、换指纹、加代理都治不了这一站，**只有让 SNI 不可见**（HTTP/3）才行。

**这一站的特殊性**：它是「同一副骨架、只换一个手段」的极端例子 ——
把 iwara 那套「指纹 + ECH」整块换成「浏览器头都不伪造 + 强制 HTTP/3」。

## 四层各做了什么

| 层 | 现象 | 手段 | 可复用的结论 |
| --- | --- | --- | --- |
| ① DNS | 解析出来的边缘地址本机连 TCP 都建不起来 | 内置 16 个**别的** Cloudflare anycast IP 作种子（`EDGE_IPS`），**故意不含** e-hentai 自己解析出来的那几个 | 当「解析结果本身就不可用」时，正确做法不是改 DNS，而是**借同 CDN 的其他 anycast 地址**。注意要故意排除已知坏的地址，否则探测白跑 |
| ② IP | 借道 IP 的 TCP:443 全通 | 裸 TCP 探可达（`probe_edge` 只建连、**不发 TLS**，所以不被 SNI 判据拦）+ 轮转游标换边缘（`next_edge` / `mark_edge_dead`）+ 会话级 `CurlOpt.RESOLVE: [f"{host}:443:{ip}"]` | ① **「只建 TCP 不发 TLS」是探测被 SNI 封锁的站点的标准手法** —— 它把「网络可达」与「握手被拒」彻底分开；② `CurlOpt.RESOLVE` **只认一条**记录（不是候选列表），所以「一 host 一 IP 一会话」 |
| ③ TLS | HTTPS/1.1 与 HTTP/2 因 SNI 不符被拒 | **强制 HTTP/3**：`CurlOpt.HTTP_VERSION = CurlHttpVersion.V3`（`EH_BRIDGE_HTTP3`，默认开） | QUIC 的 ClientHello **是加密的**，且 GFW 不处理 UDP:443 → 这是「不伪造任何东西也能过」的唯一路径。前置条件是客户端库要编了 ngtcp2/nghttp3（`curl_cffi` 有，系统 curl 通常没有） |
| ④ 应用 | 大图在 H@H 节点上，节点随机死 | 不发指纹伪装（这门反而**不需要** `impersonate`）；媒体走 `MEDIA_SUFFIX = ".hath.network"`，本站 `/api/eh/proxy?url=...` 代转；换边缘重取 `/s/` 页 | **「重试图片 URL」是错的**：H@H 节点约 1/3 随机死，唯一有效的重试是**换一个 CF 边缘重取 `/s/` 页**（拿到指向活节点的新图片地址） |

## 结论里哪些可复用

- **诊断顺序反过来也成立**：「把 SNI 打到别人的 IP 上」是一个非常好的判据实验 ——
  如果照样 RST，就证明封锁判据是 SNI，与目标 IP 无关，直接从「换 IP」这条路收手。
  **这个实验只要一条 curl。**
- **`CurlOpt.RESOLVE` 只认一条** 这条坑在 iwara 那张卡里也出现，两站独立踩到，
  说明它是 `curl_cffi` 的通用约束，不是偶然。
- **「不引入解析库」是刻意的工程取舍**：`ehviewer/parse.py` 用正则解析站点页
  （`parse.py` 是纯函数、便于离线单测），因为页面结构稳定、加 selectolax 是为了一点点
  便利换一个编译依赖。**能为离线测试设计纯函数，就别把它混进客户端。**
- **错误文案要带前置条件**：`edges()` 失败时说「N 个候选边缘全部连不上（HTTP/3 需要
  UDP:443 出站）」—— 一句话把「可能是你的网络封了 UDP」这件事点出来，
  比「连接失败」省一晚上的排查。

## 脆弱点（什么现象说明方法失效了）

- 网络封掉 UDP:443（很多公司网 / 部分校园网）→ 全站不可用，这是这条路线的**硬前提**，
  没有降级方案（换回 h1/h2 立刻被 RST）。
- 16 个 `EDGE_IPS` 集体失效 → `_edge_check` 红；去 Cloudflare 官方 anycast 段重新取样，
  并**重新验一遍「TCP 通」与「H3 能取到内容」两件事**。
- H@H 节点存活率变化 → 大图失败率上升；此时确认重试逻辑走的是「换边缘重取 `/s/` 页」，
  而不是重试同一个图片 URL。
- 站点改版（页面结构）→ `parse.py` 的正则失配，`_page_check` 会红。

## 对应代码

- `ehviewer/client.py` —— 边缘池、裸 TCP 探测、轮转、强制 H3、代转白名单
- `ehviewer/parse.py` —— 纯函数页解析（列表 / 详情 / 标签 / 图片页 / 条带封面）
- `ehviewer/config.py` —— `EhSettings(http3=True, edge_ips, edge_attempts=5, image_attempts=4)`
- `ehviewer/envcheck.py` —— 分层自检：依赖 / 边缘 / 站点 / 详情 / 榜单 / 大图页

## 修订记录

- 2026-11-09 首版：从各站点的代码与实测注释归纳而成，数字与 IP 沿用当时的实测记录。
