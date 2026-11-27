package com.asmr.player.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.asmr.player.data.remote.BaseUrl
import com.asmr.player.data.remote.NetworkFactory
import com.asmr.player.data.translate.TranslationConfig
import com.asmr.player.data.translate.TranslationProvider
import com.asmr.player.domain.SourceId
import com.asmr.player.util.AppLog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "asmr_settings")

/** 从备份 JSON 读浮点数：非法/非数值（optDouble 返回 NaN）一律丢弃，并钳到合法范围。 */
private fun JSONObject.optFloatIn(name: String, min: Float, max: Float): Float? {
    if (!has(name)) return null
    val value = optDouble(name).toFloat()
    if (value.isNaN() || value.isInfinite()) return null
    return value.coerceIn(min, max)
}

/** 从备份 JSON 读整数：只接受数字/数字字符串，拒绝 "x" 之类的脏值。 */
private fun JSONObject.optIntIn(name: String, min: Int, max: Int): Int? {
    if (!has(name)) return null
    val value = when (val raw = opt(name)) {
        is Number -> raw.toInt()
        is String -> raw.toIntOrNull() ?: return null
        else -> return null
    }
    return value.coerceIn(min, max)
}

data class AppSettings(
    val baseUrl: String = "",
    val sourceId: String = SourceId.ASMR_ONE.id,
    val blurNsfw: Boolean = false,
    val searchHistory: Map<String, List<String>> = emptyMap(),
    val lastSpeed: Float = 1f,
    val lastRepeatMode: Int = 0,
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
    // 播放页 ±1s/±0.2s 的歌词时间偏移(ms)，与纵向位置 subtitleOffset(dp) 互不覆盖
    val subtitleTimingOffset: Int = 0,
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
    val subtitleColor: Int = 0xFFF3EC,
    val strictTls: Boolean = false,
    val logExportHours: Int = 24,
    val logRetentionDays: Int = 7,
)

class SettingsStore(private val context: Context) {

    private object Keys {
        val BASE_URL = stringPreferencesKey("base_url")
        val SOURCE_ID = stringPreferencesKey("source_id")
        val BLUR_NSFW = booleanPreferencesKey("blur_nsfw")
        val SEARCHES = stringPreferencesKey("recent_searches")
        fun searches(source: SourceId) = stringPreferencesKey("recent_searches_${source.id}")
        val SPEED = floatPreferencesKey("last_speed")
        val REPEAT = intPreferencesKey("last_repeat")
        val SLEEP_FADE = booleanPreferencesKey("sleep_fade")
        val AUDIO_QUALITY = booleanPreferencesKey("audio_quality_first")
        val AUDIO_GAIN_DB = intPreferencesKey("audio_gain_db")
        val AUDIO_PRESET = stringPreferencesKey("audio_preset")
        val FLOATING_LYRICS = booleanPreferencesKey("floating_lyrics")
        val DOWNLOAD_TREE = stringPreferencesKey("download_tree")
        val SYSTEM_LYRICS = booleanPreferencesKey("system_lyrics")
        val SUBTITLE_SIZE = floatPreferencesKey("subtitle_size")
        val SUBTITLE_ALPHA = floatPreferencesKey("subtitle_alpha")
        val SUBTITLE_OFFSET = intPreferencesKey("subtitle_offset")
        val SUBTITLE_TIMING_OFFSET = intPreferencesKey("subtitle_timing_offset")
        val SUBTITLE_X = intPreferencesKey("subtitle_x")
        val DOWNLOAD_CONCURRENCY = intPreferencesKey("download_concurrency")
        val OVERLAY_LOCKED = booleanPreferencesKey("overlay_locked")
        val OVERLAY_CLICK_THROUGH = booleanPreferencesKey("overlay_click_through")
        val WIFI_ONLY = booleanPreferencesKey("wifi_only_download")
        val AUTO_FAVORITE = booleanPreferencesKey("auto_favorite_status")
        val AUTO_TRANSLATE_JAPANESE = booleanPreferencesKey("auto_translate_japanese")
        val TRANSLATION_PROVIDER = stringPreferencesKey("translation_provider")
        val TRANSLATION_API_KEY = stringPreferencesKey("translation_api_key")
        val TRANSLATION_APP_ID = stringPreferencesKey("translation_app_id")
        val TRANSLATION_BASE_URL = stringPreferencesKey("translation_base_url")
        val TRANSLATION_MODEL = stringPreferencesKey("translation_model")
        val TRANSLATION_PROXY_URL = stringPreferencesKey("translation_proxy_url")
        val SUBTITLE_COLOR = intPreferencesKey("subtitle_color")
        val STRICT_TLS = booleanPreferencesKey("strict_tls")
        val LOG_EXPORT_HOURS = intPreferencesKey("log_export_hours")
        val LOG_RETENTION_DAYS = intPreferencesKey("log_retention_days")
    }

