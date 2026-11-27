package com.nightread.pixiv.ui

import androidx.compose.foundation.background
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.FormatListNumbered
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Calendar
import java.util.Locale
import androidx.navigation.NavHostController
import coil.compose.AsyncImage
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest
import com.nightread.pixiv.core.Container
import com.nightread.pixiv.core.Logx
import com.nightread.pixiv.net.Novel
import com.nightread.pixiv.novel.ContentBlock
import com.nightread.pixiv.novel.NovelText
import com.nightread.pixiv.novel.NovelTextParser
import com.nightread.pixiv.novel.TextRun
import com.nightread.pixiv.data.toNovel
import com.nightread.pixiv.ui.theme.ReaderTheme
import com.nightread.pixiv.ui.theme.paletteOf
import com.nightread.pixiv.ui.theme.readerThemeOf
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(
    nav: NavHostController,
    novelId: Long,
    seriesId: Long,
    startIndex: Int,
) {
    val context = LocalContext.current
    val scope = remember {
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
    }
    DisposableEffect(Unit) {
        onDispose { scope.cancel() }
    }
    var chapters by remember { mutableStateOf<List<Novel>>(emptyList()) }
    var cachedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var index by remember { mutableIntStateOf(startIndex) }
    var bookId by remember { mutableLongStateOf(novelId) }
    var bookSeries by remember { mutableLongStateOf(seriesId) }
    var locked by remember { mutableStateOf(false) }
    val uiScope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    var pendingEnd by remember { mutableStateOf(false) }
    var current by remember { mutableStateOf<Novel?>(null) }
    var content by remember { mutableStateOf<NovelText?>(null) }
    var blocks by remember { mutableStateOf<List<ContentBlock>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var nextChapterLoading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var chrome by remember { mutableStateOf(true) }
    var showSettings by remember { mutableStateOf(false) }
    var showChapters by remember { mutableStateOf(false) }
    var zoomUrl by remember { mutableStateOf<String?>(null) }
    var online by remember { mutableStateOf(isOnline(context)) }
    var source by remember { mutableStateOf<com.nightread.pixiv.data.TextSource?>(null) }
    var reloadSeq by remember { mutableIntStateOf(0) }
    var forceRefresh by remember { mutableStateOf(false) }
    var sourceAt by remember { mutableLongStateOf(0L) }
    val chapterListState = rememberLazyListState()
    var fontSize by remember { mutableFloatStateOf(Container.settings.fontSize) }
    var lineHeight by remember { mutableFloatStateOf(Container.settings.lineHeight) }
    var serif by remember { mutableStateOf(Container.settings.serifFont) }
    var themeIndex by remember { mutableIntStateOf(Container.settings.readerTheme) }
    // 面板里的这三项原来是直接读写 SharedPreferences（不是 snapshot state），
    // 点一下只落盘不重组，开关看起来是死的，滑块也不跟手。
    var smooth by remember { mutableStateOf(Container.settings.smoothTurn) }
    var volumeTurn by remember { mutableStateOf(Container.settings.volumeTurn) }
    var stepRatio by remember { mutableFloatStateOf(Container.settings.pageStepRatio) }
    val listState = rememberLazyListState()
    var positionReady by remember { mutableStateOf(false) }
    var restoreJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val palette = paletteOf(readerThemeOf(themeIndex))
    // 章节的真实序号：chapters 有时只是"已缓存的几章"或"书架子集"，
    // 直接拿列表下标写进 history 会把第 7 章记成第 2 章。
    var absoluteIndexes by remember { mutableStateOf<Map<Long, Int>>(emptyMap()) }
    val cacheRevision by Container.cacheStatus.revision.collectAsState()

    suspend fun absoluteMapFor(list: List<Novel>, listIsAbsolute: Boolean): Map<Long, Int> {
        if (listIsAbsolute) return list.mapIndexed { i, novel -> novel.id to i }.toMap()
        // 两次 SQLite 查询（下载记录 + 最近 200 条历史）不能留在 Main.immediate 上。
        val known = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val map = HashMap<Long, Int>()
            Container.cacheStatus.allCached().forEach { map[it.novelId] = it.chapterIndex }
            Container.downloads.done().forEach { map.putIfAbsent(it.novelId, it.chapterIndex) }
            Container.history.recent(200).forEach { map.putIfAbsent(it.novelId, it.chapterIndex) }
            map
        }
        return list.mapIndexed { i, novel -> novel.id to (known[novel.id] ?: i) }.toMap()
    }

    LaunchedEffect(bookId, bookSeries) {
        loading = true
        error = ""
        val local = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            offlineChapters(bookSeries, bookId)
        }
        if (local.isNotEmpty()) {
            val target = local.indexOfFirst { it.novel.id == bookId }
            if (target >= 0) {
                chapters = local.map { it.novel }
                absoluteIndexes = local.associate { it.novel.id to it.chapterIndex }
                index = target
                current = chapters[target]
                loading = false
                if (isOnline(context)) {
                    delay(1200)
                    runCatching {
                        if (bookSeries > 0L) {
                            Container.repository.seriesAll(bookSeries).novels
                        } else {
                            listOf(Container.repository.detail(bookId).novel)
                        }
                    }.onSuccess { fresh ->
                        if (fresh.isNotEmpty()) {
                            val keepId = current?.id
                            val keep = fresh.indexOfFirst { it.id == keepId }
                            if (keep >= 0) {
                                chapters = fresh
                                absoluteIndexes = absoluteMapFor(fresh, true)
                                index = keep
                                current = fresh[keep]
                            }
                        }
                    }
                }
                return@LaunchedEffect
            }
            if (!isOnline(context)) {
                val readableCurrent = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    Container.readable(bookId)
                }
                if (!readableCurrent) {
                    error = "当前离线，且该章未缓存"
                    loading = false
                    return@LaunchedEffect
                }
            }
        }

        val recovered = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (!Container.readable(bookId)) {
                emptyList()
            } else {
                val recent = Container.history.recent(200)
                val entry = recent.firstOrNull { it.novelId == bookId }
                if (entry == null) {
                    emptyList()
                } else {
                    val readableIds = Container.readableIds()
                    val siblings = if (bookSeries > 0L) {
                        recent.filter { it.seriesId == bookSeries && it.novelId in readableIds }
                            .sortedBy { it.chapterIndex }
                    } else {
                        emptyList()
                    }
                    if (siblings.isNotEmpty()) siblings.map { it.toNovel() } else listOf(entry.toNovel())
                }
            }
        }
        if (recovered.isNotEmpty()) {
            chapters = recovered
            absoluteIndexes = absoluteMapFor(recovered, false)
            val at = recovered.indexOfFirst { it.id == bookId }.takeIf { it >= 0 }
                ?: startIndex.coerceIn(0, recovered.size - 1)
            index = at
            current = recovered[at]
            loading = false
            return@LaunchedEffect
        }

        val result = runCatching {
            if (bookSeries > 0L) {
                Container.repository.seriesAll(bookSeries).novels
            } else {
                listOf(Container.repository.detail(bookId).novel)
            }
        }
        result.onSuccess { list ->
            chapters = list
            absoluteIndexes = absoluteMapFor(list, true)
            if (list.isNotEmpty()) {
                val target = list.indexOfFirst { it.id == bookId }
                index = if (target >= 0) target else startIndex.coerceIn(0, list.size - 1)
                current = list[index]
            } else {
                error = "没有可读章节"
            }
        }.onFailure {
            val entry = Container.history.recent().firstOrNull { it.novelId == bookId }
            if (entry != null) {
                val fallback = entry.toNovel()
                chapters = listOf(fallback)
                absoluteIndexes = mapOf(fallback.id to entry.chapterIndex)
                current = fallback
            } else {
                error = friendlyMessage(it)
            }
        }
        loading = false
    }

    LaunchedEffect(current?.id, reloadSeq) {
        val chapter = current ?: return@LaunchedEffect
        val refresh = forceRefresh
        forceRefresh = false
        positionReady = false
        loading = true
        error = ""
        val onlineNow = isOnline(context)
        val cachedLocally = if (!onlineNow) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                Container.readable(chapter.id)
            }
        } else {
            false
        }
        if (!onlineNow && !cachedLocally) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                Container.download.markMissing(chapter.id, verifyReadable = false)
            }
            error = "当前离线，且该章未缓存"
            loading = false
            return@LaunchedEffect
        }
        Logx.i(
            "Reader",
            "载入 ${chapter.id}「${chapter.title}」 缓存文件=${Container.cache.exists(chapter.id)} 在线=$online",
        )
        // 这一段原来是直接在 Main.immediate 上跑的阻塞 IO：读整章正文（几百 KB）、
        // 读 SAF 里的 text.json、查三次 SQLite，进章会明显卡顿。
        val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val loaded = if (!refresh && Container.safArchive.ready()) {
                    Container.safArchive.readText(chapter.id)?.let { com.nightread.pixiv.data.LoadedText(it, true, false) }
                } else {
                    null
                } ?: Container.repository.loadText(chapter.id, refresh)
                loaded
            }
        }
        result.onSuccess { loaded ->
            val absolute = absoluteIndexes[chapter.id] ?: index
            source = loaded.source
            sourceAt = if (loaded.local) loaded.text.fetchedAt.takeIf { it > 0L } ?: 0L else System.currentTimeMillis()
            val cacheNovel = if (chapter.seriesId <= 0L && bookSeries > 0L) {
                chapter.copy(seriesId = bookSeries)
            } else {
                chapter
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                if (!loaded.local) {
                    if (Container.settings.shelfOnRead) {
                        Container.downloadToShelf(listOf(cacheNovel to absolute))
                    } else {
                        Container.download.enqueue(listOf(cacheNovel to absolute))
                    }
                }
                Container.meta.save(cacheNovel)
                Container.cacheStatus.setCached(cacheNovel, absolute)
            }
            content = loaded.text
            val it = loaded.text
            val parsed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                NovelTextParser.parse(it)
            }
            blocks = if (parsed.isEmpty() && it.text.isNotBlank()) {
                Logx.w("Reader", "正文解析为空，改用原始文本兜底（${it.text.length} 字）")
                listOf(ContentBlock.Text(listOf(TextRun.Plain(it.text.replace("\n", "\n\n")))))
            } else {
                parsed
            }
            val saved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val recent = Container.history.recent()
                recent.firstOrNull { it.novelId == chapter.id }
                    ?: recent.firstOrNull { it.seriesId == bookSeries && it.chapterIndex == absolute }
            }
            val ratio = (saved?.progress ?: 0f).coerceIn(0f, 1f)
            // 换章时必须先掐掉上一章的恢复协程：它跑在屏幕级 scope 上，
            // 不取消就会把新章滚到旧比例，还会提前把 positionReady 置 true，
            // 于是 persist() 把 ratio≈0 写回去，反而把已保存的进度冲掉。
            restoreJob?.cancel()
            restoreJob = scope.launch {
                var attempt = 0
                while (attempt < 60 && listState.layoutInfo.totalItemsCount <= 0) {
                    delay(50)
                    attempt++
                }
                var lastTotal = -1
                var stable = 0
                var rounds = 0
                while (rounds < 8) {
                    val total = listState.layoutInfo.totalItemsCount
                    if (total > 0) {
                        if (lastTotal > 0 && kotlin.math.abs(total - lastTotal) < 2) stable++ else stable = 0
                        if (stable >= 2) break
                        val target = (ratio * total).toInt().coerceIn(0, total - 1)
                        listState.scrollToItem(target, 0)
                        lastTotal = total
                    }
                    rounds++
                    delay(120)
                }
                if (!isActive) return@launch
                if (pendingEnd) {
                    pendingEnd = false
                    listState.scrollToItem((listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0))
                }
                positionReady = true
            }
        }.onFailure {
            val broken = !refresh && kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                Container.cacheStatus.hasCached(chapter.id)
            }
            if (broken) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    Container.download.markMissing(chapter.id, verifyReadable = false)
                }
            }
            error = when {
                broken -> "本地缓存为空或已损坏，联网后重新缓存该章即可"
                !isOnline(context) && !Container.readable(chapter.id) -> "当前离线，且该章未缓存"
                else -> friendlyMessage(it)
            }
            Logx.w("Reader", "载入失败 ${chapter.id}：$error")
        }
        loading = false
        if (isOnline(context)) {
            listOf(index - 1, index + 1).forEach { neighbor ->
                chapters.getOrNull(neighbor)?.let { next ->
                    scope.launch {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            if (!Container.readable(next.id)) runCatching { Container.repository.loadText(next.id) }
                        }
                    }
                }
            }
        }
    }

    fun readerRatio(): Float {
        val info = listState.layoutInfo
        val total = info.totalItemsCount
        if (total <= 0) return 0f
        val first = info.visibleItemsInfo.firstOrNull() ?: return 0f
        val fraction = if (first.size > 0) first.offset.toFloat() / first.size else 0f
        return ((first.index + fraction) / total).coerceIn(0f, 1f)
    }

    suspend fun seekToRatio(value: Float) {
        val total = listState.layoutInfo.totalItemsCount
        if (total <= 0) return
        val target = (value.coerceIn(0f, 1f) * total).toInt().coerceIn(0, total - 1)
        listState.scrollToItem(target, 0)
    }

    LaunchedEffect(chapters, cacheRevision, bookSeries) {
        val ids = chapters.map { it.id }.toSet()
        if (ids.isEmpty()) {
            cachedIds = emptySet()
            return@LaunchedEffect
        }
        cachedIds = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val cached = if (bookSeries > 0L) Container.cacheStatus.cachedForSeries(bookSeries)
            else Container.cacheStatus.cachedForChapters(ids)
            cached.intersect(ids)
        }
    }

    fun persist() {
        val chapter = current ?: return
        if (!positionReady) return
        // chapters 可能只是"已缓存的几章"这种子集：直接存下标会把第 7 章写成第 2 章
        // （total 也只有子集长度），下次从书架点进去就跳到错的地方。
        val absolute = absoluteIndexes[chapter.id] ?: index
        val total = maxOf(chapters.size, (absoluteIndexes.values.maxOrNull() ?: -1) + 1)
        Container.history.save(chapter, absolute, total, readerRatio())
    }

    LaunchedEffect(listState, blocks.size) {
        if (blocks.isEmpty()) return@LaunchedEffect
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .collect {
                if (positionReady) {
                    delay(1200)
                    persist()
                }
            }
    }

    DisposableEffect(current?.id) {
        onDispose {
            Container.settings.fontSize = fontSize
            Container.settings.lineHeight = lineHeight
            Container.settings.serifFont = serif
            Container.settings.readerTheme = themeIndex
            Container.settings.smoothTurn = smooth
            Container.settings.volumeTurn = volumeTurn
            Container.settings.pageStepRatio = stepRatio
            persist()
        }
    }

    fun goToChapter(newIndex: Int, toEnd: Boolean = false) {
        if (newIndex !in chapters.indices) return
        persist()
        positionReady = false
        pendingEnd = toEnd
        index = newIndex
        current = chapters[newIndex]
    }

    fun showLockHint(message: String) {
        android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    fun workList(): List<Novel> {
        val entries = Container.shelf.all().ifEmpty { Container.history.recent() }
        val works = LinkedHashMap<String, Novel>()
        entries.sortedByDescending { it.updatedAt }.forEach { entry ->
            val key = if (entry.seriesId > 0L) "s${entry.seriesId}" else "n${entry.novelId}"
            val representative = if (entry.seriesId > 0L) {
                entries.filter { it.seriesId == entry.seriesId }.minByOrNull { it.chapterIndex }?.toNovel()
            } else {
                entry.toNovel()
            }
            if (representative != null && !works.containsKey(key)) works[key] = representative
        }
        return works.values.toList()
    }

    fun openNextBook() {
        val works = workList()
        val currentKey = if (bookSeries > 0L) "s$bookSeries" else "n$bookId"
        val position = works.indexOfFirst { novel ->
            if (bookSeries > 0L) novel.seriesId == bookSeries else novel.id == bookId
        }.takeIf { it >= 0 } ?: works.indexOfFirst { novel ->
            if (bookSeries > 0L) "s${novel.seriesId}" == currentKey else "n${novel.id}" == currentKey
        }
        val next = works.getOrNull(position + 1) ?: return
        persist()
        restoreJob?.cancel()
        chapters = emptyList()
        absoluteIndexes = emptyMap()
        content = null
        blocks = emptyList()
        bookSeries = next.seriesId
        bookId = next.id
        index = 0
        pendingEnd = false
        showLockHint("已跳到下一本：${next.title}")
    }

    fun openNextChapter() {
        val chapter = current ?: return
        val currentIndex = absoluteIndexes[chapter.id] ?: index
        val next = chapters.getOrNull(index + 1)
        if (next != null && (absoluteIndexes[next.id] ?: (currentIndex + 1)) == currentIndex + 1) {
            goToChapter(index + 1)
            return
        }
        val sid = chapter.seriesId.takeIf { it > 0L } ?: bookSeries
        if (sid <= 0L) {
            openNextBook()
            return
        }
        if (nextChapterLoading) return
        nextChapterLoading = true
        scope.launch {
            try {
                val full = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { Container.repository.seriesAll(sid).novels }.getOrNull()
                }
                if (full.isNullOrEmpty()) {
                    showLockHint(if (isOnline(context)) "下一章获取失败" else "下一章未缓存，联网后再试")
                    return@launch
                }
                val position = full.indexOfFirst { it.id == chapter.id }
                if (position < 0) {
                    showLockHint("未找到当前章节")
                    return@launch
                }
                if (position + 1 >= full.size) {
                    openNextBook()
                    return@launch
                }
                val map = absoluteMapFor(full, true)
                persist()
                chapters = full
                absoluteIndexes = map
                positionReady = false
                pendingEnd = false
                index = position + 1
                current = full[position + 1]
            } finally {
                nextChapterLoading = false
            }
        }
    }

    fun pageStep(): Int {
        val ratio = stepRatio
        val height = listState.layoutInfo.viewportSize.height.takeIf { it > 0 } ?: 640
        return (height * ratio).toInt().coerceAtLeast(120)
    }

    fun scrollPage(delta: Int) {
        if (smooth) {
            uiScope.launch { runCatching { listState.animateScrollBy(delta.toFloat()) } }
        } else {
            uiScope.launch { runCatching { listState.scrollBy(delta.toFloat()) } }
        }
    }

    fun turnPage(forward: Boolean) {
        if (loading || blocks.isEmpty()) return
        if (!volumeTurn) return
        if (forward) {
            if (listState.canScrollForward) {
                scrollPage(pageStep())
            } else {
                openNextChapter()
            }
        } else {
            if (listState.canScrollBackward) {
                scrollPage(-pageStep())
            } else if (index > 0) {
                goToChapter(index - 1, toEnd = true)
            }
        }
    }

    DisposableEffect(Unit) {
        val activity = context.findActivity()
        activity?.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            activity?.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() } }
    LaunchedEffect(showSettings, showChapters, zoomUrl) {
        if (!showSettings && !showChapters && zoomUrl == null) {
            runCatching { focusRequester.requestFocus() }
        }
    }
    fun exitReader() {
        com.nightread.pixiv.core.Logx.i(
            "Nav",
            "退出阅读 novel=$novelId 上一页=${nav.previousBackStackEntry?.destination?.route}",
        )
        if (!nav.popBackStack()) nav.navigate("shelf")
    }
    BackHandler(enabled = !locked) { exitReader() }
    BackHandler(enabled = locked) { showLockHint("已锁定：点锁图标解锁") }

    Box(
        Modifier
            .fillMaxSize()
            .background(palette.background)
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (event.key) {
                    Key.VolumeDown -> {
                        turnPage(true)
                        true
                    }

                    Key.VolumeUp -> {
                        turnPage(false)
                        true
                    }

                    else -> false
                }
            }
            .focusRequester(focusRequester)
            .focusable(),
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) { detectTapGestures(onTap = { chrome = !chrome }) },
            contentPadding = PaddingValues(horizontal = 22.dp),
        ) {
            item {
                Spacer(Modifier.height(88.dp))
                Text(
                    current?.title ?: "",
                    color = palette.text,
                    fontFamily = if (serif) FontFamily.Serif else FontFamily.Default,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    current?.authorName ?: "",
                    color = palette.secondary,
                    fontSize = 13.sp,
                )
                source?.let { tag ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        buildString {
                            append("来源：").append(tag.label)
                            if (sourceAt > 0L) {
                                append(" · ").append(timeText(sourceAt))
                            }
                        },
                        color = palette.secondary,
                        fontSize = 11.sp,
                    )
                }
                Spacer(Modifier.height(22.dp))
                if (!online) {
                    Text(
                        "离线模式 · 仅显示已缓存的章节与插图",
                        color = palette.secondary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(bottom = 12.dp),
                    )
                }
            }

            if (loading) {
                item { LoadingBox() }
            } else if (error.isNotEmpty()) {
                item {
                    ErrorBox(error) {
                        forceRefresh = true
                        reloadSeq++
                    }
                }
            } else if (blocks.isEmpty()) {
                item {
                    Text(
                        "本章没有解析到正文，可以重试或换一章。",
                        color = palette.secondary,
                        fontSize = 14.sp,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                    )
                }
            } else {
                itemsIndexed(blocks) { blockIndex, block ->
                    when (block) {
                        is ContentBlock.Heading -> {
                            Spacer(Modifier.height(18.dp))
                            Text(
                                block.text,
                                color = palette.text,
                                fontFamily = if (serif) FontFamily.Serif else FontFamily.Default,
                                fontSize = (fontSize + 3).sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.height(12.dp))
                        }

                        is ContentBlock.Text -> {
                            SelectionContainer {
                                Text(
                                    buildAnnotatedString {
                                        block.runs.forEach { run ->
                                            when (run) {
                                                is TextRun.Plain -> append(run.text)
                                                is TextRun.Ruby -> {
                                                    append(run.base)
                                                    withStyle(SpanStyle(fontSize = (fontSize * 0.62f).sp, color = palette.secondary)) {
                                                        append("（${run.ruby}）")
                                                    }
                                                }
                                            }
                                        }
                                    },
                                    color = palette.text,
                                    fontFamily = if (serif) FontFamily.Serif else FontFamily.Default,
                                    fontSize = fontSize.sp,
                                    lineHeight = (fontSize * lineHeight).sp,
                                    modifier = Modifier.fillMaxWidth().padding(bottom = (fontSize * 0.45f).dp),
                                )
                            }
                        }

                        is ContentBlock.Image -> {
                            val url = block.largeUrl ?: block.url
                            if (url != null) {
                                SubcomposeAsyncImage(
                                    model = ImageRequest.Builder(context).data(Container.imageModel(url, novelId = current?.id ?: bookId)).crossfade(true).build(),
                                    contentDescription = "插图",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 12.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .pointerInput(url) {
                                            detectTapGestures(
                                                onTap = { zoomUrl = url },
                                                onLongPress = {
                                                    if (Container.settings.longPressEnabled) zoomUrl = url
                                                },
                                            )
                                        },
                                    loading = {
                                        Box(
                                            Modifier.fillMaxWidth().height(160.dp),
                                            contentAlignment = Alignment.Center,
                                        ) { CircularProgressIndicator(strokeWidth = 2.dp) }
                                    },
                                    error = {
                                        Box(
                                            Modifier.fillMaxWidth().height(110.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                "插图未缓存或加载失败",
                                                color = palette.secondary,
                                                fontSize = 12.sp,
                                            )
                                        }
                                    },
                                )
                            } else {
                                Text(
                                    "（插图 ${block.id} 地址未获取到）",
                                    color = palette.secondary,
                                    fontSize = 12.sp,
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                                )
                            }
                        }

                        ContentBlock.Spacer -> Spacer(Modifier.height(14.dp))
                    }
                }
            }

            item {
                Spacer(Modifier.height(28.dp))
                if (chapters.size > 1) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = { goToChapter(index - 1) }, enabled = index > 0) {
                            Text("上一章", color = if (index > 0) palette.accent else palette.secondary)
                        }
                        TextButton(onClick = { showChapters = true }) {
                            Text("目录", color = palette.accent)
                        }
                        TextButton(onClick = { goToChapter(index + 1) }, enabled = index < chapters.size - 1) {
                            Text("下一章", color = if (index < chapters.size - 1) palette.accent else palette.secondary)
                        }
                    }
                }
                Spacer(Modifier.height(80.dp))
            }
        }

        if (chrome) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .background(palette.background.copy(alpha = 0.94f))
                    .padding(top = 8.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { exitReader() }) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回", tint = palette.text)
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        current?.title ?: "",
                        color = palette.text,
                        fontSize = 15.sp,
                        maxLines = 1,
                    )
                    if (chapters.size > 1) {
                        Text("${index + 1}/${chapters.size}", color = palette.secondary, fontSize = 12.sp)
                    }
                }
                if (chapters.size > 1) {
                    IconButton(onClick = { showChapters = true }) {
                        Icon(Icons.Outlined.FormatListNumbered, contentDescription = "目录", tint = palette.text)
                    }
                }
                IconButton(onClick = {
                    locked = true
                    chrome = false
                }) {
                    Icon(Icons.Outlined.LockOpen, contentDescription = "锁定阅读页", tint = palette.text)
                }
                IconButton(onClick = { showSettings = true }) {
                    Icon(Icons.Outlined.Tune, contentDescription = "阅读设置", tint = palette.text)
                }
            }
        }

        if (chrome) {
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .background(palette.background.copy(alpha = 0.94f))
                    .padding(horizontal = 20.dp, vertical = 10.dp),
            ) {
                val ratio = readerRatio()
                Text(
                    "${(ratio * 100).toInt()}% · ${current?.textLength ?: 0} 字",
                    color = palette.secondary,
                    fontSize = 12.sp,
                )
                Slider(
                    value = ratio.coerceIn(0f, 1f),
                    onValueChange = { value ->
                        scope.launch { seekToRatio(value) }
                    },
                )
            }
        }

        if (locked) {
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent().changes.forEach { it.consume() }
                            }
                        }
                    }
                    .clickable(indication = null, interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }) { },
            )
            IconButton(
                onClick = {
                    locked = false
                    chrome = true
                },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = 8.dp, end = 8.dp),
            ) {
                Icon(
                    Icons.Outlined.Lock,
                    contentDescription = "解锁",
                    tint = palette.text.copy(alpha = 0.38f),
                    modifier = Modifier.width(26.dp).height(26.dp),
                )
            }
        }

    }

    if (showSettings) {
        ModalBottomSheet(onDismissRequest = { showSettings = false }) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("阅读设置", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = { showSettings = false }) { Text("完成") }
                }
                Spacer(Modifier.height(8.dp))
                Text("字号 ${fontSize.toInt()}", style = MaterialTheme.typography.bodyMedium)
                Slider(
                    value = fontSize,
                    onValueChange = { fontSize = it },
                    valueRange = 13f..26f,
                )
                Text("行距 ${"%.1f".format(lineHeight)}", style = MaterialTheme.typography.bodyMedium)
                Slider(
                    value = lineHeight,
                    onValueChange = { lineHeight = it },
                    valueRange = 1.2f..2.4f,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("衬线字体", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Switch(checked = serif, onCheckedChange = { serif = it })
                }
                Text(
                    "翻页幅度 ${(stepRatio * 100).toInt()}%",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Slider(
                    value = stepRatio,
                    onValueChange = {
                        stepRatio = it
                        Container.settings.pageStepRatio = it
                    },
                    valueRange = 0.5f..1.0f,
                    steps = 4,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("平滑翻页动画", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Switch(
                        checked = smooth,
                        onCheckedChange = {
                            smooth = it
                            Container.settings.smoothTurn = it
                        },
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("音量键翻页", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Switch(
                        checked = volumeTurn,
                        onCheckedChange = {
                            volumeTurn = it
                            Container.settings.volumeTurn = it
                        },
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text("主题", style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    ReaderTheme.entries.forEachIndexed { i, item ->
                        val p = paletteOf(item)
                        Box(
                            Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(p.background)
                                .clickable { themeIndex = i }
                                .padding(6.dp),
                        ) {
                            Text(
                                item.label,
                                color = if (themeIndex == i) p.accent else p.secondary,
                                fontSize = 12.sp,
                                fontWeight = if (themeIndex == i) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }
                }
            }
        }
    }

    zoomUrl?.let { url ->
        ZoomImageDialog(url, novelId) { zoomUrl = null }
    }

    if (showChapters) {
        ModalBottomSheet(onDismissRequest = { showChapters = false }) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                Text("目录 · ${chapters.size} 章", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(8.dp))
                LaunchedEffect(showChapters) {
                    if (showChapters && chapters.isNotEmpty()) {
                        chapterListState.scrollToItem(index.coerceIn(0, chapters.size - 1))
                    }
                }
                LazyColumn(Modifier.fillMaxWidth().height(420.dp), state = chapterListState) {
                    itemsIndexed(chapters) { i, chapter ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showChapters = false
                                    goToChapter(i)
                                }
                                .background(if (i == index) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent)
                                .padding(horizontal = 10.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "${(absoluteIndexes[chapter.id] ?: i) + 1}",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.width(32.dp),
                            )
                            Column(Modifier.weight(1f)) {
                                Text(chapter.title, maxLines = 1)
                                Text(
                                    "${chapter.textLength} 字",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (chapter.id in cachedIds) {
                                Text("已缓存", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun ZoomImageDialog(url: String, novelId: Long, onDismiss: () -> Unit) {
    var scale by remember { mutableStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 5f)
                        offset = if (scale <= 1f) Offset.Zero else offset + pan
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { onDismiss() },
                        onDoubleTap = {
                            scale = 1f
                            offset = Offset.Zero
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "双指缩放 · 双击复位 · 单击关闭",
                color = Color.White.copy(alpha = 0.7f),
                fontSize = 12.sp,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 48.dp),
            )
            AsyncImage(
                model = Container.imageModel(url, novelId = novelId),
                contentDescription = "插图",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    },
            )
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.TopEnd).padding(12.dp),
            ) { Text("关闭", color = Color.White) }
        }
    }
}

private fun android.content.Context.findActivity(): android.app.Activity? {
    var current: android.content.Context? = this
    while (current is android.content.ContextWrapper) {
        if (current is android.app.Activity) return current
        current = current.baseContext
    }
    return null
}

private fun isOnline(context: android.content.Context): Boolean {
    val manager = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return true
    val network = manager.activeNetwork ?: return false
    val capabilities = manager.getNetworkCapabilities(network) ?: return false
    return capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
}

private fun offlineChapters(seriesId: Long, novelId: Long): List<com.nightread.pixiv.data.CachedChapter> =
    Container.download.cachedChapters(seriesId, novelId)


private fun timeText(stamp: Long): String {
    val now = Calendar.getInstance()
    val target = Calendar.getInstance().apply { timeInMillis = stamp }
    val clock = String.format(Locale.US, "%02d:%02d", target.get(Calendar.HOUR_OF_DAY), target.get(Calendar.MINUTE))
    val sameDay = now.get(Calendar.YEAR) == target.get(Calendar.YEAR) && now.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR)
    if (sameDay) return clock
    return String.format(Locale.US, "%02d-%02d %s", target.get(Calendar.MONTH) + 1, target.get(Calendar.DAY_OF_MONTH), clock)
}
