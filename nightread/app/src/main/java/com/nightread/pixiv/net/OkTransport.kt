package com.nightread.pixiv.net

import com.nightread.pixiv.core.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

class OkTransport(private val settings: AppSettings) : Transport {

    private var client: OkHttpClient? = null
    private var clientProxy = ""

    private fun client(): OkHttpClient {
        val proxy = settings.proxyUrl
        val existing = client
        if (existing != null && proxy == clientProxy) return existing
        val builder = OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
        builder.dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val pool = Pools.known(hostname)
                if (pool.isEmpty()) return Dns.SYSTEM.lookup(hostname)
                return pool.mapNotNull { ip -> runCatching { InetAddress.getByName(ip) }.getOrNull() }
            }
        })
        val javaProxy = parseProxy(proxy)
        if (javaProxy != null) builder.proxy(javaProxy)
        val created = builder.build()
        client = created
        clientProxy = proxy
        return created
    }

    private suspend fun awaitCall(call: Call): HttpResponse = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { runCatching { call.cancel() } }
        try {
            call.execute().use { response ->
                val headers = response.headers.names().associate { it.lowercase() to (response.header(it) ?: "") }
                val bytes = response.body?.bytes() ?: ByteArray(0)
                cont.resume(HttpResponse(response.code, headers, bytes))
            }
        } catch (error: Throwable) {
            cont.resumeWithException(error)
        }
    }

    private fun parseProxy(value: String): Proxy? {
        val raw = value.trim()
        if (raw.isEmpty()) return null
        val withScheme = if (raw.contains("://")) raw else "http://$raw"
        val uri = runCatching { java.net.URI(withScheme) }.getOrNull() ?: return null
        val host = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else if (uri.scheme.equals("socks", true) || uri.scheme.equals("socks5", true)) 1080 else 8080
        val type = if (uri.scheme.lowercase().startsWith("socks")) Proxy.Type.SOCKS else Proxy.Type.HTTP
        return Proxy(type, InetSocketAddress(host, port))
    }

    override suspend fun execute(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(request.url)
        request.headers.forEach { (key, value) ->
            if (key.isNotBlank()) builder.header(key, value)
        }
        val method = request.method.uppercase()
        val bodyBytes = request.body ?: request.form?.let { Urls.encodeForm(it).toByteArray() }
        if (method == "GET" || method == "HEAD") {
            builder.method(method, null)
        } else {
            val contentType = when {
                request.form != null -> "application/x-www-form-urlencoded".toMediaType()
                request.headers["Content-Type"] != null -> request.headers.getValue("Content-Type").toMediaType()
                else -> "application/json".toMediaType()
            }
            builder.method(method, (bodyBytes ?: ByteArray(0)).toRequestBody(contentType))
        }
        val call = client().newCall(builder.build())
        call.timeout().timeout(request.timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        awaitCall(call)
    }
}
