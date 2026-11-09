## v3.2.0

- 音乐库新增「殿堂」标签页：收录用户个人认可的作品，收藏列表同步显示「· 殿堂」标记。
- 播放页仅在作品已收藏且状态为「看完」时显示「加入殿堂」胶囊，可再次点击移出；状态回退后入口消失，殿堂记录保留。
- 数据库 8→9 迁移：`favorites` 新增 `hall` 列，已有收藏/历史/下载数据保留。
- 备份 schema 升到 3：收藏备份新增 `hall` 字段；新增 `downloads` 下载记录段（不含音频文件、本地路径与离线清单）。
- 备份导入的下载记录统一落为暂停状态并标注「来自备份：需重新下载」，本地已存在的同 hash 记录跳过；schema ≤2 的旧备份导入时保留现有殿堂与收藏状态。

## v3.1.9

- 隧道改为节点并行竞速：候选 IP 同时握手，先成功者胜出，落败句柄立即关闭，迟到握手用 aborted 标记回收；单轮上限 9 秒，超时后用刷新后的种子再竞速一轮。
- 节点健康表冷却改为 10 分钟，失败入表、成功移除、过期自动清理；502–504 视作无效节点；失败日志带健康表快照。
- 修复离线项目「显示有字幕但实际无字幕」：列表字幕条数按真实可读统计，离线详情与播放队列只采用本地可读字幕，已下载音轨不再用远程共享池 URL 冒充字幕；同作品任一版本的可读字幕可供其他版本复用。

## v3.1.8

- 日志降噪：封面解析日志按路径+结果去重，5 分钟内只写一次；删除每次切歌都打的语言版本检查日志。
- 隧道节点健康表加入 5 分钟降权与 preferredIp 失效清理（3.1.9 进一步改为并行竞速与 10 分钟表）。

## v3.1.7

- API 26–28 下载回退：低版本写入 `Android/data/com.asmr.player/files/Download/ASMR/{workId}/` 并返回 `file://`，读取、删除、清理路径统一走 `DownloadStorage.locationOf`。
- 下载完成后回写真实文件名；字幕落盘与共享逻辑跟随真实文件位置。

## v3.1.6

- 文件名清洗循环剥离最多 3 层扩展名，根治 `xxx.wav.wav`；删除下载与删除作品的 IO 移入 Dispatchers.IO；共享字幕比较改用编码后内容。

## v3.1.5

- 下载不再预写私有目录字幕路径；字幕文件名取音频真实名，修复 `xxx.wav.vtt`。
- 新增 `purgeTrack/purgeWork`：按音轨 hash 前缀清理私有目录、公共下载目录与 SAF 目录，名字最多两次 URL 解码。
- 删除作品时仅在不在收藏、不在历史且无剩余完成音轨时清理封面与元数据；备份新增 `scripts` 段；`isReadable` 对文档 URI 走存在性查询；`CacheJanitor.trimDetails` 清理过期详情缓存。

## v3.1.4

- 收藏/历史元数据合并写，历史仅在元数据缺失或标题变化时写；`TunnelGuard` 将 502 计为失败并可重复进冷却；详情支持优先缓存；字幕补齐加 6 秒超时；离线字幕按真实可读判断。

## v3.1.3

- 字幕跨版本通用补齐：共享池为空且存在缺字幕音轨时，实时拉取作品详情补齐，6 秒超时。

## v3.1.2

- 字幕跨版本通用：`WorkCache` 新增作品级字幕存取与合并，播放队列、下载管理、字幕抓取三处接入。

## v3.1.1

- 修复播放页四个胶囊按钮被挤出屏幕：中间区改 `weight(1f)+verticalScroll`，胶囊行固定在底部；严格 TLS 保持默认关闭。

## v3.1.0

- 音乐库元数据本地化：详情缓存、封面落地、启动回填缺失封面，减少上游请求。
- 备份 schema 1→2，新增作品信息与封面段；日志重写为 2MB 轮转、按天清理、默认导出最近 24 小时，设置可调导出时长与保留天数。

## v3.0.4

- 修播放页封面一直看不到：全屏封面上的竖向遮罩从 85%/95% 黑降到 20%/70%，只保留底部压暗保证文字可读，封面主体恢复可见。
- 敏感封面在遮挡开关开启时仍按设计纯黑。

## v3.0.3

- 播放页语言版本推荐：同一作品的不同语言版常是独立作品，播放页会按字幕语言偏好（简中→繁中→日→英）搜索同名作品，发现更优语言版本时在封面下提示「发现简体中文版：…」，点击进入该作品。
- 推荐结果按标题去语言标记后匹配，缓存 30 分钟，单次切轨不会重复请求。
## v3.0.2

