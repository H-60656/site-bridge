package com.nightread.pixiv.ui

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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Collator
import java.util.Locale

private data class SeriesGroup(
    val key: String,
    val seriesId: Long,
    val title: String,
    val author: String,
    val cover: String,
    val chapters: List<HistoryEntry>,
    val last: HistoryEntry,
    val cached: Int,
    val readAt: Long,
)

private data class AuthorGroup(
    val key: String,
    val authorId: Long,
    val name: String,
    val cover: String,
    val series: List<SeriesGroup>,
    val singles: List<HistoryEntry>,
    val cached: Int,
    val readAt: Long,
)

private data class ShelfData(
    val authors: List<AuthorGroup>,
    val marks: List<HistoryEntry>,
)

private fun buildShelf(
    entries: List<HistoryEntry>,
    marks: List<HistoryEntry>,
    history: List<HistoryEntry>,
    readableIds: Set<Long>,
): ShelfData {
    val readBySeries = history.filter { it.seriesId > 0L }.groupBy { it.seriesId }
        .mapValues { (_, list) -> list.maxByOrNull { it.updatedAt }!! }
    val readByNovel = history.groupBy { it.novelId }.mapValues { (_, list) -> list.maxOf { it.updatedAt } }
    val authorKeys = entries.groupBy { if (it.authorId > 0L) "id${it.authorId}" else "name${it.author.ifBlank { "未知作者" }}" }
    val collator = Collator.getInstance(Locale.CHINA)
    val authors = authorKeys.map { (key, list) ->
        val first = list.first()
        val series = list.filter { it.seriesId > 0L }.groupBy { it.seriesId }.map { (seriesId, chapters) ->
            val ordered = chapters.sortedWith(compareBy({ it.chapterIndex }, { it.title }))
            val latest = readBySeries[seriesId]?.takeIf { read -> ordered.any { it.novelId == read.novelId } }
                ?: ordered.maxByOrNull { it.updatedAt } ?: ordered.first()
            SeriesGroup(
                key = "s$seriesId",
                seriesId = seriesId,
                title = ordered.first().seriesTitle.ifBlank { ordered.first().title },
                author = first.author,
                cover = ordered.first().cover,
                chapters = ordered,
                last = latest,
                cached = ordered.count { it.novelId in readableIds },
                readAt = readBySeries[seriesId]?.updatedAt ?: 0L,
            )
        }.sortedWith(
            compareByDescending<SeriesGroup> { it.readAt }
                .thenComparator { a, b -> collator.compare(a.title, b.title) },
        )
        val singles = list.filter { it.seriesId <= 0L }.sortedWith(
            compareByDescending<HistoryEntry> { readByNovel[it.novelId] ?: 0L }
                .thenComparator { a, b -> collator.compare(a.title, b.title) },
        )
        AuthorGroup(
            key = "a$key",
            authorId = first.authorId,
            name = first.author.ifBlank { "未知作者" },
            cover = first.cover,
            series = series,
            singles = singles,
            cached = list.count { it.novelId in readableIds },
            readAt = list.maxOfOrNull { readByNovel[it.novelId] ?: 0L } ?: 0L,
        )
    }.sortedWith(
        compareByDescending<AuthorGroup> { it.readAt }
            .thenComparator { a, b -> collator.compare(a.name, b.name) },
    )
    val sortedMarks = marks.sortedWith(
        compareByDescending<HistoryEntry> { readByNovel[it.novelId] ?: 0L }
            .thenComparator { a, b -> collator.compare(a.title, b.title) },
    )
    return ShelfData(authors, sortedMarks)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShelfScreen(nav: NavHostController) {
    var data by remember { mutableStateOf(ShelfData(emptyList(), emptyList())) }
    var syncMsg by remember { mutableStateOf("") }
    var pendingRemoval by remember { mutableStateOf<List<Long>?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var reloadSeq by remember { mutableIntStateOf(0) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val listState = rememberLazyListState()

    fun reload() {
        val keyword = query.trim()
        reloadSeq++
        val seq = reloadSeq
        Container.appScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                val shelfEntries = Container.shelf.all()
                val marks = Container.bookmarks.all()
                val history = Container.history.all()
                val filteredShelf = if (keyword.isEmpty()) shelfEntries else shelfEntries.filter {
                    it.title.contains(keyword, true) || it.seriesTitle.contains(keyword, true) || it.author.contains(keyword, true)
                }
                val filteredMarks = if (keyword.isEmpty()) marks else marks.filter {
                    it.title.contains(keyword, true) || it.seriesTitle.contains(keyword, true) || it.author.contains(keyword, true)
                }
                buildShelf(filteredShelf, filteredMarks, history, Container.readableIds())
            }
            if (seq != reloadSeq) return@launch
            data = snapshot
        }
    }

    fun quickSave(novel: Novel) {
        NovelQuickActions.run(novel) { message ->
            syncMsg = "$message：${novel.title}"
            reload()
        }
    }

    fun removeNovels(ids: List<Long>, alsoUnbookmark: Boolean) {
        Container.appScope.launch {
            withContext(Dispatchers.IO) {
                if (alsoUnbookmark) {
                    val bookmarked = ids.filter { Container.bookmarks.contains(it) }
                    if (Container.settings.loggedIn) {
                        bookmarked.forEach { id ->
                            runCatching { Container.repository.bookmarkDelete(id) }
                                .onFailure { Container.settings.addPendingBookmarkDelete(id) }
                        }
                    }
                    bookmarked.forEach { Container.bookmarks.remove(it) }
                }
                ids.forEach {
                    Container.download.delete(it)
                    Container.shelf.remove(it)
                }
            }
            reload()
        }
    }

    fun removeBookmarks(ids: List<Long>) {
        Container.appScope.launch {
            withContext(Dispatchers.IO) {
                if (Container.settings.loggedIn) {
                    ids.forEach { id ->
                        runCatching { Container.repository.bookmarkDelete(id) }
                            .onFailure { Container.settings.addPendingBookmarkDelete(id) }
                    }
                }
                ids.forEach { Container.bookmarks.remove(it) }
            }
            reload()
        }
    }

    fun syncBookmarks() {
        val userId = Container.settings.userId
        if (userId <= 0L) {
            syncMsg = "先登录 Pixiv 账号"
            return
        }
        syncMsg = "正在同步收藏（公开、私密各最多 300 本）…"
        Container.appScope.launch {
            runCatching { Container.repository.fetchBookmarks(userId) }
                .onSuccess { result ->
                    withContext(Dispatchers.IO) {
                        result.novels.forEach { Container.bookmarks.add(it) }
                        if (result.complete) {
                            val keep = result.novels.map { it.id }.toSet()
                            Container.bookmarks.all().map { it.novelId }.filter { it !in keep }
                                .forEach { Container.bookmarks.remove(it) }
                        }
                    }
                    reload()
                    syncMsg = if (result.complete) {
                        "已同步 ${result.novels.size} 本到收藏"
                    } else {
                        "已同步 ${result.novels.size} 本；本次未拉全，未清理本地旧收藏"
                    }
                }
                .onFailure { syncMsg = "同步失败：${it.message ?: it.javaClass.simpleName}" }
        }
    }

    LaunchedEffect(Unit) {
        PageStateStack.pop("shelf")?.let { saved ->
            tab = saved.tab
            query = saved.query
            runCatching { listState.scrollToItem(saved.index.coerceAtLeast(0), saved.offset.coerceAtLeast(0)) }
        }
        reload()
    }

    DisposableEffect(Unit) {
        onDispose {
            PageStateStack.push(
                PageState(
                    key = "shelf",
                    index = listState.firstVisibleItemIndex,
                    offset = listState.firstVisibleItemScrollOffset,
                    tab = tab,
                    query = query,
                ),
            )
        }
    }

    LaunchedEffect(data.authors.size) {
        if (tab > data.authors.size) tab = 0
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) reload()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val seriesCount = data.authors.sumOf { it.series.size }
    val safeTab = tab.coerceIn(0, data.authors.size)
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopAppBar(
            title = {
                Column {
                    Text("书架", style = MaterialTheme.typography.titleLarge)
                    Text(
                        "${data.authors.size} 位作者 · $seriesCount 个系列 · ${data.marks.size} 本收藏",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            actions = {
                if (Container.settings.loggedIn) {
                    TextButton(onClick = { syncBookmarks() }) { Text("同步收藏") }
                } else {
                    TextButton(onClick = { nav.navigate("login") }) { Text("登录") }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )

        OutlinedTextField(
            value = query,
            onValueChange = {
                query = it
                reload()
            },
            placeholder = { Text("搜索标题 / 系列 / 作者") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        )

        ScrollableTabRow(
            selectedTabIndex = safeTab,
            edgePadding = 16.dp,
            containerColor = MaterialTheme.colorScheme.background,
        ) {
            Tab(
                selected = safeTab == 0,
                onClick = { tab = 0 },
                text = { Text("收藏") },
            )
            data.authors.forEachIndexed { index, author ->
                Tab(
                    selected = safeTab == index + 1,
                    onClick = { tab = index + 1 },
                    text = { Text(author.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }
        }

        LazyColumn(Modifier.fillMaxSize(), state = listState) {
            if (syncMsg.isNotEmpty()) {
                item {
                    Text(
                        syncMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            }
            if (safeTab == 0) {
                if (data.marks.isEmpty()) {
                    item {
                        EmptyState(
                            if (query.isNotBlank()) "没有匹配「$query」的收藏" else "还没有收藏，点作品详情页的收藏按钮，或同步 Pixiv 收藏。",
                            if (query.isNotBlank()) "清除搜索" else "去发现",
                        ) { if (query.isNotBlank()) { query = ""; reload() } else nav.navigate("discover") }
                    }
                } else {
                    items(data.marks, key = { "m${it.novelId}" }) { entry ->
                        NovelRow(
                            novel = entry.toNovel(),
                            onClick = { nav.navigate("detail/${entry.novelId}") },
                            onRemove = { removeBookmarks(listOf(entry.novelId)) },
                            onLongClick = { quickSave(entry.toNovel()) },
                        )
                    }
                }
            } else {
                val author = data.authors.getOrNull(safeTab - 1)
                if (author == null) {
                    item {
                        EmptyState(
                            if (query.isNotBlank()) "没有匹配「$query」的作品" else "书架里还没有作品，去发现页找作品加入书架。",
                            if (query.isNotBlank()) "清除搜索" else "去发现",
                        ) { if (query.isNotBlank()) { query = ""; reload() } else nav.navigate("discover") }
                    }
                } else {
                    item(key = "h${author.key}") {
                        Row(
                            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "${author.series.size} 系列 · 已缓存 ${author.cached} 章",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            if (author.authorId > 0L) {
                                IconButton(onClick = {
                                    nav.navigate("author/${author.authorId}?name=${android.net.Uri.encode(author.name)}")
                                }) {
                                    Icon(
                                        Icons.Outlined.Info,
                                        contentDescription = "作者主页",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                            IconButton(onClick = {
                                pendingRemoval = author.series.flatMap { it.chapters }.map { it.novelId } + author.singles.map { it.novelId }
                            }) {
                                Icon(
                                    Icons.Outlined.Close,
                                    contentDescription = "移出该作者",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                    items(author.series, key = { it.key }) { group ->
                        SeriesRow(
                            group = group,
                            onClick = {
                                if (group.chapters.size <= 1) {
                                    nav.navigate("detail/${group.chapters.first().novelId}")
                                } else {
                                    nav.navigate(
                                        "reader/${group.last.novelId}?seriesId=${group.seriesId}&index=${group.last.chapterIndex}",
                                    )
                                }
                            },
                            onDetail = {
                                if (group.chapters.size <= 1) {
                                    nav.navigate("detail/${group.chapters.first().novelId}")
                                } else {
                                    nav.navigate("series/${group.seriesId}?title=${android.net.Uri.encode(group.title)}")
                                }
                            },
                            onRemove = { pendingRemoval = group.chapters.map { it.novelId } },
                            onLongClick = { quickSave(group.chapters.first().toNovel()) },
                        )
                    }
                    items(author.singles, key = { "n${it.novelId}" }) { entry ->
                        NovelRow(
                            novel = entry.toNovel(),
                            onClick = { nav.navigate("detail/${entry.novelId}") },
                            onRemove = { pendingRemoval = listOf(entry.novelId) },
                            onLongClick = { quickSave(entry.toNovel()) },
                        )
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
        pendingRemoval?.let { ids ->
            AlertDialog(
                onDismissRequest = { pendingRemoval = null },
                title = { Text("移出书架") },
                text = {
                    Column {
                        Text("要同时取消这些作品在 Pixiv 的收藏吗？")
                        TextButton(onClick = {
                            pendingRemoval = null
                            removeNovels(ids, true)
                        }) { Text("同时取消收藏") }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        pendingRemoval = null
                        removeNovels(ids, false)
                    }) { Text("仅移出书架") }
                },
                dismissButton = {
                    TextButton(onClick = { pendingRemoval = null }) { Text("取消") }
                },
            )
        }
    }
}

@Composable
private fun SeriesRow(
    group: SeriesGroup,
    onClick: () -> Unit,
    onDetail: () -> Unit,
    onRemove: () -> Unit,
    onLongClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .novelClickable(onClick, onLongClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Cover(group.cover, Modifier.width(72.dp).height(96.dp), width = 360, novelId = group.chapters.first().novelId)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                group.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                buildString {
                    append("${group.chapters.size} 章")
                    if (group.cached > 0) append(" · 已缓存 ${group.cached} 章")
                    append(" · 上次阅读：${group.last.title}")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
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
                contentDescription = "移出系列",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
