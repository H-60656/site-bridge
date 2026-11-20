package com.asmr.player.data.translate

import com.asmr.player.AsmrApp
import com.asmr.player.data.local.DownloadEntity
import com.asmr.player.data.local.DownloadState
import com.asmr.player.data.local.MetaTranslationEntity
import com.asmr.player.data.local.WorkCache
import com.asmr.player.data.prefs.SettingsStore
import com.asmr.player.data.prefs.translationConfig
import com.asmr.player.data.repo.LibraryRepository
import com.asmr.player.domain.AudioTrack
import com.asmr.player.domain.WorkDetail
import com.asmr.player.domain.WorkItem
import com.asmr.player.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray

object MetadataTranslator {

    private const val MAX_PER_RUN = 80
    private const val MAX_DETAIL = 120
    private const val CHUNK_SIZE = 16
    private const val GROUP_PAUSE_MS = 800L

    private data class Pending(
        val kind: String,
        val source: String,
        val language: TranslationLanguage.Source,
    )

    fun start(app: AsmrApp) {
        app.appScope.launch {
            combine(app.library.downloads, app.settings.settings, BergamotEngine.state) { downloads, settings, engineState ->
                Triple(downloads.filter { it.state == DownloadState.DONE }, settings, engineState)
            }
                .distinctUntilChanged()
                .collectLatest { (downloads, settings, engineState) ->
                    if (!settings.autoTranslateJapanese) return@collectLatest
                    val config = settings.translationConfig()
                    if (!config.ready) return@collectLatest
                    if (config.provider == TranslationProvider.FIREFOX && engineState !is BergamotEngine.State.Ready) {
                        return@collectLatest
                    }
                    try {
                        translatePending(app, downloads, config)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        AppLog.w("TRANSLATE", "离线元数据翻译失败：${error.message}")
                    }
                }
        }
    }

    private fun localReady(config: TranslationConfig): Boolean =
        config.provider != TranslationProvider.FIREFOX ||
            BergamotEngine.state.value is BergamotEngine.State.Ready

    suspend fun translateVisible(
        library: LibraryRepository,
        settings: SettingsStore,
        works: List<WorkItem>,
    ) {
        val appSettings = settings.settings.first()
        if (!appSettings.autoTranslateJapanese) return
        val config = appSettings.translationConfig()
        if (!config.ready || !localReady(config)) return
        val unique = works.distinctBy { it.id }
        if (unique.isEmpty()) return
        val known = library.metaTranslationSnapshot()
        val pending = LinkedHashMap<String, Pending>()
        val local = LinkedHashMap<String, MetaTranslationEntity>()

        fun add(kind: String, raw: String) {
            val source = raw.trim()
            if (source.isBlank()) return
            val key = MetaTranslationKey.of(kind, source)
            if (known[key].orEmpty().isNotBlank()) return
            if (pending.containsKey(key)) return
            val language = TranslationLanguage.detect(source) ?: return
            if (pending.size >= MAX_PER_RUN) return
            pending[key] = Pending(kind, source, language)
        }

        fun addLocal(kind: String, raw: String) {
            val source = raw.trim()
            if (source.isBlank() || TranslationLanguage.detect(source) == TranslationLanguage.Source.JAPANESE) return
            val key = MetaTranslationKey.of(kind, source)
            if (known[key].orEmpty().isNotBlank()) return
            val simplifiedText = ChineseText.toSimplified(source)
            if (simplifiedText == source) return
            local[key] = MetaTranslationEntity(
                kind = kind,
                source = source,
                translated = simplifiedText,
                provider = "local",
                updatedAt = System.currentTimeMillis(),
            )
        }

        unique.forEach { work ->
            add(MetaTranslationKind.WORK_TITLE, work.title)
            add(MetaTranslationKind.CIRCLE, work.circleName)
            addLocal(MetaTranslationKind.WORK_TITLE, work.title)
            addLocal(MetaTranslationKind.CIRCLE, work.circleName)
        }
        unique.forEach { work ->
            work.tags.forEach { add(MetaTranslationKind.TAG, it) }
            work.tags.forEach { addLocal(MetaTranslationKind.TAG, it) }
        }

        if (local.isNotEmpty()) library.saveMetaTranslations(local.values.toList())
        if (pending.isEmpty()) return
        val saved = translatePendingItems(library, pending.values.toList(), config)
        AppLog.i(
            "TRANSLATE",
            "列表元数据 在线=$saved 本地=${local.size} 数量=${unique.size}",
        )
    }

