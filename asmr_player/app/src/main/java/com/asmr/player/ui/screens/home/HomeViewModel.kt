package com.asmr.player.ui.screens.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.asmr.player.data.repo.AsmrRepository
import com.asmr.player.domain.WorkItem
import com.asmr.player.domain.friendlyMessage
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class HomeUiState(
    val items: List<WorkItem> = emptyList(),
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val error: String? = null,
    val page: Int = 1,
    val totalCount: Int = 0,
    val endReached: Boolean = false,
    val sortMode: Int = 0,
    val hideNsfw: Boolean = false,
)

class HomeViewModel(private val repository: AsmrRepository) : ViewModel() {

    private val _state = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = _state.asStateFlow()

    private var job: Job? = null

    fun setSortMode(mode: Int) {
        _state.update { it.copy(sortMode = mode) }
    }

    fun setHideNsfw(hide: Boolean) {
        _state.update { it.copy(hideNsfw = hide) }
    }
    private var generation = 0

    init {
        refresh()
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

    fun dismissError() {
        _state.update { it.copy(error = null) }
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
            val result = repository.works(page)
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
                            loading = false,
                            loadingMore = false,
                            page = page,
                            totalCount = pageData.totalCount,
                            endReached = pageData.items.isEmpty() || distinct.size >= pageData.totalCount,
                        )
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
