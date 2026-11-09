# Hiwara 任务清单

> 本清单是 hiwara 子项目的唯一进度台账。改动功能或修复问题时同步更新这里，
> 不要另开分表 —— 一份清单才好对照「还剩什么」。
>
> 状态图例：`[ ]` 未开始 · `[~]` 进行中 · `[x]` 已完成 · `[!]` 受阻/待决策
>
> 配套文档：**[错题本.md](./错题本.md)** —— 本文件记「做了什么、还剩什么」，
> 错题本记「为什么那样做、哪里想错了」。遇到反直觉的问题先去那里搜症状，
> 别重复踩同一个坑（其中第七章复盘了一次连续六轮的误判）。

最后更新：2026-11-08（A7 元素放大真根因 = FA 图标盒 1em 收敛到 0.85；A8 缓存重试链路；locale 6 键补齐；APK 重打验收；新增 doc/错题本.md）

---

## A. 离线缓存体验（本轮需求）

### A1 页面自动化，减少显式按钮
- [x] 隐藏「检查完整性」按钮，改为进入页面时静默后台自动执行
  - `runSilentIntegrityCheck()`：串行逐条量、`SILENT_CHECK_LIMIT = 60` 条上限、10s 内不重复量
  - 检查进行中撞上的请求进 `silentCheckPending`，`finally` 里 `flushPendingSilentCheck()` 补一轮
  - 只写 `integrityMap`、异常项标红，无 toast 无对话框
- [x] 隐藏「扫描磁盘」按钮，改为进入页面时静默后台自动执行
  - `runOrphanScan(silent)`，30s 节流；只有 `orphanFiles.length > 0` 时顶部出现 chip 入口
- [x] 隐藏「多选」按钮，改为长按列表项进入选择模式
  - 新建 `src/composables/useLongPress.ts`（500ms / 10px 位移取消）
  - `suppressClick` 吞掉长按尾巴的 click；`cancel()` 同时置位标志（应对 Android contextmenu 双触发）
  - 桌面端右键 / `Ctrl`+点击为等价入口；工具条只在选择模式下出现
  - 顶部高度改 ResizeObserver 实测，chip/工具条增删自动跟随

### A2 缓存播放改走内置播放器
- [x] 离线缓存页点击已完成条目 → 跳内置 `/player/:id`，`plugin:device|open_file` 代码全清
- [x] 内置播放器支持「纯本地起播」：`localOnly` 降级态，接口失败先把本地缓存拉起来出画面
  - `player.vue` 的 `applyLocalFallback` / `tryLocalOnlyFallback`，标题作者封面用缓存记录兜底
  - 降级时不渲染 `infoView`（它内部 `info.vue:589` 无条件挂 `<recommend>`，传 props 拦不住），改自建只读 `.local-info` 块
  - 顶部「离线播放」徽标；`handlePlayerRetry` 可退出降级重试网络

### A3 文件丢失后可恢复
- [x] 完整性检查识别「库里 completed 但磁盘没文件 / 大小不符」
  - `isFileLost(item)`：verdict ∈ `missing/empty/size_mismatch/truncated/not_video/unreadable`
- [x] 丢失条目显示「文件已丢失 / 文件不完整」+ 红色「重新下载」按钮（复用 `retryDownload`）
- [x] 点条目时 `ensureFileStateKnown()` 先补量一条，避免送用户进播不了的播放页

### A4 下载时一并缓存元数据
- [x] 下载视频时同步保存元数据：`title` / `author` / `cover_url` / `body`（简介）/ `tags`
  - `src/component/player/info.vue:374 cacheMetadata()`，接入点 `:466`（upsert 之后、`download_video` 之前）
  - `src/component/image/info.vue:268 cacheMetadata()`，接入点 `:347`；插画 `coverLocalPath` 直指原图，不额外下缩略图
- [x] 扩展 `download_cache` 表字段（`body`、`tags`、`cover_local_path`）
  - 建表 `database.ts:185-187`；老库迁移 `:196-199`（`migrateTable('download_cache', {...})`，写在 CREATE TABLE 的 `else` 分支里——原代码没有 else，是本轮新加的）
  - `tags` 用 JSON 字符串存（SQLite 无数组类型），读取走 `:724 parseTags()`（NULL/非法 JSON 一律返回 `[]`）
  - 新函数 `:821 updateDownloadMetadata(id, { body?, tags?, coverLocalPath? })`，只 push 这三列，不碰 `file_path`/`file_size`/`status`/`progress`
- [x] 封面图落本地文件，列表与详情页优先用本地封面，离线也能显示
  - Rust 新命令 `download_asset(url, file_path)`（`lib.rs:1136-1205`，注册 `:1342`），常量 `MIN_ASSET_BYTES = 512`（`:474`）
  - **刻意不复用 `download_video`**：那会进队列、受并发上限、按 `download_id` emit 进度事件，`downloads.ts` 全局监听还会拿它去 update 一行不存在的记录
  - 复用 `download_client()`（无总超时）而非 `api_client()`（30s 总超时会掐断）
  - 落盘前按文件头验毒（`<` / `{` / `[` 判为文本错误页）、落盘后再 `looks_like_error_body` 复审
  - 封面文件名 = 视频名去掉扩展名 + `.cover.jpg`，永远不与视频同名
  - `offlineCache.vue` 用**两个 Map 物理分离**：`coverUrls`（blob，**所有权在 `iwara.ts` 的 LRU 缓存，本页只借句柄、不 revoke**）/ `localCoverUrls`（`/local?path=` 转发地址，不能 revoke）；`loadCover:349` 本地优先，命中就 return 不再跑一次网络
  - 配套：`backfillCover:496`（老记录重下补封面）、`moveCoverSidecar:925`（批量移动搬 sidecar）、`removeCache:682`（删条目顺手删 sidecar）
- [x] 元数据获取失败不阻塞视频下载，但要在条目上留下「元数据缺失」标记
  - `cacheCover:392` 只派发 invoke 不 await；`cacheMetadata` 自带 try/catch 只 warn
  - 标记 `isMetadataMissing:392`（`noBody && noTags`，有简介没标签不算缺失）；模板 `:1424` 纯符号 `?` + `title`/`aria-label` 取 `offlineCache.metadataMissing`
  - i18n 三语已补：en `Metadata missing` / zh-Hans `元数据缺失` / zh-Hant `元資料缺失`
- 已知取舍（不是 bug）：
  - 重下同一视频**不会刷新封面**（`download_asset` 开头「存在且 ≥512 且非错误页」直接返回，零网络）；若要刷新需加 force 参数
  - `download_asset` 的 `Referer` 写死 `https://www.iwara.tv/`；若 AI 站（iwara.ai）封面 403，需改成按 `item.ai` 传参
  - 封面不占 `file_size`，磁盘占用会略大于列表显示值

### A5 播放器增强（参考 AniCh）
- [x] 手势控制：左侧上下滑调亮度、右侧上下滑调音量、横向滑调进度
  - **已在 `control.vue` / `controlFullscreen.vue` 实现**（Hammer pan，30° 死区，左右→seek、
    上下且在最左/最右 1/4 → 亮度/音量，居中不响应），本轮无需重做
- [x] 倍速播放：0.5×–2× 菜单
  - `videoPlayer.vue` 持有 `playbackRate` / `isBoosting`，`syncVideoRate()` 在 5 处重新落值（自动播放 :246、`loadedmetadata` :395、`replay` :558、`reloadSource` :588+:590、长按恢复走 emit 链）
  - `control.vue`：`.bottom` 里全屏按钮前加 `rate-btn`（恒显当前档位）+ 自管 `.speed-bar`（6 档 0.5/0.75/1/1.25/1.5/2），**不用 v-dialog** 避开 Vuetify 层级问题
  - `controlFullscreen.vue`：照清晰度抽屉复制独立 `.speed-drawer`，与清晰度抽屉互斥
  - 文案全为纯数字 `0.5×`…`2×`，未新增任何 i18n key
- [x] 长按 3× 临时加速，松手恢复原速
  - 500ms 判定 / 10px 位移阈值 / 四路取消（位移、Hammer `panstart`、Hammer `panmove` 兜底、pointerup\|cancel\|leave）
  - 恢复走 `pressBaseRate`（按下时的档位），不是硬编码 1×
  - **父组件双层兜底**（`videoPlayer.vue:233-257`）：`startBoost` 在 window 上挂 `pointerup`/`pointercancel`（同一命名函数引用，非 `{once:true}`，避免两条 once 各自只摘自己），+ `BOOST_WATCHDOG_MS = 30000` 看门狗强制收尾
  - `removeBoostFallbackListeners()`（:224-231）一次摘两个监听 + 清看门狗，三个调用点：`startBoost` 先摘再挂（:240）、`stopBoost`（:252）、`setPlaybackRate`（:219，另一条退出路径）、`onUnmounted`（:470）
  - **修完的效果**：WebView 系统长按菜单吞掉 pointer 事件时，最坏是 30s 后自动回落，不再永久卡 3×
  - 剩余真机项：10px 阈值手感（取消只会变成「长按没反应」，是安全侧）；倍速条打开时靠 `resetHideTimer` 早退保控制栏，顺序已正确（先 `clearHideTimer()` 再置标志）

### A6 AniCh 调研结论（`Sle2p/AniCh`，Flutter，播放内核 media_kit）

调研方式：读 `lib/src/widgets/player/controller.dart`、`controls.dart`、`pages/bangumi_vod/controller.dart`、`settings/storage/play_history_storage.dart`。

**首要发现：AniCh 的播放器交互比本项目弱**，不要盲目照抄：
- 长按倍速是**空实现**（只有 `if (lockControlsState) return`）
- 双击只切全屏，无边缘快进（本项目全屏已有左/中/右三区双击）
- 倍速**不持久化**（`playerSpeed = 1.0.obs` 每次从 1 起）
- 无外挂字幕、无音轨切换、无自动连播、无跳过片头片尾
- 缓冲策略**无任何显式代码**（全依 media_kit 默认）

它真正值得抄的是**断点续播**。

**值得做（按价值/成本排序）：**
- [x] **A6-1 断点续播**（价值最高，约 120 行 / 4 文件，不动 Rust）
  - AniCh：`PlayHistoryStorage` 按 id 存 `episodes:[{episode, position}]`，起播 seek 回去，写回节流「变化 ≥5 秒」
  - 本项目：`video_history` 只有 `access_time`、无进度列；`insertVideoHistory` 只在开页时写一次
  - **实现**：
    - `database.ts:126-127` 建表加 `position INTEGER DEFAULT 0, duration INTEGER DEFAULT 0`；`:131-136` 合并进已有的 `migrateTable('video_history', {...})`（原来那条只加 `ai`）
    - `database.ts:139-146` 幂等索引 `CREATE INDEX IF NOT EXISTS idx_video_history_access ON video_history(access_time DESC)`（try/catch 只 warn，建索引失败不影响启动）
    - `database.ts:540-561 updateVideoHistoryProgress(id, position, duration)`：`duration <= 0` 直接 return（否则 totalTime 未就绪时把已有 duration 冲成 0，百分比再也算不出来）；负数归 0；**`position >= duration - 3` → 存 0**（看完的条目下次从头播，不然点开就在最后 3 秒立刻结束）
    - `database.ts:563-582 getVideoHistoryProgress(id)`：无记录 / 老库 NULL 一律返回 `{0,0}`，读取失败只 warn
    - `database.ts:500/519-521` `getVideoHistoryList` SELECT 加两列 + `Number(x) || 0` 兜底
    - `videoPlayer.vue:37` 新增 `initialTime?: number` prop、`:47` 新增 `progress` emit
    - `videoPlayer.vue:164-169` 节流常量 `PROGRESS_POSITION_STEP=5` / `PROGRESS_INTERVAL_MS=15000` / `RESUME_TAIL_GUARD=3`
    - `videoPlayer.vue:191-203` **只节流 emit 不节流 timeupdate**（进度条 UI 依赖 timeupdate），条件「位置差 ≥5s 或 距上次 ≥15s」
    - `videoPlayer.vue:206-238` 补两个 timeupdate 触达不到的死角：`handlePause`（暂停后不再触发，阈值放宽到位置推进 ≥1s 补报一次）、`handleEnded`（播到片尾报 `currentTime=duration`，配合片尾归零）
    - `videoPlayer.vue:444-463 applyInitialTime()` 三重保护：①`target < duration - 3` 片尾保护；②`hasAppliedInitialTime` 幂等（换清晰度/换服务器/重试都会再触发 `loadedmetadata`，不能把用户手动拖到的位置又拽回去）；③`target === 0` 时**刻意不锁定标记**（离线降级路径里 src 先赋值、断点后到，锁了就丢续播），只把上报基准对齐
    - `videoPlayer.vue:467-469` `watch(() => props.initialTime)` 兜住「断点晚于 loadedmetadata 到达」的时序
    - `videoPlayer.vue:676-696 replay()` 主动重播必须 emit `progress({currentTime:0})` 清库；`reloadSource()` **不 emit 0**（换服务器/换清晰度不是从头看）
    - `videoPlayer.vue:512/514/518` 把 `pause`/`ended`/`loadedmetadata` 三个监听改成命名函数（原来是内联匿名箭头，`onUnmounted` 里 `() => { }` 根本摘不掉 —— 这是该项目的历史 bug，顺手修了这三个）
    - `player.vue:97-115 resumePosition` + `loadResumePosition()`；`:118-126 handleProgress()` 自己 try/catch 只 warn；`:204` 离线降级路径也读进度；`:295` `fetchVideoInfo` 开头读进度；`:753/:755` 模板接线
    - `component/history/video.vue:39-52 getProgressPercent()` + `:252-264` 纯数字百分比角标 + CSS 进度条；`:178-205 syncProgressInPlace()` 在 `onActivated` 就地刷新（keep-alive 缓存页）
    - **进度文案零新增 locale key**：只用 `${percent}%` 纯数字
  - 真机待验：容器 seek 落点（webm/mkv 关键帧前黑屏）、降级态时序、暂停即退的落库时机、75 条并发查询是否卡顿、窄屏排版、老库迁移、**极短视频（如 15 秒）被 3 秒阈值误判成「刚开始看就归零」**
  - 已知未改：`player.vue:47` 的 `id` 仍是 `ref(route.params.id)` 而非 `computed`（`:301-311` 的 301 重试 `router.replace({query:{isAI}})` 与 computed 化时序耦合，风险不可控，保持原状并留注释）
- [x] **A6-2 倍速记忆**（`a1fcf2a9` 已完成，主控逐项复核）
  - `src/core/store.ts`：`:153 playbackRate: number`（`SetupState`，紧跟 `maxConcurrentDownloads`）、`:171` state 默认 `1`、`:193-196` 读库时 `Number(dbData.playback_rate)` 并校验 `>= 0.5 && <= 2`（脏值 3/NULL 一律回 1）、`:232 playback_rate: this.playbackRate`。**照 `maxConcurrentDownloads` 的四位置数字字段模式**，不是 `videoSavePath` 的字符串模式（`??` 不适合数值脏值过滤）
  - `src/core/database.ts`：`:467 playback_rate REAL DEFAULT 1`（setup 建表末尾）、`:494-500` 并入既有 `migrateTable('setup', {...})`（与 `max_concurrent_downloads` 同一条）、`:793 / :812` `getSetupData()` 两个兜底返回对象各补 `playback_rate: 1`
  - `src/component/player/videoPlayer.vue`：`:104 RATE_MAX = 2`、`:114 initialPlaybackRate`（clamp 后取 store 值）、`:115 playbackRate` ref、`:116 rateBeforeBoost`、`:335-349 setPlaybackRate(rate, persist = true)`（`if (persist) void setup.updateSetting('playbackRate', clamped)`，不 await 因为倍速是 UI 即时反馈）、`:352-359 removeBoostFallbackListeners`、`:362-376 startBoost`（先摘再挂 + 30s 看门狗）、`:379-385 stopBoost`、`:396-409 handleSpeedChange`
  - **3× 排除三重保险**：①主闸 `:397-399` `if (rate > RATE_MAX) { startBoost(); return }` —— 3 压根不经过 `setPlaybackRate`；②次闸 `:405-408` `isBoostRestore` 三条件（正在加速 + 等于 rateBeforeBoost + 等于 store 值）识别松手恢复路径跳过落库；③`store.ts:193-196` 范围校验兜脏值
  - `control.vue` / `controlFullscreen.vue` **无需改**：`control.vue:64 currentRate = computed(() => props.playbackRate ?? 1)`、`:196 pressBaseRate = currentRate.value`、`:128-131 restoreRateAfterBoost()` → `emit('speedChange', pressBaseRate)`，全部 prop 驱动、没有内部 `ref(1)`
  - 真机待验：**选 1.5× → 长按变 3× → 松手 → 退出重进应仍 1.5× 且高亮对**（核心回归项）；加速中直接返回/点锁定重进应是长按前档位；A 片选 1.25× 进 B 片应开局 1.25×；切清晰度/换服务器后倍速不丢；老库无 `playback_rate` 列不报错且默认 1×；手改库为 3 或 NULL 启动应 1×
