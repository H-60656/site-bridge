package com.asmr.player.ui.screens.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import android.content.Context
import android.net.Uri
import com.asmr.player.data.local.DownloadEntity
import com.asmr.player.data.local.storedLocation
import com.asmr.player.data.local.DownloadState
import com.asmr.player.data.local.FavoriteEntity
import com.asmr.player.data.local.HistoryEntity
import com.asmr.player.data.translate.MetaTranslationKind
import com.asmr.player.data.translate.metaTranslation
import com.asmr.player.domain.AudioOrdering
import com.asmr.player.domain.AudioTrack
import com.asmr.player.domain.PlaybackScope
import com.asmr.player.domain.ScriptRef
import com.asmr.player.data.repo.AsmrRepository
import com.asmr.player.data.repo.LibraryRepository
import com.asmr.player.data.local.WorkCache
import com.asmr.player.download.CacheStatus
import com.asmr.player.download.DownloadStorage
import com.asmr.player.download.DownloadManager
import com.asmr.player.download.DownloadRuntime
import com.asmr.player.download.LocalImporter
import com.asmr.player.download.OfflineCacheSync
import com.asmr.player.download.OfflineManifest
import com.asmr.player.player.PlaybackExtras
import com.asmr.player.player.PlaybackQueue
import com.asmr.player.player.PlayerConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class LibraryViewModel(
    private val repository: AsmrRepository,
    private val library: LibraryRepository,
    private val downloadManager: DownloadManager,
    private val playbackQueue: PlaybackQueue,
) : ViewModel() {

    val favorites: StateFlow<List<FavoriteEntity>> = library.favorites
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val history: StateFlow<List<HistoryEntity>> = library.history
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val cacheStatus: StateFlow<Map<Long, CacheStatus>> = OfflineCacheSync.status

    val downloads: StateFlow<List<DownloadEntity>> = library.downloads
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val downloadProjects: StateFlow<List<DownloadProject>> = library.downloads
        .map { downloads ->
            downloads.groupBy { it.workId }.map { (workId, entities) ->
                DownloadProject.of(workId, entities)
            }
        }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val downloadedBytes: StateFlow<Long> = library.downloadedBytes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    private val _localImported = MutableStateFlow(0)
    val localImported: StateFlow<Int> = _localImported.asStateFlow()

    fun scanLocal(context: Context) {
        viewModelScope.launch {
            val count = runCatching { LocalImporter.scan(context.applicationContext, library) }.getOrDefault(0)
            _localImported.value = count
        }
    }

    private val _tab = MutableStateFlow(0)
    val tab: StateFlow<Int> = _tab.asStateFlow()

    fun selectTab(index: Int) {
        _tab.value = index
    }

    fun playFavorite(entity: FavoriteEntity) {
        viewModelScope.launch {
            val tracks = playbackTracks(entity.workId)
            if (tracks.isEmpty()) return@launch
            val resume = library.resumeTrackOf(entity.workId)
            val selection = PlaybackScope.select(tracks, resume?.first, resume?.second ?: 0L)
            if (selection.tracks.isEmpty()) return@launch
            val items = playbackQueue.build(selection.tracks, entity.coverPath, entity.nsfw)
            PlayerConnection.playQueue(items, selection.index, selection.positionMs)
        }
    }

    fun playHistory(entity: HistoryEntity) {
        viewModelScope.launch {
            val tracks = playbackTracks(entity.workId)
            if (tracks.isEmpty()) return@launch
            val selection = PlaybackScope.select(tracks, entity.trackHash, entity.positionMs)
            if (selection.tracks.isEmpty()) return@launch
            val items = playbackQueue.build(selection.tracks, entity.coverPath, entity.nsfw)
            PlayerConnection.playQueue(items, selection.index, selection.positionMs)
        }
    }

    fun playDownload(entity: DownloadEntity) {
        viewModelScope.launch {
            val stored = entity.storedLocation()
            val localUri = if (stored.startsWith("content:")) {
                Uri.parse(stored)
            } else {
                val file = File(stored)
                if (!file.exists()) return@launch
                Uri.fromFile(file)
            }
            val folders = entity.folders.split(" / ").filter { it.isNotBlank() }
            val translations = library.metaTranslations.first()
            val displayTitle = translations.metaTranslation(MetaTranslationKind.TRACK_TITLE, entity.trackTitle)
            val displayWorkTitle = translations.metaTranslation(MetaTranslationKind.WORK_TITLE, entity.workTitle)
            val extras = android.os.Bundle().apply {
                putLong(PlaybackExtras.KEY_WORK_ID, entity.workId)
                putString(PlaybackExtras.KEY_COVER_PATH, entity.coverPath)
                putString(PlaybackExtras.KEY_TRACK_HASH, entity.trackHash)
                putBoolean(PlaybackExtras.KEY_NSFW, entity.nsfw)
                putString(PlaybackExtras.KEY_SOURCE_WORK_TITLE, entity.workTitle)
                putString(PlaybackExtras.KEY_SOURCE_TRACK_TITLE, entity.trackTitle)
                val scripts = buildList {
                    if (entity.scriptPath.isNotBlank()) {
                        val url = if (entity.scriptPath.startsWith("content:")) entity.scriptPath
                        else "file://${entity.scriptPath}"
                        add(ScriptRef(url, entity.trackTitle, folders))
                    }
                    addAll(
                        ScriptRef.decode(entity.scripts).filter {
                            it.url.startsWith("http://") || it.url.startsWith("https://")
                        },
                    )
                }
                if (scripts.isNotEmpty()) {
                    putString(
                        PlaybackExtras.KEY_SCRIPTS,
                        scripts.joinToString("\n") { it.encode() },
                    )
                }
            }
            val artwork = com.asmr.player.data.remote.ApiUrls.resolveCover(
                entity.coverPath,
                repository.proxyBase(),
                repository.mode.value,
            )
            val metadata = MediaMetadata.Builder()
                .setTitle(displayTitle)
                .setArtist(displayWorkTitle)
                // 与 MediaItemFactory 保持一致，缺失会让续播记录的版本目录为空。
                .setAlbumTitle(entity.folders)
                // 与 MediaItemFactory 一致：敏感作品不把封面推到通知/锁屏。
                .setArtworkUri(if (entity.nsfw || artwork.isBlank()) null else Uri.parse(artwork))
                .setExtras(extras)
                .build()
            val item = MediaItem.Builder()
                .setUri(localUri)
                .setMediaId(entity.trackHash)
                .setMediaMetadata(metadata)
                .build()
            PlayerConnection.playQueue(listOf(item), 0, 0L)
        }
    }

    fun setFavoriteStatus(workId: Long, status: Int) {
        viewModelScope.launch { library.updateFavoriteStatus(workId, status) }
    }

    fun removeFavorite(workId: Long) {
        viewModelScope.launch { library.removeFavorite(workId) }
    }

    fun clearHistory() {
        viewModelScope.launch { library.clearHistory() }
    }

    fun removeHistory(workId: Long) {
        viewModelScope.launch { library.removeHistory(workId) }
    }

    fun deleteDownload(entity: DownloadEntity) {
        downloadManager.delete(entity)
    }

    fun pauseDownload(entity: DownloadEntity) = downloadManager.pause(entity.trackHash)

    fun resumeDownload(entity: DownloadEntity) = downloadManager.resume(entity.trackHash)

    fun cancelDownload(entity: DownloadEntity) = downloadManager.cancel(entity.trackHash)

    fun clearFinishedTasks() = downloadManager.clearFinishedTasks()

    fun playProject(project: DownloadProject) {
        viewModelScope.launch {
            val entries = project.entries.filter { it.state == DownloadState.DONE }
            if (entries.isEmpty()) return@launch
            val tracks = entries.map(::offlineTrack)
            val resume = library.resumeTrackOf(project.workId)
            val selection = PlaybackScope.select(tracks, resume?.first, resume?.second ?: 0L)
            if (selection.tracks.isEmpty()) return@launch
            val items = playbackQueue.build(selection.tracks, project.coverPath, project.nsfw)
            PlayerConnection.playQueue(items, selection.index, selection.positionMs)
        }
    }

    private suspend fun playbackTracks(workId: Long): List<AudioTrack> {
        val local = withContext(Dispatchers.IO) {
            val detail = library.offlineDetail(workId) ?: return@withContext emptyList()
            val expected = OfflineManifest.read(com.asmr.player.AsmrApp.instance, workId)?.tracks?.size
            if (expected != null && detail.tracks.size < expected) emptyList() else detail.tracks
        }
        if (local.isNotEmpty()) return local
        return repository.tracks(workId).getOrNull().orEmpty()
    }

    fun repairProject(project: DownloadProject) {
        viewModelScope.launch {
            val app = com.asmr.player.AsmrApp.instance
            val manifest = OfflineManifest.read(app, project.workId)
            val remote = repository.detail(project.workId, preferCache = false).getOrNull()
            val expected = remote?.tracks?.takeIf { it.isNotEmpty() } ?: manifest?.audioTracks()
                ?: return@launch
            if (remote != null) {
                val fresh = OfflineManifest.of(remote, remote.tracks)
                OfflineManifest.write(app, fresh)
                WorkCache.saveMeta(app, project.workId, OfflineManifest.metaJson(fresh))
                OfflineCacheSync.ensureAssets(app, fresh)
            } else {
                manifest?.let { OfflineCacheSync.ensureAssets(app, it) }
            }
            val downloads = library.findDownloads(expected.map { it.hash })
            val missing = expected.filter { track ->
                val entity = downloads[track.hash]
                entity == null || entity.state != DownloadState.DONE ||
                    !DownloadStorage.isReadable(app, entity.storedLocation())
            }
            if (missing.isNotEmpty()) {
                val cover = remote?.work?.coverPath?.takeIf { it.isNotBlank() }
                    ?: manifest?.coverPath
                    ?: project.coverPath
                downloadManager.enqueueAll(missing, cover, remote?.work)
            }
            if (remote != null) OfflineCacheSync.markUpstreamSynced(project.workId)
            OfflineCacheSync.verifyAll(app, library)
            OfflineCacheSync.repairScriptsNow(app, library, project.workId)
            OfflineCacheSync.verifyAll(app, library)
        }
    }

    fun deleteProject(project: DownloadProject) {
        viewModelScope.launch {
            project.entries.forEach { DownloadRuntime.cancel(it.trackHash) }
            library.deleteWorkDownloads(project.workId, project.entries)
        }
    }

    fun retryDownload(entity: DownloadEntity) {
        downloadManager.cancel(entity.trackHash)
        downloadManager.enqueue(offlineTrack(entity), entity.coverPath)
    }

    private fun offlineTrack(entity: DownloadEntity): AudioTrack {
        val folders = entity.folders.split(" / ").filter { it.isNotBlank() }
        val scripts = buildList {
            if (entity.scriptPath.isNotBlank()) {
                val url = if (entity.scriptPath.startsWith("content:")) entity.scriptPath
                else "file://${entity.scriptPath}"
                add(ScriptRef(url, entity.trackTitle, folders))
            }
            addAll(ScriptRef.decode(entity.scripts))
        }
        return AudioTrack(
            hash = entity.trackHash,
            workId = entity.workId,
            workTitle = entity.workTitle,
            title = entity.trackTitle,
            streamUrl = entity.sourceUrl,
            downloadUrl = entity.sourceUrl,
            durationSec = 0.0,
            size = entity.totalBytes,
            folders = folders,
            localPath = entity.storedLocation(),
            nsfw = entity.nsfw,
            scripts = scripts,
        ).let { it.copy(versionGroup = AudioOrdering.tag(it)) }
    }
}

data class DownloadProject(
    val workId: Long,
    val title: String,
    val coverPath: String,
    val total: Int,
    val done: Int,
    val failed: Int,
    val bytes: Long,
    val scripts: Int,
    val playable: DownloadEntity?,
    val entries: List<DownloadEntity>,
    val nsfw: Boolean,
) {
    companion object {
        fun of(
            workId: Long,
            entries: List<DownloadEntity>,
        ): DownloadProject {
            val doneEntries = entries.filter { it.state == DownloadState.DONE }
            return DownloadProject(
                workId = workId,
                title = entries.first().workTitle,
                coverPath = entries.first().coverPath,
                total = entries.size,
                done = doneEntries.size,
                failed = entries.count { it.state == DownloadState.FAILED },
                bytes = doneEntries.sumOf { it.totalBytes },
                scripts = entries.count {
                    it.scriptPath.isNotBlank() &&
                        DownloadStorage.isReadable(com.asmr.player.AsmrApp.instance, it.scriptPath)
                },
                playable = doneEntries.firstOrNull(),
                entries = entries,
                nsfw = entries.any { it.nsfw },
            )
        }
    }
}
