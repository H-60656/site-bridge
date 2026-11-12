package com.asmr.player.ui.screens.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.Player
import com.asmr.player.data.prefs.SettingsStore
import com.asmr.player.data.prefs.translationConfig
import com.asmr.player.data.repo.AsmrRepository
import com.asmr.player.data.translate.OnlineTranslator
import com.asmr.player.domain.ScriptLanguage
import com.asmr.player.player.LanguageRecommendation
import com.asmr.player.player.LanguageVersionAdvisor
import com.asmr.player.player.PlayerConnection
import com.asmr.player.player.SleepTimer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

data class ScriptOption(val url: String, val label: String, val rank: Int = 0)

data class ScriptUiState(
    val text: String = "",
    val loading: Boolean = false,
    val error: String? = null,
    val language: String = "",
    val translating: Boolean = false,
    val translationDone: Int = 0,
    val translationTotal: Int = 0,
    val translationEtaMs: Long = 0L,
)

class PlayerViewModel(
    private val settings: SettingsStore,
    private val repository: AsmrRepository,
) : ViewModel() {

    val playerState = PlayerConnection.state
    val sleepState = SleepTimer.state

    // 播放页 ±1s/±0.2s 调的是「歌词时间偏移」(ms)，与设置页字幕样式
    // 「纵向位置」subtitleOffset(dp) 是两个独立持久化字段，互不覆盖。
    val subtitleTimingOffset: StateFlow<Int> = settings.settings
        .map { it.subtitleTimingOffset }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    fun adjustSubtitleTimingOffset(delta: Int) = viewModelScope.launch {
        val current = settings.settings.first().subtitleTimingOffset
        settings.setSubtitleTimingOffset((current + delta).coerceIn(-5_000, 5_000))
    }

    fun adjustSubtitleSize(delta: Float) = viewModelScope.launch {
        val current = settings.settings.first().subtitleSize
        settings.setSubtitleSize((current + delta).coerceIn(11f, 30f))
    }

    fun adjustSubtitleAlpha(delta: Float) = viewModelScope.launch {
        val current = settings.settings.first().subtitleAlpha
        settings.setSubtitleAlpha((current + delta).coerceIn(0.3f, 1f))
    }

    private val _languageRecommendation = MutableStateFlow<LanguageRecommendation?>(null)
    val languageRecommendation: StateFlow<LanguageRecommendation?> = _languageRecommendation.asStateFlow()

    private val _script = MutableStateFlow(ScriptUiState())
    val script: StateFlow<ScriptUiState> = _script.asStateFlow()

    private var currentScripts: List<com.asmr.player.domain.ScriptRef> = emptyList()
    private var currentAlbum: String = ""
    private var selectedUrl: String? = null
    // selectScript 与 init 的 render 可能并发；每次 render 领一个 token，过期结果不再写 StateFlow。
    private var renderGeneration = 0
    private val textCache = mutableMapOf<String, Pair<String, String>>()
    private val translatedCache = mutableMapOf<String, String>()

    private val _options = MutableStateFlow<List<ScriptOption>>(emptyList())
    val options: StateFlow<List<ScriptOption>> = _options.asStateFlow()

    init {
        viewModelScope.launch {
            playerState.map { it.album to it.scripts }.distinctUntilChanged().collectLatest { values ->
                render(values.first, values.second)
            }
        }
        viewModelScope.launch {
            playerState
                .map { it.artist to it.mediaId?.substringBefore('/') }
                .distinctUntilChanged()
                .collectLatest { (title, workId) ->
                    val id = workId?.toLongOrNull()
                    if (id == null) {
                        _languageRecommendation.value = null
                    } else {
                        _languageRecommendation.value = LanguageVersionAdvisor.recommend(repository, id, title)
                    }
                }
        }
    }

    fun selectScript(url: String) {
        selectedUrl = url
        viewModelScope.launch { render(currentAlbum, currentScripts) }
    }

    private suspend fun render(album: String, scripts: List<com.asmr.player.domain.ScriptRef>) {
        val token = ++renderGeneration
        currentAlbum = album
        currentScripts = scripts
        if (scripts.isEmpty()) {
            if (token != renderGeneration) return
            _script.value = ScriptUiState()
            _options.value = emptyList()
            return
        }
        if (token != renderGeneration) return
        _script.value = ScriptUiState(loading = true)
        var bestScore = Int.MAX_VALUE
        var bestUrl = ""
        val options = mutableListOf<ScriptOption>()
        for (ref in scripts) {
            var cached = textCache[ref.url]
            if (cached == null) {
                val text = repository.scriptText(ref.url).getOrNull()
                if (token != renderGeneration) return
                if (text != null) {
                    val language = ScriptParser.detect(text)
                    val languageLabel = if (language == ScriptLanguage.HANT) "${language.label}（已转简体）" else language.label
                    cached = (text to languageLabel)
                    if (textCache.size >= 64) textCache.clear()
                    textCache[ref.url] = cached
                }
            }
            if (cached == null) continue
            val (text, languageLabel) = cached
            val sameVersion = album.isNotBlank() && ref.folders.joinToString(" / ") == album
            val score = languageLabelRank(text) + if (sameVersion) 0 else 1
            options += ScriptOption(
                url = ref.url,
                label = "${languageLabel} · ${ref.folders.lastOrNull() ?: ref.title}",
                rank = score,
            )
            if (score < bestScore) {
                bestScore = score
                bestUrl = ref.url
            }
        }
        if (token != renderGeneration) return
        val ordered = options.sortedWith(compareBy({ it.rank }, { it.label }))
        _options.value = ordered
        val chosen = selectedUrl?.takeIf { url -> ordered.any { it.url == url } } ?: bestUrl
        val text = textCache[chosen]?.first.orEmpty()
        val label = textCache[chosen]?.second.orEmpty()
        if (token != renderGeneration) return
        _script.value = if (text.isBlank()) {
            ScriptUiState(error = "字幕加载失败")
        } else {
            ScriptUiState(text = text, language = label)
        }
        if (text.isBlank()) return
        val language = ScriptParser.detect(text)
        val current = settings.settings.first()
        if (language != ScriptLanguage.JA || !current.autoTranslateJapanese) return
        val config = current.translationConfig()
        val cacheKey = "$chosen|${config.provider.id}|${config.baseUrl}|${config.model}|${config.proxyUrl}|" +
            "${config.apiKey.hashCode()}|${config.appId.hashCode()}"
        translatedCache[cacheKey]?.let { translatedText ->
            if (token != renderGeneration) return
            _script.value = ScriptUiState(text = translatedText, language = "$label（已转简体）")
            return
        }
        if (!config.ready) {
            if (token != renderGeneration) return
            _script.value = ScriptUiState(text = text, language = "$label（翻译未配置）")
            return
        }
        val cues = ScriptParser.parse(text)
        if (cues.isEmpty()) return
        if (token != renderGeneration) return
        val estimateMs = OnlineTranslator.estimateDurationMs(cues.map { it.text }, config)
        val translatingLabel = "${label}（翻译中…）"
        val startedAt = System.currentTimeMillis()
        _script.value = ScriptUiState(
            text = text,
            language = translatingLabel,
            translating = true,
            translationTotal = cues.size,
            translationEtaMs = estimateMs,
        )
        val translated = runCatching {
            JapaneseScript.translate(cues, config) { done, total ->
                if (token == renderGeneration) {
                    val elapsed = System.currentTimeMillis() - startedAt
                    _script.value = ScriptUiState(
                        text = text,
                        language = translatingLabel,
                        translating = true,
                        translationDone = done,
                        translationTotal = total,
                        translationEtaMs = (estimateMs - elapsed).coerceAtLeast(0L),
                    )
                }
            }
        }.getOrNull()
        if (token != renderGeneration) return
        _script.value = if (translated == null) {
            ScriptUiState(text = text, language = "$label（翻译失败）")
        } else {
            val translatedText = ScriptParser.toSrt(translated)
            if (translatedCache.size >= 128) translatedCache.clear()
            translatedCache[cacheKey] = translatedText
            ScriptUiState(text = translatedText, language = "$label（已转简体）")
        }
    }


    private fun languageLabelRank(text: String): Int = ScriptParser.detect(text).rank

    fun toggle() = viewModelScope.launch { PlayerConnection.togglePlay() }

    fun next() = viewModelScope.launch { PlayerConnection.next() }

    fun previous() = viewModelScope.launch { PlayerConnection.previous() }

    fun seekTo(positionMs: Long) = viewModelScope.launch { PlayerConnection.seekTo(positionMs) }

    fun setSpeed(speed: Float) = viewModelScope.launch {
        PlayerConnection.setSpeed(speed)
        settings.rememberSpeed(speed)
    }

    fun toggleShuffle() = viewModelScope.launch {
        PlayerConnection.setShuffle(!PlayerConnection.state.value.shuffle)
    }

    fun cycleRepeat() {
        val current = PlayerConnection.state.value.repeatMode
        val next = when (current) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        viewModelScope.launch {
            PlayerConnection.setRepeatMode(next)
            settings.rememberRepeatMode(next)
        }
    }

    fun startSleepCountdown(minutes: Int, fade: Boolean) {
        SleepTimer.startCountdown(minutes, fade)
    }

    fun startSleepAfterTrack(fade: Boolean) {
        SleepTimer.startUntilTrackEnd(fade)
    }

    fun cancelSleep() {
        SleepTimer.cancel()
    }

    fun jumpToQueue(index: Int) = viewModelScope.launch {
        PlayerConnection.seekToIndex(index)
    }

    fun moveQueueItem(from: Int, to: Int) = viewModelScope.launch {
        PlayerConnection.moveQueueItem(from, to)
    }

    fun removeQueueItem(index: Int) = viewModelScope.launch {
        PlayerConnection.removeQueueItem(index)
    }

    fun clearQueueExceptCurrent() = viewModelScope.launch {
        PlayerConnection.clearQueueExceptCurrent()
    }

    fun clearError() = viewModelScope.launch { PlayerConnection.clearError() }
}