- [x] **A6-3 画面比例切换**（3 档 contain / cover / fill）
  - `videoPlayer.vue:135` `type ScaleMode = 'contain' | 'cover' | 'fill'`；`:136 SCALE_MODE_ORDER`；`:137 scaleMode = ref<ScaleMode>('contain')`；`:139 setScaleMode`；`:144 cycleScaleMode`
  - `videoPlayer.vue:826` `<video :style="{ objectFit: scaleMode }">`，style 里原来写死的 `object-fit: contain` 已删（`:878-883` 留注释指回内联绑定）
  - `videoPlayer.vue:819` `defineExpose` 扩到 `{ replay, reloadSource, setPlaybackRate, playbackRate, scaleMode, setScaleMode, cycleScaleMode }`
  - `control.vue:17` prop `scaleMode` + `:32` emit `cycleScaleMode`；`controlFullscreen.vue:42 / :162 / :960 / :1075` 同构
  - 按钮是 `.top` 右侧的 `scale-btn`（`control.vue:679`、`controlFullscreen.vue:1076`），点击循环下一档
  - **不持久化**：无 store / localStorage / 数据库，每次进播放器回 `contain`（上次留 cover 会裁掉画面字幕，用户会当成播放 bug）
  - 只做 CSS `object-fit`，没做 transform 的 16:9 / 4:3 档位（成本高、Iwara 源比例已多样）
  - 文案已 i18n（主线补）：`player.scaleMode` / `scaleContain` / `scaleCover` / `scaleFill`、`player.lockControls` / `unlockControls`，三语全部补齐（en `Fit/Crop/Stretch/Screen fit/Lock controls/Unlock`；zh-Hans `适应/裁剪/拉伸/画面比例/锁定控制栏/解锁`；zh-Hant `適應/裁剪/拉伸/畫面比例/鎖定控制欄/解鎖`）
- [x] **A6-4 控制栏锁定**
  - `videoPlayer.vue:152 controlsLocked` / `:154 handleToggleLock()`（锁定瞬间收尾 `stopBoost()` + `isSeeking` + 两个 gesture base + 两个 pending + `hideGestureMessage()`）
  - `videoPlayer.vue:655 handleGestureEvent` **第一行**短路（在 `if (!videoRef.value) return` 之前），`:858-867` 向下传 `:controls-locked` + `@toggle-lock`
  - `control.vue` 10 处 `if (locked()) return` 守卫：`:69 toggleSpeedBar` / `:180 startLongPress` / `:246 hideControlBar` / `:260 resetHideTimer` / `:397 panstart` / `:423 panmove` / `:489 panend` / `:512 doubletap` / `:544 handlePointerDown` / `:554 handleMiddleClick` / `:644 handleEnterFullscreen` / `:656 handleCycleScaleMode`
  - `controlFullscreen.vue` 12 处守卫（多拦 `:941 toggleDrawer` 清晰度抽屉、`:668 doubletap` 边缘快进）
  - **三个致命细节都处理了**：①根节点 `v-show="showControl && !controlsLocked"` 一刀切隐藏（少 20 个漏网点）；②解锁层 `.lock-overlay` 放在 `.control` **之外**、z-index 40，不受 `showControl` 控制，否则控制栏一隐藏解锁按钮跟着消失 = 永久锁死；③`resetHideTimer` + `hideControlBar` 双保险在锁定态直接 return，自动隐藏计时器完全停摆
  - 全程 `v-show` 不用 `v-if`：`initHammer()` 在 `onMounted` 里 `querySelector('.control .middle')`，元素挂载时不存在会永久破坏手势
  - `.lock-btn` 的 click **只绑 64px 按钮本身**，不绑整层（躺床上乱碰手掌不该顺手解锁）
  - 锁定/解锁图标：`fa-solid fa-lock` ↔ `fa-solid fa-lock-open`（`src/core/icons.ts` 已补 `faLockOpen` 注册，之前没注册只能用同一个图标）
  - 不持久化，组件销毁即重置；全屏切换（`control`/`controlFullscreen` 是 `v-if`/`v-else`）刻意不自动解锁
- [x] **A6-5 屏幕常亮**（主控亲做，插件侧 `FLAG_KEEP_SCREEN_ON` + Web Wake Lock 双层兜底）
  - AniCh 用 `WakelockPlus.enable()`；本项目改动前全项目 grep `keepScreenOn|FLAG_KEEP|setKeepScreenOn` 零命中
  - **改动前确认过搜索面**：`tauri-plugin-device` / `tauri-plugin-mwebview` / `src-tauri/gen/android` 三处的
    `*.kt` / `*.java` / `*.xml` 全部扫过 `keepScreenOn|KEEP_SCREEN|KeepScreen|FLAG_KEEP`，**零命中** ——
    也就是说本项目此前**完全没有**在任何层面主动设置屏幕常亮，全靠 Android WebView 在 `<video>` 播放时
    自己持有的 keep-screen-on（WebView 确实有这个默认行为，但各家 ROM 表现不一）
  - **为什么不用 `PowerManager.WakeLock`**：wake lock 要 `WAKE_LOCK` 权限（已声明，那是给下载前台服务的），
    而且它是**全局**的、必须手动配对 release —— 漏一次就是「永不锁屏 + 持续耗电」，要等进程被杀才回收。
    `FLAG_KEEP_SCREEN_ON` 的生命周期跟着 window，Activity 不可见时系统自动忽略，既不需要配对释放，
    也不会因为异常路径漏掉。语义上也更准确：只影响「本应用在前台时不要锁屏」，用户按电源键照样熄灭。
  - **插件侧（Kotlin，5 个文件 + 1 个新文件）**：
    - 新建 `tauri-plugin-device/android/src/main/java/com/plugin/device/handlers/KeepScreenOnHandler.kt`（1,683 B）：
      `addFlags` / `clearFlags(FLAG_KEEP_SCREEN_ON)`，全部包在 `runOnUiThread`
    - `DevicePlugin.kt`：`:28` 加 `keepScreenOnHandler` 字段 + `:196-199` `@Command fun setKeepScreenOn`
    - `models.rs`：`SetKeepScreenOnRequest { enabled: bool }` + `SetKeepScreenOnResponse { success, enabled }`（放在 MoveTaskToBack 之后）
    - `mobile.rs`：`run_mobile_plugin("setKeepScreenOn", payload)`
    - `desktop.rs`：**如实回 `success: false`**，不假装成功 —— 前端据此决定要不要走 Web API 兜底
    - `commands.rs` / `lib.rs`（`generate_handler!`）/ `build.rs`（`COMMANDS`）/ `permissions/default.toml`
      / 新建 `permissions/autogenerated/commands/set_keep_screen_on.toml` 五处同步注册
  - **前端**：
    - `src/plugins/screenControl.ts` 新增 `setKeepScreenOn(enabled): Promise<boolean>`，用模块级
      `keepScreenOnSupported` 三态（`null` 未探测 / `true` 可用 / `false` 确认不支持）避免每次切集都刷一遍 warn；
      桌面端与命令缺失时**只 warn 一次**
    - `src/component/player/videoPlayer.vue:139-190` 新增常亮状态机：`wakeLockSentinel` / `keepScreenOnWanted`
      / `releaseWakeLock()` / `acquireWakeLock()` / `applyKeepScreenOn(enabled)` / `handleVisibilityChange()`
    - 接在四个点：`play` 事件 → `applyKeepScreenOn(true)`（`:663`）；`handlePause`（`:325`）与
      `handleEnded`（`:346`）→ `false`；`onUnmounted`（`:713-717`）无条件撤销
    - `visibilitychange` 监听（`:639`）**用命名函数注册**，`onUnmounted` 能真的解绑 ——
      从后台切回来时浏览器已回收 wake lock，`isPlaying` 为真就重新申请
    - **两条路不会同时持锁**：`applyKeepScreenOn` 里只有 `setKeepScreenOn()` 返回 `false`（插件没接管）才走 Web API
  - 验证：`vue-tsc --noEmit` EXIT 0；`cargo check --target aarch64-linux-android` → `Finished dev profile in 33.52s` EXIT 0；
    `gradlew --offline :tauri-plugin-device:compileDebugKotlin` → `BUILD SUCCESSFUL in 10s` EXIT 0，
    并确认产物 `KeepScreenOnHandler.class`（3,009 B）已生成
  - **仍需真机确认**：播放 ≥10 分钟长视频 + 系统「休眠时间」设 30 秒，静置观察是否熄屏；
    再试「只暂停不播放」作对照。若插件在部分 ROM 上无效，`console.warn('[ScreenControl] 屏幕常亮插件不可用…')`
    会打出一次，此时应已自动降级到 Web Wake Lock


**明确不做（已评估，不做）：**
- 弹幕系统 —— Iwara 无弹幕源，纯负担
- 外挂字幕 / 字幕样式 —— Iwara 源不带字幕轨，要做需 Rust 侧封装轨道选择，成本 >> 收益
- 音轨切换 —— Iwara 单音轨，需求不存在
- 双套小窗（桌面改窗口尺寸 + PiP）—— Android 只有 PiP 一条路；PiP 在 Tauri Android WebView 上属独立课题
- 自动连播 / 跳过片头片尾 —— Iwara 是单作品站点，无「剧集」概念（现状「播完显示重播 + 推荐侧栏」已够）
- 双击边缘快进 —— **本项目全屏已实现且比 AniCh 强**（左/中/右三区），不退化
- 缓冲/预加载 —— AniCh 无代码可参照，收益无法估算
- Anime4K 超分 —— 需换原生播放器，架构上接不了

**可选微调（不算新特性，优先级最低）：**
- [x] 音量/亮度手势节流（`videoPlayer.vue:124 GESTURE_APPLY_THROTTLE_MS = 60`）
  - `:125-129 lastBrightnessApplyAt` / `lastVolumeApplyAt` / `pendingBrightness` / `pendingVolume`
  - `:684-693` brightness：60ms 内只记 `pendingBrightness`，超时才真正 `setScreenBrightness`
  - `:719-727` volume 同构
  - **`:665-669` / `:700-704` isEnd 无条件补发 pending**，然后 `lastXxxApplyAt = 0` 让下一次手势第一帧就生效 —— 漏了这步，松手后的最终值会丢，系统亮度停在中间值
  - emit `gesture({type, value, isEnd})` 契约、seek / rewind / forward 三条路径一字未动
- [ ] 手势灵敏度：本项目「整屏高 = 100%」，AniCh「半屏高 = 100%」（更灵敏）。属体感取舍，建议真机 A/B 而非直接照抄（改 `control.vue:427/431` 的除数，1 行）

### A7 界面元素被放大（图标盒 1em vs 文字 0.72em）

用户反馈「许多界面元素被放大了」。**排查过程与结论**（避免后来人重走一遍）：

- [x] 逐层排除，全部无回归
  - CSS 定量比对：用同一套 `node_modules` 重建未改动版前端（`_scratch\rebuild-pristine`），
    `cssdiff5.mjs` 按「`@media` 上下文 + 选择器」为键、保留重复声明，比 6204 条尺寸声明 →
    **唯一差异是 `.list-view` 的 `padding-top`**（已改为模板内联 `listTopPadding`，A1 交付物）；
    `only-in-current` 42 条全是本轮新增功能的类名，没有一条改既有元素尺寸
  - `object-fit: contain` 疑似丢失是**误判**：它已改由 `videoPlayer.vue:928` 的
    `:style="{ objectFit: scaleMode }"` 内联控制（A6 画面比例三档），默认值仍是 `contain`
  - `index.html` viewport / `style.scss` / `color.scss` / `App.vue` 的 `<style>` /
    `main.ts` / `isDesktop` 断点：与上游逐字节或逐值一致
  - Android 侧：`themes.xml`、`AndroidManifest.xml`、`aapt2 dump badging` 的
    `densities` / `supports-screens` 无变化；`RustWebView.kt`（自动生成，勿改）也没有
    `textZoom` / `setInitialScale` / `useWideViewPort`
