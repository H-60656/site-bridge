package com.asmr.player.ui.components

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BrokenImage
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.asmr.player.data.local.WorkCache
import com.asmr.player.data.remote.ApiUrls
import com.asmr.player.data.remote.SourceMode
import com.asmr.player.domain.SourceId
import com.asmr.player.util.AppLog

private val COVER_ID = Regex("cover/(\\d+)")
private val coverLogAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
private const val COVER_LOG_GAP_MS = 5L * 60 * 1000

fun resolveCoverWithCache(context: Context, path: String?, baseUrl: String, mode: SourceMode): String {
    val raw = path.orEmpty()
    val id = COVER_ID.find(raw)?.groupValues?.getOrNull(1)?.toLongOrNull()
    if (id != null) {
        val moonPath = raw.contains("asmrmoon.com", ignoreCase = true)
        val candidates = if (moonPath) {
            listOf(SourceId.moonId(id), id)
        } else {
            listOf(id)
        }
        candidates.firstNotNullOfOrNull { WorkCache.coverUri(context, it) }?.let { return it }
    }
    return ApiUrls.resolveCover(raw, baseUrl, mode)
}

fun coverSource(coverPath: String?, workId: Long): String = when {
    !coverPath.isNullOrBlank() -> coverPath
    workId > 0L -> ApiUrls.coverPath(workId)
    else -> ""
}

@Composable
fun CoverImage(
    path: String?,
    modifier: Modifier = Modifier,
    corner: Int = 18,
    blur: Boolean = false,
    contentScale: ContentScale = ContentScale.Crop,
) {
    val resolve = LocalCoverResolver.current
    val cacheKey = remember(path) { path.orEmpty().takeIf { it.startsWith("http") } }
    val url = remember(path, resolve) {
        val raw = path.orEmpty()
        val resolved = if (raw.isBlank()) "" else resolve(raw)
        if (raw.isNotBlank()) {
            AppLog.i("COVER", "解析 ${raw.take(60)} → ${resolved.ifBlank { "空" }.take(70)}")
        }
        resolved
    }
    var failed by remember(url) { mutableStateOf(false) }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(corner.dp))
            .then(
                if (blur) Modifier.background(Color.Black)
                else Modifier.background(
                    Brush.linearGradient(listOf(Color(0xFF3F4652), Color(0xFF262B33))),
                )
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (blur) return@Box
        if (url.isNotBlank()) {
            AsyncImage(
                model = ImageRequest.Builder(LocalContext.current)
                    .data(url)
                    .diskCacheKey(cacheKey)
                    .memoryCacheKey(cacheKey)
                    .crossfade(220)
                    .build(),
                contentDescription = null,
                contentScale = contentScale,
                onSuccess = { failed = false },
                onError = {
                    failed = true
                    AppLog.w(
                        "COVER",
                        "加载失败 ${url.take(80)}：${it.result.throwable.message}",
                    )
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (url.isBlank() || failed) {
            Icon(
                imageVector = if (failed) Icons.Rounded.BrokenImage else Icons.Rounded.MusicNote,
                contentDescription = null,
                tint = Color(0x33FFFFFF),
                modifier = Modifier
                    .fillMaxSize(0.3f)
                    .padding(4.dp),
            )
        }
    }
}
