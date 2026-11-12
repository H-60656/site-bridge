package com.nightread.pixiv.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.nightread.pixiv.net.PixivApi
import com.nightread.pixiv.novel.NovelText
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

class OfflineCache(
    private val api: PixivApi,
    private val images: ImageStore,
    private val db: Db,
) {

    suspend fun warm(text: NovelText, cover: String?, novelId: Long) {
        val urls = mutableListOf<String>()
        if (!cover.isNullOrBlank()) urls.add(cover)
        text.images.values.forEach { entry ->
            val url = entry["original"] ?: entry["large"] ?: entry["medium"] ?: entry["thumb"]
            if (!url.isNullOrBlank()) urls.add(url)
        }
        val distinct = urls.distinct()
        val semaphore = Semaphore(3)
        coroutineScope {
            distinct.map { url ->
                async {
                    semaphore.withPermit {
                        if (!images.contains(url)) {
                            val response = runCatching {
                                api.raw(
                                    url,
                                    auth = false,
                                    extraHeaders = mapOf(
                                        "Referer" to "https://app-api.pixiv.net/",
                                        "User-Agent" to com.nightread.pixiv.net.PixivCrypto.IMAGE_USER_AGENT,
                                    ),
                                    timeoutMs = 25000,
                                )
                            }.getOrNull()
                            if (response != null && response.code in 200..299) images.put(url, response.body)
                        }
                    }
                }
            }.awaitAll()
        }
        distinct.forEach { url -> record(url, novelId) }
    }

    fun drop(novelId: Long) {
        val hashes = mutableListOf<String>()
        db.readableDatabase.rawQuery("SELECT url_hash FROM offline_images WHERE novel_id=$novelId", null).use { cursor ->
            while (cursor.moveToNext()) {
                cursor.getString(0)?.let { hashes.add(it) }
            }
        }
        hashes.forEach { images.removeByHash(it) }
        db.writableDatabase.delete("offline_images", "novel_id=?", arrayOf(novelId.toString()))
    }

    private fun record(url: String, novelId: Long) {
        val values = ContentValues().apply {
            // 必须和磁盘上的文件名同键（ImageStore 写的是 hash(canonicalUrl))，
            // 否则 delete() 里的 images.cleanup(remainingRefs()) 会把所有离线插图清掉。
            put("url_hash", ImageStore.keyOf(url))
            put("novel_id", novelId)
        }
        db.writableDatabase.insertWithOnConflict("offline_images", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }
}
