package com.asmr.player.download

import android.content.Context
import com.asmr.player.domain.AudioOrdering
import com.asmr.player.domain.AudioTrack
import com.asmr.player.domain.ScriptRef
import com.asmr.player.domain.WorkDetail
import com.asmr.player.domain.WorkItem
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

data class ManifestTrack(
    val hash: String,
    val title: String,
    val folders: List<String>,
    val size: Long,
    val sourceUrl: String,
    val scripts: List<String>,
)

data class WorkManifest(
    val workId: Long,
    val title: String,
    val circle: String,
    val tags: List<String>,
    val authors: List<String>,
    val language: String,
    val coverPath: String,
    val nsfw: Boolean,
    val signature: String,
    val updatedAt: Long,
    val syncedAt: Long,
    val tracks: List<ManifestTrack>,
    val upstreamSignature: String,
    val upstreamTotal: Int,
) {

    fun toJson(): JSONObject = JSONObject().apply {
        put("schema", SCHEMA)
        put("workId", workId)
        put("title", title)
        put("circle", circle)
        put("tags", JSONArray().apply { tags.forEach { put(it) } })
        put("authors", JSONArray().apply { authors.forEach { put(it) } })
        put("language", language)
        put("coverPath", coverPath)
        put("nsfw", nsfw)
        put("signature", signature)
        put("updatedAt", updatedAt)
        put("syncedAt", syncedAt)
        put("upstreamSignature", upstreamSignature)
        put("upstreamTotal", upstreamTotal)
        put("tracks", JSONArray().apply {
            tracks.forEach { track ->
                put(JSONObject().apply {
                    put("hash", track.hash)
                    put("title", track.title)
                    put("folders", JSONArray().apply { track.folders.forEach { put(it) } })
                    put("size", track.size)
                    put("sourceUrl", track.sourceUrl)
                    put("scripts", JSONArray().apply { track.scripts.forEach { put(it) } })
                })
            }
        })
    }

    fun audioTracks(): List<AudioTrack> = tracks.map { track ->
        AudioTrack(
            hash = track.hash,
            workId = workId,
            workTitle = title,
            title = track.title,
            streamUrl = track.sourceUrl,
            downloadUrl = track.sourceUrl,
            durationSec = 0.0,
            size = track.size,
            folders = track.folders,
            nsfw = nsfw,
            scripts = track.scripts.map { url -> ScriptRef(url, track.title, track.folders) },
        ).let { it.copy(versionGroup = AudioOrdering.tag(it)) }
    }

    companion object {
        const val SCHEMA = 2
    }
}

object OfflineManifest {

    private const val DIR = "work_manifest"

    private fun dir(context: Context): File =
        File(context.filesDir, DIR).apply { if (!exists()) mkdirs() }

    fun file(context: Context, workId: Long): File = File(dir(context), "$workId.json")

    fun read(context: Context, workId: Long): WorkManifest? {
        if (workId <= 0L) return null
        val target = file(context, workId)
        if (!target.exists()) return null
        return runCatching { parse(JSONObject(target.readText())) }.getOrNull()
    }

    fun write(context: Context, manifest: WorkManifest): Boolean {
        if (manifest.workId <= 0L) return false
        return runCatching {
            file(context, manifest.workId).writeText(manifest.toJson().toString())
            true
        }.getOrDefault(false)
    }

    fun delete(context: Context, workId: Long) {
        runCatching { file(context, workId).delete() }
    }

