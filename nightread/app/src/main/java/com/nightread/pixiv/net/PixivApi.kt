package com.nightread.pixiv.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

class PixivApi(
    private val transport: Transport,
    private val oauth: OAuth,
    private val cache: HttpCache,
    private val userId: () -> Long,
) {

    private val cacheable = listOf(
        "/v1/novel/ranking",
        "/v1/novel/recommended",
        "/v1/novel/follow",
        "/v2/novel/series",
        "/v2/novel/detail",
        "/v1/search/novel",
        "/v1/trending-tags/novel",
        "/v1/user/novels",
        "/v1/user/detail",
        "/v3/novel/comments",
        "/webview/v2/novel",
    )

    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun cacheKey(url: String, method: String): String = "$method|$url|u${userId()}"

    private val STALE_WINDOW = 24L * 60L * 60L * 1000L

    private fun ttlFor(path: String): Long =
        if (path.contains("/webview/v2/novel")) 30 * 60_000L else 5 * 60_000L

    private fun cacheableUrl(path: String, method: String): Boolean =
        method == "GET" && cacheable.any { path.contains(it) }

    fun absolute(pathOrUrl: String): String {
        if (!pathOrUrl.startsWith("http")) return PixivCrypto.API_BASE + pathOrUrl
        val host = Urls.hostOf(pathOrUrl)
        if (host.equals(Pools.API_HOST, true) || host.equals(Pools.OAUTH_HOST, true)) return pathOrUrl
        if (host.equals("pixiv.net", true) || host.endsWith(".pixiv.net")) {
            return PixivCrypto.API_BASE + Urls.pathWithQuery(pathOrUrl)
        }
        return pathOrUrl
    }

    suspend fun json(
        pathOrUrl: String,
        method: String = "GET",
        form: Map<String, String>? = null,
        auth: Boolean = true,
        useCache: Boolean = true,
    ): JSONObject {
        val response = raw(pathOrUrl, method, form, auth, useCache = useCache)
        if (response.code == 401 && auth) {
            val refreshed = runCatching { oauth.refresh() }.getOrNull()
            if (refreshed != null) {
                val retry = raw(pathOrUrl, method, form, auth, useCache = useCache)
                return parse(retry)
            }
        }
        return parse(response)
    }

    suspend fun jsonOffline(
        pathOrUrl: String,
        method: String = "GET",
        auth: Boolean = true,
    ): JSONObject {
        val key = cacheKey(absolute(pathOrUrl), method)
        return runCatching { json(pathOrUrl, method, null, auth) }.getOrElse { error ->
            cache.readStale(key)?.let { return parse(it) }
            throw error
        }
    }

    suspend fun raw(
        pathOrUrl: String,
        method: String = "GET",
        form: Map<String, String>? = null,
        auth: Boolean = true,
        extraHeaders: Map<String, String> = emptyMap(),
        timeoutMs: Int = 20000,
        useCache: Boolean = true,
    ): HttpResponse {
        val url = absolute(pathOrUrl)
        val cacheable = useCache && cacheableUrl(pathOrUrl, method) && extraHeaders.isEmpty()
        val key = cacheKey(url, method)
        if (cacheable) {
            cache.lookup(key, STALE_WINDOW)?.let { hit ->
                if (!hit.fresh) {
                    refreshScope.launch {
                        runCatching {
                            fetch(url, pathOrUrl, method, form, auth, extraHeaders, timeoutMs, key, cacheable)
                        }
                    }
                }
                return hit.response
            }
        }
        return fetch(url, pathOrUrl, method, form, auth, extraHeaders, timeoutMs, key, cacheable)
    }

    private suspend fun fetch(
        url: String,
        pathOrUrl: String,
        method: String,
        form: Map<String, String>?,
        auth: Boolean,
        extraHeaders: Map<String, String>,
        timeoutMs: Int,
        key: String,
        cacheable: Boolean,
    ): HttpResponse {
        val token = if (auth) oauth.accessToken() else null
        if (auth && token.isNullOrEmpty()) {
            throw HttpException("尚未登录或令牌已失效，请到设置里重新登录", 401)
        }
        val headers = PixivCrypto.baseHeaders(token)
        extraHeaders.forEach { (key, value) -> headers[key] = value }
        val request = HttpRequest(
            method = method,
            url = url,
            headers = headers,
            form = form,
            timeoutMs = timeoutMs,
        )
        val response = transport.execute(request)
        if (method != "GET" && response.code in 200..299) cache.clear()
        if (cacheable && response.code == 200) {
            cache.write(key, response, ttlFor(pathOrUrl))
        }
        return response
    }

    suspend fun text(pathOrUrl: String, extraHeaders: Map<String, String> = emptyMap()): String {
        val response = raw(pathOrUrl, extraHeaders = extraHeaders, timeoutMs = 30000)
        if (response.code != 200) throw HttpException("正文获取失败（HTTP ${response.code}）", response.code, response.text.take(300))
        return response.text
    }

    private fun parse(response: HttpResponse): JSONObject {
        if (response.code !in 200..299) {
            val message = runCatching {
                val error = JSONObject(response.text).optJSONObject("error")
                error?.optString("message")
            }.getOrNull()
            throw HttpException(
                message?.takeIf { it.isNotBlank() } ?: "请求失败（HTTP ${response.code}）",
                response.code,
                response.text.take(300),
            )
        }
        return runCatching { JSONObject(response.text) }.getOrElse {
            throw HttpException("响应不是有效 JSON")
        }
    }
}
