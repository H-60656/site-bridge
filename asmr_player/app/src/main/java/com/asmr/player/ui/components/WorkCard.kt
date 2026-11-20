package com.asmr.player.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.asmr.player.data.translate.MetaTranslationKind
import com.asmr.player.domain.WorkItem
import com.asmr.player.ui.theme.Coral
import com.asmr.player.ui.theme.TextSecondary

@Composable
fun WorkCard(
    work: WorkItem,
    onClick: () -> Unit,
    blurNsfw: Boolean,
    showSubtitle: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val translations = LocalMetaTranslations.current
    val displayTitle = translations.translatedMeta(MetaTranslationKind.WORK_TITLE, work.title)
    val displayCircle = translations.translatedMeta(MetaTranslationKind.CIRCLE, work.circleName)
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick),
    ) {
        Box {
            CoverImage(
                path = work.thumbPath,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(4f / 3f),
                corner = 16,
                blur = blurNsfw && work.nsfw,
            )
            if (work.durationSec > 0) {
                Text(
                    text = formatDuration(work.durationSec),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xE6FFFFFF),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0x99000000))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
            if (!work.languageLabel.isNullOrBlank()) {
                Text(
                    text = work.languageLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFEBD9C8),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xCC16181D))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
            if (showSubtitle) {
                SubtitleBadge(
                    hasSubtitle = work.hasSubtitle,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp),
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = displayTitle,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            lineHeight = MaterialTheme.typography.titleMedium.lineHeight,
        )
        if (displayTitle != work.title) {
            Spacer(Modifier.height(2.dp))
            OriginalLanguageNote(source = work.title)
        }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = displayCircle,
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (work.dlCount > 0) {
                Spacer(Modifier.width(6.dp))
                Text(
                    text = formatCount(work.dlCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = Coral.copy(alpha = 0.85f),
                )
            }
        }
    }
}
