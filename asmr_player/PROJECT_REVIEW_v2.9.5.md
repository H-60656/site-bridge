# ASMR 播放器 v2.9.5 — 整体项目检查、修复与优化报告（终版）

- 审查日期：2026-11-07
- 工作区：`C:\Users\Administrator\Downloads\ASMR播放器_v2.9.5_项目包`
- 范围：66 个 Kotlin 文件、`app/src/main/cpp/asmr_ech.c` + CMakeLists + vendored BoringSSL 头文件、Gradle 配置、AndroidManifest、res 资源、Room schemas 6/7/8.json、README.md
- 用户约束：
  - (m00106) **「不需要构建」** → 全流程静态分析 + 人工审查，不编译、不真机验证
  - (m00664) **「都修，有问题问我」** → 推翻首轮「无编译验证不做行为改动」的边界，要求修完全部未修项；不确定处先问
  - (m00776) 「继续」
- 结论：**首轮 20 处修复 + 第二轮「都修」批次全部落地，均逐条 `read` 复核**（第二轮含 4 项产品决策、3 组并行子代理 19 项、主代理自留 4 组〔其中 native C 含 14 处替换〕），覆盖 32 个项目文件、删除 1 个文件；1 项 schema 裁决按用户选择保留；静态断言与交叉切面核对无项目缺陷。
- **最大残留风险**：native C 的并发重构与严格 TLS 改动**未经任何编译验证**，上线前必须真编译一次（见第五节）。

> 计数口径：按「逻辑修复项」计数，一个逻辑项可能含多处编辑（如 SettingsStore 双 key 含 12 处替换、native C 含 14 处替换），故不等于编辑次数；各批次项数见第二节 20 行表格与第三、四批子代理声明（2+9+8=19）。

---

## 一、验证方式与边界（先说清不能证明什么）

| 项 | 状态 |
|---|---|
| Gradle / Kotlin 编译 | **未执行**（用户明确不需要构建；且本沙箱 `GRADLE_USER_HOME` 写拒绝、缺 `android-35`、缺 NDK `27.0.12077973`、缺 CMake 3.22.1、仓库源 SSL 被拦截） |
| kotlinc 单文件类型检查 / C 编译 | **不可用**（环境无 kotlinc、无 cmake、无编译器） |
| 真机 / 模拟器运行 | **未执行** |
| 静态断言验证 | RUN1 `72 PASS / 2 FAIL`（两处 FAIL 均证伪为验证脚本自身缺陷，见 7.1）；RUN2 修正版 D3/D5/F1–F6 全 PASS；chunk A F7–F13 全 PASS |
| 人工逐文件复读 | 全部改动文件均 `read` 复读确认落盘内容，非仅凭子代理自述；关键 import / 函数签名 / 契约另做配对复核 |
| 交叉切面核对 | JNI 7/7、1182 声明符号、387 import、资源 0 悬空、66 文件 package 匹配、manifest 4 组件、Room 1→8 链 |

因此：本报告能证明**代码文本上的正确性、内部引用与契约一致性**；**不能证明编译通过、运行时行为、UI 表现、release 混淆后的 JNI / 序列化**。尤其 `app/src/main/cpp/asmr_ech.c` 本轮改动量大（并发模型重写），语义靠人工复核，必须真编译 + 真机验证。

---

## 二、第一轮已落地修复 20 处（18 个文件）

### 2.1 主代理（4 处）

| # | 位置 | 严重度 | 问题 → 修复 |
|---|---|---|---|
| 1 | `README.md:52` | LOW | 正文标题陈旧写「版本：v2.5.0」，与 `app/build.gradle.kts:19 versionName = "2.9.5"` 矛盾 → 改为 v2.9.5 |
| 2 | `app/src/main/cpp/asmr_ech.c:340` | **HIGH** | `c->head = malloc(MAX_HEADER)` 未初始化；首次 `ssl_read_into` 返回 0 时 `break` 发生在任何 NUL 写入前，`strstr(c->head, "\r\n\r\n")` 读未初始化堆 → UB。→ `calloc(1, MAX_HEADER)` |
| 3 | `app/src/main/java/com/asmr/player/ui/screens/settings/SettingsScreen.kt:400` | MEDIUM | `SubtitlePalette`（`:548-551`）是 RGB-only int（如 `0xF3EC`），`Color(color)` 按 ARGB 解析使 alpha=0 → 色板全透明。→ `Color(color or 0xFF000000.toInt())`，与 `PlayerScreen.kt:335` 同款；修显示而非存值，避免与 `SettingsStore.kt:42` 默认 `0xFFF3EC` 格式冲突 |
| 4 | `app/src/main/java/com/asmr/player/ui/screens/library/LibraryViewModel.kt:77` | MEDIUM | 历史续播 `playbackQueue.build(scoped, entity.coverPath, false)` 硬编码 false，忽略 `DownloadEntity.nsfw` → `entity.nsfw` |

### 2.2 player / UI 切片（8 处，子代理 `9835bac7`）

