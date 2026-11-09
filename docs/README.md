# docs/ —— 文档索引

这个目录放**不影响运行**的文档：方法卡、架构决策记录与实施计划。运行手册在根目录
（[`README.md`](../README.md) / [`INSTALL.md`](../INSTALL.md) / [`DIRECT.md`](../DIRECT.md)），
不在这里。

## 方法层：一站一张卡

接口项目不是最终形态，它是**方法的验证载体**。验证留下的结论就写在
[`methods/`](methods/README.md) 里 —— 一张站卡一个站点，说清这一站的阻塞形态、四层
（DNS / IP / TLS / 应用）各做了什么、哪些结论能搬到别的站点、哪一段最脆。后续的
软件子项目照着卡片实现，不读代码也能知道该怎么做。

| 路径 | 站点 | 阻塞形态一句话 |
| --- | --- | --- |
| [`methods/pixiv.md`](methods/pixiv.md) | Pixiv | 明文 SNI 阻断 + DNS 污染 + 应用层签名与 OAuth，唯一要自己写传输层的一站 |
| [`methods/iwara.md`](methods/iwara.md) | iwara.tv | DNS 污染 + Cloudflare 反爬挑战，种子 IP 池 + 浏览器指纹必须同时用 |
| [`methods/asmr_one.md`](methods/asmr_one.md) | asmr.one | Cloudflare 边缘 IP 级阻断，ECH 是必需项不是可选项 |
| [`methods/ehviewer.md`](methods/ehviewer.md) | E-Hentai | 按 TLS ClientHello 明文 SNI 封锁、与 IP 无关，只能强制 HTTP/3 |
| [`methods/github.md`](methods/github.md) | GitHub | 四道关一道都没设，真正的墙是配额（对照组） |

## 软件子项目：方法最后落到的地方

接口项目是验证载体，**软件子项目才是落点**：它们消费上面验证过的结论，做成给人用的软件，
不 import 框架、不挂路由、不进分享包。登记在 `scripts/sites.py` 的 `SOFTWARE_PROJECTS`，
用 `uses_methods` 说清消费哪几站的方法 —— `check_boundary.py` 会核对那几站真的登记过、
方法卡也真的在。

| 目录 | 是什么 | 消费方法 | 文档 |
| --- | --- | --- | --- |
| [`../hiwara/`](../hiwara/README-site-bridge.md) | Tauri Android 客户端（iwara.tv） | `iwara` —— 种子 IP 池 + 探测换 IP、浏览器 TLS 指纹、边缘主机快照 | [`hiwara-fold-in.md`](hiwara-fold-in.md)（整理记录）+ `hiwara/README-site-bridge.md`（构建） |
| [`../asmr_player/`](../asmr_player/README.md) | ASMR 播放器 Android 客户端（asmr.one） | `asmr_one` —— ECH 是必需项、借道别的 CF anycast、裸 TCP 探可达再换 IP、媒体字节在另一台主机 | `asmr_player/README.md`（构建 / 已知限制 / 变更日志） |

两者的构建环境与已知限制都写在自己的 README 里，不在这个目录重复。

## 计划与记录

| 路径 | 内容 | 状态 |
| --- | --- | --- |
| [`aegis/plans/2026-10-08-site-abstraction.md`](aegis/plans/2026-10-08-site-abstraction.md) | 把「一个 pixiv 单体」拆成「框架 `site_bridge/` + 同级接口项目」的分层计划：Site 契约、扩展机制、路由隔离、分享包。含后续加 `asmr_one/` `ehviewer/` `github/` 的落地记录，以及 `pornhub/` 试验站点的整体退役决定（第 17 节） | 已完成 |
| [`aegis/plans/2026-10-17-http-range-resume.md`](aegis/plans/2026-10-17-http-range-resume.md) | 让每个会吐字节的接口都支持 HTTP Range：上游支持的透传、只能整包取的本地切片（`site_bridge/ranges.py`） | 已完成 |
| [`hiwara-fold-in.md`](hiwara-fold-in.md) | 把 `hiwara/`（软件子项目）纳入整理的记录与后续清单：登记与归属、进版本控制的 470 个文件与行尾/二进制踩坑、`edit/` 为什么不入库、还差的 CI 三项、工具链搬家、以及四条「不建议做」 | 第 0/1 步已完成（登记、入库），CI 三项待补，第 3 步是可选项 |

## 读这些文档前需要知道的两件事

1. **它们是当时的记录，不是现在的说明书。** 计划正文按当时的决定写，后续被推翻的地方都在文首「事后注」里标注了（最主要的两处：2026-10-23 项目改名为 Site Bridge，包名 `pixiv_bridge/` → `site_bridge/`、环境变量前缀 `PIXIV_BRIDGE_*`/`PIXIV_*` → `SITE_BRIDGE_*`/`SITE_*`；2026-11-09 定位从「多站点接口网关」改为「直连方法的验证载体」，接口项目从此是手段不是终点，原 `TOOL_PROJECTS`（工具型子项目）随改名 `SOFTWARE_PROJECTS`（软件子项目）并加了 `uses_methods`）。判断「现在是什么样」请以代码与根目录 `README.md` 为准。
2. **计划里提到的站点未必还在。** 站点清单的唯一事实来源是 `scripts/sites.py` 的五个登记处（`SITES` 验证载体 / `EXTENSIONS` 扩展 / `SOFTWARE_PROJECTS` 软件子项目 / `EXTERNAL_PROJECTS` 独立仓库 / `INFRA_DIRS` 基础设施），`python scripts/check_boundary.py` 会核对它与运行时、与磁盘上真实目录是否一致，还会核对每个站点的方法卡是否存在。

## 往这里加东西的约定

- 文件名用 `日期-主题.md`（`YYYY-MM-DD-`），按目录归档到 `aegis/plans/`。
- 一份计划一个文件，写清楚**当时的约束与取舍理由**（「为什么没选另一个方案」比「选了什么」更值钱）；被后续决定推翻时**不要改正文**，在文首加一段「事后注」并注明日期。
- 新增文件后回来补上本索引的一行。
- 方法卡不按日期归档（它不是记录，是**当前有效的结论**）：写 `methods/<站点目录名>.md`，被新实测推翻时直接改正文，并把「上一版错在哪、什么时候发现」写进文末的「修订记录」。数字与 IP 一律带实测日期。
