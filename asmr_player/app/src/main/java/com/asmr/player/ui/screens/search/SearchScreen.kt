package com.asmr.player.ui.screens.search

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.asmr.player.domain.SourceId
import com.asmr.player.ui.components.AmbientBackground
import com.asmr.player.ui.components.EmptyState
import com.asmr.player.ui.components.ErrorPanel
import com.asmr.player.ui.components.LoadingRow
import com.asmr.player.ui.components.WorkCard
import com.asmr.player.ui.theme.Coral
import com.asmr.player.ui.theme.InkCard
import com.asmr.player.ui.theme.InkLine
import com.asmr.player.ui.theme.TextSecondary

@Composable
fun SearchScreen(
    viewModel: SearchViewModel,
    blurNsfw: Boolean,
    onOpenWork: (Long) -> Unit,
    contentPadding: PaddingValues,
    initialQuery: String = "",
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(initialQuery) {
        if (initialQuery.isNotBlank()) viewModel.submit(initialQuery)
    }
    val recent by viewModel.recentSearches.collectAsStateWithLifecycle()
    val keyboard = LocalSoftwareKeyboardController.current
    val gridState = rememberLazyGridState()

    AmbientBackground(modifier = modifier) {
        Column(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 8.dp),
            ) {
                Text(
                    text = "搜索",
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    text = "当前资源站：${state.sourceLabel}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = state.query,
                    onValueChange = viewModel::onQueryChange,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = {
                        Text(
                            if (state.sourceLabel == SourceId.ASMR_MOON.label) {
                                "作品名 / 社团 / 关键词 / 作品ID"
                            } else {
                                "作品名 / 社团 / 关键词 / 作品ID / RJ编号"
                            },
                            color = TextSecondary,
                        )
                    },
                    leadingIcon = {
                        Icon(Icons.Rounded.Search, contentDescription = null, tint = TextSecondary)
                    },
                    trailingIcon = {
                        if (state.query.isNotEmpty()) {
                            IconButton(onClick = { viewModel.onQueryChange("") }) {
                                Icon(Icons.Rounded.Close, contentDescription = "清空", tint = TextSecondary)
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(50),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(
                        onSearch = {
                            keyboard?.hide()
                            viewModel.submit()
                        },
                    ),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Coral,
                        unfocusedBorderColor = InkLine,
                        focusedContainerColor = InkCard,
                        unfocusedContainerColor = InkCard,
                        cursorColor = Coral,
                    ),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (state.sourceLabel == SourceId.ASMR_MOON.label) {
                        "多标签搜索：用空格分隔多个标签，结果需同时包含全部词（例：耳语 舔耳）\n输入纯数字时按作品ID直接查找"
                    } else {
                        "多标签搜索：用空格分隔多个标签，结果需同时包含全部词（例：耳语 舔耳）\n输入纯数字或 RJ 编号时按作品直接查找"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
            }

            when {
                state.loading && state.items.isEmpty() -> LoadingRow(modifier = Modifier.fillMaxWidth())
                state.error != null && state.items.isEmpty() -> ErrorPanel(
                    message = state.error.orEmpty(),
                    onRetry = { viewModel.submit() },
                )
                !state.searched -> RecentSearches(
                    recent = recent,
                    onPick = { viewModel.submit(it) },
                    onClear = viewModel::clearRecent,
                    contentPadding = contentPadding,
                )
                state.items.isEmpty() -> EmptyState(
                    icon = Icons.Rounded.Search,
                    title = "没有找到「${state.submittedQuery}」",
                    hint = when (state.sourceLabel) {
                        SourceId.ASMR_MOON.label ->
                            "若 Moon 提示人机验证，可切换网络或稍后重试"
                        SourceId.ASMR_HENTAI.label ->
                            "换个关键词，或检查 asmrhentai 站点连接"
                        else ->
                            "换个关键词，或确认接口服务能正常访问上游"
                    },
                )
                else -> {
                    Text(
                        text = if (state.totalCount > 0) {
                            "共 ${state.totalCount} 条结果"
                        } else {
                            "已加载 ${state.items.size} 条结果"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                    )
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(2),
                        state = gridState,
                        contentPadding = PaddingValues(
                            start = 16.dp,
                            end = 16.dp,
                            top = 4.dp,
                            bottom = contentPadding.calculateBottomPadding() + 16.dp,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(state.items, key = { it.id }) { work ->
                            WorkCard(
                                work = work,
                                onClick = { onOpenWork(work.id) },
                                blurNsfw = blurNsfw,
                                showSubtitle = true,
                            )
                        }
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            if (state.loadingMore) LoadingRow()
                            else if (state.endReached) {
                                Text(
                                    text = "已显示全部结果",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = TextSecondary,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 20.dp),
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                    val shouldLoadMore by remember {
                        derivedStateOf {
                            val info = gridState.layoutInfo
                            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
                            info.totalItemsCount > 0 && last >= info.totalItemsCount - 4
                        }
                    }
                    LaunchedEffect(shouldLoadMore) {
                        if (shouldLoadMore) viewModel.loadMore()
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecentSearches(
    recent: List<String>,
    onPick: (String) -> Unit,
    onClear: () -> Unit,
    contentPadding: PaddingValues,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp)
            .padding(bottom = contentPadding.calculateBottomPadding()),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "最近搜索",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.weight(1f),
            )
            if (recent.isNotEmpty()) {
                TextButton(onClick = onClear) {
                    Text("清空", color = TextSecondary)
                }
            }
        }
        if (recent.isEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = "输入关键词后回车，搜索会按当前资源站读取结果。",
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary,
            )
            Spacer(Modifier.height(20.dp))
            Text(
                text = "可以试试「癒し」「睡眠」「耳かき」这类标签词。",
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary,
                modifier = Modifier.clickable { onPick("癒し") },
            )
        } else {
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                recent.forEach { keyword ->
                    KeywordChip(keyword) { onPick(keyword) }
                }
            }
        }
    }
}

@Composable
private fun KeywordChip(keyword: String, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(50),
        color = Color(0x14FFFFFF),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = keyword,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}
