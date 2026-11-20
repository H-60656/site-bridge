package com.nightread.pixiv.bridge

import android.content.Context
import com.nightread.pixiv.core.Container
import com.nightread.pixiv.data.DownloadEntry
import com.nightread.pixiv.data.HistoryEntry
import com.nightread.pixiv.net.HttpRequest
import com.nightread.pixiv.net.Novel
import com.nightread.pixiv.net.NovelPage
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Response
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URLDecoder

class BridgeServer(context: Context, port: Int) : NanoHTTPD("127.0.0.1", port) {

    private val appContext = context.applicationContext

    override fun serve(session: IHTTPSession): Response {
        if (!originAllowed(session)) {
            return json(
                JSONObject().put("error", JSONObject().put("message", "origin not allowed")),
                Response.Status.FORBIDDEN,
            )
        }
        val requested = session.uri.trimEnd('/').ifEmpty { "/" }
        if (requested.startsWith("/api/") && requested != "/api/image" && !tokenAllowed(session)) {
            return json(
                JSONObject().put("error", JSONObject().put("message", "missing or invalid token")),
                Response.Status.UNAUTHORIZED,
            )
        }
        return try {
            allowOrigin(session, route(session))
        } catch (error: Throwable) {
            val payload = JSONObject()
                .put("error", JSONObject().put("message", error.message ?: error.javaClass.simpleName))
            json(payload, Response.Status.INTERNAL_ERROR)
        }
    }

    private fun route(session: IHTTPSession): Response {
        val path = session.uri.trimEnd('/').ifEmpty { "/" }
        val query = session.parameters

        if (session.method == Method.OPTIONS) {
            val response = newFixedLengthResponse(Response.Status.OK, "text/plain", "")
            response.addHeader("Access-Control-Allow-Methods", "GET,POST,PUT")
            response.addHeader("Access-Control-Allow-Headers", "Content-Type")
            return response
        }

        return when {
            path == "/" || path == "/status" -> statusPage()
            path == "/health" -> json(JSONObject().put("status", "ok").put("bridge", "nightread"))
            path == "/api/config" -> config(session)
            path == "/api/novel/ranking" -> block {
                json(pagePayload(Container.repository.ranking(query["mode"]?.firstOrNull() ?: "day", query["next_url"]?.firstOrNull())))
            }
            path == "/api/novel/recommended" -> block {
                json(pagePayload(Container.repository.recommended(query["next_url"]?.firstOrNull())))
            }
            path == "/api/novel/follow" -> block {
                json(pagePayload(Container.repository.follow(query["restrict"]?.firstOrNull() ?: "public", query["next_url"]?.firstOrNull())))
            }
            path == "/api/novel/series" -> series(query)
            path == "/api/search/novel" -> search(query)
            path == "/api/search/autocomplete" -> json(
                JSONObject().put(
                    "candidates",
                    JSONArray().apply {
                        runBlocking { Container.repository.autocomplete(query["word"]?.firstOrNull() ?: "") }
                            .forEach { put(JSONObject().put("word", it)) }
                    },
                ),
            )
            path == "/api/trending-tags/novel" -> json(
                JSONObject().put(
                    "trend_tags",
                    JSONArray().apply {
                        runBlocking { Container.repository.trendingTags() }
                            .forEach { put(JSONObject().put("tag", it)) }
                    },
                ),
            )
            path == "/api/user/novels" -> block {
                json(
                    pagePayload(
                        Container.repository.userNovels(
                            query["user_id"]?.firstOrNull()?.toLongOrNull() ?: 0L,
                            query["next_url"]?.firstOrNull(),
                        ),
                    ),
                )
            }
            path == "/api/user/detail" -> {
                val user = runBlocking {
                    Container.repository.userDetail(query["user_id"]?.firstOrNull()?.toLongOrNull() ?: 0L)
                }
                json(
                    JSONObject().put(
                        "user",
                        JSONObject().put("id", user.id).put("name", user.name)
                            .put("profile_image_urls", JSONObject().put("px_128x128", user.avatar)),
                    ).put("profile", JSONObject().put("comment", user.comment)),
                )
            }
            path == "/api/novel/bookmark/add" -> bookmark(session, true)
            path == "/api/novel/bookmark/delete" -> bookmark(session, false)
            path == "/api/history" -> history()
            path == "/api/bookmarks" -> bookmarks()
            path == "/api/downloads" -> downloads()
            path == "/api/image" -> image(query)
            path.startsWith("/api/novel/") -> novelPath(path, query)
            else -> json(JSONObject().put("error", JSONObject().put("message", "unknown endpoint")), Response.Status.NOT_FOUND)
        }
    }

