package com.asmr.player.data.backup

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.room.withTransaction
import com.asmr.player.AsmrApp
import com.asmr.player.data.local.AppDatabase
import com.asmr.player.data.local.BookmarkCodec
import com.asmr.player.player.PlayerSession
import com.asmr.player.player.SavedQueueItem
import com.asmr.player.player.SavedSession
import com.asmr.player.data.local.FavoriteEntity
import com.asmr.player.data.local.HistoryEntity
import com.asmr.player.data.local.DownloadEntity
import com.asmr.player.data.local.DownloadState
import com.asmr.player.data.local.WorkCache
import com.asmr.player.data.local.storedLocation
import com.asmr.player.download.DownloadStorage
import com.asmr.player.download.TrackNames
import com.asmr.player.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import kotlinx.coroutines.CancellationException

object BackupManager {

    private const val SCHEMA = 3
    private const val MAX_BACKUP_BYTES = 32L * 1024 * 1024
    private const val MAX_COVER_BYTES = 5L * 1024 * 1024
    private const val MAX_SINGLE_COVER_BYTES = 256L * 1024

    private fun InputStream.readLimited(maxBytes: Long): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = read(buffer)
            if (read <= 0) break
            total += read
            require(total <= maxBytes) { "备份文件超过 ${maxBytes / 1024 / 1024}MB 上限" }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private inline fun <T> resultOf(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        Result.failure(error)
    }

    suspend fun export(context: Context, uri: Uri): Result<String> = withContext(Dispatchers.IO) {
        resultOf {
        val db = AppDatabase.get(context)
        val favorites = db.favorites().observeAllSnapshot()
        val history = db.history().observeAllSnapshot()
        val works = exportWorks(context)
        val downloadRecords = db.downloads().observeAllSnapshot()
        val covers = exportCovers(context)
        val scripts = exportScripts(context)
        val bookmarks = AsmrApp.instance.bookmarks.exportAll()
        var bookmarkTotal = 0
        bookmarks.keys().forEach { mediaId ->
            bookmarkTotal += BookmarkCodec.decode(bookmarks.optString(mediaId)).size
        }
        val json = JSONObject().apply {
            put("schema", SCHEMA)
            put("exportedAt", System.currentTimeMillis())
            put("app", "com.asmr.player")
            put("works", works)
            put("covers", covers)
            put("downloads", JSONArray().apply { downloadRecords.forEach { put(it.toJson()) } })
            put("scripts", scripts)
            put("favorites", JSONArray().apply { favorites.forEach { put(it.toJson()) } })
            put("history", JSONArray().apply { history.forEach { put(it.toJson()) } })
            put("settings", AsmrApp.instance.settings.exportMap())
            put("bookmarks", bookmarks)
            PlayerSession.load(context)?.let { session ->
                val first = session.items.firstOrNull()
                put("session", JSONObject().apply {
                    put("index", session.index)
                    put("positionMs", session.positionMs)
                    put("updatedAt", session.updatedAt)
                    put("workId", first?.workId ?: 0L)
                    put("coverPath", first?.coverPath.orEmpty())
                    put("nsfw", first?.nsfw ?: false)
                    put("hashes", JSONArray().apply {
                        session.items.forEach { put(it.hash) }
                    })
                    put("items", JSONArray().apply {
                        session.items.forEach { item ->
                            put(JSONObject().apply {
                                put("workId", item.workId)
                                put("hash", item.hash)
                                put("title", item.title)
                                put("artist", item.artist)
                                put("coverPath", item.coverPath)
                                put("nsfw", item.nsfw)
                                put("folders", item.folders)
                            })
                        }
                    })
                })
            }
        }
        val stream = context.contentResolver.openOutputStream(uri)
            ?: throw FileNotFoundException("无法写入备份文件")
        stream.use { it.write(json.toString(2).toByteArray()) }
        AppLog.i("BACKUP", "导出 ${favorites.size}/${history.size} work=${works.length()} cover=${covers.length()}")
        "已导出：收藏 ${favorites.size} 条（殿堂 ${favorites.count { it.hall }}）、播放记忆 ${history.size} 条、作品信息 ${works.length()} 份、封面 ${covers.length()} 张、下载记录 ${downloadRecords.size} 条、书签 $bookmarkTotal 条（${bookmarks.length()} 个音轨）、设置与续播点（不含音频文件与离线清单）"
        }
    }