- 搜索支持多标签：空格（或逗号、顿号）分隔多个词，结果需同时包含全部词；搜索框下方常驻使用提示。
- 上游把整串当成一个关键词搜不到时，自动退回首个词再本地做“全部包含”过滤。
## v3.0.1

- 详情页声优名改为可点击标签，点击直接按该声优名进入搜索。

## v3.0.0

- 详情页新增版本标签：每个版本组按音质与「无SE」生成标签（WAV / WAV · 无SE / MP3 …），点标签进入该分组，列表只显示该版本组的音轨。
- 全部播放沿当前选中版本组连续播放；未选标签时自动取最高音质组，不再 WAV 播完接 MP3。
- 全部下载同样跟随当前版本组，避免一次把多个版本全拉下来。
## v2.9.9

- 全部播放按版本组收口：只沿最高音质/最高音效的那个版本组连续播放，不再 WAV 播完接 MP3 版本。
- 单曲播放原有的同版本组过滤保留，两者口径一致。
## v2.9.8

- 修复点开播放页必崩：`PlayerViewModel` 的 `init` 声明在 `textCache` 等字段之前，flow 回调调 `render()` 时 `textCache` 尚未初始化，`textCache[ref.url]` 触发 NPE；已把 `init` 移到全部字段声明之后。
- 下载文件名去掉标题里自带的 `.wav/.vtt` 等后缀，避免出现 `xxx.wav.wav` 以及据此派生出的非法字幕名。

## v2.9.7

- 修历史页只剩封面、无标题：写入历史时标题为空会依次回退到下载记录、收藏记录，再退到音轨编号；启动时一次性修复已有空标题记录。
- 历史行增加兜底文案，`workTitle` 为空显示「作品 #ID」，`trackTitle` 为空显示音轨编号，不再出现整行空白。
## v2.9.6

- 合入第三方审查批次（32 个文件）：下载发布末校验改用真实写入字节、PinnedDns 只对上游域名解析、字幕文件名与基址归一化、播放/悬浮歌词资源释放、备份导入事务化、字幕时间偏移与纵向位置双键并存、睡眠预设 15/30/45/60、删除 FileProvider 死配置。
- 原生 `asmr_ech.c` 按引用计数重构：`acquire_ctx` 对 `SSL_CTX` 加引用，`setStrict` 只释放全局引用；`lastError` 改为每线程独立；请求缓冲按实际长度动态分配。
- 严格模式改为失败即拒绝：系统 CA 无法加载时直接返回失败，不再静默降级为不校验。
- 本版已真实编译通过（Kotlin + NDK arm64），审查批次中未经编译的改动已全部过编译。
## v2.9.5

- 修复启动闪退：`AsmrApp.onCreate` 里两个协程在 `settings` 初始化之前就启动，读取 lateinit 直接抛 `UninitializedPropertyAccessException`；已移到初始化完成之后再启动。
- 原生 `setStrict` 增加 `EchNative.available` 判断与 `runCatching`，原生库不可用时不再让进程崩溃。
- 动态种子预热同样包了 `runCatching`，DoH 异常不影响启动。
## v2.9.4

- 兼容优先：默认关闭严格校验，TLS 只保证通道加密，不再因上游证书域名不符而拒绝连接。
- 严格 TLS 开关：设置页新增「严格 TLS 校验」；开启后三段握手回退全部强制校验系统 CA 证书链 + 证书域名与主机一致，不再在最后一段降级为「不校验」。
- 握手回退链：同一节点依次尝试「ECH」→「纯 SNI 重连」→「纯 SNI 再重连」，ECH 配置被拒或协商失败不再直接判死；严格模式下三段均带完整证书链与域名校验，证书不匹配即失败（可用性下降，换取中间人防护）。
- 主机名不符时始终记录真实证书 subject，严格模式下才阻断。
## v2.9.3

- 动态种子 IP：新增 `SeedProvider`，通过 AliDNS / Cloudflare / Google 的 DoH JSON 接口解析 `api.asmr.one`、`raw.kiko-play-niptan.one` 的真实 A 记录，6 小时缓存并落盘；解析失败回落内置节点。
- 隧道与直连共用动态种子：`EchTunnel` 每次连接按动态列表尝试，`PinnedDns` 也改为按主机动态取 IP；全部失败后自动刷新一次再重试。
- 主机名校验改为“可诊断降级”：上游证书域名与 SNI 不符时记录真实证书 subject 与 `hostname mismatch`，不再直接断开；证书链校验保持优先，失败才降级。
## v2.9.2

