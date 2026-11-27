package com.asmr.player.data.repo

import com.asmr.player.AsmrApp
import com.asmr.player.data.local.MoonPathIndex
import com.asmr.player.data.local.WorkCache
import com.asmr.player.data.local.WorkDetailCache
import com.asmr.player.data.prefs.SettingsStore
import com.asmr.player.data.remote.AsmrHentaiSource
import com.asmr.player.data.remote.AsmrMoonSource
import com.asmr.player.data.remote.PopularRequest
import com.asmr.player.data.remote.ScriptHttp
import com.asmr.player.data.remote.RouteResult
import com.asmr.player.data.remote.SourceMode
import com.asmr.player.data.remote.UpstreamHttpException
import com.asmr.player.data.remote.SourceRouter
import com.asmr.player.data.script.ScriptTextDecoder
import com.asmr.player.domain.AudioTrack
import com.asmr.player.domain.ScriptLanguage
import com.asmr.player.domain.ScriptRef
import com.asmr.player.domain.SourceId
import com.asmr.player.domain.WorkDetail
import com.asmr.player.domain.WorkItem
import com.asmr.player.domain.WorkPage
import com.asmr.player.domain.searchWorkId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import com.asmr.player.util.AppLog
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val DETAIL_TTL_MS = 10L * 60 * 1000
private const val DETAIL_BROKEN_MS = 5L * 60 * 1000