    suspend fun importMerge(context: Context, uri: Uri): Result<String> = withContext(Dispatchers.IO) {
        resultOf {
        val text = context.contentResolver.openInputStream(uri)?.use { stream ->
            stream.readLimited(MAX_BACKUP_BYTES).toString(Charsets.UTF_8)
        } ?: throw FileNotFoundException("无法读取备份文件")
        val json = JSONObject(text)
        val schema = json.optInt("schema")
        require(schema in 1..SCHEMA) { "备份文件版本不兼容" }
        // URI 流读取、JSON 解析、schema 校验全部在事务外完成：事务内只做写入，
        // 既不把事务挂在流 I/O 上，也让畸形数据在落库前就抛出，避免半写入状态。
        val favoriteEntities = (json.optJSONArray("favorites") ?: JSONArray()).let { array ->
            List(array.length()) { array.getJSONObject(it).toFavorite() }
        }
        val historyEntities = (json.optJSONArray("history") ?: JSONArray()).let { array ->
            List(array.length()) { array.getJSONObject(it).toHistory() }
        }
        val settings = json.optJSONObject("settings")
        val savedSession = json.optJSONObject("session")?.let { obj ->
            val items = obj.optJSONArray("items")?.let { array ->
                List(array.length()) { position ->
                    array.optJSONObject(position)?.let { item ->
                        SavedQueueItem(
                            workId = item.optLong("workId"),
                            hash = item.optString("hash"),
                            title = item.optString("title"),
                            artist = item.optString("artist"),
                            coverPath = item.optString("coverPath"),
                            nsfw = item.optBoolean("nsfw"),
                            folders = item.optString("folders"),
                        )
                    }
                }.filterNotNull()
            }.orEmpty()
            val restored = items.ifEmpty {
                val workId = obj.optLong("workId")
                val coverPath = obj.optString("coverPath")
                val nsfw = obj.optBoolean("nsfw")
                obj.optJSONArray("hashes")?.let { array ->
                    List(array.length()) { position ->
                        SavedQueueItem(
                            workId = workId,
                            hash = array.optString(position),
                            title = "",
                            artist = "",
                            coverPath = coverPath,
                            nsfw = nsfw,
                            folders = "",
                        )
                    }
                }.orEmpty()
            }
            if (restored.isEmpty()) null else SavedSession(
                items = restored,
                index = obj.optInt("index"),
                positionMs = obj.optLong("positionMs"),
                updatedAt = obj.optLong("updatedAt").takeIf { it > 0 }
                    ?: System.currentTimeMillis(),
            )
        }
        val backupHasHall = json.optInt("schema", 1) >= 3
        importWorks(context, json.optJSONArray("works"))
        importCovers(context, json.optJSONArray("covers"))
        importScripts(context, json.optJSONArray("scripts"))
        importDownloadRecords(context, json.optJSONArray("downloads"))
        val db = AppDatabase.get(context)
        var favoriteAdded = 0
        var favoriteMerged = 0
        var historyAdded = 0
        db.withTransaction {
            favoriteEntities.forEach { entity ->
                val existing = db.favorites().find(entity.workId)
                val merged = if (existing == null || backupHasHall) {
                    entity
                } else {
                    entity.copy(status = existing.status, hall = existing.hall)
                }
                db.favorites().upsert(merged)
                if (existing == null) favoriteAdded++ else favoriteMerged++
            }
            historyEntities.forEach { entity ->
                val existing = db.history().find(entity.trackHash)
                if (existing == null || entity.updatedAt > existing.updatedAt) {
                    db.history().upsert(entity)
                    historyAdded++
                }
            }
            settings?.let { AsmrApp.instance.settings.importMap(it) }
            savedSession?.let { PlayerSession.save(context, it) }
        }
        val bookmarkCount = AsmrApp.instance.bookmarks.importAll(json.optJSONObject("bookmarks"))
        AppLog.i("BACKUP", "导入收藏 新增=$favoriteAdded 合并=$favoriteMerged 播放记忆=$historyAdded 书签=$bookmarkCount")
        "已导入：收藏新增 $favoriteAdded 条、合并 $favoriteMerged 条、播放记忆 $historyAdded 条、书签 $bookmarkCount 条、作品信息与封面、设置与续播点；下载记录已恢复为暂停状态，需重新下载；音频文件不参与备份"
        }
    }

