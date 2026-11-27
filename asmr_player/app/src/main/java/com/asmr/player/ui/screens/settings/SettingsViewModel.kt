package com.asmr.player.ui.screens.settings

import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.asmr.player.AsmrApp
import com.asmr.player.data.backup.BackupManager
import com.asmr.player.data.local.DailyListening
import com.asmr.player.data.local.ListeningStatsStore
import com.asmr.player.data.prefs.AudioPreset
import com.asmr.player.data.prefs.AudioTuning
import com.asmr.player.data.prefs.SettingsStore
import com.asmr.player.data.prefs.translationConfig
import com.asmr.player.player.QueueSubtitlePrefetcher
import com.asmr.player.data.translate.BergamotEngine
import com.asmr.player.data.translate.OnlineTranslator
import com.asmr.player.data.translate.SubtitleTranslationCache
import com.asmr.player.data.translate.TranslationConfig
import com.asmr.player.data.translate.TranslationProvider
import com.asmr.player.download.LocalImporter
import com.asmr.player.data.remote.BaseUrl
import com.asmr.player.data.remote.EchState
import com.asmr.player.data.remote.EchTunnel
import com.asmr.player.data.remote.NetworkDiagnostics
import com.asmr.player.data.remote.NetworkFactory
import com.asmr.player.data.remote.RouteResult
import com.asmr.player.data.remote.SourceMode
import com.asmr.player.data.repo.AsmrRepository
import com.asmr.player.data.repo.LibraryRepository
import com.asmr.player.domain.SourceId
import com.asmr.player.domain.friendlyMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

data class SettingsUiState(
    val draftBaseUrl: String = "",
    val sourceId: String = SourceId.ASMR_ONE.id,
    val testing: Boolean = false,
    val saving: Boolean = false,
    val testMessage: String? = null,
    val testOk: Boolean? = null,
    val requestStarted: Boolean = false,
    val requestMode: SourceMode = SourceMode.DIRECT,
    val routeResult: RouteResult = RouteResult.IDLE,
    val echState: EchState = EchState.STARTING,
    val echPort: Int = 0,
    val channelTesting: Boolean = false,
    val channelMessage: String? = null,
    val channelOk: Boolean? = null,
    val blurNsfw: Boolean = false,
    val sleepFade: Boolean = true,
    val audioQualityFirst: Boolean = true,
    val audioGainDb: Int = 0,
    val audioPreset: String = AudioPreset.OFF.id,
    val floatingLyrics: Boolean = true,
    val downloadTree: String = "",
    val systemLyrics: Boolean = false,
    val subtitleSize: Float = 16f,
    val subtitleAlpha: Float = 0.85f,
    val subtitleOffset: Int = 160,
    val subtitleX: Int = 0,
    val downloadConcurrency: Int = 2,
    val overlayLocked: Boolean = false,
    val overlayClickThrough: Boolean = false,
    val wifiOnlyDownload: Boolean = false,
    val autoFavoriteStatus: Boolean = false,
    val autoTranslateJapanese: Boolean = true,
    val translationProvider: String = TranslationProvider.FIREFOX.id,
    val translationApiKey: String = "",
    val translationAppId: String = "",
    val translationBaseUrl: String = TranslationConfig.DEFAULT_BASE_URL,
    val translationModel: String = TranslationConfig.DEFAULT_MODEL,
    val translationProxyUrl: String = "",
    val translationTesting: Boolean = false,
    val translationMessage: String? = null,
    val translationOk: Boolean? = null,
    val translationCacheBytes: Long = 0L,
    val firefoxDownloading: Boolean = false,
    val firefoxProgress: Int = 0,
    val firefoxDownloadedBytes: Long = 0L,
    val firefoxTotalBytes: Long = 0L,
    val firefoxStatus: String = "",
    val subtitleColor: Int = 0xFFF3EC,
    val strictTls: Boolean = false,
    val logExportHours: Int = 24,
    val logRetentionDays: Int = 7,
    val listeningTotalMs: Long = 0L,
    val listeningTodayMs: Long = 0L,
    val listeningDays: List<DailyListening> = emptyList(),
)