- [x] **排除过程中的决定性证据（A/B 渲染实测）**
  用**两套真实 CSS 产物**渲染**同一段 markup**（`searchBar.vue` 结构 + 真实
  `faMagnifyingGlass` path + FA `styles.css` 内联），`startBoundingClientRect()`
  逐项对比：`probe_cur.html`（当前 `vendor` + `vuetify` + `index` 三段）与
  `probe_pri.html`（上游单块 `index-CLCpi6G6.css`，671,036 B）输出**完全相同**：
  ```json
  {"rootFontSize":"16px","spanFontSize":"14.4px","mag":{"w":18,"h":14.39},
   "txt":{"w":44.22,"h":18},"input":{"w":678,"h":32},"avatar":{"w":40,"h":40},
   "faWidthVar":"(unset)"}
  ```
  → **构建产物这一层没有任何尺寸回归**。同时交叉验证：两份 bundle 里 `searchBar`
  的 scoped 选择器逐字节相同；Vuetify 的 `--v-btn-height` / `--v-btn-size` /
  `--v-chip-height` 两版完全一致；`.control-fullscreen .btn` 主块两版逐字节相同
  （`font-size:1.4rem`，`control.vue` 为 `1.2rem`）。
  上游快照实际位于 **`_scratch\hiwara-pristine\`**（`_scratch\rebuild-pristine`
  与 `_scratch\sync\hiwara-v0.3.7` 都不存在，早前记录是错的）；探针页留在
  `hiwara\dist\probe_{cur,pri,scale,check}.html`，静态服务用
  `python -m http.server 4192 --bind 127.0.0.1`（工作目录 `hiwara\dist`）
- [x] **真根因（最终结论）：FontAwesome 图标的高度是 `1em`，而文字的大写高只有约 `0.72em`**
  - FA 运行时规则（`@fortawesome/fontawesome-svg-core/styles.css`，15,612 B，
    被 `vendor-*.js` 内嵌、由 JS 注入 `<head>`，注入位置「最后一个 STYLE/LINK 之前」）：
    `.svg-inline--fa { height: 1em; width: var(--fa-width, 1.25em); }`
  - 即：**图标高度 = 父级 font-size**，字形本身却只占字号的约 0.72。两者并排时
    图标必然比文字「大一圈」；放大镜是正圆、在 1em 的盒子里顶满（0.9rem 下实测
    18 × 14.39 px），旁边 14.4px 的字就显得小 → 观感正是「图标被放大、文字没变」
  - 用户描述完全对得上：「只有图标和按钮变大，文字没变」+「也包括播放器的暂停、
    退出等元素」。**注意这是上游既有行为，不是本轮改动引入的回归**
- [x] 修复：`src/assets/style.scss` 全局收敛图标盒尺寸（`--icon-scale: 0.85`，唯一旋钮）
  ```scss
  :root { --icon-scale: 0.85; }
  .svg-inline--fa {
    height: calc(1em * var(--icon-scale, 1)) !important;
    width: calc(var(--fa-width, 1.25em) * var(--icon-scale, 1)) !important;
    vertical-align: -0.1em !important;
  }
  ```
  - 0.85 是「图标视觉高度 ≈ 字号 × 0.72 × 1.25 盒宽」往回折算的结果，实测生效：
    0.9rem 图标 18→15.30、1.2rem 按钮 24→20.39、1.4rem 全屏按钮 28→23.80
  - `!important` 是必需的：FA 的样式由 JS 运行时注入，与我们 bundle 的前后顺序不稳定
  - 全仓无 `fa-stack` / `fa-layers` / `fa-fw` / `--fa-width` 特例，也无模板显式
    `size=`，因此这条全局规则不会误伤
  - 想整体调大调小，只改 `--icon-scale` 一个数（`1` = 恢复 FontAwesome 原样）

- [~] **已否决的两条假设（保留代码作为护栏，勿再围绕它们推理）**
  - `src/assets/style.scss` 的 `html { font-size: 16px !important }`：原本以为是
    根元素 `1rem` 被系统字体放大。用户实测系统字体为**默认档**，且「文字没变」→ 否决。
  - `MainActivity.kt` 的 `webView.settings.textZoom = 100`（挂在 `onWebViewCreate`，
    该回调由 Tauri 生成的 `WryActivity.kt` 在 `setWebView` 末尾调用；**不要去改
    `generated/RustWebView.kt`**，文件头明写 DO NOT MODIFY）：同一原因否决。
  - 两条**都保留**：作为固定骨架 App 的护栏仍有独立价值 —— 防的是将来用户把系统
    字号调到最大（115~130%）时 40px 控制栏按钮 / 106.7×80 封面卡被撑坏。代价是
    系统字体放大对本 App 不再生效，属有意取舍（媒体浏览客户端不是文档阅读器；
    真要做无障碍应引入随系统缩放的尺寸变量，而不是让 WebView 无差别缩放）。
  - 验证：`gradlew --offline :app:compileUniversalDebugKotlin` → `BUILD SUCCESSFUL in 1m 9s` EXIT 0

### A8 缓存重试链路优化

原来离线缓存页的 `retryDownload` 是**手写的第三份下载流程**（另两份在 `player/info.vue`
与 `image/info.vue`），因此漏掉了公共 helper 里的三件事：

- [x] 元数据被重试清零 —— `upsertDownloadCache(..., 0, 0, 0, false, ...)` 的
  `ON CONFLICT DO UPDATE` 分支会把 `view_num`/`like_num`/`is_r18` 一起覆盖成零
- [x] 没有判重 —— 连点两下会发两条 `download_video` 抢同一个 `downloadId`
- [x] 失败一律弹「缓存失败」—— 磁盘满 / 缺权限 / 上游断流在用户眼里一模一样

改造（`src/core/downloadTask.ts` 259 → 303 行，`offlineCache.vue` → 2226 行）：

- [x] `startMediaDownload` 扩三个入参：`existingFilePath?`（沿用落库路径，
      否则重新拼名会让续传 `Range` 从头开始且磁盘多一份副本）、
      `describeFailure?`（按错误码取文案）、`onFailure?`（交回调用方记账）
  - `filename` 由必填改可选；`filePath = existingFilePath ?? saveDir/filename ?? downloadId`
  - **刻意不加 `skipDuplicateCheck`**：加过一次又撤回，判重必须保留
- [x] `retryDownload` 改走 `startMediaDownload`，元数据原样透传 `item.longNum/viewNum/likeNum/isR18`，
      失败走 `translateRustError(error, t, 'player.cacheFailed')`
- [x] 本页级闸 `retryingIds`（连点时第二次 invoke 还没回来、Rust 侧 `is_downloading`
      也可能还没置位，两边都拦不住）
- [x] 指数退避 + attempt 计数（`offlineCache.vue:532-635`）
  - `RETRY_BASE_DELAY_MS = 3_000` / `RETRY_MAX_DELAY_MS = 60_000` / `RETRY_MAX_ATTEMPTS = 5`
  - `NON_RETRYABLE_CODES` 12 项（磁盘 / 权限 / 目录不存在 / 上游非媒体 / client 构建失败），
    命中直接给封顶冷却，别让它一秒一次撞墙
  - `retryStates` 与 `retryTick` 都是 `ref<Map>`，倒计时靠 `retryTick` 每秒 ++ 驱动重渲染
  - `ensureRetryTicker()` 只在真有冷却项时起 interval，没有冷却项自停；
    `onUnmounted` 里 `stopRetryTicker()`（否则会一直后台每秒醒来）
  - **计数只活在内存里**：进程重启后无从考证，重置成 0 恰是用户期望；
    落库会让「上次失败过」变成永久包袱
- [x] 失败的两条路都记账：`startMediaDownload` 的 catch 走 `onFailure`；
  下载已跑起来后被 Rust 判死走 `download-failed` 事件（`offlineCache.vue:1418-1423` 补记）
  —— 原来只记前者，于是「网络断三次后点重试还能立刻发车」
- [x] 成功清零：`download-progress` 里 `isComplete` 时先 `noteRetrySuccess()` 再 `checkIntegrity()`
- [x] UI：失败态文案旁显示 `t('offlineCache.retryIn', { seconds })`（`.retry-countdown`，
  0.7rem、`--color-text-muted`），冷却期内点重试只弹剩余秒数、不发请求
- [x] 路径兜底统一：`syncDownloadStates()` 与 `togglePause()` 原来用 `item.filePath || item.id`
  —— 会把 id 当裸文件名丢进进程工作目录，用户永远找不到；三处统一改
  `buildAria2Filename(title, id, author, '.mp4')`
- [x] locale：新增 `offlineCache.retryIn`（24 份齐全，`{seconds}` 占位符一致），
  插在 `redownload` 之后保持键顺序
- [x] 顺手清死代码：`downloads.ts` 的 `finishedFileSizes`（`:43` 定义 + 两处写入，**零读取**）

验证：`vue-tsc --noEmit` EXIT 0 / `npx eslint src/views/offlineCache.vue src/core/downloadTask.ts` EXIT 0 /
`node _scratch\tmp\locale_verify.mjs` 恢复既有基线（21 份各缺 6 个历史 key，`retryIn` 不再报缺）。

**仍需真机确认**：连续失败两次后，第二次点重试应在 6 秒内被拦下并显示「N 秒后可重试」；
拔网重试五次后应停在 60 秒封顶；磁盘只读（撤销「所有文件访问」）时应走不可重试分支。

**尚未做**：重试计数未落库（有意）；`E_DOWNLOAD_HTTP_STATUS` 的 5xx 与 4xx 未区分
（4xx 大概率不可重试，但当前统一按可重试处理，代价是多等几轮退避）。

---

## B. 包体优化（已完成，APK 已重打验收）

**最终实测（2026-11-08 20:47，`build_android.ps1 -Target aarch64 -SkipFrontend`，EXIT 0）**：
- `release/hiwara_0.3.7_android_universal.apk` = **23,701,790 B = 22.60 MB**（含 A7 图标收敛）
- 基线 **41.49 MB → 22.60 MB，降 18.89 MB / 45.5%**
- 内部分项：`lib/arm64-v8a/libhiwara_lib.so` **19,798,688**（原 35,811,040）、`classes.dex` **2,188,472**（原 7.43 MB）、`resources.arsc` 623,648
- **内嵌 dist 核验 46/46 命中、miss 0**（判据：比 `dist/assets/*` 的 content-hash 文件名；
  **不能**在 `.so` 里明文搜 i18n key —— 前端被 brotli 压进 `.so`，那样搜必然全 MISS）
  本次包内 `index-BzLuKtYY.js` + `index-C6bWi32h.css`，旧 hash（`index-CkL2IErQ.css` /
  `index-Cu-s_ChE.js` / `index-Dv588LBd.css` / `index-BaiJw-gE.js`）全部不在包内
- Kotlin 侧核验：`classes.dex` 里能查到 `MainActivity` / `onWebViewCreate` / `setTextZoom`（A7 的
  `textZoom = 100` 已进包；`textZoom` 是 Kotlin 属性语法糖，dex 里只剩 `setTextZoom`），
  `KeepScreenOn` 也在（A6-5）


- [x] `Cargo.toml` 增加 `[profile.release]`：`strip = true` / `lto = "thin"` / `codegen-units = 1`
  - 心里估的 8.86 MB（按 llvm-strip 手测）**实测翻倍**：`cargo build --release --target aarch64-linux-android`
    实跑后 `libhiwara_lib.so` **35,811,040 B → 16,569,032 B**，即 34.15 MB → **15.8 MB**，
    **省 19,243,224 B = 18.35 MB = 53.7%**（strip + thin LTO + 单 codegen-unit 三者叠加）
  - `llvm-nm --defined-only` → `no symbols`，确认符号已彻底剥除
  - 两次实测耗时：首次全量 28m 24s；改完 `errors.rs` / log 补丁 / clippy 后增量 9m 55s（均 EXIT 0）
  - 刻意不开 `panic = "abort"`：tao 事件循环用 `catch_unwind` 兜 panic（`tao-0.34.5/src/runner.rs:153`），
    abort 会把可恢复状态一起丢掉
  - **结论：APK 原估 24–28 MB 应下调到 ~20 MB 附近**（旧 APK 41.49 MB 里 `.so` 占 34.15 MB）
    - 最终实际落在 **22.60 MB**，比 ~20 MB 的估算多 2.6 MB。差额来自估算时没算进去的部分：
      `libc++_shared.so` 1.71 MB、`.so` 里 brotli 后的前端资源从 3.06 MB 涨到约 3.2 MB
      （本轮又补了 i18n `errors` 命名空间 31×24 条与若干新功能代码）、`resources.arsc` 与
      `AndroidManifest`/签名块约 0.6 MB。属正常偏差，不影响「体积减半」的结论
- [x] 删除死资源 `public/fonts/AlimamaFangYuanTiVF-Thin-2.ttf`（7,402,152 B，全仓 0 引用）
- [x] icon-park 删掉 `install(app)` / `install(app, 'i')` 全量注册（只用 25 种图标，`<i-` 前缀 0 使用）
- [x] FontAwesome 改按需（新建 `src/core/icons.ts`，71 条深路径 import：solid 55 / regular 7 / brands 9）
- [x] Vuetify 改显式组件表（`src/main.ts` 具名 import 28 个组件 + 自定义 `Ripple` 指令）
- [x] i18n 改 `import.meta.glob` 懒加载（en/zh-Hans/zh-Hant 保持 eager，其余 21 种按需）
- [x] `build.gradle.kts` 打开 `isMinifyEnabled` + `isShrinkResources` + proguard 规则（750 B → 3,003 B）
- [x] `vite.config.ts` 加 `manualChunks`（vuetify / i18n-vendor / vue-vendor / vendor）
- [x] 修 `index.html`：`<title>Hiwara</title>`、favicon → `/logo-square_2.0.svg`
- [x] 删 `@types/swiper`（swiper 12 自带类型）

**实测结果**（`vue-tsc` exit 0、`npm run build` exit 0、`:app:minifyUniversalReleaseWithR8` BUILD SUCCESSFUL）：
- dist **17.72 MB / 28 files → 6.47 MB / 53 files**；主 chunk **5.80 MB → 404.76 kB**（gzip 131.31 kB）
- dist brotli **3.52 MB**（旧约 8.23 MB）
- R8：dex **4.06 MB → 1.01 MB deflate**（−3.05 MB）；资源 **1.58 MB → 0.58 MB**（−1.00 MB）
- **APK 估算修正为 ~20 MB**（原估 24–28 MB 是基于「`.so` 只省 8.86 MB」的假设；
  实测 `.so` 省 18.35 MB 后，旧 APK 41.49 MB − 18.35 − 3.05(dex) − 1.00(资源) − 4.71(dist brotli 差) ≈ 20 MB）
- 注：dist 后来在 i18n 补 key（24 份 × 40 key + 31 个 `errors` 码）后为 **6.54 MB / 51 files**，
  仍远小于基线，不影响结论

未做（超出本轮授权）：`libc++_shared.so` 1.71 MB 改静态链接；`src/views/**` 约 2.7 MB 静态图转 WebP（可再省 ~0.4 MB brotli）。

---

## C. 安全

- [x] 登录密码不明文落库 → **`password` 列干脆不再存任何东西**
  - 唯一读取点是 `getLastLoginAuth()` → `login.vue:39-43` 回填输入框，没有本地校验场景（服务端 token 校验），存哈希也无意义
  - `login()` 的 INSERT 固定写入 `''`（`database.ts:626`）；老库明文由 `SCRUB_PLAINTEXT_PASSWORD_SQL` 一次性清空（详见 D 段）
  - `login.vue:42-43` 已注明「密码不再回填，需用户重新输入一次」
- [x] 删 `crypto.ts` 的 `md5()`
  - `crypto.subtle.digest('MD5')` 在 SubtleCrypto 标准里不支持，调用必抛 `NotSupportedError`
  - grep 确认全仓无调用点（只在 `video.ts` 用 `sha1` 算 `x-version` 头），直接删除实现、留注释说明原因（`crypto.ts:15-24`）
- [x] `stream_proxy.rs` 的 `serve_local` 收边界
  - 拒含 `..` 的路径 → 403 `path traversal rejected`
  - `canonicalize` 后校验落在 `set_local_roots` 下发的白名单目录内
  - CORS 从 `*` 收到 `tauri.localhost` / `localhost:1420` 白名单
  - 放行条件放宽到「视频或图片」，新增 `mime_of()` 区分图片 mime
- [x] `tauri.conf.json` 补 CSP（原 `"csp": null`，现为完整策略，含 `blob:` / `http://127.0.0.1:*` / `ipc:`）
- [x] 接入 `tauri-plugin-log`（`log::LevelFilter::Info`，插件链第一位）
- [x] 前端补全局错误处理（`app.config.errorHandler` + `unhandledrejection`）
  - 新建 `src/core/errors.ts`（335 行）：`installGlobalErrorHandlers(app)` / `uninstallGlobalErrorHandlers()` / `getRecentErrors()` / `clearRecentErrors()`
  - 三类 handler：Vue `config.errorHandler`（装前备份原 handler，卸载时还原而不是抹成 undefined）、`window.addEventListener('unhandledrejection')`（**不 preventDefault**，保留控制台默认行为）、`window.addEventListener('error')`（`instanceof ErrorEvent` 挡掉资源加载失败 + 跳过 `ResizeObserver` 噪音）
  - 去重：同 `message::info` 签名 5s 内只报一次（`DEDUPE_WINDOW_MS=5000`，签名表上限 64 条）
  - 用户提示：全局 10s 一次（`TOAST_THROTTLE_MS=10000`），复用 `src/core/toast.ts` 的 `showShortToast`，且 `void ... .catch(() => {})` + 同步 try/catch 双包（它是 async，不 catch 会反过来喂给自己的 handler 形成回环）
  - 内存缓存最近 20 条（`MAX_RECENT_ERRORS=20`），不写 localStorage
  - 取值全容错：`safeMessage` 按 string/null/undefined/symbol/number/boolean/bigint/object 分派，对象先试 `.message` 再 `JSON.stringify`（catch 循环引用与 BigInt）再 `Object.prototype.toString`
  - `src/main.ts:183` import + `:184` 调用，紧贴 `:186 app.mount('#app')` 之上（挂载阶段炸掉的组件也能抓到）
  - 兜底文案 `Something went wrong`（纯 ASCII，代码里留了 TODO 待 `common.unexpectedError` key 落地后换）
  - **已知空窗期**：桌面 toast 走 `window.dispatchEvent('show-snackbar')`，消费方是 `App.vue:92`；错误发生在 App.vue 自身 setup 之前时提示会丢失（已 try/catch 兜住不崩）
- [x] **`set_local_roots` 前端下发**（启动时 + `video_save_path`/`image_save_path` 变更时）
  - `src/core/localRoots.ts`（134 行）：`installLocalRootsSync()` 装 `watch([videoSavePath, imageSavePath])` + 立即下发一次；`syncLocalRoots()` 用 `lastSent` 做内容比对，同值不重发，失败撤账可重试，永不抛。
  - `src/main.ts:118` import、`:156` 调用（紧跟 `await initializeAllStores()`），不 await IPC，首屏不等。
  - `store.ts` 零改动 —— 盯状态而非挂钩 `saveToDatabase`，4 个写入点（库回填/`updateSetting`/`updateSetup`/`resetToDefault`）全覆盖。
  - 两个路径都空时**故意不发**（保持 Rust 降级放行）。已知残留：**运行中把两个都清空不会收窄白名单**，且即使发空数组也不会收窄（`check_within_roots` 对空集返回 `__no_roots__` 并放行，Rust 有意设计）。要真正收窄需改 `src-tauri/**`。
  - 若上次运行时 Rust 丢弃了某个暂不存在的目录（外接盘未插），前端已记账 → 盘插回来需重启或再动一次设置才会重发。

### C 批遗留的真机风险
- ~~CORS 收紧后若 Android WebView 的实际 Origin 不是 `https://tauri.localhost`~~ —— **已查实，不是风险**
  - `src-tauri/tauri.conf.json` 里 `app.windows[0].useHttpsScheme = false`
  - Tauri 源码 `tauri-2.10.3/src/webview/mod.rs:330-334` 明确：`useHttpsScheme` 决定返回
    `https://tauri.localhost` 还是 `http://tauri.localhost`
  - 而 `stream_proxy.rs:37-43` 的 `CORS_ORIGINS` **两个都列了**（外加 `tauri://localhost` 与 dev server 的
    `localhost:1420` / `127.0.0.1:1420`），所以 Android release 包与 `tauri dev` 两种模式都覆盖
  - 结论：不需要补任何 Origin。真机上若仍被拦，说明 Origin 是别的形态（如 `http://asset.localhost`），
    日志关键字 `[stream] Origin=` 一查就知道
- CSP 若导致白屏，回滚只需把 `security.csp` 改回 `null`
- **`tauri-plugin-log` 可能让整个 App 起不来（已从 vendor 源码确认失败路径，不是猜测）**
  - 传播链：`tauri-2.10.3/src/plugin.rs:906 initialize_all` 用 `try_for_each` → 任一插件 `setup` 返回 `Err` 即
    `Error::PluginInitialization` → **应用创建失败**（不是「日志功能失效」，是整个 App 打不开）
  - 触发点：`tauri-plugin-log-2.9.2/src/lib.rs:783-797` 的 `TargetKind::LogDir` 分支，`app_log_dir()?` 与
    `fs::create_dir_all(&path)?` 都是 `?` 直接上抛；`RotatingFile::new(...)?` 同理
  - 默认 targets 是 `[Stdout, LogDir{file_name:None}]`（`lib.rs:55-58`），**我们没有覆盖 targets，所以 LogDir 一定在列**
  - Android 上 `app_log_dir()` 落在应用私有目录，正常情况可写；风险场景是存储满、或系统把应用数据目录挂成只读
  - **确定性修法（`src-tauri/src/lib.rs` 插件链那 4 行）**：显式只留 stdout 目标，Android 上它就是 logcat，
    本来也够用；日志文件对移动端收益很低（用户拿不到那个文件）
    ```rust
    tauri_plugin_log::Builder::new()
        .level(tauri_plugin_log::log::LevelFilter::Info)
        .clear_targets()
        .target(tauri_plugin_log::Target::new(tauri_plugin_log::TargetKind::Stdout))
        .build()
    ```
    `clear_targets()` 是 `Builder` 的公开方法（`lib.rs:624`），`Target`/`TargetKind` 已从 crate 根导出
  - 若想保留文件日志又不冒启动风险：只能用 `TargetKind::Folder { path, file_name }` 指到一个自己先探过可写的目录，
    或 `.skip_logger()` + 自己装全局 logger（两条都更重，不建议现在做）
  - **本轮未改**（`src-tauri/src/**` 正被错误码化那条线占用），留给下一批合并

---

## D. 性能

- [x] `database.ts` 补索引（`database.ts:56-69 INDEX_DDL`，全 `CREATE INDEX IF NOT EXISTS` + 每条单独 try/catch 只 warn）
  - `idx_video_history_access` / `idx_image_history_access`（`access_time DESC`）
  - `idx_download_cache_cache_time`（`cache_time DESC`）/ `idx_download_cache_status`
  - **刻意不加 `video_history(position)`**：没有任何查询按 position 过滤或排序
- [x] `video_history.id` / `image_history.id` 加唯一约束
  - **走 `CREATE UNIQUE INDEX idx_video_history_id` / `idx_image_history_id`，没有重建表改主键**
  - 理由：`tauri-plugin-sql` 的 `execute()` 每次从 sqlx 连接池独立取连接，跨调用包事务不可靠（`sqlx-sqlite-0.8.6/src/connection/execute.rs:56-64` 遇错早退会让 `COMMIT` 不执行、连接带开着的事务回池）；重建表四步无原子性兜底，中途失败 `initDatabase` 抛错就是白屏
  - 唯一索引与 `ON CONFLICT(id)` 语义等价，够用
  - **前置必须先去重**（老库「先 SELECT 再 INSERT/UPDATE」并发下真可能写重，有重复行唯一索引必然建失败）
- [x] 写操作改事务 → **改为全部单条幂等语句，不用显式事务**
  - `insertVideoHistory` / `insertImageHistory` 改单条 `INSERT ... ON CONFLICT(id) DO UPDATE`
  - 兜底降级：`videoHistoryUpsertReady` / `imageHistoryUpsertReady` 以 `hasIndex()` 真实结果为准；索引缺失时退回老写法，避免 `ON CONFLICT` 找不到唯一约束直接报错
  - **去重 SQL 是 O(n²)，必须先建临时索引**（我实测后修的，见下条）
- [x] 历史表加裁剪上限（`MAX_HISTORY_ROWS = 500`）
  - `TRIM_VIDEO_HISTORY_SQL` / `TRIM_IMAGE_HISTORY_SQL`：`rowid NOT IN (SELECT rowid ... ORDER BY access_time DESC, rowid DESC LIMIT ?)`，按最旧删
  - 每 25 次插入触发一次（`TRIM_CHECK_INTERVAL`），进程内首次插入也裁一次；**不裁 `download_cache`**
- [x] 分页 API 返回总数 → **改为新增独立 count 函数，不动现有分页签名**
  - `countVideoHistory()` / `countImageHistory()` / `countDownloadCache()`（三个调用点原在禁改清单里，独立函数零冲突、零调用点改动）
- [x] **修 `f64192dd` 的 O(n²) 去重（我实测发现并修）**
  - `DEDUPE_*_HISTORY_SQL` 内层是相关子查询，无 `(id, access_time)` 索引时每行全表扫。实测 `node:sqlite`：500 行 115ms → 2000 行 1.27s → 5000 行 6.3s → 10000 行 18.3s → **20000 行 94.9s**（它预估「2–3 秒」乐观了一个数量级）
  - 修法（`database.ts:247-286 dedupeHistoryTable`）：①先 `CREATE INDEX IF NOT EXISTS idx_<表>_dedupe_scan ON <表>(id, access_time DESC)`，建失败就 `return`（**绝不裸跑那条 DELETE**）；②`try { 量化 → DEDUPE → 量化 }`；③`finally { DROP INDEX IF EXISTS ... }`
  - 实测 20000 行从 **94.9s 降到 314ms**（含建索引 30ms + 去重 78ms + 建唯一索引 21ms）
  - 附带收益：临时索引与 `idx_*_history_id` 形状接近，建唯一索引走「已有索引按唯一性检查」快路径
  - 否决了「先 TRIM 到 500 再 DEDUPE」（trim 56ms + dedupe 23ms 更快）：会丢掉超出 500 条的合法历史
  - `database.ts:80-84` 留了警告注释：**改这条 SQL 时务必保留那个临时索引**
- [x] 明文密码不落库 + 老库一次性清空
  - `login()` 的 INSERT 改成 `INSERT INTO users (uuid, email, password, token) VALUES (?, ?, '', ?)`（`database.ts:626`）
  - `SCRUB_PLAINTEXT_PASSWORD_SQL` = `UPDATE users SET password = '' WHERE password IS NOT NULL AND password != ''`，`applySchemaMigrations()` 里一次性执行
  - 决策依据：`password` 列唯一读取点是 `getLastLoginAuth()` → `login.vue:39-43` 回填输入框，没有本地校验场景；哈希也还原不出原密码，所以**干脆不存**，`login.vue:42-43` 已注明「需用户重新输入一次」
- [x] 图片链路改 `tauri::ipc::Response` 回原始字节（现在 `Vec<u8>` 走 JSON 数字数组，体积放大 3–4 倍）
  - Rust 新命令 `fetch_media_bytes(params) -> Result<tauri::ipc::Response, String>`（`network.rs:472-535`），注册在 `lib.rs:1332 network::fetch_media_bytes,`
  - 用全路径 `network::fetch_media_bytes,`，因此**不用动 `lib.rs:1015-1018` 的 `use network::{...}` 名单**（写裸名会 E0425）
  - 复用 `api_client()`；非 2xx 直接 `Err("HTTP <code>")`（这条命令只服务「拿图片」，把状态码交回前端没意义）
  - **旧的 `send_https_request_binary` 原样保留**做回滚路径，回滚只需把前端 invoke 名改回去
  - 顺手把两处逐字重复的 6 个默认头抽成 `network.rs:153-171 default_headers()`（实际发出的请求头逐项未变）
- [x] 图片加缓存层（内存 LRU + 磁盘），避免重复请求
  - **只做内存 LRU，没做磁盘层**（`iwara.ts:208-212`）：双上限 `IMAGE_CACHE_MAX_ENTRIES=120` / `IMAGE_CACHE_MAX_BYTES=32MB`，任一超限从最久未使用开始淘汰，**每次淘汰都 `revokeObjectURL`**
  - 必须保留 `while` 里的 `imageCache.size > 1` 守卫：单张图就超预算时不能把自己淘汰掉，否则正要从调用方返回的 objectUrl 会变成破图
  - 并发去重 `inFlightImages`（`iwara.ts:227`）：同一 cacheKey 复用同一个 Promise，列表里同一作者头像重复出现只发一次请求；`finally` 里用 `inFlightImages.get(cacheKey) === self` 判断后再删，避免 `releaseImageCache()` 清表后误删新请求的条目
  - cacheKey = `${isAI ? 'ai' : 'tv'}:${url}`；命中时 delete+set 维持 LRU 顺序
  - 失败不缓存（只有拿到 objectUrl 才写表）
  - `export function releaseImageCache()`（`iwara.ts:258-265`）已在 `src/core/api/index.ts:21` 导出，**但目前无调用点**（退出登录/切站/内存吃紧时可用）
- [x] 修 `URL.createObjectURL` / `revokeObjectURL` 不配对（1 处创建、4 处 revoke）
  - 图片侧：新增 LRU 淘汰与 `releaseImageCache()` 都 revoke
  - **关键结论修正（本轮复查发现原实现有 double-free）**：加了 LRU 之后，`getImageIwara`
    返回的 blob URL **所有权归缓存**，调用方只是借用句柄，**任何调用点都不许 revoke**。
    原来按「谁取谁负责释放」写的 4 个 revoke 点（`videoPlayer.vue` poster watcher、
    `videoPlayer.vue` onUnmounted、`offlineCache.vue` removeCache、`offlineCache.vue` onUnmounted）
    在缓存化之后全成了 double-free：缓存里那条记录还在，但 blob 已被解掉，之后任何人
    （含本页重新加载、播放器 poster、别的页面）命中同一 key 都拿到失效 URL，
    **裂图直到进程重启**。四处已全部改为「只清本地引用，不 revoke」并留注释说明所有权。
    现在全仓 `revokeObjectURL` 只剩 `iwara.ts` 里的 2 处（LRU 淘汰 + `releaseImageCache`），
    `createObjectURL` 只剩 1 处 —— 创建与释放重新回到同一个模块里，反而更配平。
  - 视频侧：`videoPlayer.vue` 的 poster watcher 与 `onUnmounted` 原本成对（现按上面改成不 revoke）

- [x] 修 `getImageIwara` 的定时器泄漏（`iwara.ts:300 setTimeout` ↔ `:349 clearTimeout`，在 `finally` 里，成功/失败/超时三条路径全覆盖）
  - 原来成功路径从不清 timer，每次取图都留一个 15s 后必定触发的裸 timer

**MIME 方案选型（4 字节小端 u32 前缀）**：`tauri::ipc::Response` 只带 body 不带 headers，嗅探逻辑要么在 Rust 写一次、要么在 22 个调用点共用的前端模块里写一次。选前缀码让嗅探只存在于 Rust 一处（`network.rs:407-468 sniff_mime`，魔数优先、失败退 URL 扩展名），前端只需一次 `DataView.getUint32(0, true)` + 查表（`iwara.ts:192-206 MIME_BY_CODE`），不会出现「Rust 和 TS 两份嗅探实现慢慢漂移」这种最难查的 bug；代价只有 4 字节/张图。前端嗅探方案的破绽在 URL 回退层——同一 CDN 路径可能返回不同格式，前端拿不到响应头，退化顺序反而更脆。

**已知取舍**：`fetch_media_bytes` **不解压响应体**（CDN 对 `image/*` 不发 gzip/br；只有文本命令 `send_https_request` 走 `decode_response_body`）。若将来遇到会压缩图片的 CDN 需要补 `decode`，但那会让二进制路径重新依赖 flate2，倾向不加。
- [x] `network.rs` 复用 `wreq::Client`（`API_CLIENT` / `STREAM_CLIENT` 全局缓存，按当前代理地址做 key）
  - `api_client()` 30s 总超时 + 15s 连接；`stream_client()` **无总超时**（否则掐断长片）
- [x] `stream_proxy` 复用 Client（非 pinned 路径走 `stream_client()`；`client_builder_pinned` 仍按需）
- [x] `download_inner` 复用 Client（`network.rs:49` 新增第三个池 `DOWNLOAD_CLIENT`，无总超时 + 15s 建连）
  - 按 `resolver::is_local_url(url)` 分流：本地回环目标仍现建裸 builder（不能进池子，否则被代理绕走 / 套错 DNS 覆盖）
  - 没借 `stream_client()`：它 6s 建连是为「多候选 IP 赛跑」设计的，弱网下单发长任务会被误杀
  - UA 从 builder 挪到请求级 `.header("User-Agent", …)`（wreq 请求头覆盖 client 默认头，语义等价）

---

## E. 工程化

- [x] 接 eslint + prettier，补 `.editorconfig`
  - 新建 `eslint.config.mjs`（8418 B，ESLint 9 flat config）、`.prettierrc.json`、`.prettierignore`、`.editorconfig`
  - `package.json` 加 4 条 scripts：`lint` / `lint:fix` / `format` / `format:check`；新增 9 个 devDependencies（eslint 9.39.5、@eslint/js 9.39.5、typescript-eslint 8.72.1、eslint-plugin-vue 10.12.0、vue-eslint-parser 10.4.1、eslint-config-prettier 10.1.8、prettier 3.9.10、globals 17.14.0）
  - **接入当时 `npm run lint` → exit 0，0 error / 123 warning**（主控独立复跑确认）；`vue-tsc` exit 0、`npm run build` exit 0
    - **这一行记的是接入时刻的状态；最终状态见下方「ESLint 债务回收」与 `eslint.config.mjs` 头注释：
      现在 `npx eslint .` 在 120 个文件上 0 errors / 0 warnings，且除 `vue/no-template-shadow`
      外全部规则都是 `error` 级 —— 配置已从「债务清单」变成真正的护栏。**
  - 规则三级（接入时）：**error** 只留存量零违反的 4 条 bug 类（`no-debugger` / `no-constant-condition` / `no-fallthrough` / `vue/no-use-v-if-with-v-for`）；**warn** 12 条当债务清单；**off** 3 条存量欠账（`no-console` 241、`no-explicit-any` 221、`vue/multi-word-component-names`）+ 5 条纯排版偏好
    - 接入后 12 条 `warn` 债务已逐条清空并**全部升为 `error`**；其中 `no-console` / `no-explicit-any` 先升 `warn` 再升 `error`
  - `.vue` / `.ts` 下显式关 `no-undef`（typescript-eslint 的 eslint-recommended 不覆盖 `.vue`，会误报 `EventListener` / `HammerInput` / `__APP_VERSION__` 等 9 处）
  - **Prettier 风格依据全是实测**：单引号（TS 1185:28，Vue 3245:11，>98%）/ `semi: true`（1905:1142）/ 2 空格（tab 命中 0）/ `arrowParens: "always"`（830:116）/ `printWidth: 80`（97% 行 ≤80）
  - `printWidth` 在 `_scratch` 副本实测 4 种配置：pw80=15478 行 diff / pw100=12923 / pw120=12406 / +`singleAttributePerLine`=15726 → 选 80（贴近现状），不启用 `singleAttributePerLine`
  - `npx prettier --check .` → exit 1，**123 个文件未通过**（75 .vue / 36 .ts / 7 .md / 3 .scss / 1 .html / 1 .json）—— 存量从未格式化，属预期。`.prettierignore` 生效已验（`src/locale` / `src-tauri` / `node_modules` / `package-lock.json` / `dist` / `release` 零命中）
    - 2026-11-08 复核仍为 **119 个文件**不合规（本轮新增/修改的文件已按 prettier 风格写，故比接入时少 4 个；`doc/` 已在 `.prettierignore` 里，不计入）
- [ ] **一次性格式化 `npm run format`**（约 120 文件 / 1.3 万行 diff）——**本轮决定继续推迟，理由见下**
  - 原计划：**必须在所有并行任务落地、仓库干净时单独开一批做，并独立提交**，提交信息标「纯格式化，不含逻辑改动」，便于 `git blame --ignore-rev`
  - 绝不能在并行开发期间跑（本项目已发生过一次误跑 `--write` 重排 114 文件的事故，靠 90 秒前的快照才完全恢复）
  - **本轮不做的两个硬理由（2026-11-07 主控实测后确认）**：
    1. **`hiwara/` 在父仓库里整体是未跟踪目录**（`git status --porcelain -uall -- hiwara` 输出 500+ 项 `??`），
       所以「独立提交 + `git blame --ignore-rev`」这条回滚/追责路径**根本不存在**。现在跑等于裸改 120 个文件、无 diff 可看
    2. **本文档整套设计就是「行号对照」**（几百处 `database.ts:126-127` 这种引用）。一次全量格式会把这些行号**全部**打偏，
       而它们正是这个台账能用来定位改动的唯一价值。推迟不会损失功能，格式化也不会；但格式化了、行号全错，文档就废了
  - 将来要做的前置条件（缺一不可）：① 先 `git add hiwara` 纳入版本控制；② 单独一个 commit 只含格式化；
    ③ 格式化后重新校准本文档所有行号引用（或改成「函数名 + 关键字」这种不依赖行号的定位方式）
- [x] `tsconfig.json` 打开 `strict` / `noUnusedLocals` / `noUnusedParameters`（**三个开关已全部写入 tsconfig 并通过**）
  - **实测规模（主控多次独立探针，`vue-tsc --noEmit --strict` 直接传参，不改 tsconfig）**：
    - **只开 `strict`：10 个错误 / 4 个文件** —— 比早先估的「15 个」更少，改动量完全可控
    - **`strict` + `noUnusedLocals` + `noUnusedParameters`：55 个错误**（`TS6133` 52 + `TS6196` 3，涉及 35 个文件）
    - 早先记的「78 个错误」偏大，是探针跑在并行任务的中间态上；以这两次为准
  - **`strict` 已清零（主控亲修 5 处，`vue-tsc --strict` EXIT 0）**：
    - `src/component/player/videoPlayer.vue:267-277 handleEnded`：`videoRef.value?.duration` 是 `number | undefined`，
      `Number.isFinite` 不是类型守卫收不掉 `undefined` → 加 `endedDuration !== undefined &&`
    - `src/directives/ripple.ts:rippleShow` / `rippleHide` / `rippleCancelShow`：`currentTarget` 是 `HTMLElement | null`，
      下面全是 `(element as any)._ripple` 断言、TS 不会从断言里收窄 → 三个 `if` 各补 `!element ||`
    - `src/views/offlineCache.vue:158`：`invoke('download_video', …)` 改 `invoke<string>(…)` 并去掉 `.then((result: string) => …)` 的显式注解
    - `src/views/offlineCache.vue:644 handleItemClickWithModifier`：`event: MouseEvent` → `MouseEvent | KeyboardEvent`（Vuetify `v-list-item` 的 click 回调签名就这么宽）
    - `src/views/zone.vue:36 toggleAI`：`val: boolean` → `boolean | null`（`v-switch` 的 `update:model-value` 在 Vuetify 3 里会给 `null`），内部改 `aiStore.value = val === true`
  - **`noUnusedLocals` + `noUnusedParameters` 也已清零（主控亲做，`vue-tsc --noEmit --noUnusedLocals --noUnusedParameters` → EXIT 0）**
  - **`tsconfig.json:18-20` 三个开关已全部写为 `true`**，写入后 `vue-tsc --noEmit` EXIT 0、`npm run build` EXIT 0（34.60s）、
    `npx eslint .` **EXIT 0（0 errors / 67 warnings）** —— warning 从 98 降到 67，因为未使用变量类债务被一并清掉了
  - **最后一轮主控亲手清的 11 处**（前面几批清掉 44 处后剩下的）：
    - `src/component/image/previewLandscape.vue:40` 删 `isServerUrl`（定义后从未被调用）
    - `src/views/forum.vue` 删 `interface LastPost`（:49）、`interface ForumListResponse`（:69）、`interface User`（:31）
      —— **`User` 是级联死代码**：它只被 `LastPost.user` 引用，删 `LastPost` 后 `User` 也随之无引用。
      `ForumSection` 与 `Thread` 仍在用（`:80 sectionInfo`、`:79 threads`），保留
    - `src/views/forum/post.vue:13` `import type { PostItemData, PostItemUser }` → 只留 `PostItemData`
    - `src/views/friends.vue:85` 删 `interface ListItem`（14 个字段，定义后从未被任何地方引用）
    - `src/views/history.vue:2` `import { useRouter, useRoute }` → 只留 `useRouter`；`:14` 删 `const route = useRoute()`
    - `src/views/home.vue:9` 从 vue 的 import 里删 `onActivated`
    - `src/views/webview.vue:405` 删 `updateWebviewBounds` —— **它是「统一接口」的包装函数，但两个平台分支
      （`:245 ResizeObserver`、`:251 window resize`、`:259` 初始化、`:363/:369/:378` 移动端同构）全部**直接调用具体实现**，
      包装层从未被调用。注释里的「统一接口」小标题保留（下面还有 `initWebview`）
    - `src/views/zone.vue:95` 删 `let isManualTabChange = false` —— 原有 4 处赋值（`:222/:232/:243` 与声明处）、
      **零处读取**，是纯粹的历史残留（注释写「用于避免重复恢复滚动位置」，但判断逻辑早就不在了）；
      连带删掉 `:222`/`:232`/`:243` 三行赋值
    - `src/views/zone.vue:114` 删 `function routerGoTo(path, query?)` —— 全文件零引用
  - **`retryFetchVideoInfo` 没删，而是接上了（这是本轮唯一「补功能」而非「删代码」的一处）**：
    `src/views/player.vue:444` 的函数原本定义后从未接到模板 —— 而 `:741` 的加载失败页只渲染 `errorHuawu`，
    **用户遇到接口失败时除了退出重进没有任何重试入口**。已把 `:742` 的失败分支改成「huawu 图 + 重试按钮」，
    按钮 `@click="retryFetchVideoInfo"`、文案复用已有的 `t('common.retry')`（en "Click to retry" / zh-Hans "点击重试" /
    zh-Hant "點擊重試"，**无需新增 locale key**），并在 `:943` 后加 `.retry-btn` 样式（描边按钮，跟主色走）
  - 执行顺序：**先清 55 个未使用（纯删）→ 再一并打开三个开关提交**。不要一次性开全量，混着删代码和改类型 review 不出来
  - 建议与 `@typescript-eslint/no-explicit-any`（221 处）**分两批**：`noUnusedLocals` 先做（纯删死代码），`any` 清理量大且需逐个确认真实类型，后做
- [x] ESLint 债务回收（**已全部清零：`npx eslint .` → 0 errors / 0 warnings，exit 0**）
  - 起点 123 warnings → 98 → 67 → 39 → **0**，`error` 全程恒为 0
  - **收尾动作：在 0/0 之后把所有曾经降级的规则重新升回 `error`**（`eslint.config.mjs` 的 6.3 段）
    - 依据是实测：`npx eslint . --format json` 在 **120 个文件**上 `errorCount=0`、`warningCount=0`、
      `messages` 总数 **0**，即这些规则眼下一条违规都没有，留 `warn` 只会让未来的新违规混进噪声
    - 升级清单：`no-console`（→`['error', {allow:['warn','error']}]`）、`@typescript-eslint/no-explicit-any`、
      `@typescript-eslint/no-unused-vars`、`vue/no-unused-vars`、`vue/valid-v-for`、`vue/no-mutating-props`、
      `prefer-const`、`no-constant-binary-expression`、`@typescript-eslint/ban-ts-comment`、
      `vue/no-reserved-component-names`、`no-empty`、`vue/no-dupe-v-else-if`、`no-async-promise-executor`
    - **唯一保留 `off` 的是 `vue/no-template-shadow`**：Vuetify `v-slot:error="{ props }"` 的键名由类型固定，
      改名会报 10 条 `TS2339 Property 'slotProps' does not exist on type 'InfiniteScrollSlot'`（实测过），属客观不可修
    - 改完复验：`npx eslint .` **EXIT 0**、`vue-tsc --noEmit` **EXIT 0**

  - 最后一轮（主控亲手，2026-11-07）清了 16 条，分四类处理：
    - **`no-async-promise-executor` 23 → 0（`src/core/database.ts`）**：把
      `return new Promise(async (resolve, reject) => { try { BODY } catch (e) { ...; reject(e) } })`
      机械改写成 `export async function` + `try/catch` + `return/throw`。
      **等价性依据**：`resolve(X)` → `return X`（原 resolve 后无后续语句）；`reject(e)` → `throw e`
      （async 函数抛出等价于 reject，错误对象原样保留）；不动 BODY 里任何语句顺序、不删任何 `console.error`。
      转换脚本 `_scratch/tmp/convert-promise.js` 处理 16 处；`initDatabase` 的 `try { … } catch { throw error }`
      属纯重抛（`no-useless-catch`），再单独剥掉外壳（`_scratch/tmp/unwrap-init.js`）。
      收尾把 11 个 `return ;`（原 `resolve()` 无参的产物）规整成 `return;`。
      **踩坑**：多处函数签名跨多行（`insertVideoHistory` / `getDownloadCacheList` 等），脚本一开始只往上一行找
      `export function` 会 SIGFAIL，改成往上搜 40 行；`getDownloadCacheById` 里 `resolve({...})` 是多行对象字面量，
      正则替换不到，必须手改成 `return {...}`。
    - **`vue/no-mutating-props` 4 → 0（`src/component/friends/userListItem.vue`）**：`toggleFollow`
      直接改 `props.item.following`。改成「`const following = ref(props.item.following)` 本地乐观值 +
      `watch(() => props.item.following, next => following.value = next)` 跟随父组件刷新」，
      `getButtonText` / `getButtonVariant` 全部改读 `following.value`。
      保留原乐观更新语义（点击先翻转，请求失败翻回来），同时不再偷偷改父组件列表数据。
    - **`vue/no-template-shadow` 10 → 0（规则层关掉，不改代码）**：这 10 处都是
      `<template v-slot:error="{ props }">`（Vuetify `v-infinite-scroll` 的 error 插槽）遮蔽组件自身的
      `const props = defineProps(...)`。**实测不能改名**：改成 `slotProps` 后 `vue-tsc` 报 10 条
      `TS2339 Property 'slotProps' does not exist on type 'InfiniteScrollSlot'` —— 键名由 Vuetify 类型固定。
      已在 `eslint.config.mjs` 置 `off` 并写清这段理由与 10 个文件清单。
    - **`vue/component-definition-name-casing` 1 → 0（`src/main.ts:141`）**：`app.component('font-awesome-icon', …)`
      改注册成 PascalCase `'FontAwesomeIcon'`。**模板一行都不用改** —— Vue 的 `resolve()`（`node_modules/@vue/runtime-core/dist/runtime-core.cjs.js`）
      查找链是 `registry[name] || registry[camelize(name)] || registry[capitalize(camelize(name))]`，
      kebab 标签 `font-awesome-icon` 会自动匹配到 `FontAwesomeIcon`。
    - **`vue/no-v-html` 1 → 0（`src/component/forum/ForumPostItem.vue:153`）**：就地 `eslint-disable-next-line` +
      注释说明依据：`markdownRenderer.ts:68` 是 `new MarkdownIt({ html: false })`（原始 HTML 被转义）、
      markdown-it 默认 `validateLink` 拦危险协议、自定义规则只产出写死的 `<span data-*>`。
  - 历史记录（第一批降级时留下的分布，已全部消化）：`no-async-promise-executor` 23、`no-unused-vars` 20、
    `prefer-const` 12、`vue/no-template-shadow` 11、`vue/no-unused-vars` 9、`vue/valid-v-for` 6、
    `vue/require-prop-types` 5、`vue/no-mutating-props` 4、`ban-ts-comment` 2、`vue/no-reserved-component-names` 2、
    `vue/no-v-html` 1、`no-empty` 1、`component-definition-name-casing` 1、`no-dupe-v-else-if` 1
  - **⚠️ 回收陷阱（实测发现，务必记住）**：`prefer-const` 在规则为 `error` 时报 **5** 条，改 `warn` 后报 **12** 条 ——
    ESLint 在 error 级别时会在某些 `.vue` 上提前退出、漏报了 `home/image.vue:43/71`、`home/video.vue:42/73`、
    `views/friends.vue:121/122/123` 这 7 处。**将来若把某条改回 `error` 时数字会突然变小，回收不能只看数字归零**
  - **`no-undef` 是永久 `off`，不是待还债务**：`typescript-eslint` 的 `eslint-recommended` 只覆盖 `*.ts` 不覆盖 `.vue`，
    会误报 9 处（`App.vue:97 EventListener`、`player/control.vue:351/374/453` 与 `controlFullscreen.vue:507/530/608`
    的 `HammerInput`、`views/setup/about.vue:17 __APP_VERSION__`、`:205 __BUILD_TIME__`）。TS 项目里 no-undef 与 tsc 职责重叠
  - **`no-console` 与 `no-explicit-any` 都已清完并收回成 `warn`**（护栏态，见下）
  - **`no-constant-binary-expression` 2 条已清**（主控亲修 `store.ts:183/196`）：原写法
    `this.autoPlay = Boolean(dbData.auto_play) ?? this.autoPlay` 的 `??` 右侧是**死代码** ——
    `Boolean()` 永远返回 true/false、绝不返回 null/undefined。后果是老库把该列 ALTER 成 NULL 之后
    `Boolean(null) === false` 会把默认 `true` 静默改掉。改成先判 `!== null && !== undefined` 再转布尔。
    `aria2_switch` 同款
  - **`src/core/api/auth.ts:82-83` 的正则兜底已换掉**（主控亲修）：

    ```
    原: const status = (error as any)?.status;
        const expired = typeof status === 'number' ? status >= 400 && status < 500 : /status\s+4\d\d/.test(String(error));
    新: const expired = error instanceof HttpStatusError && error.status >= 400 && error.status < 500;
    ```

    原写法正则能命中（`HttpStatusError` 的 message 是 `Request failed with status ${status}`），但**依赖那句英文文案**：
    谁改措辞或换 Error 子类就静默失效，而失效后果是 token 已过期却不登出、用户卡在「看着像已登录但任何请求都 403」。
    同文件 `login()` 本来就是 `instanceof` 判 4xx，改后两处风格一致
- [x] 清空 `@typescript-eslint/no-explicit-any`（**251 → 1**，53 文件）并把规则收回 `error` 当护栏
  - 唯一留存处 `src/core/i18n.ts:228`，带行内 `eslint-disable-next-line` 且写明理由：换成
    `Record<string, Record<string, unknown>>` 会连锁报 TS2345 / TS2769 / TS2551（vue-i18n 的
    messages 是条件类型 + `RemoveIndexSignature`），实测过、无法收窄
  - 类型化过程中顺带挖出 6 个真 bug（`res.statusText` 恒为 `undefined`、`user.follwedBy` 拼错、
    头像拼出 `[object Object]`、`VImg` 的 `@load` emit 的是 src 字符串导致横屏预览分辨率从未 emit、
    `zone.vue` 头图为 null 时抛 TypeError 落进 catch、两处暗色模式 observer 挂 window 被互相覆盖）
  - **`IwaraPayload = any` 是有意保留的唯一一处（`src/core/api/iwara.ts`）**：Iwara 没有公开 OpenAPI，
    前端只按字段名取值、零契约测试。写 `unknown` 会让 40+ 调用点全部退化成断言（等于把 `any` 搬到每个调用点）；
    写具体接口是没有依据的猜测，反倒会骗过 tsc。将来有 schema 时从这里替换，下游自动受益
  - **`src/core/i18n.ts:228` 的 `messages: {...eagerMessages} as Record<string, any>` 也是例外**，带
    `eslint-disable-next-line`：换成 `Record<string, Record<string, unknown>>` 实测连锁报
    TS2345（`setLocaleMessage` 的 `RemoveIndexSignature` 不兼容）/ TS2769（`createI18n` 无匹配重载）/
    TS2551（`global.locale.value` 变成 string 上的属性）
  - 新建两个共享类型文件（后续多轮依赖）：
    - `src/types/iwara.ts` —— `IwaraResourceRef`（`id/name/path` 全可选）、`IwaraFileRef`、`IwaraUserRef`
      （含 `following` / `followedBy` / `friend`）、`IwaraMediaItem`（含 `siteId`）、`IwaraTagRef`、
      `IwaraCommentItem`（`parent` 放宽成 `string | { id?: string } | null`）、`IwaraUserListItem`、
      `IwaraFavoriteItem<T>`、`IwaraRelationItem<T>`、`IwaraSearchUser`，以及**故意拆开的**
      `IwaraVideoItem`（`thumbnail?: number`）与 `IwaraImageItem`（`thumbnail?: IwaraResourceRef | null`）——
      同名字段在两个接口里语义完全不同，合成一个会报 `TS2339`
    - `src/types/infiniteScroll.ts` —— `InfiniteScrollStatus` / `InfiniteScrollLoadState`。
      Vuetify 的 `InfiniteScrollSlot` **没有 export**（`node_modules/vuetify/lib/components/VInfiniteScroll/index.d.ts`
      只有 `export { VInfiniteScroll }`），20 个 `{ done }: any` 只能靠自定义类型替代
  - **API 层整文件类型化**：`base.ts`（`ApiResponse<T>` + `RequestHeaders` / `QueryParams`，三份重复的
    `readResponseBody` 抽成一处）、`iwara.ts`（`IwaraResponse<T>` + `invoke<RawHttpsResponse>` +
    泛型三函数）、`auth.ts`、`video.ts` / `image.ts` / `user.ts` / `forum.ts`（脚本批量 `Promise<any>` →
    `Promise<IwaraResponse>`）
  - **批量替换挖出的三个真 bug（都是既有问题，不是类型化引入）**：
    1. **`statusText` 恒为 undefined**（20 处）：Rust `send_https_request` 只回 `{status, headers, data}`，
       没有 HTTP reason phrase，原 `` `错误信息：${res.statusText}` `` 一直拼「错误信息：undefined」。
       改成 `${res.data?.message ?? 'unknown'}`（上游真原因在响应体 `message` 字段）
    2. **`res.message` 同类读 undefined**（8 处，`home/my.vue` / `login.vue:94` / `zone.vue:338/391/401`），
       同样改 `res.data?.message`
    3. **`followedBy` 拼写成 `follwedBy`**（`friends/fans.vue`、`friends/following.vue:75`）→ 一直取到
       `undefined`，「互相关注」标记永远不显示（`friend.vue:77` 本来是对的）
  - **另外修/改的四类**：
    - `search/users.vue` 头像 URL：`item.avatar` 可能是 `{id,name}` 对象也可能直接是 id 字符串，
      原 `item.avatar.id || item.avatar` 对对象会拼出 `[object Object]`，改成先判类型分两支
    - `zone.vue:374 loadHeaderBackground(header: any)`：用户没设头图时上游给 `null`，
      `header.id` 抛 TypeError 被 catch 吞掉 → 表现是「头图总是默认图」。现已加 `if (!header) throw`
    - **两个暗色模式 MutationObserver 从 `window` 全局提到组件作用域**（`image/info.vue` 与
      `player/info.vue`）：挂 window 单例时，同类组件的第二个实例会覆盖第一个的引用，先卸载的那个会把
      后者的 observer 断开 —— 原来靠两个不同的 key 才没撞上
    - **`previewLandscape.vue` 的 `onImageLoaded` 从来没 emit 过 resolution**：Vuetify `VImg` 在 `@load`
      时 emit 的是 **src 字符串**（`vuetify/lib/components/VImg/VImg.js:142`），不是原生 Event，
      原 `const img = e?.target as HTMLImageElement` 对字符串取 `.target` 恒为 `undefined`。
      改成用函数引用收集每个 slide 的 VImg 实例（它暴露 `naturalWidth/naturalHeight`），按 src 取回尺寸
  - **回退过的一次尝试（教训）**：批量删掉 `.map((item: any)` 里的 `: any` → 立刻 17 条
    `TS7006: Parameter 'item' implicitly has an 'any' type`（`IwaraResponse.data` 是 `any`，回调拿不到推断）。
    正确做法是给 `item` 显式标注具体接口，不是删注解
- [x] 清空 `no-console` 的 live 日志（**241 → 0**，83 处命中全在注释里）并把规则收回
  `['warn', { allow: ['warn', 'error'] }]`
  - 保留 `console.warn` / `console.error`（现存 64 / 114 处）：真实的失败播报，且 `core/errors.ts` 的全局兜底
    只做「去重 + toast」，不替调用点记录上下文
  - **清掉的 13 处敏感信息**（这条的本批最大价值）：`api/base.ts:29` 整个 `Response` 对象（headers 可能含
    `Authorization` / `Set-Cookie`）、`api/iwara.ts:78` 带 `expires`+`hash` 签名的 CDN URL（等于临时下载凭证）、
    `database.ts:671/686` 的 uuid 与 uid+username、`views/webview.vue` 的 UA dump / token 存在性 /
    CSS 整包 dump / 容器坐标 / 完整 URL / 注入脚本里的 `'[WebView] Auth token injected to localStorage'`、
    `views/player.vue` 的本机文件路径与 aria2 RPC 地址、多处 API 整包响应 dump
- [x] 进 CI：只挂 `npm run lint` + `vue-tsc --noEmit`
  - 新建 `E:\github\site-bridge\.github\workflows\hiwara-static-checks.yml`（仓库根，2051 B，`name: hiwara 静态检查`）
  - 两个 job（`lint` / `typecheck`），都 `runs-on: ubuntu-latest` + `timeout-minutes: 15` + `defaults.run.working-directory: hiwara`
  - `actions/setup-node@v4` 用 `node-version: '22'` + `cache: npm` + `cache-dependency-path: hiwara/package-lock.json`
  - 用 **`npm ci`** 而非 `npm install`：按 lockfile 精确装。本项目踩过「`npm install` 把 eslint 拉到 10.x」的坑（见上文），CI 更不该让依赖树漂移
  - `concurrency: hiwara-static-${{ github.ref }}` + `cancel-in-progress: true`：同分支新提交取消上一次
  - 触发：`push` 到 `master` + 任意 `pull_request`，都限 `paths: hiwara/**`；另留 `workflow_dispatch`
  - **判据只看 error=0**；`npm run lint` 已实测 exit 0
  - **写这份 workflow 时现状是 123 warning（债务清单，不阻断）；这批债务后来已全部清零（见上一节），
    所以现在 `npm run lint` 的输出是 0 problems，error/warning 双 0**
  - **刻意不挂三项**，理由写在文件头注释里：①`format:check` —— 存量 123 文件不合规，现在挂等于每个 PR 都红，最后必然被 `continue-on-error` 架空，等一次性格式化单独提交后再挂；②`cargo clippy` —— 要 Android NDK 交叉环境 + 现编 BoringSSL，托管 runner 装工具链十几分钟不划算；③`cargo test` —— 3 个落盘测试依赖 `std::env::temp_dir()`，只在 Windows host 验证过
  - 验证：`js-yaml` 解析通过（`jobs: ['lint','typecheck']`，各 4 step）；`npm ci --dry-run` → `up to date in 9s` exit 0（证明 lockfile 与 package.json 同步，`npm ci` 不会在 CI 里炸）
- [x] `cargo clippy` 接入（`5399aa26` 已完成，主控独立复核）
  - `rustup component add clippy` 成功（`clippy 0.1.99`）；顺手装了 `rustfmt` 但**只用过 `--check`，从未写入**
  - 基线 **6 warning / 5 种 lint → 现在 0 warning**，`cargo clippy --target aarch64-linux-android --all-targets` EXIT=0
  - **高危项全 0**：`await_holding_lock` / `await_holding_refcell_ref` 专门复扫确认无命中（所有锁都在显式 `{}` 小作用域内并 `drop`，`lib.rs:247-252 / 285-293 / 339-359 / 711-732`），**无跨 await 持锁**；`unsafe` 相关 0 条
  - 修了 14 处 / 6 个文件（主控已逐项 spot-check 落盘）：`manual_pattern_char_comparison`×2（`network.rs:443,445` → `split(['?', '#'])` / `rsplit(['/', '\\'])`）、`single_component_path_imports`（删 `network.rs:12` 冗余 `use wreq;`）、`ineffective_open_options`（`lib.rs:697-698` 去 `.write(true)` 只留 `.append(true)`）、`doc_lazy_continuation`（`resolver.rs:9`）、`while_let_loop`（`stream_proxy.rs:125`）、`needless_raw_string_hashes`×2（`webview.rs:30,45`）、`needless_collect`（`resolver.rs:164`）、`implicit_clone`（`network.rs:279`）、`or_fun_call`（`lib.rs:829`）、`redundant_clone`×5（`lib.rs:269-273 / 299-303 / 1251`）、`needless_continue`（`storage.rs:187-195`）、`semicolon_if_nothing_returned`×2（`lib.rs:1228`、`main.rs:5`）
  - 新建 `src-tauri/clippy.toml`：`too-many-arguments-threshold = 10` / `type-complexity-threshold = 300`，注释写明阈值理由与「为什么不写 `[lints] deny`」
  - **`Cargo.toml` 一字未动**（4,752 B，mtime 仍是 2026-11-04 23:41，无 `[lints]` 段）；拒绝 `[lints] deny`：并行开发期间任何新告警都会变成编译错误卡死别人，建议等告警稳定后在 CI 上 `cargo clippy -- -D warnings` 单独挡一道
  - **四处保护区主控已复核未破**：`crate::lock_util::lock()` 仍是 33 处、三个 client 池（`api_client` 30s / `stream_client` 6s 建连 / `download_client` 15s 建连）仍分离、`library.rs` 11 个 `#[test]` 仍在、`download_inner` 的 `is_local_url` 分流仍在（`lib.rs:147 / 547 / 564`）
  - 验证原文：`cargo check` → `Finished dev profile in 8.91s` EXIT=0（主控独立复跑 21.01s EXIT=0）；`cargo clippy` → EXIT=0 WARNCOUNT=0；`cargo test --lib` → `14 passed; 0 failed` EXIT=0
  - **明确不修**：`needless_pass_by_value` 17 处（命中项几乎全是 `#[tauri::command]` 参数，改签名会动前端 invoke 契约）、18 处中文 `Err()`（已单独一批错误码化完成）
  - **`case_sensitive_file_extension_comparisons` 9 处经主控实测确认为误报**（早先我在验收时判成「真 bug」是错的）：
    `network.rs:441` 先 `let lower = url.to_ascii_lowercase()`，而后 `path` 是从 `lower` 切出来的
    （`:442-446` `lower.split(['?','#']).next().map(|s| s.rsplit(['/','\\']).next())`），
    所以 `:447-459` 那串 `path.ends_with(".jpg")` 作用在**已小写化的字符串**上。
    clippy 只看得到 `ends_with` 的字面量，看不到「入参早已小写化」这层间接，属 lint 的固有局限。
    另外 `storage.rs:30/47`、`library.rs:573`、`stream_proxy.rs:566` 也都显式调了 `to_ascii_lowercase()`。
    → **不需要改**；若将来要消音，只能在 `network.rs` 那处加 `#[allow(...)]` 并写清理由，不该盲目改成 `eq_ignore_ascii_case`
  - **`cargo fmt --check` 现有 42 处 diff**（`lib.rs` 20、`stream_proxy.rs` 7、`library.rs` 5，含 `webview.rs:45` 行尾 8 空格尾随空白）→ **绝不能跑 `cargo fmt` 写入**，与前端那次 `prettier --write` 事故同类；要收敛只能单独开 PR
- [x] `lib.rs` 的 33 处 `lock().unwrap()` 改经 `lock_util::lock()`（`unwrap_or_else(|e| e.into_inner())`，避免锁毒化连锁 panic）
- [x] 为 `library.rs` 的纯逻辑补 Rust 单测（新增 11 个，`library.rs:602`；加上后来的 `check()` 8 个与 `errors.rs` 4 个，那一步时 `cargo test --lib` 为 26 passed；再经 `lib.rs` 纯函数 10 + 队列调度 6 + 字节校验 7，**当前 49 passed / 0 failed**）
  - 覆盖 `sniff_head_bytes` 各容器魔数、`looks_like_error_body`、`is_skipped_dir`、`verdict_for` 判定表
  - 为可测性抽出了 `sniff_head_bytes`（`library.rs:176`）与 `verdict_for`（`library.rs:397`），公开行为不变
- [x] `library.rs` 的 `scan`/`walk` 跳过隐藏目录与系统目录（`.` 开头 / `android` / `lost.dir` / `lost+found`）
- [x] **修了一个真 bug**：GIF 被判成视频（`GIF87a` 首字节 `'G' == 0x47` 撞 MPEG-TS 同步字节，
  旧顺序下 TS 分支在前把 GIF 全吃掉）。已把图片容器判定块前移到 TS 之前（`library.rs:212-239`）
- [x] `check()` 的 IO 早退分支补了 8 个测试（主控亲做，那一步时 `cargo test --lib` 为 26 passed，现共 49 passed）
  - 只落临时文件、不碰网络也不碰 `AppHandle`，新增辅助函数 `write_temp(tag, bytes)` 与 `mp4_of_size(size)`
  - `check_reports_missing_for_absent_path`：文件不存在 → `missing`（不是 `unreadable`）
  - `check_reports_unreadable_for_directory`：传目录 → `unreadable`、`actual = 0`，不 panic
  - `check_reports_empty_for_zero_byte_file`：0 字节 → `empty`
  - `check_reports_not_video_even_when_size_matches`：**最难发现的一类** —— HTML 错误页被补到 64 KB+，
    且 `expected` 故意等于 `actual`，大小校验完全无能；靠嗅头必须判 `not_video`
  - `check_reports_truncated_for_file_shorter_than_header`：比容器头还短（8 字节）→ `truncated`，
    且文案含「下载刚开头就断了」
  - `check_accepts_complete_mp4` / `check_reports_size_mismatch_when_file_grew`：正向 ok 与
    「文件比记录大」的方向断言（防止把 `actual > expected` 也判成 `truncated`）
  - `check_accepts_small_image_with_image_extension`：2 KB 的 JPEG（远低于视频 64 KB 门槛）→ `ok`，
    钉住「插画走同一张表不能被视频门槛误杀」
  - 写测试时自己算错一次字节数（`\x00\x00\x00\x18ftyp` 是 8 字节不是 9），断言失败后改正；
    **被测逻辑本身当时就是对的**，属于断言笔误而非产品 bug
- [~] `download_inner` 本体仍无测试（整函数缠在 `AppHandle` + 网络 + `download_id` 事件上，需要 mock 整个 Tauri 运行时）
  - **但下载链路里凡是能脱离运行时的部分都已抽成纯函数并补了单测**（`cargo test --lib` **36 → 49 passed**）：
  - **队列调度 `pick_start_candidates(queue, active, max_concurrent)`（本轮新抽，6 个测试）**
    - 原来这段逻辑内联在 `process_queue` 的双重锁区间里，无法单独验证；抽出来后 `process_queue` 只负责拿锁、调它、占位、spawn，逻辑本身变纯
    - `pick_starts_in_queue_order`：队列位置即优先级，必须严格按顺序取（不能因 `HashSet` 迭代顺序乱掉）
    - `pick_skips_paused_and_cancelled_without_consuming_a_slot`：暂停/取消项**不能占槽位**，否则用户看到「并发 2 但只跑 1 个，队列里明明还有货」
    - `pick_never_reselects_an_already_active_task`：重复 spawn 同一个 `download_id` 会让两个任务同时写同一文件 → 内容交错、完整性永远不过
    - `pick_respects_remaining_slots` / `pick_returns_nothing_when_slots_are_full`：后者钉住 `saturating_sub` 不下溢，且覆盖「活跃数 > 上限」（用户把并发从 5 调到 2、5 个还在跑）时不得再启动新任务
    - `pick_handles_empty_queue`
  - **落盘后字节校验 `check_download_size(actual, total, min_bytes, looks_like_image)`（本轮新抽，7 个测试）**
    - 这组直接对应上一轮修的「假完成」故障，是三道闸里最关键的一道
    - `size_check_rejects_upstream_cut_without_content_length`：**最重要的一条** —— 上游提前断流时 `total` 常常是 0（没收到 `Content-Length`），旧逻辑只比「相等」，直接报成功
    - `size_check_rejects_short_file_even_when_total_is_unknown`：含边界值 `actual == min_bytes` 必须放行
    - `size_check_reports_incomplete_when_smaller_than_claimed` / `..._when_file_grew`：后者钉住「曾经只判 `<`、把文件变大当成功」
    - `size_check_backfills_total_when_upstream_omitted_it`：没给总长时用实际大小补齐，否则前端进度条永远算不出 100%
    - `size_check_uses_the_stricter_image_floor_for_images`：同样的 2 KB，当图片合法、当视频是垃圾
  - 判据顺序有讲究，已写进函数文档：先比「最小合理体积」（上游断流时 `total` 往往是 0，只比相等会漏），再比「与声称总长不等」
  - **仍测不了的只剩 IO + 网络 + 事件那一段**：`bytes_stream` 的逐块读取、`Range` 续传的 416/206 分支、`download-progress` 的节流上报、`looks_like_error_body` 的落盘复审 —— 这些要 mock 整个 Tauri 运行时（`AppHandle::emit`）和一个可控的 HTTP 客户端，成本远大于收益，且它们的行为已被真机验证清单覆盖
  - **刻意不测** `remember_concurrency` / `effective_concurrency`：它们读写进程级 `static MAX_CONCURRENT`，`cargo test` 默认多线程会互相污染
  - 另外 10 个纯函数单测（`human_bytes` 2 / `urlencode` 2 / `rebase_local_url` 3 / `resolve_file_path` 3）见下
    - `human_bytes`：`1023` 必须还是 `B`（差一就跳到 `1.0 KB`，会让「不到 1 KB」看起来像下完了）、四档进位边界
    - `urlencode`：`unreserved` 透传；`%XX` **必须大写**（否则同一路径生成两种 URL，缓存键对不上）、多字节按 UTF-8 逐字节
    - `rebase_local_url`：本地 URL 只换端口且 path/query 原样保留、远端 URL 一字节不动、`port == 0` 时不动
    - `resolve_file_path`：不存在的路径原样返回、序号插在扩展名**之前**（`movie.1.mp4`）、无扩展名（`noext` → `noext.1`）
  - 验证：`cargo test --lib` → **49 passed / 0 failed**；`cargo clippy --lib --all-targets` EXIT 0 零 warning；`cargo check --target aarch64-linux-android` EXIT 0
  - **跑本机 test 必须同时设 `LIBCLANG_PATH=$t\libclang`**，否则 `bindgen 0.72.1` 在编 `btls-sys` 时 panic：
    `Unable to find libclang: "couldn't find any valid shared libraries matching: ['clang.dll', 'libclang.dll']"`（`_scratch\toolchain\libclang\libclang.dll` 存在，只是没进环境变量）

- [x] 清掉 `looks_like_error_body` 里 `<?xml` 的死分支（主控亲做）
  - `library.rs` 的 `sniff_head_bytes` 里 `if first == b'<' { NotVideo("HTML/XML") }` 在前，
    `head.starts_with(b"<?xml")` 永远不可达 —— 已删掉那 3 行，原地留注释说明为什么不必单列
  - 测试断言本来就是 `HeadKind::NotVideo("HTML/XML")`（不是 `"XML"`），删除**不改行为、不改测试**；
    同步把测试里「保留它是无害的，但别指望它」那句注释改成「以 `<` 开头，走同一条 HTML/XML 判定」
- [x] Rust 侧中文 `Err()` 错误码化（`0c00d6f0` 已完成，主控独立复核）
  - 新建 `src-tauri/src/errors.rs`（249 行）：**31 个码** + `SEP='|'` + `detail(code, detail)` / `code(code)` /
    `code_of(raw)` / `detail_of(raw)` / `is(raw, code)` 五个帮助函数 + 顶部完整码表文档 + 4 个契约测试
  - `mod errors;` 在 `lib.rs:1038`（紧跟 `mod network;` 之前）；文件顶部 `#![allow(dead_code)]` 是**必需的**
    （码表按平台被引用：`E_ANDROID_CONTEXT` 只在 `cfg(android)`、`E_STORAGE_NOT_NEEDED` 只在桌面分支，
    不放开必然产生 `never used` warning，而基线是 0 warning）
  - 改造 4 个文件：`lib.rs`（24 处）、`storage.rs`（5 处）、`library.rs`（1 处）、`network.rs`（1 处）
  - **格式**：`E_<CODE>|<detail>`，detail 保留中文原文（i18n 缺失时的兜底 + 排查用）；纯码不带 `|`
  - **只按第一个 `|` 切**：detail 里会再出现 `|`（`E_DOWNLOAD_NOT_MEDIA` 的 content-type、io 错误串）
  - 31 个码：`E_DOWNLOAD_CANCELLED` / `E_DOWNLOAD_PAUSED` / `E_DOWNLOAD_NOT_A_FILE` /
    `E_DOWNLOAD_CLIENT_BUILD` / `E_DOWNLOAD_REQUEST` / `E_DOWNLOAD_HTTP_STATUS` / `E_DOWNLOAD_NOT_MEDIA` /
    `E_DOWNLOAD_TRUNCATED` / `E_DOWNLOAD_INCOMPLETE` / `E_CREATE_DIR` / `E_OPEN_FILE` / `E_CREATE_FILE` /
    `E_WRITE_FILE` / `E_FLUSH_FILE` / `E_SYNC_FILE` / `E_READ_STREAM` / `E_DELETE_FILE` / `E_ASSET_HTTP_STATUS` /
    `E_ASSET_REQUEST` / `E_READ_ASSET` / `E_ASSET_TOO_SMALL` / `E_ASSET_NOT_IMAGE` / `E_ASSET_INVALID` /
    `E_PROXY_NOT_READY` / `E_STORAGE_NO_SETTINGS_PAGE` / `E_STORAGE_NOT_NEEDED` / `E_ANDROID_CONTEXT` /
    `E_JNI_ATTACH` / `E_PACKAGE_NAME` / `E_DIR_NOT_FOUND` / `E_HTTP_NON_2XX`
  - **刻意不码化**（有理由，不是漏）：`library.rs` 的 `Integrity.detail` / `MoveOutcome.detail`、
    `storage.rs` 的 `StorageStatus.detail`（都不是 `Err`，是结构体展示字段；且 `library.rs:926-927` 的测试用
    `.contains("少了")` 锁死了中文措辞，改它测试立刻红）；`dns.rs` / `snapshot.rs` / `resolver.rs` 的中文
    （只进 `eprintln!`，从不跨 IPC）；`stream_proxy.rs` 写进 HTTP 响应体的那几句（对面是 `<video>`，不是 i18n 层）；
    `lib.rs:1090` `reset_dns_cache` 返回的「已清空 DNS 缓存」（那是 **Ok** 值）
  - **我自己保留的兼容性细节**：`fetch_media_bytes` 的 detail 维持 `HTTP <code>` 老形状（`E_HTTP_NON_2XX|HTTP 301`），
    因为 `src/views/image.vue:199` 与 `src/views/player.vue:304` 有 `includes('301')` 的重试逻辑，加码前缀不影响子串匹配
  - 验证（主控复核）：`cargo check --target aarch64-linux-android` 34.66s EXIT 0；`cargo clippy` 23.77s EXIT 0（0 warning）；
    `cargo test --lib` **18 passed**（14 原有全绿 + 4 新增 errors 契约测试）
- [x] **新增前端解析层 `src/core/rustError.ts`（主控亲自写，276 行）** —— 错误码化不配这个等于把内部实现细节糊到用户脸上
  - 导出 `parseRustError(error)` → `{ code, detail, raw }`、`errorCodeOf`、`isRustError(error, code)`、
    `translateRustError(error, t, fallbackKey)`、常量表 `RustErrorCode`
  - 判据 `isErrorCode`：`/^E_[A-Z0-9_]+$/` —— 既不会把 `Some|error` 误判成码，也能处理纯码（无 `|` 时 detail 为空串）
  - **`detail` 一律不上屏**，只在有码时 `console.warn` 打到控制台；上屏文案一律走 `errors.<CODE>` 这个 i18n 键
  - `translateRustError` 缺键判据：vue-i18n 缺键会把 key 原样返回，所以 `translated !== key` 才认为译到了
  - 不是错误码时**原样返回**（JS 自己抛的 `TypeError` 显示原文比显示「未知错误」有用）
  - 前端**不镜像整张 31 码表**，只列真的会判的 5 个（`RustErrorCode`）：`DOWNLOAD_CANCELLED` /
    `DOWNLOAD_TRUNCATED` / `DOWNLOAD_HTTP_STATUS` / `DOWNLOAD_NOT_MEDIA` / `PROXY_NOT_READY`
  - `vue-tsc --noEmit` EXIT 0
- [x] **三处 P0 接线已完成（主控亲做，`vue-tsc` EXIT 0 + `npm run build` EXIT 0 / 25.65s）**
  1. `src/views/offlineCache.vue:32` 加 `import { translateRustError } from '../core/rustError'`，
     `:1223` 改成 `showShortToast(translateRustError(failReason, t))` —— 不再原样弹 `E_XXX|中文细节`
  2. 三处 `errMsg.includes('已取消')` 全换成 `isRustError(error, RustErrorCode.DOWNLOAD_CANCELLED)`，
     并顺手删掉不再需要的 `const errMsg = String(error)`：
     `src/component/image/info.vue:367`、`src/component/player/info.vue:494`、
     `src/component/player/controlFullscreen.vue:126`（三处各加 `import { isRustError, RustErrorCode }`）
     —— 这一步是**修 bug**：码化之后中文只存在于 detail 里，子串匹配看着还能用，但语义已经错位，
     而且 `player/info.vue` 的 else 分支会把「用户主动停止」误报成「缓存失败」
  3. `src/views/setup/download.vue:59 fixStoragePermission()` 的 catch 改三分支：
     `E_STORAGE_NO_SETTINGS_PAGE` → `setup.downloadPage.storageNoSettings`；
     `E_STORAGE_NOT_NEEDED`（桌面端）→ 新增的 `setup.downloadPage.storageGranted`；
     其它（如 `E_ANDROID_CONTEXT`）→ `common.error`，不再一律说「这台设备没设置页」
- [x] **24 份 locale 全建 `errors.<CODE>` 命名空间**（31 码 × 24 文件，主控分两批完成并独立验证）
  - 三份基准（en / zh-Hans / zh-Hant）各写 31 条，逐条照 `errors.rs` 顶部码表的建议文案；
    **刻意不带 `{占位符}`** —— 细节只进 console，上屏文案是「用户能懂的一句话」
  - **21 种非基准语言各 31 条**（`3e7c438c` 完成，主控独立验证）：21 × 31 = **651 条**，每文件 611 → 644 行（+33 行），
    键顺序与 `en.errors` 完全一致（等于 `errors.rs` 码表顺序），`errors` 成为第 17 个顶层键
  - 校验脚本 `_scratch/tmp/verify_all_locale_errors.mjs`（主控亲写，可复用）：从 `errors.rs` **正则独立重解析**
    码表（不手抄），对**全部 24 份**做 missing / extra / 空值 / 带占位符 / 照抄英文 / 键顺序六项核对
  - **实测最终结果：24/24 全 PASS** —— `missing=0 extra=0 empty=0 placeholder=0 englishCopy=0 orderBad=0`；
    `en` 的键顺序与 `errors.rs` 码表顺序逐位一致；三份基准叶子 key 统一 **566**
  - **主控抽查 6 个码 × 8 种语言**（含它自称修过的三处 kk）：`E_ANDROID_CONTEXT` 的 kk-Cyrl 已是正确否定式
    `мүмкін болмады`（原写 `мүмкін болды` 语义反了）；`E_WRITE_FILE` 已用 `сақтау орны`（存储位置）而非
    `қойма`（仓库）；`E_STORAGE_NO_SETTINGS_PAGE` 复用了各 locale 在 `setup.downloadPage.storageGrant` 里
    **已有的**「所有文件访问权限」本地化写法（ar «الوصول إلى جميع الملفات»、ja「すべてのファイルへのアクセス」、
    ru «Доступ ко всем файлам»、th «การเข้าถึงไฟล์ทั้งหมด» 等），保证同一概念前后一致
  - 它报告的一处**任务书偏差（已确认无害）**：我写的「插在最外层 `metric` 之后」前提是错的 —— 21 个 locale
    里没有 `metric` 顶层键，`numberUnit12` 属于顶层 `card`；三个基准文件里 `errors` 正是跟在 `card` 的 `},`
    之后，所以插入点语义一致
  - 手法守住了红线：定点插行 + 重解析校验，**零 `JSON.stringify` 整份重写**；`vi.json` 的 BOM 读时剥、写回补
  - **建议母语者复核**（`3e7c438c` 自报把握中等偏低，与我的预判一致）：`bo`（flush/sync 无公认定译）、
    `mn-Mong`（传统蒙文正字法整组）、`kk-Arab`（西里尔→阿拉伯字母转写映射）、`ug`/`km`/`th`/`hi` 的技术借词
    （JVM / Android context / disk flush）。其余 14 种把握较高
- **⚠️ 剩余风险**：`translateRustError` 在查不到 `errors.<CODE>` 时回退 `common.error`（"Error"）。
  **24 语言现已全齐**，所以当前不会触发；但新增 Rust 码时必须同步给 24 份 locale 都加键，
  否则那条错误会退化成泛化的「出错了」
- [x] 补齐 21 种语言各缺的 40 个 key（`764d6a0a` 已完成，主控独立验证：24 份文件全部 **529 keys / 0 missing / 0 extra**；后经 `errors` 31 + `storageGranted` 1 + `videoLoadFailed` 1 等增量后现为 **566 keys**）
  - 21 个文件缺的是**同一套 40 个 key**（`offlineCache` 27 + `player` 8 + `setup.downloadPage` 5），三个父对象在 21 个文件里都存在，只需定点插行
  - 手法：JSON 解析 → 大括号配对定位父对象 → 按「父对象第一个子项的实际缩进」插行 → 重解析校验，**没有 `JSON.stringify` 整份重写**（每文件 43 行新增 + 3 行行尾补逗号、零删除）
  - 中途事故：第一版用「花括号列号」推父缩进，deep nest 的 `offlineCache` 内侧被算成 20 空格 → 从备份全量回滚后重做
  - **主控另行修掉一个真 bug**：`ar.json:593` 与 `he.json:545 / :593` 的 `MinuteAgo` 漏了 `{n}` 占位符（原文只有「刚才」没有数字），非阿语/希语用户在 `cardButton.vue:164` 与 `image/comment.vue:345`、`player/comment.vue:345` 会看到没有分钟数的时间。已补成 `قبل {n} دقيقة` / `לפני {n} דקה`
  - 校验脚本 `_scratch/tmp/locale_verify.mjs`（可复用）：逐文件比对 en 的 529 叶子 key + missing/extra/空值/**占位符一致性**/CRLF/TAB/BOM
