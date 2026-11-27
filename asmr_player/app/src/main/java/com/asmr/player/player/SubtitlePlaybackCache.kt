package com.asmr.player.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class SubtitlePlaybackText(
    val mediaId: String?,
    val url: String,
    val text: String,
    val language: String,
    val translated: Boolean,
)

object SubtitlePlaybackCache {

    private val _state = MutableStateFlow<SubtitlePlaybackText?>(null)
    val state: StateFlow<SubtitlePlaybackText?> = _state.asStateFlow()

    fun publish(mediaId: String?, url: String, text: String, language: String, translated: Boolean) {
        if (url.isBlank() || text.isBlank()) return
        _state.value = SubtitlePlaybackText(mediaId, url, text, language, translated)
    }

    fun clear() {
        _state.value = null
    }
}
