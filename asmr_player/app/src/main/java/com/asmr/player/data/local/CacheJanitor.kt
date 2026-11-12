package com.asmr.player.data.local

import android.content.Context
import com.asmr.player.data.repo.LibraryRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File

object CacheJanitor {

    private const val STALE_PART_MS = 3L * 24 * 3600 * 1000
    private const val DETAIL_TTL_MS = 7L * 24 * 3600 * 1000
    private const val MAX_DETAIL_FILES = 300
    private const val MAX_CACHE_BYTES = 120L * 1024 * 1024
    private val activeStates = setOf(DownloadState.QUEUED, DownloadState.RUNNING, DownloadState.PAUSED)

    suspend fun cleanup(context: Context, library: LibraryRepository) = withContext(Dispatchers.IO) {
        val cache = context.cacheDir
        val downloads = library.downloads.first()
        // QUEUED/RUNNING/PAUSED 的 .part 仍可用于 Range 续传，任何清理路径都不能删。
        val activeParts = downloads
            .filter { it.state in activeStates }
            .map { "dl_${it.trackHash.replace('/', '_')}.part" }
            .toSet()
        downloads.forEach { entity ->
            if (entity.state !in activeStates) {
                // v2.4.2 起临时文件统一落在 cacheDir，localPath 旁边的 .part 已不再产生。
                File(cache, "dl_${entity.trackHash.replace('/', '_')}.part").delete()
            }
        }
        cache.listFiles()?.forEach { file ->
            val stale = System.currentTimeMillis() - file.lastModified() > STALE_PART_MS
            if (file.isFile && file.name.endsWith(".part") && stale && file.name !in activeParts) {
                file.delete()
            }
        }
        trim(cache, activeParts)
        trimDetails(File(context.filesDir, "work_detail"))
    }

    private fun trimDetails(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        val now = System.currentTimeMillis()
        files.forEach { file ->
            if (now - file.lastModified() > DETAIL_TTL_MS) file.delete()
        }
        val remain = dir.listFiles()?.filter { it.isFile } ?: return
        if (remain.size <= MAX_DETAIL_FILES) return
        remain.sortedBy { it.lastModified() }
            .take(remain.size - MAX_DETAIL_FILES)
            .forEach { it.delete() }
    }

    private fun trim(dir: File, activeParts: Set<String>) {
        val files = dir.walkTopDown()
            .filter { it.isFile && !it.absolutePath.contains("/image_cache/") && !it.absolutePath.contains("/translation/") }
            .toList()
        var total = files.sumOf { it.length() }
        if (total <= MAX_CACHE_BYTES) return
        files.sortedBy { it.lastModified() }.forEach { file ->
            if (total > MAX_CACHE_BYTES) {
                // 活跃下载的续传分片不参与 LRU 淘汰，避免丢掉 Range 进度。
                if (file.name.endsWith(".part") && file.name in activeParts) return@forEach
                val length = file.length()
                if (file.delete()) total -= length
            }
        }
    }
}
