package com.nightread.pixiv.ui

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.navigation.NavHostController
import com.nightread.pixiv.core.Container
import com.nightread.pixiv.data.DownloadEntry

private data class DownloadGroup(
    val seriesId: Long,
    val authorId: Long,
    val title: String,
    val subtitle: String,
    val cover: String,
    val entries: List<DownloadEntry>,
) {
    val pending: Int get() = entries.count { it.state == "pending" || it.state == "running" }
    val failed: Int get() = entries.count { it.state == "failed" }

    fun cachedCount(ids: Set<Long>): Int = entries.count { it.state == "done" && it.novelId in ids }

    fun problemCount(ids: Set<Long>): Int =
        entries.count { it.state == "failed" || (it.state == "done" && it.novelId !in ids) }
}

private fun groupDownloads(all: List<DownloadEntry>): List<DownloadGroup> =
    all.groupBy { it.seriesId }.map { (seriesId, list) ->
        val sorted = list.sortedBy { it.chapterIndex }
        val first = sorted.first()
        DownloadGroup(
            seriesId = seriesId,
            authorId = 0L,
            title = if (seriesId > 0L) first.seriesTitle.ifBlank { first.title } else first.title,
            subtitle = if (seriesId > 0L) "系列" else "单篇",
            cover = first.cover,
            entries = sorted,
        )
    }.sortedWith(
        compareByDescending<DownloadGroup> { it.seriesId > 0L }
            .thenByDescending { group -> group.entries.maxOf { it.updatedAt } },
    )

