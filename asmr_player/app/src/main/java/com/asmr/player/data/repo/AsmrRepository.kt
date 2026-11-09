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
import com.asmr.player.domain.AudioTrack
import com.asmr.player.domain.WorkDetail
import com.asmr.player.domain.WorkItem
import com.asmr.player.domain.WorkPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.Request
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val DETAIL_TTL_MS = 10L * 60 * 1000

class AsmrRepository(
    private val router: SourceRouter,
    private val settings: SettingsStore,
) {

    val mode: StateFlow<SourceMode> = router.mode

    suspend fun works(page: Int): Result<WorkPage> = resultOf {
        router.call(
            direct = { works(page) },
            proxy = { works(page) },
        ).toPage()
    }

    suspend fun search(query: String, page: Int): Result<WorkPage> = resultOf {
        router.call(
            direct = { search(query, page) },
            proxy = { search(query, page) },
        ).toPage()
    }

    suspend fun detail(id: Long, preferCache: Boolean = true): Result<WorkDetail> {
        val context = AsmrApp.instance
        if (preferCache) {
            WorkDetailCache.readFresh(context, id, DETAIL_TTL_MS)?.let { return Result.success(it) }
        }
        return resultOf {
            val pair = router.call(
                direct = { work(id) to ordered(tracks(id).toAudioTracks()) },
                proxy = { work(id) to tracks(id).tracks.map { it.toAudioTrack() } },
            )
            val work = pair.first
            WorkDetail(
                work = work.toWorkItem(),
                tracks = pair.second,
                authorNames = work.vas.map { it.name }.filter { it.isNotBlank() },
                price = work.price,
                rateCount = work.rateCount,
            )
        }.onSuccess { detail ->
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
            )
            AsmrApp.instance.appScope.launch {
                WorkCache.ensureCover(context, item.id, item.coverPath)
            }
        }.recoverCatching { error ->
            WorkDetailCache.read(context, id) ?: throw error
        }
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
                java.io.File(url.removePrefix("file://")).readText()
            }
        }
        if (url.startsWith("content:")) {
            return@resultOf withContext(Dispatchers.IO) {
                AsmrApp.instance.contentResolver.openInputStream(android.net.Uri.parse(url))
                    ?.use { it.bufferedReader().readText() }
                    ?: throw IllegalStateException("台本内容为空")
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
                response.body?.string() ?: throw IllegalStateException("台本内容为空")
            }
        }.also { putScript(url, it) }
    }

    // PlayerViewModel 与 PlaybackService 会并发取台本，LRU 必须加锁，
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
