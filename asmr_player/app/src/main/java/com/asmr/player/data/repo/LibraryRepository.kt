package com.asmr.player.data.repo

import android.content.Context
import com.asmr.player.data.local.AppDatabase
import com.asmr.player.data.local.DownloadEntity
import com.asmr.player.data.local.DownloadState
import com.asmr.player.data.local.FavoriteEntity
import com.asmr.player.data.local.FavoriteStatus
import com.asmr.player.data.local.HistoryEntity
import com.asmr.player.data.local.MetaTranslationEntity
import com.asmr.player.data.local.WorkCache
import com.asmr.player.data.local.storedLocation
import com.asmr.player.data.translate.MetaTranslationKey
import com.asmr.player.download.DownloadStorage
import com.asmr.player.download.OfflineManifest
import com.asmr.player.domain.AudioOrdering
import com.asmr.player.domain.AudioTrack
import com.asmr.player.domain.ScriptRef
import com.asmr.player.domain.WorkDetail
import com.asmr.player.domain.WorkItem
import com.asmr.player.AsmrApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class LibraryRepository(private val context: Context) {

    private val db = AppDatabase.get(context)
    private val favoritesDao = db.favorites()
    private val historyDao = db.history()
    private val downloadsDao = db.downloads()
    private val metaTranslationsDao = db.metaTranslations()

    val favorites: Flow<List<FavoriteEntity>> = favoritesDao.observeAll()
    val favoriteIds: Flow<Set<Long>> = favoritesDao.observeIds().map { it.toSet() }
    val history: Flow<List<HistoryEntity>> = historyDao.observeAll()
    val downloads: Flow<List<DownloadEntity>> = downloadsDao.observeAll()
    @OptIn(ExperimentalCoroutinesApi::class)
    val metaTranslations: Flow<Map<String, String>> = AsmrApp.instance.settings.settings
        .map { it.autoTranslateJapanese }
        .distinctUntilChanged()
        .flatMapLatest { enabled ->
            if (!enabled) {
                flowOf(emptyMap<String, String>())
            } else {
                metaTranslationsDao.observeAll().map { list ->
                    list.associate { MetaTranslationKey.of(it.kind, it.source) to it.translated }
                }
            }
        }
    val downloadedBytes: Flow<Long> = downloadsDao.observeAll().map {
        it.filter { e -> e.state == DownloadState.DONE }.sumOf { e -> e.totalBytes }
    }

    suspend fun metaTranslationSnapshot(): Map<String, String> {
        if (!AsmrApp.instance.settings.settings.first().autoTranslateJapanese) return emptyMap()
        return metaTranslationsDao.all().associate {
            MetaTranslationKey.of(it.kind, it.source) to it.translated
        }
    }

    suspend fun saveMetaTranslations(entries: List<MetaTranslationEntity>) {
        if (entries.isEmpty()) return
        metaTranslationsDao.upsertAll(entries)
    }

    suspend fun findFavorite(workId: Long): FavoriteEntity? = favoritesDao.find(workId)

    suspend fun setFavorite(item: WorkItem, trackCount: Int, status: Int) {
        val existing = favoritesDao.find(item.id)
        favoritesDao.upsert(
            FavoriteEntity(
                workId = item.id,
                title = item.title,
                circle = item.circleName,
                coverPath = item.coverPath,
                nsfw = item.nsfw,
                durationSec = item.durationSec,
                trackCount = trackCount,
                savedAt = existing?.savedAt ?: System.currentTimeMillis(),
                status = status,
                hall = existing?.hall ?: false,
            ),
        )
        withContext(Dispatchers.IO) {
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
            )
        }
        cacheCoverLater(item.id, item.coverPath)
    }

    suspend fun updateFavoriteStatus(workId: Long, status: Int) =
        favoritesDao.updateStatus(workId, status)

    suspend fun setHall(workId: Long, hall: Boolean) = favoritesDao.updateHall(workId, hall)

    suspend fun removeFavorite(workId: Long) = favoritesDao.delete(workId)

    suspend fun recordHistory(
        track: AudioTrack,
        coverPath: String,
        positionMs: Long,
        durationMs: Long,
    ) {
        val known = historyDao.findWork(track.workId)
        val workTitle = track.workTitle.ifBlank { known?.workTitle.orEmpty() }
            .ifBlank { downloadsDao.find(track.hash)?.workTitle.orEmpty() }
            .ifBlank { favoritesDao.find(track.workId)?.title.orEmpty() }
        val trackTitle = track.title.ifBlank { known?.trackTitle.orEmpty() }
            .ifBlank { downloadsDao.find(track.hash)?.trackTitle.orEmpty() }
            .ifBlank { track.hash.substringAfterLast('/') }
        historyDao.upsert(
            HistoryEntity(
                workId = track.workId,
                trackHash = track.hash,
                workTitle = workTitle,
                trackTitle = trackTitle,
                coverPath = coverPath,
                positionMs = positionMs,
                durationMs = durationMs,
                updatedAt = System.currentTimeMillis(),
                nsfw = track.nsfw,
            ),
        )
        withContext(Dispatchers.IO) {
            val meta = WorkCache.readMeta(context, track.workId)
            if (meta == null || meta.optString("title") != workTitle) {
                WorkCache.saveLibraryMeta(
                    context = context,
                    workId = track.workId,
                    title = workTitle,
                    circle = favoritesDao.find(track.workId)?.circle.orEmpty(),
                    tags = emptyList(),
                    authors = emptyList(),
                    language = "",
                    coverPath = coverPath,
                    nsfw = track.nsfw,
                )
            }
        }
        cacheCoverLater(track.workId, coverPath)
    }

    suspend fun repairHistoryTitles() {
        historyDao.all()
            .filter { it.workTitle.isBlank() || it.trackTitle.isBlank() }
            .forEach { entity ->
                val workTitle = entity.workTitle
                    .ifBlank { downloadsDao.find(entity.trackHash)?.workTitle.orEmpty() }
                    .ifBlank { favoritesDao.find(entity.workId)?.title.orEmpty() }
                val trackTitle = entity.trackTitle
                    .ifBlank { downloadsDao.find(entity.trackHash)?.trackTitle.orEmpty() }
                    .ifBlank { entity.trackHash.substringAfterLast('/') }
                if (workTitle.isNotBlank() || trackTitle.isNotBlank()) {
                    historyDao.upsert(
                        entity.copy(workTitle = workTitle, trackTitle = trackTitle),
                    )
                }
            }
    }

    suspend fun positionOf(trackHash: String, workId: Long): Long {
        historyDao.find(trackHash)?.let { if (it.positionMs > 0L) return it.positionMs }
        return historyDao.findWork(workId)?.positionMs ?: 0L
    }

    suspend fun resumeTrackOf(workId: Long): Pair<String, Long>? =
        historyDao.findWork(workId)
            ?.takeIf { it.trackHash.isNotBlank() && it.positionMs > 1_000L }
            ?.let { it.trackHash to it.positionMs }

    fun sharedScripts(workId: Long): List<ScriptRef> = WorkCache.readScripts(context, workId)

    fun scriptReadable(path: String): Boolean =
        path.isNotBlank() && DownloadStorage.isReadable(context.applicationContext, path)

    suspend fun sharedLocalScript(workId: Long): String? =
        downloadsDao.byWork(workId).firstNotNullOfOrNull { entity ->
            entity.scriptPath.takeIf { scriptReadable(it) }
        }

    fun mergeSharedScripts(workId: Long, scripts: List<ScriptRef>): List<ScriptRef> =
        WorkCache.mergeScripts(context, workId, scripts)

    private fun cacheCoverLater(workId: Long, coverPath: String) {
        if (workId <= 0L || coverPath.isBlank()) return
        if (WorkCache.coverFile(context, workId).length() > 0L) return
        AsmrApp.instance.appScope.launch {
            WorkCache.ensureCover(context.applicationContext, workId, coverPath)
        }
    }

    suspend fun backfillLibraryCovers(limit: Int = 12) {
        val targets = (favoritesDao.observeAll().first().map { it.workId to it.coverPath } +
            historyDao.observeAll().first().map { it.workId to it.coverPath })
            .filter { it.first > 0L && it.second.isNotBlank() }
            .distinctBy { it.first }
        var done = 0
        targets.forEach { (workId, coverPath) ->
            if (done >= limit) return@forEach
            if (WorkCache.coverFile(context, workId).length() > 0L) return@forEach
            WorkCache.ensureCover(context.applicationContext, workId, coverPath)
            done++
            delay(250L)
        }
    }

    suspend fun clearHistory() = historyDao.clear()

    suspend fun removeHistory(workId: Long) = historyDao.delete(workId)

    suspend fun findDownload(trackHash: String): DownloadEntity? = downloadsDao.find(trackHash)

    /** 批量查询，避免构建队列时对每条音轨各发一次查询。 */
    suspend fun downloadsOf(workId: Long): List<DownloadEntity> = downloadsDao.byWork(workId)

    suspend fun rekeyDownload(oldHash: String, newHash: String, title: String, workTitle: String) =
        downloadsDao.rekey(oldHash, newHash, title, workTitle)

    suspend fun deleteDownload(trackHash: String) = downloadsDao.delete(trackHash)

    suspend fun findDownloads(trackHashes: List<String>): Map<String, DownloadEntity> {
        if (trackHashes.isEmpty()) return emptyMap()
        // SQLite 单条语句参数上限 999，分片查询。
        return trackHashes.chunked(500)
            .flatMap { downloadsDao.byHashes(it) }
            .associateBy { it.trackHash }
    }

    suspend fun findDownloadByPath(path: String): DownloadEntity? = downloadsDao.findByPath(path)

    suspend fun pendingDownloads(): List<DownloadEntity> = downloadsDao.byState(DownloadState.QUEUED)

    suspend fun upsertDownload(entity: DownloadEntity) = downloadsDao.upsert(entity)

    suspend fun updateDownloadProgress(trackHash: String, state: Int, bytes: Long) =
        downloadsDao.updateProgress(trackHash, state, bytes)

    suspend fun markDownloadFailed(trackHash: String, message: String) =
        downloadsDao.markFailed(trackHash, DownloadState.FAILED, message.take(180))

    suspend fun setDownloadError(trackHash: String, message: String) =
        downloadsDao.updateError(trackHash, message)

    suspend fun replaceDownloadPath(trackHash: String, path: String) =
        if (path.startsWith("content:")) downloadsDao.updateFileUri(trackHash, path)
        else downloadsDao.updateFilePath(trackHash, path)

    suspend fun replaceScriptPath(trackHash: String, path: String) =
        downloadsDao.updateScriptPath(trackHash, path)

    suspend fun updateDownloadFileName(trackHash: String, name: String) =
        downloadsDao.updateFileName(trackHash, name)

    suspend fun finishDownload(trackHash: String, location: String, name: String, bytes: Long) =
        downloadsDao.finishDownload(trackHash, location, location.startsWith("content:"), name, bytes)

    suspend fun setDownloadState(trackHash: String, state: Int) =
        downloadsDao.updateState(trackHash, state)

    /**
     * 清除失败/已取消的任务记录。
     * 这里刻意不动 state == DONE 的记录：DONE 行就是"已下载"列表的数据源，
     * 只删记录会让磁盘文件失去唯一入口（旧实现正是删 DONE，等于制造不可见的孤儿文件）；
     * 连文件一起删又会让用户在任务面板里误删掉自己的离线内容。
     */
    suspend fun clearFinishedTasks() = downloadsDao.deleteFailedAndCancelled()

    suspend fun deleteWorkDownloads(workId: Long, entities: List<DownloadEntity>) {
        withContext(Dispatchers.IO) {
        entities.forEach {
            DownloadStorage.delete(context.applicationContext, it.localPath)
            DownloadStorage.delete(context.applicationContext, it.localUri)
            DownloadStorage.deleteCompanions(
                context.applicationContext,
                it.localUri.ifBlank { it.localPath },
            )
        }
        entities.filter { it.scriptPath.isNotBlank() }
            .forEach { DownloadStorage.delete(context.applicationContext, it.scriptPath) }
        entities.firstOrNull()?.let { first ->
            DownloadStorage.purgeWork(
                context.applicationContext,
                workId,
                entities.map { it.trackHash },
                first.localUri.ifBlank { first.localPath },
            )
        }
        downloadsDao.deleteWork(workId)
        OfflineManifest.delete(context.applicationContext, workId)
        val stillReferenced = favoritesDao.find(workId) != null || historyDao.findWork(workId) != null
        if (!stillReferenced && downloadsDao.byWork(workId).none { it.state == DownloadState.DONE }) {
            WorkCache.coverFile(context.applicationContext, workId).delete()
            File(context.filesDir, "work_meta/$workId.json").delete()
        }
        }
    }
    suspend fun deleteDownload(entity: DownloadEntity) {
        withContext(Dispatchers.IO) {
        // 与 deleteWorkDownloads 保持一致：先删文件再删记录。
        // 反过来做一旦中途失败就会留下永久孤儿文件（且没有任何 UI 能再看到它）。
        DownloadStorage.delete(context.applicationContext, entity.localPath)
        DownloadStorage.delete(context.applicationContext, entity.localUri)
        DownloadStorage.delete(context.applicationContext, entity.scriptPath)
        DownloadStorage.deleteCompanions(
            context.applicationContext,
            entity.localUri.ifBlank { entity.localPath },
        )
        DownloadStorage.purgeTrack(
            context.applicationContext,
            entity.workId,
            entity.trackHash,
            entity.localUri.ifBlank { entity.localPath },
        )
        downloadsDao.delete(entity.trackHash)
        }
    }
    suspend fun offlineDetail(workId: Long): WorkDetail? {
        val entries = downloadsDao.byWork(workId).filter { it.state == DownloadState.DONE }
        if (entries.isEmpty()) return null
        val sharedLocal = entries.firstNotNullOfOrNull { entity ->
            entity.scriptPath.takeIf { scriptReadable(it) }
        }
        val meta = WorkCache.readMeta(context.applicationContext, workId)
        val title = meta?.optString("title").orEmpty().ifBlank { entries.first().workTitle }
        val circle = meta?.optString("circle").orEmpty()
        val language = meta?.optString("language").orEmpty()
        val coverPath = meta?.optString("coverPath").orEmpty().ifBlank { entries.first().coverPath }
        val tags = meta?.optJSONArray("tags")?.let { array ->
            List(array.length()) { array.optString(it) }
        }.orEmpty()
        val authors = meta?.optJSONArray("authorNames")?.let { array ->
            List(array.length()) { array.optString(it) }
        }.orEmpty()
        val nsfw = entries.first().nsfw
        val tracks = entries.map { entry ->
            val folders = entry.folders.split(" / ").filter { it.isNotBlank() }
            val script = (entry.scriptPath.takeIf { scriptReadable(it) } ?: sharedLocal)?.let { path ->
                val url = if (path.startsWith("content:")) path else "file://$path"
                ScriptRef(url, entry.trackTitle, folders)
            }
            AudioTrack(
                hash = entry.trackHash,
                workId = entry.workId,
                workTitle = entry.workTitle.ifBlank { title },
                title = entry.trackTitle,
                streamUrl = entry.sourceUrl,
                downloadUrl = entry.sourceUrl,
                durationSec = 0.0,
                size = entry.totalBytes,
                folders = folders,
                localPath = entry.storedLocation(),
                nsfw = entry.nsfw,
                scripts = listOfNotNull(script),
            ).let { it.copy(versionGroup = AudioOrdering.tag(it)) }
        }
        return WorkDetail(
            work = WorkItem(
                id = workId,
                title = title,
                circleName = circle,
                nsfw = nsfw,
                releaseDate = null,
                durationSec = 0.0,
                dlCount = 0,
                rate = 0.0,
                tags = tags,
                coverPath = coverPath,
                thumbPath = coverPath,
                languageLabel = language.ifBlank { null },
            ),
            tracks = tracks,
            authorNames = authors,
            price = 0,
            rateCount = 0,
        )
    }
}