- 502 定位增强：隧道打开失败会记 `W/TUNNEL` 具体原因（connect 失败、握手失败、证书链失败、主机名不符），全部失败记 `E/TUNNEL`。
- 隧道换节点重试：单次请求内最多尝试 3 个 Cloudflare 节点，节点返回 502/503/504 时自动换下一个，而不是直接把 502 透传给界面。
- 原生错误回传修正：`lastError` 改为返回本次失败写入的原因，不再从 ERR 队列里取最早的错误。
- 证书链校验失败自动降级：先按系统 CA 校验，失败则重连并只做主机名校验，仍拒绝域名不符的证书，同时写日志说明降级。
## v2.9.1

- 日志格式统一：`时间 [线程id:线程名] 级别/标签 内容`，异常附完整栈，便于定位是主线程还是 IO 线程。
- 日志分级：新增 `d/w/section`，播放恢复、重试、下载跳过、下载开始等关键节点按级别记录，避免无差别刷屏。
- 日志落盘轮转：单文件 1MB 上限，超出自动转为 `app.log.1`，最多保留两份；导出日志同时带 `app.log.1`。
- 崩溃捕获：安装默认 `UncaughtExceptionHandler`，崩溃时先写 `E/CRASH` 栈再交给系统，闪退也能留下现场。
- 导出日志带环境头：版本号/versionCode、厂商型号、Android 版本、当前直连/代理模式、导出时间。
- 下载开始日志补充候选地址数量与目标大小，WiFi 限制跳过单独记 `W/DL`。

## v2.9.0

- 按作品记忆播放点：历史表以作品为主键存「音轨 hash + 毫秒位置」，再次进入作品点「播放全部」会从上次那首的那个位置继续；单曲入口仍按音轨记忆。
- 备份包含记忆点：导出新增当前续播会话（队列 hash、索引、位置），历史记录带位置与 nsfw；导入时恢复，旧备份无 session 段也能正常导入。
- 字幕颜色：设置页新增 8 色色盘与 `#RRGGBB` 自定义输入，同时作用于系统悬浮歌词与播放页内嵌字幕。
- 地址格式校验：`BaseUrl.isValid` 校验 scheme、host、端口，拒绝空格、userinfo、非法域名；设置保存与备份导入都会拦截。
- 原生 TLS 主机名校验：ECH 隧道握手后用 `X509_check_host` 校验 SNI 主机名，并尝试加载系统 CA 目录启用 `SSL_VERIFY_PEER`；CA 不可用时降级为仅主机名校验并记录日志。
- 标签可点击搜索：详情页标签点击直接带关键词进入搜索页。

## v2.8.0

- 队列持久化：`PlayerSession` 记录作品 ID、当前音轨 hash、队列 hash 顺序与播放位置（7 天有效），服务重建时按 hash 重排后 `setMediaItems(index, position)` 并暂停待播，更新 App 后不再丢记忆点。
- 播放失败自动重试：IO / RUNTIME_CHECK / UNSPECIFIED 类错误最多回退重试 2 次，保持原播放位置，`STATE_READY` 时清零。
- 播放页字幕快捷调节：台本面板顶部提供偏移 −1s/−0.2s/+0.2s/+1s、字号 ±、透明度 ±，支持多版本台本手动切换。
- 首页筛选与排序：默认/标题/时长/评分四种排序 + 隐藏敏感开关。
- 仅 WiFi 下载开关；下载通知显示速度与剩余时间。
- 收藏状态自动流转开关：开始播放置「在看」，播完置「看完」。

# ASMR 播放器（Android）

版本：v2.9.5
包名：`com.asmr.player`
技术栈：Kotlin 2.0.21 · Jetpack Compose (Material3) · Media3 1.5.0 (ExoPlayer) · Room 2.7.2 · OkHttp 4.12

一个为 asmr.one 资源做的安卓客户端。**接口层已内置进 App**：元数据、封面、音频流都由 App 内的
Kotlin/OkHttp 实现直接访问上游，不需要在电脑上另外跑 Python 服务。

---

## 一、功能

| 模块 | 说明 |
| --- | --- |
| 浏览 | 首页双列瀑布流，分页加载，NSFW 封面可模糊 |
| 搜索 | 关键词搜索 + 最近搜索记录 |
| 详情 | 封面渐变头图、标签/声优/社团、按文件夹（WAV / 无SE 等）筛选音轨 |
| 后台播放 | `MediaSessionService`，通知栏控制、锁屏控制、耳机线控、音频焦点 |
| 收藏 / 历史 | Room 落库，历史记录播放进度，可续播 |
| 离线下载 | 前台 `dataSync` 服务流式下载，`.part` 临时文件，通知栏进度，下载完成自动优先本地播放 |
| 睡眠定时 | 15/30/45/60 分钟，播完当前音轨停止，可 6 秒音量淡出 |
| 播放控制 | 0.5×–2.0× 倍速、单曲/列表循环、随机、队列面板、进度拖动 |