| # | 位置 | 严重度 | 问题 → 修复 |
|---|---|---|---|
| 5 | `player/PlaybackService.kt:171-183` | **HIGH** | `onDestroy()` 未移除 TYPE_APPLICATION_OVERLAY、未 cancel `scope`/`lyricsScope`、未 `player.removeListener(playerListener)` → 服务死亡泄漏。补齐清理 + `:38-40 hideLyrics()` + `:29 import kotlinx.coroutines.cancel` |
| 6 | `player/LyricsOverlay.kt:182` | MEDIUM | `Color.argb((alpha * 255).toInt(), …)` 在 applyStyle 路径 alpha 越界时抛 IllegalArgumentException → `alpha.coerceIn(0f, 1f) * 255` |
| 7 | `player/SleepTimer.kt:71-72` | MEDIUM | 曲目结束 AUTO 切换原为 detached `scope.launch`，cancel/unbind 无法取消约 6s 淡出且重复 AUTO 堆叠 → `if (reason == …_AUTO && job == null) { job = scope.launch { … } }`，`:102 job = null` 自清。绝对截止倒计时（v2.5.0）未动 |
| 8 | `player/PlayerConnection.kt:182-185` | MEDIUM-HIGH | ticker 断连分支原只置 `controller = null`，不 removeListener/release → 每次重连泄漏 MediaController。→ `runCatching { current?.removeListener(listener); current?.release() }` |
| 9 | `ui/screens/player/PlayerViewModel.kt:108` | MEDIUM | `textCache` 无界，与 `README.md:269` 64-entry 声明不符 → 写入前 `if (textCache.size >= 64) textCache.clear()` |
| 10 | `ui/screens/player/PlayerScreen.kt:618` | MEDIUM | QueueSheet `itemsIndexed` 无 key，isCurrent 刷新触发全量重组 → `key = { index, entry -> "${entry.mediaId}#$index" }` |
| 11 | `ui/components/WorkCard.kt:59` | LOW | 删 no-op `.then(Modifier)` |
| 12 | `ui/screens/library/LibraryScreen.kt:28-34` | LOW | 删重复 import |

### 2.3 core / data 切片（1 处，子代理 `8424e05d`）

| # | 位置 | 严重度 | 问题 → 修复 |
|---|---|---|---|
| 13 | `data/backup/BackupManager.kt:16,22-29,31,61` | MEDIUM | `export`/`importMerge` 的 suspend `runCatching` 吞 `CancellationException`（违反 README v2.5.0）。→ 新增 `private inline fun <T> resultOf(...)` rethrow 取消，与 `AsmrRepository.kt:121-128`、`SourceRouter.kt:63-70` 既有模式对齐；inline 使挂起 lambda 合法 |

### 2.4 network / download 切片（7 处，子代理 `0324255a`）

| # | 位置 | 严重度 | 问题 → 修复 |
|---|---|---|---|
| 14 | `download/DownloadService.kt:261` | **HIGH** | 发布后 SIZE 校验拿 `temp.length()` 作预期，但 `writeDocument():292` 已 `temp.delete()`，`File.length()` 返回 0 → `published(>0) != 0` 恒真 → **每个 MediaStore 下载都在末校验失败并删除刚发布文档**。→ 改用 `written`（真实字节数） |
| 15 | `data/remote/Upstream.kt:28-30` | MEDIUM | `PinnedDns.lookup` 对任意 host 调 `SeedProvider.addresses`，`merge()` 恒追加 fallbackSeeds，把 `http://127.0.0.1:<port>/fetch` 解析成 Cloudflare IP 破坏隧道 → 非 `.asmr.one`/`niptan` 直接 `Dns.SYSTEM.lookup` |
| 16 | `download/DownloadManager.kt:76` | MEDIUM | `DownloadFiles.fileName` 第三参误传完整 `track.streamUrl`（含 `/`、`:`），`saveScript():317/324` 用 `substringBeforeLast('.')` 派生 `.vtt` → 非法文件名。→ `"wav"`（真实扩展名由 `:230/244` 嗅探） |
| 17 | `data/remote/Network.kt:48,52` | MEDIUM | `cover()`/`stream()` 用原始 `baseUrl.trimEnd('/')`，与 `BaseUrl.isValid/isUsable` 接受无 scheme 输入不一致 → 拼出 `example.com/api/...` 相对地址。→ `BaseUrl.normalize(baseUrl).trimEnd('/')`，两处 |
| 18 | `data/remote/SeedProvider.kt:29` | MEDIUM | `memory` 普通 `mutableMapOf` 被 OkHttp 线程池 / EchTunnel 线程 / 启动协程并发读写 → `ConcurrentHashMap` |
| 19 | `download/DownloadService.kt:394` | MEDIUM | `speedMarks` 普通 HashMap 被最多 3 个并发下载协程共享 → `ConcurrentHashMap` |
| 20 | `download/DownloadService.kt:167-169` | MEDIUM | `downloadOne()` URL 回退循环 `catch (error: Throwable)` 吞 `CancellationException`，取消时标 FAILED 并继续试下一 URL → 在 Throwable 之前插入 `catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }` |

---

## 三、第二轮「都修」全部落地（4 项产品决策 + 3 组子代理 19 项 + 主代理自留 4 组）

### 3.1 决策 1 — `subtitle_offset` 双 key 并存（HIGH，跨 6 文件）

用户选择「两个功能并存」：设置页滑条继续管纵向位置 dp，播放页 ±1s/±0.2s 按钮真正实现歌词时间偏移并独立落库，互不覆盖。

