package com.nightread.pixiv.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import com.nightread.pixiv.core.Container
import com.nightread.pixiv.data.HistoryEntry
import com.nightread.pixiv.data.toNovel
import com.nightread.pixiv.net.Novel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class SeriesWork(val novel: Novel, val index: Int)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SeriesScreen(nav: NavHostController, seriesId: Long, title: String) {
    var works by remember { mutableStateOf<List<SeriesWork>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val stateKey = "series/$seriesId"

    suspend fun load() = withContext(Dispatchers.IO) {
        val local = Container.shelf.all().filter { it.seriesId == seriesId }
            .sortedBy { it.chapterIndex }
            .map { SeriesWork(it.toNovel(), it.chapterIndex) }
        val network = runCatching { Container.repository.seriesAll(seriesId).novels }.getOrNull()
        val merged = if (network.isNullOrEmpty()) {
            local
        } else {
            network.mapIndexed { index, novel -> SeriesWork(novel, index) }
        }
        works = merged
        loading = false
        if (merged.isEmpty()) message = "系列目录为空，可能未加入书架且网络不可用"
    }

    LaunchedEffect(seriesId) {
        load()
        PageStateStack.pop(stateKey)?.let { saved ->
            runCatching { listState.scrollToItem(saved.index.coerceAtLeast(0), saved.offset.coerceAtLeast(0)) }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            PageStateStack.push(
                PageState(
                    key = stateKey,
                    index = listState.firstVisibleItemIndex,
                    offset = listState.firstVisibleItemScrollOffset,
                ),
            )
        }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopAppBar(
            title = {
                Column {
                    Text(title.ifBlank { "系列" }, style = MaterialTheme.typography.titleLarge, maxLines = 1)
                    Text(
                        "${works.size} 章 · 点击作品进入详情",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            navigationIcon = {
                IconButton(onClick = { nav.popBackStack() }) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回")
                }
            },
            actions = {
                if (works.isNotEmpty()) {
                    TextButton(onClick = {
                        Container.appScope.launch {
                            Container.addToShelf(works.map { it.novel })
                            message = "已加入书架并开始下载 ${works.size} 章"
                        }
                    }) { Text("下载全部") }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )

        if (loading) {
            CircularProgressIndicator(Modifier.padding(24.dp))
        } else {
            if (message.isNotEmpty()) {
                Text(
                    message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            LazyColumn(Modifier.fillMaxSize(), state = listState) {
                items(works, key = { it.novel.id }) { work ->
                    NovelRow(
                        novel = work.novel,
                        onClick = { nav.navigate("detail/${work.novel.id}") },
                        onLongClick = { NovelQuickActions.run(work.novel) { message = it } },
                    )
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}
