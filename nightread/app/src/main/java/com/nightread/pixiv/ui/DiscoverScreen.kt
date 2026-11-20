package com.nightread.pixiv.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import com.nightread.pixiv.core.Container
import com.nightread.pixiv.net.Novel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class DiscoverTab(val key: String, val label: String, val mode: String = "")

private val discoverTabs = listOf(
    DiscoverTab("recommended", "推荐"),
    DiscoverTab("ranking_day", "日榜", "day"),
    DiscoverTab("ranking_week", "周榜", "week"),
    DiscoverTab("ranking_month", "月榜", "month"),
    DiscoverTab("ranking_rookie", "新人", "week_rookie"),
    DiscoverTab("ranking_male", "男性向", "day_male"),
    DiscoverTab("ranking_female", "女性向", "day_female"),
    DiscoverTab("follow", "关注"),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiscoverScreen(nav: NavHostController) {
    var tabIndex by remember { mutableStateOf(0) }
    var novels by remember { mutableStateOf<List<Novel>>(emptyList()) }
    var nextUrl by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var refreshKey by remember { mutableStateOf(0) }
    var marked by remember { mutableStateOf<Map<Long, Boolean>>(emptyMap()) }
    var notice by remember { mutableStateOf("") }
    // 一次算好所有进度：原来每个 item 组合里都单查一次 SQLite（progressOf 内部 rawQuery），
    // 滚动时主线程逐行查询，书签一变整表重查。
    var progress by remember { mutableStateOf<Map<Long, Float>>(emptyMap()) }
    var shelfIds by remember { mutableStateOf<Set<Long>>(emptySet()) }

    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val quickSave: (Novel) -> Unit = { novel ->
        NovelQuickActions.run(novel) { message ->
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
        novels = novels.filterNot { it.id == novel.id }
    }
    val listState = rememberLazyListState()

    val tab = discoverTabs[tabIndex]

    LaunchedEffect(tabIndex, refreshKey) {
        novels = emptyList()
        nextUrl = ""
        error = ""
        loading = true
        shelfIds = withContext(Dispatchers.IO) { Container.shelf.all().map { it.novelId }.toSet() }
        val result = runCatching {
            when {
                tab.key == "recommended" -> Container.repository.recommended(force = refreshKey > 0)
                tab.key == "follow" -> Container.repository.follow()
                else -> Container.repository.ranking(tab.mode)
            }
        }
        result.onSuccess {
            novels = visible(it.novels, shelfIds)
            nextUrl = it.nextUrl
        }.onFailure {
            error = friendlyMessage(it)
        }
        loading = false
        listState.scrollToItem(0)
    }

    // 列表变化时在 IO 线程一次算好进度，组合里只做一次 map 查表。
    LaunchedEffect(novels) {
        if (novels.isEmpty()) {
            progress = emptyMap()
            return@LaunchedEffect
        }
        progress = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            Container.history.progressMap()
        }
    }

    fun toggleBookmark(novel: Novel) {
        if (!Container.settings.loggedIn) {
            notice = "请先在设置里登录 Pixiv"
            return
        }
        val current = marked[novel.id] ?: novel.isBookmarked
        scope.launch {
            runCatching {
                if (current) Container.repository.bookmarkDelete(novel.id) else Container.repository.bookmarkAdd(novel.id)
            }.onSuccess {
                marked = marked + (novel.id to !current)
                if (!current) Container.bookmarks.add(novel) else Container.bookmarks.remove(novel.id)
                notice = if (!current) "已收藏《${novel.title}》" else "已取消收藏"
            }.onFailure { notice = friendlyMessage(it) }
        }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopAppBar(
            title = { Text("发现", style = MaterialTheme.typography.titleLarge) },
            actions = {
                TextButton(onClick = { refreshKey++ }) { Text("刷新") }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )
        ScrollableTabRow(
            selectedTabIndex = tabIndex,
            edgePadding = 12.dp,
            containerColor = MaterialTheme.colorScheme.background,
            divider = {},
        ) {
            discoverTabs.forEachIndexed { index, item ->
                Tab(selected = index == tabIndex, onClick = { tabIndex = index }, text = { Text(item.label) })
            }
        }
        LazyColumn(Modifier.fillMaxSize(), state = listState) {
            item {
                Text(
                    when (tab.key) {
                        "recommended" -> "依据你的浏览与收藏挑的小说，换一批看看。"
                        "follow" -> "你关注作者的新作（需登录）。"
                        else -> "小说榜单 · ${tab.label}"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            if (tab.key == "recommended") {
                item {
                    TextButton(onClick = {
                        refreshKey++
                        scope.launch { listState.scrollToItem(0) }
                    }, modifier = Modifier.padding(horizontal = 8.dp)) { Text("换一批") }
                }
            }
            if (notice.isNotEmpty()) {
                item {
                    Text(
                        notice,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            }
            if (error.isNotEmpty() && novels.isEmpty()) {
                item { ErrorBox(error) { refreshKey++ } }
            }
            if (loading && novels.isEmpty()) {
                item { LoadingBox() }
            }
            items(novels) { novel ->
                if (tab.key == "recommended") {
                    NovelCard(
                        novel = novel,
                        onClick = { nav.navigate("detail/${novel.id}") },
                        onAuthorClick = {
                            if (novel.authorId > 0L) {
                                nav.navigate("author/${novel.authorId}?name=${android.net.Uri.encode(novel.authorName)}")
                            }
                        },
                        bookmarked = marked[novel.id] ?: novel.isBookmarked,
                        onBookmark = { toggleBookmark(novel) },
                        onLongClick = { quickSave(novel) },
                        progress = progress[novel.id]?.takeIf { it > 0.01f },
                    )
                } else {
                    NovelRow(
                        novel = novel,
                        onClick = { nav.navigate("detail/${novel.id}") },
                        onLongClick = { quickSave(novel) },
                    )
                }
            }
            if (nextUrl.isNotEmpty()) {
                item {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        TextButton(
                            onClick = {
                                if (loading) return@TextButton
                                loading = true
                                scope.launch {
                                    val ids = withContext(Dispatchers.IO) { Container.shelf.all().map { it.novelId }.toSet() }
                                    shelfIds = ids
                                    runCatching {
                                        when {
                                            tab.key == "recommended" -> Container.repository.recommended(nextUrl)
                                            tab.key == "follow" -> Container.repository.follow(nextUrl = nextUrl)
                                            else -> Container.repository.ranking(tab.mode, nextUrl)
                                        }
                                    }.onSuccess {
                                        novels = (novels + visible(it.novels, ids)).distinctBy { novel -> novel.id }
                                        nextUrl = it.nextUrl
                                    }.onFailure { error = friendlyMessage(it) }
                                    loading = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (loading) "加载中…" else "加载更多")
                        }
                    }
                }
            }
            if (!loading && novels.isEmpty() && error.isEmpty()) {
                item { EmptyState("这个频道暂时没有内容。") }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

private fun visible(novels: List<Novel>, shelfIds: Set<Long>): List<Novel> = novels.filter {
    it.id !in shelfIds && (it.textLength <= 0 || it.textLength >= 200)
}

@Composable
fun TagRow(tags: List<String>, onTag: (String) -> Unit, modifier: Modifier = Modifier) {
    LazyRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(tags) { tag ->
            AssistChip(
                onClick = { onTag(tag) },
                label = { Text(tag, maxLines = 1) },
                colors = AssistChipDefaults.assistChipColors(labelColor = MaterialTheme.colorScheme.onSurfaceVariant),
            )
        }
    }
}

fun friendlyMessage(error: Throwable): String {
    val message = error.message ?: error.javaClass.simpleName
    return when {
        message.contains("401") || message.contains("Unauthorized") -> "登录状态失效，请到「设置」重新登录"
        message.contains("timeout", true) -> "请求超时，检查网络或代理设置"
        message.contains("Failed to connect", true) || message.contains("connect", true) -> "连不上 Pixiv，试试切换网络模式或填代理"
        else -> message
    }
}