class SettingsViewModel(
    private val settings: SettingsStore,
    private val library: LibraryRepository,
    private val asmr: AsmrRepository,
    private val listeningStats: ListeningStatsStore,
) : ViewModel() {

    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    /** 上一次从持久化同步到输入框的值，用来判断用户是否正在编辑。 */
    private var syncedBaseUrl: String = ""
    private var syncedTranslationProvider: String? = null
    private var syncedTranslationApiKey: String? = null
    private var syncedTranslationAppId: String? = null
    private var syncedTranslationBaseUrl: String? = null
    private var syncedTranslationModel: String? = null
    private var syncedTranslationProxyUrl: String? = null

    fun refreshStats() {
        val snapshot = listeningStats.snapshot()
        val days = listeningStats.recentDays(7)
        _state.update {
            it.copy(
                listeningTotalMs = snapshot.totalMs,
                listeningTodayMs = snapshot.todayMs,
                listeningDays = days,
            )
        }
    }

    fun exportBackup(uri: Uri) {
        viewModelScope.launch {
            BackupManager.export(AsmrApp.instance, uri)
                .onSuccess { Toast.makeText(AsmrApp.instance, it, Toast.LENGTH_LONG).show() }
                .onFailure { Toast.makeText(AsmrApp.instance, "导出失败：${it.message ?: "未知错误"}", Toast.LENGTH_LONG).show() }
        }
    }

    fun exportLog(uri: Uri) {
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val hours = settings.settings.first().logExportHours
                    val text = com.asmr.player.util.AppLog.dump(hours)
                    AsmrApp.instance.contentResolver.openOutputStream(uri)?.use {
                        it.write(text.toByteArray())
                    } ?: throw java.io.IOException("无法写入")
                    hours to text.length
                }.let { (hours, length) ->
                    "日志已导出（最近 $hours 小时，$length 字符）"
                }
            }.onSuccess { Toast.makeText(AsmrApp.instance, it, Toast.LENGTH_LONG).show() }
                .onFailure { Toast.makeText(AsmrApp.instance, "导出日志失败：${it.message}", Toast.LENGTH_LONG).show() }
        }
    }

    fun importBackup(uri: Uri) {
        viewModelScope.launch {
            BackupManager.importMerge(AsmrApp.instance, uri)
                .onSuccess { Toast.makeText(AsmrApp.instance, it, Toast.LENGTH_LONG).show() }
                .onFailure { Toast.makeText(AsmrApp.instance, "导入失败：${it.message ?: "未知错误"}", Toast.LENGTH_LONG).show() }
        }
    }

    val downloadedBytes: StateFlow<Long> = library.downloadedBytes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    init {
        viewModelScope.launch {
            asmr.routed.collect { value ->
                _state.update { it.copy(requestStarted = value) }
            }
        }
        viewModelScope.launch {
            asmr.mode.collect { value ->
                _state.update { it.copy(requestMode = value) }
            }
        }
        viewModelScope.launch {
            asmr.routeResult.collect { value ->
                _state.update { it.copy(routeResult = value) }
            }
        }
        viewModelScope.launch {
            EchTunnel.state.collect { value ->
                _state.update { it.copy(echState = value, echPort = EchTunnel.localPort) }
            }
        }
        viewModelScope.launch {
            BergamotEngine.state.collect { value ->
                _state.update { current ->
                    when (value) {
                        is BergamotEngine.State.Idle -> current.copy(
                            firefoxDownloading = false,
                            firefoxProgress = 0,
                            firefoxDownloadedBytes = 0L,
                            firefoxTotalBytes = 0L,
                            firefoxStatus = "离线模型尚未下载",
                        )

                        is BergamotEngine.State.Downloading -> {
                            val progress = if (value.total > 0L) {
                                ((value.downloaded * 100L) / value.total).toInt()
                            } else {
                                0
                            }
                            current.copy(
                                firefoxDownloading = true,
                                firefoxProgress = progress,
                                firefoxDownloadedBytes = value.downloaded,
                                firefoxTotalBytes = value.total,
                                firefoxStatus = if (value.current.isBlank()) {
                                    "正在准备模型"
                                } else {
                                    "正在下载 ${value.current} · $progress%"
                                },
                            )
                        }

                        is BergamotEngine.State.Ready -> current.copy(
                            firefoxDownloading = false,
                            firefoxProgress = 100,
                            firefoxStatus = "离线模型已就绪",
                        )

                        is BergamotEngine.State.Failed -> current.copy(
                            firefoxDownloading = false,
                            firefoxStatus = "下载失败：${value.message}",
                        )
                    }
                }
            }
        }
        viewModelScope.launch {
            settings.settings.collect { value ->
                val stored = BaseUrl.display(value.baseUrl)
                _state.update { current ->
                    current.copy(
                        // 只有输入框还停留在上次同步值（用户没动过）时才覆盖，
                        // 否则用户正在编辑的内容会被持久化流冲掉。
                        draftBaseUrl = if (current.draftBaseUrl == syncedBaseUrl) stored else current.draftBaseUrl,
                        sourceId = SourceId.fromId(value.sourceId).id,
                        blurNsfw = value.blurNsfw,
                        sleepFade = value.sleepFade,
                        audioQualityFirst = value.audioQualityFirst,
                        audioGainDb = value.audioGainDb,
                        audioPreset = value.audioPreset,
                        floatingLyrics = value.floatingLyrics,
                        downloadTree = value.downloadTree,
                        systemLyrics = value.systemLyrics,
                        subtitleSize = value.subtitleSize,
                        subtitleAlpha = value.subtitleAlpha,
                        subtitleOffset = value.subtitleOffset,
                        subtitleX = value.subtitleX,
                        downloadConcurrency = value.downloadConcurrency,
                        overlayLocked = value.overlayLocked,
                        overlayClickThrough = value.overlayClickThrough,
                        wifiOnlyDownload = value.wifiOnlyDownload,
                        autoFavoriteStatus = value.autoFavoriteStatus,
                        autoTranslateJapanese = value.autoTranslateJapanese,
                        translationProvider = if (
                            syncedTranslationProvider == null ||
                            current.translationProvider == syncedTranslationProvider
                        ) value.translationProvider else current.translationProvider,
                        translationApiKey = if (
                            syncedTranslationApiKey == null ||
                            current.translationApiKey == syncedTranslationApiKey
                        ) value.translationApiKey else current.translationApiKey,
                        translationAppId = if (
                            syncedTranslationAppId == null ||
                            current.translationAppId == syncedTranslationAppId
                        ) value.translationAppId else current.translationAppId,
                        translationBaseUrl = if (
                            syncedTranslationBaseUrl == null ||
                            current.translationBaseUrl == syncedTranslationBaseUrl
                        ) value.translationBaseUrl else current.translationBaseUrl,
                        translationModel = if (
                            syncedTranslationModel == null ||
                            current.translationModel == syncedTranslationModel
                        ) value.translationModel else current.translationModel,
                        translationProxyUrl = if (
                            syncedTranslationProxyUrl == null ||
                            current.translationProxyUrl == syncedTranslationProxyUrl
                        ) value.translationProxyUrl else current.translationProxyUrl,
                        subtitleColor = value.subtitleColor,
                        strictTls = value.strictTls,
                        logExportHours = value.logExportHours,
                        logRetentionDays = value.logRetentionDays,
                    )
                }
                // 只有在确实把持久化值写进输入框时才推进同步基准。
                if (_state.value.draftBaseUrl == stored) syncedBaseUrl = stored
                val synced = _state.value
                if (synced.translationProvider == value.translationProvider) {
                    syncedTranslationProvider = value.translationProvider
                }
                if (synced.translationApiKey == value.translationApiKey) {
                    syncedTranslationApiKey = value.translationApiKey
                }
                if (synced.translationAppId == value.translationAppId) {
                    syncedTranslationAppId = value.translationAppId
                }
                if (synced.translationBaseUrl == value.translationBaseUrl) {
                    syncedTranslationBaseUrl = value.translationBaseUrl
                }
                if (synced.translationModel == value.translationModel) {
                    syncedTranslationModel = value.translationModel
                }
                if (synced.translationProxyUrl == value.translationProxyUrl) {
                    syncedTranslationProxyUrl = value.translationProxyUrl
                }
            }
        }
        viewModelScope.launch { refreshTranslationCacheInternal() }
    }

    fun refreshTranslationCache() = viewModelScope.launch { refreshTranslationCacheInternal() }

    private suspend fun refreshTranslationCacheInternal() {
        val bytes = OnlineTranslator.cacheSizeBytes()
        _state.update { it.copy(translationCacheBytes = bytes) }
    }

    fun clearTranslationCache() = viewModelScope.launch {
        OnlineTranslator.clearCache()
        SubtitleTranslationCache.clear()
        QueueSubtitlePrefetcher.reset()
        _state.update {
            it.copy(
                translationCacheBytes = 0L,
                translationMessage = "翻译缓存已清理",
                translationOk = true,
            )
        }
    }

    fun onDraftChange(value: String) {
        _state.update { it.copy(draftBaseUrl = value, testMessage = null, testOk = null) }
    }

    fun setSource(source: SourceId) {
        _state.update { it.copy(sourceId = source.id) }
        viewModelScope.launch { settings.setSourceId(source) }
    }

    fun probeChannel() {
        if (_state.value.channelTesting) return
        val source = SourceId.fromId(_state.value.sourceId)
        _state.update { it.copy(channelTesting = true, channelMessage = null, channelOk = null) }
        viewModelScope.launch {
            if (source != SourceId.ASMR_ONE) {
                asmr.health(source)
                    .onSuccess {
                        _state.update {
                            it.copy(
                                channelTesting = false,
                                channelOk = true,
                                channelMessage = "${source.label} 站点直连可用",
                            )
                        }
                    }
                    .onFailure { error ->
                        _state.update {
                            it.copy(
                                channelTesting = false,
                                channelOk = false,
                                channelMessage = error.friendlyMessage(),
                            )
                        }
                    }
                return@launch
            }
            runCatching { NetworkDiagnostics.diagnose() }
                .onSuccess { result ->
                    _state.update {
                        it.copy(
                            channelTesting = false,
                            channelOk = result.healthy,
                            channelMessage = result.text,
                        )
                    }
                }
                .onFailure { error ->
                    _state.update {
                        it.copy(
                            channelTesting = false,
                            channelOk = false,
                            channelMessage = error.friendlyMessage(),
                        )
                    }
                }
        }
    }

    fun testConnection() {
        val draft = BaseUrl.normalize(_state.value.draftBaseUrl)
        if (!BaseUrl.isUsable(draft)) {
            _state.update { it.copy(testMessage = "请填一个形如 https://example.com 的地址（http:// 只允许 127.0.0.1 / localhost）", testOk = false) }
            return
        }
        _state.update { it.copy(testing = true, testMessage = null, testOk = null) }
        viewModelScope.launch {
            val result = runCatching {
                val api = NetworkFactory.api(draft)
                val health = api.health()
                if (!health.ok) throw IllegalStateException("接口服务返回异常")
                api.works(1)
            }
            result.onSuccess { page ->
                _state.update {
                    it.copy(
                        testing = false,
                        testOk = true,
                        testMessage = "备用接口可用 · 返回 ${page.works.size} 个作品",
                    )
                }
            }.onFailure { throwable ->
                _state.update {
                    it.copy(testing = false, testOk = false, testMessage = throwable.friendlyMessage())
                }
            }
        }
    }

    fun save() {
        val draft = BaseUrl.normalize(_state.value.draftBaseUrl)
        if (draft.isNotEmpty() && !BaseUrl.isUsable(draft)) {
            _state.update { it.copy(testMessage = "地址格式不对，示例：https://example.com（http:// 只允许 127.0.0.1 / localhost）", testOk = false) }
            return
        }
        _state.update { it.copy(saving = true) }
        viewModelScope.launch {
            settings.setBaseUrl(draft)
            val stored = settings.baseUrl.first()
            _state.update {
                it.copy(
                    saving = false,
                    draftBaseUrl = BaseUrl.display(stored),
                    testOk = true,
                    testMessage = if (stored.isBlank()) {
                        "已清空备用接口，只走内置直连"
                    } else {
                        "已保存 ${BaseUrl.display(stored)}"
                    },
                )
            }
        }
    }

    fun setAudioQualityFirst(value: Boolean) {
        _state.update { it.copy(audioQualityFirst = value) }
        viewModelScope.launch { settings.setAudioQualityFirst(value) }
    }

    fun setAudioGainDb(value: Int) {
        val clamped = value.coerceIn(0, AudioTuning.MAX_GAIN_DB)
        _state.update { it.copy(audioGainDb = clamped) }
        viewModelScope.launch { settings.setAudioGainDb(clamped) }
    }

    fun setAudioPreset(value: String) {
        val preset = AudioPreset.fromId(value)
        _state.update { it.copy(audioPreset = preset.id) }
        viewModelScope.launch { settings.setAudioPreset(preset.id) }
    }

    fun setFloatingLyrics(value: Boolean) {
        _state.update { it.copy(floatingLyrics = value) }
        viewModelScope.launch { settings.setFloatingLyrics(value) }
    }

    fun setSubtitleSize(value: Float) {
        _state.update { it.copy(subtitleSize = value) }
        viewModelScope.launch { settings.setSubtitleSize(value) }
    }

    fun setSubtitleAlpha(value: Float) {
        _state.update { it.copy(subtitleAlpha = value) }
        viewModelScope.launch { settings.setSubtitleAlpha(value) }
    }

    fun setOverlayLocked(value: Boolean) {
        _state.update { it.copy(overlayLocked = value) }
        viewModelScope.launch { settings.setOverlayLocked(value) }
    }

    fun setOverlayClickThrough(value: Boolean) {
        _state.update { it.copy(overlayClickThrough = value) }
        viewModelScope.launch { settings.setOverlayClickThrough(value) }
    }

    fun setLogExportHours(value: Int) {
        _state.update { it.copy(logExportHours = value) }
        viewModelScope.launch { settings.setLogExportHours(value) }
    }

    fun setLogRetentionDays(value: Int) {
        _state.update { it.copy(logRetentionDays = value) }
        viewModelScope.launch { settings.setLogRetentionDays(value) }
    }

    fun setDownloadConcurrency(value: Int) {
        _state.update { it.copy(downloadConcurrency = value) }
        viewModelScope.launch { settings.setDownloadConcurrency(value) }
    }

    fun setSubtitleX(value: Int) {
        _state.update { it.copy(subtitleX = value) }
        viewModelScope.launch { settings.setSubtitleX(value) }
    }

    fun setSubtitleOffset(value: Int) {
        _state.update { it.copy(subtitleOffset = value) }
        viewModelScope.launch { settings.setSubtitleOffset(value) }
    }

    fun setSystemLyrics(value: Boolean) {
        _state.update { it.copy(systemLyrics = value) }
        viewModelScope.launch { settings.setSystemLyrics(value) }
    }

    fun setDownloadTree(uri: String) {
        _state.update { it.copy(downloadTree = uri) }
        viewModelScope.launch {
            settings.setDownloadTree(uri)
            runCatching { LocalImporter.scan(AsmrApp.instance, AsmrApp.instance.library) }
        }
    }

    fun setBlurNsfw(value: Boolean) {
        _state.update { it.copy(blurNsfw = value) }
        viewModelScope.launch { settings.setBlurNsfw(value) }
    }

    fun setWifiOnlyDownload(value: Boolean) = viewModelScope.launch {
        _state.update { it.copy(wifiOnlyDownload = value) }
        settings.setWifiOnlyDownload(value)
    }

    fun setStrictTls(value: Boolean) = viewModelScope.launch {
        _state.update { it.copy(strictTls = value) }
        settings.setStrictTls(value)
    }

    fun setSubtitleColor(value: Int) = viewModelScope.launch {
        _state.update { it.copy(subtitleColor = value) }
        settings.setSubtitleColor(value)
    }

    fun setAutoFavoriteStatus(value: Boolean) = viewModelScope.launch {
        _state.update { it.copy(autoFavoriteStatus = value) }
        settings.setAutoFavoriteStatus(value)
    }

    fun setAutoTranslateJapanese(value: Boolean) = viewModelScope.launch {
        _state.update { it.copy(autoTranslateJapanese = value, translationMessage = null, translationOk = null) }
        settings.setAutoTranslateJapanese(value)
    }

    fun setTranslationProvider(value: String) = viewModelScope.launch {
        val provider = TranslationProvider.fromId(value)
        _state.update {
            it.copy(
                translationProvider = provider.id,
                translationMessage = null,
                translationOk = null,
            )
        }
        settings.setTranslationProvider(provider.id)
        if (provider == TranslationProvider.FIREFOX) {
            settings.setAutoTranslateJapanese(true)
            _state.update { it.copy(autoTranslateJapanese = true) }
            preloadFirefoxModels()
        }
    }

    fun setTranslationApiKey(value: String) {
        _state.update {
            it.copy(translationApiKey = value.trim(), translationMessage = null, translationOk = null)
        }
    }

    fun setTranslationAppId(value: String) {
        _state.update {
            it.copy(translationAppId = value.trim(), translationMessage = null, translationOk = null)
        }
    }

    fun setTranslationBaseUrl(value: String) {
        _state.update {
            it.copy(translationBaseUrl = value, translationMessage = null, translationOk = null)
        }
    }

    fun setTranslationModel(value: String) {
        _state.update {
            it.copy(translationModel = value, translationMessage = null, translationOk = null)
        }
    }

    fun setTranslationProxyUrl(value: String) {
        _state.update {
            it.copy(translationProxyUrl = value, translationMessage = null, translationOk = null)
        }
    }

    fun preloadFirefoxModels() = viewModelScope.launch {
        if (BergamotEngine.isReady()) return@launch
        _state.update {
            it.copy(
                firefoxDownloading = true,
                firefoxStatus = "正在准备模型",
            )
        }
        runCatching { BergamotEngine.preload() }
            .onFailure { throwable ->
                _state.update {
                    it.copy(
                        firefoxDownloading = false,
                        firefoxStatus = "下载失败：${throwable.message ?: "未知错误"}",
                    )
                }
            }
    }

    fun saveTranslationConfig() = viewModelScope.launch {
        persistTranslation()
        _state.update {
            it.copy(
                translationMessage = "翻译配置已保存",
                translationOk = true,
            )
        }
    }

    fun testTranslation() = viewModelScope.launch {
        persistTranslation()
        val config = settings.settings.first().translationConfig()
        if (!config.ready) {
            _state.update {
                it.copy(
                    translationTesting = false,
                    translationOk = false,
                    translationMessage = "配置不完整，请填写 API Key" +
                        if (config.provider == TranslationProvider.BAIDU) " 与 AppID" else "",
                )
            }
            return@launch
        }
        _state.update {
            it.copy(translationTesting = true, translationMessage = null, translationOk = null)
        }
        runCatching { OnlineTranslator.test(config) }
            .onSuccess { sample ->
                _state.update {
                    it.copy(
                        translationTesting = false,
                        translationOk = true,
                        translationMessage = "连接成功 · 示例译文：$sample",
                    )
                }
            }
            .onFailure { throwable ->
                _state.update {
                    it.copy(
                        translationTesting = false,
                        translationOk = false,
                        translationMessage = throwable.message ?: "翻译服务连接失败",
                    )
                }
            }
    }

    private suspend fun persistTranslation() {
        val value = _state.value
        settings.setTranslationProvider(value.translationProvider)
        settings.setTranslationApiKey(value.translationApiKey)
        settings.setTranslationAppId(value.translationAppId)
        settings.setTranslationBaseUrl(value.translationBaseUrl)
        settings.setTranslationModel(value.translationModel)
        settings.setTranslationProxyUrl(value.translationProxyUrl)
    }

    fun setSleepFade(value: Boolean) {
        _state.update { it.copy(sleepFade = value) }
        viewModelScope.launch { settings.setSleepFade(value) }
    }

    fun clearHistory() {
        viewModelScope.launch { library.clearHistory() }
    }
}
