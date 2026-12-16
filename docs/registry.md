# 项目根目录怎么登记

这份文档回答一个问题：**在项目根下新建一个目录，该在哪里登记、登记哪些字段、哪些东西不该入库。**

唯一事实来源是 [`scripts/sites.py`](../scripts/sites.py)，不是这份文档 —— 这里的表只是为了
让人能一次看完。两边不一致时以代码为准，`python scripts/check_boundary.py` 会报出来。

## 为什么要有登记这件事

根目录现在有 21 个目录、六类东西：框架、五个接口项目、两个扩展、三个软件子项目、一个共享库、
一个独立仓库、九个基础设施目录。它们的生命周期完全不同 —— 有的随框架一起发版，有的跟着上游
打补丁，有的是别人的仓库，有的只是放工具链的临时目录。

没有登记表的时候，看见一个不认识的名字要想三件事：它从哪来、能不能删、改了要不要跑检查。
这三件事都能靠翻提交记录回答，但每次都要翻。所以规则简化成一条：

> **根目录里出现的每个目录，都必须在 `scripts/sites.py` 里找到归属；没登记就让检查失败。**

`check_boundary.py` 的 `check_projects()` 就是这个规则的实现。反向也查一次，但只对一部分方向
（见 [校验方向](#校验方向哪边会报错)）—— 因为分享包里可能没有 `hiwara/`，别人的机器上可能
没拉 `hiwara-endpoints/`，那些缺席不算错。

## 六个登记处

| 登记处 | 收什么 | 现在有谁 | 进分享包 |
| --- | --- | --- | --- |
| `SITES` | **验证载体**：有 `run.py`、能被框架启动、自带路由的接口项目 | `pixiv` `iwara` `asmr_one` `ehviewer` `github` | 是（各自一个包） |
| `EXTENSIONS` | **扩展**：挂在某个站点上、没有自己的 `run.py` | `novel`（宿 pixiv）、`iwara_web`（宿 iwara） | 是（各自一个包） |
| `SOFTWARE_PROJECTS` | **软件子项目**：把方法做成给人用的软件，不 import 框架 | `hiwara` `asmr_player` `nightread` | 否（另有软件项目包，见下） |
| `SHARED_LIBRARIES` | **共享库**：多个项目复用的通用件，不属于框架 | `dnsrank` | 否 |
| `EXTERNAL_PROJECTS` | **独立仓库**：有自己的 `.git` 与远端，本仓库不跟踪 | `hiwara-endpoints` | 否 |
| `INFRA_DIRS` | **基础设施**：框架包本身、测试、脚本、文档、示例、个人数据、自带动态库、临时目录 | 见 `sites.py` | 部分 |

`SKIP_DIRS` 是另一种东西：`__pycache__`、`node_modules`、`venv`、`dist` 这类**构建产物**，
不登记也不报错 —— 它们按定义就是随时可删的。名单要和 `INFRA_DIRS` 不交叉，`test_structure`
会核对。

### 为什么软件子项目不塞进 `SITES`

`make_share_packages.py` 与 `tests/test_packaging.py` 都断言「分享包数 == `len(SITES) + 4`」。
把一个软件子项目混进 `SITES` 会直接炸掉那条断言 —— 而且它是**对的**：分享包的前提是
「整个文件夹拷过去就能跑」，而 App 源码拷过去也跑不了。同样的道理让共享库、独立仓库各自单独登记。

## 每个登记处的字段

### `SITES` —— 一条 `SiteInfo`

| 字段 | 含义 |
| --- | --- |
| `name` | 项目根下的目录名，也是路由探针里的模块名 |
| `directory` | 目录名（当前都等于 `name`，独立成字段是为了将来允许两者不同） |
| `title` | 人类可读的名字 |
| `version` | 站点自己的版本号（显示在导航页） |
| `extra_modules` | 需要额外装的三方包（如 `curl_cffi`）；`check_boundary` 用它决定失败时提示怎么装 |
| `requirements` | 该站的 `requirements.txt` 相对路径 |
| `files` | 该站必须存在的文件（至少 `run.py`） |
| `token_script` | 取登录凭据的脚本（没有就空着） |
| `method_doc` | **方法卡**路径，`docs/methods/<目录名>.md`，必须真的存在 |

`method_doc` 是「接口项目只是验证载体」这句话的落地：站点验证过的结论要留在卡上，
后续的软件子项目照着卡实现。`check_methods()` 会核对它存在。

### `EXTENSIONS` —— 一条 `ExtensionInfo`

| 字段 | 含义 |
| --- | --- |
| `name` | 目录名，也是配置里 `SITE_BRIDGE_EXTENSIONS` 要写的名字 |
| `host` | 宿主站点的 `name` |
| `title` | 导航页上的名字 |
| `extra_paths` | 该扩展**额外**挂出来的路由集合（与宿主路由的差集必须精确相等） |

### `SOFTWARE_PROJECTS` —— 一条 `SoftwareProjectInfo`

| 字段 | 含义 |
| --- | --- |
| `name` | 项目根下的目录名 |
| `title` | 人类可读的名字 |
| `summary` | 一句话说清它是什么、连接层怎么做的 |
| `upstream` | 上游仓库 URL；**本项目自己维护的留空** |
| `sync_script` | 跟上游的同步脚本；没有就空着 |
| `build_script` | 构建入口（相对项目根）；没有就空着（构建命令写在它自己的 README 里） |
| `doc` | 补充说明文档（通常是它自己的 `README.md`） |
| `uses_methods` | **它消费哪几站的方法**，填 `SITES` 里的 `name`；必须有内容 |

`uses_methods` 不是注解，是登记的一部分：它说明这个 App 到底把哪一站的结论搬进去了。
目前三条分别是 `hiwara → iwara`、`asmr_player → asmr_one`、`nightread → pixiv`。

**软件子项目有自己的项目包**，与分享包是两回事：分享包面向「整个文件夹拷过去就能跑接口」，
项目包面向「按四标准能重新编译出这个版本的安装包」（可复现构建 / 版本可追溯 / 内容最小 /
无敏感信息），由 `scripts/make_project_packages.py` 生成、`make_project_packages.py --check`
在 CI 里验收。往 `SOFTWARE_PROJECTS` 加一条之后，还要在这个脚本的 `NOTES` 里补一份构建清单
（构建命令、工具链要求、锁文件、重物补回步骤）；`validate_all()` 会核对两处是否一一对应，
漏了会直接报错而不是安静地少打一个包。

### `SHARED_LIBRARIES` —— 一条 `SharedLibraryInfo`

| 字段 | 含义 |
| --- | --- |
| `name` | 目录名，也是 `import` 时的包名 |
| `title` / `summary` | 名字与一句话说明 |
| `doc` | 它的 README（契约、用法、以及「将来谁 import 它就得把谁加进分享包」的告示） |

依赖方向是单向的：**共享库只许依赖标准库与三方库；站点与扩展可以 import 共享库；框架不 import 它。**
`check_imports()` 两个方向都查。

### `EXTERNAL_PROJECTS` — 一条 `ExternalProjectInfo`

| 字段 | 含义 |
| --- | --- |
| `name` | 目录名（本仓库不跟踪，只登记） |
| `title` / `summary` | 名字与一句话说明 |
| `upstream` | 它的远端 |
| `consumed_by` | 谁在用它的产物（必须是已登记的目录名） |

### `INFRA_DIRS` —— 一个 `{目录名: 为什么在这里}` 字典

被框架、脚本、测试、文档使用，或者纯粹是本机的东西（`data/` 个人数据、`openssl-libs/` 自带
动态库、`_scratch/` 工具链、`_tmp_tests/` 测试临时目录）。理由会出现在归属检查的汇总里，
所以写清楚比写短重要。

## 新增一个目录的四步

1. **先决定它属于哪一类。** 问三句：
   - 有 `run.py`、能被 `python -m site_bridge` 启动、要写一张方法卡？→ `SITES`（验证载体）
   - 挂在某个站点上、只加页面或接口、没有自己的入口？→ `EXTENSIONS`
   - 做成给人用的软件（App / 桌面端 / 脚本工具）？→ `SOFTWARE_PROJECTS`
   - 被多个项目复用的通用件？→ `SHARED_LIBRARIES`
   - 别人维护的仓库，本仓库只引用它的产物？→ `EXTERNAL_PROJECTS`
   - 以上都不是，只是框架/脚本/测试/文档的一部分，或者本机临时产物？→ `INFRA_DIRS`
2. **在 `scripts/sites.py` 里补一条**，字段按上表填满。
3. **跑 `python scripts/check_boundary.py`。** 它会告诉你还缺什么（目录不存在、方法卡不在、
   `uses_methods` 写了不存在的站点、扩展的路由差集对不上……）。
4. **决定哪些文件不入库**（见下一节），写进 `.gitignore` 并把理由写成注释。

登记完不等于「纳入整理」完成：要不要挂 CI、要不要写方法卡、要不要进分享包、要不要做项目包，各自另有判断。
`SOFTWARE_PROJECTS` 那类的「项目包」判断见上一节末尾。

## 入库之前先问三件事

这三条都是从真实踩坑里总结的，顺序别换：

1. **它有没有密钥？** 签名私钥与密码文件一律不入库。现有的四处都在 `.gitignore` 里：
   `hiwara/src-tauri/gen/android/android.keystore`、`hiwara/src-tauri/gen/android/keystore.properties`、
   `nightread/nightread-release.jks`、`nightread/keystore.properties`。
2. **它是不是生成物？** 预编译库、构建缓存、构建日志都不入。四个例子：
   - `hiwara/edit/`（55 个 `.ai` / `.psd`，56.7 MB）：与上游逐字节一致、补丁不涉及、代码不引用；
   - `asmr_player/app/src/main/cpp/libs/`（`libcrypto.a` 31 MB + `libssl.a` 11 MB）：照 README 重编；
   - `nightread/app/src/main/jniLibs/`（三个 `.so` 共 7.9 MB）：`libssl`/`libcrypto` 与
     `openssl-libs/android-arm64/` 逐字节相同，`libnovelcrypto.so` 用 README 里那条 clang 命令重编；
   - 构建日志与 `app/.cxx/`、`build/`、`.gradle/`：`asmr_player/*.log`、`asmr_player/app/.cxx/` 等。
3. **它是不是别人的东西？** 有自己 `.git` 与远端的仓库不并进来（`hiwara-endpoints/`），
   源包 zip 之类能重取的也不留（`夜读Pixiv_*_src.zip`）。

**二进制文件要显式钉住。** Git 只按「前 8000 字节里有没有 NUL」猜文本：`hiwara/edit/*.ai`
首个 NUL 在 44849 字节处，`logo_1.0.ai` 与 `logo-circle_1.0.ai` 前 8000 字节干脆没有 NUL ——
被判成文本后 `core.autocrlf=true` 会把 823 个 CRLF 改写成 LF，22 MB 的稿子当场损坏。
所以 [`.gitattributes`](../.gitattributes) 里把 `.ai`/`.psd`/`.xmind`/`.jar`/`.ttf`/`.icns`/`.ico`/
`.jpg`/`.gif` 钉成 `binary`，并把 `*.patch` 钉成 `text eol=lf`（上游补丁靠 LF 比对）。

## 校验方向：哪边会报错

| 方向 | 查不查 | 为什么 |
| --- | --- | --- |
| 根目录出现未登记的目录 | **查** | 这是规则本身 |
| `SITES` / `EXTENSIONS` 登记的目录不存在 | **查** | 分享包里一定有它们，缺了说明登记表过时 |
| `SOFTWARE_PROJECTS` / `EXTERNAL_PROJECTS` 的目录不存在 | **不查** | 分享包里没有它们，别人 clone 只跑接口时也可能不拉 |
| 登记的 `sync_script` / `build_script` / `doc` 路径不存在（目录在时） | **查** | 目录在就说明这是完整检出，路径写错要立刻暴露 |
| 站点没有 `method_doc`、卡不在盘上 | **查** | 方法层是交付物，断一头就是断这条链 |
| 卡存在但没有软件子项目在用它 | **不查** | 卡片可以暂时没人消费 |
| 软件子项目没有项目包构建清单（`NOTES` 缺条目） | **查** | 否则会安静地少打一个包（`make_project_packages.py --check`） |
| 项目包里的版本号与权威文件不一致、或混进凭据 | **查** | 这是项目包四标准里的两条（同上脚本） |
| `SKIP_DIRS` 与 `INFRA_DIRS` 重叠 | **查** | 重叠说明这个目录的身份说不清 |

失败时的文案都写得比较长，因为目标是「看见就知道该改哪个文件」：

```
[FAIL] 根目录的 foo/ 没有归属：它既不在 SITES / EXTENSIONS / SOFTWARE_PROJECTS /
       SHARED_LIBRARIES / EXTERNAL_PROJECTS 里，也不在 INFRA_DIRS 里。
       选一个登记处补上（scripts/sites.py），或确认它是临时产物该删掉
```

## 一个目录可以换类

登记不是终身的。`hiwara/` 走的路线是「独立仓库 → 软件子项目」；将来如果某个软件子项目
需要亲自验证链路，它可以另外补一个 `SITES` 条目做验证载体 —— 但**软件子项目不需要为了
被登记而变成接口项目**，两类的落点不同。

反过来，一个 `SITES` 条目要是哪天只剩接口、没有软件在用它验证的东西，那么它该被重新审视：
是方法还有效只是暂时没人用，还是这张卡该跟站点一起退役。这个问题没有自动检查，只能人来判断。
