package com.nightread.pixiv.net

import java.net.URI

data class HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
    val form: Map<String, String>? = null,
    val timeoutMs: Int = 20000,
)

class HttpResponse(
    val code: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    val text: String get() = String(body, Charsets.UTF_8)

    fun header(name: String): String? = headers[name.lowercase()]
}

class HttpException(message: String, val status: Int = 0, val payload: String? = null) : Exception(message)

interface Transport {
    suspend fun execute(request: HttpRequest): HttpResponse
}

object Urls {
    fun encodeForm(form: Map<String, String>): String =
        form.entries.joinToString("&") { (k, v) ->
            // key 也要编码：现在的调用点都是 ASCII 字面量，但把约定补上，
            // 免得以后加进带空格/中文的字段时静默拼出坏请求。
            "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
        }

    fun pathWithQuery(url: String): String {
        val uri = URI(url)
        val path = if (uri.rawPath.isNullOrEmpty()) "/" else uri.rawPath
        return if (uri.rawQuery.isNullOrEmpty()) path else "$path?${uri.rawQuery}"
    }

    fun hostOf(url: String): String = URI(url).host ?: ""

    fun portOf(url: String): Int {
        val uri = URI(url)
        return if (uri.port > 0) uri.port else if (uri.scheme == "http") 80 else 443
    }

    fun isHttp(url: String): Boolean = url.startsWith("http://")
}