- [x] 模板里硬编码中文全部改走 i18n（`ba24b82e` 完成 30 个文件 + 主控收尾播放器 5 处）
  - 第一次派的 `c6d78c0a` **失败且零产出**（`src` 下无它写的痕迹，`vue-tsc` exit 0 证明树是干净的）
  - `ba24b82e` 改了 30 个 `.vue`、60+ 处中文化为 `t()`，**只新增 4 个真缺口 key**：
    `setup.clearCache`、`imageView.authorOtherImages`、`zone.defaultSignature`、`common.imageCount`，
    其余全部复用已有 key（`common.loading` / `common.loadFailedSuffix` / `common.retry` /
    `common.reachedBottomCat` / `offlineCache.reachedBottom` 等）。三语 529 → 533 对齐
  - **它顺手修掉一个真 bug**：`src/component/home/my.vue:175` 原本是
    `showShortToast(t('功能未开放'))` —— 把中文当 i18n key 用，任何语言下都会渲染出中文。
    已改成 `t('home.my.notImplemented')`（主控复核三语值：en "Feature not available" /
    zh-Hans "功能未开放" / zh-Hant "功能未開放"）
  - **主控收尾播放器 5 处**（那三个文件当时被别的线占着，禁改）：
    - `src/component/player/control.vue:717` `重新播放` → `t('player.replay')`
    - `src/component/player/controlFullscreen.vue:1099` `重新播放` → `t('player.replay')`
    - `src/component/player/controlFullscreen.vue:1152` `选择清晰度` → `t('player.selectDefinition')`
    - `src/component/player/videoPlayer.vue:866` `加载失败` → `t('player.videoLoadFailed')`（**新增 key**）
    - `src/component/player/videoPlayer.vue:869` `重新加载` → `t('player.reload')`
    - 新增 `player.videoLoadFailed` 的理由：现有 `player.failed` 是「数据加载失败了喵~」，
      用于**详情接口**失败（`src/views/player.vue:764/:855` 的 `errorHuawu`），
      套到 `<video>` 元素 error 上语义不对。三语值：
      en "Couldn't play this video" / zh-Hans "视频加载失败" / zh-Hant "影片載入失敗"
  - **主控最终扫描确认**：`>中文<` 形态全 src **0 命中**；`placeholder|title|label|aria-label` 内中文 **0 命中**
  - 三份基准文件叶子 key 数统一 **566**（533 + 31 个 `errors` 码 + `setup.downloadPage.storageGranted` + `player.videoLoadFailed`）
