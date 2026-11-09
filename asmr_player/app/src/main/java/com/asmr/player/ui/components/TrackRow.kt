package com.asmr.player.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.NorthEast
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.asmr.player.data.local.DownloadState
import com.asmr.player.domain.AudioTrack
import com.asmr.player.ui.theme.Coral
import com.asmr.player.ui.theme.TextSecondary

@Composable
fun TrackRow(
    track: AudioTrack,
    index: Int,
    isCurrent: Boolean,
    isPlaying: Boolean,
    downloadState: Int?,
    onPlay: () -> Unit,
    onDownload: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onPlay)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(30.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (isCurrent) {
                PlayingBars(
                    playing = isPlaying,
                    modifier = Modifier.width(14.dp),
                    color = Coral,
                )
            } else {
                Text(
                    text = (index + 1).toString().padStart(2, '0'),
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (isCurrent) Coral else MaterialTheme.colorScheme.onBackground,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (track.folders.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = buildString {
                        append(track.folders.joinToString(" · "))
                        com.asmr.player.domain.AudioOrdering.tag(track).takeIf { it.isNotBlank() }
                            ?.let { append("  ·  ").append(it) }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = if (track.durationSec > 0) formatDuration(track.durationSec) else "本地",
            style = MaterialTheme.typography.labelSmall,
            color = TextSecondary,
        )
        Spacer(Modifier.width(8.dp))
        DownloadBadge(state = downloadState, onDownload = onDownload)
    }
}

@Composable
private fun DownloadBadge(state: Int?, onDownload: () -> Unit) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(Color(0x0FFFFFFF))
            .clickable(onClick = onDownload),
        contentAlignment = Alignment.Center,
    ) {
        when (state) {
            DownloadState.DONE -> Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = "已下载",
                tint = Coral,
                modifier = Modifier.size(18.dp),
            )
            DownloadState.RUNNING, DownloadState.QUEUED -> CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 1.6.dp,
                color = Coral,
            )
            DownloadState.FAILED -> Icon(
                imageVector = Icons.Rounded.NorthEast,
                contentDescription = "重试下载",
                tint = TextSecondary,
                modifier = Modifier.size(18.dp),
            )
            else -> Icon(
                imageVector = Icons.Rounded.Download,
                contentDescription = "下载",
                tint = TextSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
