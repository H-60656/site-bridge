package com.asmr.player.ui.screens.home

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items as lazyRowItems
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FilterAlt
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.asmr.player.data.translate.MetaTranslationKind
import com.asmr.player.domain.SourceId
import com.asmr.player.ui.components.AmbientBackground
import com.asmr.player.ui.components.EmptyState
import com.asmr.player.ui.components.ErrorPanel
import com.asmr.player.ui.components.InlineErrorBar
import com.asmr.player.ui.components.LoadingRow
import com.asmr.player.ui.components.LocalMetaTranslations
import com.asmr.player.ui.components.SectionHeader
import com.asmr.player.ui.components.WorkCard
import com.asmr.player.ui.components.formatCount
import com.asmr.player.ui.components.translatedMeta
import com.asmr.player.ui.theme.Coral
import com.asmr.player.ui.theme.TextSecondary

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    blurNsfw: Boolean,
    onOpenWork: (Long) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenMoonVerify: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val gridState = rememberLazyGridState()
    val translations = LocalMetaTranslations.current
    val moonSource = state.sourceLabel == SourceId.ASMR_MOON.label

    LaunchedEffect(state.sortMode, state.hideNsfw, state.subtitleFilter) {
        gridState.scrollToItem(0)
    }

    LaunchedEffect(state.page, state.loading) {
        if (state.page == 1 && !state.loading && state.items.isNotEmpty()) {
            gridState.scrollToItem(0)
        }
    }

    AmbientBackground(modifier = modifier) {
        Column(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "夜间电台",
                            style = MaterialTheme.typography.displaySmall,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = if (state.totalCount > 0) {
                                "${state.sourceLabel} · 共 ${formatCount(state.totalCount)} 个作品"
                            } else if (state.items.isNotEmpty()) {
                                "${state.sourceLabel} · 已加载 ${state.items.size} 个作品"
                            } else {
                                "正在从 ${state.sourceLabel} 同步作品库…"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = TextSecondary,
                        )
                    }
                    IconButton(onClick = viewModel::refresh, enabled = !state.loading) {
                        if (state.loading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = Coral,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "刷新",
                                tint = TextSecondary,
                            )
                        }
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = "设置",
                            tint = TextSecondary,
                        )
                    }
                }
            }

            if (state.error != null && state.items.isNotEmpty()) {
                InlineErrorBar(
                    message = state.error.orEmpty(),
                    onRetry = viewModel::refresh,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                    actionLabel = if (moonSource) "验证 Moon" else null,
                    onAction = if (moonSource) onOpenMoonVerify else null,
                )
            }

            when {
                state.error != null && state.items.isEmpty() -> {
                    ErrorPanel(
                        message = state.error.orEmpty(),
                        onRetry = viewModel::refresh,
                        modifier = Modifier.fillMaxWidth(),
                        actionLabel = if (moonSource) "验证 Moon" else null,
                        onAction = if (moonSource) onOpenMoonVerify else null,
                    )
                }
                state.loading && state.items.isEmpty() -> {
                    LoadingRow(modifier = Modifier.fillMaxWidth())
                }
                state.items.isEmpty() -> {
                    EmptyState(
                        icon = Icons.Rounded.Refresh,
                        title = "暂时没有作品",
                        hint = when (state.sourceLabel) {
                            SourceId.ASMR_MOON.label ->
                                "ASMR Moon 需要先完成站点人机验证，完成后返回首页重试"
                            SourceId.ASMR_HENTAI.label ->
                                "检查网络连接，或稍后下拉刷新 asmrhentai 站点"
                            else ->
                                "确认接口服务器已启动，然后下拉刷新"
                        },
                        actionLabel = if (moonSource) "验证 Moon" else "重新加载",
                        onAction = if (moonSource) onOpenMoonVerify else viewModel::refresh,
                    )
                }
                else -> {
                    val recommended = remember(state.recommended, state.hideNsfw, state.subtitleFilter) {
                        state.recommended
                            .filter { work ->
                                (!state.hideNsfw || !work.nsfw) && when (state.subtitleFilter) {
                                    HomeSort.SUBTITLE_ONLY -> work.hasSubtitle
                                    HomeSort.SUBTITLE_NONE -> !work.hasSubtitle
                                    else -> true
                                }
                            }
                            .distinctBy { it.id }
                    }
                    val recommendedIds = remember(recommended) { recommended.map { it.id }.toSet() }
                    val shown = remember(
                        state.items,
                        state.sortMode,
                        state.hideNsfw,
                        state.subtitleFilter,
                        recommendedIds,
                        translations,
                    ) {
                        HomeSort.visible(
                            items = state.items,
                            mode = state.sortMode,
                            hideNsfw = state.hideNsfw,
                            recommendedIds = recommendedIds,
                            subtitleFilter = state.subtitleFilter,
                            titleOf = { work ->
                                translations.translatedMeta(MetaTranslationKind.WORK_TITLE, work.title)
                            },
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf("默认", "标题", "时长", "评分").forEachIndexed { index, label ->
                            FilterChip(
                                selected = state.sortMode == index,
                                onClick = { viewModel.setSortMode(index) },
                                label = { Text(label) },
                            )
                        }
                        FilterChip(
                            selected = state.hideNsfw,
                            onClick = { viewModel.setHideNsfw(!state.hideNsfw) },
                            label = { Text("隐藏敏感") },
                        )
                        FilterChip(
                            selected = state.subtitleFilter == HomeSort.SUBTITLE_ALL,
                            onClick = { viewModel.setSubtitleFilter(HomeSort.SUBTITLE_ALL) },
                            label = { Text("全部字幕") },
                        )
                        FilterChip(
                            selected = state.subtitleFilter == HomeSort.SUBTITLE_ONLY,
                            onClick = {
                                viewModel.setSubtitleFilter(
                                    if (state.subtitleFilter == HomeSort.SUBTITLE_ONLY) {
                                        HomeSort.SUBTITLE_ALL
                                    } else {
                                        HomeSort.SUBTITLE_ONLY
                                    },
                                )
                            },
                            label = { Text("有字幕") },
                        )
                        FilterChip(
                            selected = state.subtitleFilter == HomeSort.SUBTITLE_NONE,
                            onClick = {
                                viewModel.setSubtitleFilter(
                                    if (state.subtitleFilter == HomeSort.SUBTITLE_NONE) {
                                        HomeSort.SUBTITLE_ALL
                                    } else {
                                        HomeSort.SUBTITLE_NONE
                                    },
                                )
                            },
                            label = { Text("无字幕") },
                        )
                    }
                    PullToRefreshBox(
                        isRefreshing = state.loading,
                        onRefresh = viewModel::refresh,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    ) {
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
                            if (recommended.isNotEmpty()) {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    RecommendationSection(
                                        works = recommended,
                                        blurNsfw = blurNsfw,
                                        onOpenWork = onOpenWork,
                                    )
                                }
                            }
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                SectionHeader(
                                    title = "全部作品",
                                    subtitle = if (state.totalCount > 0) {
                                        "${state.sourceLabel} · 共 ${formatCount(state.totalCount)} 个作品"
                                    } else {
                                        "已加载 ${formatCount(shown.size)} 个作品"
                                    },
                                    modifier = Modifier.padding(top = if (recommended.isNotEmpty()) 2.dp else 0.dp),
                                )
                            }
                            if (shown.isEmpty()) {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    EmptyState(
                                        icon = Icons.Rounded.FilterAlt,
                                        title = "没有符合筛选的作品",
                                        hint = "试试关闭隐藏敏感或切换字幕筛选",
                                        actionLabel = "清除筛选",
                                        onAction = {
                                            viewModel.setHideNsfw(false)
                                            viewModel.setSubtitleFilter(HomeSort.SUBTITLE_ALL)
                                        },
                                    )
                                }
                            }
                            items(shown, key = { it.id }) { work ->
                                WorkCard(
                                    work = work,
                                    onClick = { onOpenWork(work.id) },
                                    blurNsfw = blurNsfw,
                                    showSubtitle = true,
                                )
                            }
                            if (state.loadingMore || (state.endReached && shown.isNotEmpty())) {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    if (state.loadingMore) {
                                        LoadingRow()
                                    } else {
                                        Text(
                                            text = "已经到底了 · 打开搜索试试别的关键词",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = TextSecondary,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 20.dp),
                                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    LoadMoreEffect(gridState = gridState, onLoadMore = viewModel::loadMore)
                }
            }
        }
    }
}

@Composable
private fun RecommendationSection(
    works: List<com.asmr.player.domain.WorkItem>,
    blurNsfw: Boolean,
    onOpenWork: (Long) -> Unit,
) {
    Column {
        SectionHeader(
            title = "为你推荐",
            subtitle = "来自当前资源源的精选作品",
        )
        Spacer(Modifier.height(10.dp))
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(end = 4.dp),
        ) {
            lazyRowItems(works, key = { it.id }) { work ->
                WorkCard(
                    work = work,
                    onClick = { onOpenWork(work.id) },
                    blurNsfw = blurNsfw,
                    showSubtitle = true,
                    modifier = Modifier.width(160.dp),
                )
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun LoadMoreEffect(
    gridState: LazyGridState,
    onLoadMore: () -> Unit,
) {
    val shouldLoadMore by remember {
        derivedStateOf {
            val info = gridState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            info.totalItemsCount > 0 && lastVisible >= info.totalItemsCount - 4
        }
    }
    LaunchedEffect(shouldLoadMore) {
        if (shouldLoadMore) onLoadMore()
    }
}
