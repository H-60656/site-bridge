package com.asmr.player.ui.screens.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.Player
import com.asmr.player.data.local.BookmarkStore
import com.asmr.player.data.local.TrackBookmark
import com.asmr.player.data.prefs.SettingsStore
import com.asmr.player.data.prefs.translationConfig
import com.asmr.player.data.repo.AsmrRepository
import com.asmr.player.data.translate.OnlineTranslator
import com.asmr.player.data.translate.SubtitleTranslationCache
import com.asmr.player.data.translate.TranslationText
import com.asmr.player.domain.ScriptLanguage
import com.asmr.player.domain.ScriptRef
import com.asmr.player.domain.forTrack
import com.asmr.player.player.LanguageRecommendation
import com.asmr.player.player.LanguageVersionAdvisor
import com.asmr.player.player.PlayerConnection
import com.asmr.player.player.SleepTimer
import com.asmr.player.player.SubtitlePlaybackCache
import com.asmr.player.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

data class ScriptOption(
    val url: String,
    val label: String,
    val rank: Int = 0,
    val selected: Boolean = false,
)

data class ScriptUiState(
    val text: String = "",
    val loading: Boolean = false,
    val error: String? = null,
    val language: String = "",
    val translating: Boolean = false,
    val translationDone: Int = 0,
    val translationTotal: Int = 0,
    val translationEtaMs: Long = 0L,
    val translated: Boolean = false,
)

