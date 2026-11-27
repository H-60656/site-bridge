package com.asmr.player.download

import android.content.Context
import com.asmr.player.AsmrApp
import com.asmr.player.data.local.DownloadEntity
import com.asmr.player.data.local.storedLocation
import com.asmr.player.data.local.DownloadState
import com.asmr.player.data.repo.LibraryRepository
import com.asmr.player.domain.AudioTrack
import com.asmr.player.domain.forTrack
import com.asmr.player.domain.WorkItem
import com.asmr.player.player.QueueSubtitlePrefetcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import com.asmr.player.util.AppLog
import java.io.File

class DownloadManager(
    private val context: Context,
    private val library: LibraryRepository,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun enqueue(track: AudioTrack, coverPath: String, work: WorkItem? = null) {
        scope.launch {
            val filled = withSharedScripts(track)
            QueueSubtitlePrefetcher.prefetchTracks(listOf(filled))
            writeManifest(listOf(filled), coverPath, work)
            val entity = prepare(filled, coverPath) ?: return@launch
            library.upsertDownload(entity)
            DownloadRuntime.startService(context)
        }
    }

    fun enqueueAll(tracks: List<AudioTrack>, coverPath: String, work: WorkItem? = null) {
        scope.launch {
            val filledTracks = withSharedScripts(tracks)
            QueueSubtitlePrefetcher.prefetchTracks(filledTracks)
            writeManifest(filledTracks, coverPath, work)
            val entities = filledTracks.mapNotNull { prepare(it, coverPath) }
            entities.forEach { library.upsertDownload(it) }
            if (entities.isNotEmpty()) DownloadRuntime.startService(context)
        }
    }

    fun pause(trackHash: String) {
        DownloadRuntime.pause(trackHash)
        scope.launch { library.setDownloadState(trackHash, DownloadState.PAUSED) }
    }

    fun resume(trackHash: String) {
        DownloadRuntime.resume(trackHash)
        scope.launch {
            library.setDownloadState(trackHash, DownloadState.QUEUED)
            DownloadRuntime.startService(context)
        }
    }

    fun clearFinishedTasks() {
        scope.launch { library.clearFinishedTasks() }
    }

    fun cancel(trackHash: String) {
        DownloadRuntime.cancel(trackHash)
        scope.launch {
            library.updateDownloadProgress(trackHash, DownloadState.CANCELLED, 0L)
        }
    }

    fun delete(entity: DownloadEntity) {
        DownloadRuntime.clear(entity.trackHash)
        scope.launch { library.deleteDownload(entity) }
    }

    private suspend fun adoptLocalRow(track: AudioTrack): DownloadEntity? {
        val rows = library.downloadsOf(track.workId)
        if (rows.isEmpty()) return null
        val wanted = normalizeTrackName(track.title)
        val candidate = rows.firstOrNull { row ->
            val hash = row.trackHash
            if (hash == track.hash) return@firstOrNull false
            if (row.state != DownloadState.DONE) return@firstOrNull false
            if (!DownloadStorage.isReadable(context, row.storedLocation())) return@firstOrNull false
            if (hash.startsWith("local-")) {
                normalizeTrackName(row.fileName) == wanted ||
                    normalizeTrackName(row.trackTitle) == wanted
            } else {
                false
            }
        } ?: return null
        runCatching {
            library.rekeyDownload(candidate.trackHash, track.hash, track.title, track.workTitle)
        }.onSuccess {
            AppLog.i("DL", "沿用本地已有文件 ${candidate.fileName} → ${track.title}")
            return candidate
        }.onFailure {
            AppLog.w("DL", "本地文件接管失败 ${candidate.fileName}：${it.message}")
        }
        return null
    }

    private fun normalizeTrackName(raw: String): String =
        raw.substringBeforeLast('.').substringAfterLast('/').trim().lowercase()

    private fun writeManifest(tracks: List<AudioTrack>, coverPath: String, work: WorkItem?) {
        if (tracks.isEmpty()) return
        val workId = tracks.first().workId
        val fresh = if (work != null) {
            OfflineManifest.ofWork(work, tracks)
        } else {
            OfflineManifest.ofTracks(
                tracks = tracks,
                title = tracks.first().workTitle,
                coverPath = coverPath,
                nsfw = tracks.first().nsfw,
            )
        }
        val merged = OfflineManifest.merge(OfflineManifest.read(context, workId), fresh)
        OfflineManifest.write(context, merged)
        AppLog.i("CACHE", "写入清单 work=$workId 轨道=${merged.tracks.size} 先行")
    }

    private suspend fun withSharedScripts(track: AudioTrack): AudioTrack = withSharedScripts(listOf(track)).first()

    private suspend fun withSharedScripts(tracks: List<AudioTrack>): List<AudioTrack> {
        if (tracks.isEmpty()) return tracks
        val workId = tracks.first().workId
        var shared = library.mergeSharedScripts(workId, tracks.flatMap { it.scripts })
        if (shared.isEmpty() && tracks.any { it.scripts.isEmpty() }) {
            shared = withTimeoutOrNull(6_000L) {
                AsmrApp.instance.asmr.detail(workId, preferCache = true).getOrNull()
            }
                ?.let { detail ->
                    library.mergeSharedScripts(workId, detail.tracks.flatMap { it.scripts })
                }
                .orEmpty()
        }
        if (shared.isEmpty()) return tracks
        return tracks.map { track ->
            if (track.scripts.isEmpty()) {
                val matched = shared.forTrack(track.folders.joinToString(" / "), track.title)
                if (matched.isNotEmpty()) track.copy(scripts = matched) else track
            } else {
                track
            }
        }
    }

    private suspend fun prepare(track: AudioTrack, coverPath: String): DownloadEntity? {
        val existing = library.findDownload(track.hash)
        if (existing != null) {
            val fileExists = DownloadStorage.isReadable(context, existing.storedLocation())
            if (existing.state == DownloadState.DONE && fileExists) return null
            val tree = AsmrApp.instance.settings.settings.first().downloadTree
            val treeLost = tree.isNotBlank() && !DownloadStorage.hasTreePermission(context, tree)
            if (existing.state == DownloadState.DONE && treeLost &&
                existing.storedLocation().startsWith("content:")
            ) {
                AppLog.w("DL", "下载目录权限失效，暂不重下 ${existing.trackTitle}")
                return null
            }
            if (existing.state == DownloadState.RUNNING || existing.state == DownloadState.QUEUED) return null
        }
        adoptLocalRow(track)?.let { return null }
        val extension = if (track.streamUrl.contains("asmrhentai.net")) "opus" else "wav"
        val target = File(
            DownloadFiles.directory(context, track.workId),
            DownloadFiles.fileName(track.hash, track.title, extension),
        )
        DownloadRuntime.clearState(track.hash)
        return DownloadEntity(
            trackHash = track.hash,
            workId = track.workId,
            workTitle = track.workTitle,
            trackTitle = track.title,
            coverPath = coverPath,
            sourceUrl = track.streamUrl,
            fileName = target.name,
            localPath = target.absolutePath,
            localUri = "",
            folders = track.folders.joinToString(" / "),
            scripts = track.scripts.joinToString("\n") { it.encode() },
            scriptPath = "",
            totalBytes = track.size,
            downloadedBytes = 0L,
            nsfw = track.nsfw,
            state = DownloadState.QUEUED,
            createdAt = System.currentTimeMillis(),
            errorMessage = "",
        )
    }
}