| 位置 | 修复 |
|---|---|
| `data/prefs/SettingsStore.kt:55-56` | `AppSettings` 新增 `val subtitleTimingOffset: Int = 0`（注释标明与 `subtitleOffset`(dp) 互不覆盖）；原 `subtitleOffset`（Y）保留 |
| `data/prefs/SettingsStore.kt:82-83` | `Keys` 新增 `SUBTITLE_TIMING_OFFSET = intPreferencesKey("subtitle_timing_offset")`；原 `SUBTITLE_OFFSET = intPreferencesKey("subtitle_offset")` 保留给 Y |
| `data/prefs/SettingsStore.kt:109-110` | `exportMap()` 同时导出两个字段（备份向后兼容：老备份无新字段时 `optIntIn` 返回 null，默认 0） |
| `data/prefs/SettingsStore.kt:148-149` | `importMap()` 新增 `json.optIntIn("subtitleTimingOffset", -5_000, 5_000)?.let { prefs[Keys.SUBTITLE_TIMING_OFFSET] = it }` |
| `data/prefs/SettingsStore.kt:180` | `settings` Flow 增加 `subtitleTimingOffset = prefs[Keys.SUBTITLE_TIMING_OFFSET] ?: 0` |
| `data/prefs/SettingsStore.kt:241-243` | 新增 `suspend fun setSubtitleTimingOffset(value: Int)` |
| `ui/screens/player/PlayerViewModel.kt:38-47` | `val subtitleTimingOffset: StateFlow<Int>` + `fun adjustSubtitleTimingOffset(delta: Int)`（读当前值 → `coerceIn(-5_000, 5_000)` → 落库） |
| `ui/screens/player/PlayerScreen.kt:95,314-321` | `collectAsStateWithLifecycle()`；浮动歌词 cue 查找 `val adjusted = state.positionMs - subtitleTimingOffset; lyricCues.indexOfLast { adjusted >= it.startMs }` |
| `ui/screens/player/PlayerScreen.kt:403-406` | ScriptSheet 调用改传 `subtitleTimingOffset` 与 `viewModel::adjustSubtitleTimingOffset` |
| `ui/screens/player/PlayerScreen.kt:681,690-693,728` | ScriptSheet 形参改名；`:692 val adjusted = positionMs - subtitleTimingOffset`；`:693 remember(cues, positionMs, subtitleTimingOffset)` 内用 `adjusted`；文案「偏移 ${subtitleTimingOffset}ms」 |
| `player/PlaybackService.kt:133-168` | `startLyrics()` 新增 `var timingOffsetMs = 0`、settings collect 中 `timingOffsetMs = value.subtitleTimingOffset`（`:144` 仍读 `value.subtitleOffset` 给 Y）；`:167 val adjusted = state.positionMs - timingOffsetMs; val index = cues.indexOfLast { adjusted >= it.startMs }` |
| `ui/screens/settings/SettingsScreen.kt:343-352` | **未改**：滑条 `60f..400f` 继续使用 `state.subtitleOffset`/`setSubtitleOffset`（Y），与新 key 完全隔离 |

语义：正值让歌词延后（落后音频）出现；播放页、台本面板、系统悬浮歌词三处 cue 查找一致应用该偏移。

### 3.2 决策 2 — 严格 TLS 全程强制校验（用户覆盖「保持现状」建议）

| 位置 | 修复 |
|---|---|
| `app/src/main/cpp/asmr_ech.c:271-273` | `int use_verify = verify_enabled && attempt < 2;` → `int use_verify = verify_enabled;` → 严格模式三段握手回退**全部** `SSL_set_verify(..., SSL_VERIFY_PEER, NULL)`，第三段不再降级为「不校验」；非严格模式仍 `SSL_VERIFY_NONE`，兼容优先不变 |
| `app/src/main/cpp/asmr_ech.c:297-309` | hostname mismatch 守卫由全局 `g_strict` 改为本次请求的 `strict_snapshot`，避免并发设置切换时误判 |
| `README.md:9-10` | 同步文档：「开启后三段握手回退全部强制校验系统 CA 证书链 + 证书域名与主机一致，不再在最后一段降级为『不校验』」；「严格模式下三段均带完整证书链与域名校验，证书不匹配即失败（可用性下降，换取中间人防护）」 |
| `ui/screens/settings/SettingsScreen.kt:265` | 设置页文案同步为「开启后三段握手回退全程强制校验证书链与域名，不再降级，证书不匹配时首页会打不开」 |

`README.md:8`「默认关闭严格校验」不变；`README.md:16/:22` 历史 changelog 条目仍记录旧降级行为，属历史记录，按惯例不动。

### 3.3 决策 3 — 睡眠预设以代码为准

`ui/screens/player/PlayerScreen.kt:553 listOf(15, 30, 45, 60)` 保留；`README.md:71`「15/30/60/90 分钟」→「15/30/45/60 分钟」。

### 3.4 决策 4 — 删除死配置

删除前全仓 grep 确认零引用（`grep FileProvider|fileprovider|notification_channel_playback|file_paths` 于 `app/src/main` 返回 `No matches found`）：

| 位置 | 动作 |
|---|---|
| `app/src/main/AndroidManifest.xml`（现 55 行） | 删除整个 `<provider android:name="androidx.core.content.FileProvider" … android:authorities="${applicationId}.fileprovider" … >` 块；日志导出本就走 SAF（`SettingsScreen.kt:86-88` → `SettingsViewModel.kt:67-78` `contentResolver.openOutputStream`） |
| `app/src/main/res/xml/file_paths.xml` | **删除文件**（删除前 `GetFullPath` 验证目标路径与内容含 `<files-path name="downloads"` + `<cache-path name="cache"` 才执行） |
| `app/src/main/res/values/strings.xml`（现 5 行） | 删除未用 `notification_channel_playback`「播放控制」（PlaybackService 通知由 media3 内部管理）；保留 `notification_channel_download` |

现 `app/src/main/res/xml/*.xml` 恰 3 个：`backup_rules.xml`、`network_security_config.xml`、`data_extraction_rules.xml`。

### 3.5 native C 全量并发与健壮性重构（14 处替换，493 行，`asmr_ech.c`）

