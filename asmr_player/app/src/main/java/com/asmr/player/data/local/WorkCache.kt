package com.asmr.player.data.local

import android.content.Context
import android.net.Uri
import com.asmr.player.data.remote.ApiUrls
import com.asmr.player.data.remote.EchTunnel
import com.asmr.player.data.remote.Upstream
import com.asmr.player.domain.ScriptRef
import com.asmr.player.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object WorkCache {

    private const val META_DIR = "work_meta"
    private const val COVER_DIR = "work_cover"
    private const val SCRIPT_DIR = "work_scripts"

    private fun dir(context: Context, name: String): File =
        File(context.filesDir, name).apply { if (!exists()) mkdirs() }

    private fun metaFile(context: Context, workId: Long): File =
        File(dir(context, META_DIR), "$workId.json")

    fun coverFile(context: Context, workId: Long): File =
        File(dir(context, COVER_DIR), "$workId.img")

    fun coverUri(context: Context, workId: Long): String? {
        if (workId <= 0L) return null
        val file = coverFile(context, workId)
        return if (file.exists() && file.length() > 0L) Uri.fromFile(file).toString() else null
    }

    fun saveMeta(context: Context, workId: Long, json: JSONObject) {
        if (workId <= 0L) return
        runCatching { metaFile(context, workId).writeText(json.toString()) }
    }

    fun readMeta(context: Context, workId: Long): JSONObject? {
        if (workId <= 0L) return null
        val file = metaFile(context, workId)
        if (!file.exists()) return null
        return runCatching { JSONObject(file.readText()) }.getOrNull()
    }

    fun saveScripts(context: Context, workId: Long, scripts: List<ScriptRef>) {
        if (workId <= 0L || scripts.isEmpty()) return
        runCatching {
            val file = File(dir(context, SCRIPT_DIR), "$workId.txt")
            file.writeText(scripts.joinToString("\n") { it.encode() })
        }
    }

    fun readScripts(context: Context, workId: Long): List<ScriptRef> {
        if (workId <= 0L) return emptyList()
        val file = File(dir(context, SCRIPT_DIR), "$workId.txt")
        if (!file.exists()) return emptyList()
        return runCatching { ScriptRef.decode(file.readText()) }.getOrDefault(emptyList())
    }

    fun mergeScripts(context: Context, workId: Long, scripts: List<ScriptRef>): List<ScriptRef> {
        val current = readScripts(context, workId)
        val merged = (current + scripts).filter { it.url.isNotBlank() }.distinctBy { it.url }
        if (merged.map { it.encode() } != current.map { it.encode() }) saveScripts(context, workId, merged)
        return merged
    }

    fun saveCover(context: Context, workId: Long, bytes: ByteArray) {
        if (workId <= 0L || bytes.isEmpty()) return
        runCatching { coverFile(context, workId).writeBytes(bytes) }
    }

    suspend fun ensureCover(context: Context, workId: Long, coverPath: String): Boolean {
        if (workId <= 0L) return false
        val target = coverFile(context, workId)
        if (target.exists() && target.length() > 0L) return true
        val url = coverPath.ifBlank { ApiUrls.coverPath(workId) }
        return withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder().url(EchTunnel.wrap(url)).build()
                Upstream.media.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
                    val bytes = response.body?.bytes() ?: throw IllegalStateException("封面内容为空")
                    saveCover(context, workId, bytes)
                }
                true
            }.getOrElse {
                AppLog.w("COVER", "作品封面缓存失败 work=$workId：${it.message}")
                false
            }
        }
    }

    fun saveLibraryMeta(
        context: Context,
        workId: Long,
        title: String,
        circle: String,
        tags: List<String>,
        authors: List<String>,
        language: String,
        coverPath: String,
        nsfw: Boolean,
        durationSec: Double = 0.0,
        dlCount: Int = 0,
        rate: Double = 0.0,
        releaseDate: String? = null,
        hasSubtitle: Boolean = false,
    ) {
        if (workId <= 0L) return
        runCatching {
            val existing = readMeta(context, workId)
            val mergedTags = tags.ifEmpty { existing.strings("tags") }
            val mergedAuthors = authors.ifEmpty { existing.strings("authorNames") }
            val json = JSONObject().apply {
                put("workId", workId)
                put("title", title.ifBlank { existing?.optString("title").orEmpty() })
                put("circle", circle.ifBlank { existing?.optString("circle").orEmpty() })
                put("tags", JSONArray().apply { mergedTags.forEach { put(it) } })
                put("authorNames", JSONArray().apply { mergedAuthors.forEach { put(it) } })
                put("language", language.ifBlank { existing?.optString("language").orEmpty() })
                put("coverPath", coverPath.ifBlank { existing?.optString("coverPath").orEmpty() })
                put("nsfw", nsfw || existing?.optBoolean("nsfw") == true)
                put(
                    "durationSec",
                    if (durationSec > 0.0) durationSec else existing?.optDouble("durationSec", 0.0) ?: 0.0,
                )
                put(
                    "dlCount",
                    if (dlCount > 0) dlCount else existing?.optInt("dlCount", 0) ?: 0,
                )
                put(
                    "rate",
                    if (rate > 0.0) rate else existing?.optDouble("rate", 0.0) ?: 0.0,
                )
                put("releaseDate", releaseDate ?: existing?.optString("releaseDate").orEmpty().ifBlank { null })
                put("hasSubtitle", hasSubtitle || existing?.optBoolean("hasSubtitle") == true)
                put("updatedAt", existing?.optLong("updatedAt") ?: System.currentTimeMillis())
            }
            val before = existing?.toString() == json.toString()
            if (before) return@runCatching
            json.put("updatedAt", System.currentTimeMillis())
            saveMeta(context, workId, json)
        }
    }

    private fun JSONObject?.strings(key: String): List<String> {
        val array = this?.optJSONArray(key) ?: return emptyList()
        return List(array.length()) { array.optString(it) }.filter { it.isNotBlank() }
    }
}