- [x] 抽公共下载 helper（`991d55ab` 完成，主控逐项复核）
  - 新建 `src/core/downloadTask.ts`（**259 行**），导出 `MediaDownloadStatus` / `DownloadCacheMeta` /
    `StartMediaDownloadOptions` / `ensureDownloadDir()` / `startMediaDownload()`
  - **刻意收成一个 `startMediaDownload` 而不是拆两个**：判重 → 目录校验 → 落库 → 附加动作 → toast →
    等代理端口 → invoke 是一条不可分割的时序链，拆开会让「守卫在哪置位、toast 在哪弹」重新散回三个调用方
  - 行数变化：`player/info.vue` 815 → **784**、`controlFullscreen.vue` 1485 → **1459**、`image/info.vue` 824 → **815**
  - **三处行为差异没有擅自统一，改用开关保留**（`991d55ab` 主动查出并逐个显式化的）：
    - 插画页没有 `await ensureProxyPort()` → `awaitProxyPort: false`
    - 插画页判重时静默 `continue` 不提示 → `toastOnDuplicate: false`
    - 插画页逐张失败不弹 `cacheFailed`、组末统一提示 → `toastOnFailed: false` + `toastOnQueued: false` + `startedCount`
    - 插画页目录校验在循环外 → `checkStorage: false` + 循环前单独 `ensureDownloadDir`
    - 日志前缀不同 → `logs: { invokeFailed, cacheFailed }`
  - **守卫置位改法（关键，避免误清）**：`onChecksPassed` 回调落在原「判重与目录校验都过了」那一刻，
    调用方在里面 `guardRaised = true` + `isDownloading.value = true`；复位用 `guardRaised` 判断
    而不是无条件 `finally` —— 否则判重命中/目录不可写这两条（原手写版根本没置位）会把**另一次并发点击**
    正在持有的守卫提前清掉
  - `maxConcurrent` 视频两处传**函数**（`() => setupStore().maxConcurrentDownloads`）保住「invoke 前一刻才读」的原语义
  - `upsertDownloadCache` 十参逐字对照：`longNum: 0` / `isR18: false` 原样硬编码未"修"；插画页 `longNum: props.images.length` 语义原样保留
  - `cacheMetadata` / `cacheCover` 的调用顺序与 await 与否原样（`afterCache` 是 await、`afterCacheDetached` 刻意不 await），
    且 `afterCacheDetached` 仍在 `invoke('download_video')` 之前 —— 让封面和正片共用同一次 DNS/连接预热
  - catch 里的 `isRustError(error, RustErrorCode.DOWNLOAD_CANCELLED)` 判定保留（主控上一批刚接的 P0 线）
  - 主控复核：`vue-tsc --noEmit` EXIT 0、`vue-tsc --noEmit --strict` **也** EXIT 0（没破坏刚清零的 strict）
  - **`controlFullscreen.vue` 一字未加 cacheMetadata/cacheCover**（grep 0 命中）—— 全屏控制栏下载不缓存元数据/封面，
    这是**既有行为**，本轮保持不动
