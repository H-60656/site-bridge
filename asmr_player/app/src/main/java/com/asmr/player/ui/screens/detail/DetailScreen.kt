package com.asmr.player.ui.screens.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.asmr.player.data.local.FavoriteStatus
import com.asmr.player.data.translate.MetaTranslationKind
import com.asmr.player.data.translate.metaTranslation
import com.asmr.player.domain.AudioTrack
import com.asmr.player.domain.WorkDetail
import com.asmr.player.player.PlayerConnection
import com.asmr.player.ui.components.CoverImage
import com.asmr.player.ui.components.ErrorPanel
import com.asmr.player.ui.components.OriginalLanguageNote
import com.asmr.player.ui.components.LoadingRow
import com.asmr.player.ui.components.SubtitleBadge
import com.asmr.player.ui.components.TagChip
import com.asmr.player.ui.components.TrackRow
import com.asmr.player.ui.components.formatCount
import com.asmr.player.ui.components.formatDuration
import com.asmr.player.ui.theme.Coral
import com.asmr.player.ui.theme.Ink
import com.asmr.player.ui.theme.TextSecondary

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DetailScreen(
    viewModel: DetailViewModel,
    blurNsfw: Boolean,
    onBack: () -> Unit,
    onTagClick: (String) -> Unit = {},
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val downloadStates by viewModel.downloadStates.collectAsStateWithLifecycle()
    val playerState by PlayerConnection.state.collectAsStateWithLifecycle()

    Box(modifier = modifier.fillMaxSize().background(Ink)) {
        val detail = state.detail
        when {
            state.loading && detail == null -> LoadingRow(
                modifier = Modifier.fillMaxWidth().padding(top = 80.dp),
            )
            state.error != null && detail == null -> ErrorPanel(
                message = state.error.orEmpty(),
                onRetry = viewModel::load,
                modifier = Modifier.padding(top = 60.dp),
            )
            detail != null -> DetailContent(
                detail = detail,
                translations = state.translations,
                originalTitle = state.originalTitle,
                originalLanguage = state.originalLanguage,
                favoriteStatus = state.favoriteStatus,
                selectedFolder = state.selectedFolder,
                selectedVersion = state.selectedVersion,
                blurNsfw = blurNsfw,
                downloadStates = downloadStates,
                currentHash = playerState.mediaId,
                isPlaying = playerState.isPlaying,
                contentPadding = contentPadding,
                onSetFavorite = viewModel::setFavorite,
                onPlayAll = viewModel::playAll,
                onPlay = viewModel::play,
                onQueueNext = viewModel::queueNext,
                onQueueEnd = viewModel::queueEnd,
                onQueueAll = viewModel::queueAll,
                onDownload = viewModel::download,
                onDownloadAll = viewModel::downloadAll,
                onTagClick = onTagClick,
                onSelectFolder = viewModel::selectFolder,
                onSelectVersion = viewModel::selectVersion,
            )
        }

        IconButton(
            onClick = onBack,
            modifier = Modifier
                .padding(8.dp)
                .size(40.dp)
                .background(Color(0x99000000), CircleShape),
        ) {
            Icon(
                imageVector = Icons.Rounded.ArrowBack,
                contentDescription = "返回",
                tint = Color(0xFFF3F1EE),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DetailContent(
    detail: WorkDetail,
    translations: Map<String, String>,
    originalTitle: String?,
    originalLanguage: String?,
    favoriteStatus: Int?,
    selectedFolder: String?,
    selectedVersion: String?,
    blurNsfw: Boolean,
    downloadStates: Map<String, Int>,
    currentHash: String?,
    isPlaying: Boolean,
    contentPadding: PaddingValues,
    onSetFavorite: (Int?) -> Unit,
    onPlayAll: () -> Unit,
    onPlay: (AudioTrack) -> Unit,
    onQueueNext: (AudioTrack) -> Unit,
    onQueueEnd: (AudioTrack) -> Unit,
    onQueueAll: () -> Unit,
    onDownload: (AudioTrack) -> Unit,
    onDownloadAll: () -> Unit,
    onTagClick: (String) -> Unit,
    onSelectFolder: (String?) -> Unit,
    onSelectVersion: (String?) -> Unit,
) {
    var favoriteMenu by remember { mutableStateOf(false) }
    val tracks = DetailViewModel.visibleTracks(detail.tracks, selectedFolder, selectedVersion)
    val folders = DetailViewModel.foldersOf(detail.tracks)
    val versions = DetailViewModel.versionGroups(detail.tracks)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = contentPadding.calculateBottomPadding() + 24.dp),
    ) {
        item {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(300.dp),
            ) {
                CoverImage(
                    path = detail.work.coverPath,
                    modifier = Modifier.fillMaxSize(),
                    corner = 0,
                    blur = true,
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0f to Color(0xCC0D0E11),
                                0.45f to Color(0xE60D0E11),
                                1f to Ink,
                            ),
                        ),
                )
            }
        }

        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(top = 0.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CoverImage(
                        path = detail.work.coverPath,
                        modifier = Modifier.size(104.dp),
                        corner = 16,
                        blur = blurNsfw && detail.work.nsfw,
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = detail.work.title,
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = detail.work.circleName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = TextSecondary,
                        )
                        if (originalLanguage != null && originalTitle != null) {
                            Spacer(Modifier.height(4.dp))
                            OriginalLanguageNote(source = originalTitle)
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (detail.work.releaseDate != null) {
                                TagChip(detail.work.releaseDate)
                            }
                            if (detail.work.durationSec > 0) {
                                TagChip(formatDuration(detail.work.durationSec))
                            }
                            TagChip("${detail.tracks.size} 音轨")
                        }
                    }
                }

                Spacer(Modifier.height(18.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalButton(
                        onClick = onPlayAll,
                        shape = RoundedCornerShape(50),
                        colors = androidx.compose.material3.ButtonDefaults.filledTonalButtonColors(
                            containerColor = Coral,
                            contentColor = Color(0xFF3A1106),
                        ),
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("播放全部", fontWeight = FontWeight.SemiBold)
                    }
                    Spacer(Modifier.width(10.dp))
                    Box {
                        IconButton(onClick = { favoriteMenu = true }) {
                            Icon(
                                imageVector = if (favoriteStatus != null) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                                contentDescription = FavoriteStatus.label(favoriteStatus ?: FavoriteStatus.WISH),
                                tint = if (favoriteStatus != null) Coral else TextSecondary,
                            )
                        }
                        DropdownMenu(expanded = favoriteMenu, onDismissRequest = { favoriteMenu = false }) {
                            FavoriteStatus.all.forEach { option ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            FavoriteStatus.label(option),
                                            color = if (favoriteStatus == option) Coral else MaterialTheme.colorScheme.onSurface,
                                        )
                                    },
                                    onClick = {
                                        favoriteMenu = false
                                        onSetFavorite(option)
                                    },
                                )
                            }
                            if (favoriteStatus != null) {
                                DropdownMenuItem(
                                    text = { Text("取消收藏", color = TextSecondary) },
                                    onClick = {
                                        favoriteMenu = false
                                        onSetFavorite(null)
                                    },
                                )
                            }
                        }
                    }
                    IconButton(onClick = onDownloadAll) {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = "下载全部",
                            tint = TextSecondary,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    if (detail.work.dlCount > 0) {
                        Text(
                            text = "${formatCount(detail.work.dlCount)} 次下载",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary,
                        )
                    }
                }

                if (detail.work.tags.isNotEmpty()) {
                    Spacer(Modifier.height(14.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        detail.work.tags.forEach { tag ->
                            TagChip(translations.metaTranslation(MetaTranslationKind.TAG, tag)) {
                                onTagClick(tag)
                            }
                        }
                    }
                }

                if (detail.authorNames.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "声优：",
                            style = MaterialTheme.typography.bodyMedium,
                            color = TextSecondary,
                        )
                        detail.authorNames.forEach { name ->
                            TagChip(translations.metaTranslation(MetaTranslationKind.AUTHOR, name)) {
                                onTagClick(name)
                            }
                        }
                    }
                }

                Spacer(Modifier.height(22.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "音轨",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.weight(1f),
                    )
                    SubtitleBadge(hasSubtitle = detail.tracks.any { it.scripts.isNotEmpty() })
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = onQueueAll) {
                        Text("加入队列", color = Coral, style = MaterialTheme.typography.labelLarge)
                    }
                    TextButton(onClick = onDownloadAll) {
                        Text("全部下载", color = Coral, style = MaterialTheme.typography.labelLarge)
                    }
                }

                if (versions.size > 1) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            selected = selectedVersion == null,
                            onClick = { onSelectVersion(null) },
                            label = { Text("全部版本") },
                            colors = filterColors(),
                        )
                        versions.forEach { version ->
                            FilterChip(
                                selected = selectedVersion == version,
                                onClick = { onSelectVersion(version) },
                                label = { Text(DetailViewModel.versionLabel(version, detail.tracks)) },
                                colors = filterColors(),
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }

                if (folders.size > 1) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            selected = selectedFolder == null,
                            onClick = { onSelectFolder(null) },
                            label = { Text("全部") },
                            colors = filterColors(),
                        )
                        folders.forEach { folder ->
                            FilterChip(
                                selected = selectedFolder == folder,
                                onClick = { onSelectFolder(folder) },
                                label = { Text(translations.metaTranslation(MetaTranslationKind.FOLDER, folder)) },
                                colors = filterColors(),
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }
            }
        }

        itemsIndexed(tracks, key = { _, item -> item.hash }) { index, track ->
            TrackRow(
                track = track,
                displayTitle = translations.metaTranslation(MetaTranslationKind.TRACK_TITLE, track.title),
                index = index,
                isCurrent = currentHash == track.hash,
                isPlaying = isPlaying,
                downloadState = downloadStates[track.hash],
                onPlay = { onPlay(track) },
                onDownload = { onDownload(track) },
                onQueueNext = { onQueueNext(track) },
                onQueueEnd = { onQueueEnd(track) },
                modifier = Modifier.padding(horizontal = 12.dp),
            )
        }
    }
}

@Composable
private fun filterColors() = FilterChipDefaults.filterChipColors(
    selectedContainerColor = Coral.copy(alpha = 0.18f),
    selectedLabelColor = Coral,
    labelColor = TextSecondary,
)
