# asmr.one（`asmr_one/`）方法卡

**阻塞形态**：Cloudflare **边缘 IP 级阻断** —— asmr.one 自己解析出来的那几个边缘地址
在本机连 TCP 都建不起来（`104.26.4.171` / `104.26.5.171` / `172.67.70.244` 级 RST），
连明文 HTTP GET 也 RST，所以**这跟 TLS 无关**，换指纹也救不了。

**这一站的特殊性**：它是「ECH 不是可选项、而是必需项」的唯一站点 —— 默认开，
关掉大概率整站不通（`ASMR_BRIDGE_ECH=1` 就是这个意思）。

## 四层各做了什么

| 层 | 现象 | 手段 | 可复用的结论 |
| --- | --- | --- | --- |
| ① DNS | 自己解析到的边缘被 IP 级阻断 | 借道一张 **14 个 Cloudflare anycast IP** 的种子表（`SEED_IPS`）+ 可选 DoH 补充 | 「解析对了」和「连得上」是两件事。当解析结果本身被 IP 级封锁时，DNS 这一层的正确答案反而没用，**要去借同 CDN 的别的 anycast 地址** |
| ② IP | 借道 IP 上 TCP 能通，但不握手 | 换 IP + 裸 TCP 可达性探测 + 单 IP 固定（`CurlOpt.RESOLVE`）+ 失败换下一个 | 探测要分两级：「TCP 能建连」与「TLS 能握手」是**不同**的成功标准，先把两级分开测，才能定位到底是 IP 被封还是握手被拒 |
| ③ TLS | 换 IP **但仍不带 ECH** 时，全部握手失败（`curl: (35)`） | **必须**叠 ECH：`AsmrSettings.ech=True`（默认开），走 `curl_cffi` 的 `CURLOPT_ECH` | 「换 IP」与「叠 ECH」在这里是**串联**关系，缺一不可。实测数据：20 个候选里 TCP 通 15 个，其中 14 个叠 ECH 后能取到 200 JSON；同一请求连打 5 次 5/5 成功 |
| ④ 应用 | 无需登录；音频字节另在一台主机 | 浏览器指纹 `impersonate="chrome"`；媒体字节走 `MEDIA_HOST = "raw.kiko-play-niptan.one"`，由本站 `/api/asmr/stream?url=...` 代转 | ① 「页面 API 的主机」与「媒体字节的主机」常常不是同一台，要分开登记（`MEDIA_HOSTS` / `is_media_host`）；② 音频播放器直连媒体主机必然失败，**代转是产品需求不是优化** |

## 结论里哪些可复用

- **`_flag` 与 `_flag_or_default` 的差别是一个真坑**：`_flag` 把「变量没写」也算 False，
  而 asmr 的 ECH 默认要开，所以专门写了一个 `_flag_or_default`。
  **「默认开」的开关不能用「有值才真」的解析器。**
- **与 iwara 共用同一副骨架**：种子 IP 池 + 浏览器指纹 + 换 IP 重试，方法名几乎一一对应
  （`resolve_host` / `pick_ip` / `session_for` / `ech_option` / `_call_with_ip_retry`）。
  差别只有两处：ECH 默认开、没有登录态。
  **这正说明方法可复用** —— 换站点时改的是常量与开关，不是骨架。
- **`ech.py` 是 `iwara/ech.py` 的自足副本**（`site_bridge` 的 `check_boundary.py` 禁止站点间
  互相 import）。这是**刻意的重复**，不是债：把一份 7KB 的取配置代码复制一遍，
  换来的是任何一个站点都能单独打包、单独升级。
- **封面有三种规格**（`COVER_TYPES = ("main", "sam", "240x240")`）：接口要给调用方选，
  不要自己拍一个。

## 脆弱点（什么现象说明方法失效了）

- Cloudflare 把这批 anycast 也按 IP 封了 → `edges()` 全失败，报错文案会明确说
  「HTTP/3 需要 UDP:443 出站」这类前置条件。
- CF 停发通用 ECH 配置（`cloudflare-ech.com` 不再可解）→ 全站 502，`_ech_check` 会先红。
- 媒体主机换域名 → 音频 / 封面代理 404，改 `MEDIA_HOST` / `MEDIA_HOSTS` 两处。
- 上游给 `403 + challenge` 页（指纹被识别）→ 升 `curl_cffi`，别改业务逻辑。

## 对应代码

- `asmr_one/client.py` —— 种子池、借道、ECH、指纹、`MEDIA_HOSTS`、`COVER_TYPES`
- `asmr_one/ech.py` —— 取 Cloudflare ECHConfigList（`iwara/ech.py` 的自足副本）
- `asmr_one/config.py` —— `AsmrSettings(ech=True)` 与 `_flag_or_default`
- `asmr_one/envcheck.py` —— 分层自检：依赖 / `api.asmr.one` / 搜索 / ECH

## 修订记录

- 2026-11-09 首版：从各站点的代码与实测注释归纳而成，数字与 IP 沿用当时的实测记录。