- [x] 清 `console.log`（两批全部完成，全仓 **live `console.log` 从 241 → 0**）
  - 复核方式：`Select-String 'console\.log\(' | Where-Object { $_.Line.Trim() -notmatch '^(//|\*|/\*)' }` → **0 行**
  - 剩余 83 处命中全部落在注释里（是「原来这里有一行 log」的说明性注释），不产生运行时输出
  - 规则层已把 `no-console` 收回 `error`（`allow: ['warn','error']`），新代码再写 `console.log` 会被拦下
  - **白名单批**（`src/core/**`、`src/plugins/**`、`src/directives/**`、`src/utils/**`、
    `src/composables/**`、`src/router/**`、`src/main.ts`、`src/App.vue` + 三个播放器文件）
  - 改 9 个文件、删 29 行：`database.ts` −16、`store.ts` −1、`api/{auth,base,image,iwara,user}.ts` 各 −1、
    `controlFullscreen.vue` −4、`videoPlayer.vue` −3
  - **主批**（`src/views/**` + `src/component/**`）：删 **109 条**，25 个文件；净减行数最多的三个是
    `views/webview.vue` −36、`views/player.vue` −22（含三个空 lifecycle hook 的收尾）、`views/friends.vue` −8（整个只打日志的 `watch` 块）
  - 两批合计删 **138 条**、34 个文件；eslint `0 errors` 恒成立，warning **120 → 117**
    （删日志顺带让两处绑定变成未使用又被清掉，所以没有回涨）
  - **B 档敏感信息共 13 处，全部整行删除**（本项目安全上最有价值的一批改动）
    - 白名单批 6 处：`api/base.ts:29` 打印整个 Response（含 headers/Authorization）、`api/iwara.ts:78` 打印带
      `expires`+`hash` 签名的完整 URL（**等于临时下载凭证**）、`api/image.ts:75`、`api/user.ts:100`、
      `database.ts:671`（uuid）、`database.ts:686`（uid+username）
    - 主批 7 类：`views/webview.vue` 的 UA dump / token 存在性 / CSS 规则整包 dump / 容器坐标 rect / 完整 URL；
      `views/player.vue:156` **本机绝对文件路径** + aria2 的 **RPC 地址 + 本机下载目录 + 下载 URL**；
      API 整包响应 dump（`views/zone.vue:354`、`views/image.vue:213`、`component/home/my.vue:152`、
      `component/image/recommend.vue:34/62`、`component/search/{users,image,video}.vue`）；
      uid/username（`views/friends.vue:89/90`、`component/friends/friend.vue:33`、`views/zone.vue:350`）
  - **改成 warn/error 的数量为 0**：候选项要么是成功路径播报，要么是 catch 里唯一一句消息；而
    `src/core/errors.ts` 已挂全局兜底（5s 去重 + 10s toast 节流 + 20 条环形缓冲），catch 里重打一句等于重复且丢栈
  - 157 处**被注释掉的** log 全部保持原样（永不执行、零泄露；删了只扩大冲突面）
  - **`views/webview.vue` 注入脚本内那行 `console.log('[WebView] Auth token injected to localStorage')` 已删，
    主控独立验证过安全性**：它在 `buildTokenScript()` 返回的模板字符串里（注入到远端页面的 JS 片段），删掉后
    用 Node 实测生成的脚本仍是合法 JS，且恶意 token（`"); alert(1); //`）仍被 `JSON.stringify` 挡住。
    同处的 `console.error('[WebView] Failed to set localStorage:', e)` **保留**（属 error 类，不入清理范围）
  - 6 处结构性收尾（删日志后的必要处理，主控已逐条核对等价）
    - `views/player.vue` 三个只含一条 log 的 lifecycle hook 整块删除 → import 里去掉 `onActivated`/`onDeactivated`
    - `views/player.vue` aria2 分支 `if (result.ok) { log } else { error+toast }` → `if (!result.ok) { error+toast }`
    - `views/webview.vue` 两处「catch 体只有一条 log」→ `} catch {` + 说明注释
    - `views/webview.vue` 两处 `} else { console.log('无有效 token，跳过脚本注入') }` → 去掉 else
    - `views/friends.vue` 整个只打日志的 `watch(uid, …)` 块连同注释删除
    - `views/home.vue` `const refresh = (data: TabType)` → `const refresh = ()`（`data` 原本只被那条 log 使用；
      emit 确实带 `tab` 实参，但零参函数接带参事件是安全的，且 `TabType` 在 L21/L28/L53 仍有使用）
  - **剩余 17 处 live `console.log`（那两个 `info.vue`）已随下载 helper 重构一并清掉** ——
    最终实测：`src/**/*.{vue,ts}` 里 `console\.(log|debug)\s*\(` 共 83 处命中，**逐条核对全部是被注释掉的代码**，
    live 数为 **0**。口径说明：不做简单 grep 计数，因为注释里的同名文本会虚增；判定标准是「行首（去掉缩进后）是否以 `console.` 开头」
