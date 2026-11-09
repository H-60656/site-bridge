package com.asmr.player.data.remote

import com.asmr.player.util.AppLog
import android.net.Uri
import okhttp3.OkHttpClient
import okhttp3.Request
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

object EchTunnel {

    private const val DEFAULT_ECH =
        "AEX+DQBB8AAgACBQtB3/bF2MkiwRKDn2FbKQD5Xovg4XyRyecJV8EQBgHQAEAAEAAQASY2xvdWRm" +
            "bGFyZS1lY2guY29tAAA="
    private const val ECH_TTL_MS = 30 * 60 * 1000L

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    @Volatile private var port = 0
    @Volatile private var echConfig = DEFAULT_ECH
    @Volatile private var fetchedAt = 0L
    @Volatile private var started = false

    /** 上次握手成功的 IP，下次优先尝试，避免每个请求都从列表第一个开始重试。 */
    @Volatile private var preferredIp: String? = null
    private const val IP_COOLDOWN_MS = 10L * 60 * 1000
    private const val MAX_RACE = 4
    private const val RACE_DEADLINE_MS = 9_000L
    private val ipFailedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val racePool = java.util.concurrent.Executors.newFixedThreadPool(8) { runnable ->
        Thread(runnable, "ech-race").apply { isDaemon = true }
    }

    private data class TunnelOpen(val ip: String, val handle: Long)

    val ready: Boolean get() = port > 0

    fun start() {
        if (started) return
        started = true
        thread(name = "ech-tunnel", isDaemon = true) {
            runCatching { boot() }
        }
    }

    private fun boot() {
        var socketServer: ServerSocket? = null
        try {
            if (!EchNative.available) return
            val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            socketServer = server
            port = server.localPort
            thread(name = "ech-config", isDaemon = true) {
                runCatching { refreshEchConfig(force = true) }
            }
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
                thread(name = "ech-conn", isDaemon = true) { runCatching { serve(socket) } }
            }
        } finally {
            // 无论 native 不可用、监听创建失败还是 accept 循环退出，都复位状态，
            // 否则隧道会永久卡在"已启动"状态、再也不会重试；同时关闭监听 socket。
            runCatching { socketServer?.close() }
            port = 0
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

    private fun refreshEchConfig(force: Boolean = false) {
        if (!force && System.currentTimeMillis() - fetchedAt < ECH_TTL_MS) return
        val endpoints = listOf("https://dns.alidns.com/resolve", "https://223.5.5.5/resolve")
        for (endpoint in endpoints) {
            val value = runCatching {
                val url = endpoint + "?name=cloudflare-ech.com&type=65"
                val request = Request.Builder()
                    .url(url)
                    .header("Accept", "application/dns-json")
                    .build()
                probeClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val body = response.body?.string().orEmpty()
                    Regex("ech\\s*=\\\\?\"?([A-Za-z0-9+/=_-]+)").find(body)?.groupValues?.get(1)
                }
            }.getOrNull()
            if (!value.isNullOrBlank()) {
                echConfig = value
                fetchedAt = System.currentTimeMillis()
                return
            }
        }
        fetchedAt = System.currentTimeMillis()
    }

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
            val path = (uri.rawPath ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
            relay(output, host, path, range)
        }
    }

    private fun keyOf(host: String, ip: String): String = "$host@$ip"

    private fun markBad(host: String, ip: String) {
        if (ipFailedAt.size > 200) ipFailedAt.clear()
        ipFailedAt[keyOf(host, ip)] = System.currentTimeMillis()
        if (preferredIp == ip) preferredIp = null
    }

    private fun orderByHealth(host: String, list: List<String>): List<String> {
        val now = System.currentTimeMillis()
        val iterator = ipFailedAt.entries.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().value >= IP_COOLDOWN_MS) iterator.remove()
        }
        return list.sortedBy { ip ->
            val failed = ipFailedAt[keyOf(host, ip)] ?: 0L
            if (now - failed < IP_COOLDOWN_MS) 1 else 0
        }
    }

    private fun healthSummary(host: String): String {
        val bad = ipFailedAt.entries
            .filter { it.key.startsWith("$host@") }
            .joinToString(",") { it.key.substringAfter('@') }
        return if (bad.isBlank()) "无失效节点" else "失效=$bad"
    }

    private fun race(host: String, path: String, ips: List<String>, range: String?): TunnelOpen? {
        if (ips.isEmpty()) return null
        val completion = java.util.concurrent.ExecutorCompletionService<TunnelOpen>(racePool)
        val winnerTaken = java.util.concurrent.atomic.AtomicBoolean(false)
        val aborted = java.util.concurrent.atomic.AtomicBoolean(false)
        ips.forEach { ip ->
            completion.submit(java.util.concurrent.Callable {
                val opened = EchNative.open(host, path, ip, echConfig, range, USER_AGENT)
                if (opened == 0L) {
                    markBad(host, ip)
                    AppLog.w("TUNNEL", "$host@$ip 打开失败：${EchNative.lastError() ?: "未知"}")
                    return@Callable TunnelOpen(ip, 0L)
                }
                val code = EchNative.status(opened)
                if (code in 502..504) {
                    AppLog.w("TUNNEL", "$host@$ip 返回 $code，换节点")
                    EchNative.close(opened)
                    return@Callable TunnelOpen(ip, 0L)
                }
                if (!winnerTaken.compareAndSet(false, true) || aborted.get()) {
                    EchNative.close(opened)
                    return@Callable TunnelOpen(ip, 0L)
                }
                ipFailedAt.remove(keyOf(host, ip))
                TunnelOpen(ip, opened)
            })
        }
        val deadline = System.currentTimeMillis() + RACE_DEADLINE_MS
        repeat(ips.size) {
            val remain = deadline - System.currentTimeMillis()
            if (remain <= 0L) {
                aborted.set(true)
                return null
            }
            val future = completion.poll(remain, TimeUnit.MILLISECONDS) ?: run {
                aborted.set(true)
                return null
            }
            val result = runCatching { future.get() }.getOrNull() ?: return@repeat
            if (result.handle != 0L) {
                AppLog.i("TUNNEL", "$host@${result.ip} 握手成功 健康表=${healthSummary(host)}")
                return result
            }
        }
        return null
    }

    private fun relay(output: OutputStream, host: String, path: String, range: String?) {
        refreshEchConfig()
        var handle = 0L
        var lastStatus = 0
        var candidates = orderByHealth(host, SeedProvider.addresses(host))
        preferredIp?.let { ip -> candidates = listOf(ip) + candidates.filter { it != ip } }
        val tried = candidates.take(MAX_RACE)
        val winner = race(host, path, tried, range)
        if (winner != null) {
            handle = winner.handle
            preferredIp = winner.ip
        } else {
            preferredIp = null
            val refreshed = orderByHealth(host, SeedProvider.refresh(host))
            val second = race(host, path, refreshed.take(MAX_RACE), range)
            if (second != null) {
                handle = second.handle
                preferredIp = second.ip
            }
        }
        if (handle == 0L) {
            AppLog.e("TUNNEL", "$host 隧道全部失败，尝试 ${tried.size + MAX_RACE} 个节点 健康表=${healthSummary(host)}")
            writeStatus(output, 502, "Bad Gateway")
            return
        }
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
            if (chunked) {
                relayChunked(handle, output, buffer)
            } else {
                while (true) {
                    val n = EchNative.read(handle, buffer)
                    if (n <= 0) break
                    output.write(buffer, 0, n)
                }
            }
            output.flush()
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
