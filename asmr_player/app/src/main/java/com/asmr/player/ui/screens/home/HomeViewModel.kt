package com.asmr.player.ui.screens.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.asmr.player.data.prefs.SettingsStore
import com.asmr.player.data.repo.AsmrRepository
import com.asmr.player.data.repo.LibraryRepository
import com.asmr.player.data.translate.MetadataTranslator
import com.asmr.player.domain.SourceId
import com.asmr.player.domain.WorkItem
import com.asmr.player.domain.friendlyMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class HomeUiState(
    val items: List<WorkItem> = emptyList(),
    val sourceLabel: String = SourceId.ASMR_ONE.label,
    val recommended: List<WorkItem> = emptyList(),
    val loading: Boolean = true,
    val loadingMore: Boolean = false,
    val error: String? = null,
    val page: Int = 1,
    val totalCount: Int = 0,
    val endReached: Boolean = false,
    val sortMode: Int = 0,
    val hideNsfw: Boolean = false,
    val subtitleFilter: Int = HomeSort.SUBTITLE_ALL,
)

class HomeViewModel(
    private val repository: AsmrRepository,
    private val library: LibraryRepository,
    private val settings: SettingsStore,
) : ViewModel() {

    private val _state = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = _state.asStateFlow()

    private var job: Job? = null

    fun setSortMode(mode: Int) {
        _state.update { it.copy(sortMode = mode) }
    }

    fun setHideNsfw(hide: Boolean) {
        _state.update { it.copy(hideNsfw = hide) }
    }

    fun setSubtitleFilter(filter: Int) {
        _state.update { it.copy(subtitleFilter = filter) }
    }
    private var generation = 0
    private var currentSource: SourceId? = null

    init {
        viewModelScope.launch {
            repository.sourceId.distinctUntilChanged().collect { source ->
                val changed = currentSource != null && currentSource != source
                currentSource = source
                _state.update {
                    it.copy(
                        sourceLabel = source.label,
                        items = if (changed) emptyList() else it.items,
                        recommended = if (changed) emptyList() else it.recommended,
                        totalCount = if (changed) 0 else it.totalCount,
                        page = if (changed) 1 else it.page,
                        endReached = if (changed) false else it.endReached,
                        error = if (changed) null else it.error,
                    )
                }
                if (changed || _state.value.items.isEmpty()) refresh()
            }
        }
    }

    fun refresh() {
        job?.cancel()
        load(page = 1, replace = true)
    }

    fun loadMore() {
        val current = _state.value
        if (current.loading || current.loadingMore || current.endReached) return
        load(page = current.page + 1, replace = false)
    }

    private fun loadRecommendations(token: Int, source: SourceId) {
        viewModelScope.launch {
            val favoriteCodes = library.favorites.first()
                .mapNotNull { SourceId.hentaiCode(it.workId) }
            val result = repository.recommendations(favoriteCodes, source)
            if (token != generation) return@launch
            result.onSuccess { recommended ->
                _state.update { it.copy(recommended = recommended) }
                translateVisible(recommended)
            }
        }
    }

    fun dismissError() {
        _state.update { it.copy(error = null) }
    }

    private fun translateVisible(works: List<WorkItem>) {
        if (works.isEmpty()) return
        viewModelScope.launch {
            try {
                MetadataTranslator.translateVisible(library, settings, works)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
            }
        }
    }

    private fun load(page: Int, replace: Boolean) {
        val token = ++generation
        _state.update {
            it.copy(
                loading = replace,
                loadingMore = !replace,
                error = null,
            )
        }
        job = viewModelScope.launch {
            val source = currentSource ?: SourceId.fromId(settings.settings.first().sourceId)
            val result = repository.works(page, source)
            // 与 SearchViewModel 一致：被取消/淘汰的旧请求不允许再写回状态，
            // 否则会把新一轮的 loading 覆盖成 false，或写入过期的错误提示。
            if (token != generation) return@launch
            result
                .onSuccess { pageData ->
                    _state.update { current ->
                        val merged = if (replace) pageData.items else current.items + pageData.items
                        val distinct = merged.distinctBy { it.id }
                        current.copy(
                            items = distinct,
                            recommended = if (replace) pageData.recommended else current.recommended,
                            loading = false,
                            loadingMore = false,
                            page = page,
                            totalCount = pageData.totalCount,
                            endReached = pageData.items.isEmpty() ||
                                (pageData.totalCount > 0 && distinct.size >= pageData.totalCount),
                        )
                    }
                    translateVisible(pageData.items + pageData.recommended)
                    if (replace && source != SourceId.ASMR_MOON) loadRecommendations(token, source)
                }
                .onFailure { throwable ->
                    _state.update {
                        it.copy(
                            loading = false,
                            loadingMore = false,
                            error = throwable.friendlyMessage(),
                        )
                    }
                }
        }
    }
}
