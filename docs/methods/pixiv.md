# Pixiv（`pixiv/`）方法卡

**阻塞形态**：TLS ClientHello 里的明文 SNI 被阻断（`app-api.pixiv.net` 一握手就 RST），
同时本地 DNS 对它给出污染答案。应用层另有两道墙：请求签名与 OAuth 令牌。

**这一站的特殊性**：它是唯一一个「链路手段要自己写传输层」的站点 —— 因为要拿到
「握手时不发 SNI」和「握手时发加密 SNI」，Python 标准 `ssl` 与 `httpx` 都做不到。

## 四层各做了什么

| 层 | 现象 | 手段 | 可复用的结论 |
| --- | --- | --- | --- |
| ① DNS | 系统解析给污染答案；但直连模式下**不用**解析结果 | 内置源站 IP 池 `pixiv/hoster.py`：`PIXIV_API_IPS` / `PIXIV_OAUTH_IPS` / `PIXIV_IMAGE_IPS`，可用 `PIXIV_API_IPS` 等环境变量覆盖 | **DNS 污染不等于站点不可达**。只要有一份可用的源站 IP 表，DNS 这一层可以整个绕过。注意 IP 会死：`hoster.py` 注释记录了「210.140.92.x / 210.209.84.x 段经全网段扫描已确认无任何存活主机」 |
| ② IP | 源站 IP 可用 | 逐 IP 回退（`sni_client.request(ips=...)` 里 `for ip in candidates` 逐个试，全失败才抛 `SniConnectError`） | 回退要**串行试并收集每个 IP 的子错误**，报错里带全部 `ip: 异常类名`，否则「全挂了」这个结论没法定位到具体哪台 |
| ③ TLS | 带 SNI 就 RST | 两条路：**无 SNI 握手**（`pixiv/sni_client.py`，`server_hostname=None` + 手工补 `Host` 头）；或 **ECH**（`pixiv/ech_client.py`，ctypes 调 OpenSSL 4.0+ 的 `SSL_set1_ech_config_list`）。配置里 ECH 优先 | ① 无 SNI 的代价是**证书校验没法做**（`verify_mode = CERT_NONE`），只适合「我知道对面是谁」的固定上游；② ECH 能同时保住 SNI 隐私与证书校验，**更可靠**，所以优先级更高；③ 判断「ECH 通道是否成立」的正确判据是**任意 HTTP 状态码都算成功**（400 说明 Pixiv 在应答未认证请求，说明加密 SNI 的通道已经建起来），把判据定成 200 会把成功当失败 |
| ④ 应用 | 缺签名 / 缺令牌都 401 | `pixiv/api.py:_signed_headers()`：`X-Client-Time` = `%Y-%m-%dT%H:%M:%S+00:00` 的 UTC 时间，`X-Client-Hash` = `md5(时间 + 盐)`；再叠 `Authorization: Bearer <access_token>`（`pixiv/oauth.py` 自动刷新并落盘） | 签名是**纯函数 + 固定盐**，逆向一次就能长期复用；令牌才是会过期的东西，所以两者要分开处理（签名每次算，令牌带刷新与持久化） |

## 结论里哪些可复用

- **「无 SNI 握手 + 手工补 Host」是一个通用手段**，任何被 SNI 阻断的站点都值得第一个试它。
  实现只有 165 行（`pixiv/sni_client.py`），三处坑都写在注释里：
  ① HTTP/1.1 必须带 `Host`（RFC 7230 §5.4），无 SNI 时它是服务端识别域名的唯一依据；
  ② 头部必须以空行结束（RFC 9112 §2.1），少这个 CRLF 服务端会一直等头部结束；
  ③ 传进来的是**完整 URL** 时要取 `parsed.query`（翻页的 `offset` 在 query 里，只取 path
     会让第二页与第一页一模一样，而且只有直连/ECH 传输会踩 —— httpx 那条路自己解析 URL）。
- **ECH 的配置来自 DoH**：`ECH_CONFIG_NAMES = ("cloudflare-ech.com", "crypto.cloudflare.com")`，
  缓存 `ECH_CONFIG_TTL = 1800.0` 秒。ECH 只对**在 Cloudflare 后面**的主机有效，
  且必须连 CF 边缘 IP（`PIXIV_ECH_IPS`），拿 pixiv 自己的源站 IP 去解 ECH 不会成功。
- **动态库要自带**：OpenSSL 4.0+ 才有 `SSL_set1_ech_config_list`，
  所以 `openssl-libs/<平台>-<架构>/` 随仓库带（`win32-amd64` 4.0.2 / `android-arm64` 4.0.3），
  `find_library_pair()` 按平台标签挑目录。
- **参数编码要对齐**：`_encode_pairs()` 把布尔转小写 `true/false`、`None` 直接省略，
  因为 `urllib` 默认把 `True` 编成 `"True"`、把 `None` 编成 `"None"`，而 Pixiv 对这两个
  字面量都返回 400（正文空）。**自写传输层时最容易漏的就是这一类「库帮你做了的小事」。**

## 脆弱点（什么现象说明方法失效了）

- 源站 IP 全段失效 → `sni_client` 报 `无 SNI 直连失败: <每个 IP 的异常>`；此时去 PixEz
  上游拿新 IP 表，别自己扫。
- Cloudflare 换了 ECH 配置分发方式 → `fetch_ech_config` 拿不到 → `EchUnavailable`。
- 应用层改版（签名盐、client_id/secret、端点路径）→ 401/403 且正文为空；
  `pixiv/config.py` 里那几个常量（`DEFAULT_CLIENT_ID` / `DEFAULT_HASH_SALT` /
  `APP_VERSION`）来源都注在上游换版时需要一起更新的地方。
- **上游回 200 但正文是 HTML**（网关拦截页 / 改版）→ 不能当 JSON 解析。
  `pixiv/api.py:356-367` 对 200 分支单独兜了 `ValueError`，翻成 `PixivApiError(502)`，
  否则裸 `resp.json()` 抛的 `JSONDecodeError` 会逃成 500。

## 对应代码

- `pixiv/sni_client.py` —— 无 SNI 传输层
- `pixiv/ech_client.py` —— ECH 传输层（DoH 取配置 + ctypes 驱动 libssl + 自带动态库）
- `pixiv/hoster.py` —— 三组源站 IP 池与 ECH 目标 IP
- `pixiv/api.py` —— 签名、令牌、四种传输的分派（`proxy` → `ech` → `bypass_sni` → 普通 httpx）
- `pixiv/envcheck.py` —— 分层自检：`network()` / `ech_transport()` / `proxy_transport()`

## 修订记录

- 2026-11-09 首版：从各站点的代码与实测注释归纳而成，数字与 IP 沿用当时的实测记录。