用户「都修」范围内；**本沙箱无编译器，以下改动未编译验证，上线前必须真编译**。

| 位置 | 问题 → 修复 |
|---|---|
| `:23` | 新增 `#include <pthread.h>` |
| `:49-53` | 全局 `static char g_last_error[256]` → `static pthread_mutex_t g_ctx_lock = PTHREAD_MUTEX_INITIALIZER;` + `static __thread char tls_last_error[256];` + `static int g_strict = 0;` |
| `:55-60` | `set_last_error` 的 `vsnprintf` 目标改 `tls_last_error` → **每线程独立 last error**，消除并发请求串味（对齐 `README.md:21`「lastError 返回本次失败原因」） |
| `:81-89` | 新增 `static SSL_CTX *acquire_ctx(int *out_strict)`：加 `g_ctx_lock` → `ensure_ctx()` → 快照 `g_strict` → `result = g_ctx` → `SSL_CTX_up_ref(result) != 1` 则 NULL → 解锁 → 返回带新增引用的 ctx（调用方必须 `SSL_CTX_free`；`ssl.h:78` 确认 `SSL_CTX_up_ref` 存在且成功返回 1） |
| `:208-215` | `open()` 头改为 `tls_last_error[0] = '\0'; int strict_snapshot = 0; SSL_CTX *ctx = acquire_ctx(&strict_snapshot); if (!ctx) return 0;` |
| `:224-231` | `Conn *c = NULL;` + 6 个 `GetStringUTFChars` 结果 NULL 检查 `if (!host \|\| !path \|\| !ip \|\| !ech \|\| (jrange && !range) \|\| (jua && !ua)) { set_last_error("out of memory while reading arguments"); goto fail; }`，再 `c = calloc(1, sizeof(Conn));` |
| `:242` | `verify_enabled = (SSL_CTX_get_verify_mode(ctx) != SSL_VERIFY_NONE)`（用本次快照 ctx，不再读全局） |
| `:258` | `c->ssl = SSL_new(ctx)`（配合 `up_ref`，`setStrict` 释放全局引用不会造成 UAF） |
| `:312-338` | `char req[2048]; snprintf(...)` → 动态分配：`const char *fmt`（range 有/无两分支）、`int need = snprintf(NULL, 0, fmt, ...)`、`size_t req_cap = (size_t) need + 1;`、`char *req = malloc(req_cap);`、`snprintf(req, req_cap, fmt, ...)`、`int send_rc = send_all(...)`、`free(req);`、`if (send_rc != 0) goto fail;` → 消除超长 path 截断成畸形请求 |
| `:370-388` | 成功 / `fail:` 两条清理路径全部 `ReleaseStringUTFChars` 改 NULL 安全（`if (host)` 等、`if (jua && ua)`），并各加 `SSL_CTX_free(ctx);` 释放本请求引用 |
| `:391-405` | `setStrict` 全程 `pthread_mutex_lock(&g_ctx_lock)` 保护，只释放全局引用（并发 `open` 各自持有引用） |
| `:419-420` | `header()` 增加 `if (!name) return NULL;`（`GetStringUTFChars` OOM 保护） |
| `:488-493` | `lastError()` 改读 `tls_last_error` |

人工语义复核：C99 `goto fail` 跨非 VLA 声明合法（`fail:` 不引用被跳过变量）；`snprintf(NULL, 0, fmt, args)` 在 bionic 定义良好；`-Wformat-security` 因有格式参数不触发；`SSL_CTX_up_ref` 返回 1 判定正确；锁的 lock/unlock 计数 2/2 平衡；`SSL_CTX_free(ctx)` 恰 2 处（成功 + fail）与 `acquire_ctx` 一一对应；全文花括号 66/66 平衡。

### 3.6 SettingsStore 备份导入字段校验（LOW → 已修）

`data/prefs/SettingsStore.kt:22-39` 新增两个顶层私有扩展 `optFloatIn(name, min, max)`（`!has(name)` → null；`optDouble().toFloat()`；`isNaN() || isInfinite()` 丢弃；`coerceIn`）与 `optIntIn(name, min, max)`（`Number`/`String` 安全解析 + `coerceIn`）；`:140-152` 的 8 个数值字段全部改走它们：`lastSpeed 0.5f..2f`、`lastRepeatMode 0..2`、`subtitleSize 11f..30f`、`subtitleAlpha 0.3f..1f`、`subtitleOffset 0..400`、`subtitleTimingOffset -5_000..5_000`、`subtitleX -200..200`、`downloadConcurrency 1..5`。畸形备份 `"lastSpeed":"abc"` 不再写入 NaN 喂给倍速，`"downloadConcurrency":"x"` 不再写入 0。

### 3.7 子代理「都修」批次 A — core / 备份（2 文件，子代理 `6c675caa`）

| 位置 | 修复 |
|---|---|
| `data/backup/BackupManager.kt:5,61-111` | 新增 `import androidx.room.withTransaction`；`importMerge` 把 URI 流读取 / `JSONObject(text)` / `require(schema == SCHEMA)` / 全部实体与 session 解析放在**事务外**，`:91 val db = AppDatabase.get(context)`，一个 `:94-108 db.withTransaction { … }` 包住全部写（favorites upsert、history `existing == null \|\| entity.updatedAt > existing.updatedAt`、`settings.importMap`、`PlayerSession.save`）→ 畸形 JSON 中途失败不再部分写入却整体报失败。保留 `resultOf` rethrow 取消、结果字符串、`AppLog.i` |
| `AsmrApp.kt:52-62` | appScope.launch 内 `var lastStrictTls: Boolean? = null`（collect 外），`if (EchNative.available && value.strictTls != lastStrictTls) { EchNative.setStrict(...); lastStrictTls = ... }` → 去掉每次 settings 发射的冗余 JNI，缩小 `setStrict`/`SSL_new` 窗口；记忆值仅在成功 apply 后更新，失败下轮重试。v2.9.5 启动顺序保留：`:41 instance = this` → `:42 AppLog.installCrashHandler()` → `:44 settings = SettingsStore(this)` → `:50+ appScope.launch` |

