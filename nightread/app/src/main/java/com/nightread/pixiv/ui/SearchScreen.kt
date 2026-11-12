package com.nightread.pixiv.ui

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import com.nightread.pixiv.core.Container
import com.nightread.pixiv.net.Novel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(nav: NavHostController) {
    var query by remember { mutableStateOf("") }
    var keyword by remember { mutableStateOf("") }
    var sort by remember { mutableStateOf("date_desc") }
    var target by remember { mutableStateOf("partial_match_for_tags") }
    var novels by remember { mutableStateOf<List<Novel>>(emptyList()) }
    var nextUrl by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var tags by remember { mutableStateOf<List<String>>(emptyList()) }
    var suggestions by remember { mutableStateOf<List<String>>(emptyList()) }
    var suggestJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var history by remember { mutableStateOf(Container.settings.searchHistory) }

    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val quickSave: (Novel) -> Unit = { novel ->
        NovelQuickActions.run(novel) { message ->
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }
    val keyboard = LocalSoftwareKeyboardController.current

    LaunchedEffect(Unit) {
        runCatching { Container.repository.trendingTags() }.onSuccess { tags = it.take(14) }
    }

    fun runSearch(word: String, newSort: String = sort, newTarget: String = target) {
        if (word.isBlank() || loading) return
        keyword = word
        query = word
        Container.settings.searchHistory = listOf(word) + Container.settings.searchHistory
        history = Container.settings.searchHistory
        loading = true
        error = ""
        novels = emptyList()
        nextUrl = ""
        suggestions = emptyList()
        scope.launch {
            runCatching { Container.repository.search(word, newSort, newTarget) }
                .onSuccess {
                    novels = it.novels
                    nextUrl = it.nextUrl
                }
                .onFailure { error = friendlyMessage(it) }
            loading = false
        }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopAppBar(
            title = { Text("搜索", style = MaterialTheme.typography.titleLarge) },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )
        OutlinedTextField(
            value = query,
            onValueChange = {
                query = it
                // 每次按键都起一个协程且不取消：慢请求（"ab"）会覆盖新结果（"abc"），
                // 清空输入也拦不住在途请求。先取消上一个，再防抖 250ms。
                suggestJob?.cancel()
                if (it.length >= 2) {
                    suggestJob = scope.launch {
                        kotlinx.coroutines.delay(250)
                        val result = runCatching { Container.repository.autocomplete(it) }
                            .getOrDefault(emptyList())
                            .take(6)
                        // 只有仍然是最新输入才采用，避免旧结果回填。
                        if (query == it) suggestions = result
                    }
                } else {
                    suggestions = emptyList()
                }
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            placeholder = { Text("书名、作者、标签…") },
            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = {
                keyboard?.hide()
                runSearch(query)
            }),
        )
        if (suggestions.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                suggestions.forEach { suggestion ->
                    Text(
                        suggestion,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { runSearch(suggestion) }
                            .padding(vertical = 8.dp, horizontal = 4.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (keyword.isEmpty() && history.isNotEmpty()) {
            SectionHeader("最近搜索")
            androidx.compose.foundation.lazy.LazyRow(Modifier.fillMaxWidth()) {
                items(history) { item ->
                    AssistChip(
                        onClick = { runSearch(item) },
                        label = { Text(item, maxLines = 1) },
                        modifier = Modifier.padding(start = 8.dp, top = 4.dp, bottom = 4.dp),
                    )
                }
                item {
                    TextButton(onClick = {
                        Container.settings.searchHistory = emptyList()
                        history = emptyList()
                    }, modifier = Modifier.padding(start = 8.dp)) { Text("清空") }
                }
            }
        }
        if (tags.isNotEmpty() && novels.isEmpty() && keyword.isEmpty()) {
            SectionHeader("大家都在搜")
            LazyColumn(Modifier.fillMaxWidth().height(120.dp)) {
                items(tags.chunked(2)) { row ->
                    androidx.compose.foundation.layout.Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
                    ) {
                        row.forEach { tag ->
                            AssistChip(
                                onClick = { runSearch(tag) },
                                label = { Text(tag, maxLines = 1) },
                                modifier = Modifier.padding(end = 8.dp),
                            )
                        }
                    }
                }
            }
        }
        LazyColumn(Modifier.fillMaxSize()) {
            if (keyword.isNotEmpty()) {
                item {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        Text(
                            if (loading) "搜索中…" else "「$keyword」的结果${if (novels.isNotEmpty()) " · ${novels.size} 本" else ""}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row3(
                            options = listOf(
                                "date_desc" to "最新",
                                "popular_desc" to "最热",
                            ),
                            current = sort,
                        ) { chosen ->
                            sort = chosen
                            runSearch(keyword, chosen, target)
                        }
                        Row3(
                            options = listOf(
                                "partial_match_for_tags" to "标签",
                                "title_and_caption" to "标题简介",
                            ),
                            current = target,
                        ) { chosen ->
                            target = chosen
                            runSearch(keyword, sort, chosen)
                        }
                    }
                }
            }
            if (error.isNotEmpty()) item { ErrorBox(error) { runSearch(keyword, sort, target) } }
            items(novels) { novel ->
                NovelRow(
                    novel,
                    onClick = { nav.navigate("detail/${novel.id}") },
                    onLongClick = { quickSave(novel) },
                )
            }
            if (nextUrl.isNotEmpty()) {
                item {
                    TextButton(
                        onClick = {
                            if (loading) return@TextButton
                            loading = true
                            scope.launch {
                                runCatching { Container.repository.search(keyword, sort, target, nextUrl) }
                                    .onSuccess {
                                        novels = novels + it.novels
                                        nextUrl = it.nextUrl
                                    }
                                    .onFailure { error = friendlyMessage(it) }
                                loading = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (loading) "加载中…" else "加载更多") }
                }
            }
            if (keyword.isEmpty()) {
                item { EmptyState("输入关键词开始搜索。Pixiv 小说支持按标签、标题、简介匹配。") }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun Row3(options: List<Pair<String, String>>, current: String, onPick: (String) -> Unit) {
    androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        options.forEach { (value, label) ->
            AssistChip(
                onClick = { onPick(value) },
                label = { Text(label) },
                modifier = Modifier.padding(end = 8.dp),
            )
        }
        if (current.isEmpty()) Spacer(Modifier.height(1.dp))
    }
}
