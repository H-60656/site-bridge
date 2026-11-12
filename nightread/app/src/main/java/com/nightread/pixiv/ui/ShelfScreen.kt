package com.nightread.pixiv.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Info
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavHostController
import com.nightread.pixiv.core.Container
import com.nightread.pixiv.data.HistoryEntry
import com.nightread.pixiv.data.toNovel
import com.nightread.pixiv.net.Novel
import android.content.Context
import androidx.compose.ui.platform.LocalContext
import coil.imageLoader
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext

private val shelfTabs = listOf("收藏", "最近阅读", "离线")

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
private val sortLabels = listOf("最近更新", "标题", "作者", "缓存最多")

private fun sortLabel(mode: Int): String = sortLabels.getOrElse(mode) { sortLabels.first() }

private fun groupUpdatedAt(item: ShelfItem): Long = when (item) {
    is ShelfItem.Single -> item.entry.updatedAt
    is ShelfItem.Series -> item.last.updatedAt
    is ShelfItem.Author -> item.last.updatedAt
}

private fun groupTitle(item: ShelfItem): String = when (item) {
    is ShelfItem.Single -> item.entry.title
    is ShelfItem.Series -> item.title
    is ShelfItem.Author -> item.name
}

private fun groupAuthor(item: ShelfItem): String = when (item) {
    is ShelfItem.Single -> item.entry.author
    is ShelfItem.Series -> item.author
    is ShelfItem.Author -> item.name
}

private fun groupCached(item: ShelfItem): Int = when (item) {
    is ShelfItem.Single -> if (Container.readable(item.entry.novelId)) 1 else 0
    is ShelfItem.Series -> item.cached
    is ShelfItem.Author -> item.cached
}

