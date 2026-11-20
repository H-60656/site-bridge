package com.nightread.pixiv.data

import com.nightread.pixiv.core.Logx
import com.nightread.pixiv.net.Novel
import com.nightread.pixiv.net.NovelDetail
import com.nightread.pixiv.net.NovelJson
import com.nightread.pixiv.net.NovelPage
import com.nightread.pixiv.net.PixivApi
import com.nightread.pixiv.net.SeriesPage
import com.nightread.pixiv.net.UserInfo
import com.nightread.pixiv.novel.NovelText
import com.nightread.pixiv.novel.NovelTextParser
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.net.URLEncoder

data class BookmarkSyncResult(val novels: List<Novel>, val complete: Boolean)

class NovelRepository(
    private val api: PixivApi,
    private val cache: TextCache,
    private val works: AuthorWorksStore,
) {

    suspend fun ranking(mode: String, nextUrl: String? = null): NovelPage {
        val path = if (nextUrl.isNullOrBlank()) {
            "/v1/novel/ranking?mode=${encode(mode)}&filter=for_android"
        } else {
            nextUrl
        }
        return NovelJson.page(api.json(path))
    }

    suspend fun authorWorks(authorId: Long, max: Int = 60, refresh: Boolean = false): List<com.nightread.pixiv.net.Novel> {
        if (authorId <= 0L) return emptyList()
        val cached = works.list(authorId)
        if (!refresh && cached.isNotEmpty() && works.fresh(authorId)) return cached.take(max)
        val collected = mutableListOf<com.nightread.pixiv.net.Novel>()
        var next: String? = null
        var pages = 0
        var failed = false
        while (pages < 8 && collected.size < max) {
            val path = next ?: "/v1/user/novels?user_id=$authorId&filter=for_android"
            val data = runCatching { api.jsonOffline(path) }.getOrElse {
                failed = true
                null
            } ?: break
            collected.addAll(NovelJson.list(data.optJSONArray("novels")))
            val nextUrl = data.optString("next_url")
            if (nextUrl.isBlank()) break
            next = nextUrl
            pages++
        }
        val fetched = collected.distinctBy { it.id }.take(max)
        if (fetched.isNotEmpty() && !failed) works.save(authorId, fetched.first().authorName, fetched)
        return (fetched.ifEmpty { cached }).take(max)
    }

    fun localNovel(novelId: Long): com.nightread.pixiv.net.Novel? = works.findByNovel(novelId)

    fun cachedWorks(authorId: Long): List<com.nightread.pixiv.net.Novel> = works.list(authorId)

    fun worksFresh(authorId: Long): Boolean = works.fresh(authorId)

    suspend fun chaptersFor(novel: com.nightread.pixiv.net.Novel): List<com.nightread.pixiv.net.Novel> =
        if (novel.seriesId > 0) runCatching { seriesAll(novel.seriesId).novels }.getOrNull()?.takeIf { it.isNotEmpty() }
            ?: listOf(novel) else listOf(novel)

    suspend fun recommended(nextUrl: String? = null, force: Boolean = false): NovelPage {
        val path = if (nextUrl.isNullOrBlank()) {
            "/v1/novel/recommended?include_privacy_policy=true&filter=for_android&include_ranking_novels=true"
        } else {
            nextUrl
        }
        return NovelJson.page(api.json(path, useCache = !force))
    }

    suspend fun follow(restrict: String = "public", nextUrl: String? = null): NovelPage {
        val path = if (nextUrl.isNullOrBlank()) "/v1/novel/follow?restrict=$restrict" else nextUrl
        return NovelJson.page(api.json(path))
    }

    suspend fun search(
        word: String,
        sort: String = "date_desc",
        target: String = "partial_match_for_tags",
        nextUrl: String? = null,
    ): NovelPage {
        val path = if (nextUrl.isNullOrBlank()) {
            "/v1/search/novel?word=${encode(word)}&sort=$sort&search_target=$target" +
                "&filter=for_android&merge_plain_keyword_results=true"
        } else {
            nextUrl
        }
        return NovelJson.page(api.json(path))
    }

    suspend fun autocomplete(word: String): List<String> {
        val data = api.json("/v2/search/autocomplete?word=${encode(word)}&merge_plain_keyword_results=true", auth = false)
        val candidates = data.optJSONArray("candidates") ?: return emptyList()
        val result = mutableListOf<String>()
        for (i in 0 until candidates.length()) {
            val item = candidates.optJSONObject(i)
            val value = item?.optString("word") ?: candidates.optString(i)
            if (value.isNotBlank()) result.add(value)
        }
        return result
    }

    suspend fun trendingTags(): List<String> {
        val data = api.json("/v1/trending-tags/novel?filter=for_android")
        val tags = data.optJSONArray("trend_tags") ?: return emptyList()
        val result = mutableListOf<String>()
        for (i in 0 until tags.length()) {
            val item = tags.optJSONObject(i) ?: continue
            val tag = item.optString("tag").ifEmpty { item.optString("name") }
            if (tag.isNotBlank()) result.add(tag)
        }
        return result
    }

    suspend fun detail(novelId: Long): NovelDetail {
        val data = api.jsonOffline("/v2/novel/detail?novel_id=$novelId")
        val novelJson = data.optJSONObject("novel") ?: throw com.nightread.pixiv.net.HttpException("作品不存在或已删除")
        val novel = NovelJson.novel(novelJson)
        val seriesJson = data.optJSONObject("series")
        val series = if (seriesJson != null) {
            Novel(
                id = seriesJson.optString("id").toLongOrNull() ?: novel.seriesId,
                title = seriesJson.optString("title"),
                authorId = novel.authorId,
                authorName = novel.authorName,
                authorAvatar = novel.authorAvatar,
                caption = seriesJson.optString("caption"),
                coverUrl = novel.coverUrl,
                tags = emptyList(),
                createDate = "",
                pageCount = 0,
                textLength = 0,
                bookmarkCount = 0,
                isBookmarked = false,
                seriesId = 0,
                seriesTitle = "",
                xRestrict = novel.xRestrict,
                language = novel.language,
                publishedAt = "",
            )
        } else {
            novel
        }
        return NovelDetail(novel, series)
    }

    suspend fun seriesAll(seriesId: Long): SeriesPage {
        val first = series(seriesId)
        if (first.nextUrl.isBlank()) return first
        val collected = first.novels.toMutableList()
        var next = first.nextUrl
        var pages = 0
        while (next.isNotBlank() && pages < 10) {
            val page = series(seriesId, next)
            collected.addAll(page.novels)
            next = page.nextUrl
            pages++
        }
        val merged = collected.distinctBy { it.id }.sortedWith(
            compareBy({ it.createDate.ifEmpty { "9999" } }, { it.id }),
        )
        return first.copy(novels = merged, nextUrl = "")
    }

    suspend fun series(seriesId: Long, nextUrl: String? = null): SeriesPage {
        val data = api.jsonOffline(if (nextUrl.isNullOrBlank()) "/v2/novel/series?series_id=$seriesId" else nextUrl)
        val detail = data.optJSONObject("novel_series_detail") ?: data.optJSONObject("series")
        val novels = mutableListOf<Novel>()
        novels.addAll(NovelJson.list(data.optJSONArray("novels")))
        novels.addAll(NovelJson.list(data.optJSONArray("novel_series")))
        val sorted = novels.sortedWith(
            compareBy({ it.createDate.ifEmpty { "9999" } }, { it.id }),
        )
        return SeriesPage(
            id = detail?.optString("id")?.toLongOrNull() ?: seriesId,
            title = detail?.optString("title") ?: (sorted.firstOrNull()?.seriesTitle ?: ""),
            caption = detail?.optString("caption") ?: "",
            coverUrl = NovelJson.cover(detail ?: JSONObject()) .ifEmpty { sorted.firstOrNull()?.coverUrl ?: "" },
            novels = sorted,
            nextUrl = data.optString("next_url").takeUnless { it.isBlank() || it == "null" }.orEmpty(),
        )
    }

    suspend fun userNovels(userId: Long, nextUrl: String? = null): NovelPage {
        val path = if (nextUrl.isNullOrBlank()) "/v1/user/novels?user_id=$userId&filter=for_android" else nextUrl
        return NovelJson.page(api.json(path))
    }

    suspend fun userDetail(userId: Long): UserInfo = NovelJson.user(api.json("/v1/user/detail?user_id=$userId&filter=for_android"))

    suspend fun text(novelId: Long, refresh: Boolean = false): NovelText = loadText(novelId, refresh).text

    suspend fun loadText(novelId: Long, refresh: Boolean = false): LoadedText {
        if (!refresh) {
            cache.load(novelId)?.let {
                if (it.text.text.isNotEmpty()) {
                    Logx.i("Cache", "命中本地 novel=$novelId 正文=${it.text.text.length} 字 修复=${it.repaired}")
                    return LoadedText(it.text, true, false)
                }
            }
        }
        val result = networkText(novelId)
        cache.write(result)
        return LoadedText(result, false, true)
    }

    suspend fun fetchText(novelId: Long): NovelText = networkText(novelId)

    private suspend fun networkText(novelId: Long): NovelText {
        val params = buildString {
            append("/webview/v2/novel?font=mincho&font_size=1.0em&line_height=1.8")
            append("&color=%231F1F1F&background_color=%23FFFFFF&mode=horizontal&theme=light")
            append("&margin_top=60px&margin_bottom=50px&viewer_version=20221031_ai")
            append("&id=").append(novelId)
        }
        val html = api.text(params, mapOf("Referer" to "https://app-api.pixiv.net/"))
        val novelJson = NovelTextParser.extractNovelJson(html)
            ?: run {
                Logx.e("Novel", "正文解析失败，HTML 长度 ${html.length}，片段 ${html.take(160)}")
                throw com.nightread.pixiv.net.HttpException("取不到正文：页面结构可能已变化")
            }
        var images = NovelJson.images(novelJson)
        if (images.isEmpty() && html.contains("[uploadedimage:")) {
            images = NovelTextParser.extractImages(html)
        }
        val text = novelJson.optString("text")
        if (text.isEmpty()) {
            throw com.nightread.pixiv.net.HttpException("取到页面但正文为空，可能是令牌失效或页面结构变化")
        }
        val result = NovelText(novelId, text, images, System.currentTimeMillis())
        Logx.i("Cache", "取回网络正文 novel=$novelId 正文=${text.length} 字 插图=${images.size} 张")
        return result
    }

    suspend fun fetchBookmarks(userId: Long, max: Int = 300): BookmarkSyncResult {
        if (userId <= 0L) return BookmarkSyncResult(emptyList(), true)
        val result = LinkedHashMap<Long, Novel>()
        var complete = true
        for (restrict in listOf("public", "private")) {
            var offset = 0
            var fetched = 0
            while (fetched < max && offset < max) {
                var json: JSONObject? = null
                var lastError: Throwable? = null
                for (attempt in 1..3) {
                    val loaded = runCatching {
                        api.json(
                            "/v1/user/bookmarks/novel?user_id=$userId&restrict=$restrict&offset=$offset&filter=for_android",
                        )
                    }
                    json = loaded.getOrNull()
                    if (json != null) break
                    lastError = loaded.exceptionOrNull()
                    if (attempt < 3) delay(1200L * attempt)
                }
                val page = json
                if (page == null) {
                    complete = false
                    Logx.w("Bookmark", "同步收藏 $restrict offset=$offset 连续 3 次失败，保留已取到的 ${result.size} 本：${lastError?.message}")
                    break
                }
                val array = page.optJSONArray("novels") ?: break
                if (array.length() == 0) break
                NovelJson.list(array).filter { it.id > 0L }.forEach { result.putIfAbsent(it.id, it) }
                offset += array.length()
                fetched += array.length()
                Logx.i("Bookmark", "同步收藏 $restrict offset=$offset 累计=${result.size}")
            }
            if (fetched >= max) complete = false
        }
        Logx.i("Bookmark", "同步上游收藏完成，${result.size} 本，完整=$complete")
        return BookmarkSyncResult(result.values.toList(), complete)
    }

    suspend fun bookmarkAdd(novelId: Long, restrict: String = "public") {
        api.json("/v2/novel/bookmark/add", method = "POST", form = mapOf("novel_id" to novelId.toString(), "restrict" to restrict))
    }

    suspend fun flushPendingBookmarkDeletes() {
        val pending = com.nightread.pixiv.core.Container.settings.pendingBookmarkDeletes
        if (pending.isEmpty()) return
        pending.forEach { raw ->
            val id = raw.toLongOrNull() ?: return@forEach
            runCatching { bookmarkDelete(id) }
                .onSuccess { com.nightread.pixiv.core.Container.settings.removePendingBookmarkDelete(id) }
        }
    }

    suspend fun bookmarkDelete(novelId: Long) {
        api.json("/v1/novel/bookmark/delete", method = "POST", form = mapOf("novel_id" to novelId.toString()))
    }

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
}
