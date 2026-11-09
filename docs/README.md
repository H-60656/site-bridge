# docs/ —— 文档索引

这个目录放**不影响运行**的文档：架构决策记录与实施计划。运行手册在根目录
（[`README.md`](../README.md) / [`INSTALL.md`](../INSTALL.md) / [`DIRECT.md`](../DIRECT.md)），
不在这里。

| 路径 | 内容 | 状态 |
| --- | --- | --- |
| [`aegis/plans/2026-10-08-site-abstraction.md`](aegis/plans/2026-10-08-site-abstraction.md) | 把「一个 pixiv 单体」拆成「框架 `site_bridge/` + 同级接口项目」的分层计划：Site 契约、扩展机制、路由隔离、分享包。含后续加 `asmr_one/` `ehviewer/` `github/` 的落地记录，以及 `pornhub/` 试验站点的整体退役决定（第 17 节） | 已完成 |
| [`aegis/plans/2026-10-17-http-range-resume.md`](aegis/plans/2026-10-17-http-range-resume.md) | 让每个会吐字节的接口都支持 HTTP Range：上游支持的透传、只能整包取的本地切片（`site_bridge/ranges.py`） | 已完成 |
| [`hiwara-fold-in.md`](hiwara-fold-in.md) | 把 `hiwara/`（工具型子项目）纳入整理的记录与后续清单：登记与归属、进版本控制的 470 个文件与行尾/二进制踩坑、`edit/` 为什么不入库、还差的 CI 三项、工具链搬家、以及四条「不建议做」 | 第 0/1 步已完成（登记、入库），CI 三项待补，第 3 步是可选项 |

## 读这些文档前需要知道的两件事

1. **它们是当时的记录，不是现在的说明书。** 计划正文按当时的决定写，后续被推翻的地方都在文首「事后注」里标注了（最主要的一处：2026-10-23 项目改名为 Site Bridge，包名 `pixiv_bridge/` → `site_bridge/`、环境变量前缀 `PIXIV_BRIDGE_*`/`PIXIV_*` → `SITE_BRIDGE_*`/`SITE_*`）。判断「现在是什么样」请以代码与根目录 `README.md` 为准。
2. **计划里提到的站点未必还在。** 站点清单的唯一事实来源是 `scripts/sites.py` 的五个登记处（`SITES` 接口项目 / `EXTENSIONS` 扩展 / `TOOL_PROJECTS` 工具型子项目 / `EXTERNAL_PROJECTS` 独立仓库 / `INFRA_DIRS` 基础设施），`python scripts/check_boundary.py` 会核对它与运行时、与磁盘上真实目录是否一致。

## 往这里加东西的约定

- 文件名用 `日期-主题.md`（`YYYY-MM-DD-`），按目录归档到 `aegis/plans/`。
- 一份计划一个文件，写清楚**当时的约束与取舍理由**（「为什么没选另一个方案」比「选了什么」更值钱）；被后续决定推翻时**不要改正文**，在文首加一段「事后注」并注明日期。
- 新增文件后回来补上本索引的一行。
