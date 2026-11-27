package com.asmr.player.data.remote

import com.asmr.player.data.local.MoonPathIndex
import com.asmr.player.domain.SourceId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

class MoonVerificationException(message: String) : IOException(message)

class AsmrMoonSource(
    private val client: OkHttpClient = Upstream.api,
    private val index: MoonPathIndex = MoonPathIndex(),
) {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
        encodeDefaults = true
    }

    private val catalogMutex = Mutex()
    private val ioLimit = Semaphore(4)
    private val categoryCaches = HashMap<String, CategoryCache>()
    private val snapshots = ConcurrentHashMap<Long, Snapshot>()

    @Volatile
    private var categories: List<MoonCategory>? = null

    suspend fun works(page: Int): WorkPageDto = catalogMutex.withLock {
        val list = categories ?: loadCategories().also { categories = it }
        if (list.isEmpty()) {
            return@withLock WorkPageDto(pagination = PaginationDto(currentPage = page, pageSize = PAGE_SIZE))
        }
        val offset = (page - 1) * PAGE_SIZE
        val caches = list.map { category ->
            categoryCaches.getOrPut(category.path) { CategoryCache(category.path, category.name) }
        }
        caches.forEach { ensureLoaded(it, 1) }
        while (caches.sumOf { it.items.size } < offset + PAGE_SIZE) {
            val next = caches.firstOrNull { !it.end } ?: break
            loadNext(next)
        }
        val flat = caches.flatMap { cache -> cache.items.map { cache to it } }
        WorkPageDto(
            works = flat.drop(offset).take(PAGE_SIZE).map { (cache, item) ->
                workDto(item.path, item.entry.name, cache.name)
            },
            pagination = PaginationDto(currentPage = page, pageSize = PAGE_SIZE, totalCount = 0),
        )
    }

    suspend fun search(query: String, page: Int): WorkPageDto {
        if (query.isBlank()) return WorkPageDto(pagination = PaginationDto(currentPage = page, pageSize = PAGE_SIZE))
        val data = api<MoonSearchData>(
            "api/fs/search",
            json.encodeToString(MoonSearchRequest(parent = "/", keywords = query, page = page, perPage = FETCH_SIZE)),
        )
        val found = LinkedHashMap<String, String>()
        data.content.forEach { entry ->
            if (entry.name.isBlank()) return@forEach
            val path = if (entry.isDir) join(entry.parent, entry.name) else entry.parent
            if (depth(path) < 2) return@forEach
            val title = if (entry.isDir) entry.name else MoonPathIndex.nameOf(path)
            found.putIfAbsent(MoonPathIndex.normalize(path), title)
        }
        return WorkPageDto(
            works = found.map { (path, name) -> workDto(path, name, null) },
            pagination = PaginationDto(currentPage = page, pageSize = PAGE_SIZE, totalCount = 0),
        )
    }

    suspend fun recommendations(limit: Int = 6): List<WorkDto> =
        works(1).works.distinctBy { it.id }.take(limit)

    suspend fun work(id: Long): WorkDto = snapshot(id).work

    suspend fun tracks(id: Long): List<TrackNodeDto> = snapshot(id).nodes

    suspend fun health() {
        works(1)
    }

    private suspend fun snapshot(id: Long): Snapshot {
        snapshots[id]?.let { return it }
        val sequence = SourceId.moonSequence(id) ?: throw IOException("ASMR Moon 作品编号无效")
        val path = index.pathFor(sequence) ?: throw IllegalStateException("ASMR Moon 作品索引已失效，请刷新首页后重试")
        val scan = scanFolder(path, depth = 0, workId = id, collectCover = true)
        val name = MoonPathIndex.nameOf(path)
        val category = MoonPathIndex.normalize(path).trim('/').substringBefore('/')
        val work = WorkDto(
            id = id,
            title = name,
            name = category,
            circle = CircleDto(name = category),
            release = scan.modified,
            createDate = scan.modified,
            tags = listOf(TagDto(name = category)),
            hasSubtitle = scan.hasSubtitle,
            coverUrl = scan.cover,
            mainCoverUrl = scan.cover,
            thumbnailCoverUrl = scan.cover,
            thumbnailUrl = scan.cover,
            samCoverUrl = scan.cover,
        )
        val snapshot = Snapshot(work, listOf(TrackNodeDto(type = "folder", title = name, children = scan.nodes)))
        snapshots[id] = snapshot
        return snapshot
    }

    private suspend fun scanFolder(
        path: String,
        depth: Int,
        workId: Long,
        collectCover: Boolean,
    ): FolderScan {
        val entries = listAll(path)
        val dirs = entries.filter { it.isDir }
        val files = entries.filterNot { it.isDir }
        val subtitles = files.filter { extension(it.name) in SUBTITLE_EXTENSIONS }
        val audios = files.filter { extension(it.name) in AUDIO_EXTENSIONS }
        val cover = if (collectCover) files.firstOrNull { extension(it.name) in IMAGE_EXTENSIONS } else null

        val coverUrl = cover?.let { rawUrl(join(path, it.name), it.sign) }
        val modified = entries.firstOrNull { !it.modified.isNullOrBlank() }?.modified
        val textNodes = coroutineScope {
            subtitles.map { entry ->
                async {
                    val url = rawUrl(join(path, entry.name), entry.sign)
                    TrackNodeDto(
                        type = "text",
                        title = entry.name,
                        mediaStreamUrl = url,
                        mediaDownloadUrl = url,
                        size = entry.size,
                    )
                }
            }.awaitAll()
        }
        val audioNodes = coroutineScope {
            audios.map { entry ->
                async {
                    val url = rawUrl(join(path, entry.name), entry.sign)
                    TrackNodeDto(
                        type = "audio",
                        title = entry.name.substringBeforeLast('.').ifBlank { entry.name },
                        hash = trackHash(join(path, entry.name)),
                        work = TrackWorkDto(
                            id = workId,
                            sourceId = SourceId.ASMR_MOON.id,
                            sourceType = "asmrmoon",
                        ),
                        workTitle = MoonPathIndex.nameOf(path),
                        mediaStreamUrl = url,
                        mediaDownloadUrl = url,
                        size = entry.size,
                    )
                }
            }.awaitAll()
        }
        val childScans = if (depth >= MAX_DEPTH) {
            emptyList()
        } else {
            dirs.map { entry -> scanFolder(join(path, entry.name), depth + 1, workId, collectCover = false) }
        }
        val childNodes = childScans
            .filter { it.nodes.isNotEmpty() }
            .map { child ->
                TrackNodeDto(type = "folder", title = MoonPathIndex.nameOf(child.path), children = child.nodes)
            }
        return FolderScan(
            nodes = childNodes + textNodes + audioNodes,
            hasSubtitle = subtitles.isNotEmpty() || childScans.any { it.hasSubtitle },
            cover = coverUrl,
            modified = modified,
            path = path,
        )
    }

    private suspend fun listAll(path: String): List<MoonEntry> {
        val result = ArrayList<MoonEntry>()
        var page = 1
        while (page <= MAX_PAGES) {
            val data = api<MoonListData>(
                "api/fs/list",
                json.encodeToString(MoonListRequest(path = path, page = page, perPage = FETCH_SIZE)),
            )
            result += data.content
            if (data.content.isEmpty() || data.content.size < FETCH_SIZE) break
            page++
        }
        return result
    }

    private suspend fun loadCategories(): List<MoonCategory> {
        val data = api<MoonListData>(
            "api/fs/list",
            json.encodeToString(MoonListRequest(path = "/", page = 1, perPage = FETCH_SIZE)),
        )
        return data.content
            .filter { it.isDir && it.name.isNotBlank() && it.name !in ADMIN_ROOTS }
            .map { MoonCategory(MoonPathIndex.normalize(join("/", it.name)), it.name) }
    }

    private suspend fun ensureLoaded(cache: CategoryCache, count: Int) {
        while (cache.items.size < count && !cache.end) loadNext(cache)
    }

    private suspend fun loadNext(cache: CategoryCache) {
        if (cache.end) return
        val next = cache.page + 1
        val data = api<MoonListData>(
            "api/fs/list",
            json.encodeToString(MoonListRequest(path = cache.path, page = next, perPage = FETCH_SIZE)),
        )
        cache.page = next
        data.content.filter { it.isDir && it.name.isNotBlank() }.forEach { entry ->
            cache.items += BucketEntry(MoonPathIndex.normalize(join(cache.path, entry.name)), entry)
        }
        cache.end = data.content.isEmpty() || data.content.size < FETCH_SIZE
    }

    private suspend fun rawUrl(path: String, sign: String?): String = ioLimit.withPermit {
        try {
            val data = api<MoonGetData>(
                "api/fs/get",
                json.encodeToString(MoonGetRequest(path = path)),
            )
            data.rawUrl?.trim()?.takeIf { it.isNotBlank() } ?: fallbackUrl(path, sign)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (verification: MoonVerificationException) {
            throw verification
        } catch (_: Exception) {
            fallbackUrl(path, sign)
        }
    }

    private fun fallbackUrl(path: String, sign: String?): String {
        val encoded = MoonPathIndex.normalize(path)
            .trim('/')
            .split('/')
            .joinToString("/") {
                java.net.URLEncoder.encode(it, Charsets.UTF_8.name()).replace("+", "%20")
            }
        val suffix = sign?.takeIf { it.isNotBlank() }
            ?.let { "?sign=" + java.net.URLEncoder.encode(it, Charsets.UTF_8.name()).replace("+", "%20") }
            .orEmpty()
        return "$CDN_URL/$encoded$suffix"
    }

    private fun workDto(path: String, name: String, categoryName: String?): WorkDto {
        val normalized = MoonPathIndex.normalize(path)
        val category = categoryName
            ?: normalized.trim('/').substringBefore('/').ifBlank { "ASMR Moon" }
        return WorkDto(
            id = SourceId.moonSequenceId(index.idFor(normalized)),
            title = name.ifBlank { MoonPathIndex.nameOf(normalized) },
            name = category,
            circle = CircleDto(name = category),
            tags = listOf(TagDto(name = category)),
        )
    }

    private suspend inline fun <reified T> api(path: String, payload: String): T {
        val body = post(path, payload)
        val response = json.decodeFromString<MoonResponse<T>>(body)
        if (response.code != 200) {
            throw IllegalStateException(response.message.ifBlank { "ASMR Moon 接口返回错误 ${response.code}" })
        }
        return response.data ?: throw IllegalStateException("ASMR Moon 接口返回空数据")
    }

    private suspend fun post(path: String, body: String): String = withContext(Dispatchers.IO) {
        var lastFailure: Exception? = null
        for (base in BASE_URLS) {
            val request = Request.Builder()
                .url(base + path)
                .post(body.toRequestBody(JSON_MEDIA))
                .header("Accept", "application/json")
                .header("Content-Type", "application/json;charset=UTF-8")
                .header("Accept-Language", "zh-CN,zh;q=0.9,ja;q=0.8")
                .header("User-Agent", USER_AGENT)
                .header("Referer", base)
                .header("Origin", base.trimEnd('/'))
                .header("X-Requested-With", "XMLHttpRequest")
                .build()
            try {
                client.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    val contentType = response.header("Content-Type").orEmpty()
                    val challenge = response.header("cf-mitigated").orEmpty().contains("challenge", true) ||
                        text.contains("MOONSHIELD", true) ||
                        text.contains("challenge-platform", true) ||
                        text.contains("cf_chl", true)
                    if (challenge || (response.code in intArrayOf(403, 429, 503) && contentType.contains("text/html", true))) {
                        throw MoonVerificationException(
                            "ASMR Moon 被 Cloudflare 人机验证拦截（HTTP ${response.code}），请在应用内打开验证页完成验证后重试",
                        )
                    }
                    if (!response.isSuccessful) throw UpstreamHttpException(response.code)
                    if (text.isBlank()) throw IOException("ASMR Moon 返回空响应")
                    if (text.trimStart().startsWith("<")) {
                        throw MoonVerificationException("ASMR Moon 返回了网页而不是接口数据，可能仍在人机验证")
                    }
                    return@withContext text
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                lastFailure = failure
            }
        }
        throw lastFailure ?: IOException("ASMR Moon 接口不可达")
    }

    private fun trackHash(path: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(path.toByteArray())
        val hex = digest.take(12).joinToString("") { "%02x".format(it) }
        return "moon_$hex"
    }

    private fun join(parent: String, name: String): String =
        MoonPathIndex.normalize(parent.trimEnd('/') + "/" + name)

    private fun depth(path: String): Int =
        MoonPathIndex.normalize(path).trim('/').split('/').count { it.isNotBlank() }

    private fun extension(name: String): String =
        name.substringAfterLast('.', "").lowercase()

    private data class MoonCategory(val path: String, val name: String)

    private data class BucketEntry(val path: String, val entry: MoonEntry)

    private class CategoryCache(val path: String, val name: String) {
        val items = ArrayList<BucketEntry>()
        var page = 0
        var end = false
    }

    private class Snapshot(val work: WorkDto, val nodes: List<TrackNodeDto>)

    private class FolderScan(
        val nodes: List<TrackNodeDto>,
        val hasSubtitle: Boolean,
        val cover: String?,
        val modified: String?,
        val path: String,
    )

    @Serializable
    private data class MoonResponse<T>(
        val code: Int = 0,
        val message: String = "",
        val data: T? = null,
    )

    @Serializable
    private data class MoonListRequest(
        val path: String,
        val password: String = "",
        val page: Int = 1,
        @SerialName("per_page") val perPage: Int = FETCH_SIZE,
        val refresh: Boolean = false,
    )

    @Serializable
    private data class MoonGetRequest(
        val path: String,
        val password: String = "",
    )

    @Serializable
    private data class MoonSearchRequest(
        val parent: String = "/",
        val keywords: String,
        val page: Int = 1,
        @SerialName("per_page") val perPage: Int = FETCH_SIZE,
        val password: String = "",
    )

    @Serializable
    private data class MoonListData(
        val content: List<MoonEntry> = emptyList(),
        val total: Int = 0,
    )

    @Serializable
    private data class MoonSearchData(
        val content: List<MoonSearchEntry> = emptyList(),
        val total: Int = 0,
    )

    @Serializable
    private data class MoonGetData(
        @SerialName("raw_url") val rawUrl: String? = null,
    )

    @Serializable
    private data class MoonEntry(
        val name: String = "",
        @SerialName("is_dir") val isDir: Boolean = false,
        val size: Long = 0,
        val modified: String? = null,
        val sign: String? = null,
    )

    @Serializable
    private data class MoonSearchEntry(
        val parent: String = "",
        val name: String = "",
        @SerialName("is_dir") val isDir: Boolean = false,
        val size: Long = 0,
    )

    companion object {
        const val BASE_URL = "https://www.asmrmoon.com/"
        const val VERIFY_URL = "https://asmrmoon.com/"
        private val BASE_URLS = listOf(BASE_URL, VERIFY_URL)
        private const val CDN_URL = "https://mooncdn.asmrmoon.com"
        private const val PAGE_SIZE = 20
        private const val FETCH_SIZE = 100
        private const val MAX_PAGES = 10
        private const val MAX_DEPTH = 3
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
        private val JSON_MEDIA = "application/json;charset=UTF-8".toMediaType()
        private val AUDIO_EXTENSIONS = setOf("wav", "mp3", "m4a", "flac", "ogg", "opus", "aac", "wma", "aiff")
        private val SUBTITLE_EXTENSIONS = setOf("lrc", "srt")
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "avif")
        private val ADMIN_ROOTS = setOf("使用说明", "说明", "README.md", "readme.md")
    }
}