编译契约复核：`AppDatabase.kt:13 : RoomDatabase()`；`Daos.kt:21-22,43-44` 均 suspend upsert/find；`SettingsStore.kt:99 importMap` suspend；`PlayerSession.kt:23 save` 非 suspend；`resultOf` 为 inline → `withTransaction` 内调用 suspend 合法。

### 3.8 子代理「都修」批次 B — player / UI（6 文件，子代理 `2a0a4a9a`）

| 位置 | 修复 |
|---|---|
| `player/PlayerConnection.kt:243-245` | `durationMs = if (duration > 0) duration else 0L` → `else _state.value.durationMs` → TIME_UNSET 事件不再清零，与 ticker `:200 else it.durationMs` 一致，slider 不塌缩 |
| `player/PlayerConnection.kt:69,104-116` | 新增 `private var retryJob: Job? = null`；onPlayerError `val captured = controller` → `retryJob?.cancel()` → launch 内延时后 `if (controller !== target \|\| !target.isConnected) return@launch` → 重连后延时 lambda 不再作用于 stale controller |
| `player/PlayerConnection.kt:121-137` | `warmUp` 在 `if (connecting != null) return` 前释放非空但已断连的 controller（先置 `controller = null` 再 `removeListener`/`release`，防 double-release） |
| `player/LyricsOverlay.kt:194-200,212-221` | `show()` 权限被撤 / `dismissed` 时先 `hide()` 再 return；`hide()` 改 `runCatching { removeView }.onSuccess { attached = false }.onFailure { if (root.parent == null \|\| root.windowToken == null) attached = false }` → view 残留状态不再错乱 |
| `player/LyricsOverlay.kt:75-86,1-17` | 删 `SDK_INT >= O` 死分支，只留 `TYPE_APPLICATION_OVERLAY`，移除未用 `import android.os.Build`（minSdk 26 == O） |
| `ui/screens/player/ScriptParser.kt:86-104` | `LRC_TIME.find(line)` → `findAll(line).toList()`；`content = line.substring(matches.last().range.last + 1).trim()`；`matches.forEach { val (m, s, ms) = match.destructured; entries += … }` → 多时间戳行不再丢 cue。保留 `fraction(raw)=raw.padEnd(3,'0').toLong()`（"5"→500/"05"→50/"005"→5，毫秒精度 v2.5.0 正确） |
| `ui/nav/AppRoot.kt:237-242` | `val selected = if (item.route == Routes.SEARCH) currentRoute?.startsWith(Routes.SEARCH) == true else currentRoute == item.route` → `search/{keyword}` 高亮搜索 tab |
| `ui/screens/library/LibraryViewModel.kt:97,118-119` | `playDownload` 增 `putBoolean(PlaybackExtras.KEY_NSFW, entity.nsfw)` + `.setArtworkUri(if (entity.nsfw \|\| artwork.isBlank()) null else Uri.parse(artwork))` → 敏感作品不向通知栏/锁屏下发封面（对齐 `MediaItemFactory.kt:52/:58`、`README.md:328`） |
| `ui/screens/detail/DetailViewModel.kt:13,42-43,53-74` | 新增 `Job` import、`loadJob`/`generation`；`load()` 用 `loadJob?.cancel(); val token = ++generation; …; if (token != generation) return@launch` → 快速重试点击竞态消除（对齐 `SearchViewModel.kt:70-80`） |

### 3.9 子代理「都修」批次 C — network / download（6 文件，子代理 `43b7532a`）

