package com.asmr.player.ui.screens.detail

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.asmr.player.data.repo.AsmrRepository
import com.asmr.player.data.repo.LibraryRepository
import com.asmr.player.data.prefs.SettingsStore
import com.asmr.player.data.translate.MetadataTranslator
import com.asmr.player.data.translate.TranslationLanguage
import com.asmr.player.data.translate.withMetaTranslations
import com.asmr.player.domain.AudioOrdering
import com.asmr.player.domain.AudioTrack
import com.asmr.player.domain.WorkDetail
import com.asmr.player.domain.friendlyMessage
import com.asmr.player.download.DownloadManager
import com.asmr.player.player.PlaybackQueue
import com.asmr.player.player.PlayerConnection
import com.asmr.player.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class DetailUiState(
    val loading: Boolean = true,
    val detail: WorkDetail? = null,
    val error: String? = null,
    val favoriteStatus: Int? = null,
    val selectedFolder: String? = null,
    val selectedVersion: String? = null,
    val translations: Map<String, String> = emptyMap(),
    val originalTitle: String? = null,
    val originalLanguage: String? = null,
)

class DetailViewModel(
    private val workId: Long,
    private val repository: AsmrRepository,
    private val library: LibraryRepository,
    private val settings: SettingsStore,
    private val downloadManager: DownloadManager,
    private val playbackQueue: PlaybackQueue,
) : ViewModel() {

    private val _state = MutableStateFlow(DetailUiState())
    val state: StateFlow<DetailUiState> = _state.asStateFlow()

    private var loadJob: Job? = null
    private var generation = 0
    private var rawDetail: WorkDetail? = null
    private var metaTranslations: Map<String, String> = emptyMap()

    private fun display(detail: WorkDetail): WorkDetail = detail.withMetaTranslations(metaTranslations)

    val downloadStates: StateFlow<Map<String, Int>> = library.downloads
        .map { list -> list.associate { it.trackHash to it.state } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    init {
        viewModelScope.launch {
            library.metaTranslations.collect { translations ->
                metaTranslations = translations
                _state.update { it.copy(translations = metaTranslations) }
                rawDetail?.let { detail ->
                    _state.update {
                        it.copy(detail = display(detail), translations = metaTranslations)
                    }
                }
            }
        }
        load()
    }

    fun load() {
        // 与 SearchViewModel / HomeViewModel 一致：取消在途请求并用 generation
        // 拦截过期结果，快速重试点击时旧结果不能覆盖新结果。
        loadJob?.cancel()
        val token = ++generation
        _state.update { it.copy(loading = true, error = null) }
        loadJob = viewModelScope.launch {
            val remote = async(Dispatchers.IO) { repository.detail(workId) }
            val offline = withContext(Dispatchers.IO) { library.offlineDetail(workId) }
            if (token != generation) return@launch
            if (offline != null) {
                val status = library.findFavorite(workId)?.status
                rawDetail = offline
                _state.update {
                    it.copy(
                        loading = false,
                        detail = display(offline),
                        favoriteStatus = status,
                        translations = metaTranslations,
                        originalTitle = offline.work.title,
                        originalLanguage = TranslationLanguage.label(offline.work.title),
                    )
                }
                translate(offline)
            }
            val result = remote.await()
            if (token != generation) return@launch
            result
                .onSuccess { detail ->
                    val status = library.findFavorite(workId)?.status
                    rawDetail = detail
                    _state.update {
                        it.copy(
                            loading = false,
                            detail = display(detail),
                            favoriteStatus = status,
                            translations = metaTranslations,
                            originalTitle = detail.work.title,
                            originalLanguage = TranslationLanguage.label(detail.work.title),
                        )
                    }
                    translate(detail)
                }
                .onFailure { throwable ->
                    if (offline != null) {
                        AppLog.i(
                            "DETAIL",
                            "离线详情已先行展示 work=$workId 轨道=${offline.tracks.size} 远端刷新失败=${throwable.message}",
                        )
                        return@onFailure
                    }
                    val cached = library.offlineDetail(workId)
                    if (cached != null) {
                        AppLog.i(
                            "DETAIL",
                            "离线详情 work=$workId 轨道=${cached.tracks.size} 原因=${throwable.message}",
                        )
                        val status = library.findFavorite(workId)?.status
                        rawDetail = cached
                        _state.update {
                            it.copy(
                                loading = false,
                                detail = display(cached),
                                favoriteStatus = status,
                                translations = metaTranslations,
                                originalTitle = cached.work.title,
                                originalLanguage = TranslationLanguage.label(cached.work.title),
                            )
                        }
                        translate(cached)
                    } else {
                        _state.update {
                            it.copy(loading = false, error = throwable.friendlyMessage())
                        }
                    }
                }
        }
    }

    private fun translate(detail: WorkDetail) {
        viewModelScope.launch {
            MetadataTranslator.translateDetail(library, settings, detail)
        }
    }

    fun setFavorite(status: Int?) {
        val detail = rawDetail ?: return
        viewModelScope.launch {
            if (status == null) {
                library.removeFavorite(detail.work.id)
            } else {
                library.setFavorite(detail.work, detail.tracks.size, status)
            }
            _state.update { it.copy(favoriteStatus = status) }
        }
    }

    fun selectFolder(folder: String?) {
        _state.update { it.copy(selectedFolder = folder) }
    }

    fun selectVersion(version: String?) {
        _state.update { it.copy(selectedVersion = version) }
    }

    fun play(track: AudioTrack) {
        val detail = rawDetail ?: return
        val tracks = visibleTracks(detail.tracks, _state.value.selectedFolder, null)
            .filter { it.versionGroup == track.versionGroup }
        val index = tracks.indexOfFirst { it.hash == track.hash }.coerceAtLeast(0)
        startPlayback(tracks, index)
    }

    fun playAll() {
        val detail = rawDetail ?: return
        // 全部播放只沿一个版本组连续播放，避免 WAV 播完接着播 MP3 版本。
        val tracks = visibleTracks(detail.tracks, _state.value.selectedFolder, _state.value.selectedVersion)
        val scoped = if (_state.value.selectedVersion == null) AudioOrdering.bestGroup(tracks) else tracks
        viewModelScope.launch {
            val memory = library.resumeTrackOf(detail.work.id)
            val found = memory?.first
                ?.let { hash -> scoped.indexOfFirst { it.hash == hash } }
                ?: -1
            startPlayback(scoped, found.coerceAtLeast(0), memory?.second?.takeIf { found >= 0 })
        }
    }

    fun download(track: AudioTrack) {
        val detail = rawDetail ?: return
        downloadManager.enqueue(track.copy(nsfw = detail.work.nsfw), detail.work.coverPath, detail.work)
    }

    fun queueNext(track: AudioTrack) = enqueue(track, true)

    fun queueEnd(track: AudioTrack) = enqueue(track, false)

    fun queueAll() {
        val detail = rawDetail ?: return
        val tracks = visibleTracks(detail.tracks, _state.value.selectedFolder, _state.value.selectedVersion)
        val scoped = if (_state.value.selectedVersion == null) AudioOrdering.bestGroup(tracks) else tracks
        if (scoped.isEmpty()) return
        viewModelScope.launch {
            val items = playbackQueue.build(scoped, detail.work.coverPath, detail.work.nsfw)
            PlayerConnection.addToQueue(items, false)
        }
    }

    private fun enqueue(track: AudioTrack, playNext: Boolean) {
        val detail = rawDetail ?: return
        viewModelScope.launch {
            val item = playbackQueue.buildItem(track, detail.work.coverPath, detail.work.nsfw)
            PlayerConnection.addToQueue(listOf(item), playNext)
        }
    }

    fun downloadAll() {
        val detail = rawDetail ?: return
        val tracks = visibleTracks(detail.tracks, _state.value.selectedFolder, _state.value.selectedVersion)
        downloadManager.enqueueAll(tracks, detail.work.coverPath, detail.work)
    }

    private fun startPlayback(tracks: List<AudioTrack>, index: Int, startAt: Long? = null) {
        val detail = rawDetail ?: return
        if (tracks.isEmpty()) return
        viewModelScope.launch {
            val items = playbackQueue.build(tracks, detail.work.coverPath, detail.work.nsfw)
            val resume = startAt ?: playbackQueue.resumePosition(tracks[index].hash, tracks[index].workId)
            PlayerConnection.playQueue(items, index, resume)
        }
    }

    companion object {
        fun visibleTracks(tracks: List<AudioTrack>, folder: String?, version: String? = null): List<AudioTrack> {
            val scoped = if (folder == null) tracks else tracks.filter { it.folders.firstOrNull() == folder }
            return if (version == null) scoped else scoped.filter { it.versionGroup == version }
        }

        fun versionGroups(tracks: List<AudioTrack>): List<String> = tracks.map { it.versionGroup }.distinct()

        fun versionLabel(group: String, tracks: List<AudioTrack>): String {
            val sample = tracks.firstOrNull { it.versionGroup == group } ?: return group.ifBlank { "默认版本" }
            val tag = AudioOrdering.tag(sample)
            return tag.ifBlank { sample.folders.lastOrNull() ?: "默认版本" }
        }

        fun foldersOf(tracks: List<AudioTrack>): List<String> =
            tracks.mapNotNull { it.folders.firstOrNull() }.distinct()
    }
}
