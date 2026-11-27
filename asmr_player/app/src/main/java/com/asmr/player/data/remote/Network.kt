package com.asmr.player.data.remote

import android.net.Uri
import com.asmr.player.domain.SourceId
import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import java.util.concurrent.TimeUnit

object BaseUrl {

    fun normalize(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val withScheme = when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            else -> "https://$trimmed"
        }
        return if (withScheme.endsWith("/")) withScheme else "$withScheme/"
    }

    fun isValid(raw: String): Boolean {
        if (raw.isBlank()) return false
        val normalized = normalize(raw)
        val uri = runCatching { java.net.URI(normalized) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host ?: return false
        if (host.isBlank() || uri.userInfo != null) return false
        val ipv4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        val domain = Regex("^[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)*$")
        val portOk = uri.port == -1 || uri.port in 1..65535
        // 明文只放行本机回环，和 network_security_config.xml 的 domain-config 一致。
        // 不在这里拦，http:// 的备用接口会一路走到 OkHttp 才被 CleartextNotPermitted 拒掉，
        // 用户看到的是一句难懂的 IOException，而不是"地址格式不对"。
        if (scheme == "http" && !isLoopback(host)) return false
        return portOk && (host.matches(ipv4) || host.matches(domain))
    }

    /** 与 network_security_config.xml 的 domain-config 逐条对齐，多一个都不放。 */
    private fun isLoopback(host: String): Boolean {
        val h = host.lowercase()
        return h == "localhost" || h.startsWith("127.")
    }

    fun isUsable(raw: String): Boolean = isValid(raw)

    fun display(raw: String): String = normalize(raw).removeSuffix("/")
}

object ApiUrls {

    private val COVER_ID = Regex("cover/(\\d+)")
    private val COVER_TYPE = Regex("type=([A-Za-z0-9]+)")

    fun cover(baseUrl: String, workId: Long, type: String = "main"): String =
        BaseUrl.normalize(baseUrl).trimEnd('/') + "/api/asmr/cover/$workId?type=$type"

    fun stream(baseUrl: String, mediaUrl: String): String =
        if (!BaseUrl.isUsable(baseUrl)) mediaUrl
        else BaseUrl.normalize(baseUrl).trimEnd('/') + "/api/asmr/stream?url=" + Uri.encode(mediaUrl)

    fun coverPath(workId: Long, type: String = "main"): String =
        if (SourceId.isMoon(workId)) "" else Upstream.coverUrl(workId, type)

    fun resolveCover(path: String, baseUrl: String, mode: SourceMode): String {
        if (path.startsWith("http://") || path.startsWith("https://")) {
            return EchTunnel.wrap(path)
        }
        val id = COVER_ID.find(path)?.groupValues?.getOrNull(1)?.toLongOrNull()
        val type = COVER_TYPE.find(path)?.groupValues?.getOrNull(1) ?: "main"
        if (id != null && SourceId.isMoon(id)) return coverPath(id, type)
        if (id != null && BaseUrl.isUsable(baseUrl)) return cover(baseUrl, id, type)
        val target = when {
            id != null -> coverPath(id, type)
            path.isBlank() -> return ""
            else -> Upstream.API_ORIGIN + path
        }
        return EchTunnel.wrap(target)
    }
}

object NetworkFactory {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
        encodeDefaults = true
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val cache = mutableMapOf<String, AsmrApi>()

    fun api(baseUrl: String): AsmrApi {
        val base = BaseUrl.normalize(baseUrl)
        return synchronized(cache) {
            cache.getOrPut(base) { build(base) }
        }
    }

    fun clear() {
        synchronized(cache) { cache.clear() }
    }

    val http: OkHttpClient get() = client

    private fun build(base: String): AsmrApi = Retrofit.Builder()
        .baseUrl(base)
        .client(client)
        .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
        .build()
        .create(AsmrApi::class.java)
}