| 位置 | 修复 |
|---|---|
| `data/remote/SourceRouter.kt:53-56` | PROXY 成功分支加 `directJob.cancel()` → `call()` 不再等慢 DIRECT（最长 22s）才返回，1.5s 抢先生效；DIRECT-win 的 `proxyJob.cancel()` 与 `settleOutcome` 取消上抛未动 |
| `data/remote/EchTunnel.kt:48-79` | `boot()` 整段 try/finally：`:72-78 finally` 关 ServerSocket、`port = 0`、`started = false` → 任何退出均可重试；accept 错误 `AppLog.w("TUNNEL", …)` + `Thread.sleep(200L)` 退避，消除忙循环 |
| `data/remote/EchTunnel.kt:208-212` | relay 增 `EchNative.header(handle, "location")?.let { append("Location: ").append(it).append("\r\n") }` → `Upstream.api.followRedirects(true)` 经隧道的 3xx 生效（native `asmr_ech.c:386` 通用 `header_value` 支持任意头名） |
| `data/remote/EchTunnel.kt:85-86` | `URLEncoder.encode(url, "UTF-8").replace("+", "%20")` → relay `:112 Uri.getQueryParameter` 不再破坏含字面空格的 URL；`wrap()` 幂等未动 |
| `MainActivity.kt:63-72` | `onCreate` 在 `setContent{}` 后 `intent?.let { if (it.action == ACTION_PICK_DOWNLOAD_TREE) { treePicker.launch(null); it.action = null } }` → 冷启动（下载中退出界面 / Activity 被回收而前台 Service 仍在跑）也能弹目录选择；`onNewIntent:42-47` 未动，`DownloadService.kt:458-467` 已带 NEW_TASK\|SINGLE_TOP |
| `download/DownloadRuntime.kt:3,6,8,48-64` | `startService` 包 try/catch，`SDK_INT >= S && error is ForegroundServiceStartNotAllowedException` → `AppLog.w("DL", "后台启动下载服务被系统拒绝，等待前台时机重试", error)` + return，其他异常 `throw error` → `FileSweeper.kt:30` 后台 appScope 调用不再让清扫协程静默终止 |
| `data/local/CacheJanitor.kt:16-53` | 建 `activeParts`（QUEUED/RUNNING/PAUSED → `"dl_${trackHash.replace('/', '_')}.part"`）；`:32` >3 天陈旧删除与 `:48` >120MB LRU 淘汰均跳过 activeParts → 可续传 .part 不再被误删。阈值不变 |
| `download/DownloadStorage.kt:30-65,123-132,134-157` | `createDocument()` 改用 `DocumentsContract.createDocument` 实际返回 URI 作父文档；新增 `findChild()`（按 `COLUMN_DISPLAY_NAME` 查 `buildChildDocumentsUriUsingTree` 后 `buildDocumentUriUsingTree`）先查后建 → 重试幂等；`documentExists()` 改 `contentResolver.query(uri, [COLUMN_DOCUMENT_ID], …)?.use { cursor -> cursor.moveToFirst() } ?: false` → 目录 URI 正确判定。`IS_PENDING` 与 MediaStore content URI 未动 |
| `download/DownloadStorage.kt:49` | 主代理复核补修：`if (existing != null) return existing` → `return@runCatching existing`（表达式体 `= runCatching { … }.getOrNull()`，同 lambda `:44` 已用 `return@runCatching null`；避免 inline 表达式体裸 return 的编译隐患） |

`ui/screens/player/PlayerViewModel.kt:74,85-130` 另由主代理补 `renderGeneration` token + 5 处 `if (token != renderGeneration) return` 守卫，修 `selectScript` 与 init `collectLatest` 的 last-write-wins 竞态。

### 3.10 顺手对齐的文档 / 资源一致性

| 位置 | 修复 |
|---|---|
| `ui/screens/settings/SettingsScreen.kt:251` | 陈旧文案「封面加模糊与 18+ 标记」→「列表里敏感作品的封面用纯黑遮罩覆盖，不显示 18+ 标记」，与 `README.md:324-327` 一致 |
| `app/src/main/res/xml/data_extraction_rules.xml:12-16` | `<device-transfer>` 补 `<exclude domain="file" path="logs/" />`，与 `:7-11 cloud-backup` 及 `backup_rules.xml:11-13` 三者一致 |

---

## 四、剩余未修 / 刻意保留 / 已排除误报

### 4.1 按用户裁决保留（1 项）

- **Room schema JSON 同构矛盾**（`app/schemas/com.asmr.player.data.local.AppDatabase/7.json:5 identityHash "ee9ddc3e3e63e072cea79dc3e1487796"` = `8.json:5`，且 7.json 已含 `history.nsfw`/`downloads.nsfw`/`favorites.status`；但 `DbMigrations.kt:92-95 MIGRATION_7_8` 仍 `ALTER TABLE … ADD COLUMN nsfw`）。
- 用户选择「**标注为构建后再校正（推荐）**」→ **不改 JSON、不动迁移**。运行时 Room 不读 JSON 故零运行风险；但真实 v7 带列时 ALTER 会报 `duplicate column name: nsfw`，且 MigrationTestHelper 会失效。已列入第五节上线清单（真机构建后跑 schema 导出 / MigrationTestHelper 校正）。

### 4.2 明确不改的理论项（1 项）

- `download/DownloadService.kt:415 ((downloaded * 100L) / total)` 溢出需 >92PB，实际不可达。

### 4.3 保持原状的已文档化设计取舍（勿回退）

- NSFW 纯黑遮罩且无 18+ 徽标（`README.md:324-327`）；
- chunked 解码在 Kotlin 层而非 native（`EchTunnel.kt:196-232`，native `read_body` 返回原始字节是分责设计）；
- MediaStore content URI / `IS_PENDING` 写完才发布 / `.nomedia` 撤回（v2.6.5/v2.5.0）；
- `SleepTimer.kt:49-62` 绝对截止倒计时；
- `network_security_config.xml` base-config 允许明文 + 对 asmr.one / kiko-play-niptan.one / cloudflare-ech.com 禁明文；
- `DownloadService.kt` Range 206/200/416 续传、`DownloadFiles.kt:17` hash 含 `/`（v2.4.2）、`DownloadStorage.kt:167-172 deleteDocument` 优先（v2.7.1）；
- `PlayerConnection.kt` timeline-only 队列重建、`error = lastError`；`PlayingBars.kt` 暂停停动画；`StrokeTextView.kt:26-45` stroke-before-super。

### 4.4 复核中排除的误报（避免后续误修）