class PlayerViewModel(
    private val settings: SettingsStore,
    private val repository: AsmrRepository,
    private val bookmarks: BookmarkStore,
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
        settings.setSubtitleSize((current + delta).coerceIn(12f, 28f))
    }

    fun adjustSubtitleAlpha(delta: Float) = viewModelScope.launch {
        val current = settings.settings.first().subtitleAlpha
        settings.setSubtitleAlpha((current + delta).coerceIn(0.2f, 1f))
    }

    private val _languageRecommendation = MutableStateFlow<LanguageRecommendation?>(null)
    val languageRecommendation: StateFlow<LanguageRecommendation?> = _languageRecommendation.asStateFlow()

    private val _script = MutableStateFlow(ScriptUiState())
    val script: StateFlow<ScriptUiState> = _script.asStateFlow()

    private var currentScripts: List<ScriptRef> = emptyList()
    private var currentAlbum: String = ""
    private var currentTrackTitle: String = ""
    private var selectedUrl: String? = null
    // selectScript 与 init 的 render 可能并发；每次 render 领一个 token，过期结果不再写 StateFlow。
    private var renderGeneration = 0
    private var renderJob: Job? = null
    private val textCache = mutableMapOf<String, Pair<String, String>>()

    private val _options = MutableStateFlow<List<ScriptOption>>(emptyList())
    val options: StateFlow<List<ScriptOption>> = _options.asStateFlow()

    private val _bookmarks = MutableStateFlow<List<TrackBookmark>>(emptyList())
    val bookmarkState: StateFlow<List<TrackBookmark>> = _bookmarks.asStateFlow()

    init {
        viewModelScope.launch {
            playerState.map { Triple(it.album, it.scripts, it.sourceTrackTitle) }.distinctUntilChanged().collectLatest { values ->
                requestRender(values.first, values.second, values.third)
            }
        }
        viewModelScope.launch {
            combine(
                playerState.map { it.mediaId }.distinctUntilChanged(),
                bookmarks.changes,
            ) { mediaId, _ -> mediaId }
                .collect { mediaId ->
                    _bookmarks.value = mediaId?.let { bookmarks.list(it) }.orEmpty()
                }
        }
        viewModelScope.launch {
            playerState
                .map { it.sourceWorkTitle.ifBlank { it.artist } to it.mediaId?.substringBefore('/') }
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
        requestRender(currentAlbum, currentScripts, currentTrackTitle)
    }

    fun retryScript() {
        if (currentScripts.isEmpty()) return
        requestRender(currentAlbum, currentScripts, currentTrackTitle)
    }

    private fun requestRender(album: String, scripts: List<ScriptRef>, trackTitle: String) {
        renderJob?.cancel()
        renderJob = viewModelScope.launch { render(album, scripts, trackTitle) }
    }

    private suspend fun render(album: String, scripts: List<ScriptRef>, trackTitle: String) {
        val token = ++renderGeneration
        val mediaId = playerState.value.mediaId
        currentAlbum = album
        currentScripts = scripts
        currentTrackTitle = trackTitle
        SubtitlePlaybackCache.clear()
        _options.value = emptyList()
        if (scripts.isEmpty()) {
            if (token != renderGeneration) return
            _script.value = ScriptUiState()
            _options.value = emptyList()
            SubtitlePlaybackCache.clear()
            return
        }
        if (token != renderGeneration) return
        _script.value = ScriptUiState(loading = true)
        val refsByUrl = scripts.associateBy { it.url }
        val allCandidates = scripts.distinctBy { it.url }
        val candidates = allCandidates.forTrack(album, trackTitle)
            .map { ref ->
                ScriptOption(
                    url = ref.url,
                    label = optionLabel(ref, displayLanguage(ref.language)),
                    rank = candidateScore(ref, album),
                )
            }
            .sortedWith(compareBy({ it.rank }, { it.label }))
        _options.value = candidates
        if (token != renderGeneration) return
        if (candidates.isEmpty()) {
            if (allCandidates.isNotEmpty()) {
                AppLog.w("SCRIPT", "字幕与当前音轨版本不匹配 album=$album 候选=${allCandidates.joinToString(",") { it.folders.joinToString("/") }}")
            }
            _script.value = ScriptUiState(error = if (allCandidates.isEmpty()) "字幕加载失败" else "没有匹配当前音轨的字幕")
            SubtitlePlaybackCache.clear()
            return
        }
        val preferred = selectedUrl?.takeIf { url -> candidates.any { it.url == url } }
        val order = if (preferred == null) {
            candidates
        } else {
            candidates.filter { it.url == preferred } + candidates.filterNot { it.url == preferred }
        }
        var chosen: ScriptOption? = null
        var text = ""
        var label = ""
        for (option in order) {
            val cached = textCache[option.url]
            if (cached != null) {
                chosen = option
                text = cached.first
                label = cached.second
                break
            }
            val fetched = repository.scriptText(option.url)
            fetched.exceptionOrNull()?.let { error ->
                AppLog.w("SCRIPT", "字幕加载失败 url=${option.url.substringBefore('?')}", error)
            }
            if (token != renderGeneration) return
            val content = fetched.getOrNull()
            if (content.isNullOrBlank()) continue
            val languageLabel = displayLanguage(ScriptParser.detect(content))
            if (textCache.size >= 64) textCache.clear()
            textCache[option.url] = content to languageLabel
            chosen = option
            text = content
            label = languageLabel
            break
        }
        if (token != renderGeneration) return
        val chosenOption = chosen
        if (chosenOption == null || text.isBlank()) {
            _script.value = ScriptUiState(error = "字幕加载失败")
            SubtitlePlaybackCache.clear()
            return
        }
        selectedUrl = chosenOption.url
        _options.value = candidates.map { option ->
            if (option.url == chosenOption.url) {
                val ref = refsByUrl[option.url]
                option.copy(
                    label = ref?.let { optionLabel(it, label) } ?: option.label,
                    selected = true,
                )
            } else {
                option.copy(selected = false)
            }
        }
        _script.value = ScriptUiState(text = text, language = label)
        publishSubtitle(mediaId, chosenOption.url, text, label, false)
        val language = ScriptParser.detect(text)
        val current = settings.settings.first()
        val sourceLang = SubtitleTranslationCache.autoSourceLang(language, current.autoTranslateJapanese) ?: return
        val config = current.translationConfig()
        val cacheKey = SubtitleTranslationCache.key(text, sourceLang, config)
        val originalCues = ScriptParser.parse(text)
        SubtitleTranslationCache.get(cacheKey)?.let { translatedText ->
            if (!TranslatedScriptValidator.isUsable(text, translatedText, sourceLang)) {
                SubtitleTranslationCache.remove(cacheKey)
                return@let
            }
            if (token != renderGeneration) return
            _script.value = ScriptUiState(
                text = translatedText,
                language = "$label（中文译文）",
                translated = true,
            )
            publishSubtitle(mediaId, chosenOption.url, translatedText, "$label（中文译文）", true)
            return
        }
        if (!config.ready) {
            if (token != renderGeneration) return
            _script.value = ScriptUiState(text = text, language = "$label（翻译未配置）")
            publishSubtitle(mediaId, chosenOption.url, text, "$label（翻译未配置）", false)
            return
        }
        val cues = originalCues
        if (cues.isEmpty()) return
        if (token != renderGeneration) return
        val originalByStart = cues.associateBy { it.startMs }
        var changed = false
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
        publishSubtitle(mediaId, chosenOption.url, text, translatingLabel, false)
        val translated = try {
            JapaneseScript.translate(
                cues = cues,
                config = config,
                sourceLang = sourceLang,
                priorityStartMs = playerState.value.positionMs,
            ) { partial, done, total ->
                if (token == renderGeneration) {
                    if (partial.any { cue ->
                            val original = originalByStart[cue.startMs]?.text
                            original != null && TranslationText.needsTranslation(original) && original != cue.text
                        }
                    ) {
                        changed = true
                    }
                    val elapsed = System.currentTimeMillis() - startedAt
                    val partialText = ScriptParser.toSrt(partial)
                    _script.value = ScriptUiState(
                        text = partialText,
                        language = translatingLabel,
                        translating = true,
                        translationDone = done,
                        translationTotal = total,
                        translationEtaMs = (estimateMs - elapsed).coerceAtLeast(0L),
                        translated = true,
                    )
                    publishSubtitle(mediaId, chosenOption.url, partialText, translatingLabel, true)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            AppLog.w("SCRIPT", "字幕翻译失败：${error.message ?: "未知错误"}", error)
            null
        }
        if (token != renderGeneration) return
        val allChanged = translated != null && TranslatedScriptValidator.isUsable(
            original = ScriptParser.toSrt(cues.sortedBy { it.startMs }),
            translated = ScriptParser.toSrt(translated),
            sourceLang = sourceLang,
        )
        _script.value = when {
            translated == null || !changed -> {
                ScriptUiState(text = text, language = "$label（翻译失败）")
            }
            allChanged -> {
                val translatedText = ScriptParser.toSrt(translated)
                SubtitleTranslationCache.put(cacheKey, translatedText)
                ScriptUiState(text = translatedText, language = "$label（中文译文）", translated = true)
            }
            else -> {
                ScriptUiState(
                    text = ScriptParser.toSrt(translated),
                    language = "$label（翻译未完成）",
                    translated = true,
                )
            }
        }
        val finalState = _script.value
        publishSubtitle(mediaId, chosenOption.url, finalState.text, finalState.language, finalState.translated)
    }

    private fun publishSubtitle(
        mediaId: String?,
        url: String,
        text: String,
        language: String,
        translated: Boolean,
    ) {
        SubtitlePlaybackCache.publish(mediaId, url, text, language, translated)
    }

    private fun candidateScore(ref: ScriptRef, album: String): Int {
        val sameVersion = album.isNotBlank() && ref.folders.joinToString(" / ") == album
        return ref.language.rank * 10 + if (sameVersion) 0 else 1
    }

    private fun displayLanguage(language: ScriptLanguage): String =
        if (language == ScriptLanguage.HANT) "${language.label}（已转简体）" else language.label

    private fun optionLabel(ref: ScriptRef, language: String): String =
        "$language · ${ref.folders.lastOrNull() ?: ref.title}"

    fun toggle() = viewModelScope.launch { PlayerConnection.togglePlay() }

    fun next() = viewModelScope.launch { PlayerConnection.next() }

    fun previous() = viewModelScope.launch { PlayerConnection.previous() }

    fun seekTo(positionMs: Long) = viewModelScope.launch { PlayerConnection.seekTo(positionMs) }

    fun markAbStart() = viewModelScope.launch {
        PlayerConnection.setAbStart(playerState.value.positionMs)
    }

    fun markAbEnd() = viewModelScope.launch {
        PlayerConnection.setAbEnd(playerState.value.positionMs)
    }

    fun clearAbLoop() {
        PlayerConnection.clearAbLoop()
    }

    fun addBookmark() {
        val mediaId = playerState.value.mediaId ?: return
        _bookmarks.value = bookmarks.add(mediaId, playerState.value.positionMs)
    }

    fun removeBookmark(createdAt: Long) {
        val mediaId = playerState.value.mediaId ?: return
        _bookmarks.value = bookmarks.remove(mediaId, createdAt)
    }

    fun seekBookmark(bookmark: TrackBookmark) {
        viewModelScope.launch { PlayerConnection.seekTo(bookmark.positionMs) }
    }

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
