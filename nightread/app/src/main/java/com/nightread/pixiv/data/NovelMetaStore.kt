package com.nightread.pixiv.data

import android.content.Context
import android.util.LruCache
import com.nightread.pixiv.net.Novel
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class NovelMetaStore(context: Context) {

    private val root = File(context.filesDir, "novelmeta").apply { mkdirs() }
    private val memo = LruCache<Long, Novel>(256)

    fun save(novel: Novel) {
        if (novel.id <= 0L) return
        if (memo.get(novel.id) == novel && fileFor(novel.id).exists()) return
        val json = JSONObject().apply {
            put("id", novel.id)
            put("title", novel.title)
            put("authorId", novel.authorId)
            put("authorName", novel.authorName)
            put("caption", novel.caption)
            put("cover", novel.coverUrl)
            put("tags", JSONArray(novel.tags))
            put("seriesId", novel.seriesId)
            put("seriesTitle", novel.seriesTitle)
            put("textLength", novel.textLength)
            put("bookmarkCount", novel.bookmarkCount)
            put("xRestrict", novel.xRestrict)
            put("language", novel.language)
            put("savedAt", System.currentTimeMillis())
        }
        memo.put(novel.id, novel)
        runCatching { fileFor(novel.id).writeText(json.toString()) }
    }

    fun raw(novelId: Long): String? =
        runCatching { fileFor(novelId).takeIf { it.exists() }?.readText() }.getOrNull()

    fun read(novelId: Long): Novel? {
        memo.get(novelId)?.let { return it }
        val file = fileFor(novelId)
        if (!file.exists()) return null
        return runCatching {
            val json = JSONObject(file.readText())
            val tagsJson = json.optJSONArray("tags")
            val tags = buildList {
                if (tagsJson != null) {
                    for (i in 0 until tagsJson.length()) tagsJson.optString(i)?.let { if (it.isNotEmpty()) add(it) }
                }
            }
            Novel(
                id = json.optLong("id", novelId),
                title = json.optString("title"),
                authorId = json.optLong("authorId"),
                authorName = json.optString("authorName"),
                authorAvatar = "",
                caption = json.optString("caption"),
                coverUrl = json.optString("cover"),
                tags = tags,
                createDate = "",
                pageCount = 0,
                textLength = json.optInt("textLength"),
                bookmarkCount = json.optInt("bookmarkCount"),
                isBookmarked = false,
                seriesId = json.optLong("seriesId"),
                seriesTitle = json.optString("seriesTitle"),
                xRestrict = json.optInt("xRestrict"),
                language = json.optString("language"),
                publishedAt = "",
            )
        }.getOrNull()?.also { memo.put(novelId, it) }
    }

    fun remove(novelId: Long) {
        memo.remove(novelId)
        fileFor(novelId).delete()
    }

    fun clear() {
        memo.evictAll()
        root.listFiles()?.forEach { it.delete() }
    }

    private fun fileFor(novelId: Long): File = File(root, "$novelId.json")
}
