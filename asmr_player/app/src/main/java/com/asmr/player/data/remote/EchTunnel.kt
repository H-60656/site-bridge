package com.asmr.player.data.remote

import com.asmr.player.util.AppLog
import android.net.Uri
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

enum class EchState { STARTING, READY, UNAVAILABLE }

data class TunnelProbeNode(
    val ip: String,
    val handshake: Boolean,
    val status: Int,
    val error: String,
)

data class TunnelProbe(
    val nodes: List<TunnelProbeNode>,
    val dynamicEch: Boolean,
)

object EchTunnel {

    private const val DEFAULT_ECH =
        "AIr+DQBBhwAgACDHW0Uo52WA94A2PEG4WCdKTMZvmvzD9BZoMdJNs7uBWgAEAAEAAQASY2xvdWRm" +
            "bGFyZS1lY2guY29tAAD+DQBBJwAgACAZ1l4vgxH5KQ2ZGYirnzoqq4Wsbon+cMPxUiWIpGVuRQAE" +
            "AAEAAQASY2xvdWRmbGFyZS1lY2guY29tAAA="
    private const val ECH_MISS_TTL_MS = 20 * 1000L

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(EchState.STARTING)
    val state: StateFlow<EchState> = _state.asStateFlow()
    @Volatile private var port = 0
    private val echByHost = java.util.concurrent.ConcurrentHashMap<String, EchEntry>()
    private val echLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val echMissAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var started = false

    private val preferredByHost = java.util.concurrent.ConcurrentHashMap<String, String>()
    private const val IP_COOLDOWN_MS = 10L * 60 * 1000
    private const val MAX_OPEN = 3
    private const val OPEN_GAP_MS = 120L
    private const val OPEN_START_GAP_MS = 200L
    private const val SOFT_COOLDOWN_MS = 60L * 1000
    private const val RETRY_GAP_MS = 350L
    private const val SEED_REFRESH_GAP_MS = 30_000L
    private val ipFailedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val ipSoftBadAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val openGate = java.util.concurrent.Semaphore(1)
    private val apiRequestGate = java.util.concurrent.Semaphore(1)
    private val openStartLock = Any()
    private var lastOpenAt = 0L
    private val connPool = java.util.concurrent.Executors.newFixedThreadPool(8) { runnable ->
        Thread(runnable, "ech-conn").apply { isDaemon = true }
    }

    private data class TunnelOpen(val ip: String, val handle: Long, val status: Int = 200)

    private data class EchEntry(val value: String, val at: Long, val ttlMs: Long)

    val ready: Boolean get() = port > 0
    val localPort: Int get() = port

    fun start() {
        if (started) return
        started = true
        _state.value = EchState.STARTING
        thread(name = "ech-tunnel", isDaemon = true) {
            runCatching { boot() }
        }
    }

