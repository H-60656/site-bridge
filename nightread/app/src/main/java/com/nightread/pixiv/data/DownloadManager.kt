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
        chapters.forEach { (novel, index) ->
            meta.save(novel)
            if (downloads.contains(novel.id)) {
                downloads.add(novel, index, "done")
            } else {
                downloads.add(novel, index, "pending")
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
        val known = downloads.all().map { it.novelId }.toSet()
        val missing = items.filter { it.novelId !in known }
        missing.forEach { downloads.add(it.toNovel(), it.chapterIndex, "pending") }
        if (missing.isNotEmpty()) {
            Logx.i("Download", "书架补下载 ${missing.size} 章")
            start()
        }
        return missing.size
    }

    fun flagMissing(): Int {
        archive.invalidateCoverCache()
        archive.syncDisk()
        var missing = 0
        downloads.all().forEach { entry ->
            if (entry.state == "done" && !readable(entry.novelId)) {
                downloads.setState(entry.novelId, "failed", "缓存文件已被删除，可重新下载")
                missing++
            }
        }
        if (missing > 0) Logx.w("Download", "检测到 $missing 章缓存文件已丢失，已标记为可重试")
        return missing
    }

    fun retryAll(): Int {
        val targets = downloads.all().filter { it.state != "done" || !readable(it.novelId) }
        targets.forEach { downloads.requeue(it.novelId) }
        if (targets.isNotEmpty()) start()
        return targets.size
    }

    fun repair(): Int {
        archive.invalidateCoverCache()
        archive.syncDisk()
        if (archive.dedupeDirs() > 0) archive.syncDisk()
        if (archive.tidy(downloads.all()) > 0) archive.syncDisk()
        var missing = 0
        downloads.all().forEach { entry ->
            if (entry.state == "done" && !readable(entry.novelId)) {
                downloads.requeue(entry.novelId)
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
            // 进程被杀后留下的 running 行没人认领，先把它们放回 pending 再统计。
            downloads.queue()
                .filter { it.state == "running" }
                .forEach { downloads.setState(it.novelId, "pending") }
            if (downloads.queue().none { it.state == "pending" }) return
            val gen = generation
            job = scope.launch { work(gen) }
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

    private suspend fun work(gen: Int) {
        val total = downloads.queue().count { it.state == "pending" } + downloads.queue().count { it.state == "running" }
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
                cancelled.remove(task.novelId)
                continue
            }
            if (result.isSuccess) {
                downloads.setState(task.novelId, "done")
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

    fun delete(novelId: Long) {
        cancelled.add(novelId)
        downloads.all().firstOrNull { it.novelId == novelId }?.let(archive::remove)
        text.remove(novelId)
        meta.remove(novelId)
        downloads.remove(novelId)
        db.writableDatabase.delete("offline_images", "novel_id=?", arrayOf(novelId.toString()))
        images.cleanup(remainingRefs())
    }

    fun forget(novelId: Long) {
        downloads.remove(novelId)
    }

    fun forgetAll(entries: List<DownloadEntry>) {
        entries.forEach { downloads.remove(it.novelId) }
    }

    fun clearRecords() {
        downloads.clear()
    }

    fun deleteSeries(seriesId: Long) {
        if (seriesId <= 0L) return
        downloads.all().filter { it.seriesId == seriesId }.forEach { delete(it.novelId) }
    }

    fun clearAll() {
        archive.removeAll(downloads.all())
        text.clear()
        meta.clear()
        downloads.clear()
        db.writableDatabase.delete("offline_images", null, null)
        images.clear()
    }

    fun mirrorExisting(): Int = archive.mirrorAll(downloads.all()) { id -> text.read(id) }

    private fun remainingRefs(): Set<String> {
        val result = mutableSetOf<String>()
        db.readableDatabase.rawQuery("SELECT DISTINCT url_hash FROM offline_images", null).use { cursor ->
            while (cursor.moveToNext()) result.add(cursor.getString(0) ?: continue)
        }
        return result
    }
}
