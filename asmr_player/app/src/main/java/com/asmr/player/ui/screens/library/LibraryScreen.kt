package com.asmr.player.ui.screens.library

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Refresh
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import com.asmr.player.ui.theme.Ink
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.asmr.player.data.local.DownloadEntity
import com.asmr.player.data.local.FavoriteStatus
import com.asmr.player.data.local.DownloadState
import com.asmr.player.data.translate.MetaTranslationKind
import com.asmr.player.data.local.FavoriteEntity
import com.asmr.player.data.local.HistoryEntity
import com.asmr.player.ui.components.AmbientBackground
import com.asmr.player.ui.components.CoverImage
import com.asmr.player.ui.components.EmptyState
import com.asmr.player.ui.components.LocalMetaTranslations
import com.asmr.player.ui.components.OriginalLanguageNote
import com.asmr.player.ui.components.SubtitleBadge
import com.asmr.player.ui.components.translatedMeta
import com.asmr.player.ui.components.formatMillis
import com.asmr.player.util.formatSize
import com.asmr.player.ui.theme.Coral
import com.asmr.player.ui.theme.TextSecondary

@Composable
fun LibraryScreen(
    viewModel: LibraryViewModel,
    contentPadding: PaddingValues,
    onOpenWork: (Long) -> Unit,
    onOpenPlayer: () -> Unit,
    blurNsfw: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val favorites by viewModel.favorites.collectAsStateWithLifecycle()
    val history by viewModel.history.collectAsStateWithLifecycle()
    val downloads by viewModel.downloads.collectAsStateWithLifecycle()
    var showTasks by remember { mutableStateOf(false) }
    var projectPendingDelete by remember { mutableStateOf<DownloadProject?>(null) }
    var favoriteFilter by remember { mutableStateOf<Int?>(null) }
    val downloadProjects by viewModel.downloadProjects.collectAsStateWithLifecycle()
    val cacheStatus by viewModel.cacheStatus.collectAsStateWithLifecycle()
    val downloadedBytes by viewModel.downloadedBytes.collectAsStateWithLifecycle()
    val tab by viewModel.tab.collectAsStateWithLifecycle()
    val localImported by viewModel.localImported.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scanPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_AUDIO
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }
    val scanLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) viewModel.scanLocal(context)
    }

    AmbientBackground(modifier = modifier) {
        Column(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 10.dp),
            ) {
                Text(
                    text = "音乐库",
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = when (tab) {
                        2 -> "离线空间 ${formatSize(downloadedBytes)}"
                        3 -> "殿堂 ${favorites.count { it.hall }} 部 · 来自看完的收藏"
                        else -> "收藏 ${favorites.size} · 记录 ${history.size} · 离线 ${downloads.count { it.state == DownloadState.DONE }}"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LibraryTab("收藏", tab == 0) { viewModel.selectTab(0) }
                LibraryTab("历史", tab == 1) { viewModel.selectTab(1) }
                LibraryTab("下载", tab == 2) { viewModel.selectTab(2) }
                LibraryTab("殿堂", tab == 3) { viewModel.selectTab(3) }
            }

            Spacer(Modifier.height(8.dp))

            val bottom = contentPadding.calculateBottomPadding() + 16.dp
            when (tab) {
                0 -> {
                    if (favorites.isEmpty()) {
                        EmptyState(
                            icon = Icons.Rounded.FavoriteBorder,
                            title = "还没有收藏",
                            hint = "在作品详情页点心形，选想看 / 在看 / 看完",
                        )
                    } else {
                        val shown = if (favoriteFilter == null) favorites
                        else favorites.filter { it.status == favoriteFilter }
                        Column {
                            FavoriteFilterRow(
                                favorites = favorites,
                                selected = favoriteFilter,
                                onSelect = { favoriteFilter = it },
                            )
                            if (shown.isEmpty()) {
                                EmptyState(
                                    icon = Icons.Rounded.FavoriteBorder,
                                    title = "该分组暂无作品",
                                    hint = "切换上方分组，或给作品设置状态",
                                )
                            } else {
                                LazyColumn(contentPadding = PaddingValues(bottom = bottom)) {
                                    items(shown, key = { it.workId }) { entity ->
                                        FavoriteRow(
                                            entity = entity,
                                            maskNsfw = blurNsfw,
                                            onOpen = { onOpenWork(entity.workId) },
                                            onPlay = { viewModel.playFavorite(entity) },
                                            onSetStatus = { viewModel.setFavoriteStatus(entity.workId, it) },
                                            onRemove = { viewModel.removeFavorite(entity.workId) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                1 -> {
                    if (history.isEmpty()) {
                        EmptyState(
                            icon = Icons.Rounded.History,
                            title = "还没有播放记录",
                            hint = "播过的音轨会自动记下位置，下次从这里接着听",
                        )
                    } else {
                        LazyColumn(contentPadding = PaddingValues(bottom = bottom)) {
                            item {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 20.dp),
                                ) {
                                    Text(
                                        text = "按最近播放排序",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = TextSecondary,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(onClick = viewModel::clearHistory) {
                                        Text("清空", color = TextSecondary)
                                    }
                                }
                            }
                            items(history, key = { it.trackHash }) { entity ->
                                HistoryRow(
                                    entity = entity,
                                    maskNsfw = blurNsfw,
                                    onPlay = { viewModel.playHistory(entity) },
                                    onOpen = { onOpenWork(entity.workId) },
                                    onRemove = { viewModel.removeHistory(entity.workId) },
                                )
                            }
                        }
                    }
                }
                3 -> {
                    val hallWorks = favorites.filter { it.hall }
                    if (hallWorks.isEmpty()) {
                        EmptyState(
                            icon = Icons.Rounded.Star,
                            title = "殿堂还是空的",
                            hint = "收藏并标记为看完后，在播放页点「加入殿堂」",
                        )
                    } else {
                        LazyColumn(contentPadding = PaddingValues(bottom = bottom)) {
                            items(hallWorks, key = { it.workId }) { entity ->
                                FavoriteRow(
                                    entity = entity,
                                    maskNsfw = blurNsfw,
                                    onOpen = { onOpenWork(entity.workId) },
                                    onPlay = { viewModel.playFavorite(entity) },
                                    onSetStatus = { viewModel.setFavoriteStatus(entity.workId, it) },
                                    onRemove = { viewModel.removeFavorite(entity.workId) },
                                )
                            }
                        }
                    }
                }
                else -> {
                    if (downloadProjects.isEmpty()) {
                        EmptyState(
                            icon = Icons.Rounded.Download,
                            title = "没有离线内容",
                            hint = "在作品页点音轨右侧的下载按钮，即可离线听；已存在的本地音频可点「扫描本地」识别",
                        )
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "共 ${downloadProjects.size} 个作品 · ${downloads.count { it.state == DownloadState.QUEUED || it.state == DownloadState.RUNNING || it.state == DownloadState.PAUSED }} 个任务" +
                                    if (localImported > 0) " · 新识别 $localImported 个" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = {
                                if (ContextCompat.checkSelfPermission(context, scanPermission) == PackageManager.PERMISSION_GRANTED) {
                                    viewModel.scanLocal(context)
                                } else {
                                    scanLauncher.launch(scanPermission)
                                }
                            }) { Text("扫描本地", color = Coral) }
                            TextButton(onClick = { showTasks = true }) { Text("任务管理", color = Coral) }
                        }
                        LazyColumn(contentPadding = PaddingValues(bottom = bottom)) {
                            items(downloadProjects, key = { it.workId }) { project ->
                                DownloadProjectRow(
                                    project = project,
                                    status = cacheStatus[project.workId],
                                    maskNsfw = blurNsfw,
                                    onPlay = {
                                        viewModel.playProject(project)
                                        onOpenPlayer()
                                    },
                                    onOpen = { if (project.workId > 0L) onOpenWork(project.workId) },
                                    onDelete = { projectPendingDelete = project },
                                    onRepair = { viewModel.repairProject(project) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showTasks) {
        DownloadTasksSheet(
            downloads = downloads,
            onDismiss = { showTasks = false },
            onPause = viewModel::pauseDownload,
            onResume = viewModel::resumeDownload,
            onCancel = viewModel::cancelDownload,
            onRetry = viewModel::retryDownload,
            onClearDone = viewModel::clearFinishedTasks,
        )
    }

    projectPendingDelete?.let { project ->
        AlertDialog(
            onDismissRequest = { projectPendingDelete = null },
            title = { Text("删除离线内容") },
            text = {
                Text(
                    "将删除「${project.title}」的 ${project.entries.size} 条下载记录及其音频、字幕，无法恢复。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteProject(project)
                    projectPendingDelete = null
                }) { Text("删除", color = Coral) }
            },
            dismissButton = {
                TextButton(onClick = { projectPendingDelete = null }) { Text("取消") }
            },
            containerColor = Ink,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DownloadTasksSheet(
    downloads: List<DownloadEntity>,
    onDismiss: () -> Unit,
    onPause: (DownloadEntity) -> Unit,
    onResume: (DownloadEntity) -> Unit,
    onCancel: (DownloadEntity) -> Unit,
    onRetry: (DownloadEntity) -> Unit,
    onClearDone: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = Ink) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "下载任务",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onClearDone) { Text("清理失败任务", color = Coral) }
            }
            if (downloads.isEmpty()) {
                Text("暂无下载任务", color = TextSecondary, modifier = Modifier.padding(vertical = 20.dp))
            } else {
                LazyColumn(modifier = Modifier.height(460.dp)) {
                    items(downloads, key = { it.trackHash }) { entity ->
                        DownloadTaskRow(
                            entity = entity,
                            onPause = { onPause(entity) },
                            onResume = { onResume(entity) },
                            onCancel = { onCancel(entity) },
                            onRetry = { onRetry(entity) },
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun DownloadTaskRow(
    entity: DownloadEntity,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
) {
    val ratio = if (entity.totalBytes > 0) {
        (entity.downloadedBytes.toFloat() / entity.totalBytes).coerceIn(0f, 1f)
    } else 0f
    val translations = LocalMetaTranslations.current
    val displayTrackTitle = translations.translatedMeta(MetaTranslationKind.TRACK_TITLE, entity.trackTitle)
    val displayWorkTitle = translations.translatedMeta(MetaTranslationKind.WORK_TITLE, entity.workTitle)
    Column(modifier = Modifier.padding(vertical = 8.dp)) {
        Text(
            text = displayTrackTitle,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "$displayWorkTitle · ${downloadStateLabel(entity.state)} · ${formatSize(entity.downloadedBytes)}/${formatSize(entity.totalBytes)}",
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            SubtitleBadge(hasSubtitle = entity.scripts.isNotBlank() || entity.scriptPath.isNotBlank())
        }
        if (displayWorkTitle != entity.workTitle) {
            OriginalLanguageNote(source = entity.workTitle)
        }
        Spacer(Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(CircleShape)
                .background(Color(0x22FFFFFF)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(ratio)
                    .height(3.dp)
                    .clip(CircleShape)
                    .background(Coral),
            )
        }
        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
            when (entity.state) {
                DownloadState.RUNNING, DownloadState.QUEUED -> {
                    TextButton(onClick = onPause) { Text("暂停", color = Coral) }
                    TextButton(onClick = onCancel) { Text("取消", color = TextSecondary) }
                }
                DownloadState.PAUSED -> {
                    TextButton(onClick = onResume) { Text("继续", color = Coral) }
                    TextButton(onClick = onCancel) { Text("取消", color = TextSecondary) }
                }
                DownloadState.FAILED, DownloadState.CANCELLED -> {
                    TextButton(onClick = onRetry) { Text("重试", color = Coral) }
                }
            }
        }
    }
}

private fun downloadStateLabel(state: Int): String = when (state) {
    DownloadState.QUEUED -> "排队中"
    DownloadState.RUNNING -> "下载中"
    DownloadState.DONE -> "已完成"
    DownloadState.FAILED -> "失败"
    DownloadState.CANCELLED -> "已取消"
    DownloadState.PAUSED -> "已暂停"
    else -> "未知"
}

@Composable
private fun LibraryTab(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(50),
        color = if (selected) Coral.copy(alpha = 0.16f) else Color(0x0FFFFFFF),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) Coral else TextSecondary,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun FavoriteFilterRow(
    favorites: List<FavoriteEntity>,
    selected: Int?,
    onSelect: (Int?) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val options = listOf<Int?>(null) + FavoriteStatus.all
        options.forEach { option ->
            val count = if (option == null) favorites.size else favorites.count { it.status == option }
            FilterChip(
                selected = selected == option,
                onClick = { onSelect(option) },
                label = {
                    Text(
                        text = (if (option == null) "全部" else FavoriteStatus.label(option)) + " $count",
                        style = MaterialTheme.typography.labelMedium,
                    )
                },
            )
        }
    }
}

@Composable
private fun FavoriteRow(
    entity: FavoriteEntity,
    maskNsfw: Boolean,
    onOpen: () -> Unit,
    onPlay: () -> Unit,
    onSetStatus: (Int) -> Unit,
    onRemove: () -> Unit,
) {
    var statusMenu by remember { mutableStateOf(false) }
    val translations = LocalMetaTranslations.current
    val displayTitle = translations.translatedMeta(MetaTranslationKind.WORK_TITLE, entity.title)
    val displayCircle = translations.translatedMeta(MetaTranslationKind.CIRCLE, entity.circle)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverImage(
            path = entity.coverPath,
            modifier = Modifier.size(58.dp),
            corner = 12,
            blur = maskNsfw && entity.nsfw,
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = displayTitle,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (displayTitle != entity.title) {
                OriginalLanguageNote(source = entity.title)
            }
            Spacer(Modifier.height(3.dp))
            Text(
                text = "$displayCircle · ${entity.trackCount} 音轨" + if (entity.hall) " · 殿堂" else "",
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box {
            Text(
                text = FavoriteStatus.label(entity.status),
                style = MaterialTheme.typography.labelSmall,
                color = Coral,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(Coral.copy(alpha = 0.14f))
                    .clickable { statusMenu = true }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            )
            DropdownMenu(expanded = statusMenu, onDismissRequest = { statusMenu = false }) {
                FavoriteStatus.all.forEach { option ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                FavoriteStatus.label(option),
                                color = if (entity.status == option) Coral else MaterialTheme.colorScheme.onSurface,
                            )
                        },
                        onClick = {
                            statusMenu = false
                            onSetStatus(option)
                        },
                    )
                }
            }
        }
        IconButton(onClick = onPlay) {
            Icon(Icons.Rounded.PlayArrow, contentDescription = "播放", tint = Coral)
        }
        IconButton(onClick = onRemove) {
            Icon(Icons.Rounded.Delete, contentDescription = "取消收藏", tint = TextSecondary)
        }
    }
}

@Composable
private fun HistoryRow(
    entity: HistoryEntity,
    maskNsfw: Boolean,
    onPlay: () -> Unit,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
) {
    val progress = if (entity.durationMs > 0) {
        (entity.positionMs.toFloat() / entity.durationMs).coerceIn(0f, 1f)
    } else {
        0f
    }
    val translations = LocalMetaTranslations.current
    val displayWorkTitle = translations.translatedMeta(MetaTranslationKind.WORK_TITLE, entity.workTitle)
    val displayTrackTitle = translations.translatedMeta(MetaTranslationKind.TRACK_TITLE, entity.trackTitle)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onPlay)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            CoverImage(
                path = entity.coverPath,
                modifier = Modifier.size(58.dp),
                corner = 12,
                blur = maskNsfw && entity.nsfw,
            )
            // 进度条应横跨封面宽度；原先乘 0.4 只占封面左侧一小段，进度几乎看不出来。
            if (progress > 0f) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 6.dp, bottom = 6.dp, end = 6.dp)
                        .fillMaxWidth(progress)
                        .height(2.dp)
                        .clip(CircleShape)
                        .background(Coral),
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = displayWorkTitle.ifBlank { "作品 #${entity.workId}" },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (displayWorkTitle != entity.workTitle) {
                OriginalLanguageNote(source = entity.workTitle)
            }
            Spacer(Modifier.height(3.dp))
            Text(
                text = displayTrackTitle.ifBlank { "音轨 ${entity.trackHash.substringAfterLast('/')}" },
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (entity.durationMs > 0) {
                Spacer(Modifier.height(3.dp))
                Text(
                    text = "${formatMillis(entity.positionMs)} / ${formatMillis(entity.durationMs)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
            }
        }
        IconButton(onClick = onOpen) {
            Icon(Icons.Rounded.PlayArrow, contentDescription = "打开作品", tint = Coral)
        }
        IconButton(onClick = onRemove) {
            Icon(Icons.Rounded.Delete, contentDescription = "移除记录", tint = TextSecondary)
        }
    }
}

@Composable
private fun DownloadProjectRow(
    project: DownloadProject,
    status: com.asmr.player.download.CacheStatus?,
    maskNsfw: Boolean,
    onPlay: () -> Unit,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
    onRepair: () -> Unit,
) {
    val translations = LocalMetaTranslations.current
    val displayTitle = translations.translatedMeta(MetaTranslationKind.WORK_TITLE, project.title)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = project.playable != null, onClick = onPlay)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverImage(
            path = project.coverPath,
            modifier = Modifier.size(58.dp),
            corner = 12,
            blur = maskNsfw && project.nsfw,
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = displayTitle,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (displayTitle != project.title) {
                OriginalLanguageNote(source = project.title)
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = buildString {
                    append("已下载 ${project.done}/${project.total} · ")
                    if (project.scripts > 0) append("字幕 ${project.scripts} 条") else append("无字幕")
                    append(" · ${formatSize(project.bytes)}")
                },
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary,
            )
            Spacer(Modifier.height(6.dp))
            val ratio = if (project.total > 0) project.done.toFloat() / project.total else 0f
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(CircleShape)
                    .background(Color(0x22FFFFFF)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(ratio.coerceIn(0f, 1f))
                        .height(3.dp)
                        .clip(CircleShape)
                        .background(Coral),
                )
            }
            status?.let { item ->
                Spacer(Modifier.height(3.dp))
                val message = when {
                    item.upstreamChanged -> "上游清单有更新 · 可补齐"
                    item.complete -> "缓存完整 · ${item.expectedTracks} 条音轨"
                    item.audioMissing > 0 -> "缺 ${item.audioMissing}/${item.expectedTracks} 条音频"
                    item.scriptMissing > 0 -> "缺 ${item.scriptMissing} 条字幕"
                    !item.coverCached || !item.metaCached -> "缺封面或作品信息"
                    else -> "缓存待校验"
                }
                Text(
                    text = message,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (item.complete && !item.upstreamChanged) Coral else TextSecondary,
                )
            }
            if (project.failed > 0) {
                Spacer(Modifier.height(3.dp))
                Text(
                    text = "${project.failed} 条失败：${project.entries.firstOrNull { it.state == DownloadState.FAILED }?.errorMessage.orEmpty().ifBlank { "可在作品页重试" }}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        if (status != null && (!status.complete || status.upstreamChanged)) {
            IconButton(onClick = onRepair) {
                Icon(Icons.Rounded.Refresh, contentDescription = "补齐缓存", tint = Coral)
            }
        }
        IconButton(onClick = onOpen) {
            Icon(Icons.Rounded.QueueMusic, contentDescription = "打开作品", tint = Coral)
        }
        IconButton(onClick = onDelete) {
            Icon(Icons.Rounded.Delete, contentDescription = "删除作品离线内容", tint = TextSecondary)
        }
    }
}