    private suspend fun translatePending(
        app: AsmrApp,
        downloads: List<DownloadEntity>,
        config: TranslationConfig,
    ) {
        val known = app.library.metaTranslationSnapshot()
        val pending = LinkedHashMap<String, Pending>()
        val local = LinkedHashMap<String, MetaTranslationEntity>()
        var limited = 0

        fun add(kind: String, raw: String) {
            val source = raw.trim()
            if (source.isBlank()) return
            val key = MetaTranslationKey.of(kind, source)
            if (known[key].orEmpty().isNotBlank()) return
            if (pending.containsKey(key)) return
            val language = TranslationLanguage.detect(source) ?: return
            if (pending.size >= MAX_PER_RUN) {
                limited++
                return
            }
            pending[key] = Pending(kind, source, language)
        }

        fun addLocal(kind: String, raw: String) {
            val source = raw.trim()
            if (source.isBlank() || TranslationLanguage.detect(source) == TranslationLanguage.Source.JAPANESE) return
            val key = MetaTranslationKey.of(kind, source)
            if (known[key].orEmpty().isNotBlank()) return
            val simplifiedText = ChineseText.toSimplified(source)
            if (simplifiedText == source) return
            local[key] = MetaTranslationEntity(
                kind = kind,
                source = source,
                translated = simplifiedText,
                provider = "local",
                updatedAt = System.currentTimeMillis(),
            )
        }

        val works = downloads.map { it.workId }.distinct()
        downloads.forEach { entity ->
            add(MetaTranslationKind.WORK_TITLE, entity.workTitle)
            add(MetaTranslationKind.TRACK_TITLE, entity.trackTitle)
        }
        val metaByWork = works.mapNotNull { workId ->
            WorkCache.readMeta(app, workId)?.let { workId to it }
        }.toMap()
        metaByWork.values.forEach { meta ->
            add(MetaTranslationKind.WORK_TITLE, meta.optString("title"))
            add(MetaTranslationKind.CIRCLE, meta.optString("circle"))
            meta.optJSONArray("tags")?.forEachString { add(MetaTranslationKind.TAG, it) }
            meta.optJSONArray("authorNames")?.forEachString { add(MetaTranslationKind.AUTHOR, it) }
            addLocal(MetaTranslationKind.WORK_TITLE, meta.optString("title"))
            addLocal(MetaTranslationKind.CIRCLE, meta.optString("circle"))
            meta.optJSONArray("tags")?.forEachString { addLocal(MetaTranslationKind.TAG, it) }
            meta.optJSONArray("authorNames")?.forEachString { addLocal(MetaTranslationKind.AUTHOR, it) }
        }
        downloads.forEach { entity ->
            addLocal(MetaTranslationKind.WORK_TITLE, entity.workTitle)
            addLocal(MetaTranslationKind.TRACK_TITLE, entity.trackTitle)
        }

        if (local.isNotEmpty()) {
            app.library.saveMetaTranslations(local.values.toList())
        }

        val saved = translatePendingItems(app.library, pending.values.toList(), config)

        AppLog.i(
            "TRANSLATE",
            "离线元数据 本地=${local.size} 在线=$saved 本轮上限=$MAX_PER_RUN 限流跳过=$limited 待补=${pending.size - saved}",
        )
    }