---

## 二、内置接口层：钉 IP + ECH（native 栈）

原 `asmr-api` 的 README 写明两件事：asmr.one 的边缘 IP 在国内被 IP 级阻断，必须换 Cloudflare
anycast IP，并且**必须叠 ECH**（不带 ECH 的握手一律失败）。Android 自带的 Conscrypt/OkHttp 没有
ECH 入口，所以这一层用 native 代码实现，App 自己完成加密 ClientHello：

```
app/src/main/cpp/
├── asmr_ech.c              # BoringSSL + JNI：TLS1.3 握手、ECH、HTTP/1.1、Range、流式读
├── CMakeLists.txt
├── boringssl/include/      # BoringSSL 头文件
└── libs/arm64-v8a/         # 预编译 libssl.a / libcrypto.a（静态链接）

app/src/main/java/com/asmr/player/data/remote/
├── EchNative.kt            # JNI 声明（open/status/header/read/close）
├── EchTunnel.kt            # 本地回环代理 + ECHConfigList 获取与缓存
├── Upstream.kt             # Cloudflare 节点 IP 池
├── AsmrBridge.kt           # 接口调用（走隧道）
├── SourceRouter.kt         # 内置通道优先 + 备用接口并行
└── Network.kt              # BaseUrl / ApiUrls
```

**数据流**：

```
Repository → OkHttp / ExoPlayer / Coil
          → http://127.0.0.1:<随机端口>/fetch?u=<上游 URL>
          → JNI → BoringSSL（TLS 1.3 + ECH，钉 Cloudflare 节点 IP）
          → api.asmr.one / raw.kiko-play-niptan.one
```

- **ECH 配置**：`EchTunnel` 用 DoH（`dns.alidns.com/resolve`，type 65）查
  `cloudflare-ech.com` 的 `ech=`，base64 解码后交给 BoringSSL 的
  `SSL_set1_ech_config_list()`；30 分钟缓存，失败时用内置常量兜底（Cloudflare 会轮换密钥，
  旧配置表现为握手失败）。
- **钉 IP**：`Upstream.seedAddresses` 里是一组借道的 Cloudflare anycast IP。原生层一次只连一个，
  失败后由 `EchTunnel` 换下一个 IP 重试（libcurl 的 `CURLOPT_RESOLVE` 同样只能钉一个）。
- **所有资源同一条链路**：接口 JSON、封面、音频、离线下载都改写成 `127.0.0.1` 的隧道地址，
  Range 请求由 JNI 透传给上游，ExoPlayer 拖动进度、Coil 取图都不受影响。
- **兜底**：native 库加载失败或隧道未就绪时，`EchTunnel.wrap()` 原样返回上游 URL，退回普通直连；
  仍不通时再走「设置 → 备用接口地址」里的自建 asmr-api。

接口端点（与原 Python 服务等价）：

| 用途 | 端点 |
| --- | --- |
| 作品列表 | `GET https://api.asmr.one/api/works?page=N` |
| 搜索 | `GET https://api.asmr.one/api/search/{keyword}?page=N` |
| 作品详情 | `GET https://api.asmr.one/api/work/{id}` |
| 音轨列表 | `GET https://api.asmr.one/api/tracks/{id}` |
| 封面 | `GET https://api.asmr.one/api/cover/{id}.jpg?type=main\|sam\|240x240` |
| 音频 | 音轨 JSON 中的 `stream_url`（`raw.kiko-play-niptan.one`，支持 Range） |

---

## 三、已知限制

1. **ECH 只是"能用"的前提，不保证所有网络都通**。上游是 Cloudflare，能否握手还取决于当地运营商
   对该 anycast 段的态度；换 IP 池、等 ECH 配置刷新都可能影响结果。失败时请填备用接口。
2. **ABI**：预编译的 BoringSSL 只有 `arm64-v8a`，APK 也只打这一个 ABI（绝大多数手机适用）。
   需要 x86_64/armeabi-v7a 时按第四节脚本重编。
3. **证书校验**：默认非严格模式只做主机名校验（`SSL_VERIFY_NONE` + `X509_check_host`），不验证证书链；
   严格 TLS 模式使用 `SSL_VERIFY_PEER` 完整校验，默认关闭，可在设置中开启。
