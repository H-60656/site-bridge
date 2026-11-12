package com.asmr.player.data.repo

import com.asmr.player.AsmrApp
import com.asmr.player.data.local.WorkCache
import com.asmr.player.data.local.WorkDetailCache
import com.asmr.player.data.prefs.SettingsStore
import com.asmr.player.data.remote.EchTunnel
import com.asmr.player.data.remote.SourceMode
import com.asmr.player.data.remote.Upstream
import com.asmr.player.data.remote.UpstreamHttpException
import com.asmr.player.data.remote.SourceRouter
import com.asmr.player.data.script.ScriptTextDecoder
import com.asmr.player.domain.AudioTrack
import com.asmr.player.domain.WorkDetail
import com.asmr.player.domain.WorkItem
import com.asmr.player.domain.WorkPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.Request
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

    private val detailBrokenUntil = AtomicLong(0L)

    suspend fun works(page: Int): Result<WorkPage> = resultOf {
        router.call(
            direct = { works(page) },
            proxy = { works(page) },
        ).toPage()
    }.onSuccess { cachePage(it) }

    suspend fun search(query: String, page: Int): Result<WorkPage> = resultOf {
        router.call(
            direct = { search(query, page) },
            proxy = { search(query, page) },
        ).toPage()
    }.onSuccess { cachePage(it) }

    suspend fun detail(id: Long, preferCache: Boolean = true): Result<WorkDetail> {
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
        val result = detailResult.onSuccess { detail ->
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
        WorkDetailCache.save(context, fallback)
        WorkCache.saveScripts(
            context,
            id,
            fallback.tracks.flatMap { it.scripts }.distinctBy { it.url },
        )
        return Result.success(fallback)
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

    suspend fun tracks(id: Long): Result<List<AudioTrack>> = resultOf {
        router.call(
            direct = { ordered(tracks(id).toAudioTracks()) },
            proxy = { tracks(id).tracks.map { it.toAudioTrack() } },
        )
    }

    suspend fun health(): Result<Unit> = resultOf {
        val result = router.call(
            direct = { health() },
            proxy = { health() },
        )
        if (!result.ok) throw IllegalStateException("接口未就绪")
        Unit
    }

    private suspend fun ordered(list: List<com.asmr.player.domain.AudioTrack>): List<com.asmr.player.domain.AudioTrack> =
        com.asmr.player.domain.AudioOrdering.apply(list, settings.settings.first().audioQualityFirst)

    suspend fun proxyBase(): String = settings.baseUrl.first()

    suspend fun scriptText(url: String): Result<String> = resultOf {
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
        cachedScript(url) ?: withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(EchTunnel.wrap(url))
                .header("Accept", "text/plain,*/*")
                .header("User-Agent", SCRIPT_USER_AGENT)
                .build()
            Upstream.api.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw UpstreamHttpException(response.code)
                val bytes = response.body?.bytes() ?: throw IllegalStateException("字幕内容为空")
                ScriptTextDecoder.decode(bytes, response.header("Content-Type"))
            }
        }.also { putScript(url, it) }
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
        const val SCRIPT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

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
        page = pagination.currentPage,
        totalCount = pagination.totalCount,
    )
}
