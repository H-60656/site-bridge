package com.asmr.player.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.asmr.player.data.local.FavoriteStatus
import com.asmr.player.data.local.TrackBookmark
import com.asmr.player.ui.LocalApp
import kotlinx.coroutines.launch
import com.asmr.player.player.PlayerUiState
import com.asmr.player.player.SleepState
import com.asmr.player.ui.components.CoverImage
import com.asmr.player.ui.components.coverSource
import com.asmr.player.ui.components.formatMillis
import com.asmr.player.ui.theme.Coral
import com.asmr.player.ui.theme.Ink
import com.asmr.player.ui.theme.InkCard
import com.asmr.player.player.LanguageVersionAdvisor
import com.asmr.player.ui.theme.TextSecondary
import com.asmr.player.util.formatSpeed

private enum class PlayerSheet { SPEED, SLEEP, QUEUE, SCRIPT, AB, BOOKMARKS }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PlayerScreen(
    viewModel: PlayerViewModel,
    sleepFade: Boolean,
    floatingLyrics: Boolean,
    subtitleSize: Float,
    subtitleAlpha: Float,
    subtitleColor: Int = 0xFFF3EC,
    maskSensitive: Boolean = false,
    onBack: () -> Unit,
    onOpenWork: (Long) -> Unit = {},
    onSearch: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val state by viewModel.playerState.collectAsStateWithLifecycle()
    val sleep by viewModel.sleepState.collectAsStateWithLifecycle()
    val scriptState by viewModel.script.collectAsStateWithLifecycle()
    val subtitleTimingOffset by viewModel.subtitleTimingOffset.collectAsStateWithLifecycle()
    val scriptOptions by viewModel.options.collectAsStateWithLifecycle()
    val bookmarks by viewModel.bookmarkState.collectAsStateWithLifecycle(emptyList())
    val hasScriptCandidates = state.scripts.isNotEmpty()
    val hasLoadedScript = scriptState.text.isNotBlank()
    val hasScript = hasScriptCandidates || hasLoadedScript
    val languageRecommendation by viewModel.languageRecommendation.collectAsStateWithLifecycle()
    val library = LocalApp.current.library
    val favorites by library.favorites.collectAsStateWithLifecycle(emptyList())
    val scope = rememberCoroutineScope()
    var sheet by remember { mutableStateOf<PlayerSheet?>(null) }
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }

    val position = if (dragging) dragValue else state.positionMs.toFloat()
    val duration = state.durationMs.coerceAtLeast(1L)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Ink),
    ) {
        CoverImage(
            path = coverSource(state.coverPath, state.workId),
            modifier = Modifier.fillMaxSize(),
            corner = 0,
            blur = maskSensitive && state.nsfw,
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color(0x330D0E11),
                        0.45f to Color(0xB30D0E11),
                        0.8f to Color(0xE60D0E11),
                        1f to Ink,
                    ),
                ),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.Rounded.KeyboardArrowDown,
                        contentDescription = "收起",
                        tint = TextSecondary,
                    )
                }
                Text(
                    text = "正在播放",
                    style = MaterialTheme.typography.labelLarge,
                    color = TextSecondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = { if (hasScript) sheet = PlayerSheet.SCRIPT },
                    enabled = hasScript,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ClosedCaption,
                        contentDescription = "字幕",
                        tint = if (hasScript) TextSecondary else Color(0x33FFFFFF),
                    )
                }
                IconButton(onClick = { sheet = PlayerSheet.QUEUE }) {
                    Icon(
                        imageVector = Icons.Rounded.QueueMusic,
                        contentDescription = "播放队列",
                        tint = TextSecondary,
                    )
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                CoverImage(
                    path = coverSource(state.coverPath, state.workId),
                    modifier = Modifier
                        .fillMaxWidth(0.86f)
                        .aspectRatio(1f)
                        .align(Alignment.CenterHorizontally),
                    corner = 28,
                    blur = maskSensitive && state.nsfw,
                )

                Text(
                    text = state.title.ifBlank { "还没有在播放的内容" },
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = state.artist.ifBlank { "从作品页选择一条音轨" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                if (scriptState.translating) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0x1FC8A46A),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(17.dp),
                                color = Coral,
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(9.dp))
                            Column {
                                Text(
                                    text = "翻译字幕中…",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = Color(0xFFE8D3A8),
                                )
                                Text(
                                    text = translationStatusText(scriptState),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextSecondary,
                                )
                            }
                        }
                    }
                }

                val rawWorkTitle = state.sourceWorkTitle.ifBlank { state.artist }
                if (languageRecommendation == null && rawWorkTitle.isNotBlank()) {
                    val key = LanguageVersionAdvisor.searchKey(rawWorkTitle)
                    if (key.length >= 2) {
                        Spacer(Modifier.height(10.dp))
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = Color(0x14FFFFFF),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSearch(key) },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "查找其他语言版本：$key",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = TextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = "搜索",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = Coral,
                                )
                            }
                        }
                    }
                }

                languageRecommendation?.let { rec ->
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0x1FC8A46A),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenWork(rec.workId) },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "发现${rec.language}版：${rec.title}",
                                style = MaterialTheme.typography.labelMedium,
                                color = Color(0xFFE8D3A8),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "去看看",
                                style = MaterialTheme.typography.labelMedium,
                                color = Coral,
                            )
                        }
                    }
                }

                // 播放失败（取流 403/断流/解码失败）时给出可见反馈，否则用户只会看到"卡住不动"。
                if (state.error != null) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0x33FF6B57),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "播放失败：${state.error}",
                                style = MaterialTheme.typography.labelMedium,
                                color = Color(0xFFFFD9D2),
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "知道了",
                                style = MaterialTheme.typography.labelMedium,
                                color = Color(0xFFFF9E80),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { viewModel.clearError() }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
                Slider(
                    value = position.coerceIn(0f, duration.toFloat()),
                    onValueChange = {
                        dragging = true
                        dragValue = it
                    },
                    onValueChangeFinished = {
                        viewModel.seekTo(dragValue.toLong())
                        dragging = false
                    },
                    valueRange = 0f..duration.toFloat(),
                    colors = SliderDefaults.colors(
                        thumbColor = Coral,
                        activeTrackColor = Coral,
                        inactiveTrackColor = Color(0x33FFFFFF),
                    ),
                )
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = formatMillis(position.toLong()),
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = formatMillis(state.durationMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary,
                    )
                }

                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = viewModel::toggleShuffle) {
                        Icon(
                            imageVector = Icons.Rounded.Shuffle,
                            contentDescription = "随机播放",
                            tint = if (state.shuffle) Coral else TextSecondary,
                        )
                    }
                    IconButton(onClick = viewModel::previous) {
                        Icon(
                            imageVector = Icons.Rounded.SkipPrevious,
                            contentDescription = "上一首",
                            tint = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                    Surface(
                        shape = CircleShape,
                        color = Coral,
                        modifier = Modifier
                            .size(74.dp)
                            .clickable { viewModel.toggle() },
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (state.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = "播放或暂停",
                                tint = Color(0xFF3A1106),
                                modifier = Modifier.size(38.dp),
                            )
                        }
                    }
                    IconButton(onClick = viewModel::next) {
                        Icon(
                            imageVector = Icons.Rounded.SkipNext,
                            contentDescription = "下一首",
                            tint = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                    IconButton(onClick = viewModel::cycleRepeat) {
                        Icon(
                            imageVector = if (state.repeatMode == 1) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
                            contentDescription = "循环模式",
                            tint = if (state.repeatMode != 0) Coral else TextSecondary,
                        )
                    }
                }

                if (floatingLyrics) {
                    val lyricCues = remember(scriptState.text) { ScriptParser.parse(scriptState.text) }
                    val lyric = remember(lyricCues, state.positionMs, subtitleTimingOffset) {
                        SubtitleTimeline.activeCue(lyricCues, state.positionMs, subtitleTimingOffset)?.text
                    }
                    if (!lyric.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            // 底色必须是完全不透明的基准色再乘 alpha，否则会叠乘出
                            // 约 8% 的不透明度，"背景不透明度"设置形同虚设。
                            color = Color(0xFF120E10).copy(alpha = subtitleAlpha.coerceIn(0f, 1f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { sheet = PlayerSheet.SCRIPT },
                        ) {
                            Text(
                                text = lyric,
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    fontSize = subtitleSize.sp,
                                    shadow = subtitleShadow(subtitleColor),
                                ),
                                color = Color(subtitleColor or 0xFF000000.toInt()),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            )
                        }
                    }
                }

            }
            Spacer(Modifier.height(18.dp))
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PlayerPill(
                    text = formatSpeed(state.speed),
                    onClick = { sheet = PlayerSheet.SPEED },
                )
                PlayerPill(
                    text = if (state.abLoopActive) {
                        "A-B ${formatMillis(state.abStartMs)}–${formatMillis(state.abEndMs)}"
                    } else {
                        "A-B 循环"
                    },
                    icon = Icons.Rounded.Repeat,
                    active = state.abLoopActive,
                    onClick = { sheet = PlayerSheet.AB },
                )
                PlayerPill(
                    text = if (bookmarks.isEmpty()) "书签" else "书签 ${bookmarks.size}",
                    icon = Icons.Rounded.Bookmark,
                    active = bookmarks.isNotEmpty(),
                    onClick = { sheet = PlayerSheet.BOOKMARKS },
                )
                PlayerPill(
                    text = if (sleep.active) sleepLabel(sleep) else "睡眠定时",
                    icon = Icons.Rounded.Bedtime,
                    active = sleep.active,
                    onClick = { sheet = PlayerSheet.SLEEP },
                )
                PlayerPill(
                    text = when {
                        scriptState.translating -> "翻译中"
                        scriptState.loading -> "字幕加载中"
                        hasLoadedScript -> "有字幕"
                        hasScriptCandidates -> "字幕不可用"
                        else -> "无字幕"
                    },
                    icon = Icons.Rounded.ClosedCaption,
                    active = hasLoadedScript || scriptState.loading,
                    onClick = { if (hasScript) sheet = PlayerSheet.SCRIPT },
                )
                PlayerPill(
                    text = "${state.queue.size} 首队列",
                    onClick = { sheet = PlayerSheet.QUEUE },
                )
                val hallEntity = favorites.firstOrNull {
                    it.workId == state.workId && it.status == FavoriteStatus.DONE
                }
                if (hallEntity != null) {
                    PlayerPill(
                        text = if (hallEntity.hall) "已入殿堂" else "加入殿堂",
                        icon = Icons.Rounded.Star,
                        active = hallEntity.hall,
                        onClick = {
                            scope.launch {
                                library.setHall(hallEntity.workId, !hallEntity.hall)
                            }
                        },
                    )
                }
            }
        }
    }

    when (sheet) {
        PlayerSheet.AB -> AbLoopSheet(
            state = state,
            positionMs = state.positionMs,
            onMarkStart = viewModel::markAbStart,
            onMarkEnd = viewModel::markAbEnd,
            onClear = viewModel::clearAbLoop,
            onDismiss = { sheet = null },
        )
        PlayerSheet.BOOKMARKS -> BookmarkSheet(
            bookmarks = bookmarks,
            positionMs = state.positionMs,
            abLoopActive = state.abLoopActive,
            onAdd = viewModel::addBookmark,
            onSeek = {
                viewModel.seekBookmark(it)
                sheet = null
            },
            onRemove = viewModel::removeBookmark,
            onDismiss = { sheet = null },
        )
        PlayerSheet.SPEED -> SpeedSheet(
            current = state.speed,
            onSelect = {
                viewModel.setSpeed(it)
                sheet = null
            },
            onDismiss = { sheet = null },
        )
        PlayerSheet.SLEEP -> SleepSheet(
            sleep = sleep,
            fadeOut = sleepFade,
            onCountdown = { minutes, fade ->
                viewModel.startSleepCountdown(minutes, fade)
                sheet = null
            },
            onAfterTrack = { fade ->
                viewModel.startSleepAfterTrack(fade)
                sheet = null
            },
            onCancel = {
                viewModel.cancelSleep()
                sheet = null
            },
            onDismiss = { sheet = null },
        )
        PlayerSheet.SCRIPT -> ScriptSheet(
            state = scriptState,
            positionMs = state.positionMs,
            abLoopActive = state.abLoopActive,
            subtitleTimingOffset = subtitleTimingOffset,
            subtitleSize = subtitleSize,
            subtitleAlpha = subtitleAlpha,
            subtitleColor = subtitleColor,
            options = scriptOptions,
            onSelectScript = viewModel::selectScript,
            onSeek = { cueStart ->
                viewModel.seekTo((cueStart - subtitleTimingOffset).coerceAtLeast(0L))
            },
            onRetry = viewModel::retryScript,
            onOffset = { viewModel.adjustSubtitleTimingOffset(it) },
            onSize = { viewModel.adjustSubtitleSize(it) },
            onAlpha = { viewModel.adjustSubtitleAlpha(it) },
            onDismiss = { sheet = null },
        )
        PlayerSheet.QUEUE -> QueueSheet(
            state = state,
            onSelect = {
                viewModel.jumpToQueue(it)
                sheet = null
            },
            onMove = viewModel::moveQueueItem,
            onRemove = viewModel::removeQueueItem,
            onClearOthers = viewModel::clearQueueExceptCurrent,
            onDismiss = { sheet = null },
        )
        null -> Unit
    }
}

