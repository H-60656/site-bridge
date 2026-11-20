package com.nightread.pixiv.net

import org.json.JSONArray
import org.json.JSONObject

data class Novel(
    val id: Long,
    val title: String,
    val authorId: Long,
    val authorName: String,
    val authorAvatar: String,
    val caption: String,
    val coverUrl: String,
    val tags: List<String>,
    val createDate: String,
    val pageCount: Int,
    val textLength: Int,
    val bookmarkCount: Int,
    val isBookmarked: Boolean,
    val seriesId: Long,
    val seriesTitle: String,
    val xRestrict: Int,
    val language: String,
    val publishedAt: String,
)

data class NovelPage(
    val novels: List<Novel>,
    val nextUrl: String,
    val rankingNovels: List<Novel> = emptyList(),
)

data class NovelDetail(
    val novel: Novel,
    val series: Novel,
    val seriesNovels: List<Novel> = emptyList(),
)

data class SeriesPage(
    val id: Long,
    val title: String,
    val caption: String,
    val coverUrl: String,
    val novels: List<Novel>,
    val nextUrl: String,
)

data class UserInfo(
    val id: Long,
    val name: String,
    val avatar: String,
    val comment: String,
)

object NovelJson {

    private val thumbKeys = listOf("128x128", "thumbnail", "thumb", "small", "square_medium", "square_medium_image_url", "thumbnail_image_url")
    private val mediumKeys = listOf("480mw", "medium", "540x540", "480x480", "medium_image_url")
    private val largeKeys = listOf("1200x1200", "large", "1200mw", "large_image_url", "1200x1200_image_url")
    private val originalKeys = listOf("original", "original_image_url", "originalImageUrl")

    private val imageMapKeys = listOf(
        "textEmbeddedImages",
        "text_embedded_images",
        "embeddedImages",
        "embedded_images",
        "novelImages",
        "novel_images",
        "images",
        "image",
        "novelImage",
        "novel_image",
    )

    fun novel(json: JSONObject): Novel {
        val user = json.optJSONObject("user")
        val series = json.optJSONObject("series")
        return Novel(
            id = json.optString("id").toLongOrNull() ?: 0L,
            title = json.optString("title"),
            authorId = user?.optString("id")?.toLongOrNull() ?: json.optString("user_id").toLongOrNull() ?: 0L,
            authorName = user?.optString("name") ?: json.optString("user_name"),
            authorAvatar = user?.optJSONObject("profile_image_urls")?.optString("px_128x128").orEmpty(),
            caption = json.optString("caption"),
            coverUrl = cover(json),
            tags = tags(json),
            createDate = json.optString("create_date"),
            pageCount = json.optInt("page_count"),
            textLength = json.optInt("text_length"),
            bookmarkCount = json.optInt("total_bookmarks", json.optInt("bookmark_count")),
            isBookmarked = json.optBoolean("is_bookmarked"),
            seriesId = series?.optString("id")?.toLongOrNull()
                ?: json.optString("series_id").toLongOrNull() ?: 0L,
            seriesTitle = series?.optString("title").orEmpty(),
            xRestrict = json.optInt("x_restrict"),
            language = json.optString("language"),
            publishedAt = json.optString("published_at"),
        )
    }

    fun cover(json: JSONObject): String {
        val images = json.optJSONObject("image_urls") ?: return ""
        return images.optString("medium").ifEmpty {
            images.optString("square_medium").ifEmpty { images.optString("large") }
        }
    }

    fun tags(json: JSONObject): List<String> {
        val array = json.optJSONArray("tags") ?: return emptyList()
        val result = mutableListOf<String>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val name = item.optString("name")
            if (name.isNotEmpty()) result.add(name)
        }
        return result
    }

    fun list(array: JSONArray?): List<Novel> {
        if (array == null) return emptyList()
        val result = mutableListOf<Novel>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val novel = novel(item)
            if (novel.id > 0) result.add(novel)
        }
        return result
    }

    fun page(json: JSONObject, key: String = "novels"): NovelPage {
        val novels = list(json.optJSONArray(key))
        val ranking = list(json.optJSONArray("ranking_novels"))
        val next = json.optString("next_url").takeUnless { it.isBlank() || it == "null" }.orEmpty()
        return NovelPage(novels, next, ranking)
    }

    fun images(novel: JSONObject?): Map<String, Map<String, String>> {
        if (novel == null) return emptyMap()
        var raw: JSONObject? = null
        for (key in imageMapKeys) {
            val value = novel.optJSONObject(key)
            if (value != null && value.length() > 0) {
                raw = value
                break
            }
        }
        val source = raw ?: return emptyMap()
        val result = mutableMapOf<String, Map<String, String>>()
        val iterator = source.keys()
        while (iterator.hasNext()) {
            val originalKey = iterator.next()
            val id = originalKey.substringAfterLast(':').trim()
            val urls = normalizeImage(source.opt(originalKey))
            if (id.isNotEmpty() && urls.isNotEmpty()) result[id] = urls
        }
        return result
    }

    fun normalizeImage(value: Any?): Map<String, String> {
        if (value is String) return if (value.isBlank()) emptyMap() else mapOf("original" to value)
        if (value is JSONArray) {
            for (i in 0 until value.length()) {
                val urls = normalizeImage(value.opt(i))
                if (urls.isNotEmpty()) return urls
            }
            return emptyMap()
        }
        if (value !is JSONObject) return emptyMap()
        var source: JSONObject = value
        for (key in listOf("urls", "image_urls", "imageUrls", "image_url")) {
            val nested = value.optJSONObject(key)
            if (nested != null) {
                source = nested
                break
            }
        }
        if (source === value) {
            for (key in listOf("url", "src", "link")) {
                val direct = value.optString(key)
                if (direct.isNotEmpty()) return mapOf("original" to direct)
            }
        }
        val urls = mutableMapOf<String, String>()
        pick(source, thumbKeys)?.let { urls["thumb"] = it }
        pick(source, mediumKeys)?.let { urls["medium"] = it }
        pick(source, largeKeys)?.let { urls["large"] = it }
        pick(source, originalKeys)?.let { urls["original"] = it }
        return urls
    }

    private fun pick(source: JSONObject, keys: List<String>): String? {
        for (key in keys) {
            val value = source.optString(key)
            if (value.isNotEmpty()) return value
        }
        return null
    }

    fun user(json: JSONObject): UserInfo {
        val user = json.optJSONObject("user") ?: json
        val profile = json.optJSONObject("profile")
        return UserInfo(
            id = user.optString("id").toLongOrNull() ?: 0L,
            name = user.optString("name"),
            avatar = user.optJSONObject("profile_image_urls")?.optString("px_128x128").orEmpty(),
            comment = profile?.optString("comment").orEmpty().ifEmpty { user.optString("comment") },
        )
    }
}
