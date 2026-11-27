package com.asmr.player.data.local

import android.content.Context
import com.asmr.player.domain.AudioOrdering
import com.asmr.player.domain.AudioTrack
import com.asmr.player.domain.ScriptLanguage
import com.asmr.player.domain.ScriptLanguageRules
import com.asmr.player.domain.ScriptRef
import com.asmr.player.domain.WorkDetail
import com.asmr.player.domain.WorkItem
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object WorkDetailCache {

    private const val SCHEMA = 1
    private const val DIR = "work_detail"

    private fun file(context: Context, workId: Long): File {
        val dir = File(context.filesDir, DIR)
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "$workId.json")
    }

    fun save(context: Context, detail: WorkDetail) {
        if (detail.work.id <= 0L) return
        runCatching { file(context, detail.work.id).writeText(toJson(detail).toString()) }
    }

    fun read(context: Context, workId: Long): WorkDetail? {
        if (workId <= 0L) return null
        val target = file(context, workId)
        if (!target.exists()) return null
        return runCatching { parse(JSONObject(target.readText())) }.getOrNull()
    }

    fun readFresh(context: Context, workId: Long, ttlMs: Long): WorkDetail? {
        val target = file(context, workId)
        if (!target.exists()) return null
        if (System.currentTimeMillis() - target.lastModified() > ttlMs) return null
        return read(context, workId)
    }

    fun delete(context: Context, workId: Long) {
        runCatching { file(context, workId).delete() }
    }

    private fun toJson(detail: WorkDetail): JSONObject = JSONObject().apply {
        put("schema", SCHEMA)
        put("savedAt", System.currentTimeMillis())
        put("work", JSONObject().apply {
            put("id", detail.work.id)
            put("title", detail.work.title)
            put("circle", detail.work.circleName)
            put("nsfw", detail.work.nsfw)
            put("releaseDate", detail.work.releaseDate ?: "")
            put("durationSec", detail.work.durationSec)
            put("dlCount", detail.work.dlCount)
            put("rate", detail.work.rate)
            put("tags", JSONArray().apply { detail.work.tags.forEach { put(it) } })
            put("coverPath", detail.work.coverPath)
            put("thumbPath", detail.work.thumbPath)
            put("language", detail.work.languageLabel.orEmpty())
            put("hasSubtitle", detail.work.hasSubtitle)
        })
        put("authors", JSONArray().apply { detail.authorNames.forEach { put(it) } })
        put("price", detail.price)
        put("rateCount", detail.rateCount)
        put("tracks", JSONArray().apply {
            detail.tracks.forEach { track ->
                put(JSONObject().apply {
                    put("hash", track.hash)
                    put("title", track.title)
                    put("streamUrl", track.streamUrl)
                    put("downloadUrl", track.downloadUrl)
                    put("durationSec", track.durationSec)
                    put("size", track.size)
                    put("folders", JSONArray().apply { track.folders.forEach { put(it) } })
                    put("versionGroup", track.versionGroup)
                    put("scripts", JSONArray().apply {
                        track.scripts.forEach { script ->
                            put(JSONObject().apply {
                                put("url", script.url)
                                put("title", script.title)
                                put("folders", JSONArray().apply { script.folders.forEach { put(it) } })
                                put("language", script.language.name)
                            })
                        }
                    })
                })
            }
        })
    }

    private fun parse(json: JSONObject): WorkDetail? {
        if (json.optInt("schema") != SCHEMA) return null
        val work = json.optJSONObject("work") ?: return null
        val id = work.optLong("id")
        if (id <= 0L) return null
        val workItem = WorkItem(
            id = id,
            title = work.optString("title"),
            circleName = work.optString("circle"),
            nsfw = work.optBoolean("nsfw"),
            releaseDate = work.optString("releaseDate").ifBlank { null },
            durationSec = work.optDouble("durationSec"),
            dlCount = work.optInt("dlCount"),
            rate = work.optDouble("rate"),
            tags = work.optJSONArray("tags").strings(),
            coverPath = work.optString("coverPath"),
            thumbPath = work.optString("thumbPath").ifBlank { work.optString("coverPath") },
            languageLabel = work.optString("language").ifBlank { null },
            hasSubtitle = work.optBoolean("hasSubtitle"),
        )
        val tracks = json.optJSONArray("tracks")?.let { array ->
            List(array.length()) { index -> array.optJSONObject(index) }.mapNotNull { item ->
                item ?: return@mapNotNull null
                val hash = item.optString("hash")
                if (hash.isBlank()) return@mapNotNull null
                AudioTrack(
                    hash = hash,
                    workId = id,
                    workTitle = workItem.title,
                    title = item.optString("title"),
                    streamUrl = item.optString("streamUrl"),
                    downloadUrl = item.optString("downloadUrl"),
                    durationSec = item.optDouble("durationSec"),
                    size = item.optLong("size"),
                    folders = item.optJSONArray("folders").strings(),
                    versionGroup = item.optString("versionGroup"),
                    scripts = item.optJSONArray("scripts")?.let { scripts ->
                        List(scripts.length()) { i -> scripts.optJSONObject(i) }.mapNotNull { script ->
                            script ?: return@mapNotNull null
                            val url = script.optString("url")
                            if (url.isBlank()) return@mapNotNull null
                            val title = script.optString("title")
                            val folders = script.optJSONArray("folders").strings()
                            val language = script.optString("language")
                                .takeIf { it.isNotBlank() }
                                ?.let { runCatching { ScriptLanguage.valueOf(it) }.getOrNull() }
                            ScriptRef(
                                url = url,
                                title = title,
                                folders = folders,
                                language = language ?: ScriptLanguageRules.infer(title, folders),
                            )
                        }
                    }.orEmpty(),
                    nsfw = workItem.nsfw,
                ).let { it.copy(versionGroup = AudioOrdering.tag(it)) }
            }
        }.orEmpty()
        return WorkDetail(
            work = workItem,
            tracks = tracks,
            authorNames = json.optJSONArray("authors").strings(),
            price = json.optInt("price"),
            rateCount = json.optInt("rateCount"),
        )
    }

    private fun JSONArray?.strings(): List<String> {
        if (this == null) return emptyList()
        return List(length()) { optString(it) }.filter { it.isNotBlank() }
    }
}