4. **真机验证**：本工程在无 Android 设备的 Linux 沙箱内编译通过，未在真机跑过。首次安装若异常，
   请用 `adb logcat -s AsmrEch` 抓 native 日志反馈。
5. **WAV 音轨体积大**：单轨常见 300–900 MB，建议先下载再听。
6. **内容分级**：提供 NSFW 封面模糊开关，未做年龄门槛。

---

## 四、构建

环境：JDK 17、Android SDK Platform 35 + Build-Tools 35.0.0、NDK 27.0.12077973、CMake 3.22.1。

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
echo "sdk.dir=$ANDROID_HOME" > local.properties

./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

Gradle Wrapper 已内置（8.11.1），首次构建会下载依赖。

BoringSSL 静态库已放在 `app/src/main/cpp/libs/arm64-v8a/`，直接构建即可。需要重编或加别的 ABI 时：

```bash
git clone --depth 1 https://github.com/google/boringssl.git /tmp/boringssl
cd /tmp/boringssl
export PATH=/path/to/go/bin:$PATH
cmake -GNinja -B build-arm64 \
  -DCMAKE_TOOLCHAIN_FILE=$ANDROID_HOME/ndk/27.0.12077973/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 \
  -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF
ninja -C build-arm64 ssl crypto
cp build-arm64/libssl.a build-arm64/libcrypto.a <项目>/app/src/main/cpp/libs/arm64-v8a/
cp -r include <项目>/app/src/main/cpp/boringssl/
```

---

## 五、目录结构

```
AsmrPlayer/
├── app/src/main/java/com/asmr/player/
│   ├── AsmrApp.kt                 # Application：DataStore / Room / 仓库 / Coil ImageLoader
│   ├── MainActivity.kt            # 启动页、沉浸式状态栏、通知权限
│   ├── data/
│   │   ├── remote/                # 内置接口层（见上）
│   │   ├── prefs/SettingsStore.kt # DataStore：备用接口地址、模糊开关、倍速、循环模式
│   │   ├── local/                 # Room：收藏 / 历史 / 下载
│   │   └── repo/                  # AsmrRepository（直连+备用） / LibraryRepository
│   ├── domain/                    # WorkItem / AudioTrack / WorkDetail / 错误文案
│   ├── player/                    # PlaybackService、MediaController 封装、睡眠定时、队列
│   ├── download/                  # 下载服务与文件命名
│   └── ui/
│       ├── nav/AppRoot.kt         # 底部四 tab + MiniPlayer + 路由
│       ├── screens/               # home / search / detail / player / library / settings
│       ├── components/            # 封面、作品卡、音轨行、MiniPlayer…
│       └── theme/                 # 深色 Material3，珊瑚色主色 #FF9E80
├── app/src/main/res/              # 图标、启动主题、FileProvider 路径
├── build.gradle.kts / settings.gradle.kts / gradle.properties
└── gradle/wrapper/
```

---

## 六、权限

| 权限 | 用途 |
| --- | --- |
| INTERNET / ACCESS_NETWORK_STATE | 访问上游接口与音频流 |
| FOREGROUND_SERVICE + MEDIA_PLAYBACK | 后台播放 |
| FOREGROUND_SERVICE_DATA_SYNC | 离线下载 |
| POST_NOTIFICATIONS | 播放/下载通知（Android 13+ 运行时申请） |
| WAKE_LOCK | 熄屏继续播放 |

---

## 七、版本

- v1.0.0：首个版本，六项功能齐备，接口层内置（直连优先 + 备用接口并行）。
- v1.1.1：修正目录树解析——上游 `/api/tracks/{id}` 返回的是 `[{type,title,children}]` 文件夹树，
  音频节点字段为 `mediaStreamUrl` / `mediaDownloadUrl` / `work{id}`，此前按代理的扁平
  `{work_id,count,tracks:[{stream_url}]}` 解析会报 JSON 错误；现按上游真实结构递归展平。
- v1.1.0：把接口层升级为 native TLS 栈——BoringSSL + TLS 1.3 + ECH，钉 Cloudflare 节点 IP，
  通过 127.0.0.1 回环代理供接口、封面、音频、下载共用；备用接口保留为兜底。
- v1.2.0：新增台本 / 字幕。播放页顶栏与底部入口打开字幕面板，按时间轴高亮当前句并自动滚动；
  台本与音频同名匹配，收集 `.vtt`、`.txt`（实测上游 txt 也可能是 WEBVTT）等全部候选，
  按内容检测语言并按「简体中文 → 繁体中文 → 未标注 → 日文 → 英文」排序，
  语言相同时优先与当前音轨同目录（同母带版本）的候选，避免 SE / 无SE 版本间的时间轴偏移。