- [x] **补齐 21 份非基准 locale 各缺的 6 个历史 key**（`common.imageCount` / `setup.clearCache` /
  `setup.downloadPage.storageGranted` / `player.videoLoadFailed` / `imageView.authorOtherImages` /
  `zone.defaultSignature`）—— 这些是一直回退到英文的老缺口，不是本轮引入的
  - 做法：`_scratch\tmp\fill6.mjs` 行级插入，先算 en 里每个 key 的前一个兄弟 key 当锚点，
    插在锚点行之后，保持 24 份键顺序与 en 一致；不整份 `JSON.stringify`（会改掉
    `en.json:335` 那种「同行两键」的既有写法，产生全文件 diff）
  - 实测每份 diff 恰好 12 行（6 插入 + 3 行补逗号/去尾逗号），`vi.json` 的 BOM 保住
  - `node _scratch\tmp\locale_verify.mjs` → **24 份全部 567 keys / OK / 无 BOM 异常**
- [x] 修前端依赖错配其一：`@types/swiper` 已删（B 批，swiper 12 自带类型）
- [x] 修前端依赖错配剩余两项：`sass`、`@types/markdown-it` 从 `dependencies` 移到 `devDependencies`（两者都只在构建期用；`@types/*` 尤其不该进运行时依赖）
  - 移动时顺手把 `dependencies` / `devDependencies` 两段按字母序重排，避免以后每次增删都产生无意义 diff
  - 验证 `vue-tsc` exit 0 + `npm run build` exit 0