    fun signature(tracks: List<AudioTrack>): String {
        val text = tracks.joinToString("\n") { track ->
            track.hash + "\u0001" + track.title + "\u0001" + track.folders.joinToString("/") +
                "\u0001" + track.scripts.joinToString("|") { it.url }
        }
        val digest = MessageDigest.getInstance("SHA-1").digest(text.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun of(detail: WorkDetail, tracks: List<AudioTrack>): WorkManifest = WorkManifest(
        workId = detail.work.id,
        title = detail.work.title,
        circle = detail.work.circleName,
        tags = detail.work.tags,
        authors = detail.authorNames,
        language = detail.work.languageLabel.orEmpty(),
        coverPath = detail.work.coverPath,
        nsfw = detail.work.nsfw,
        signature = signature(tracks),
        updatedAt = System.currentTimeMillis(),
        syncedAt = System.currentTimeMillis(),
        tracks = tracks.map(::entry),
        upstreamSignature = signature(detail.tracks),
        upstreamTotal = detail.tracks.size,
    )

    fun ofWork(work: WorkItem, tracks: List<AudioTrack>): WorkManifest = WorkManifest(
        workId = work.id,
        title = work.title,
        circle = work.circleName,
        tags = work.tags,
        authors = emptyList(),
        language = work.languageLabel.orEmpty(),
        coverPath = work.coverPath,
        nsfw = work.nsfw,
        signature = signature(tracks),
        updatedAt = System.currentTimeMillis(),
        syncedAt = 0L,
        tracks = tracks.map(::entry),
        upstreamSignature = "",
        upstreamTotal = 0,
    )

    fun ofTracks(
        tracks: List<AudioTrack>,
        title: String,
        coverPath: String,
        nsfw: Boolean,
    ): WorkManifest {
        val first = tracks.first()
        return WorkManifest(
            workId = first.workId,
            title = title.ifBlank { first.workTitle },
            circle = "",
            tags = emptyList(),
            authors = emptyList(),
            language = "",
            coverPath = coverPath,
            nsfw = nsfw,
            signature = signature(tracks),
            updatedAt = System.currentTimeMillis(),
            syncedAt = 0L,
            tracks = tracks.map(::entry),
            upstreamSignature = "",
            upstreamTotal = 0,
        )
    }

    fun merge(current: WorkManifest?, incoming: WorkManifest): WorkManifest {
        if (current == null) return incoming
        val incomingHashes = incoming.tracks.map { it.hash }.toSet()
        val localOnly = current.tracks.filter { it.hash !in incomingHashes }
        return incoming.copy(
            tracks = incoming.tracks + localOnly,
            circle = incoming.circle.ifBlank { current.circle },
            tags = incoming.tags.ifEmpty { current.tags },
            authors = incoming.authors.ifEmpty { current.authors },
            language = incoming.language.ifBlank { current.language },
            coverPath = incoming.coverPath.ifBlank { current.coverPath },
            upstreamSignature = incoming.upstreamSignature.ifBlank { current.upstreamSignature },
            upstreamTotal = if (incoming.upstreamTotal > 0) incoming.upstreamTotal else current.upstreamTotal,
            syncedAt = maxOf(incoming.syncedAt, current.syncedAt),
        )
    }

    fun track(hash: String, title: String, folders: List<String>, size: Long, sourceUrl: String, scripts: List<String>) =
        ManifestTrack(hash, title, folders, size, sourceUrl, scripts)

    fun audioOf(track: ManifestTrack, workId: Long, workTitle: String, nsfw: Boolean): AudioTrack = AudioTrack(
        hash = track.hash,
        workId = workId,
        workTitle = workTitle,
        title = track.title,
        streamUrl = track.sourceUrl,
        downloadUrl = track.sourceUrl,
        durationSec = 0.0,
        size = track.size,
        folders = track.folders,
        nsfw = nsfw,
        scripts = track.scripts.map { url -> ScriptRef(url, track.title, track.folders) },
    ).let { it.copy(versionGroup = AudioOrdering.tag(it)) }

    fun metaJson(manifest: WorkManifest): JSONObject = JSONObject().apply {
        put("workId", manifest.workId)
        put("title", manifest.title)
        put("circle", manifest.circle)
        put("tags", JSONArray().apply { manifest.tags.forEach { put(it) } })
        put("authorNames", JSONArray().apply { manifest.authors.forEach { put(it) } })
        put("language", manifest.language)
        put("coverPath", manifest.coverPath)
        put("nsfw", manifest.nsfw)
        put("updatedAt", manifest.updatedAt)
    }

    private fun entry(track: AudioTrack): ManifestTrack = ManifestTrack(
        hash = track.hash,
        title = track.title,
        folders = track.folders,
        size = track.size,
        sourceUrl = track.streamUrl.ifBlank { track.downloadUrl },
        scripts = track.scripts.map { it.url },
    )

    fun parse(json: JSONObject): WorkManifest? {
        if (json.optInt("schema", 0) != WorkManifest.SCHEMA) return null
        val workId = json.optLong("workId")
        if (workId <= 0L) return null
        val tracks = json.optJSONArray("tracks")?.let { array ->
            List(array.length()) { index -> array.optJSONObject(index) }.mapNotNull { item ->
                item ?: return@mapNotNull null
                val hash = item.optString("hash")
                if (hash.isBlank()) return@mapNotNull null
                ManifestTrack(
                    hash = hash,
                    title = item.optString("title"),
                    folders = item.optJSONArray("folders").toList(),
                    size = item.optLong("size"),
                    sourceUrl = item.optString("sourceUrl"),
                    scripts = item.optJSONArray("scripts").toList(),
                )
            }
        }.orEmpty()
        return WorkManifest(
            workId = workId,
            title = json.optString("title"),
            circle = json.optString("circle"),
            tags = json.optJSONArray("tags").toList(),
            authors = json.optJSONArray("authors").toList(),
            language = json.optString("language"),
            coverPath = json.optString("coverPath"),
            nsfw = json.optBoolean("nsfw"),
            signature = json.optString("signature"),
            updatedAt = json.optLong("updatedAt"),
            syncedAt = json.optLong("syncedAt"),
            tracks = tracks,
            upstreamSignature = json.optString("upstreamSignature"),
            upstreamTotal = json.optInt("upstreamTotal"),
        )
    }

    private fun JSONArray?.toList(): List<String> {
        if (this == null) return emptyList()
        return List(length()) { optString(it) }.filter { it.isNotBlank() }
    }
}