    private fun novelPath(path: String, query: Map<String, List<String>>): Response {
        val rest = path.removePrefix("/api/novel/")
        val parts = rest.split("/")
        val id = parts.firstOrNull()?.toLongOrNull()
            ?: return json(JSONObject().put("error", JSONObject().put("message", "bad id")), Response.Status.BAD_REQUEST)
        return when (parts.getOrNull(1)) {
            null -> detail(id)
            "text" -> text(id)
            "comments" -> comments(id, query["next_url"]?.firstOrNull())
            else -> json(JSONObject().put("error", JSONObject().put("message", "unknown endpoint")), Response.Status.NOT_FOUND)
        }
    }

    private fun block(block: suspend () -> Response): Response = runBlocking { block() }

    private fun detail(id: Long): Response = runBlocking {
        val detail = Container.repository.detail(id)
        val novelJson = novelToJson(detail.novel)
        val text = Container.cache.read(id)
        if (text != null && text.images.isNotEmpty()) {
            novelJson.put("novel_images", imagesJson(text.images))
        }
        json(JSONObject().put("novel", novelJson))
    }

    private fun text(id: Long): Response = runBlocking {
        val archived = if (Container.safArchive.ready()) Container.safArchive.readText(id) else null
        val text = archived ?: Container.repository.text(id)
        json(
            JSONObject()
                .put("novel_id", id)
                .put("novel_text", text.text)
                .put("novel_images", imagesJson(text.images)),
        )
    }

    private fun comments(id: Long, nextUrl: String?): Response = runBlocking {
        val path = if (nextUrl.isNullOrBlank()) "/v3/novel/comments?novel_id=$id" else nextUrl
        json(Container.api.json(path))
    }

    private fun series(query: Map<String, List<String>>): Response = runBlocking {
        val seriesId = query["series_id"]?.firstOrNull()?.toLongOrNull() ?: 0L
        val page = Container.repository.series(seriesId, query["next_url"]?.firstOrNull())
        json(
            JSONObject()
                .put(
                    "novel_series_detail",
                    JSONObject().put("id", page.id).put("title", page.title).put("caption", page.caption),
                )
                .put("novels", JSONArray().apply { page.novels.forEach { put(novelToJson(it)) } })
                .put("next_url", page.nextUrl),
        )
    }

    private fun search(query: Map<String, List<String>>): Response = runBlocking {
        val page = Container.repository.search(
            word = query["word"]?.firstOrNull() ?: "",
            sort = query["sort"]?.firstOrNull() ?: "date_desc",
            target = query["search_target"]?.firstOrNull() ?: "partial_match_for_tags",
            nextUrl = query["next_url"]?.firstOrNull(),
        )
        json(pagePayload(page))
    }

    private fun bookmark(session: IHTTPSession, add: Boolean): Response {
        val body = bodyJson(session)
        val novelId = body.optString("novel_id").toLongOrNull()
            ?: session.parameters["novel_id"]?.firstOrNull()?.toLongOrNull() ?: 0L
        if (novelId <= 0) {
            return json(JSONObject().put("error", JSONObject().put("message", "novel_id required")), Response.Status.BAD_REQUEST)
        }
        runBlocking {
            if (add) Container.repository.bookmarkAdd(novelId) else Container.repository.bookmarkDelete(novelId)
        }
        return json(JSONObject().put("ok", true).put("novel_id", novelId))
    }

    private fun history(): Response {
        val array = JSONArray()
        Container.history.recent(100).forEach { array.put(historyJson(it)) }
        return json(JSONObject().put("history", array))
    }

    private fun bookmarks(): Response {
        val array = JSONArray()
        Container.bookmarks.all().forEach { array.put(historyJson(it)) }
        return json(JSONObject().put("bookmarks", array))
    }

    private fun downloads(): Response {
        val array = JSONArray()
        Container.downloads.done().forEach { entry: DownloadEntry ->
            array.put(
                JSONObject()
                    .put("novel_id", entry.novelId)
                    .put("series_id", entry.seriesId)
                    .put("series_title", entry.seriesTitle)
                    .put("title", entry.title)
                    .put("chapter_index", entry.chapterIndex)
                    .put("cover", entry.cover),
            )
        }
        return json(JSONObject().put("downloads", array))
    }