| 疑似问题 | 结论 |
|---|---|
| native 不解码 chunked、帧头污染正文 | 误报，Kotlin 层负责（见 4.3） |
| `Network.kt:54-60` resolveCover 二次 wrap / `LocalCoverResolver` 重复解析 | 误报，`EchTunnel.wrap:61-69` 幂等（`shouldTunnel` 仅匹配 `.asmr.one`/`niptan`，二次 host=127.0.0.1 原样返回），结果不变 |
| `AppLog.kt:37 timeFormat.get()!!` 崩溃 | 误报，`ThreadLocal.withInitial` 提供 initialValue |
| FileProvider 缺 logs/ 条目导致日志导出失败 | 误报，日志走 SAF；FileProvider 已按决策 4 删除 |
| `PlayerConnection.kt:12 ListenableFuture` 缺依赖 | 误报，media3-session 1.5.0 传递依赖（Guava） |
| 15 处 Kotlin「括号不平衡」 | 误报，字符串模板/字符串内括号；66 文件原始计数 `IMBALANCED=0` |
| 2 处顶层声明重名（`JSONObject`/`DownloadEntity`） | 误报，实为 `BackupManager.kt` 扩展函数被正则按 receiver 归组 |
| `AppRoot.kt:195` 未手动 URLDecoder | 误报，Navigation Compose 2.8.4 自动解码 |
| Kotlin 里 `TODO/FIXME/HACK` 命中 2 处 | 误报，实为 `toDouble()` / `downloadToDocument()` 的大小写不敏感子串；`grep` 大小写敏感扫描 `No matches found` |
| 资源引用 6 处悬空 | 误报，脚本只在 `res/<type>/` 单层找定义，漏了 `res/values/*.xml` 与 `res/mipmap-anydpi-v26/`；修正后 `refs=13 defs=25 dangling=0` |

---

## 五、上线前必须做（按优先级）

1. **一次真实编译（最高优先）**：`.\gradlew.bat :app:assembleDebug`（或 release）+ `:app:lint`。本沙箱缺 `android-35` / NDK `27.0.12077973` / CMake 3.22.1 且 `GRADLE_USER_HOME` 不可写，须在完整 Android SDK 环境执行。**特别验证 `app/src/main/cpp/asmr_ech.c`**：本轮该文件做了 pthread mutex + `SSL_CTX_up_ref` 引用计数 + TLS 变量 + 动态请求缓冲 + 6 处 JNI NULL 检查的重构，且 `setStrict` 与 `open()` 的并发模型已改变，仅靠人工语义复核，**必须真编译 + 真机跑一次 ECH 隧道与严格 TLS 开关**。
2. **真机回归重点**：
   - **下载**：MediaStore 发布后不再被末校验删除（#14）、Range 续传、`.vtt` 台词文件名（#16）、自定义无 scheme 基址（#17）、后台清扫触发下载不再静默失败（3.9）、目录授权冷启动弹窗（3.9）、重复下载不重复建作品目录（3.9）。
   - **播放 / 字幕**：设置页纵向位置滑条与播放页 ±1s/±0.2s 时间偏移互不覆盖、三处歌词（播放页/台本面板/悬浮）同步应用时间偏移（3.1）；字幕色板可见（#3）；切设置/退出/杀服务后悬浮歌词移除、MediaController 无泄漏（#5/#8/3.8）；多时间戳 LRC 完整显示（3.8）；未知时长 slider 不塌缩（3.8）；搜索标签页高亮（3.8）。
   - **NSFW**：历史/收藏/下载三种续播路径均不向通知栏/锁屏下发封面（#4/3.8）。
   - **备份**：导出/导入含新 `subtitleTimingOffset` 字段、畸形 JSON 导入整体回滚不部分写入（3.7）、脏数值字段被拒（3.6）。
   - **网络 / 严格 TLS**：开启严格 TLS 后三段握手全部校验证书链与域名（上游证书不匹配时首页打不开是预期）；隧道 3xx 重定向生效（3.9）、含空格 URL 不破坏（3.9）、PROXY 抢先不再被慢 DIRECT 拖住（3.9）、DoH 种子缓存并发安全（#18）。
3. **Room schema 校正**（按用户裁决）：真机构建后跑 schema 导出 / `MigrationTestHelper`，确认 `7.json` 与 `8.json` 同构问题，再决定是否校正 JSON 或调整 `MIGRATION_7_8`。**当前不改**。
4. **验证脚本自身的教训**（不影响项目）：本环境长多文件 pwsh 脚本易在解析期失败，且 PowerShell 变量名大小写不敏感（`$C` 路径被 `$c` 内容覆盖）；资源扫描必须含 `res/values` 与带限定符目录；TODO 扫描须大小写敏感并排除 `toDouble()` 等子串。

---

## 六、交叉切面一致性核对结果（全部通过）