private fun groupByAuthor(all: List<DownloadEntry>): List<DownloadGroup> =
    all.groupBy { it.authorId }.map { (authorId, list) ->
        val sorted = list.sortedBy { it.chapterIndex }
        val first = sorted.first()
        DownloadGroup(
            seriesId = 0L,
            authorId = authorId,
            title = first.authorName.ifBlank { "未知作者" },
            subtitle = "${list.map { it.seriesId }.distinct().size} 个条目",
            cover = first.cover,
            entries = sorted,
        )
    }.sortedWith(compareByDescending<DownloadGroup> { group -> group.entries.maxOf { it.updatedAt } })

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(nav: NavHostController) {
    val queue by Container.download.progress.collectAsState()
    // 首屏保持同步读，缓存大小改在 IO 统计，列表按队列变化合并刷新。
    var all by remember { mutableStateOf(Container.downloads.all()) }
    var sizeTick by remember { mutableIntStateOf(0) }
    val expanded = remember { mutableStateMapOf<Long, Boolean>() }
    var showClearAll by remember { mutableStateOf(false) }
    var confirmSeries by remember { mutableStateOf<DownloadGroup?>(null) }
    var confirmChapter by remember { mutableStateOf<DownloadEntry?>(null) }
    var actionMsg by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    fun refresh() {
        scope.launch {
            val rows = withContext(Dispatchers.IO) { Container.downloads.all() }
            all = rows
        }
    }

    fun clearCache() {
        actionMsg = "正在清空缓存…"
        scope.launch {
            withContext(Dispatchers.IO) { Container.download.clearAll() }
            sizeTick++
            actionMsg = "已清空全部缓存"
            refresh()
        }
    }

    LaunchedEffect(Unit) {
        PageStateStack.pop("downloads")?.let { saved ->
            runCatching { listState.scrollToItem(saved.index.coerceAtLeast(0), saved.offset.coerceAtLeast(0)) }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            PageStateStack.push(
                PageState(
                    key = "downloads",
                    index = listState.firstVisibleItemIndex,
                    offset = listState.firstVisibleItemScrollOffset,
                ),
            )
        }
    }

    LaunchedEffect(queue) {
        delay(300)
        refresh()
    }

    val groups = remember(all) { groupByAuthor(all) }
    // sizeBytes() 会递归遍历整棵缓存树：不能放在组合里（主线程 IO），
    // 也不能每次下载队列状态翻转就重算。
    var textBytes by remember { mutableLongStateOf(0L) }
    var imageBytes by remember { mutableLongStateOf(0L) }
    var cachedIds by remember { mutableStateOf(Container.download.cachedIds()) }
    val cacheRevision by Container.cacheStatus.revision.collectAsState()
    LaunchedEffect(queue.running, sizeTick) {
        withContext(Dispatchers.IO) {
            val text = Container.cache.sizeBytes()
            val images = Container.images.sizeBytes()
            withContext(Dispatchers.Main) {
                textBytes = text
                imageBytes = images
            }
        }
    }
    LaunchedEffect(cacheRevision) {
        cachedIds = withContext(Dispatchers.IO) { Container.download.cachedIds() }
    }
    val doneCount = all.count { it.novelId in cachedIds }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopAppBar(
            title = {
                Column {
                    Text("下载与离线", style = MaterialTheme.typography.titleLarge)
                    Text(
                        "${groups.size} 位作者 · 完成 $doneCount 章 · 正文 ${"%.1f".format(textBytes / 1024f / 1024f)} MB" +
                            " · 插图 ${"%.1f".format(imageBytes / 1024f / 1024f)} MB",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
            navigationIcon = {
                IconButton(onClick = { nav.popBackStack() }) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回")
                }
            },
            actions = {
                if (all.isNotEmpty()) {
                    TextButton(onClick = {
                        scope.launch {
                            val n = withContext(Dispatchers.IO) { Container.download.retryAll() }
                            withContext(Dispatchers.Main.immediate) { actionMsg = "已重新排队 $n 章"; refresh() }
                        }
                    }) { Text("全部重试") }
                    TextButton(onClick = {
                        actionMsg = "正在检查文件…"
                        scope.launch {
                            val n = withContext(Dispatchers.IO) { Container.download.repair() }
                            withContext(Dispatchers.Main.immediate) {
                                actionMsg = if (n > 0) "缺失 $n 章已重新排队" else "文件完整，无需修补"
                                refresh()
                            }
                        }
                    }) { Text("修补文件") }
                    TextButton(onClick = {
                        if (Container.settings.confirmDelete) showClearAll = true else clearCache()
                    }) { Text("清缓存") }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )

        if (showClearAll) {
            AlertDialog(
                onDismissRequest = { showClearAll = false },
                title = { Text("清空全部缓存？") },
                text = { Text("将删除所有下载记录、正文、插图与缓存状态，自定义下载目录中的文件也会删除。") },
                confirmButton = {
                    TextButton(onClick = {
                        showClearAll = false
                        clearCache()
                    }) { Text("清空") }
                },
                dismissButton = { TextButton(onClick = { showClearAll = false }) { Text("取消") } },
            )
        }

        confirmSeries?.let { group ->
            AlertDialog(
                onDismissRequest = { confirmSeries = null },
                title = { Text("删除该作者的全部下载记录？") },
                text = {
                    Text("「${group.title}」下的 ${group.entries.size} 条记录会被删除，下载目录中的文件保留。")
                },
                confirmButton = {
                    TextButton(onClick = {
                        confirmSeries = null
                        scope.launch {
                            withContext(Dispatchers.IO) { Container.download.forgetAll(group.entries) }
                            refresh()
                        }
                    }) { Text("删除") }
                },
                dismissButton = { TextButton(onClick = { confirmSeries = null }) { Text("取消") } },
            )
        }

        confirmChapter?.let { entry ->
            AlertDialog(
                onDismissRequest = { confirmChapter = null },
                title = { Text("删除这条下载记录？") },
                text = { Text("「${entry.title}」的记录会被删除，下载目录中的文件保留。") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmChapter = null
                        scope.launch {
                            withContext(Dispatchers.IO) { Container.download.forget(entry.novelId) }
                            refresh()
                        }
                    }) { Text("删除") }
                },
                dismissButton = { TextButton(onClick = { confirmChapter = null }) { Text("取消") } },
            )
        }

        LazyColumn(Modifier.fillMaxSize(), state = listState) {
            if (actionMsg.isNotBlank()) {
                item {
                    Text(
                        actionMsg,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (queue.running || queue.total > 0) {
                item {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        val waiting = (queue.total - queue.finished - queue.failed).coerceAtLeast(0)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (queue.running) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(
                                when {
                                    queue.running -> "下载中 ${queue.finished}/${queue.total}"
                                    waiting > 0 -> "已暂停，待下载 $waiting 章"
                                    else -> "队列空闲"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.weight(1f),
                            )
                            if (queue.running) {
                                TextButton(onClick = {
                                    Container.download.pause()
                                    refresh()
                                }) { Text("暂停") }
                            } else if (waiting > 0) {
                                TextButton(onClick = {
                                    Container.download.resume()
                                    refresh()
                                }) { Text("继续") }
                            }
                        }
                        if (queue.total > 0) {
                            Spacer(Modifier.height(6.dp))
                            LinearProgressIndicator(progress = { queue.ratio }, modifier = Modifier.fillMaxWidth())
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "完成 ${queue.finished} · 失败 ${queue.failed}" +
                                    if (queue.current.isNotEmpty()) " · 当前：${queue.current}" else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            if (groups.isEmpty()) {
                item {
                    EmptyState(
                        "还没有离线内容。详情页点「下载整系列」可一次缓存全部章节。",
                        actionLabel = "返回",
                        onAction = { nav.popBackStack() },
                    )
                }
            }

            items(groups, key = { "${it.seriesId}-${it.authorId}-${it.title}" }) { group ->
                // 作者分组一律 seriesId=0，用 seriesId 当 key 会让所有作者分组共用同一个
                // 展开状态：折叠一个等于折叠全部。作者分组改用负数 authorId 做键。
                val groupKey = if (group.seriesId > 0L) group.seriesId else -group.authorId - 1L
                val open = expanded[groupKey] ?: (group.seriesId == 0L && group.authorId == 0L)
                GroupCard(
                    group = group,
                    open = open,
                    onToggle = { expanded[groupKey] = !open },
                    onOpenReader = { entry ->
                        nav.navigate("reader/${entry.novelId}?seriesId=${entry.seriesId}&index=${entry.chapterIndex}")
                    },
                    onDeleteChapter = { entry ->
                        if (Container.settings.confirmDelete) {
                            confirmChapter = entry
                        } else {
                            scope.launch {
                                withContext(Dispatchers.IO) { Container.download.forget(entry.novelId) }
                                refresh()
                            }
                        }
                    },
                    onDeleteSeries = {
                        if (Container.settings.confirmDelete) {
                            confirmSeries = group
                        } else {
                            scope.launch {
                                withContext(Dispatchers.IO) { Container.download.forgetAll(group.entries) }
                                refresh()
                            }
                        }
                    },
                    cachedIds = cachedIds,
                    deleteLabel = "删除该作者",
                    onUpdate = if (group.authorId > 0L) {
                        {
                            actionMsg = "正在获取 ${group.title} 的作品…"
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching { Container.downloadAuthorMissing(group.authorId) }
                                }
                                actionMsg = result.fold(
                                    onSuccess = { if (it > 0) "已补下载 $it 章" else "该作者没有未下载的章节" },
                                    onFailure = { "更新失败：${it.message ?: it.javaClass.simpleName}" },
                                )
                                refresh()
                            }
                        }
                    } else null,
                    onRetry = {
                        val targets = group.entries.filter {
                            it.state == "failed" || (it.state == "done" && it.novelId !in cachedIds)
                        }
                        actionMsg = "已重新排队 ${targets.size} 章"
                        scope.launch {
                            withContext(Dispatchers.IO) { targets.forEach { Container.download.retry(it.novelId) } }
                            refresh()
                        }
                    },
                )
            }

            item { Spacer(Modifier.height(30.dp)) }
        }
    }
}

@Composable
private fun GroupCard(
    group: DownloadGroup,
    cachedIds: Set<Long>,
    open: Boolean,
    onToggle: () -> Unit,
    onOpenReader: (DownloadEntry) -> Unit,
    onDeleteChapter: (DownloadEntry) -> Unit,
    onDeleteSeries: () -> Unit,
    onRetry: () -> Unit,
    onUpdate: (() -> Unit)?,
    deleteLabel: String,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (group.cover.isNotBlank()) {
                Cover(group.cover, Modifier.size(48.dp), width = 360, novelId = group.entries.first().novelId)
                Spacer(Modifier.width(10.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    group.title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    buildString {
                        append(group.subtitle).append(" · ")
                        append("已缓存 ${group.cachedCount(cachedIds)}/${group.entries.size} 章")
                        if (group.pending > 0) append(" · 待下 ${group.pending}")
                        if (group.failed > 0) append(" · 失败 ${group.failed}")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                contentDescription = null,
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val problem = group.problemCount(cachedIds)
            if (problem > 0) TextButton(onClick = onRetry) { Text("重试 $problem 章") }
            if (onUpdate != null) TextButton(onClick = onUpdate) { Text("更新") }
            TextButton(onClick = onDeleteSeries) { Text(deleteLabel) }
        }

        if (open) {
            group.entries.forEach { entry ->
                Row(
                    Modifier.fillMaxWidth().padding(start = 8.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        Modifier.weight(1f).clickable { onOpenReader(entry) },
                    ) {
                        Text(
                            "第 ${entry.chapterIndex + 1} 章 · ${entry.title}",
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            when (entry.state) {
                                "done" -> if (entry.novelId in cachedIds) "已缓存" else "记录在但缓存状态缺失，可重试"
                                "failed" -> "失败：${entry.error.ifEmpty { "未知错误" }}"
                                "running" -> "下载中"
                                else -> "排队中"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (entry.state != "done" || entry.novelId !in cachedIds) {
                        IconButton(onClick = { Container.download.retry(entry.novelId) }) {
                            Icon(Icons.Outlined.Refresh, contentDescription = "重试下载")
                        }
                    }
                    IconButton(onClick = { onDeleteChapter(entry) }) {
                        Icon(Icons.Outlined.DeleteOutline, contentDescription = "删除")
                    }
                }
            }
        }
    }
}