    private fun image(query: Map<String, List<String>>): Response {
        val raw = query["url"]?.firstOrNull()?.let { value ->
            if (value.startsWith("http")) value else URLDecoder.decode(value, "UTF-8")
        } ?: ""
        val host = runCatching { java.net.URI(raw).host.orEmpty() }.getOrDefault("")
        val allowed = host == "i.pximg.net" || host.endsWith(".pximg.net")
        if (!allowed) {
            return json(JSONObject().put("error", JSONObject().put("message", "host not allowed")), Response.Status.FORBIDDEN)
        }
        val cached = Container.images.read(raw) ?: imageCache(raw)
        if (cached == null && !online()) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "offline")
        }
        val bytes = cached ?: gate {
            runBlocking {
                val response = Container.transport.execute(
                    HttpRequest(
                        method = "GET",
                        url = raw,
                        headers = mapOf(
                            "Referer" to "https://app-api.pixiv.net/",
                            "User-Agent" to com.nightread.pixiv.net.PixivCrypto.IMAGE_USER_AGENT,
                        ),
                        timeoutMs = 25000,
                    ),
                )
                if (response.code in 200..299) response.body else null
            }?.also { storeImage(raw, it) }
        } ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "image not found")

        val type = when {
            raw.contains(".png") -> "image/png"
            raw.contains(".webp") -> "image/webp"
            raw.contains(".gif") -> "image/gif"
            else -> "image/jpeg"
        }
        val response = newFixedLengthResponse(Response.Status.OK, type, ByteArrayInputStream(bytes), bytes.size.toLong())
        response.addHeader("Cache-Control", "public, max-age=86400")
        return response
    }

    private val imageGate = java.util.concurrent.Semaphore(4)

    /**
     * 本机页面与非浏览器客户端都不带 Origin；带 Origin 的一定是浏览器发起的跨源请求。
     * 只放行本服务自己的两个来源，别的站点就拿不到写接口（改网络模式、改代理、收藏）。
     */
    private fun tokenAllowed(session: IHTTPSession): Boolean =
        session.headers["x-nightread-token"]?.trim() == Container.settings.bridgeToken

    private fun originAllowed(session: IHTTPSession): Boolean {
        val origin = session.headers["origin"]?.trim().orEmpty()
        if (origin.isEmpty()) return true
        val port = listeningPort
        return origin == "http://127.0.0.1:$port" || origin == "http://localhost:$port"
    }

    /** 只有同源请求才回 CORS 头；原来无条件 `*` 让任何网页都能读走书架与历史。 */
    private fun allowOrigin(session: IHTTPSession, response: Response): Response {
        val origin = session.headers["origin"]?.trim().orEmpty()
        if (origin.isNotEmpty() && originAllowed(session)) {
            response.addHeader("Access-Control-Allow-Origin", origin)
            response.addHeader("Vary", "Origin")
        }
        return response
    }

    private fun <T> gate(block: () -> T): T {
        imageGate.acquire()
        return try {
            block()
        } finally {
            imageGate.release()
        }
    }

    private fun online(): Boolean {
        val manager = appContext.getSystemService(android.net.ConnectivityManager::class.java) ?: return true
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun imageFile(raw: String): java.io.File {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        val name = digest.joinToString("") { String.format("%02x", it) }
        return java.io.File(java.io.File(appContext.cacheDir, "img"), name)
    }

    private fun imageCache(raw: String): ByteArray? {
        val file = imageFile(raw)
        if (!file.exists() || file.length() <= 0L) return null
        if (System.currentTimeMillis() - file.lastModified() > com.nightread.pixiv.data.ImageStore.TEMP_TTL_MS) {
            file.delete()
            return null
        }
        return runCatching { file.readBytes() }.getOrNull()
    }

    private fun storeImage(raw: String, bytes: ByteArray) {
        val file = imageFile(raw)
        runCatching {
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
        }
    }

    private fun config(session: IHTTPSession): Response {
        if (session.method == Method.PUT || session.method == Method.POST) {
            val body = bodyJson(session)
            if (body.has("net_mode")) {
                runCatching {
                    Container.settings.netMode = com.nightread.pixiv.core.NetMode.valueOf(body.optString("net_mode"))
                }
            }
            if (body.has("proxy_url")) Container.settings.proxyUrl = body.optString("proxy_url")
            if (body.has("ech_enabled")) Container.settings.echEnabled = body.optBoolean("ech_enabled")
            if (body.has("doh_enabled")) Container.settings.dohEnabled = body.optBoolean("doh_enabled")
        }
        val settings = Container.settings
        return json(
            JSONObject()
                .put("app", "夜读 Pixiv")
                .put("version", com.nightread.pixiv.BuildConfig.VERSION_NAME)
                .put("net_mode", settings.netMode.name)
                .put("proxy_url", settings.proxyUrl)
                .put("ech_enabled", settings.echEnabled)
                .put("doh_enabled", settings.dohEnabled)
                .put("ech_native", com.nightread.pixiv.net.EchNative.available)
                .put("ech_supported", com.nightread.pixiv.net.EchNative.hasEch)
                .put("logged_in", settings.loggedIn)
                .put("user_name", settings.userName)
                .put("bridge_port", settings.bridgePort),
        )
    }

    private fun statusPage(): Response {
        val settings = Container.settings
        val html = """
            <!DOCTYPE html><html lang="zh"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>夜读 Pixiv · 内置接口</title>
            <style>body{font-family:system-ui,-apple-system,sans-serif;margin:24px;line-height:1.7;color:#241f1c;background:#f7f3ea}
            h1{font-size:20px}code{background:#eee;padding:2px 6px;border-radius:4px}
            ul{padding-left:18px}li{margin:4px 0}</style></head><body>
            <h1>夜读 Pixiv · 内置接口运行中</h1>
            <p>端口 <code>${settings.bridgePort}</code>，登录状态：<b>${if (settings.loggedIn) "已登录" else "未登录"}</b></p>
            <p>网络模式 <code>${settings.netMode.name}</code>，ECH 原生库 <b>${if (com.nightread.pixiv.net.EchNative.available) "就绪" else "未加载"}</b>，
            ECH 支持 <b>${if (com.nightread.pixiv.net.EchNative.hasEch) "是" else "否"}</b></p>
            <h1>可用端点</h1>
            <ul>
              <li><code>/api/novel/ranking?mode=day</code></li>
              <li><code>/api/novel/recommended</code></li>
              <li><code>/api/novel/follow?restrict=public</code></li>
              <li><code>/api/novel/series?series_id=...</code></li>
              <li><code>/api/novel/{id}</code> / <code>/api/novel/{id}/text</code> / <code>/api/novel/{id}/comments</code></li>
              <li><code>/api/search/novel?word=...</code></li>
              <li><code>/api/history</code> / <code>/api/bookmarks</code> / <code>/api/downloads</code></li>
              <li><code>/api/image?url=...</code></li>
            </ul>
            </body></html>
        """.trimIndent()
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
    }

    private fun pagePayload(page: NovelPage): JSONObject = JSONObject()
        .put("novels", JSONArray().apply { page.novels.forEach { put(novelToJson(it)) } })
        .put("next_url", page.nextUrl)
        .put(
            "ranking_novels",
            JSONArray().apply { page.rankingNovels.forEach { put(novelToJson(it)) } },
        )

    private fun novelToJson(novel: Novel): JSONObject = JSONObject()
        .put("id", novel.id.toString())
        .put("title", novel.title)
        .put("caption", novel.caption)
        .put("create_date", novel.createDate)
        .put("page_count", novel.pageCount)
        .put("text_length", novel.textLength)
        .put("total_bookmarks", novel.bookmarkCount)
        .put("is_bookmarked", novel.isBookmarked)
        .put("x_restrict", novel.xRestrict)
        .put("language", novel.language)
        .put(
            "user",
            JSONObject()
                .put("id", novel.authorId.toString())
                .put("name", novel.authorName)
                .put("profile_image_urls", JSONObject().put("px_128x128", novel.authorAvatar)),
        )
        .put("image_urls", JSONObject().put("medium", novel.coverUrl).put("square_medium", novel.coverUrl))
        .put("tags", JSONArray().apply { novel.tags.forEach { put(JSONObject().put("name", it)) } })
        .put("series", JSONObject().put("id", novel.seriesId.toString()).put("title", novel.seriesTitle))

    private fun imagesJson(images: Map<String, Map<String, String>>): JSONObject {
        val root = JSONObject()
        images.forEach { (id, urls) ->
            root.put(id, JSONObject().apply { urls.forEach { (key, value) -> put(key, value) } })
        }
        return root
    }

    private fun historyJson(entry: HistoryEntry): JSONObject = JSONObject()
        .put("novel_id", entry.novelId)
        .put("title", entry.title)
        .put("cover", entry.cover)
        .put("author", entry.author)
        .put("series_id", entry.seriesId)
        .put("series_title", entry.seriesTitle)
        .put("chapter_index", entry.chapterIndex)
        .put("progress", entry.progress)
        .put("updated_at", entry.updatedAt)

    private fun bodyJson(session: IHTTPSession): JSONObject {
        return runCatching {
            val files = HashMap<String, String>()
            session.parseBody(files)
            val data = files["postData"] ?: return JSONObject()
            JSONObject(data)
        }.getOrDefault(JSONObject())
    }

    private fun json(payload: JSONObject, status: Response.Status = Response.Status.OK): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", payload.toString())
}
