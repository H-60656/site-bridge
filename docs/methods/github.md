# GitHub（`github/`）方法卡

**阻塞形态**：**链路一道关都没设** —— `api.github.com` 直连就通，四层手段一个都不用。
真正的墙是**配额**：匿名 60 次/小时（`core`），搜索 10 次/小时（`search`），两本账分开计。

**这一站的特殊性**：它是**对照组**。留着它的最大价值是证明「不是所有站点都需要直连手段」——
以及证明「把配额当一等公民」也是一套要写代码的方法。

## 四层各做了什么

| 层 | 现象 | 手段 | 可复用的结论 |
| --- | --- | --- | --- |
| ① DNS | 正常 | 什么都不做 | **先测再动手**：不是每个「要爬的站点」都值得上 IP 池 |
| ② IP | 换 IP 无意义，但**换出口有意义** | 什么都不做，反而显式 `trust_env=False` | 实测同一时刻同一个 `/rate_limit`：**直连剩 56 次，经本机代理剩 0 次**。代理出口往往和一堆人共用配额，比直连更差 |
| ③ TLS | 正常 | 只写 `User-Agent` 与 `Accept` 版本头，不伪造指纹 | 「要写版本头」不等于「要伪造指纹」：GitHub 要求 UA，但不做 TLS 指纹判定 |
| ④ 应用 | `403` 有两种完全不同的含义 | 用 `x-ratelimit-remaining` + 正文 `message` 横判，翻成 `GithubRateLimitError`（429）与 `GithubForbiddenError`（403）两个不同异常；再用 `site_bridge.rate_limit.RateLimiter` 按预算配速（未认证 1 次/分钟），**见底就在本地拒绝，不打上游** | ① **同一个状态码可能有两种病**，必须找第二个信号才能分开；② 配额是「会被自己用完的稀缺资源」，要**记账**（`buckets` 按 `x-ratelimit-resource` 分桶），而不是失败后重试；③ 主动拒绝比被动 403 好：本地就知道「现在不能打」，不用等一个往返 |

## 结论里哪些可复用

- **「配额也是一道墙」**：链路全通但用不了，是另一种封锁形态。它的解法不是网络手段，
  而是**预算管理 + 语义区分 + 报错可读**。这套东西任何「有限免费额度」的上游都适用。
- **路径边界是真实的漏洞面**：`clean_repo_path` 拒绝 `..` 穿越与 `?`/`#` 注入 ——
  因为 `contents` 接口把 `path` **直拼**上游 URL，`..` 能爬出 `/contents` 打到
  `/rate_limit`、`/user/emails` 这类别的端点。
  **凡是「客户端自己拼上游 URL」的地方，都要做一次规范化。**
- **「重依赖不进根清单」的对照组**：`pixiv` / `iwara` / `asmr_one` / `ehviewer` 都要额外依赖，
  只有 github 不需要 —— 它的存在证明 `requirements.txt` 里的三项是**框架的最小集**，
  站点额外依赖该放各自目录（见 `DIRECT.md` 第 6 节「工程取舍」）。
- **`trust_env=False` 要显式写**：不写的话，机器上恰好设了 `HTTP_PROXY` 就会静默走代理，
  配额立刻被别人吃掉。**「不走代理」这个决定必须在代码里写出来，不能靠环境干净。**

## 脆弱点（什么现象说明方法失效了）

- 配额口径变化（匿名 60 → 别的数）→ `ANONYMOUS_BUDGET` / `AUTHENTICATED_BUDGET` 要跟着改，
  且 `_refuse_when_exhausted` 的本地拒绝阈值要一起改。
- 新增 `x-ratelimit-resource` 类别 → 分桶逻辑自动适应（`buckets` 是字典），
  但文档里「几本账」的说法要更新。
- 上游要求更强指纹 → 这一站是唯一「加指纹零成本」的地方（因为它本来就不做判定）。
- API 版本 / 字段改名 → 字段归一化函数（`normalize_repo` / `normalize_user` / …）是唯一改点。

## 对应代码

- `github/client.py` —— 配额账本、语义区分、路径规范化、`trust_env=False`
- `github/config.py` —— `GithubSettings(token, api_url, per_page)` + `authenticated`
- `github/envcheck.py` —— 自检：依赖 / 接口 / 搜索
- `site_bridge/rate_limit.py` —— 令牌桶限流（框架提供，本站点是它的主要消费者）

## 修订记录

- 2026-11-09 首版：从各站点的代码与实测注释归纳而成，数字与 IP 沿用当时的实测记录。
