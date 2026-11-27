package com.nightread.pixiv.core

import android.content.Context
import java.io.File
import com.nightread.pixiv.data.NovelListStore
import com.nightread.pixiv.data.BackupManager
import com.nightread.pixiv.data.CacheStatusStore
import com.nightread.pixiv.data.Db
import com.nightread.pixiv.data.DownloadManager
import com.nightread.pixiv.data.DownloadStore
import com.nightread.pixiv.data.HistoryStore
import com.nightread.pixiv.data.ImageStore
import com.nightread.pixiv.data.NovelMetaStore
import com.nightread.pixiv.data.NovelRepository
import com.nightread.pixiv.data.OfflineCache
import com.nightread.pixiv.data.SafArchive
import com.nightread.pixiv.data.SafIndexStore
import com.nightread.pixiv.data.TempCache
import com.nightread.pixiv.data.TextCache
import com.nightread.pixiv.export.EpubExporter
import com.nightread.pixiv.net.Doh
import com.nightread.pixiv.net.EchNative
import com.nightread.pixiv.net.Pools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import com.nightread.pixiv.net.EchTransport
import com.nightread.pixiv.net.EndpointHealth
import com.nightread.pixiv.net.HttpCache
import com.nightread.pixiv.net.OAuth
import com.nightread.pixiv.net.OkTransport
import com.nightread.pixiv.net.PixivApi
import com.nightread.pixiv.net.Router
import com.nightread.pixiv.net.Transport
import java.net.URLEncoder

object Container {

    lateinit var settings: AppSettings
        private set

    lateinit var history: HistoryStore
        private set

    lateinit var bookmarks: NovelListStore
        private set

    lateinit var shelf: NovelListStore
        private set

    lateinit var downloads: DownloadStore
        private set

    lateinit var cacheStatus: CacheStatusStore
        private set

    lateinit var cache: TextCache
        private set

    lateinit var tempCache: TempCache
        private set

    lateinit var meta: NovelMetaStore
        private set

    /** 全应用共用的后台作用域：`SupervisorJob` 保证一路失败不影响其它，永不取消。 */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var authorWorks: com.nightread.pixiv.data.AuthorWorksStore
        private set

    lateinit var authorAudit: com.nightread.pixiv.data.AuthorAudit
        private set

    lateinit var repository: NovelRepository
        private set

    lateinit var oauth: OAuth
        private set

    lateinit var api: PixivApi
        private set

    lateinit var transport: Transport
        private set

    lateinit var doh: Doh
        private set

    lateinit var health: EndpointHealth
        private set

    lateinit var directTransport: Transport
        private set

    lateinit var interfaceTransport: Transport
        private set

    lateinit var exporter: EpubExporter
        private set

    lateinit var httpCache: HttpCache
        private set

    lateinit var images: ImageStore
        private set

    lateinit var offline: OfflineCache
        private set

    lateinit var backup: BackupManager
        private set

    lateinit var safArchive: SafArchive
        private set

    lateinit var download: DownloadManager
        private set

    lateinit var appContext: Context
        private set

    private var bridgeRunning = false

    fun init(context: Context) {
        if (::settings.isInitialized) return
        appContext = context.applicationContext
        settings = AppSettings(context)
        EchNative.ensureLoaded(context)
        val db = Db(context)
        val safIndex = SafIndexStore(db)
        history = HistoryStore(db)
        bookmarks = NovelListStore(db, "bookmarks")
        shelf = NovelListStore(db, "shelf")
        downloads = DownloadStore(db)
        cacheStatus = CacheStatusStore(db)
        authorWorks = com.nightread.pixiv.data.AuthorWorksStore(db)
        cache = TextCache(context)
        tempCache = TempCache(context)
        meta = NovelMetaStore(context)
        doh = Doh(settings)
        Pools.imageOverride = settings.imageIp
        health = EndpointHealth(settings)
        directTransport = OkTransport(settings)
        interfaceTransport = EchTransport(settings, doh, health)
        httpCache = HttpCache(java.io.File(context.cacheDir, "api"))
        images = ImageStore(context)
        transport = Router(settings, directTransport, interfaceTransport)
        oauth = OAuth(settings, transport)
        api = PixivApi(transport, oauth, httpCache) { settings.userId }
        repository = NovelRepository(api, cache, authorWorks)
        authorAudit = com.nightread.pixiv.data.AuthorAudit(repository, shelf, bookmarks, history, downloads, meta)
        offline = OfflineCache(api, images, db)
        safArchive = SafArchive(context, settings, images, meta, safIndex)
        download = DownloadManager(repository, downloads, cache, images, offline, meta, safArchive, db, cacheStatus)
        appScope.launch { runCatching { repository.flushPendingBookmarkDeletes() } }
        appScope.launch {
            safArchive.loadIndex()
            val moved = safArchive.migrateLegacy(downloads.all())
            if (moved > 0) Logx.i("SafArchive", "旧版平铺目录已迁移 $moved 本")
            safArchive.syncDisk()
            if (safArchive.dedupeDirs() > 0) safArchive.syncDisk()
            if (safArchive.enabled() && safArchive.tidy(download.archiveEntries()) > 0) safArchive.syncDisk()
            download.ensureShelfDownloads(shelf.all())
        }
        exporter = EpubExporter(context, repository)
        backup = BackupManager(context, settings, shelf, bookmarks, history)
        refreshImageIp()
    }