- v1.3.0：音轨排序（默认音质优先：FLAC/WAV 靠前，`无SE` 版本扣分后置，可在设置关闭）；
  下载目录可配置（系统文件选择器 SAF，持久化读写权限，按作品 ID 归档）；设置页加返回按钮；
  播放历史改为按作品记录（同一作品只留一条，带上次音轨与进度）；新增悬浮歌词，
  播放页控制区上方按时间轴滚动显示当前字幕，点按打开完整台本，可在设置关闭。
  说明：历史表主键由音轨改为作品，数据库升级会清空本地历史/收藏/下载记录（已下载文件不删除）。
- v1.4.0：下载页按作品聚合（一个作品一行，显示已下载条数/字幕条数/占用与进度，可整作品删除）；
  下载音频时同步下载最佳字幕（沿用语言与同版本打分），离线播放直接读本地 `.vtt`；
  新增系统级悬浮歌词：开启后由播放服务以系统悬浮窗（TYPE_APPLICATION_OVERLAY）显示当前字幕，
  需要 `SYSTEM_ALERT_WINDOW` 权限，设置页内一键申请。
- v1.5.0：批量下载根治（先整批入库再启动服务，服务空闲 4 轮才退出，解决“只能下一个”）；
  新增下载任务管理（排队/下载中/暂停/继续/取消/重试/清理已完成，任务面板可查看进度）；
  新增全局请求限流（OkHttp 拦截器 200ms/次，约 5 req/s，覆盖接口、封面、字幕，降低上游压力）；
  音轨按版本分组（`WAV` 与 `WAV 无SE` 各自成组，列表显示 `WAV · 无SE` 标签），点开某条只播同组，
  避免 SE/无SE 混播导致字幕与母带错位；新增字幕样式配置（字号、悬浮位置、背景不透明度），
  同时作用于应用内悬浮歌词与系统级悬浮窗。
- v1.6.0：修复“多个音频只下一个/只认最新一个”——队列改为按 `QUEUED` 动态领取 + 内存占用标记，
  支持 1–3 个并发下载（设置可调，默认 2），配合全局 200ms 请求限流控制上游压力；
  系统级悬浮歌词可交互：按住拖动改变位置（松手写回设置），单击打开 App，长按隐藏；
  新增横向位置与并发数配置，字号/透明度/位置与拖动结果共用同一套设置。
- v1.7.0：系统级悬浮歌词补完整——窗体内含上一首/播放暂停/下一首/关闭按钮，拖动只绑在歌词文字区，
  按钮独立可点；新增「固定悬浮窗位置」（锁定后不可拖动，避免误触挡住其他应用）与「点击穿透」
  （加 FLAG_NOT_TOUCHABLE，完全不拦截触摸，按钮自动隐藏）。样式、位置、锁定、穿透均持久化。
- v1.7.1：按桌面歌词（Glimpse / STZ Lyrics Overlay / BetterLyrics / AIMP）通行做法优化悬浮层：
  锁定态改为无底板、无控制条、无内边距的纯文字，正文用 `StrokeTextView` 描边（3dp 黑色描边）
  保证复杂背景下可读；锁定同时置 `FLAG_NOT_TOUCHABLE`，正文区不拦截其他应用触摸；
  新增换句淡入（160ms alpha 过渡），宽度限制为屏宽 90% 自动换行。
- v1.8.0：整体检查优化——下载支持断点续传（保留 `.part`、按 `Range` 续传，暂停不再从头下）；
  SAF 目录下载改为先落私有缓存再写入文档，失败/暂停不再留下空文件；媒体流客户端不再继承
  200ms 限流拦截器（仅接口/封面/字幕受限），避免播放首帧额外等待；离线字幕支持 `content://`
  读取（修复下载到 SAF 目录后离线无字幕）；下载队列在取消/暂停后手动释放占用标记。
- v1.9.0：数据库整改——`downloads` 主键由 `workId` 改为 `trackHash`（修复同作品只能存一条下载、
  新下载覆盖旧记录的根因，现在同一作品可并存多个音轨）；补齐 1→2 / 2→3 / 3→4 三段 Room 迁移
  （历史表主键切换、下载表补字幕字段、下载表主键重建），移除 `fallbackToDestructiveMigration`，
  升级不再清空历史/收藏/下载记录；schema 继续导出到 `app/schemas`。
- v2.0.0：下载存储路径规范化——`downloads` 新增 `localUri` 列，`localPath` 只存文件系统路径，
  SAF 文档 URI 单独存 `localUri`；新增 4→5 迁移把历史 `content://` 记录自动搬列。播放、删除、
  可读性检查、离线字幕统一通过 `storedLocation()` 取实际位置，不再靠前缀猜测。