    suspend fun exportMap(): JSONObject {
        val current = settings.first()
        return JSONObject().apply {
            put("baseUrl", current.baseUrl)
            put("sourceId", current.sourceId)
            put("blurNsfw", current.blurNsfw)
            put("recentSearches", JSONArray().apply {
                current.searchHistory[SourceId.ASMR_ONE.id].orEmpty().forEach { put(it) }
            })
            put("searchHistory", JSONObject().apply {
                current.searchHistory.forEach { (source, values) ->
                    put(source, JSONArray().apply { values.forEach { put(it) } })
                }
            })
            put("lastSpeed", current.lastSpeed.toDouble())
            put("lastRepeatMode", current.lastRepeatMode)
            put("sleepFade", current.sleepFade)
            put("audioQualityFirst", current.audioQualityFirst)
            put("audioGainDb", current.audioGainDb)
            put("audioPreset", current.audioPreset)
            put("floatingLyrics", current.floatingLyrics)
            put("downloadTree", current.downloadTree)
            put("systemLyrics", current.systemLyrics)
            put("subtitleSize", current.subtitleSize.toDouble())
            put("subtitleAlpha", current.subtitleAlpha.toDouble())
            put("subtitleOffset", current.subtitleOffset)
            put("subtitleTimingOffset", current.subtitleTimingOffset)
            put("subtitleX", current.subtitleX)
            put("downloadConcurrency", current.downloadConcurrency)
            put("overlayLocked", current.overlayLocked)
            put("overlayClickThrough", current.overlayClickThrough)
            put("wifiOnlyDownload", current.wifiOnlyDownload)
            put("autoFavoriteStatus", current.autoFavoriteStatus)
            put("autoTranslateJapanese", current.autoTranslateJapanese)
            put("translationProvider", current.translationProvider)
            put("translationAppId", current.translationAppId)
            put("translationBaseUrl", current.translationBaseUrl)
            put("translationModel", current.translationModel)
            put("translationProxyUrl", current.translationProxyUrl)
            put("subtitleColor", current.subtitleColor)
            put("strictTls", current.strictTls)
            put("logExportHours", current.logExportHours)
            put("logRetentionDays", current.logRetentionDays)
        }
    }