class AsmrRepository(
    private val router: SourceRouter,
    private val settings: SettingsStore,
) {

    val mode: StateFlow<SourceMode> = router.mode
    val routed: StateFlow<Boolean> = router.requested
    val routeResult: StateFlow<RouteResult> = router.lastResult
    val sourceId: Flow<SourceId> = settings.settings.map { SourceId.fromId(it.sourceId) }

    private val hentai = AsmrHentaiSource()
    private val moon = AsmrMoonSource(
        index = MoonPathIndex(
            AsmrApp.instance.getSharedPreferences("moon_index", android.content.Context.MODE_PRIVATE),
        ),
    )

    private val detailBrokenUntil = AtomicLong(0L)

    suspend fun works(page: Int, source: SourceId): Result<WorkPage> {
        if (source == SourceId.ASMR_HENTAI) {
            return resultOf { hentai.works(page).toPage() }.onSuccess { cachePage(it) }
        }
        if (source == SourceId.ASMR_MOON) {
            return resultOf { moon.works(page).toPage() }.onSuccess { cachePage(it) }
        }
        return resultOf {
            router.call(
                direct = { works(page) },
                proxy = { works(page) },
            ).toPage()
        }.onSuccess { cachePage(it) }
    }

    suspend fun search(query: String, page: Int, source: SourceId): Result<WorkPage> {
        searchWorkId(query, source, page)?.let { id ->
            detail(id).getOrNull()?.let { detail ->
                return Result.success(WorkPage(items = listOf(detail.work), page = 1, totalCount = 1))
            }
        }
        if (source == SourceId.ASMR_HENTAI) {
            return resultOf { hentai.search(query, page).toPage() }.onSuccess { cachePage(it) }
        }
        if (source == SourceId.ASMR_MOON) {
            return resultOf { moon.search(query, page).toPage() }.onSuccess { cachePage(it) }
        }
        return resultOf {
            router.call(
                direct = { search(query, page) },
                proxy = { search(query, page) },
            ).toPage()
        }.onSuccess { cachePage(it) }
    }

    suspend fun recommendations(favoriteCodes: List<String>, source: SourceId): Result<List<WorkItem>> {
        if (source == SourceId.ASMR_HENTAI) {
            return resultOf { hentai.recommendations(favoriteCodes).map { it.toWorkItem() } }
        }
        if (source == SourceId.ASMR_MOON) {
            return resultOf { moon.recommendations().map { it.toWorkItem() } }
        }
        return resultOf {
            val page: com.asmr.player.data.remote.WorkPageDto = router.call(
                direct = { popular(1) },
                proxy = { popular(PopularRequest(page = 1)) },
            )
            page.works.map { it.toWorkItem() }
        }
    }

    suspend fun detail(id: Long, preferCache: Boolean = true): Result<WorkDetail> {
        if (SourceId.isHentai(id)) return hentaiDetail(id, preferCache)
        if (SourceId.isMoon(id)) return moonDetail(id, preferCache)
        val context = AsmrApp.instance
        if (preferCache) {
            WorkDetailCache.readFresh(context, id, DETAIL_TTL_MS)?.let { return Result.success(it) }
        }
        if (System.currentTimeMillis() < detailBrokenUntil.get()) {
            fallbackDetail(id)?.let { return Result.success(it) }
        }
        val detailResult = resultOf {
            val pair = router.call(
                direct = {
                    val work = work(id)
                    work to ordered(tracks(id).toAudioTracks(work.hasSubtitle))
                },
                proxy = {
                    val work = work(id)
                    val nodes = try {
                        trackNodes(id, flat = false)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Throwable) {
                        null
                    }
                    val tracks = nodes?.takeIf { it.isNotEmpty() }?.toAudioTracks(work.hasSubtitle)
                        ?: tracks(id).tracks.map { it.toAudioTrack() }
                    work to ordered(tracks)
                },
            )
            val work = pair.first
            WorkDetail(
                work = work.toWorkItem(),
                tracks = pair.second,
                authorNames = work.vas.map { it.name }.filter { it.isNotBlank() },
                price = work.price,
                rateCount = work.rateCount,
            )
        }
        val result = detailResult.onSuccess { detail -> cacheDetail(context, detail) }
        if (result.isSuccess) return result
        val error = result.exceptionOrNull()
        if (error is UpstreamHttpException && error.code in 502..504) {
            detailBrokenUntil.set(System.currentTimeMillis() + DETAIL_BROKEN_MS)
            AppLog.w("DETAIL", "详情接口返回 ${error.code}，${DETAIL_BROKEN_MS / 60000} 分钟内改用本地缓存与曲目接口")
        }
        val fallback = WorkDetailCache.read(context, id) ?: fallbackDetail(id) ?: run {
            AppLog.w("DETAIL", "本地兜底不可用 work=$id：缺少元数据或曲目")
            return result
        }
        AppLog.i("DETAIL", "使用本地兜底 work=$id 轨道=${fallback.tracks.size}")
        cacheDetail(context, fallback)
        return Result.success(fallback)
    }

    private suspend fun moonDetail(id: Long, preferCache: Boolean): Result<WorkDetail> {
        val context = AsmrApp.instance
        if (preferCache) {
            WorkDetailCache.readFresh(context, id, DETAIL_TTL_MS)?.let { return Result.success(it) }
        }
        val result = resultOf {
            val work = moon.work(id)
            val tracks = ordered(moon.tracks(id).toAudioTracks(work.hasSubtitle))
            WorkDetail(
                work = work.toWorkItem(),
                tracks = tracks,
                authorNames = work.vas.map { it.name }.filter { it.isNotBlank() },
                price = work.price,
                rateCount = work.rateCount,
            )
        }
        result.onSuccess { cacheDetail(context, it) }
        if (result.isSuccess) return result
        val fallback = WorkDetailCache.read(context, id) ?: fallbackDetail(id) ?: return result
        cacheDetail(context, fallback)
        return Result.success(fallback)
    }

    private suspend fun hentaiDetail(id: Long, preferCache: Boolean): Result<WorkDetail> {
        val context = AsmrApp.instance
        if (preferCache) {
            WorkDetailCache.readFresh(context, id, DETAIL_TTL_MS)?.let { return Result.success(it) }
        }
        val result = resultOf {
            val code = SourceId.hentaiCode(id) ?: throw IllegalStateException("作品编号无效")
            val work = hentai.work(id)
            val tracks = ordered(hentaiScripts(code, hentai.tracks(id).toAudioTracks(work.hasSubtitle)))
            WorkDetail(
                work = work.toWorkItem(),
                tracks = tracks,
                authorNames = emptyList(),
                price = work.price,
                rateCount = work.rateCount,
            )
        }
        result.onSuccess { cacheDetail(context, it) }
        if (result.isSuccess) return result
        val fallback = WorkDetailCache.read(context, id) ?: fallbackDetail(id) ?: return result
        cacheDetail(context, fallback)
        return Result.success(fallback)
    }

    private fun cacheDetail(context: android.content.Context, detail: WorkDetail) {
        WorkDetailCache.save(context, detail)
        WorkCache.saveScripts(
            context,
            detail.work.id,
            detail.tracks.flatMap { it.scripts }.distinctBy { it.url },
        )
        val item = detail.work
        WorkCache.saveLibraryMeta(
            context = context,
            workId = item.id,
            title = item.title,
            circle = item.circleName,
            tags = item.tags,
            authors = detail.authorNames,
            language = item.languageLabel.orEmpty(),
            coverPath = item.coverPath,
            nsfw = item.nsfw,
            durationSec = item.durationSec,
            dlCount = item.dlCount,
            rate = item.rate,
            releaseDate = item.releaseDate,
            hasSubtitle = item.hasSubtitle,
        )
        AsmrApp.instance.appScope.launch {
            WorkCache.ensureCover(context, item.id, item.coverPath)
        }
    }

    private fun hentaiScripts(code: String, tracks: List<AudioTrack>): List<AudioTrack> =
        tracks.map { track ->
            track.copy(
                scripts = listOf(
                    ScriptRef(
                        url = AsmrHentaiSource.scriptUrl(code, track.hash, "ja"),
                        title = "AI 日文字幕",
                        folders = track.folders,
                        language = ScriptLanguage.JA,
                    ),
                    ScriptRef(
                        url = AsmrHentaiSource.scriptUrl(code, track.hash, "en"),
                        title = "AI 英文字幕",
                        folders = track.folders,
                        language = ScriptLanguage.EN,
                    ),
                )
            )
        }

    private suspend fun fallbackDetail(id: Long): WorkDetail? {
        val context = AsmrApp.instance
        val meta = WorkCache.readMeta(context, id) ?: return null
        val list = tracks(id).getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        val cover = meta.optString("coverPath")
        val item = WorkItem(
            id = id,
            title = meta.optString("title").ifBlank { list.first().workTitle },
            circleName = meta.optString("circle"),
            nsfw = meta.optBoolean("nsfw"),
            releaseDate = meta.optString("releaseDate").ifBlank { null },
            durationSec = meta.optDouble("durationSec", 0.0),
            dlCount = meta.optInt("dlCount", 0),
            rate = meta.optDouble("rate", 0.0),
            tags = meta.stringList("tags"),
            coverPath = cover,
            thumbPath = cover,
            languageLabel = meta.optString("language").ifBlank { null },
            hasSubtitle = meta.optBoolean("hasSubtitle"),
        )
        return WorkDetail(
            work = item,
            tracks = list,
            authorNames = meta.stringList("authorNames"),
            price = 0,
            rateCount = 0,
        )
    }

    private fun cachePage(page: WorkPage) {
        val context = AsmrApp.instance
        page.items.forEach { item ->
            WorkCache.saveLibraryMeta(
                context = context,
                workId = item.id,
                title = item.title,
                circle = item.circleName,
                tags = item.tags,
                authors = emptyList(),
                language = item.languageLabel.orEmpty(),
                coverPath = item.coverPath,
                nsfw = item.nsfw,
                durationSec = item.durationSec,
                dlCount = item.dlCount,
                rate = item.rate,
                releaseDate = item.releaseDate,
                hasSubtitle = item.hasSubtitle,
            )
        }
    }

    private fun JSONObject.stringList(key: String): List<String> {
        val array = optJSONArray(key) ?: return emptyList()
        return List(array.length()) { array.optString(it) }.filter { it.isNotBlank() }
    }

    suspend fun tracks(id: Long): Result<List<AudioTrack>> {
        if (SourceId.isHentai(id)) {
            return resultOf { ordered(hentaiTracks(id)) }
        }
        if (SourceId.isMoon(id)) {
            return resultOf {
                val work = moon.work(id)
                ordered(moon.tracks(id).toAudioTracks(work.hasSubtitle))
            }
        }
        return resultOf {
            router.call(
                direct = { ordered(tracks(id).toAudioTracks()) },
                proxy = { ordered(tracks(id).tracks.map { it.toAudioTrack() }) },
            )
        }
    }

    private suspend fun hentaiTracks(id: Long): List<AudioTrack> {
        val code = SourceId.hentaiCode(id) ?: throw IllegalStateException("作品编号无效")
        val work = hentai.work(id)
        return hentaiScripts(code, hentai.tracks(id).toAudioTracks(work.hasSubtitle))
    }

    suspend fun health(source: SourceId): Result<Unit> {
        if (source == SourceId.ASMR_HENTAI) {
            return resultOf {
                hentai.works(1)
                Unit
            }
        }
        if (source == SourceId.ASMR_MOON) {
            return resultOf {
                moon.works(1)
                Unit
            }
        }
        return resultOf {
            val result = router.call(
                direct = { health() },
                proxy = { health() },
            )
            if (!result.ok) throw IllegalStateException("接口未就绪")
            Unit
        }
    }

    private suspend fun ordered(list: List<com.asmr.player.domain.AudioTrack>): List<com.asmr.player.domain.AudioTrack> =
        com.asmr.player.domain.AudioOrdering.apply(list, settings.settings.first().audioQualityFirst)

    suspend fun proxyBase(): String = settings.baseUrl.first()

    suspend fun scriptText(url: String): Result<String> = resultOf {
        if (url.startsWith(AsmrHentaiSource.SCRIPT_PREFIX)) {
            return@resultOf cachedScript(url) ?: hentai.transcriptVtt(url).also { putScript(url, it) }
        }
        if (url.startsWith("file:")) {
            return@resultOf withContext(Dispatchers.IO) {
                val path = android.net.Uri.parse(url).path ?: url.removePrefix("file://")
                ScriptTextDecoder.decode(java.io.File(path).readBytes())
            }
        }
        if (url.startsWith("content:")) {
            return@resultOf withContext(Dispatchers.IO) {
                AsmrApp.instance.contentResolver.openInputStream(android.net.Uri.parse(url))
                    ?.use { ScriptTextDecoder.decode(it.readBytes()) }
                    ?: throw IllegalStateException("字幕内容为空")
            }
        }
        cachedScript(url) ?: ScriptHttp.fetch(url).getOrThrow().also { putScript(url, it) }
    }

    // PlayerViewModel 与 PlaybackService 会并发取字幕，LRU 必须加锁，
    // 否则 LinkedHashMap 在 accessOrder 模式下并发读写可能死循环。
    private val scriptCache = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > 64
    }

    private fun cachedScript(url: String): String? = synchronized(scriptCache) { scriptCache[url] }

    private fun putScript(url: String, text: String) {
        synchronized(scriptCache) { scriptCache[url] = text }
    }

    private companion object {

        /** 与 runCatching 等价，但不会吞掉协程取消信号，避免被取消的请求把结果写回 UI。 */
        inline fun <T> resultOf(block: () -> T): Result<T> = try {
            Result.success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }

    private fun com.asmr.player.data.remote.WorkPageDto.toPage(): WorkPage = WorkPage(
        items = works.map { it.toWorkItem() },
        recommended = recommended.map { it.toWorkItem() },
        page = pagination.currentPage,
        totalCount = pagination.totalCount,
    )
}