    private fun boot() {
        var socketServer: ServerSocket? = null
        try {
            if (!EchNative.available) {
                _state.value = EchState.UNAVAILABLE
                return
            }
            val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            socketServer = server
            port = server.localPort
            _state.value = EchState.READY
            prefetch(Upstream.API_HOST)
            prefetch(Upstream.MEDIA_HOST)
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (error: Throwable) {
                    if (server.isClosed) null
                    else {
                        AppLog.w("TUNNEL", "accept 失败，200ms 后重试：${error.message}")
                        Thread.sleep(200L)
                        null
                    }
                }
                if (socket == null) continue
                connPool.execute { runCatching { serve(socket) } }
            }
        } finally {
            // 无论 native 不可用、监听创建失败还是 accept 循环退出，都复位状态，
            // 否则隧道会永久卡在"已启动"状态、再也不会重试；同时关闭监听 socket。
            runCatching { socketServer?.close() }
            port = 0
            _state.value = EchState.UNAVAILABLE
            started = false
        }
    }

    fun wrap(url: String): String {
        if (!ready || !shouldTunnel(url)) return url
        // URLEncoder 把空格编码成 '+'，但 relay 用 Uri.getQueryParameter 读取时不会把 '+' 还原成空格，
        // 会把含字面空格的 URL 破坏掉；统一换成 %20。
        return "http://127.0.0.1:$port/fetch?u=" +
            URLEncoder.encode(url, "UTF-8").replace("+", "%20")
    }

    private fun shouldTunnel(url: String): Boolean = runCatching {
        val host = URI(url).host ?: return@runCatching false
        host.endsWith(".asmr.one") || host.contains("niptan")
    }.getOrDefault(false)

    private fun serve(socket: Socket) {
        socket.use {
            it.soTimeout = 30_000
            val input = BufferedInputStream(it.getInputStream())
            val output = it.getOutputStream()
            val requestLine = readLine(input)
            if (requestLine.isNullOrBlank()) return
            val target = requestLine.split(" ").getOrNull(1) ?: return
            var range: String? = null
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    range = line.substringAfter(':').trim()
                }
            }
            val upstream = Uri.parse("http://local$target").getQueryParameter("u")
            if (upstream.isNullOrBlank()) {
                writeStatus(output, 400, "Bad Request")
                return
            }
            val uri = runCatching { URI(upstream) }.getOrNull()
            if (uri?.host.isNullOrBlank()) {
                writeStatus(output, 400, "Bad Request")
                return
            }
            val host = uri.host
            if (!host.endsWith(".asmr.one") && !host.contains("niptan")) {
                writeStatus(output, 403, "Forbidden")
                return
            }
            val path = (uri.rawPath ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
            relay(output, host, path, range)
        }
    }

    private fun keyOf(host: String, ip: String): String = "$host@$ip"

    fun probe(host: String): TunnelProbe {
        if (!EchNative.available) return TunnelProbe(emptyList(), false)
        val ech = echConfigFor(host)
        val dynamic = echByHost[host]?.value == ech
        val ips = SeedProvider.addresses(host)
            .ifEmpty { SeedProvider.refreshThrottled(host) }
            .take(MAX_OPEN)
        val nodes = ips.map { ip ->
            awaitOpenSlot()
            openGate.acquire()
            val handle = try {
                EchNative.open(host, "/api/works?page=1", ip, ech, null, USER_AGENT)
            } finally {
                openGate.release()
            }
            if (handle == 0L) {
                TunnelProbeNode(ip, false, 0, EchNative.lastError() ?: "未知错误")
            } else {
                val status = runCatching { EchNative.status(handle) }.getOrDefault(0)
                runCatching { EchNative.close(handle) }
                TunnelProbeNode(ip, true, status, if (status in 200..299) "" else "HTTP $status")
            }
        }
        return TunnelProbe(nodes, dynamic)
    }

    private fun markBad(host: String, ip: String) {
        if (ipFailedAt.size > 200) ipFailedAt.clear()
        ipFailedAt[keyOf(host, ip)] = System.currentTimeMillis()
        if (preferredByHost[host] == ip) preferredByHost.remove(host)
    }

    private fun orderByHealth(host: String, list: List<String>): List<String> {
        val now = System.currentTimeMillis()
        val iterator = ipFailedAt.entries.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().value >= IP_COOLDOWN_MS) iterator.remove()
        }
        val softIterator = ipSoftBadAt.entries.iterator()
        while (softIterator.hasNext()) {
            if (now - softIterator.next().value >= SOFT_COOLDOWN_MS) softIterator.remove()
        }
        return list.sortedBy { ip ->
            when {
                now - (ipFailedAt[keyOf(host, ip)] ?: 0L) < IP_COOLDOWN_MS -> 2
                now - (ipSoftBadAt[keyOf(host, ip)] ?: 0L) < SOFT_COOLDOWN_MS -> 1
                else -> 0
            }
        }
    }

    private fun markSoftBad(host: String, ip: String) {
        if (ipSoftBadAt.size > 200) ipSoftBadAt.clear()
        ipSoftBadAt[keyOf(host, ip)] = System.currentTimeMillis()
    }

    private fun healthSummary(host: String): String {
        val bad = ipFailedAt.entries
            .filter { it.key.startsWith("$host@") }
            .joinToString(",") { it.key.substringAfter('@') }
        val soft = ipSoftBadAt.entries
            .filter { it.key.startsWith("$host@") }
            .joinToString(",") { it.key.substringAfter('@') }
        return buildString {
            append(if (bad.isBlank()) "无失效节点" else "失效=$bad")
            if (soft.isNotBlank()) append(" 软失效=$soft")
        }
    }

    private fun prefetch(host: String) {
        thread(name = "ech-prefetch", isDaemon = true) {
            runCatching { echConfigFor(host) }
        }
    }

    private fun echConfigFor(host: String): String = synchronized(echLocks.computeIfAbsent(host) { Any() }) {
        val now = System.currentTimeMillis()
        echByHost[host]?.let { if (now - it.at < it.ttlMs) return it.value }
        if (now - (echMissAt[host] ?: 0L) < ECH_MISS_TTL_MS) return DEFAULT_ECH
        val fetched = fetchEchForHost(host)
        if (fetched != null) {
            echByHost[host] = EchEntry(fetched.first, now, fetched.second)
            echMissAt.remove(host)
            AppLog.i("TUNNEL", "$host ECH 配置来自 HTTPS 记录（TTL ${fetched.second / 1000}s）")
            return fetched.first
        }
        echMissAt[host] = now
        AppLog.w("TUNNEL", "$host 没有可用的 ECH 记录，先用内置配置")
        DEFAULT_ECH
    }

    private fun fetchEchForHost(host: String): Pair<String, Long>? {
        for (endpoint in listOf("https://223.5.5.5/resolve", "https://dns.alidns.com/resolve")) {
            val value = runCatching {
                val url = endpoint + "?name=$host&type=65"
                val request = Request.Builder()
                    .url(url)
                    .header("Accept", "application/dns-json")
                    .build()
                probeClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val body = response.body?.string().orEmpty()
                    val answers = JSONObject(body).optJSONArray("Answer")
                    val record = (0 until (answers?.length() ?: 0))
                        .mapNotNull { answers?.optJSONObject(it) }
                        .firstOrNull { it.optString("data").contains("ech=") }
                    val ech = record?.optString("data")
                        ?.let { Regex("ech\\s*=\\\\?\"?([A-Za-z0-9+/=_-]+)").find(it)?.groupValues?.get(1) }
                    val ttl = record?.optLong("TTL")?.takeIf { it > 0 } ?: 300L
                    if (ech.isNullOrBlank()) null else ech to (ttl * 1000).coerceIn(120_000L, 600_000L)
                }
            }.getOrNull()
            if (value != null) return value
        }
        return null
    }

    private fun awaitOpenSlot() {
        synchronized(openStartLock) {
            val wait = OPEN_START_GAP_MS - (System.currentTimeMillis() - lastOpenAt)
            if (wait > 0) Thread.sleep(wait)
            lastOpenAt = System.currentTimeMillis()
        }
    }

    private fun openOne(host: String, path: String, ip: String, range: String?, ech: String): TunnelOpen? {
        awaitOpenSlot()
        openGate.acquire()
        val opened = try {
            EchNative.open(host, path, ip, ech, range, USER_AGENT)
        } finally {
            openGate.release()
        }
        if (opened == 0L) {
            val error = EchNative.lastError() ?: "未知"
            if (error.contains("ECH_REJECTED") || error.contains("tls handshake")) {
                echByHost.remove(host)
                echMissAt.remove(host)
                markSoftBad(host, ip)
            } else if (error.startsWith("connect ")) {
                markBad(host, ip)
                SeedProvider.refreshAsync(host, SEED_REFRESH_GAP_MS)
            } else {
                markSoftBad(host, ip)
            }
            AppLog.w("TUNNEL", "$host@$ip 打开失败：$error")
            return null
        }
        val code = EchNative.status(opened)
        if (code in 502..504) {
            markSoftBad(host, ip)
            AppLog.w("TUNNEL", "$host@$ip 上游返回 $code，直接回传")
            return TunnelOpen(ip, opened, code)
        }
        ipFailedAt.remove(keyOf(host, ip))
        ipSoftBadAt.remove(keyOf(host, ip))
        return TunnelOpen(ip, opened)
    }

    private fun openSequential(host: String, path: String, ips: List<String>, range: String?, ech: String): TunnelOpen? {
        for ((index, ip) in ips.withIndex()) {
            if (index > 0) Thread.sleep(OPEN_GAP_MS)
            val opened = openOne(host, path, ip, range, ech) ?: continue
            if (opened.status in 502..504) return opened
            AppLog.i("TUNNEL", "$host@$ip 握手成功 健康表=${healthSummary(host)}")
            return opened
        }
        return null
    }

    private fun relay(output: OutputStream, host: String, path: String, range: String?) {
        if (!host.endsWith(".asmr.one") || path.startsWith("/api/media/stream")) {
            relayInner(output, host, path, range)
            return
        }
        apiRequestGate.acquire()
        try {
            relayInner(output, host, path, range)
        } finally {
            apiRequestGate.release()
        }
    }

    private fun relayInner(output: OutputStream, host: String, path: String, range: String?) {
        val ech = echConfigFor(host)
        var refreshedAttempts = 0
        var triedCount = 0
        val reused = preferredByHost[host]?.let { ip ->
            val first = openOne(host, path, ip, range, ech)
            if (first != null) {
                AppLog.i("TUNNEL", "$host@$ip 复用节点成功")
                return@let first
            }
            Thread.sleep(RETRY_GAP_MS)
            val second = openOne(host, path, ip, range, ech)
            if (second != null) {
                AppLog.i("TUNNEL", "$host@$ip 复用重试成功")
                second
            } else {
                preferredByHost.remove(host)
                null
            }
        }
        var winner = reused
        if (winner == null) {
            val tried = orderByHealth(host, SeedProvider.addresses(host)).take(MAX_OPEN)
            triedCount = tried.size
            winner = openSequential(host, path, tried, range, ech)
            if (winner == null) {
                val refreshed = orderByHealth(host, SeedProvider.refreshThrottled(host))
                val secondTry = refreshed.take(MAX_OPEN)
                refreshedAttempts = secondTry.size
                winner = openSequential(host, path, secondTry, range, ech)
            }
        }
        if (winner == null) {
            AppLog.e("TUNNEL", "$host 隧道全部失败，尝试 ${triedCount + refreshedAttempts} 个节点 健康表=${healthSummary(host)}")
            writeStatus(output, 502, "Bad Gateway")
            return
        }
        if (winner.status !in 502..504) preferredByHost[host] = winner.ip
        val handle = winner.handle
        var lastStatus = 0
        try {
            val status = EchNative.status(handle).takeIf { it > 0 } ?: 502
            lastStatus = status
            val headers = buildString {
                append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
                append("Content-Type: ")
                    .append(EchNative.header(handle, "content-type") ?: "application/octet-stream")
                    .append("\r\n")
                EchNative.header(handle, "content-range")?.let {
                    append("Content-Range: ").append(it).append("\r\n")
                }
                // 3xx 的 Location 必须透传，否则 Upstream.followRedirects(true) 经隧道时不生效；
                // EchNative.header 会用 header_value() 在原始响应头里兜底扫描任意头名。
                EchNative.header(handle, "location")?.let {
                    append("Location: ").append(it).append("\r\n")
                }
                val transferEncoding = EchNative.header(handle, "transfer-encoding")
                val length = EchNative.header(handle, "content-length")
                if (transferEncoding == null && !length.isNullOrBlank()) {
                    append("Content-Length: ").append(length).append("\r\n")
                }
                append("Accept-Ranges: bytes\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(headers.toByteArray())
            output.flush()

            val chunked = EchNative.header(handle, "transfer-encoding")?.contains("chunked", true) == true
            val buffer = ByteArray(32 * 1024)
            var written = 0L
            if (chunked) {
                relayChunked(handle, output, buffer)
            } else {
                while (true) {
                    val n = EchNative.read(handle, buffer)
                    if (n <= 0) break
                    output.write(buffer, 0, n)
                    written += n
                }
            }
            output.flush()
            val expected = EchNative.header(handle, "content-length")?.toLongOrNull()
            if (expected != null && written < expected) {
                AppLog.w("TUNNEL", "$host@${winner.ip} 响应体不完整 $written/$expected")
                markSoftBad(host, winner.ip)
            }
            if (lastStatus >= 400) return
        } finally {
            EchNative.close(handle)
        }
    }

    private fun relayChunked(handle: Long, output: OutputStream, buffer: ByteArray) {
        val stream = NativeInputStream(handle, buffer)
        while (true) {
            val sizeLine = readAsciiLine(stream) ?: return
            val size = sizeLine.substringBefore(';').trim().toLongOrNull(16) ?: return
            if (size == 0L) {
                readAsciiLine(stream)
                return
            }
            var remaining = size
            while (remaining > 0) {
                val n = stream.readChunk(remaining.coerceAtMost(8192L).toInt())
                if (n <= 0) return
                output.write(stream.lastChunk, 0, n)
                remaining -= n
            }
            readAsciiLine(stream)
        }
    }

    private fun readAsciiLine(stream: NativeInputStream): String? {
        val builder = StringBuilder()
        while (true) {
            val value = stream.readByte()
            if (value < 0) return null
            val ch = value.toChar()
            if (ch == '\n') return builder.toString().trimEnd('\r')
            if (builder.length > 1024) return null
            builder.append(ch)
        }
    }

    private class NativeInputStream(
        private val handle: Long,
        private val buffer: ByteArray,
    ) {
        var lastChunk = ByteArray(0)
            private set
        private var offset = 0
        private var available = 0

        /** 读单个字节（用于 chunked 长度行），复用缓冲区避免逐字节分配。 */
        fun readByte(): Int {
            if (available == 0) {
                available = EchNative.read(handle, buffer)
                offset = 0
                if (available <= 0) return -1
            }
            val value = buffer[offset].toInt() and 0xFF
            offset++
            available--
            return value
        }

        fun readChunk(max: Int): Int {
            if (available == 0) {
                available = EchNative.read(handle, buffer)
                offset = 0
                if (available <= 0) return -1
            }
            val take = minOf(max, available)
            if (lastChunk.size != take) lastChunk = ByteArray(take)
            System.arraycopy(buffer, offset, lastChunk, 0, take)
            offset += take
            available -= take
            return take
        }
    }

    private fun writeStatus(output: OutputStream, code: Int, text: String) {
        output.write(
            ("HTTP/1.1 $code $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                .toByteArray(),
        )
        output.flush()
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        301, 302 -> "Found"
        304 -> "Not Modified"
        400 -> "Bad Request"
        403 -> "Forbidden"
        404 -> "Not Found"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        else -> "OK"
    }

    private fun readLine(input: InputStream): String? {
        val builder = StringBuilder()
        while (true) {
            val value = input.read()
            if (value < 0) return if (builder.isEmpty()) null else builder.toString()
            val ch = value.toChar()
            if (ch == '\n') return builder.toString().trimEnd('\r')
            if (builder.length > 4096) return null
            builder.append(ch)
        }
    }

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
}
