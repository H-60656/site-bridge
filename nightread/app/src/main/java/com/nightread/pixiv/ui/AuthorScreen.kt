package com.nightread.pixiv.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import com.nightread.pixiv.core.Container
import com.nightread.pixiv.net.Novel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AuthorScreen(nav: NavHostController, userId: Long, name: String) {
    var novels by remember { mutableStateOf<List<Novel>>(emptyList()) }

    var nextUrl by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var fromCache by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val quickSave: (Novel) -> Unit = { novel ->
        NovelQuickActions.run(novel) { message ->
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    fun load(refresh: Boolean) {
        if (loading && !refresh) return
        loading = true
        error = ""
        // 刷新时不要提前清空：请求失败的话，屏幕上已有的缓存列表就白没了，
        // 而 fromCache 还是 true，界面会自相矛盾。清空放到 onSuccess 里。
        scope.launch {
            runCatching {
                Container.repository.userNovels(userId, if (refresh) null else nextUrl.takeIf { it.isNotBlank() })
            }.onSuccess { result ->
                fromCache = false
                if (refresh) {
                    novels = result.novels
                    nextUrl = result.nextUrl
                } else {
                    val seen = novels.mapTo(HashSet()) { it.id }
                    novels = novels + result.novels.filter { it.id !in seen }
                    nextUrl = result.nextUrl
                }
            }.onFailure { error = friendlyMessage(it) }
            loading = false
        }
    }

    LaunchedEffect(userId) {
        val cached = Container.repository.cachedWorks(userId)
        if (cached.isNotEmpty() && Container.repository.worksFresh(userId)) {
            novels = cached
            fromCache = true
            loading = false
        } else {
            load(false)
        }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopAppBar(
            title = {
                Column {
                    Text(name.ifEmpty { "作者作品" }, style = MaterialTheme.typography.titleLarge)
                    Text("${novels.size} 本", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            navigationIcon = {
                IconButton(onClick = { nav.popBackStack() }) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回")
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )

        LazyColumn(Modifier.fillMaxSize()) {
            if (error.isNotEmpty()) {
                item {
                    Column(Modifier.fillMaxSize().padding(16.dp)) {
                        Text(error, color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { load(true) }) { Text("重试") }
                    }
                }
            }
            items(novels) { novel ->
                NovelRow(
                    novel = novel,
                    onClick = { nav.navigate("detail/${novel.id}") },
                    onLongClick = { quickSave(novel) },
                )
            }
            if (fromCache) {
                item {
                    TextButton(
                        onClick = { load(true) },
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                    ) { Text(if (loading) "加载中…" else "从网络更新列表") }
                }
            }
            if (nextUrl.isNotBlank()) {
                item {
                    TextButton(
                        onClick = { load(false) },
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                    ) { Text(if (loading) "加载中…" else "加载更多") }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}
