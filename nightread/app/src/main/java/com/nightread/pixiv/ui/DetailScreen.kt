package com.nightread.pixiv.ui

import android.content.Intent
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Bookmark
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Bookmarks
import androidx.compose.material.icons.outlined.LibraryAdd
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.navigation.NavHostController
import com.nightread.pixiv.core.Container
import com.nightread.pixiv.data.toNovel
import com.nightread.pixiv.core.Logx
import com.nightread.pixiv.net.Novel
import com.nightread.pixiv.net.NovelDetail
import com.nightread.pixiv.net.SeriesPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailScreen(nav: NavHostController, novelId: Long) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var detail by remember { mutableStateOf<NovelDetail?>(null) }
    var series by remember { mutableStateOf<SeriesPage?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    var bookmarked by remember { mutableStateOf(false) }
    var inShelf by remember { mutableStateOf(false) }
    var busyText by remember { mutableStateOf("") }
    var authorNote by remember { mutableStateOf("") }
    var cacheProgress by remember { mutableStateOf(0f) }
    var cachedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    val queue by Container.download.progress.collectAsState()
    val cacheRevision by Container.cacheStatus.revision.collectAsState()
    var totalChapters by remember { mutableStateOf(0) }
    var chapterExpanded by remember { mutableStateOf(false) }

    fun load() {
        loading = true
        error = ""
        scope.launch {
            val local = withContext(Dispatchers.IO) {
                Container.meta.read(novelId)
                    ?: Container.history.recent(200).firstOrNull { it.novelId == novelId }?.toNovel()
                    ?: Container.repository.localNovel(novelId)
            }
            val flags = withContext(Dispatchers.IO) {
                Container.bookmarks.contains(novelId) to Container.shelf.contains(novelId)
            }
            if (local != null && detail == null) {
                detail = NovelDetail(local, local)
                bookmarked = flags.first || local.isBookmarked
                inShelf = flags.second
                totalChapters = if (local.seriesId > 0L) 1 else 0
                loading = false
            }
            runCatching { Container.repository.detail(novelId) }
                .onSuccess { result ->
                    detail = result
                    scope.launch {
                        val report = runCatching {
                            Container.authorAudit.audit(result.novel.id, result.novel.authorId, result.novel.authorName)
                        }.getOrNull()
                        if (report != null) {
                            authorNote = if (report.listedInWorks == false || report.applied) {
                                "${report.detailAuthorName} · ${report.note}"
                            } else {
                                ""
                            }
                        }
                    }
                    bookmarked = Container.bookmarks.contains(novelId) || result.novel.isBookmarked
                    inShelf = Container.shelf.contains(novelId)
                    if (result.novel.seriesId > 0) {
                        runCatching { Container.repository.seriesAll(result.novel.seriesId) }
                            .onSuccess { page ->
                                series = page
                                totalChapters = page.novels.size
                            }
                    }
                }
                .onFailure {
                    if (detail != null) {
                        loading = false
                        return@onFailure
                    }
                    val entry = Container.history.recent(200).firstOrNull { it.novelId == novelId }
                    val local = Container.meta.read(novelId)
                        ?: entry?.toNovel()
                        ?: Container.repository.localNovel(novelId)
                    if (local == null) {
                        error = friendlyMessage(it)
                    } else {
                        detail = NovelDetail(local, local)
                        bookmarked = Container.bookmarks.contains(novelId)
                        inShelf = Container.shelf.contains(novelId)
                        val sid = if (local.seriesId > 0L) local.seriesId else entry?.seriesId ?: 0L
                        val siblings = if (sid > 0L) {
                            Container.history.recent(200)
                                .filter { it.seriesId == sid }
                                .map { it.toNovel() }
                                .distinctBy { it.id }
                                .sortedBy { it.id }
                        } else {
                            emptyList()
                        }
                        if (siblings.isNotEmpty()) {
                            series = SeriesPage(sid, local.seriesTitle, "", local.coverUrl, siblings, "")
                            totalChapters = siblings.size
                        }
                        Logx.w("Detail", "详情联网失败，改用本地元数据 novel=$novelId 章节=${siblings.size}")
                    }
                }
            loading = false
        }
    }

    LaunchedEffect(novelId) { load() }

    LaunchedEffect(queue) {
        if (queue.running) {
            busyText = "缓存中 ${queue.finished}/${queue.total} · ${queue.current}"
            cacheProgress = queue.ratio
        } else if (queue.finished > 0) {
            busyText = if (queue.failed > 0) {
                "缓存完成 ${queue.finished} 章，${queue.failed} 章失败，可在离线页重试"
            } else {
                "已缓存 ${queue.finished} 章，离线可读"
            }
            cacheProgress = 1f
        }
    }

    val novel = detail?.novel
    val cacheChapters = series?.novels ?: emptyList()
    LaunchedEffect(cacheChapters, queue.finished, queue.running, novel?.seriesId, cacheRevision) {
        cachedIds = withContext(Dispatchers.IO) {
            if (cacheChapters.isNotEmpty()) {
                val ids = cacheChapters.map { it.id }.toSet()
                val sid = novel?.seriesId ?: 0L
                val cached = if (sid > 0L) Container.cacheStatus.cachedForSeries(sid)
                else Container.cacheStatus.cachedForChapters(ids)
                cached.intersect(ids)
            } else {
                val target = novel ?: return@withContext emptySet<Long>()
                if (target.seriesId > 0L) Container.cacheStatus.cachedForSeries(target.seriesId)
                else Container.cacheStatus.cachedForNovel(target.id)
            }
        }
    }

    fun openReader() {
        val current = novel ?: return
        val chapters = series?.novels
        if (chapters != null && chapters.isNotEmpty()) {
            val saved = Container.history.recent().firstOrNull { it.seriesId == current.seriesId }
            val index = chapters.indexOfFirst { it.id == current.id }.takeIf { it >= 0 }
                ?: saved?.chapterIndex?.coerceIn(0, chapters.size - 1) ?: 0
            nav.navigate("reader/${chapters[index].id}?seriesId=${current.seriesId}&index=$index")
        } else {
            nav.navigate("reader/${current.id}?seriesId=0&index=0")
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(novel?.title ?: "作品", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium) },
                navigationIcon = {
                    IconButton(onClick = { nav.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
        ) {
            if (loading) {
                LoadingBox()
            } else if (novel == null) {
                ErrorBox(error) { load() }
            } else {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    Cover(novel.coverUrl, Modifier.width(96.dp).height(128.dp), radius = 12.dp, novelId = novel.id)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(novel.title, style = MaterialTheme.typography.titleLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            novel.authorName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable {
                                if (novel.authorId > 0L) {
                                    nav.navigate("author/${novel.authorId}?name=${android.net.Uri.encode(novel.authorName)}")
                                }
                            },
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            buildString {
                                append("${novel.pageCount} 页")
                                append(" · ${novel.textLength} 字")
                                append(" · ${novel.bookmarkCount} 收藏")
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            run {
                                val total = if (cacheChapters.isNotEmpty()) {
                                    cacheChapters.size
                                } else {
                                    totalChapters.takeIf { it > cachedIds.size } ?: 0
                                }
                                when {
                                    cachedIds.isEmpty() -> "缓存：未缓存"
                                    total > 0 -> "缓存：已缓存 ${cachedIds.size}/$total 章"
                                    else -> "缓存：已缓存 ${cachedIds.size} 章"
                                }
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (cachedIds.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant
                            else MaterialTheme.colorScheme.secondary,
                        )
                        if (novel.seriesId > 0) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "系列 · ${novel.seriesTitle.ifEmpty { "共 ${series?.novels?.size ?: 0} 章" }}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(onClick = { openReader() }, modifier = Modifier.weight(1f)) {
                        Text(if (novel.pageCount > 1 || (series?.novels?.size ?: 0) > 1) "开始阅读" else "阅读")
                    }
                    FilledTonalButton(
                        onClick = {
                            if (!Container.settings.loggedIn) {
                                busyText = "请先在设置里登录 Pixiv"
                                return@FilledTonalButton
                            }
                            scope.launch {
                                runCatching {
                                    if (bookmarked) Container.repository.bookmarkDelete(novel.id)
                                    else Container.repository.bookmarkAdd(novel.id)
                                }.onSuccess {
                                    bookmarked = !bookmarked
                                    if (bookmarked) Container.bookmarks.add(novel) else Container.bookmarks.remove(novel.id)
                                    busyText = if (bookmarked) "已加入收藏" else "已取消收藏"
                                    if (bookmarked) {
                                        Container.appScope.launch {
                                            val chapters = runCatching { Container.repository.chaptersFor(novel) }.getOrDefault(listOf(novel))
                                            Container.downloadToShelf(chapters.mapIndexed { i, item -> item to i })
                                        }
                                    }
                                }.onFailure { busyText = friendlyMessage(it) }
                            }
                        },
                    ) {
                        Icon(
                            if (bookmarked) Icons.Outlined.Bookmark else Icons.Outlined.BookmarkBorder,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (bookmarked) "已收藏" else "收藏")
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = {
                            val current = novel ?: return@OutlinedButton
                            if (inShelf) {
                                Container.shelf.remove(current.id)
                                inShelf = false
                                busyText = "已移出书架"
                            } else {
                                Container.meta.save(current)
                                inShelf = true
                                Container.appScope.launch {
                                    val chapters = runCatching { Container.repository.chaptersFor(current) }.getOrDefault(listOf(current))
                                    Container.addToShelf(chapters)
                                    withContext(Dispatchers.Main.immediate) {
                                        busyText = if (chapters.size > 1) {
                                            "已加入书架 ${chapters.size} 章，正在缓存"
                                        } else {
                                            "已加入书架，正在缓存"
                                        }
                                    }
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            if (inShelf) Icons.Outlined.Bookmarks else Icons.Outlined.LibraryAdd,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (inShelf) "已在书架" else "加入书架")
                    }
                    IconButton(
                        onClick = {
                            if (!Container.settings.loggedIn) {
                                busyText = "请先在设置里登录 Pixiv"
                            } else {
                                val chapters = if (series?.novels?.isNullOrEmpty() == false) series!!.novels else listOf(novel)
                                Container.appScope.launch {
                                    Container.downloadToShelf(chapters.mapIndexed { index, chapter -> chapter to index })
                                    withContext(Dispatchers.Main.immediate) {
                                        busyText = "已加入书架并下载（${chapters.size} 章），可退出此页继续"
                                    }
                                }
                            }
                        },
                    ) {
                        Icon(Icons.Outlined.CloudDownload, contentDescription = "缓存整本")
                    }
                    IconButton(
                        onClick = {
                            scope.launch {
                                busyText = "正在导出 EPUB…"
                                val chapters = if (series?.novels?.isNullOrEmpty() == false) series!!.novels else listOf(novel)
                                runCatching {
                                    Container.exporter.export(
                                        bookTitle = if (novel.seriesTitle.isNotEmpty()) novel.seriesTitle else novel.title,
                                        author = novel.authorName,
                                        chapters = chapters,
                                    ) { message -> busyText = message }
                                }.onSuccess { result ->
                                    val dir = Container.settings.downloadDirUri
                                    if (dir.isNotEmpty()) {
                                        // 整本 epub 可能有几十 MB：readBytes + SAF 写入都要在 IO 线程，
                                        // 否则导出成功后主线程直接卡住（ANR）。
                                        val saved = withContext(Dispatchers.IO) {
                                            runCatching {
                                                com.nightread.pixiv.data.SafFiles.save(
                                                    context,
                                                    dir,
                                                    result.file.name,
                                                    result.file.readBytes(),
                                                    "application/epub+zip",
                                                )
                                            }.getOrDefault(false)
                                        }
                                        busyText = if (saved) "已保存到下载目录：${result.file.name}" else "已导出：${result.file.name}"
                                        if (!saved) shareFile(context, result.file)
                                    } else {
                                        busyText = "已导出：${result.file.name}"
                                        shareFile(context, result.file)
                                    }
                                }.onFailure { busyText = "导出失败：${friendlyMessage(it)}" }
                            }
                        },
                    ) {
                        Icon(Icons.Outlined.FileDownload, contentDescription = "导出")
                    }
                }

                val downloadable = (series?.novels?.takeIf { it.isNotEmpty() } ?: listOf(novel))
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        Container.appScope.launch {
                            val ids = downloadable.map { it.id }.toSet()
                            val sid = novel.seriesId
                            val existing = withContext(Dispatchers.IO) {
                                if (sid > 0L) Container.cacheStatus.cachedForSeries(sid).intersect(ids)
                                else Container.cacheStatus.cachedForChapters(ids)
                            }
                            val missing = downloadable.filter { it.id !in existing }
                            if (missing.isEmpty()) {
                                withContext(Dispatchers.Main.immediate) {
                                    busyText = "该系列 ${downloadable.size} 章都已缓存"
                                }
                                return@launch
                            }
                            Container.downloadToShelf(downloadable.mapIndexed { index, chapter -> chapter to index })
                            withContext(Dispatchers.Main.immediate) {
                                busyText = "已加入书架并下载：${downloadable.size} 章，可退出本页继续"
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (downloadable.size > 1) {
                            "下载整系列（${downloadable.size} 章）"
                        } else {
                            "缓存整本（1 章）"
                        },
                    )
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        if (!Container.settings.loggedIn) {
                            busyText = "请先在设置里登录 Pixiv"
                            return@OutlinedButton
                        }
                        val authorId = novel.authorId
                        if (authorId <= 0L) {
                            busyText = "作者信息缺失，无法按作者下载"
                            return@OutlinedButton
                        }
                        scope.launch {
                            busyText = "正在读取 ${novel.authorName} 的作品…"
                            val works = runCatching { Container.repository.authorWorks(authorId, 60) }
                                .getOrElse { emptyList() }
                            if (works.isEmpty()) {
                                busyText = "没有取到该作者的作品"
                                return@launch
                            }
                            val queue = mutableListOf<Pair<Novel, Int>>()
                            works.forEach { work ->
                                val chapters = if (work.seriesId > 0L) {
                                    runCatching { Container.repository.chaptersFor(work) }
                                        .getOrElse { listOf(work) }
                                } else {
                                    listOf(work)
                                }
                                chapters.forEachIndexed { chapterIndex, chapter ->
                                    queue.add(chapter to chapterIndex)
                                }
                            }
                            if (queue.isEmpty()) {
                                busyText = "该作者的作品没有可下载章节"
                                return@launch
                            }
                            Container.downloadToShelf(queue)
                            busyText = "已加入书架并下载：${works.size} 部 / ${queue.size} 章，可在下载页按作者管理"
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("下载该作者全部作品")
                }
                val chapterList = series?.novels ?: emptyList()
                if (chapterList.isNotEmpty()) {
                    Spacer(Modifier.height(18.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    ) {
                        Text(
                            "目录 · ${chapterList.size} 章",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f),
                        )
                        androidx.compose.material3.TextButton(onClick = { chapterExpanded = !chapterExpanded }) {
                            Text(if (chapterExpanded) "收起" else "展开全部")
                        }
                    }
                    val shown = if (chapterExpanded) chapterList else chapterList.take(8)
                    shown.forEachIndexed { chapterIndex, chapter ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    nav.navigate(
                                        "reader/${chapter.id}?seriesId=${chapterList.firstOrNull()?.seriesId ?: 0L}&index=$chapterIndex",
                                    )
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            Text(
                                "${chapterIndex + 1}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(34.dp),
                            )
                            Text(
                                chapter.title,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                                color = if (chapter.id == novel.id) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface,
                            )
                            if (chapter.id in cachedIds) {
                                Text(
                                    "已缓存",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    if (!chapterExpanded && chapterList.size > shown.size) {
                        Text(
                            "还有 ${chapterList.size - shown.size} 章未显示",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (cacheProgress > 0f && cacheProgress < 1f) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(progress = { cacheProgress }, modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(busyText, style = MaterialTheme.typography.bodyMedium)
                    }
                } else if (busyText.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(busyText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondary)
                }

                if (novel.tags.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        novel.tags.joinToString("  ") { "#$it" },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                if (novel.caption.isNotBlank()) {
                    Spacer(Modifier.height(16.dp))
                    Text("简介", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    Text(novel.caption, style = MaterialTheme.typography.bodyLarge)
                }

                // 原来这里还有一份「系列章节」列表，和上面的「目录」是同一份 series.novels：
                // 200 章的系列每次重组要量 400 行，且两条路径的 index 来源不一致。
                // 目录只保留上面那一份，字数/日期并进那里。

                Spacer(Modifier.height(40.dp))
            }
        }
    }
}

private fun shareFile(context: android.content.Context, file: File) {
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/epub+zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享 EPUB"))
    }
}