@Composable
private fun PlayerPill(
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    active: Boolean = false,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = if (active) Coral.copy(alpha = 0.16f) else Color(0x0FFFFFFF),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (active) Coral else TextSecondary,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                color = if (active) Coral else TextSecondary,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BookmarkSheet(
    bookmarks: List<TrackBookmark>,
    positionMs: Long,
    abLoopActive: Boolean,
    onAdd: () -> Unit,
    onSeek: (TrackBookmark) -> Unit,
    onRemove: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Ink,
    ) {
        Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
            Text(
                text = "书签",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "记录值得回听的段落。书签只保存时间点，不复制音频。",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
            )
            if (abLoopActive) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "A-B 循环生效中：跳转到区间外的书签会在下一次检查时被拉回 A 点。",
                    style = MaterialTheme.typography.labelSmall,
                    color = Coral,
                )
            }
            Spacer(Modifier.height(10.dp))
            SubtitleChip("添加书签 · ${formatMillis(positionMs)}") { onAdd() }
            Spacer(Modifier.height(10.dp))
            if (bookmarks.isEmpty()) {
                Text(
                    text = "当前音轨还没有书签。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                )
            } else {
                LazyColumn(modifier = Modifier.height(420.dp)) {
                    itemsIndexed(bookmarks) { _, bookmark ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSeek(bookmark) }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = formatMillis(bookmark.positionMs),
                                style = MaterialTheme.typography.labelLarge,
                                color = Coral,
                                modifier = Modifier.width(76.dp),
                            )
                            Text(
                                text = bookmark.label.ifBlank { "书签" },
                                style = MaterialTheme.typography.bodyMedium,
                                color = TextSecondary,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(onClick = { onRemove(bookmark.createdAt) }) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = "删除书签",
                                    tint = TextSecondary,
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AbLoopSheet(
    state: PlayerUiState,
    positionMs: Long,
    onMarkStart: () -> Unit,
    onMarkEnd: () -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Ink,
    ) {
        Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
            Text(
                text = "A-B 循环",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "把一段触发音或耳语反复播放。B 必须晚于 A 至少 1 秒，切歌后会自动关闭。",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
            )
            Spacer(Modifier.height(14.dp))
            Text(
                text = "当前 ${formatMillis(positionMs)}",
                style = MaterialTheme.typography.labelLarge,
                color = Coral,
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = InkCard,
                    modifier = Modifier.weight(1f),
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("A 起点", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                        Text(
                            text = if (state.abStartMs >= 0) formatMillis(state.abStartMs) else "未设置",
                            style = MaterialTheme.typography.titleMedium,
                            color = if (state.abStartMs >= 0) Coral else TextSecondary,
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = InkCard,
                    modifier = Modifier.weight(1f),
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("B 终点", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                        Text(
                            text = if (state.abEndMs >= 0) formatMillis(state.abEndMs) else "未设置",
                            style = MaterialTheme.typography.titleMedium,
                            color = if (state.abEndMs >= 0) Coral else TextSecondary,
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = onMarkStart, enabled = state.durationMs > 0) {
                    Text("A = 当前")
                }
                TextButton(
                    onClick = onMarkEnd,
                    enabled = state.abStartMs >= 0 && state.durationMs > 0,
                ) {
                    Text("B = 当前")
                }
                if (state.abStartMs >= 0) {
                    TextButton(onClick = onClear) {
                        Text("清除", color = TextSecondary)
                    }
                }
            }
            Text(
                text = if (state.abLoopActive) {
                    "循环中 ${formatMillis(state.abStartMs)} – ${formatMillis(state.abEndMs)}"
                } else {
                    "先播放到起点，点“A = 当前”；再播放到终点，点“B = 当前”。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (state.abLoopActive) Coral else TextSecondary,
            )
            Spacer(Modifier.height(20.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SpeedSheet(
    current: Float,
    onSelect: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = InkCard,
    ) {
        Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
            Text(
                text = "播放速度",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.height(8.dp))
            listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f).forEach { speed ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelect(speed) }
                        .padding(vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = formatSpeed(speed),
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (speed == current) Coral else MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.weight(1f),
                    )
                    if (speed == current) {
                        Text("当前", style = MaterialTheme.typography.labelSmall, color = Coral)
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SleepSheet(
    sleep: SleepState,
    fadeOut: Boolean,
    onCountdown: (Int, Boolean) -> Unit,
    onAfterTrack: (Boolean) -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var fade by remember { mutableStateOf(fadeOut) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = InkCard,
    ) {
        Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
            Text(
                text = "睡眠定时",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = if (sleep.active) {
                    if (sleep.untilTrackEnd) "将在当前音轨播完后停止" else "剩余 ${formatMillis(sleep.remainingMs)}"
                } else {
                    "到点后自动暂停，适合伴睡收听"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary,
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { fade = !fade }
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "结束前渐进降低音量",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f),
                )
                androidx.compose.material3.Switch(
                    checked = fade,
                    onCheckedChange = { fade = it },
                )
            }
            listOf(15, 30, 45, 60).forEach { minutes ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onCountdown(minutes, fade) }
                        .padding(vertical = 14.dp),
                ) {
                    Text(
                        text = "$minutes 分钟",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onAfterTrack(fade) }
                    .padding(vertical = 14.dp),
            ) {
                Text(
                    text = "播完当前音轨后停止",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
            }
            if (sleep.active) {
                TextButton(onClick = onCancel) {
                    Text("取消定时", color = Coral)
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QueueSheet(
    state: PlayerUiState,
    onSelect: (Int) -> Unit,
    onMove: (Int, Int) -> Unit,
    onRemove: (Int) -> Unit,
    onClearOthers: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = InkCard,
    ) {
        Column(modifier = Modifier.padding(horizontal = 20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "播放队列",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onClearOthers, enabled = state.queue.size > 1) {
                    Text(
                        "清空其他",
                        color = if (state.queue.size > 1) Coral else TextSecondary,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                Text(
                    text = "${state.queue.size} 首",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                )
            }
            Spacer(Modifier.height(8.dp))
            if (state.queue.isEmpty()) {
                Text(
                    text = "队列为空，从作品页的音轨右侧加入队列",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
            }
            LazyColumn(modifier = Modifier.height(420.dp)) {
                itemsIndexed(state.queue, key = { index, entry -> "${entry.mediaId}#$index" }) { index, entry ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onSelect(index) }
                            .background(if (entry.isCurrent) Color(0x14FF9E80) else Color.Transparent)
                            .padding(start = 10.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = (index + 1).toString().padStart(2, '0'),
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary,
                            modifier = Modifier.width(28.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = entry.title.ifBlank { "音轨" },
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (entry.isCurrent) Coral else MaterialTheme.colorScheme.onBackground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (entry.isCurrent) "${entry.artist} · 正在播放" else entry.artist,
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(
                            onClick = { onMove(index, index - 1) },
                            enabled = index > 0,
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.KeyboardArrowUp,
                                contentDescription = "上移",
                                tint = if (index > 0) TextSecondary else Color(0x33FFFFFF),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        IconButton(
                            onClick = { onMove(index, index + 1) },
                            enabled = index < state.queue.lastIndex,
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.KeyboardArrowDown,
                                contentDescription = "下移",
                                tint = if (index < state.queue.lastIndex) TextSecondary else Color(0x33FFFFFF),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        IconButton(
                            onClick = { onRemove(index) },
                            enabled = !entry.isCurrent,
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteOutline,
                                contentDescription = "移出队列",
                                tint = if (entry.isCurrent) Color(0x33FFFFFF) else TextSecondary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SubtitleChip(text: String, active: Boolean = false, onClick: () -> Unit) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = Coral,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) Coral.copy(alpha = 0.18f) else InkCard)
            .border(
                width = 1.dp,
                color = if (active) Coral.copy(alpha = 0.6f) else Color.Transparent,
                shape = RoundedCornerShape(10.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

private fun subtitleShadow(color: Int): Shadow {
    val argb = color or 0xFF000000.toInt()
    val red = (argb shr 16 and 0xFF) / 255f
    val green = (argb shr 8 and 0xFF) / 255f
    val blue = (argb and 0xFF) / 255f
    val luminance = red * 0.299f + green * 0.587f + blue * 0.114f
    val outline = if (luminance < 0.35f) Color.White else Color.Black
    return Shadow(color = outline.copy(alpha = 0.55f), blurRadius = 6f)
}

private fun sleepLabel(sleep: SleepState): String =
    if (sleep.untilTrackEnd) "播完停止" else "剩余 ${formatMillis(sleep.remainingMs)}"

private fun translationStatusText(state: ScriptUiState): String {
    val progress = if (state.translationTotal > 0) {
        "${state.translationDone}/${state.translationTotal} 句 · "
    } else {
        ""
    }
    val eta = when {
        state.translationEtaMs <= 0L -> "即将完成"
        state.translationEtaMs < 1_000L -> "预计不到 1 秒"
        state.translationEtaMs < 60_000L -> "预计约 ${(state.translationEtaMs + 999L) / 1_000L} 秒"
        else -> "预计约 ${(state.translationEtaMs + 59_999L) / 60_000L} 分钟"
    }
    return "$progress$eta"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScriptSheet(
    state: ScriptUiState,
    positionMs: Long,
    abLoopActive: Boolean,
    subtitleTimingOffset: Int,
    subtitleSize: Float,
    subtitleAlpha: Float,
    subtitleColor: Int,
    options: List<ScriptOption>,
    onSelectScript: (String) -> Unit,
    onSeek: (Long) -> Unit,
    onRetry: () -> Unit,
    onOffset: (Int) -> Unit,
    onSize: (Float) -> Unit,
    onAlpha: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val cues = remember(state.text) { ScriptParser.parse(state.text) }
    val listState = rememberLazyListState()
    val current = remember(cues, positionMs, subtitleTimingOffset) {
        SubtitleTimeline.activeIndex(cues, positionMs, subtitleTimingOffset)
    }
    var follow by remember { mutableStateOf(true) }
    val plainText = remember(state.text, state.language) {
        if (state.language.startsWith("日文") || state.language.startsWith("英文")) {
            state.text
        } else {
            ChineseScript.toSimplified(state.text)
        }
    }

    LaunchedEffect(current, follow) {
        if (follow && current >= 0) listState.animateScrollToItem(current)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Ink,
    ) {
        Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
            Text(
                text = when {
                    state.language.isBlank() && state.loading -> "字幕 · 加载中"
                    state.language.isBlank() -> "字幕"
                    else -> "字幕 · ${state.language}"
                },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
            )
            if (options.size > 1) {
                Spacer(Modifier.height(8.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(options.size) { index ->
                        val option = options[index]
                        SubtitleChip(option.label, active = option.selected) { onSelectScript(option.url) }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SubtitleChip("−1s") { onOffset(-1_000) }
                SubtitleChip("−0.2s") { onOffset(-200) }
                Text(
                    text = "偏移 ${subtitleTimingOffset}ms\n正数提前 · 负数延后",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                    modifier = Modifier.weight(1f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                SubtitleChip("+0.2s") { onOffset(200) }
                SubtitleChip("+1s") { onOffset(1_000) }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SubtitleChip("字号−") { onSize(-1f) }
                SubtitleChip("字号+") { onSize(1f) }
                SubtitleChip("透明−") { onAlpha(-0.1f) }
                SubtitleChip("透明+") { onAlpha(0.1f) }
            }
            Text(
                text = "样式预览",
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary,
            )
            Spacer(Modifier.height(4.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Color(0xFF120E10).copy(alpha = subtitleAlpha.coerceIn(0.2f, 1f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = cues.getOrNull(current)?.text
                        ?: cues.firstOrNull()?.text
                        ?: "字幕样式预览",
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = subtitleSize.sp,
                        shadow = subtitleShadow(subtitleColor),
                    ),
                    color = Color(subtitleColor or 0xFF000000.toInt()),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SubtitleChip(if (follow) "跟随播放：开" else "跟随播放：关") { follow = !follow }
                Text(
                    text = "关闭后可自由浏览，不再自动跳到当前句",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                    modifier = Modifier.weight(1f),
                )
            }
            if (abLoopActive) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "A-B 循环生效中：点击区间外的字幕会在下一次检查时被拉回 A 点。",
                    style = MaterialTheme.typography.labelSmall,
                    color = Coral,
                )
            }
            Spacer(Modifier.height(8.dp))
            when {
                state.loading -> Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = Coral)
                }
                state.error != null -> Column {
                    Text(
                        text = state.error,
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                    )
                    Spacer(Modifier.height(12.dp))
                    SubtitleChip("重试") { onRetry() }
                }
                cues.isNotEmpty() -> LazyColumn(
                    state = listState,
                    modifier = Modifier.height(360.dp),
                ) {
                    itemsIndexed(cues) { index, cue ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSeek(cue.startMs) }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Text(
                                text = formatMillis(cue.startMs),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (index == current) Coral else TextSecondary,
                                modifier = Modifier.width(64.dp),
                            )
                            Text(
                                text = cue.text,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (index == current) Coral else TextSecondary,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                state.text.isNotBlank() -> Text(
                    text = plainText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                    modifier = Modifier
                        .height(360.dp)
                        .verticalScroll(rememberScrollState()),
                )
                else -> Text(
                    text = "这条音轨没有附带字幕",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                )
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}
