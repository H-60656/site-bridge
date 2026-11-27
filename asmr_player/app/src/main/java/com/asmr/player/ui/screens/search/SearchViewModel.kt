package com.asmr.player.ui.screens.search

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
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SearchUiState(
    val query: String = "",
    val sourceLabel: String = SourceId.ASMR_ONE.label,
    val submittedQuery: String = "",
    val items: List<WorkItem> = emptyList(),
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val error: String? = null,
    val page: Int = 1,
    val totalCount: Int = 0,
    val endReached: Boolean = false,
    val searched: Boolean = false,
)

class SearchViewModel(
    private val repository: AsmrRepository,
    private val library: LibraryRepository,
    private val settings: SettingsStore,
) : ViewModel() {

    private val _state = MutableStateFlow(SearchUiState())
    val state: StateFlow<SearchUiState> = _state.asStateFlow()

    val recentSearches: StateFlow<List<String>> = combine(
        settings.settings,
        repository.sourceId,
    ) { appSettings, source ->
        appSettings.searchHistory[source.id].orEmpty()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private var job: Job? = null
    private var generation = 0
    private var currentSource: SourceId? = null

    init {
        viewModelScope.launch {
            repository.sourceId.distinctUntilChanged().collect { source ->
                val previous = currentSource
                currentSource = source
                if (previous == null) {
                    _state.update { it.copy(sourceLabel = source.label) }
                } else if (previous != source) {
                    job?.cancel()
                    generation++
                    val query = _state.value.submittedQuery
                    _state.update {
                        it.copy(
                            sourceLabel = source.label,
                            items = emptyList(),
                            loading = false,
                            loadingMore = false,
                            error = null,
                            page = 1,
                            totalCount = 0,
                            endReached = false,
                            searched = query.isNotBlank(),
                        )
                    }
                    if (query.isNotBlank()) search(query, page = 1, replace = true)
                }
            }
        }
    }

    private fun tokensOf(query: String): List<String> =
        query.split(' ', '\u3000', ',', '，', '、', '/')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    private fun matchesAll(work: WorkItem, tokens: List<String>): Boolean {
        val haystack = buildString {
            append(work.title).append(' ')
            append(work.circleName).append(' ')
            append(work.tags.joinToString(" "))
        }.lowercase()
        return tokens.all { haystack.contains(it.lowercase()) }
    }

    fun onQueryChange(value: String) {
        _state.update { it.copy(query = value) }
    }

    fun submit(query: String = _state.value.query) {
        val clean = query.trim()
        if (clean.isEmpty()) return
        _state.update { it.copy(query = clean, submittedQuery = clean, searched = true) }
        viewModelScope.launch {
            val source = currentSource ?: SourceId.fromId(settings.settings.first().sourceId)
            settings.pushSearch(source, clean)
        }
        search(clean, page = 1, replace = true)
    }

    fun loadMore() {
        val current = _state.value
        if (current.submittedQuery.isBlank()) return
        if (current.loading || current.loadingMore || current.endReached) return
        search(current.submittedQuery, page = current.page + 1, replace = false)
    }

    fun clearRecent() {
        viewModelScope.launch {
            val source = currentSource ?: SourceId.fromId(settings.settings.first().sourceId)
            settings.clearSearches(source)
        }
    }

    private fun search(query: String, page: Int, replace: Boolean) {
        job?.cancel()
        val token = ++generation
        _state.update {
            it.copy(loading = replace, loadingMore = !replace, error = null)
        }
        val tokens = tokensOf(query)
        job = viewModelScope.launch {
            val source = currentSource ?: SourceId.fromId(settings.settings.first().sourceId)
            var result = repository.search(query, page, source)
            if (tokens.size > 1) {
                // 上游把整串当关键词时常搜不到多标签，退化为首个词再本地做“全部包含”过滤。
                val first = result.getOrNull()?.items.orEmpty().filter { matchesAll(it, tokens) }
                if (page == 1 && first.isEmpty()) {
                    result = repository.search(tokens.first(), page, source)
                }
            }
            // 淘汰的旧请求（用户已提交新关键词）不允许再写回状态，
            // 否则会把新请求的 loading 覆盖成 false 或写入过期的 error。
            if (token != generation) return@launch
            result
                .onSuccess { pageData ->
                    val filtered = if (tokens.size > 1) pageData.items.filter { matchesAll(it, tokens) } else pageData.items
                    _state.update { current ->
                        val merged = if (replace) filtered else current.items + filtered
                        val distinct = merged.distinctBy { it.id }
                        current.copy(
                            items = distinct,
                            loading = false,
                            loadingMore = false,
                            page = page,
                            totalCount = pageData.totalCount,
                            endReached = pageData.items.isEmpty() ||
                                (pageData.totalCount > 0 && distinct.size >= pageData.totalCount),
                        )
                    }
                    viewModelScope.launch {
                        try {
                            MetadataTranslator.translateVisible(library, settings, filtered)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                        }
                    }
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