    private suspend fun com.asmr.player.data.local.FavoriteDao.observeAllSnapshot(): List<FavoriteEntity> =
        observeAll().first()

    private suspend fun com.asmr.player.data.local.HistoryDao.observeAllSnapshot(): List<HistoryEntity> =
        observeAll().first()

    private suspend fun com.asmr.player.data.local.DownloadDao.observeAllSnapshot(): List<DownloadEntity> =
        observeAll().first()

    private fun exportWorks(context: Context): JSONArray {
        val files = File(context.filesDir, "work_meta")
            .listFiles()
            ?.filter { it.isFile && it.name.endsWith(".json") }
            .orEmpty()
        return JSONArray().apply {
            files.forEach { file ->
                runCatching {
                    put(JSONObject().apply {
                        put("workId", file.nameWithoutExtension.toLongOrNull() ?: 0L)
                        put("json", file.readText())
                    })
                }
            }
        }
    }

    private fun exportCovers(context: Context): JSONArray {
        val files = File(context.filesDir, "work_cover")
            .listFiles()
            ?.filter { it.isFile && it.length() in 1..MAX_SINGLE_COVER_BYTES }
            .orEmpty()
            .sortedBy { it.lastModified() }
        var budget = MAX_COVER_BYTES
        return JSONArray().apply {
            files.forEach { file ->
                val size = file.length()
                if (size > budget) return@forEach
                runCatching {
                    put(JSONObject().apply {
                        put("workId", file.nameWithoutExtension.toLongOrNull() ?: 0L)
                        put("data", Base64.encodeToString(file.readBytes(), Base64.NO_WRAP))
                    })
                    budget -= size
                }
            }
        }
    }

    private fun importWorks(context: Context, array: JSONArray?) {
        if (array == null) return
        for (index in 0 until array.length()) {
            runCatching {
                val item = array.optJSONObject(index) ?: return@runCatching
                val workId = item.optLong("workId")
                val raw = item.optString("json")
                if (workId <= 0L || raw.isBlank()) return@runCatching
                WorkCache.saveMeta(context, workId, JSONObject(raw))
            }.onFailure { AppLog.w("BACKUP", "写入作品信息失败：${it.message}") }
        }
    }

    private fun exportScripts(context: Context): JSONArray {
        val files = File(context.filesDir, "work_scripts")
            .listFiles()
            ?.filter { it.isFile && it.length() > 0L }
            .orEmpty()
        return JSONArray().apply {
            files.forEach { file ->
                runCatching {
                    put(JSONObject().apply {
                        put("workId", file.nameWithoutExtension.toLongOrNull() ?: 0L)
                        put("lines", file.readText())
                    })
                }
            }
        }
    }

    private fun importScripts(context: Context, array: JSONArray?) {
        if (array == null) return
        for (index in 0 until array.length()) {
            runCatching {
                val item = array.optJSONObject(index) ?: return@runCatching
                val workId = item.optLong("workId")
                val lines = item.optString("lines")
                if (workId <= 0L || lines.isBlank()) return@runCatching
                val dir = File(context.filesDir, "work_scripts").apply { mkdirs() }
                val target = File(dir, "$workId.txt")
                if (target.exists() && target.readText().length >= lines.length) return@runCatching
                target.writeText(lines)
            }.onFailure { AppLog.w("BACKUP", "写入字幕引用失败：${it.message}") }
        }
    }