    private suspend fun translatePendingItems(
        library: LibraryRepository,
        pending: List<Pending>,
        config: TranslationConfig,
    ): Int {
        var saved = 0
        pending.groupBy { it.language }.forEach { (language, items) ->
            items.chunked(CHUNK_SIZE).forEach chunkLoop@{ chunk ->
                val translated = try {
                    OnlineTranslator.translateMetadata(
                        texts = chunk.map { it.source },
                        config = config,
                        sourceLang = language.code,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    AppLog.w("TRANSLATE", "元数据 ${language.code} 翻译失败：${error.message}")
                    return@chunkLoop
                }
                val rows = chunk.mapIndexedNotNull { index, item ->
                    val target = translated.getOrNull(index).orEmpty().trim()
                    if (target.isBlank() || target == item.source) {
                        null
                    } else {
                        MetaTranslationEntity(
                            kind = item.kind,
                            source = item.source,
                            translated = target,
                            provider = config.provider.id,
                            updatedAt = System.currentTimeMillis(),
                        )
                    }
                }
                if (rows.isNotEmpty()) {
                    library.saveMetaTranslations(rows)
                    saved += rows.size
                }
                delay(GROUP_PAUSE_MS)
            }
        }
        return saved
    }

    suspend fun translateDetail(
        library: LibraryRepository,
        settings: SettingsStore,
        detail: WorkDetail,
        tracks: List<AudioTrack> = detail.tracks,
    ) {
        val appSettings = settings.settings.first()
        if (!appSettings.autoTranslateJapanese) return
        val config = appSettings.translationConfig()
        if (!config.ready || !localReady(config)) return
        val known = library.metaTranslationSnapshot()
        val pending = LinkedHashMap<String, Pending>()
        val local = LinkedHashMap<String, MetaTranslationEntity>()

        fun add(kind: String, raw: String) {
            val source = raw.trim()
            if (source.isBlank()) return
            val key = MetaTranslationKey.of(kind, source)
            if (known[key].orEmpty().isNotBlank()) return
            if (pending.containsKey(key)) return
            val language = TranslationLanguage.detect(source) ?: return
            if (pending.size >= MAX_DETAIL) return
            pending[key] = Pending(kind, source, language)
        }

        fun addLocal(kind: String, raw: String) {
            val source = raw.trim()
            if (source.isBlank() || TranslationLanguage.detect(source) == TranslationLanguage.Source.JAPANESE) return
            val key = MetaTranslationKey.of(kind, source)
            if (known[key].orEmpty().isNotBlank()) return
            val simplifiedText = ChineseText.toSimplified(source)
            if (simplifiedText == source) return
            local[key] = MetaTranslationEntity(
                kind = kind,
                source = source,
                translated = simplifiedText,
                provider = "local",
                updatedAt = System.currentTimeMillis(),
            )
        }

        add(MetaTranslationKind.WORK_TITLE, detail.work.title)
        add(MetaTranslationKind.CIRCLE, detail.work.circleName)
        detail.work.tags.forEach { add(MetaTranslationKind.TAG, it) }
        detail.authorNames.forEach { add(MetaTranslationKind.AUTHOR, it) }
        tracks.forEach { add(MetaTranslationKind.TRACK_TITLE, it.title) }
        tracks.mapNotNull { track -> track.folders.firstOrNull() }.distinct()
            .forEach { add(MetaTranslationKind.FOLDER, it) }

        addLocal(MetaTranslationKind.WORK_TITLE, detail.work.title)
        addLocal(MetaTranslationKind.CIRCLE, detail.work.circleName)
        detail.work.tags.forEach { addLocal(MetaTranslationKind.TAG, it) }
        detail.authorNames.forEach { addLocal(MetaTranslationKind.AUTHOR, it) }
        tracks.forEach { addLocal(MetaTranslationKind.TRACK_TITLE, it.title) }
        tracks.mapNotNull { track -> track.folders.firstOrNull() }.distinct()
            .forEach { addLocal(MetaTranslationKind.FOLDER, it) }

        if (local.isNotEmpty()) library.saveMetaTranslations(local.values.toList())
        if (pending.isEmpty()) return
        val saved = translatePendingItems(library, pending.values.toList(), config)
        AppLog.i(
            "TRANSLATE",
            "详情元数据 在线=$saved 本地=${local.size} 待补=${pending.size - saved}",
        )
    }


    private inline fun JSONArray.forEachString(action: (String) -> Unit) {
        for (index in 0 until length()) action(optString(index))
    }
}