    suspend fun importMap(json: JSONObject) {
        context.dataStore.edit { prefs ->
            if (json.has("baseUrl")) {
                val incoming = json.optString("baseUrl")
                if (incoming.isBlank() || BaseUrl.isValid(incoming)) {
                    prefs[Keys.BASE_URL] = BaseUrl.normalize(incoming)
                }
            }
            if (json.has("sourceId")) {
                prefs[Keys.SOURCE_ID] = SourceId.fromId(json.optString("sourceId")).id
            }
            if (json.has("blurNsfw")) prefs[Keys.BLUR_NSFW] = json.optBoolean("blurNsfw")
            if (json.has("recentSearches")) {
                val searches = json.optJSONArray("recentSearches")
                val list = mutableListOf<String>()
                if (searches != null) {
                    for (index in 0 until searches.length()) list += searches.optString(index)
                }
                prefs[Keys.SEARCHES] = list.joinToString("\u0001")
            }
            if (json.has("searchHistory")) {
                val history = json.optJSONObject("searchHistory")
                SourceId.entries.forEach { source ->
                    val items = history?.optJSONArray(source.id) ?: return@forEach
                    val list = mutableListOf<String>()
                    for (index in 0 until items.length()) {
                        items.optString(index).trim().takeIf { it.isNotEmpty() }?.let(list::add)
                    }
                    prefs[Keys.searches(source)] = list.take(10).joinToString("\u0001")
                }
            }
            if (prefs[Keys.searches(SourceId.ASMR_ONE)] == null) {
                prefs[Keys.SEARCHES]?.let { prefs[Keys.searches(SourceId.ASMR_ONE)] = it }
            }
            // 数值字段统一经 optFloatIn/optIntIn：拒绝 NaN / "x" 等脏值，并钳到 UI 允许的合法范围。
            json.optFloatIn("lastSpeed", 0.5f, 2f)?.let { prefs[Keys.SPEED] = it }
            json.optIntIn("lastRepeatMode", 0, 2)?.let { prefs[Keys.REPEAT] = it }
            if (json.has("sleepFade")) prefs[Keys.SLEEP_FADE] = json.optBoolean("sleepFade")
            if (json.has("audioQualityFirst")) prefs[Keys.AUDIO_QUALITY] = json.optBoolean("audioQualityFirst")
            json.optIntIn("audioGainDb", 0, AudioTuning.MAX_GAIN_DB)?.let { prefs[Keys.AUDIO_GAIN_DB] = it }
            if (json.has("audioPreset")) prefs[Keys.AUDIO_PRESET] = AudioPreset.fromId(json.optString("audioPreset")).id
            if (json.has("floatingLyrics")) prefs[Keys.FLOATING_LYRICS] = json.optBoolean("floatingLyrics")
            if (json.has("downloadTree")) prefs[Keys.DOWNLOAD_TREE] = json.optString("downloadTree")
            if (json.has("systemLyrics")) prefs[Keys.SYSTEM_LYRICS] = json.optBoolean("systemLyrics")
            json.optFloatIn("subtitleSize", 12f, 28f)?.let { prefs[Keys.SUBTITLE_SIZE] = it }
            json.optFloatIn("subtitleAlpha", 0.2f, 1f)?.let { prefs[Keys.SUBTITLE_ALPHA] = it }
            json.optIntIn("subtitleOffset", 60, 400)?.let { prefs[Keys.SUBTITLE_OFFSET] = it }
            json.optIntIn("subtitleTimingOffset", -5_000, 5_000)?.let { prefs[Keys.SUBTITLE_TIMING_OFFSET] = it }
            json.optIntIn("subtitleX", -200, 200)?.let { prefs[Keys.SUBTITLE_X] = it }
            json.optIntIn("downloadConcurrency", 1, 3)?.let { prefs[Keys.DOWNLOAD_CONCURRENCY] = it }
            if (json.has("overlayLocked")) prefs[Keys.OVERLAY_LOCKED] = json.optBoolean("overlayLocked")
            if (json.has("overlayClickThrough")) prefs[Keys.OVERLAY_CLICK_THROUGH] = json.optBoolean("overlayClickThrough")
            if (json.has("wifiOnlyDownload")) prefs[Keys.WIFI_ONLY] = json.optBoolean("wifiOnlyDownload")
            if (json.has("autoFavoriteStatus")) prefs[Keys.AUTO_FAVORITE] = json.optBoolean("autoFavoriteStatus")
            if (json.has("autoTranslateJapanese")) prefs[Keys.AUTO_TRANSLATE_JAPANESE] = json.optBoolean("autoTranslateJapanese")
            if (json.has("translationProvider")) {
                prefs[Keys.TRANSLATION_PROVIDER] = TranslationProvider.fromId(json.optString("translationProvider")).id
            }
            if (json.has("translationAppId")) prefs[Keys.TRANSLATION_APP_ID] = json.optString("translationAppId").trim()
            if (json.has("translationBaseUrl")) {
                prefs[Keys.TRANSLATION_BASE_URL] = normalizeTranslationBaseUrl(json.optString("translationBaseUrl"))
            }
            if (json.has("translationModel")) {
                prefs[Keys.TRANSLATION_MODEL] = json.optString("translationModel").trim()
                    .ifBlank { TranslationConfig.DEFAULT_MODEL }
            }
            if (json.has("translationProxyUrl")) {
                prefs[Keys.TRANSLATION_PROXY_URL] = normalizeTranslationProxyUrl(json.optString("translationProxyUrl"))
            }
            if (json.has("subtitleColor")) prefs[Keys.SUBTITLE_COLOR] = json.optInt("subtitleColor")
            if (json.has("strictTls")) prefs[Keys.STRICT_TLS] = json.optBoolean("strictTls")
            json.optIntIn("logExportHours", 1, 168)?.let { prefs[Keys.LOG_EXPORT_HOURS] = it }
            json.optIntIn("logRetentionDays", 1, 90)?.let { prefs[Keys.LOG_RETENTION_DAYS] = it }
        }
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { prefs ->
        val legacySearches = prefs[Keys.SEARCHES]
            ?.split(SEPARATOR)
            ?.filter { it.isNotBlank() }
            .orEmpty()
        AppSettings(
            baseUrl = prefs[Keys.BASE_URL].orEmpty(),
            sourceId = prefs[Keys.SOURCE_ID]?.let { SourceId.fromId(it).id } ?: SourceId.ASMR_ONE.id,
            blurNsfw = prefs[Keys.BLUR_NSFW] ?: false,
            searchHistory = SourceId.entries.associate { source ->
                val values = prefs[Keys.searches(source)]
                    ?.split(SEPARATOR)
                    ?.filter { it.isNotBlank() }
                    .orEmpty()
                source.id to if (source == SourceId.ASMR_ONE && values.isEmpty()) legacySearches else values
            },
            lastSpeed = prefs[Keys.SPEED] ?: 1f,
            lastRepeatMode = prefs[Keys.REPEAT] ?: 0,
            sleepFade = prefs[Keys.SLEEP_FADE] ?: true,
            audioQualityFirst = prefs[Keys.AUDIO_QUALITY] ?: true,
            audioGainDb = prefs[Keys.AUDIO_GAIN_DB] ?: 0,
            audioPreset = AudioPreset.fromId(prefs[Keys.AUDIO_PRESET].orEmpty()).id,
            floatingLyrics = prefs[Keys.FLOATING_LYRICS] ?: true,
            downloadTree = prefs[Keys.DOWNLOAD_TREE].orEmpty(),
            systemLyrics = prefs[Keys.SYSTEM_LYRICS] ?: false,
            subtitleSize = (prefs[Keys.SUBTITLE_SIZE] ?: 16f).coerceIn(12f, 28f),
            subtitleAlpha = (prefs[Keys.SUBTITLE_ALPHA] ?: 0.85f).coerceIn(0.2f, 1f),
            subtitleOffset = (prefs[Keys.SUBTITLE_OFFSET] ?: 160).coerceIn(60, 400),
            subtitleTimingOffset = (prefs[Keys.SUBTITLE_TIMING_OFFSET] ?: 0).coerceIn(-5_000, 5_000),
            subtitleX = (prefs[Keys.SUBTITLE_X] ?: 0).coerceIn(-200, 200),
            downloadConcurrency = (prefs[Keys.DOWNLOAD_CONCURRENCY] ?: 2).coerceIn(1, 3),
            overlayLocked = prefs[Keys.OVERLAY_LOCKED] ?: false,
            overlayClickThrough = prefs[Keys.OVERLAY_CLICK_THROUGH] ?: false,
            wifiOnlyDownload = prefs[Keys.WIFI_ONLY] ?: false,
            autoFavoriteStatus = prefs[Keys.AUTO_FAVORITE] ?: false,
            autoTranslateJapanese = prefs[Keys.AUTO_TRANSLATE_JAPANESE] ?: true,
            translationProvider = TranslationProvider.fromId(prefs[Keys.TRANSLATION_PROVIDER]).id,
            translationApiKey = SecretStore.decrypt(prefs[Keys.TRANSLATION_API_KEY].orEmpty()),
            translationAppId = prefs[Keys.TRANSLATION_APP_ID].orEmpty(),
            translationBaseUrl = prefs[Keys.TRANSLATION_BASE_URL] ?: TranslationConfig.DEFAULT_BASE_URL,
            translationModel = prefs[Keys.TRANSLATION_MODEL] ?: TranslationConfig.DEFAULT_MODEL,
            translationProxyUrl = prefs[Keys.TRANSLATION_PROXY_URL].orEmpty(),
            subtitleColor = prefs[Keys.SUBTITLE_COLOR] ?: 0xFFF3EC,
            strictTls = prefs[Keys.STRICT_TLS] ?: false,
            logExportHours = prefs[Keys.LOG_EXPORT_HOURS] ?: 24,
            logRetentionDays = prefs[Keys.LOG_RETENTION_DAYS] ?: 7,
        )
    }

    val baseUrl: Flow<String> = settings.map { it.baseUrl }

    suspend fun setLogExportHours(value: Int) {
        context.dataStore.edit { it[Keys.LOG_EXPORT_HOURS] = value.coerceIn(1, 168) }
    }

    suspend fun setLogRetentionDays(value: Int) {
        context.dataStore.edit { it[Keys.LOG_RETENTION_DAYS] = value.coerceIn(1, 90) }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { AppLog.cleanup(value) }
    }

    suspend fun setBaseUrl(url: String) {
        val normalized = BaseUrl.normalize(url)
        require(url.isBlank() || BaseUrl.isValid(normalized)) { "地址格式不正确（需 https://，http:// 仅限 127.0.0.1 / localhost）" }
        context.dataStore.edit { it[Keys.BASE_URL] = normalized }
        NetworkFactory.clear()
    }

    suspend fun setSourceId(source: SourceId) {
        context.dataStore.edit { it[Keys.SOURCE_ID] = source.id }
    }

    suspend fun setBlurNsfw(value: Boolean) {
        context.dataStore.edit { it[Keys.BLUR_NSFW] = value }
    }

    suspend fun setAudioQualityFirst(value: Boolean) {
        context.dataStore.edit { it[Keys.AUDIO_QUALITY] = value }
    }

    suspend fun setAudioGainDb(value: Int) {
        context.dataStore.edit { it[Keys.AUDIO_GAIN_DB] = value.coerceIn(0, AudioTuning.MAX_GAIN_DB) }
    }

    suspend fun setAudioPreset(value: String) {
        context.dataStore.edit { it[Keys.AUDIO_PRESET] = AudioPreset.fromId(value).id }
    }

    suspend fun setFloatingLyrics(value: Boolean) {
        context.dataStore.edit { it[Keys.FLOATING_LYRICS] = value }
    }

    suspend fun setSubtitleSize(value: Float) {
        context.dataStore.edit { it[Keys.SUBTITLE_SIZE] = value.coerceIn(12f, 28f) }
    }

    suspend fun setSubtitleAlpha(value: Float) {
        context.dataStore.edit { it[Keys.SUBTITLE_ALPHA] = value.coerceIn(0.2f, 1f) }
    }

    suspend fun setOverlayLocked(value: Boolean) {
        context.dataStore.edit { it[Keys.OVERLAY_LOCKED] = value }
    }

    suspend fun setOverlayClickThrough(value: Boolean) {
        context.dataStore.edit { it[Keys.OVERLAY_CLICK_THROUGH] = value }
    }

    suspend fun setDownloadConcurrency(value: Int) {
        context.dataStore.edit { it[Keys.DOWNLOAD_CONCURRENCY] = value.coerceIn(1, 3) }
    }

    suspend fun setSubtitleX(value: Int) {
        context.dataStore.edit { it[Keys.SUBTITLE_X] = value.coerceIn(-200, 200) }
    }

    suspend fun setSubtitleOffset(value: Int) {
        context.dataStore.edit { it[Keys.SUBTITLE_OFFSET] = value.coerceIn(60, 400) }
    }

    suspend fun setSubtitleTimingOffset(value: Int) {
        context.dataStore.edit { it[Keys.SUBTITLE_TIMING_OFFSET] = value }
    }

    suspend fun setSystemLyrics(value: Boolean) {
        context.dataStore.edit { it[Keys.SYSTEM_LYRICS] = value }
    }

    suspend fun setDownloadTree(uri: String) {
        context.dataStore.edit { it[Keys.DOWNLOAD_TREE] = uri }
    }

    suspend fun setWifiOnlyDownload(value: Boolean) {
        context.dataStore.edit { it[Keys.WIFI_ONLY] = value }
    }

    suspend fun setStrictTls(value: Boolean) {
        context.dataStore.edit { it[Keys.STRICT_TLS] = value }
    }

    suspend fun setSubtitleColor(value: Int) {
        context.dataStore.edit { it[Keys.SUBTITLE_COLOR] = value }
    }

    suspend fun setAutoFavoriteStatus(value: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_FAVORITE] = value }
    }

    suspend fun setAutoTranslateJapanese(value: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_TRANSLATE_JAPANESE] = value }
    }

    suspend fun setTranslationProvider(value: String) {
        context.dataStore.edit { it[Keys.TRANSLATION_PROVIDER] = TranslationProvider.fromId(value).id }
    }

    suspend fun setTranslationApiKey(value: String) {
        context.dataStore.edit { it[Keys.TRANSLATION_API_KEY] = SecretStore.encrypt(value.trim()) }
    }

    suspend fun setTranslationAppId(value: String) {
        context.dataStore.edit { it[Keys.TRANSLATION_APP_ID] = value.trim() }
    }

    suspend fun setTranslationBaseUrl(value: String) {
        context.dataStore.edit { it[Keys.TRANSLATION_BASE_URL] = normalizeTranslationBaseUrl(value) }
    }

    suspend fun setTranslationModel(value: String) {
        context.dataStore.edit {
            it[Keys.TRANSLATION_MODEL] = value.trim().ifBlank { TranslationConfig.DEFAULT_MODEL }
        }
    }

    suspend fun setTranslationProxyUrl(value: String) {
        context.dataStore.edit { it[Keys.TRANSLATION_PROXY_URL] = normalizeTranslationProxyUrl(value) }
    }

    suspend fun setSleepFade(value: Boolean) {
        context.dataStore.edit { it[Keys.SLEEP_FADE] = value }
    }

    suspend fun rememberSpeed(value: Float) {
        context.dataStore.edit { it[Keys.SPEED] = value }
    }

    suspend fun rememberRepeatMode(value: Int) {
        context.dataStore.edit { it[Keys.REPEAT] = value }
    }

    suspend fun pushSearch(source: SourceId, query: String) {
        val clean = query.trim()
        if (clean.isEmpty()) return
        context.dataStore.edit { prefs ->
            val key = Keys.searches(source)
            val current = prefs[key]
                ?.split(SEPARATOR)
                ?.filter { it.isNotBlank() }
                .orEmpty()
                .ifEmpty {
                    if (source == SourceId.ASMR_ONE) {
                        prefs[Keys.SEARCHES]?.split(SEPARATOR)?.filter { it.isNotBlank() }.orEmpty()
                    } else {
                        emptyList()
                    }
                }
            val next = (listOf(clean) + current.filterNot { it.equals(clean, ignoreCase = true) })
                .take(MAX_SEARCH_HISTORY)
            prefs[key] = next.joinToString(SEPARATOR)
            if (source == SourceId.ASMR_ONE) prefs.remove(Keys.SEARCHES)
        }
    }

    suspend fun clearSearches(source: SourceId) {
        context.dataStore.edit {
            it.remove(Keys.searches(source))
            if (source == SourceId.ASMR_ONE) it.remove(Keys.SEARCHES)
        }
    }

    companion object {
        private const val SEPARATOR = "\u0001"
        private const val MAX_SEARCH_HISTORY = 10
    }
}

fun AppSettings.translationConfig(): TranslationConfig = TranslationConfig(
    provider = TranslationProvider.fromId(translationProvider),
    apiKey = translationApiKey,
    appId = translationAppId,
    baseUrl = translationBaseUrl,
    model = translationModel,
    proxyUrl = translationProxyUrl,
)

private fun normalizeTranslationBaseUrl(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isBlank()) return TranslationConfig.DEFAULT_BASE_URL
    val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
        trimmed
    } else {
        "https://$trimmed"
    }
    return withScheme.trimEnd('/')
}

private fun normalizeTranslationProxyUrl(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isBlank()) return ""
    val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
        trimmed
    } else {
        "https://$trimmed"
    }
    return withScheme.trimEnd('/')
}