    private suspend fun importDownloadRecords(context: Context, array: JSONArray?) {
        if (array == null) return
        val db = AppDatabase.get(context)
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            runCatching {
                val hash = item.optString("trackHash")
                val workId = item.optLong("workId")
                if (hash.isBlank() || workId <= 0L) return@runCatching
                if (db.downloads().find(hash) != null) return@runCatching
                val title = item.optString("trackTitle")
                val local = db.downloads().byWork(workId).any { row ->
                    row.state == DownloadState.DONE &&
                        DownloadStorage.isReadable(context, row.storedLocation()) &&
                        TrackNames.normalize(row.trackTitle.ifBlank { row.fileName }) == TrackNames.normalize(title)
                }
                if (local) return@runCatching
                db.downloads().upsert(
                    DownloadEntity(
                        trackHash = hash,
                        workId = workId,
                        workTitle = item.optString("workTitle"),
                        trackTitle = item.optString("trackTitle"),
                        coverPath = item.optString("coverPath"),
                        sourceUrl = item.optString("sourceUrl"),
                        fileName = "",
                        localPath = "",
                        localUri = "",
                        folders = item.optString("folders"),
                        scripts = item.optString("scripts"),
                        scriptPath = "",
                        totalBytes = item.optLong("totalBytes"),
                        downloadedBytes = 0L,
                        state = DownloadState.PAUSED,
                        createdAt = System.currentTimeMillis(),
                        nsfw = item.optBoolean("nsfw"),
                        errorMessage = "来自备份：需重新下载",
                    ),
                )
            }.onFailure { AppLog.w("BACKUP", "导入下载记录失败：${it.message}") }
        }
    }

    private fun importCovers(context: Context, array: JSONArray?) {
        if (array == null) return
        for (index in 0 until array.length()) {
            runCatching {
                val item = array.optJSONObject(index) ?: return@runCatching
                val workId = item.optLong("workId")
                val data = item.optString("data")
                if (workId <= 0L || data.isBlank()) return@runCatching
                if (WorkCache.coverFile(context, workId).length() > 0L) return@runCatching
                WorkCache.saveCover(context, workId, Base64.decode(data, Base64.DEFAULT))
            }.onFailure { AppLog.w("BACKUP", "写入封面失败：${it.message}") }
        }
    }

}

private fun FavoriteEntity.toJson(): JSONObject = JSONObject().apply {
    put("workId", workId)
    put("title", title)
    put("circle", circle)
    put("coverPath", coverPath)
    put("nsfw", nsfw)
    put("durationSec", durationSec)
    put("trackCount", trackCount)
    put("savedAt", savedAt)
    put("status", status)
    put("hall", hall)
}

private fun JSONObject.toFavorite(): FavoriteEntity = FavoriteEntity(
    workId = optLong("workId"),
    title = optString("title"),
    circle = optString("circle"),
    coverPath = optString("coverPath"),
    nsfw = optBoolean("nsfw"),
    durationSec = optDouble("durationSec"),
    trackCount = optInt("trackCount"),
    savedAt = optLong("savedAt"),
    status = optInt("status"),
    hall = optBoolean("hall"),
)

private fun DownloadEntity.toJson(): JSONObject = JSONObject().apply {
    put("trackHash", trackHash)
    put("workId", workId)
    put("workTitle", workTitle)
    put("trackTitle", trackTitle)
    put("coverPath", coverPath)
    put("sourceUrl", sourceUrl)
    put("folders", folders)
    put("scripts", scripts)
    put("totalBytes", totalBytes)
    put("nsfw", nsfw)
}

private fun HistoryEntity.toJson(): JSONObject = JSONObject().apply {
    put("workId", workId)
    put("trackHash", trackHash)
    put("workTitle", workTitle)
    put("trackTitle", trackTitle)
    put("coverPath", coverPath)
    put("positionMs", positionMs)
    put("durationMs", durationMs)
    put("updatedAt", updatedAt)
    put("nsfw", nsfw)
}

private fun JSONObject.toHistory(): HistoryEntity = HistoryEntity(
    workId = optLong("workId"),
    trackHash = optString("trackHash"),
    workTitle = optString("workTitle"),
    trackTitle = optString("trackTitle"),
    coverPath = optString("coverPath"),
    positionMs = optLong("positionMs"),
    durationMs = optLong("durationMs"),
    updatedAt = optLong("updatedAt"),
    nsfw = optBoolean("nsfw"),
)
