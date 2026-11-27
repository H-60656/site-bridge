package com.asmr.player.data.remote

import com.asmr.player.data.script.ScriptTextDecoder
import com.asmr.player.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.IOException
import java.net.URI

object ScriptHttp {

    private const val MAX_ATTEMPTS = 3
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
    private val RETRY_DELAYS = longArrayOf(800L, 4_000L)

    suspend fun fetch(url: String): Result<String> = withContext(Dispatchers.IO) {
        var lastError: Throwable = IOException("字幕请求失败")
        val deadline = System.currentTimeMillis() + 24_000L
        repeat(MAX_ATTEMPTS) { attempt ->
            awaitTunnel(url, deadline)
            try {
                return@withContext Result.success(read(url))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                lastError = error
                AppLog.w(
                    "SCRIPT",
                    "字幕请求失败 host=${hostOf(url) ?: "-"} 第${attempt + 1}/$MAX_ATTEMPTS 次：${error.message}",
                )
            }
            if (attempt < MAX_ATTEMPTS - 1) delay(RETRY_DELAYS.getOrElse(attempt) { 4_000L })
        }
        Result.failure(lastError)
    }

    private suspend fun awaitTunnel(url: String, deadline: Long) {
        val host = hostOf(url) ?: return
        val remaining = TunnelGuard.remainingMs(host)
        val wait = remaining.coerceAtMost((deadline - System.currentTimeMillis()).coerceAtLeast(0L))
        if (wait <= 0L) return
        AppLog.w("SCRIPT", "字幕等待隧道恢复 host=$host ${wait}ms")
        delay(wait + 100L)
    }

    private fun read(url: String): String {
        val host = hostOf(url).orEmpty()
        val builder = Request.Builder()
            .url(EchTunnel.wrap(url))
            .header("Accept", "text/plain,*/*")
            .header("User-Agent", USER_AGENT)
        if (host.endsWith("asmrmoon.com")) {
            builder.header("Referer", "https://asmrmoon.com/")
        }
        Upstream.api.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) throw UpstreamHttpException(response.code)
            val bytes = response.body?.bytes() ?: throw IllegalStateException("字幕内容为空")
            return ScriptTextDecoder.decode(bytes, response.header("Content-Type"))
        }
    }

    private fun hostOf(url: String): String? = runCatching {
        URI(url).host?.lowercase()
    }.getOrNull()
}