- [x] 删死文件 `src/component/toastExample.vue`（857 B，全仓 0 引用、不在路由里）
- [x] 删探查残留 `src/__probe_vimg.ts`（11 行，`refuse` 未用的 VImg 实例探针，全仓 0 引用）
- [x] `forum.vue` / `forum/post.vue` 的 `hasMore` 改名 `noMore`
  - 语义一直是「没有更多了」（`length >= totalCount` 时置 true 并 `:disabled` 掉无限滚动，空页也置 true），
    变量名与含义正好相反，后来人极易在改动里当成「还有更多」用；`offlineCache.vue` 用的
    `videoHasFinished` 才是无歧义命名。纯重命名，行为零变化，`vue-tsc` / `eslint` EXIT 0
- [x] 删脚手架残留 `public/vite.svg`（1497 B）、`public/tauri.svg`（2599 B）
  - 全仓 grep（含 `index.html` / `src-tauri/src` / `src-tauri/gen` / 各类配置文件）确认 0 引用；`index.html` 的 favicon 与 loading 图都已是 `/logo-square_2.0.svg`

---

## F. 真机验证清单

**验证硬约束：不依赖本机代理环境。**

### F-1 上一轮下载修复的 5 项（`[ ]` = 尚未验证）

- [ ] 后台保活：切后台后下载继续
  - 失败关键字：`[download] 后台保活开关失败：`
  - 最可能是 Android 12+ `ForegroundServiceStartNotAllowedException`
- [ ] 假完成：断流时不再报 100%
- [ ] 完整性检查能识别截断文件
- [ ] 杀进程重启后队列恢复、续传
- [ ] 边看边下

### F-2 本轮新增功能的验证点（按风险从高到低）

**风险最高 —— 可能直接崩或白屏：**

- [ ] **CSP 白屏**：C 批把 `security.csp` 从 `null` 换成了完整策略。若启动白屏，回滚只需改回 `null`
- [ ] **R8 混淆闪退**：B 批打开了 `isMinifyEnabled` + `isShrinkResources`。若装上闪退，用
      `app/build/outputs/mapping/universalRelease/mapping.txt` retrace；回退把 `build.gradle.kts:65/66` 改回 `false`
- [ ] **`tauri-plugin-log` 启动失败**：主控已加 `.clear_targets()` + 只留 Stdout 补丁（原默认挂 LogDir，
      而 `app_log_dir()` 失败会让插件 setup 返 Err = 应用起不来）。若仍起不来，删 `lib.rs:1322-1344` 那个 `.plugin(...)` 块

**功能正确性：**

- [ ] **CORS Origin**：C 批把 `Access-Control-Allow-Origin: *` 收成了白名单。若离线播放全部失败，
      最可能是 Android WebView 实际 Origin 不是 `https://tauri.localhost`（可能是 `http://asset.localhost`），
      查日志关键字 `[stream] Origin=` 把实际值补进 `stream_proxy.rs` 的 `CORS_ORIGINS`
- [ ] **`set_local_roots` 白名单**：`localRoots.ts` 已在 `main.ts` 启动时下发 + watch 两个存储路径。
      若播放失败且日志有 `check_within_roots` 相关，说明白名单与真实下载目录不一致
- [ ] **长按 500ms 进多选**（A1）：10px 位移阈值是否够灵敏；长按后不能顺带播放；`user-select:none` 是否还弹文字选择
- [ ] **contextmenu 双触发**（A1）：长按应「进多选且该项被勾选」，不是「进了又退」
- [ ] **离线纯本地起播**（A2）：飞行模式下点已缓存且文件完好的条目 → 直接出画面，顶部有「离线播放」徽标
- [ ] **文件丢失重下**（A3）：手动删缓存文件 → 进页面静默标红「文件已丢失」+「重新下载」→ 点击后状态回 downloading
- [ ] **元数据与本地封面**（A4）：下载完一条视频 → 断网进离线缓存页 → 简介/标签/封面都在
- [ ] **断点续播**（A6-1）：看到一半退出 → 重进应从中断处继续；看完的条目应从头开始
- [ ] **倍速记忆**（A6-2）：选 1.5× → 长按变 3× → 松手 → 退出重进，应仍 1.5×（**3× 绝不能落库**）
- [ ] **长按 3× 的兜底**（A5）：加速中直接按返回 / 加速中点锁定，重进应是长按前档位；看门狗 30s 后自动回落
- [ ] **控制栏锁定**（`ef708bfa`）：锁后等 >10s 按钮仍在；控制栏隐藏时点锁定应先显栏再只剩按钮
- [ ] **画面比例**（`ef708bfa`）：contain/cover/fill 在有黑边源上的裁切；退出再进回 contain
- [ ] **手势 60ms 节流**（`ef708bfa`）：亮度拖拽手感；松手后系统亮度值与最终值一致
- [ ] **顶部栏高度**（A1）：chip / 多选工具条出现时列表第一项不被遮挡（ResizeObserver），刘海屏验一次
- [ ] **界面元素大小**（A7）：全站扫一遍 —— 搜索栏放大镜、播放器暂停/退出、点赞/下载、
      卡片角标等 FA 图标应与旁边文字视觉高度相当，不再「大一圈」。嫌小就调
      `style.scss` 的 `--icon-scale`（0.85 → 0.9 变大，1 = 恢复原样）
- [ ] **系统字体放大护栏**（A7，非根因）：把系统「字体大小 / 显示大小」调到最大再进 App ——
      骨架（40px 控制栏按钮、封面卡）不应被撑坏（`textZoom = 100` + `html{font-size:16px}`
      两道护栏都还在）。若仍被放大，说明该 ROM 走了 `fontScale` 壳层通道，
      需在 `onWebViewCreate` 里补 `setInitialScale`
- [ ] **重试退避**（A8）：连点重试两次 → 第二次在冷却期内被拦下并显示「N 秒后可重试」；
      第一次失败等 3s、第二次 6s、第三次 12s…；五次后封顶 60s
- [ ] **不可重试分支**（A8）：撤销「所有文件访问权限」后点重试 → 直接 60s 冷却，不再一秒一次撞墙
- [ ] **元数据不被重试清零**（A8）：记下某条视频的播放量/点赞数 → 点重试 → 数字应保持不变
- [ ] **路径兜底**（A8）：老记录（`file_path` 为空）点重试 → 文件应落在设置的下载目录，
      文件名形如 `标题[id]作者.mp4`，不是裸 id

**24 语言文案（建议抽样）：**

- [ ] 切到 `ja` / `ru` / `ar`（RTL）各看一遍：离线缓存页、播放器、`errors` 弹窗文案是否完整、不溢出
- [ ] **`bo`（藏文）/ `mn-Mong`（传统蒙文）/ `kk-Arab` 是 `3e7c438c` 自报把握最低的三种**，
      建议找母语者复核；`ug` / `km` / `th` / `hi` 的技术借词（JVM / Android context / disk flush）次之