- v2.0.1：缓存与临时文件治理——启动时 `CacheJanitor` 清理已完成/失败/取消任务的 `.part` 残留，
  删除超过 3 天的陈旧分片，缓存目录超过 120MB 按 LRU 回收（图片缓存目录单独由 Coil 管理）；
  Coil 显式配置内存缓存（15% 堆）与磁盘缓存（`image_cache`，200MB）；台本内存缓存改为
  64 条 LRU，避免长会话无界增长；删除库页遗留的旧 `DownloadRow` 死代码。
- v2.1.0：取消全局请求限流（移除 `RateLimiter` 与 OkHttp 拦截器）；下载改为多地址回退
  （回环隧道 → 代理 → 直连），任一地址成功即继续；SAF 目录创建失败自动回落私有目录；
  新增 `errorMessage` 列（迁移 5→6）记录最后一次失败原因，库页直接显示，便于定位 403/超时等。
- v2.2.0：移除 Room/SQLite，改为文件持久化（`LocalStore`，`filesDir` 下 favorites/history/downloads.json，
  写入走临时文件 + rename 原子替换，读失败自动回退空列表），对外 `LibraryRepository` 接口保持不变；
  一并移除全局限流与 Room 依赖，下载改为“回环隧道 → 代理 → 直连”多地址回退，失败原因落到
  `errorMessage` 并在库页展示。
- v2.3.0：恢复 Room 数据库（版本 6，迁移链 1→6，含 localUri / errorMessage），移除文件存储方案；
  新增 `FileSweeper` 启动扫描：DONE 但文件丢失→标记 FAILED 并提示“文件已丢失”，RUNNING 残留
  →重置为 QUEUED 并自动拉起下载服务，保证“数据库记录 ↔ 磁盘文件”一致。
- v2.4.0：下载目标目录整改——未选 SAF 目录时音频/字幕/元数据统一写入系统“下载/ASMR/{workId}/
  （MediaStore Downloads，文件管理器可见）；SAF 模式下音频不再静默回退私有目录，写失败直接报错并记日志；
  下载作品元数据 `meta.json`（标题/社团/tags/声优/语言/封面/音轨信息/时间）与音频同目录；
  新增 `AppLog`：下载开始/成功/失败全部带时间戳与堆栈写入 `filesDir/logs/app.log`（512KB 轮转）。
- v2.4.1：无权限即要权限——SAF 下载目录权限失效时不再只标失败，直接拉起系统目录选择器重新授权
  （MainActivity 注册 OpenDocumentTree，授权后 `takePersistableUriPermission` 并自动续跑下载队列）；
  通知权限在启动时已有运行时请求，悬浮窗权限仍在设置页引导。
- v2.4.2：修复下载 ENOENT——上游音轨 hash 为 `作品ID/节点ID`（含 `/`），临时分片文件
  `dl_${hash}.part` 被解析成子目录导致 open failed ENOENT；现在临时名统一 `dl_作品ID_节点ID.part`，
  缓存清理逻辑同步匹配。
- v2.5.0：稳定性与正确性整改——① `proguard-rules.pro` 补 `-keep class ...EchNative`，
  否则 release 混淆重命名后 JNI 符号 `Java_com_asmr_player_data_remote_EchNative_*` 找不到，
  ECH 隧道静默失效；② MediaStore 下载改为写入完成后再把 `IS_PENDING` 置 0（新增
  `DownloadStorage.publish`），中途失败会删除 pending 文档，不再留下 0 字节可见文件；
  ③ `writeDocument` 用真实写入字节数回报进度，修正 SAF 返回 -1 长度时的误判；
  ④ `AppLog` 轮转按 `\n` 行边界按字节截断，不再切坏多字节中文，写入加锁；
  ⑤ 取消不再被 `runCatching` 吞成失败（`AsmrRepository`/`SourceRouter`），
  `SearchViewModel` 增加 generation 令牌淘汰过期响应；⑥ SRT/LRC 解析补回毫秒精度；
  ⑦ 悬浮歌词背景色改为不透明基准色乘 alpha，"背景不透明度"设置真正生效；长按关闭后
  改设置不再自动复活（仅开关从关→开时复位）；⑧ `CoverImage` 在 API<31 上不再露出原图
  （`Modifier.blur` 依赖 RenderEffect，低版本退化为高遮挡蒙版且不加载原图）；
  ⑨ `PlayerConnection` 队列按时间线事件缓存重建、错误信息不再被下次事件清空；
  ⑩ `PlayingBars` 暂停时不再跑无限动画；`SleepTimer` 改用绝对截止时间消除漂移；
  ECH 隧道路由记忆上次成功的 IP；`PlaybackQueue` 改为批量查询下载记录；
  ⑪ `formatSize` 收敛到 `util/Format.kt` 单一实现；`friendlyMessage` 覆盖
  `SerializationException`；库页播放已下载音轨时补 `albumTitle`/folders，
  续播记录的版本目录不再丢失。
