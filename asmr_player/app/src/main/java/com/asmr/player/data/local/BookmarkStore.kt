package com.asmr.player.data.local

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.math.abs

data class TrackBookmark(
    val positionMs: Long,
    val createdAt: Long,
    val label: String = "",
)

object BookmarkCodec {

    fun encode(items: List<TrackBookmark>): String = items
        .sortedWith(compareBy({ it.positionMs }, { it.createdAt }))
        .joinToString("\n") { item ->
            val label = URLEncoder.encode(item.label, "UTF-8")
            "${item.positionMs}\t${item.createdAt}\t$label"
        }

    fun merge(
        existing: List<TrackBookmark>,
        incoming: List<TrackBookmark>,
        limit: Int = 100,
    ): List<TrackBookmark> = (existing + incoming)
        .distinctBy { it.createdAt }
        .sortedBy { it.positionMs }
        .takeLast(limit.coerceAtLeast(0))

    fun decode(raw: String?): List<TrackBookmark> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val fields = line.split('\t', limit = 3)
            if (fields.size < 3) return@mapNotNull null
            val position = fields[0].toLongOrNull()?.takeIf { it >= 0 } ?: return@mapNotNull null
            val created = fields[1].toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val label = runCatching { URLDecoder.decode(fields[2], "UTF-8") }.getOrDefault("")
            TrackBookmark(position, created, label)
        }.distinctBy { it.createdAt }.toList()
    }
}

class BookmarkStore(context: Context) {

    private val prefs = context.getSharedPreferences("track_bookmarks", Context.MODE_PRIVATE)
    private val _changes = MutableStateFlow(0)
    val changes: StateFlow<Int> = _changes.asStateFlow()

    @Synchronized
    fun list(mediaId: String): List<TrackBookmark> {
        if (mediaId.isBlank()) return emptyList()
        return BookmarkCodec.decode(prefs.getString(key(mediaId), null))
    }

    @Synchronized
    fun add(mediaId: String, positionMs: Long, label: String = ""): List<TrackBookmark> {
        if (mediaId.isBlank() || positionMs < 0) return emptyList()
        val current = list(mediaId)
        val near = current.firstOrNull { abs(it.positionMs - positionMs) < 1_000L }
        val next = if (near != null) {
            current.map {
                if (it.createdAt == near.createdAt) {
                    it.copy(positionMs = positionMs, label = label.ifBlank { it.label })
                } else {
                    it
                }
            }
        } else {
            current + TrackBookmark(
                positionMs = positionMs,
                createdAt = System.currentTimeMillis(),
                label = label,
            )
        }
        return save(mediaId, next)
    }

    @Synchronized
    fun remove(mediaId: String, createdAt: Long): List<TrackBookmark> {
        val next = list(mediaId).filterNot { it.createdAt == createdAt }
        return save(mediaId, next)
    }

    @Synchronized
    fun exportAll(): JSONObject {
        val result = JSONObject()
        prefs.all.forEach { (storedKey, value) ->
            if (storedKey.startsWith(KEY_PREFIX) && value is String) {
                val mediaId = storedKey.removePrefix(KEY_PREFIX)
                if (mediaId.isNotBlank()) result.put(mediaId, value)
            }
        }
        return result
    }

    @Synchronized
    fun importAll(source: JSONObject?): Int {
        if (source == null) return 0
        var imported = 0
        source.keys().forEach { mediaId ->
            if (mediaId.isBlank()) return@forEach
            val incoming = BookmarkCodec.decode(source.optString(mediaId))
            if (incoming.isEmpty()) return@forEach
            val existing = list(mediaId)
            val merged = BookmarkCodec.merge(existing, incoming, MAX_PER_TRACK)
            save(mediaId, merged)
            imported += (merged.size - existing.size).coerceAtLeast(0)
        }
        return imported
    }

    private fun save(mediaId: String, items: List<TrackBookmark>): List<TrackBookmark> {
        val trimmed = items.sortedBy { it.positionMs }.takeLast(MAX_PER_TRACK)
        prefs.edit().putString(key(mediaId), BookmarkCodec.encode(trimmed)).apply()
        _changes.value += 1
        return trimmed
    }

    private fun key(mediaId: String): String = "$KEY_PREFIX$mediaId"

    companion object {
        private const val MAX_PER_TRACK = 100
        private const val KEY_PREFIX = "bookmark_"
    }
}
