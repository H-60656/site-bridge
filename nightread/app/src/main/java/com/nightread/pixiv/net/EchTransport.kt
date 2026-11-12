package com.nightread.pixiv.net

import com.nightread.pixiv.core.AppSettings
import com.nightread.pixiv.core.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.URI

class EchTransport(
    private val settings: AppSettings,
    private val doh: Doh,
    private val health: EndpointHealth,
) : Transport {

    private data class Outcome(
        val response: HttpResponse?,
        val endpoint: EndpointHealth.Endpoint?,
        val config: ByteArray?,
        val rejected: Boolean,
        val error: String,
    )

    override suspend fun execute(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
        perform(request)
    }

    private suspend fun perform(request: HttpRequest): HttpResponse {
        if (!EchNative.available) throw HttpException("内置连接层未加载：${EchNative.errorText}")
        val uri = URI(request.url)
        val host = uri.host ?: throw HttpException("非法地址 ${request.url}")
        val port = if (uri.port > 0) uri.port else if (uri.scheme == "http") 80 else 443
        if (port != 443) throw HttpException("内置连接层仅支持 443 端口")

        var options = if (settings.echEnabled) {
            runCatching { doh.echOptions(host) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val pool = Pools.known(host)
        val candidates = buildList {
            if (options.isNotEmpty()) Pools.cloudflare.forEach { add(EndpointHealth.Endpoint(it, true)) }
            pool.forEach { add(EndpointHealth.Endpoint(it, false)) }
            Pools.cloudflare.forEach { add(EndpointHealth.Endpoint(it, false)) }
            if (pool.isEmpty()) {
                runCatching { doh.resolve(host) }.getOrNull()
                    ?.forEach { add(EndpointHealth.Endpoint(it, false)) }
            }
        }.distinct().let { health.rank(host, it) }

        if (candidates.isEmpty()) throw HttpException("无法解析 $host")

        val raw = RawHttp.build(request, host)
        val deadline = System.currentTimeMillis() + 18_000
        var lastError = ""
        var round = 0
        while (round < 2) {
            val outcome = attemptRound(host, port, raw, candidates, options, deadline, request)
            if (outcome.response != null && outcome.endpoint != null) {
                health.markOk(host, outcome.endpoint)
                outcome.config?.let { doh.saveVerified(it, host) }
                settings.lastGoodEndpoint = "${outcome.endpoint.ip}${if (outcome.endpoint.ech) "|1" else "|0"}"
                Logx.i("Ech", "命中 ${outcome.endpoint.ip}${if (outcome.config != null) "(ECH)" else ""}: ${outcome.response.code}")
                return outcome.response
            }
            lastError = outcome.error
            if (!outcome.rejected || round > 0 || options.isEmpty()) break
            round++
            val harvested = EchNative.takeRetryEch(host)
            if (harvested != null && doh.acceptRetryConfig(harvested, host)) {
                Logx.w("Ech", "边缘拒答中取回新 ECH 配置，跳过 DoH 直接重试 $host")
                options = listOf(harvested)
                continue
            }
            Logx.w("Ech", "ECH 配置被边缘拒绝，重新拉取 $host 的配置候选后重试")
            doh.invalidateEch(host)
            options = runCatching { doh.echOptions(host, force = true) }.getOrDefault(emptyList())
            if (options.isEmpty() || doh.lastFromFallback) {
                Logx.w("Ech", "没有新配置可用（仅剩兜底值），本轮直接判失败")
                break
            }
        }
        if (settings.compatTls) {
            val compat = compatAttempt(host, port, raw, candidates, System.currentTimeMillis() + 8_000, request)
            if (compat != null) return compat
            lastError += "；兼容连接也未命中"
        }
        throw HttpException("内置连接层请求失败（$lastError）")
    }

    private fun compatAttempt(
        host: String,
        port: Int,
        raw: ByteArray,
        candidates: List<EndpointHealth.Endpoint>,
        deadline: Long,
        request: HttpRequest,
    ): HttpResponse? {
        for (candidate in candidates.filter { !it.ech }.take(4)) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            val response = EchNative.request(
                ip = candidate.ip,
                port = port,
                sni = host,
                host = host,
                ech = null,
                raw = raw,
                timeoutMs = minOf(8_000, request.timeoutMs, remaining.toInt().coerceAtLeast(1_000)),
                noSni = true,
                insecure = true,
            )
            val body = response.body
            if (body != null) {
                val parsed = RawHttp.parse(body)
                health.markOk(host, candidate)
                settings.lastGoodEndpoint = "${candidate.ip}|2"
                Logx.i("Ech", "兼容连接命中 ${candidate.ip}: ${parsed.code}")
                return parsed
            }
            Logx.w("Ech", "兼容连接未命中 ${candidate.ip}: ${response.message}")
        }
        Logx.w("Ech", "兼容连接全部候选未命中 $host")
        return null
    }

    private suspend fun attemptRound(
        host: String,
        port: Int,
        raw: ByteArray,
        candidates: List<EndpointHealth.Endpoint>,
        options: List<ByteArray>,
        deadline: Long,
        request: HttpRequest,
    ): Outcome {
        var lastError = ""
        var rejectedAny = false
        for (candidate in candidates.take(6)) {
            if (System.currentTimeMillis() > deadline) {
                lastError += "（超时放弃剩余候选）"
                break
            }
            if (candidate.ech && options.isEmpty()) continue
            val configs: List<ByteArray?> = if (candidate.ech) options.take(3) else listOf(null)
            var lastCode = 0
            for (config in configs) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                val response = EchNative.request(
                    ip = candidate.ip,
                    port = port,
                    sni = host,
                    host = host,
                    ech = config,
                    raw = raw,
                    timeoutMs = minOf(
                        if (candidate.ech) 5_000 else 8_000,
                        request.timeoutMs,
                        remaining.toInt().coerceAtLeast(1_000),
                    ),
                )
                val body = response.body
                if (body != null) {
                    val parsed = RawHttp.parse(body)
                    if (parsed.code == 403 && candidate.ech) {
                        lastError = "${candidate.ip}: 边缘未路由到 Pixiv（403）"
                        Logx.w("Ech", "候选 403 ${candidate.ip}(ECH)，视为配置不匹配")
                        lastCode = 403
                        rejectedAny = true
                        break
                    }
                    return Outcome(parsed, candidate, config, false, "")
                }
                lastError = "${candidate.ip}: ${response.message}"
                lastCode = response.code
                val rejected = candidate.ech && config != null && (response.code == 1 || response.code == 3)
                if (rejected) rejectedAny = true
                if (rejected) break
            }
            health.markFail(host, candidate, hard = lastCode == 2 || lastCode == 5)
        }
        return Outcome(null, null, null, rejectedAny, lastError)
    }
}

