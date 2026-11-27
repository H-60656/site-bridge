package com.nightread.pixiv.data

import com.nightread.pixiv.core.Logx
import com.nightread.pixiv.net.Novel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DownloadManager(
    private val repository: NovelRepository,
    private val downloads: DownloadStore,
    private val text: TextCache,
    private val images: ImageStore,
    private val offline: OfflineCache,
    private val meta: NovelMetaStore,
    private val archive: SafArchive,
    private val db: Db,
    private val cacheStatus: CacheStatusStore,
) {

    data class Progress(
        val running: Boolean = false,
        val total: Int = 0,
        val finished: Int = 0,
        val failed: Int = 0,
        val current: String = "",
    ) {
        val ratio: Float get() = if (total > 0) finished.toFloat() / total else 0f
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val state = MutableStateFlow(Progress())
    private var job: Job? = null
    @Volatile private var paused = false
    @Volatile private var generation = 0

    val progress: StateFlow<Progress> = state

    fun enqueue(chapters: List<Pair<Novel, Int>>) {
        cancelled.removeAll(chapters.map { it.first.id }.toSet())
        val existing = downloads.all().associateBy { it.novelId }
        chapters.forEach { (novel, index) ->
            meta.save(novel)
            val record = existing[novel.id]
            when {
                record == null -> downloads.add(
                    novel,
                    index,
                    if (cacheStatus.hasCached(novel.id)) "done" else "pending",
                )
                record.state == "failed" && cacheStatus.hasCached(novel.id) -> downloads.setState(novel.id, "done")
                record.state == "failed" || record.state == "done" && !cacheStatus.hasCached(novel.id) ->
                    downloads.requeue(novel.id)
            }
        }
        start()
    }

    fun retry(novelId: Long) {
        downloads.requeue(novelId)
        start()
    }

    private fun readable(novelId: Long): Boolean =
        if (archive.ready()) archive.hasText(novelId) else text.readable(novelId)

    fun ensureShelfDownloads(items: List<HistoryEntry>): Int {
        val known = downloads.all().map { it.novelId }.toSet() + cacheStatus.allCached().map { it.novelId }
        val missing = items.filter { it.novelId !in known }
        missing.forEach { downloads.add(it.toNovel(), it.chapterIndex, "pending") }
        if (missing.isNotEmpty()) {
            Logx.i("Download", "书架补下载 ${missing.size} 章")
            start()
        }
        return missing.size
    }

    fun cachedChapters(seriesId: Long, novelId: Long): List<CachedChapter> {
        val entries = if (seriesId > 0L) cacheStatus.entriesForSeries(seriesId)
        else cacheStatus.entriesForNovel(novelId)
        return buildCachedChapters(entries)
    }

    fun cachedChapters(): List<CachedChapter> = buildCachedChapters(cacheStatus.allCached())

    fun cachedIds(): Set<Long> = cacheStatus.allCached().map { it.novelId }.toSet()

    fun archiveEntries(): List<DownloadEntry> {
        val recorded = downloads.all()
        val recordedIds = recorded.map { it.novelId }.toSet()
        return recorded + cacheStatus.allCached()
            .filter { it.novelId !in recordedIds }
            .map(::toDownloadEntry)
    }

    private fun buildCachedChapters(entries: List<CacheEntry>): List<CachedChapter> {
        if (entries.isEmpty()) return emptyList()
        val fallback = downloads.all().associateBy { it.novelId }
        return entries.mapNotNull { entry ->
            val record = fallback[entry.novelId]
            val base = record?.toNovel() ?: meta.read(entry.novelId) ?: return@mapNotNull null
            val seriesId = if (entry.seriesId > 0L) entry.seriesId else base.seriesId
            val seriesTitle = base.seriesTitle.ifBlank { record?.seriesTitle ?: "" }
            CachedChapter(base.copy(seriesId = seriesId, seriesTitle = seriesTitle), entry.chapterIndex)
        }.sortedWith(compareBy({ it.novel.seriesId }, { it.chapterIndex }, { it.novel.id }))
    }

    fun markMissing(novelId: Long, verifyReadable: Boolean = true): Boolean {
        if (!cacheStatus.hasCached(novelId)) return false
        if (verifyReadable && readable(novelId)) return false
        cacheStatus.markMissing(novelId, "缓存文件已被删除，可重新下载")
        if (downloads.contains(novelId)) {
            downloads.setState(novelId, "failed", "缓存文件已被删除，可重新下载")
        }
        Logx.w("Download", "缓存文件丢失 novel=$novelId，已标记可重试")
        return true
    }

    fun retryAll(): Int {
        val targets = downloads.all().filter { it.state != "done" || !readable(it.novelId) }
        targets.forEach {
            if (it.state == "done") cacheStatus.markMissing(it.novelId, "缓存文件已被删除，可重新下载")
            downloads.requeue(it.novelId)
        }
        if (targets.isNotEmpty()) start()
        return targets.size
    }

    fun repair(): Int {
        archive.invalidateCoverCache()
        archive.syncDisk()
        if (archive.dedupeDirs() > 0) archive.syncDisk()
        if (archive.enabled() && archive.tidy(archiveEntries()) > 0) archive.syncDisk()
        var missing = 0
        downloads.all().forEach { entry ->
            if (entry.state == "done" && !readable(entry.novelId)) {
                downloads.requeue(entry.novelId)
                cacheStatus.markMissing(entry.novelId, "缓存文件已被删除，可重新下载")
                missing++
            }
        }
        if (missing > 0) start()
        return missing
    }

    fun retryFailed() {
        downloads.queue().filter { it.state == "failed" }.forEach {
            downloads.setState(it.novelId, "pending")
        }
        start()
    }

    fun pause() {
        paused = true
        generation++
        job?.cancel()
        job = null
        downloads.queue().filter { it.state == "running" }.forEach { downloads.setState(it.novelId, "pending") }
        state.value = state.value.copy(running = false, current = "")
    }

    fun resume() {
        paused = false
        start()
    }

    fun start() {
        // start() 从 UI 的 5 处以上调用，check-then-act 没有互斥就会起两条 work() 循环，
        // 同一章被并发抓两次、归档两次（SAF 那侧还会写出重名目录）。
        if (paused) return
        synchronized(lock) {
            if (job?.isActive == true) return
            val queue = downloads.queue()
            queue.filter { it.state == "running" }
                .forEach { downloads.setState(it.novelId, "pending") }
            val total = queue.count { it.state == "pending" || it.state == "running" }
            if (total == 0) return
            val gen = generation
            job = scope.launch { work(gen, total) }
        }
    }

    private val lock = Any()
    private val cancelled = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    private suspend fun fetchImage(url: String): ByteArray? = runCatching {
        // 原来是 runBlocking：在 suspend 的下载路径里阻塞 IO 线程最多 25 秒，
        // 既饿死 Dispatchers.IO 也让取消失效。
        withContext(Dispatchers.IO) {
            com.nightread.pixiv.core.Container.api.raw(
                url,
                auth = false,
                extraHeaders = mapOf(
                    "Referer" to "https://app-api.pixiv.net/",
                    "User-Agent" to com.nightread.pixiv.net.PixivCrypto.IMAGE_USER_AGENT,
                ),
                timeoutMs = 25000,
            )
        }
    }.getOrNull()?.takeIf { it.code in 200..299 }?.body

    private suspend fun work(gen: Int, total: Int) {
        var finished = 0
        var failed = 0
        val retryAt = HashMap<Long, Long>()
        state.value = Progress(running = true, total = total)
        while (true) {
            if (paused || gen != generation) break
            val now = System.currentTimeMillis()
            val due = retryAt.filterValues { it <= now }.keys
            due.forEach(retryAt::remove)
            val task = downloads.nextPending(retryAt.keys)
            if (task == null) {
                val next = retryAt.values.minOrNull() ?: break
                delay((next - now).coerceIn(200L, 1500L))
                continue
            }
            if (task.novelId in cancelled) {
                cancelled.remove(task.novelId)
                continue
            }
            downloads.setState(task.novelId, "running")
            state.value = state.value.copy(current = task.title, running = true)
            val result = runCatching {
                if (archive.ready()) {
                    val content = repository.fetchText(task.novelId)
                    val mirror = archive.archive(task, content) { url -> fetchImage(url) }
                    if (!mirror) throw IllegalStateException("写入下载目录失败，检查目录授权")
                    if (!archive.hasText(task.novelId)) throw IllegalStateException("归档完成但正文索引不可读")
                } else {
                    val content = repository.text(task.novelId)
                    if (content.text.isBlank()) {
                        throw IllegalStateException("正文为空，可能令牌失效或页面结构变化")
                    }
                    offline.warm(content, task.cover, task.novelId)
                    archive.mirror(task, content)
                }
            }
            if (paused || gen != generation || result.exceptionOrNull() is kotlinx.coroutines.CancellationException) {
                downloads.setState(task.novelId, "pending")
                break
            }
            if (task.novelId in cancelled) {
                runCatching { archive.remove(task) }
                text.remove(task.novelId)
                downloads.remove(task.novelId)
                cacheStatus.remove(task.novelId)
                cancelled.remove(task.novelId)
                continue
            }
            if (result.isSuccess) {
                downloads.setState(task.novelId, "done")
                cacheStatus.setCached(task.novelId, task.seriesId, task.chapterIndex)
                finished++
            } else {
                val attempts = downloads.bumpAttempts(task.novelId)
                val message = result.exceptionOrNull()?.message ?: "未知错误"
                if (attempts >= 5) {
                    downloads.setState(task.novelId, "failed", message)
                    failed++
                    Logx.w("Download", "缓存失败 ${task.novelId}：$message")
                } else {
                    downloads.setState(task.novelId, "pending", message)
                    retryAt[task.novelId] = System.currentTimeMillis() + minOf(1500L * attempts, 8000L)
                }
            }
            state.value = state.value.copy(finished = finished, failed = failed)
        }
        if (!paused && gen == generation) {
            state.value = Progress(running = false, total = total, finished = finished, failed = failed)
        }
    }

    fun deleteAll(novelIds: List<Long>) {
        val ids = novelIds.distinct()
        if (ids.isEmpty()) return
        val records = if (ids.size == 1) {
            listOfNotNull(downloads.find(ids[0]))
        } else {
            downloads.all().filter { it.novelId in ids }
        }
        val recordIds = records.map { it.novelId }.toSet()
        val statuses = if (ids.size == 1) {
            if (ids[0] in recordIds) emptyList() else listOfNotNull(cacheStatus.find(ids[0]))
        } else {
            cacheStatus.allCached().filter { it.novelId !in recordIds }
        }
        records.filter { it.state == "running" }
            .forEach { cancelled.add(it.novelId) }
        val entries = records.associateBy { it.novelId } +
            statuses.associate { it.novelId to toDownloadEntry(it) }
        ids.forEach { id ->
            entries[id]?.let(archive::remove)
            text.remove(id)
            meta.remove(id)
        }
        downloads.removeAll(ids)
        db.writableDatabase.delete("offline_images", "novel_id IN (${ids.joinToString(",")})", null)
        cacheStatus.removeAll(ids)
        images.cleanup(remainingRefs())
    }

    fun forget(novelId: Long) {
        downloads.remove(novelId)
    }

    fun forgetAll(entries: List<DownloadEntry>) {
        entries.forEach { downloads.remove(it.novelId) }
    }

    fun clearAll() {
        val previous = job
        generation++
        previous?.cancel()
        job = null
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeoutOrNull(5000L) { previous?.join() }
        }
        cancelled.clear()
        val recorded = downloads.all()
        val recordedIds = recorded.map { it.novelId }.toSet()
        val extra = if (archive.enabled()) {
            cacheStatus.allCached()
                .filter { it.novelId !in recordedIds }
                .map(::toDownloadEntry)
        } else {
            emptyList()
        }
        archive.removeAll(recorded + extra)
        text.clear()
        meta.clear()
        downloads.clear()
        cacheStatus.clear()
        db.writableDatabase.delete("offline_images", null, null)
        images.clear()
        state.value = Progress()
    }

    fun mirrorExisting(): Int {
        if (!archive.enabled()) return 0
        var count = 0
        cacheStatus.allCached().forEach { status ->
            val content = text.read(status.novelId) ?: return@forEach
            if (archive.mirror(toDownloadEntry(status), content)) count++
        }
        return count
    }

    private fun toDownloadEntry(entry: CacheEntry): DownloadEntry {
        val novel = meta.read(entry.novelId)
        return DownloadEntry(
            novelId = entry.novelId,
            seriesId = entry.seriesId,
            seriesTitle = novel?.seriesTitle ?: "",
            title = novel?.title ?: "",
            chapterIndex = entry.chapterIndex,
            cover = novel?.coverUrl ?: "",
            updatedAt = 0L,
            authorId = novel?.authorId ?: 0L,
            authorName = novel?.authorName ?: "",
        )
    }

    private fun remainingRefs(): Set<String> {
        val result = mutableSetOf<String>()
        db.readableDatabase.rawQuery("SELECT DISTINCT url_hash FROM offline_images", null).use { cursor ->
            while (cursor.moveToNext()) result.add(cursor.getString(0) ?: continue)
        }
        return result
    }
}