| 检查 | 结果 |
|---|---|
| JNI 符号与签名（7 个 `Java_com_asmr_player_data_remote_EchNative_*` vs `EchNative.kt` 7 个 external，含 `jobject thiz`、两个可空 jstring NULL 处理） | **7/7 完全一致**；native 改动未动任何导出签名；`app/proguard-rules.pro:21 -keep class com.asmr.player.data.remote.EchNative { *; }` 未动 |
| 内部 import 可解析性（1182 个声明符号 / 66 文件） | 0 悬空；`BuildConfig`/`R` 由 buildConfig/compose 生成；`friendlyMessage`(`Errors.kt:11`)、`storedLocation`(`Entities.kt:69`) 为顶层扩展函数 |
| 第三方 import → Gradle 依赖（387 个唯一 import / 17 个非 androidx） | 全部由 `app/build.gradle.kts:77-108` 覆盖；本轮新增 import 均为既有依赖（`androidx.room.withTransaction`、`kotlinx.coroutines.Job`、`android.app.ForegroundServiceStartNotAllowedException`、`android.os.Build`、项目内 `AppLog`），**未新增任何依赖** |
| 新增 Kotlin 符号配对 | `PlayerViewModel` 的 `first`/`stateIn`/`SharingStarted`/`collectLatest`/`distinctUntilChanged`/`map`/`launch` 均已有 import；`ScriptParser.kt:40 LRC_TIME` 3 捕获组与 `match.destructured` 的 `val (m, s, ms)` 匹配；`AppLog.kt:29 w(tag, message, error?)` 与 `DownloadRuntime.kt:59` 三参调用匹配；`LibraryViewModel.kt:6/:17` MediaMetadata / PlaybackExtras import 存在 |
| 资源引用（13 个 `@type/name` / `R.type.name` 引用 vs 25 个定义） | 0 悬空；删除 `notification_channel_playback` 与 `file_paths.xml` 后全仓 grep 零引用 |
| package 声明 vs 文件路径 / manifest 组件 | 66 文件 0 mismatch；4 组件全 FOUND（删除的 FileProvider 本就零调用，不影响组件） |
| 导航路由 | `AppRoot.kt:66-78` Routes 常量与 `:128-210` 7 个 composable / navArgument 名闭合一致；`Routes.search()` 的 `URLEncoder` + `%20` 替换正确 |
| Room 迁移链 | `AppDatabase.kt:10,29-37` version=8、MIGRATION_1_2…7_8 七段全注册、链 1→8 连续、无 `fallbackToDestructiveMigration`；最终列数 favorites 9 / history 9 / downloads 18 与 8.json 匹配（JSON 同构问题见 4.1） |
| 66 文件括号平衡 / package / 根目录 | `BALANCE_ISSUES=0`；`glob {local.properties,.gradle-home,.build-sdk}` → `No files found`（无探测残留）；根目录仅原始 8 条目 + 本报告 |
| 全仓 `TODO/FIXME/HACK/NotImplementedError` | 0（大小写敏感） |
| 硬编码 URL/IP | 均为设计常量（Upstream 8 个 CF IP、SeedProvider 3 个 DoH、EchTunnel 仅绑 127.0.0.1 等），无密钥泄露 |
| `SYSTEM_ALERT_WINDOW` 权限与 `Settings.canDrawOverlays` 守卫 | 一致 |
| POST_NOTIFICATIONS 动态申请 / SplashScreen 主题链 | 一致 |

改动集合：本会话共 32 个项目文件被修改（末次写入时间 11:47–16:47），另删除 1 个文件 `app/src/main/res/xml/file_paths.xml`；无新增源码文件、无新增依赖、无 DB schema / 迁移链改动、无 public 签名 / 路由 / 数据模型改动（唯一持久化契约变化是决策 1 授权的**新增** `subtitle_timing_offset` prefs key，原 `subtitle_offset` 保留，老备份兼容）。

---

## 七、验证回执

### 7.1 静态断言结果

| 批次 | 结果 |
|---|---|
| RUN1 | `ASSERTIONS_PASSED=72 FAILED=2`：`S1–S3` / `B1–B36` / `C1–C30` / `D1` / `D2` / `D4` 全 PASS（覆盖两轮修复落盘文本、JNI 7/7、manifest 4 组件、死配置零引用、66 文件括号平衡） |
| RUN1 两处 FAIL | **均为验证脚本自身缺陷，已证伪**：`D3` 只在 `res/<type>/` 单层找定义（漏 `res/values` 与 `mipmap-anydpi-v26`）；`D5` 大小写不敏感正则把 `toDouble()`/`downloadToDocument()` 当 TODO。修正后 `PASS[D3-corrected] refs=13 defs=25 dangling=0`、`PASS[D5-corrected]` |
| RUN2 修正版 | `D3/D5/F1–F6` 全 PASS（Y setter / Y slider / system lyrics Y / `optFloatIn`+`optIntIn` 各 1 处 / ≥8 处校验调用 / native mutex lock-unlock 2/2） |
| chunk A（单文件 C 不变量） | `F7–F13` + `F12b/F13b` 全 PASS：`gctxfree=1 ctxfree=2 upref=1`、`strict_snapshot=4`、open 内不再引用 `g_strict`、`use_verify = verify_enabled;`、JNI NULL 检查、`malloc(req_cap)`/`free(req)`、`char req[2048]` 与 `g_last_error` 全消失 |
| F14–F22 | 由 `read` / `glob` 逐项直接确认（事务覆盖 4 组写、inline `resultOf`、仅吞 FGS 异常其余 `throw error`、boot finally 三件事复位、onCreate action、`padEnd(3`、`EchNative.available` 守卫、无探测残留、`res/xml` 恰 3 文件） |

> 另：本环境长多文件 pwsh 脚本连续 5 次 `(no output) [exit code: 1]`（解析期失败），已判定为工具死路，不再重试；上述结论改由 `read`/`grep`/`glob` 与单文件极简脚本独立取得。**无任一断言发现项目代码缺陷**。

### 7.2 覆盖与未覆盖

- **已覆盖**：代码文本正确性、内部引用与契约一致性、改动边界、资源与 manifest 一致性、JNI 签名、native C 语义人工复核、两轮全部修复的逐文件 `read` 复读。
- **未覆盖**：编译、类型检查、native C 实际编译、运行时行为、UI 表现、真机 / 多机型、release 混淆后的 JNI 与序列化（用户 m00106 明确不需要构建）。
- **残留风险**：仅 4.1（schema JSON 校正，用户裁决）、4.2（92PB 溢出理论项）、4.3（刻意设计取舍）、第五节编译与真机验证；**无未修的功能缺陷**。

### 7.3 置信度

**B**（文本与契约证据充分、残留风险有界且已列明；因缺编译与真机验证，尤其 native C 重构未编译，不能给 A）。
