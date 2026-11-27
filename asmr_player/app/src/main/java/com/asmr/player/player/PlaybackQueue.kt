package com.asmr.player.player

import androidx.media3.common.MediaItem
import com.asmr.player.data.local.DownloadState
import com.asmr.player.data.local.storedLocation
import com.asmr.player.data.repo.AsmrRepository
import com.asmr.player.data.repo.LibraryRepository
import com.asmr.player.data.translate.MetaTranslationKind
import com.asmr.player.data.translate.metaTranslation
import com.asmr.player.domain.AudioTrack
import com.asmr.player.domain.ScriptRef
import com.asmr.player.domain.forTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

class PlaybackQueue(
    private val asmr: AsmrRepository,
    private val library: LibraryRepository,
) {

    suspend fun build(
        tracks: List<AudioTrack>,
        coverPath: String,
        nsfw: Boolean = false,
    ): List<MediaItem> = withContext(Dispatchers.IO) {
        val mode = asmr.mode.value
        val baseUrl = asmr.proxyBase()
        // 一次批量查询替代逐轨查询（大队列时原先要发 N 次 Room 请求）。
        val downloads = library.findDownloads(tracks.map { it.hash })
        val translations = library.metaTranslations.first()
        val workId = tracks.firstOrNull()?.workId ?: 0L
        val workDownloaded = downloads.values.any { it.state == DownloadState.DONE && it.workId == workId }
        val sharedLocal = library.sharedLocalScript(workId)
        val localByHash = tracks.associate { track ->
            track.hash to localStored(
                downloads[track.hash]?.takeIf { it.state == DownloadState.DONE }?.storedLocation(),
            )
        }
        val allDownloadedRecords = tracks.all { downloads[it.hash]?.state == DownloadState.DONE }
        var shared = library.mergeSharedScripts(workId, tracks.flatMap { it.scripts })
        if (!allDownloadedRecords && shared.isEmpty() && tracks.any { it.scripts.isEmpty() }) {
            shared = withTimeoutOrNull(6_000L) { asmr.detail(workId).getOrNull() }
                ?.let { detail ->
                    library.mergeSharedScripts(workId, detail.tracks.flatMap { it.scripts })
                }.orEmpty()
        }
        tracks.map { track ->
            val sharedForTrack = shared.forTrack(track.folders.joinToString(" / "), track.title)
            val download = downloads[track.hash]?.takeIf { it.state == DownloadState.DONE }
            val stored = download?.storedLocation()
            val useLocal = localByHash[track.hash] == true
            if (stored != null && !useLocal) {
                com.asmr.player.util.AppLog.e("PLAY", "离线记录存在但文件不可读，改用在线：$stored")
            }
            val downloaded = stored?.takeIf { useLocal }
            val localScript = (download?.scriptPath?.takeIf { library.scriptReadable(it) } ?: sharedLocal)
                ?.takeIf { it.isNotBlank() }
            val readableRefs = track.scripts.filter { ref ->
                val local = ref.url.startsWith("content:") || ref.url.startsWith("file:")
                !local || library.scriptReadable(ref.url)
            }
            val scripts = when {
                download != null -> localScript?.let {
                    listOf(ScriptRef(if (it.startsWith("content:")) it else "file://$it", track.title, track.folders))
                } ?: readableRefs.takeIf { it.isNotEmpty() } ?: sharedForTrack
                readableRefs.isNotEmpty() -> readableRefs
                else -> sharedForTrack
            }
            val displayTitle = if (download != null) {
                translations.metaTranslation(MetaTranslationKind.TRACK_TITLE, track.title)
            } else {
                track.title
            }
            val displayWorkTitle = if (workDownloaded) {
                translations.metaTranslation(MetaTranslationKind.WORK_TITLE, track.workTitle)
            } else {
                track.workTitle
            }
            MediaItemFactory.create(
                track.copy(scripts = scripts),
                baseUrl,
                coverPath,
                downloaded,
                mode,
                nsfw,
                displayTitle,
                displayWorkTitle,
            )
        }
    }

    suspend fun buildItem(
        track: AudioTrack,
        coverPath: String,
        nsfw: Boolean = track.nsfw,
    ): MediaItem = build(listOf(track), coverPath, nsfw).first()

    suspend fun resumePosition(trackHash: String, workId: Long): Long = library.positionOf(trackHash, workId)

    private fun localStored(stored: String?): Boolean =
        stored != null && (stored.startsWith("content:") || File(stored).exists())
}
