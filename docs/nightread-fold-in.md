# 把 `nightread/` 纳入整理的记录

> **本文是历史记录。** 2026-12-16 起 `nightread/` 已拆成独立的公开仓库
> [`H-60656/nightread`](https://github.com/H-60656/nightread)：源码、`jniLibs` 预编译 `.so`、
> 签名材料与构建说明都归那个仓库管，本仓库只在 `scripts/sites.py` 的 `EXTERNAL_PROJECTS`
> 里留一条登记，`.gitignore` 排除 `nightread/` 整目录。下面写的「登记在 `SOFTWARE_PROJECTS`」
> 「本仓库是它唯一的版本历史」等描述都是拆仓之前的状态。

`nightread/`（夜读 Pixiv，`com.nightread.pixiv` 1.0.93）是**软件子项目**：登记在
`scripts/sites.py` 的 `SOFTWARE_PROJECTS` 里（`uses_methods=("pixiv",)` —— 它把 pixiv
那一站验证过的「DoH 拿 ECH 配置 + 固定 IP 池 / 只协商 TLS 1.3 并下发 ECH / 错误码 3 就作废
配置重取 / 直连与内置层并发赛跑」搬进了 App），进 `python scripts/check_boundary.py` 的
「根目录归属」与「方法层」两项检查，但不进 `SITES`、不打进分享包、没有 Python 侧依赖。

和 `hiwara/` 的区别在归属形态：它**不是**上游仓库的镜像，也没有同步脚本 —— 源码从哪里来
就是从哪里来（一个 `夜读Pixiv_v1.0.93_src.zip`），本仓库是它唯一的版本历史。所以
`upstream` 与 `sync_script` 都空着，`build_script` 指向本项目补的 `nightread/gradlew`。

**用户明确要求「不需要构建，构建会在其他地方进行」**，所以 1.0.67 那次纳入到「源码进版本
控制 + 能被别人照文档构建」为止：本机当时没有 ANDROID_HOME / gradle / kotlinc，一次都没
编译过，所有改动都只做了静态审查。

1.0.88 同步那次补上了本机工具链（`_scratch/gradle-home` + 本机 JDK 21 + SDK 36），
`./gradlew :app:assembleDebug` 实跑通过、产出 `app-debug.apk` 20.72 MB，所以那一版是
**编译验证过**的；1.0.93 同步时同一套环境再跑一次（见第 3 节末尾）。

## 0. 前提条件（已就位）

- ✅ `scripts/sites.py` 的 `SOFTWARE_PROJECTS` 里有 `nightread` 一条，`title` / `summary` /
  `build_script` / `doc` / `uses_methods` 都指向真实位置，`uses_methods=("pixiv",)` 指向已
  登记的那张方法卡（[`methods/pixiv.md`](methods/pixiv.md)）。
- ✅ `scripts/check_boundary.py` 的 `check_projects()` 要求根目录每个目录都有归属 ——
  `nightread/` 登记之后，根目录再冒出新目录仍然会直接失败。
- ✅ `tests/test_structure.py` 的软件子项目断言从「hiwara 与 asmr_player 两个」扩成三个
  （`set(names) == {"hiwara", "asmr_player", "nightread"}`）—— 那一行是硬编码的名字集合，
  新增子项目时最容易漏掉，改完记得跑 `python -m unittest discover -s tests`。
- ✅ `.gitignore` 已挡掉重物与密钥（见第 2 节），`.dockerignore` 把这个目录排除出镜像上下文。

## 1. 让 `nightread/` 进版本控制（已完成）

`git ls-files nightread` 现在是 **76 个文件**（1.0.93 源码包 79 个，减去三个不入库的 `.so`）：
79 − 3 = 76。1.0.93 起源码包自己带了 gradle wrapper 四个文件与 `native/CMakeLists.txt`，
不再需要本项目补；签名材料也不在包里。`git status --short --ignored=matching nightread`
里的 `!!` 只剩 `jniLibs/`、`keystore.properties`、`nightread-release.jks`、`local.properties`
与三个构建产物目录，正是该挡的那几样。

判断标准与 `hiwara/` 那条一样：`git status --ignored=matching` 里 `nightread/` 名下只剩
生成物。**`git add -An` 不要接管道**（`| Measure-Object`、`> file 2>&1` 都会撞上本机命名
管道被拒，报 `ResourceUnavailable: 程序'git.exe'运行失败`），直接跑就能看到清单。

### 入库前钉住的三件事

1. **三个 `.so` 不入库**（`nightread/app/src/main/jniLibs/`）：`libssl.so`（1.2 MB）与
   `libcrypto.so`（6.5 MB）已核对与仓库 `openssl-libs/android-arm64/` 下的同名文件
   **逐字节相同**（SHA256 `1FFD2483…758B` / `29E34923…E4D6`），在仓库里存两份没有意义；
   `libnovelcrypto.so`（67 KB）是 `native/novelcrypto.c` 的编译产物，一条 clang 命令就能
   重编（命令在 `nightread/README.md` 的「构建」一节，`native/CMakeLists.txt` 是同一件事
   的 CMake 版本）。
2. **签名材料不入库**：`nightread/keystore.properties` 里是 `storePassword=<已脱敏>` /
   `keyPassword=<已脱敏>` / `keyAlias=nightread` **明文**，同目录还躺着
   `nightread-release.jks`。这两样一旦入库，任何拿到仓库的人都能签出一个 Android 会当作
   「更新」接受的恶意 APK，而这个 App 里存着 pixiv 的 OAuth token。**那份 keystore 的口令
   已经随源码包外泄过，即便不解包也知道** —— 重新分发前必须换 key，README 里原本那句
   「自行分发前请更换 keystore」现在是硬要求。
3. **行尾与二进制**：`assets/cacert.pem`（196 KB 信任库）与 `.jks` 都不能被 `core.autocrlf`
   改写，根 `.gitattributes` 补了 `*.pem` / `*.jks` / `*.keystore` 三条 `binary`（`.so`
   早已钉过，那三个文件本来也不入库）。

### 为什么源码包本身不入库

`夜读Pixiv_v1.0.93_src.zip`（3.4 MB）解开就是 `nightread/` 的全部内容，`nightread/` 目录
与它逐文件相同。留着等于让 git 历史背一份完全重复的快照，所以 `.gitignore` 里挡了
`夜读Pixiv_*_src.zip`（这条规则没锚目录，将来版本号变了也照样生效）。

## 2. 入库时一并修掉的缺陷

原始 1.0.67 源码包里有一批能定位到具体行、能说清后果的缺陷。按「不改行为、只修明确的错」的
原则挑着改。这些改动当时是纯静态的（本机不能编译）；1.0.88 与 1.0.93 同步时逐条复查过，
**全部仍在上游源码里**（上游把它们带走了），并且这两版都在本机编过 Android debug 包，所以至少「能编译」
这条已经过了 —— 但仍然**没有一条经过运行时复现验证**：

| 类别 | 位置 | 修了什么 |
| --- | --- | --- |
| 封面全挂 | `core/Container.kt` 的 `sizedUrl` / `originalUrl` | API 返回的 `image_urls.medium` 本身就带 `/c/540x540_70/` 段，原来直接拼新的尺寸段得到 `/c/480x480_70/c/540x540_70/img-master/…` → 404。改成先剥前缀与尺寸段（只在剥完紧跟 `img-master` 时才剥，不吃真实 `c/` 目录） |
| 并发崩溃 | `net/HttpCache.kt` 的内存表 | 是 `LinkedHashMap(accessOrder=true)`，`get` 也改链表，而调用来自 UI 协程 / NanoHTTPD 线程 / 下载器多处且全无同步 → 可能 CME 或死循环。所有访问收进 `synchronized(memory)` 的 `memoryGet` / `memoryPut` / `memoryRemove` |
| 取消被吞 | `net/Router.kt` | `runCatching{}.getOrElse{}` 把 `CancellationException` 包成 `HttpException`，赛跑里 cancel 掉的那一路会继续跑完。先重抛取消异常；顺手把 AUTO 模式的直连预算从 2.5 s 提到 10 s（原值让弱网下直连必被判失败，与 README「直连先发」不符） |
| 死分支 | `net/Doh.kt` | 兜底 ECH 配置在判 `options.isEmpty()` **之前**就加进去了，于是「只有兜底配置」这个状态永远不可达，ERROR_CODE 3 的重试路径白跑一轮 |
| 假的刷新 | `net/Doh.kt` + `core/Container.kt` | `refreshImageIp()` 调 `doh.resolve()`，而后者开头命中静态 IP 池就直接返回 → 这个「动态刷新」永远拿不到新 IP。给 `resolve` 加 `force` 参数跳过短路，并把泄漏的 `CoroutineScope` 换成 `appScope` |
| 端口写坏只能清数据 | `core/AppSettings.kt` | `bridgePort` 无范围校验，写进 0 / >65535 之后 `NanoHTTPD.start()` 抛异常只记日志，用户在 UI 里改不回来。setter 加 `coerceIn(1024, 65535)` |
| 死设置 | `MainActivity.kt` + `ui/AdvancedSettingsScreen.kt` | `autoStartBridge` 定义了却没人读，启动服务是无条件的。改成读这个开关，并在高级设置里补上对应的开关（否则关掉之后再也没入口打开） |
| 过期 token 复用 | `net/OAuth.kt` | 刷新时网络异常直接 `return settings.accessToken`（同一枚已过期的），重试必然再 401；手动贴 token 的退化路径把坏的 refresh_token 留在 prefs 里，`loggedIn` 从此为真。网络异常返回 null，退化前先清 refreshToken；顺手删掉没被调用的 `tokenError()` |
| 旧根证书永不更新 | `net/EchNative.kt` | `copyAsset` 只在文件不存在或长度为 0 时拷贝，APK 升级换了 `assets/cacert.pem` 也不会覆盖。改成按「版本号/资产长度」写 marker 文件判断 |
| 400 MB 上限永不生效 | `data/ImageStore.kt` | `trim()` 里先判总数再判时限，删到 7 天以内的就不动了，实际上限是无界。改成两轮：先删 7 天以上的，仍超限再删更新的 |
| 离线插图被整批误删 | `data/OfflineCache.kt` | 记录用的键是 `ImageStore.hash(url)`，磁盘文件名用的键是另一个（带尺寸段规范化），所以 `cleanup(remainingRefs())` 认为「没有被引用」→ 删掉全部离线插图。统一到 `ImageStore.keyOf()` |
| 重复下载同章 | `data/DownloadManager.kt` + `data/Stores.kt` | `start()` 的 check-then-act 不在锁里、`nextPending()` 把 `running` 也算待办 → 同一章被多个 worker 处理。加锁并把残留 `running` 行放回 `pending`；`fetchImage` 里的 `runBlocking` 改成 `suspend` |
| 索引表并发 | `data/SafArchive.kt` | `BookIndex` 的三张 `HashMap` 被多线程读写（`@Volatile` 只保证引用可见）。换 `ConcurrentHashMap`，封面从 `HashMap` 里「随便挑一个」改成确定的 `coverIdOf()` 顺序 |
| 删除用户自己的东西 | `data/SafArchive.kt` | `pruneEmpty()` 会删任何空目录（包括用户在下载目录里自建的）；`dedupeLevel()` 不管 `moveDocument` 结果就直接删源目录（移动失败 = 数据丢失）。限定受管目录名，移动失败就保留源目录 |
| EPUB3 不合规 | `export/EpubExporter.kt` | 插图下载完不进 `content.opf` 的 manifest（EPUB3 校验报 RSC-012，严格阅读器丢掉全部插图）、缺 `dcterms:modified`、整本导出在主线程跑。改成先落临时目录再写 zip、补 manifest 与 `dcterms:modified`、整个函数 `withContext(Dispatchers.IO)` |
| 阅读进度写反 | `ui/ReaderScreen.kt` | 恢复进度的 job 用屏幕级 `scope.launch`，换章不取消 → 新章被滚到旧比例并把 `positionReady` 提前置真，`persist()` 随后把 ratio≈0 写回去覆盖已存进度；离线只缓存了部分章节时把子集当整系列存（`chapter_index=1/3` 而不是 `6/20`）。改成可取消的 `restoreJob` + 绝对章节号映射 |
| 列表崩溃 | `ui/ReaderScreen.kt` | `items(blocks.size) { blocks[it] }` 对整批替换的列表用不稳定索引，换章时 `IndexOutOfBoundsException`。改 `itemsIndexed(blocks)` |
| 设置开关像是死的 | `ui/ReaderScreen.kt` + `ui/SettingsScreen.kt` | 阅读设置面板直接读写 SharedPreferences 而非 Compose state，点开关只落盘不重组；主题切换只靠 `(context as? Activity)?.recreate()`，context 是 `ContextThemeWrapper` 时 cast 失败、设置存了界面不变。改成 state + 落盘、沿 `ContextWrapper.baseContext` 找 Activity，找不到就提示「重启后生效」 |
| 主线程 IO | `ui/DiscoverScreen.kt` / `ui/DownloadsScreen.kt` / `ui/AdvancedSettingsScreen.kt` / `ui/DetailScreen.kt` / `ui/ShelfScreen.kt` / `ui/ReaderScreen.kt` | 逐行 `rawQuery` 查阅读进度、组合期递归遍历四棵缓存树、主线程读整本 epub 再落盘、换章时两次 SQLite 查询（`absoluteMapFor`）全在 `Main.immediate` 上。全部挪进 `withContext(Dispatchers.IO)` 或一次算成 `Map`；尺寸统计的触发器从「`LaunchedEffect(Unit)` + `ON_RESUME` 双份」改成 1 秒去重 |
| 泄漏 | `ui/LoginScreen.kt` | `AndroidView` 里的 WebView 从不 `destroy()`，离开登录页就泄漏一个带 Activity context 与 pixiv 会话的实例。补 `onRelease` |
| 无防抖 | `ui/SearchScreen.kt` | 每次按键起一个补全协程且不取消，慢响应覆盖新结果。改成先 cancel + `delay(250)` |
| 重复渲染 | `ui/DetailScreen.kt` | 同一份章节目录渲染两次（第二份在 `verticalScroll` 里急切组合，200 章 = 400 行）。删掉第二份 |
| 预取错位 | `ui/ShelfScreen.kt` | 把 LazyColumn 的 item 下标当 `groups` 下标用（列表头有 header 项，偏移 1–2）。改用 `visibleItemsInfo.key` |
| 刷新把列表清空 | `ui/AuthorScreen.kt` | `load(true)` 在请求**之前**就 `novels = emptyList()`，失败后屏幕全空。只在成功时替换 |
| 不校验域名 | `native/novelcrypto.c` | `SSL_set1_host` 符号缺失时静默跳过主机名校验（只校验证书链）。改成加载期就要求 16 个符号齐全，缺 `SSL_set1_host` 直接拒绝连接 |
| 错误码永远不可靠 | `native/novelcrypto.c` | `SSL_get_error(ssl, 0)` 传的是 0 而不是 `SSL_connect` 的返回值，ECH 拒绝判定（错误码 1 / 3）与日志文本都跟着错。改为传真实返回值，调用前 `ERR_clear_error()` |
| 空指针调用 | `native/novelcrypto.c` | 只校验 6 个符号，却有 5 个 dlsym 指针裸用（`SSL_CTX_ctrl` / `SSL_CTX_free` / `SSL_set_fd` / `SSL_get_error` / `SSL_get_verify_result`）→ 对着缺符号的 libssl 就是 SIGSEGV |
| ECH 配置串 host | `native/novelcrypto.c` | 重试配置存在单个全局变量里、不按 host 分键，而且只在握手失败路径采集（成功路径也会在 EncryptedExtensions 里下发）。改成按 SNI 分键、成功路径也采集、匹配用 `strcasecmp` |
| 无总体截止时间 | `native/novelcrypto.c` | 只有每次 `read` 的 `SO_RCVTIMEO` 且每读一块就重置，慢滴服务器能把请求拖到远超 `timeoutMs`。加 `CLOCK_MONOTONIC` 单调截止 |
| 悬空组件 | `app/src/main/AndroidManifest.xml` | 声明了 `.core.UpdateResultReceiver` 但源码树里没有这个类 |
| 备份泄 token | `app/src/main/AndroidManifest.xml` | `allowBackup="true"` 会把整个 `nightread_settings`（含 access_token / refresh_token）传上云备份 |
| MITM 面 | `res/xml/network_security_config.xml` | `<certificates src="user" />` 让任何装过 CA 的设备能 MITM 到 token。只留 `system` |
| FileProvider 过宽 | `res/xml/file_paths.xml` | 三个 `path="."` 把 files / cache / external-files 三个私有目录根都授权出去。收窄到 `NightRead/` 与 `logs/` |
| CORS 与鉴权 | `bridge/BridgeServer.kt` | 所有响应无条件 `Access-Control-Allow-Origin: *`，`/api/config` 的写接口能改 netMode / 代理 / ECH 且无鉴权 —— 同机任意网页都能驱动。改成同源校验 + 只对同源回 CORS 头 |
| 死代码 | `data/Stores.kt` / `net/Pools.kt` / `net/OAuth.kt` / `bridge/BridgeServer.kt` | `progressOf()` 被 `progressMap()` 取代后已无调用方、`Pools.ips()` 与 `known()` 完全同体、`tokenError()` 从未被调用、`gate(permits, block)` 的 `permits` 参数被忽略（永远用固定的那张信号量）。四处都删掉或收掉参数 |

还有几条「知道但故意没改」的：`PixivCrypto` 里硬编码的 CLIENT_ID / SECRET / HASH_SALT
（这类第三方 API 客户端只能如此）、NanoHTTPD 线程上用 `runBlocking`（每请求一线程，可接受）、
`Logx.stampOf` 的无时区时间戳启发式（只影响日志过滤，改动面大于收益）、`BridgeService` 的
`dataSync` 前台服务在 Android 15+ 有每天 6 小时限额（属平台行为，要么换 `specialUse` 要么
接受）。

## 3. 不做的事（与构建的边界）

用户明确说「不需要构建，构建会在其他地方进行」，所以这里**没有**：

- ❌ 跑 `./gradlew assembleRelease`（本机无 SDK / 无 gradle / 无 kotlinc，跑不了也验不了）；
- ❌ 改 `compileSdk` / `targetSdk` / 依赖版本（升级要连带回归，不属于整理范围）；
- ❌ 把预编译 `.so` 换成源码构建（`native/CMakeLists.txt` 备好了，但默认不接入 —— 仓库同时
  带 `.so` 会撞名，接线要连着删文件，属于「要改构建」的决定）；
- ❌ 编 `libnovelcrypto.so` 验一遍 C 改动（要 NDK r27c，交给别处的构建）；
- ❌ 在真机上回归 App（源码包自己的 README 就写着「本工程未在真机上做过完整回归」）。

一条 CI 也没挂：跑 Kotlin 编译要 Android SDK + 一份 2 GB 的缓存，跑 C 编译要 NDK，
和 `hiwara/` 那条「APK 构建依赖 4.7 GB 工具链，CI 里装不划算」是同一个判断。

### 1.0.88 同步时真的在本机编过一次

上面那些「不做」是 1.0.67 纳入时的边界（`assembleRelease` 与真机回归至今没做过，仍然是边界）。
1.0.88 同步后条件变了，debug 构建实测通过：

```
cd nightread
$env:GRADLE_USER_HOME="...\_scratch\gradle-home"      # 不设会撞 C:\Users\...\.gradle 的锁文件被拒
$env:ANDROID_USER_HOME="...\_scratch\android-home"    # 不设会撞 debug.keystore.lock 的 AccessDenied
./gradlew :app:assembleDebug --console=plain --no-daemon
```

`BUILD SUCCESSFUL in 47s`，产物 `app/build/outputs/apk/debug/app-debug.apk` 20.72 MB。
只有 3 条 deprecation 警告（`Logx.kt` 的 `val id: Long` 遮蔽、`LocalClipboardManager`
已弃用、`Divider` 改名 `HorizontalDivider`），`stripDebugDebugSymbols` 报四个 `.so`
无法 strip、按原样打包，属正常。

asmr_player 那边同样是本机编的：`:app:testDebugUnitTest` 35 项全绿（3m18s），
`:app:assembleDebug` 卡在 CMake `try_compile` —— 本机 SDK 目录只读、装不了 `cmake;3.22.1`，
手工解压一份到 `_scratch/dl/cmake` 并写 `local.properties` 的 `cmake.dir` 后能进配置阶段，
但 try_compile 五十多分钟无进展，只能掐掉。native 侧（`app/src/main/cpp`，110 个文件）
本轮与源包逐字节相同，所以这一项不构成未验证的改动面。

### 1.0.93 同步时再编了一次

1.0.93 的 16 个改动文件（`BridgeServer.kt`、`Container.kt`、`SelfTest.kt`、`Db.kt`、
`DownloadManager.kt`、`NovelMetaStore.kt`、`SafArchive.kt`、`Stores.kt` 与五个界面文件）
全部落在 Kotlin 侧，编译命令与上一版相同：

```
cd nightread
$env:GRADLE_USER_HOME="...\_scratch\gradle-home"
$env:ANDROID_USER_HOME="...\_scratch\android-home"
$env:JAVA_TOOL_OPTIONS="-Djava.net.preferIPv4Stack=true"
./gradlew :app:assembleDebug --console=plain --no-daemon
```

`BUILD SUCCESSFUL in 2m 40s`，产物 `app/build/outputs/apk/debug/app-debug.apk` **20.75 MB**，
deprecation 警告仍是上面那 3 条（这三处上游一直没动），`stripDebugDebugSymbols` 同样把四个
`.so` 原样打包。asmr_player 这一版改动面在 Kotlin/Compose 侧（新增 40 个源文件、20 个测试），
`:app:testDebugUnitTest` 是本机验过的入口；`assembleDebug` 的 CMake 阻塞与上一版一致，而
`app/src/main/cpp` 这一版同样与源包逐字节相同。

## 4. 不建议做的事

- **别把 `nightread/` 塞进 `SITES`**：`make_share_packages.py` 与 `tests/test_packaging.py`
  断言「分享包数 == `len(SITES) + 4`」，塞进去会直接炸；而且 `SITES` 的语义是**验证载体**，
  `nightread/` 是落点。
- **别把它的文档搬进根 `README.md`**：功能清单、内置接口全表、更新记录（1.0.0 → 1.0.93）
  都在 `nightread/README.md`，根 README 只留一段「它是什么、在哪、怎么构建」。
- **别把它 `upstream` 化**：它不是任何公开仓库的镜像，没有同步脚本可写。真要接上游，先确认
  上游真的存在且有可用的补丁机制，不然只会长成一份没人能复现的 diff。
- **别把 `keystore.properties` 或 `.jks` 加回来**：理由见第 1 节第 2 条，那条口令已经泄过。
