package com.asmr.player.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.asmr.player.data.translate.TranslationLanguage
import com.asmr.player.data.translate.metaTranslation
import com.asmr.player.ui.theme.TextSecondary

val LocalMetaTranslations = staticCompositionLocalOf<Map<String, String>> { emptyMap() }

fun Map<String, String>.translatedMeta(kind: String, source: String): String =
    metaTranslation(kind, source)

fun originalLanguageLabel(source: String): String? = TranslationLanguage.label(source)

@Composable
fun OriginalLanguageNote(
    source: String,
    modifier: Modifier = Modifier,
) {
    val label = originalLanguageLabel(source) ?: return
    Text(
        text = "原语言：$label",
        style = MaterialTheme.typography.labelSmall,
        color = TextSecondary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}