private fun sortGroups(groups: List<ShelfItem>, mode: Int): List<ShelfItem> = when (mode) {
    1 -> groups.sortedBy { groupTitle(it) }
    2 -> groups.sortedBy { groupAuthor(it) }
    3 -> groups.sortedByDescending { groupCached(it) }
    else -> groups.sortedByDescending { groupUpdatedAt(it) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShelfScreen(nav: NavHostController) {
    var shelfGroups by remember { mutableStateOf<List<ShelfItem>>(emptyList()) }
    var history by remember { mutableStateOf<List<HistoryEntry>>(emptyList()) }
    var downloads by remember { mutableStateOf(0) }
    var tabIndex by remember { mutableIntStateOf(0) }
    val historyListState = rememberLazyListState()

    var syncMsg by remember { mutableStateOf("") }

    var reloadSeq by remember { mutableIntStateOf(0) }
    var byAuthor by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var sortMode by remember { mutableIntStateOf(0) }
    var sortOpen by remember { mutableStateOf(false) }

    fun reload() {
        val authorMode = byAuthor
        val keyword = query.trim()
        val sort = sortMode
        reloadSeq++
        val seq = reloadSeq
        Container.appScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                coroutineScope {
                    val recentJob = async { Container.history.recent() }
                    val shelfJob = async { Container.shelf.all() }
                    val marksJob = async { Container.bookmarks.all() }
                    val doneJob = async { Container.downloads.done().size }
                    val recent = recentJob.await()
                    val seriesById = recent.associateBy { it.novelId }
                    val shelfEntries = shelfJob.await().map { entry ->
                        if (entry.seriesId > 0L) entry else seriesById[entry.novelId]?.takeIf { it.seriesId > 0L } ?: entry
                    }
                    val markEntries = marksJob.await()
                        .filter { mark -> shelfEntries.none { it.novelId == mark.novelId } }
                        .map { entry ->
                            if (entry.seriesId > 0L) entry else seriesById[entry.novelId]?.takeIf { it.seriesId > 0L } ?: entry
                        }
                    val merged = shelfEntries + markEntries
                    val filtered = if (keyword.isEmpty()) {
                        merged
                    } else {
                        merged.filter {
                            it.title.contains(keyword, true) ||
                                it.seriesTitle.contains(keyword, true) ||
                                it.author.contains(keyword, true)
                        }
                    }
                    val groups = if (authorMode) groupShelfByAuthor(filtered) else groupShelf(filtered)
                    val auditing = if (authorMode) {
                        merged.filter { it.authorId <= 0L }.distinctBy { it.novelId }.take(8)
                    } else {
                        emptyList()
                    }
                    Quad(recent, sortGroups(groups, sort), doneJob.await(), auditing)
                }
            }
            if (seq != reloadSeq) return@launch
            history = snapshot.first
            shelfGroups = snapshot.second
            downloads = snapshot.third
            withContext(Dispatchers.IO) {
                val permits = kotlinx.coroutines.sync.Semaphore(4)
                snapshot.second.map { item ->
                    launch {
                        permits.withPermit {
                            when (item) {
                                is ShelfItem.Single -> Container.coverModel(item.entry.cover, 360, item.entry.novelId)
                                is ShelfItem.Series -> Container.coverModel(
                                    item.cover,
                                    360,
                                    item.chapters.firstOrNull()?.novelId ?: 0L,
                                )
                                is ShelfItem.Author -> Container.coverModel(
                                    item.cover,
                                    360,
                                    item.last.novelId,
                                )
                            }
                        }
                    }
                }.joinAll()
            }
            val auditing = snapshot.fourth
            if (auditing.isNotEmpty()) {
                Container.appScope.launch {
                    var changed = 0
                    auditing.forEach { entry ->
                        val report = runCatching {
                            Container.authorAudit.audit(entry.novelId, 0L, entry.author)
                        }.getOrNull()
                        if (report?.applied == true) changed++
                    }
                    syncMsg = if (changed > 0) {
                        "已按详情接口核对 ${auditing.size} 本的作者信息，其中 $changed 本已更新"
                    } else {
                        "作者信息未能升级，仍按本地记录"
                    }
                    if (changed > 0) reload()
                }
            }
        }
    }

    var previousQuery by remember { mutableStateOf("") }
    LaunchedEffect(query) {
        if (query == previousQuery) return@LaunchedEffect
        previousQuery = query
        delay(300)
        reload()
    }

    fun quickSave(novel: Novel) {
        reload()
        NovelQuickActions.run(novel) { message ->
            syncMsg = "$message：${novel.title}"
            reload()
        }
    }

    fun syncBookmarks() {
        val userId = Container.settings.userId
        if (userId <= 0L) {
            syncMsg = "先登录 Pixiv 账号"
            return
        }
        Container.appScope.launch {
            val result = runCatching { Container.repository.fetchBookmarks(userId) }
            result.onSuccess { list ->
                Container.addToShelf(list)
                reload()
                syncMsg = "已同步 ${list.size} 本上游收藏"
            }.onFailure { syncMsg = "同步失败：${it.message ?: it.javaClass.simpleName}" }
        }
    }

    LaunchedEffect(Unit) { reload() }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) reload()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopAppBar(
            title = {
                Column {
                    Text("书架", style = MaterialTheme.typography.titleLarge)
                    Text(
                        if (Container.settings.loggedIn) "已登录：${Container.settings.userName.ifEmpty { "Pixiv 用户" }} · ${shelfSummary(shelfGroups)}"
                        else "未登录 · ${shelfSummary(shelfGroups)}，登录后可同步关注与收藏",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            actions = {
                if (!Container.settings.loggedIn) {
                    androidx.compose.material3.TextButton(
                        onClick = { nav.navigate("login") },
                        modifier = Modifier.padding(end = 8.dp),
                    ) {
                        Text("登录")
                    }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )

        TabRow(
            selectedTabIndex = tabIndex,
            containerColor = MaterialTheme.colorScheme.background,
        ) {
            shelfTabs.forEachIndexed { index, label ->
                Tab(selected = index == tabIndex, onClick = { tabIndex = index }, text = { Text(label) })
            }
        }

        if (tabIndex == 0) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                androidx.compose.material3.OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("搜索标题 / 作者") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                androidx.compose.material3.TextButton(onClick = { sortOpen = true }) {
                    Text(sortLabel(sortMode))
                }
                androidx.compose.material3.DropdownMenu(
                    expanded = sortOpen,
                    onDismissRequest = { sortOpen = false },
                ) {
                    sortLabels.forEachIndexed { index, label ->
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(label) },
                            onClick = {
                                sortMode = index
                                sortOpen = false
                                reload()
                            },
                        )
                    }
                }
            }
        }

        when (tabIndex) {
            0 -> ShelfColumn(
                nav = nav,
                groups = shelfGroups,
                syncMsg = syncMsg,
                onSync = { syncBookmarks() },
                onRemoveSingle = { id ->
                    Container.shelf.remove(id)
                    Container.bookmarks.remove(id)
                    reload()
                },
                onRemoveSeries = { item ->
                    item.chapters.forEach {
                        Container.shelf.remove(it.novelId)
                        Container.bookmarks.remove(it.novelId)
                    }
                    reload()
                },
                onRemoveAuthor = { item ->
                    item.entries.forEach {
                        Container.shelf.remove(it.novelId)
                        Container.bookmarks.remove(it.novelId)
                    }
                    reload()
                },
                onToggleAuthor = {
                    byAuthor = !byAuthor
                    reload()
                },
                byAuthorMode = byAuthor,
                query = query,
                onClearQuery = { query = "" },
                onQuickSave = { quickSave(it) },
            )

            1 -> LazyColumn(Modifier.fillMaxSize(), state = historyListState) {
                if (history.isEmpty()) {
                    item { EmptyState("还没有阅读记录。读过的作品会自动出现在这里，并保留上次的章节与进度。") }
                    item { Spacer(Modifier.height(16.dp)) }
                } else {
                    item { SectionHeader("最近阅读 · ${history.size} 本") }
                    items(history, key = { it.novelId }) { entry ->
                        NovelRow(
                            novel = entry.toNovel(),
                            onClick = {
                                nav.navigate("reader/${entry.novelId}?seriesId=${entry.seriesId}&index=${entry.chapterIndex}")
                            },
                            progress = entry.progress,
                            onLongClick = { quickSave(entry.toNovel()) },
                        )
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            }

            else -> Column(Modifier.fillMaxSize().padding(16.dp)) {
                Text("离线缓存", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                Text(
                    "已缓存 $downloads 章。离线页可以查看队列、重试失败章节、按单章或整个系列删除。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = { nav.navigate("downloads") }) { Text("打开离线与下载") }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "在作品详情页点下载图标即可缓存整本，正文与插图都会存到本机。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ShelfColumn(
    nav: NavHostController,
    groups: List<ShelfItem>,
    syncMsg: String,
    onSync: () -> Unit,
    onRemoveSingle: (Long) -> Unit,
    onRemoveSeries: (ShelfItem.Series) -> Unit,
    onRemoveAuthor: (ShelfItem.Author) -> Unit,
    onToggleAuthor: () -> Unit,
    byAuthorMode: Boolean,
    query: String,
    onClearQuery: () -> Unit,
    onQuickSave: (Novel) -> Unit,
) {
    val context = LocalContext.current
    val listState = rememberLazyListState()

    val prefetched = remember { mutableSetOf<String>() }
    LaunchedEffect(listState, groups) {
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.key as? String }
            .distinctUntilChanged()
            .collectLatest { lastKey ->
                delay(350)
                // 列表顶部还有 header / 提示等非条目，item 下标和 groups 下标不同，
                // 原来直接拿 item 下标去 drop(groups) 会偏移 1-2 条，最后几张封面永远预取不到。
                val lastIndex = groups.indexOfFirst { it.key == lastKey }
                if (lastIndex >= 0) prefetchAhead(context, groups, lastIndex, 4, prefetched)
            }
    }

    LazyColumn(Modifier.fillMaxSize(), state = listState) {
        if (groups.isEmpty()) {
            item {
                EmptyState(
                    if (query.isNotBlank()) {
                        "没有匹配「$query」的作品，换个关键词试试。"
                    } else {
                        "书架还是空的。在作品详情页点「加入书架」或收藏，这里会按加入时间排序。"
                    },
                    if (query.isNotBlank()) "清除搜索" else "去发现",
                ) { if (query.isNotBlank()) onClearQuery() else nav.navigate("discover") }
            }
            item { Spacer(Modifier.height(16.dp)) }
        } else {
            item(contentType = "header") {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    Text(
                        "收藏 · ${shelfSummary(groups)}",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    androidx.compose.material3.TextButton(onClick = onToggleAuthor) {
                        Text(if (byAuthorMode) "按系列" else "按作者")
                    }
                    if (Container.settings.loggedIn) {
                        androidx.compose.material3.TextButton(onClick = onSync) {
                            Text("同步 Pixiv 收藏")
                        }
                    }
                }
            }
            if (syncMsg.isNotEmpty()) {
                item(contentType = "msg") {
                    Text(
                        syncMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            }
            items(groups, key = { it.key }, contentType = { "shelf" }) { item ->
                when (item) {
                    is ShelfItem.Single -> NovelRow(
                        novel = item.entry.toNovel(),
                        onClick = { nav.navigate("detail/${item.entry.novelId}") },
                        onRemove = { onRemoveSingle(item.entry.novelId) },
                        onLongClick = { onQuickSave(item.entry.toNovel()) },
                    )

                    is ShelfItem.Series -> SeriesRow(
                        item = item,
                        onClick = {
                            nav.navigate("reader/${item.last.novelId}?seriesId=${item.seriesId}&index=${item.last.chapterIndex}")
                        },
                        onDetail = { nav.navigate("detail/${item.last.novelId}") },
                        onRemove = { onRemoveSeries(item) },
                        onLongClick = { onQuickSave(item.chapters.first().toNovel()) },
                    )

                    is ShelfItem.Author -> AuthorRow(
                        item = item,
                        onClick = {
                            if (item.last.seriesId > 0L) {
                                nav.navigate("reader/${item.last.novelId}?seriesId=${item.last.seriesId}&index=${item.last.chapterIndex}")
                            } else {
                                nav.navigate("reader/${item.last.novelId}?seriesId=0&index=0")
                            }
                        },
                        onDetail = { nav.navigate("detail/${item.last.novelId}") },
                        onRemove = { onRemoveAuthor(item) },
                        onLongClick = { onQuickSave(item.last.toNovel()) },
                    )
                }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

private fun prefetchAhead(
    context: Context,
    groups: List<ShelfItem>,
    lastVisible: Int,
    count: Int,
    prefetched: MutableSet<String>,
) {
    val start = (lastVisible - 1).coerceAtLeast(0)
    val models = groups.drop(start).take(count).mapNotNull { item ->
        val (cover, novelId) = when (item) {
            is ShelfItem.Single -> item.entry.cover to item.entry.novelId
            is ShelfItem.Series -> item.cover to (item.chapters.firstOrNull()?.novelId ?: 0L)
            is ShelfItem.Author -> item.cover to item.last.novelId
        }
        if (cover.isBlank()) null else cover to novelId
    }
    if (models.isEmpty()) return
    val loader = context.imageLoader
    models.forEach { (url, novelId) ->
        val data = com.nightread.pixiv.core.Container.coverModel(url, 360, novelId)
        val marker = data.toString()
        if (!prefetched.add(marker)) return@forEach
        if (prefetched.size > 400) prefetched.clear()
        loader.enqueue(
            ImageRequest.Builder(context)
                .data(data)
                .build(),
        )
    }
}

private sealed interface ShelfItem {
    val key: String

    data class Single(val entry: HistoryEntry) : ShelfItem {
        override val key: String = "n${entry.novelId}"
    }

    data class Author(
        val authorId: Long,
        val groupKey: String,
        val name: String,
        val cover: String,
        val books: Int,
        val cached: Int,
        val entries: List<HistoryEntry>,
        val last: HistoryEntry,
    ) : ShelfItem {
        override val key: String = "a$groupKey"
    }

    data class Series(
        val seriesId: Long,
        val title: String,
        val author: String,
        val cover: String,
        val chapters: List<HistoryEntry>,
        val cached: Int,
        val last: HistoryEntry,
    ) : ShelfItem {
        override val key: String = "s$seriesId"
    }
}

private fun groupShelf(entries: List<HistoryEntry>): List<ShelfItem> {
    val grouped = mutableListOf<Pair<Long, ShelfItem>>()
    entries.filter { it.seriesId > 0L }.groupBy { it.seriesId }.forEach { (seriesId, list) ->
        val ordered = list.sortedBy { it.chapterIndex }
        val first = ordered.first()
        grouped.add(
            list.maxOf { it.updatedAt } to ShelfItem.Series(
                seriesId = seriesId,
                title = first.seriesTitle.ifBlank { first.title },
                author = first.author,
                cover = first.cover,
                chapters = ordered,
                cached = ordered.count { Container.readable(it.novelId) },
                last = ordered.maxByOrNull { it.updatedAt } ?: first,
            ),
        )
    }
    entries.filter { it.seriesId <= 0L }.forEach { grouped.add(it.updatedAt to ShelfItem.Single(it)) }
    return grouped.sortedByDescending { it.first }.map { it.second }
}

private fun groupShelfByAuthor(entries: List<HistoryEntry>): List<ShelfItem> {
    val grouped = mutableListOf<Pair<Long, ShelfItem>>()
    entries.groupBy { if (it.authorId > 0L) "id${it.authorId}" else "name${it.author}" }
        .forEach { (groupKey, list) ->
        val ordered = list.sortedByDescending { it.updatedAt }
        val first = ordered.first()
        val books = list.map { if (it.seriesId > 0L) "s${it.seriesId}" else "n${it.novelId}" }.distinct().size
        grouped.add(
            list.maxOf { it.updatedAt } to ShelfItem.Author(
                authorId = first.authorId,
                groupKey = groupKey,
                name = first.author.ifBlank { "未知作者" },
                cover = first.cover,
                books = books,
                cached = list.count { Container.readable(it.novelId) },
                entries = list,
                last = first,
            ),
        )
    }
    return grouped.sortedByDescending { it.first }.map { it.second }
}

private fun shelfSummary(items: List<ShelfItem>): String {
    if (items.any { it is ShelfItem.Author }) return "${items.size} 位作者"
    val series = items.count { it is ShelfItem.Series }
    val novels = items.count { it is ShelfItem.Single }
    return if (series > 0 && novels > 0) "$series 个系列 · $novels 本单篇"
    else if (series > 0) "$series 个系列"
    else "$novels 本"
}

@Composable
private fun AuthorRow(
    item: ShelfItem.Author,
    onClick: () -> Unit,
    onDetail: () -> Unit,
    onRemove: () -> Unit,
    onLongClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .novelClickable(onClick, onLongClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = androidx.compose.ui.Alignment.Top,
    ) {
        Cover(item.cover, Modifier.width(72.dp).height(96.dp), width = 360, novelId = item.last.novelId)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                item.name,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                buildString {
                    append("作者 · ${item.books} 部作品 · ${item.entries.size} 章在书架")
                    if (item.cached > 0) append(" · 已缓存 ${item.cached} 章")
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "最近阅读：${item.last.title}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            IconButton(onClick = onDetail) {
                Icon(
                    Icons.Outlined.Info,
                    contentDescription = "作品详情",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
            IconButton(onClick = onRemove) {
                Icon(
                    Icons.Outlined.Close,
                    contentDescription = "移出该作者",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun SeriesRow(
    item: ShelfItem.Series,
    onClick: () -> Unit,
    onDetail: () -> Unit,
    onRemove: () -> Unit,
    onLongClick: () -> Unit,
) {
    val cached = item.cached
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .novelClickable(onClick, onLongClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = androidx.compose.ui.Alignment.Top,
    ) {
        Cover(item.cover, Modifier.width(72.dp).height(96.dp), width = 360, novelId = item.chapters.firstOrNull()?.novelId ?: 0L)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                item.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                item.author,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                buildString {
                    append("系列 · ${item.chapters.size} 章在书架")
                    if (cached > 0) append(" · 已缓存 $cached 章")
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            IconButton(onClick = onDetail) {
                Icon(
                    Icons.Outlined.Info,
                    contentDescription = "系列详情",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
            IconButton(onClick = onRemove) {
                Icon(
                    Icons.Outlined.Close,
                    contentDescription = "移出整个系列",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