    private fun refreshImageIp() {
        // 复用 appScope：原来每次调用都新建 CoroutineScope，永不取消也没有异常出口。
        appScope.launch {
            // force = true 才会真的走 DoH：静态池命中时 resolve 会直接返回池里第一条，
            // 那样这个"刷新"永远只是把旧值写回去。
            val resolved = runCatching { doh.resolve(Pools.IMAGE_HOST, force = true) }.getOrNull().orEmpty()
            val picked = resolved.firstOrNull { ip ->
                ip.matches(Regex("""210\.140\.139\.\d{1,3}""")) || ip == "104.18.10.118" || ip == "104.18.11.118"
            } ?: return@launch
            if (picked != settings.imageIp) {
                settings.imageIp = picked
                Pools.imageOverride = picked
                Logx.i("Doh", "图片域名刷新为 $picked（DoH 返回 ${resolved.size} 条）")
            }
        }
    }

    fun setBridgeRunning(running: Boolean) {
        bridgeRunning = running
    }

    val bridgeBase: String get() = "http://127.0.0.1:${settings.bridgePort}"

    fun imageFile(raw: String, width: Int = 0): File? {
        val source = imageSource(raw, width)
        if (source.isEmpty()) return null
        return images.path(source) ?: images.path(raw)
    }

    fun imageModel(raw: String, width: Int = 0, novelId: Long = 0L): Any {
        if (novelId > 0L && safArchive.ready()) {
            safArchive.imageUri(novelId, raw)?.let { return it }
        }
        imageFile(raw, width)?.let { return it }
        val source = imageSource(raw, width)
        if (source.isEmpty()) return ""
        if (!bridgeRunning) return source
        return imageUrl(raw, width)
    }

    fun rescanArchive() {
        appScope.launch {
            safArchive.invalidateCoverCache()
            safArchive.syncDisk()
            if (safArchive.dedupeDirs() > 0) safArchive.syncDisk()
        }
    }

    suspend fun addToShelf(chapters: List<com.nightread.pixiv.net.Novel>): Int =
        downloadToShelf(chapters.mapIndexed { index, novel -> novel to index })

    suspend fun downloadToShelf(chapters: List<Pair<com.nightread.pixiv.net.Novel, Int>>): Int {
        chapters.forEach { (novel, index) -> shelf.add(novel, index) }
        if (chapters.isNotEmpty()) download.enqueue(chapters)
        return chapters.size
    }

    suspend fun downloadAuthorMissing(authorId: Long): Int {
        if (authorId <= 0L) return 0
        val works = repository.authorWorks(authorId, 200, refresh = true)
        val known = cacheStatus.allCached().map { it.novelId }.toSet()
        val queue = mutableListOf<Pair<com.nightread.pixiv.net.Novel, Int>>()
        works.forEach { work ->
            val chapters = if (work.seriesId > 0L) {
                runCatching { repository.chaptersFor(work) }.getOrElse { listOf(work) }
            } else {
                listOf(work)
            }
            chapters.forEachIndexed { index, chapter ->
                if (chapter.id !in known && queue.none { it.first.id == chapter.id }) queue.add(chapter to index)
            }
        }
        if (queue.isEmpty()) return 0
        downloadToShelf(queue)
        return queue.size
    }

    fun readable(novelId: Long): Boolean =
        cache.readable(novelId) || (safArchive.ready() && safArchive.hasText(novelId))

    fun readableIds(): Set<Long> =
        cache.ids().toSet() + if (safArchive.ready()) safArchive.textIds() else emptySet()

    fun coverModel(raw: String, width: Int = 0, novelId: Long = 0L): Any {
        if (novelId > 0L && safArchive.ready()) {
            safArchive.coverUri(novelId)?.let { return it }
        }
        return imageModel(raw, width)
    }

    fun imageUrl(raw: String, width: Int = 0): String {
        val source = imageSource(raw, width)
        if (source.isEmpty()) return ""
        if (!bridgeRunning) return source
        val encoded = URLEncoder.encode(source, "UTF-8")
        return "$bridgeBase/api/image?url=$encoded"
    }

    fun imageSource(raw: String, width: Int = 0): String {
        if (raw.isBlank()) return ""
        return when (settings.imageQuality) {
            2 -> originalUrl(raw)
            1 -> sizedUrl(raw, width, 90)
            else -> sizedUrl(raw, width, 70)
        }
    }

    private fun sizedUrl(raw: String, width: Int, quality: Int): String {
        if (width <= 0 || !raw.contains("img-master")) return raw
        // API 返回的 image_urls 本身已带尺寸段（i.pximg.net/c/540x540_70/img-master/...），
        // 沿用原前缀会拼成 /c/480x480_70/c/540x540_70/img-master/... 而 404，先剥掉。
        val base = stripPixivPrefix(raw)
        return "https://i.pximg.net/c/${width}x${width}_$quality/$base"
    }

    private fun originalUrl(raw: String): String {
        if (raw.isBlank() || !raw.contains("img-master")) return raw
        return "https://i.pximg.net/" + stripPixivPrefix(raw)
    }

    /** 去掉 `https://i.pximg.net/` 与尺寸段 `c/WxH_q/`，留下 `img-master/...` 起的那一段。 */
    private fun stripPixivPrefix(raw: String): String {
        var rest = raw.removePrefix("https://i.pximg.net/")
        if (!rest.startsWith("c/")) return rest
        val slash = rest.indexOf('/', startIndex = 2)
        if (slash <= 1) return rest
        val afterSegment = rest.substring(slash + 1)
        // 只有紧跟 img-master 的才是尺寸段；别把真实路径里的 c/ 目录吃掉。
        return if (afterSegment.startsWith("img-master")) afterSegment else rest
    }

    fun isBridgeRunning(): Boolean = bridgeRunning
}