- v2.6.0：收藏升级为三态（想看 / 在看 / 看完）——`favorites` 新增 `status` 列（DB 6→7），
  收藏页支持四段筛选与状态徽章切换，详情页心形点开可选状态或取消收藏；
  设置页新增“备份与恢复”：导出/导入 JSON（收藏、播放记录、离线清单、全部设置），不含音频文件。
- v2.6.1：离线播放修复——下载文件按真实文件头识别格式（wav/flac/mp3/ogg/m4a/aiff/dsf），
  不再一律按 URL 猜扩展名；下载内容若为错误页/JSON 直接判失败；媒体项建立前校验本地文件头，
  非法本地文件回退在线播放；播放错误写入 app.log（E/PLAY，含 errorCode 与异常链）。
- v2.6.2：识别下载目录中的 `.nomedia`（Downloads/ASMR 或其作品子目录）——检测到即绕过 MediaStore
  直接写真实文件路径，字幕与 meta.json 同步直写；未检测到时仍走 MediaStore 并增加发布后 SIZE 校验。
- v2.6.3：续播记忆加固——历史按音轨精确命中，未命中时回退到该作品最近进度；播放中每 4 秒落库
  （原 15 秒），并在 onTaskRemoved 时补写，避免更新/杀进程丢失最后一段进度；
  设置页新增“导出日志”（app.log 可另存为 txt，便于排查播放错误）。
- v2.6.4：修复“Malformed URL”——备用接口地址为空且处于 PROXY 模式时会拼出 `/api/asmr/stream?...`
  这类无 scheme 相对地址，ExoPlayer 交给 OkHttpDataSource 即报错；现在地址不可用直接走 ECH 通道，
  并对最终 URI 做 scheme 校验；`.nomedia` 直写增加可读性校验，不可读则回退 MediaStore。
- v2.6.5：撤销 `.nomedia` 直写路径（分区存储下写成功但读不到，导致“下载完成却离线播不了”）。
  统一走 MediaStore content URI：`.nomedia` 只影响相册/媒体库可见性，不影响本应用读取；
  离线记录文件不可读时写入 E/PLAY 明确日志，便于区分“文件丢失”和“网络问题”。
- v2.6.6：敏感封面不再用模糊——Android 12 以下原本退化为近乎全黑的遮罩，部分机型 GPU 模糊也渲染成黑块；
  改为不加载封面、显示中性灰底 + “18+” 标记，低版本与弱 GPU 都不再出现黑图。
- v2.6.7：开启敏感封面遮挡时直接纯黑填充，不显示任何内容（无 18+ 标记、无灰底渐变）。
- v2.6.8：播放链路强制绝对地址（streamUrl 为空时回落到 api/media/stream/{hash}），不再把相对地址交给 OkHttp；
  敏感封面遮挡覆盖播放页大图、模糊背景与迷你播放器，并且敏感作品不再向通知栏/锁屏下发封面。
- v2.6.9：修复离线播放无法启动的根因——`DefaultMediaSourceFactory` 之前直接接收 OkHttpDataSource，
  绕过了 Media3 的 scheme 路由，`content://`（SAF/MediaStore）和 `file://` 全被丢进 OkHttp 报 Malformed URL；
  改为 `DefaultDataSource.Factory(this, okhttp)`，本地 URI 走 ContentDataSource/FileDataSource。
- v2.7.0：收藏/历史/离线三个列表的封面遮挡补齐；历史与下载记录新增 nsfw 列（DB 7→8，迁移保留数据），
  历史在播放时从 MediaItem extras 带回标记，下载从作品详情带入，旧记录默认不遮挡。
- v2.7.1：删除记录时真正删除磁盘文件——SAF 文档改用 `DocumentsContract.deleteDocument`（
  `contentResolver.delete` 对 DocumentsProvider 常返回 0，是“删了记录文件还在”的原因）；
  同时按父文档/相对路径清理 `meta.json` 与同名 `.vtt`，删除失败写入 E/DL 日志。
- v2.7.2：备份不再包含离线（下载）记录，只备份收藏、播放记录与设置；旧备份文件里的 downloads 段导入时直接忽略。