object RawHttp {

    fun build(request: HttpRequest, host: String): ByteArray {
        val uri = URI(request.url)
        val path = (if (uri.rawPath.isNullOrEmpty()) "/" else uri.rawPath) +
            (uri.rawQuery?.let { "?$it" } ?: "")
        val body = request.body ?: request.form?.let { Urls.encodeForm(it).toByteArray() }
        val builder = StringBuilder()
        builder.append(request.method.uppercase()).append(' ').append(path).append(" HTTP/1.1\r\n")
        builder.append("Host: ").append(host).append("\r\n")
        var hasContentLength = false
        request.headers.forEach { (key, value) ->
            if (key.equals("Host", true)) return@forEach
            if (key.equals("Content-Length", true)) hasContentLength = true
            builder.append(key).append(": ").append(value).append("\r\n")
        }
        if (!request.headers.keys.any { it.equals("Content-Type", true) }) {
            if (request.form != null) {
                builder.append("Content-Type: application/x-www-form-urlencoded\r\n")
            } else if (body != null) {
                builder.append("Content-Type: application/json\r\n")
            }
        }
        if (!request.headers.keys.any { it.equals("Accept-Encoding", true) }) {
            builder.append("Accept-Encoding: identity\r\n")
        }
        if (!request.headers.keys.any { it.equals("Connection", true) }) {
            builder.append("Connection: keep-alive\r\n")
        }
        if (body != null && body.isNotEmpty() && !hasContentLength) {
            builder.append("Content-Length: ").append(body.size).append("\r\n")
        }
        builder.append("\r\n")
        val head = builder.toString().toByteArray(Charsets.UTF_8)
        return if (body == null || body.isEmpty()) head else head + body
    }

    fun parse(raw: ByteArray): HttpResponse {
        val headerEnd = findByRaw(raw, "\r\n\r\n".toByteArray())
        if (headerEnd < 0) throw HttpException("响应格式异常")
        val headText = String(raw, 0, headerEnd, Charsets.ISO_8859_1)
        val lines = headText.split("\r\n")
        val statusLine = lines.firstOrNull() ?: throw HttpException("响应为空")
        val code = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: throw HttpException("状态行异常: $statusLine")
        val headers = mutableMapOf<String, String>()
        lines.drop(1).forEach { line ->
            val idx = line.indexOf(':')
            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
        }
        var body = raw.copyOfRange(headerEnd + 4, raw.size)
        if (headers["transfer-encoding"]?.contains("chunked", true) == true) {
            body = decodeChunked(body)
        }
        return HttpResponse(code, headers, body)
    }

    private fun findByRaw(data: ByteArray, pattern: ByteArray): Int {
        if (pattern.isEmpty() || data.size < pattern.size) return -1
        for (i in 0..(data.size - pattern.size)) {
            var matched = true
            for (j in pattern.indices) {
                if (data[i + j] != pattern[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return i
        }
        return -1
    }

    private fun decodeChunked(data: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        var index = 0
        while (index < data.size) {
            var lineEnd = index
            while (lineEnd + 1 < data.size && !(data[lineEnd] == 13.toByte() && data[lineEnd + 1] == 10.toByte())) {
                lineEnd++
            }
            if (lineEnd + 1 >= data.size) break
            val sizeText = String(data, index, lineEnd - index, Charsets.ISO_8859_1).trim().substringBefore(';')
            val size = sizeText.toIntOrNull(16) ?: break
            val start = lineEnd + 2
            if (size == 0) break
            val end = minOf(start + size, data.size)
            output.write(data, start, end - start)
            index = end + 2
        }
        return output.toByteArray()
    }
}
