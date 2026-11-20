package com.nightread.pixiv.net

import com.nightread.pixiv.core.AppSettings
import com.nightread.pixiv.core.Logx
import com.nightread.pixiv.net.EchNative
import com.nightread.pixiv.core.NetMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

class Router(
    private val settings: AppSettings,
    private val direct: Transport,
    private val iface: Transport,
) : Transport {

    override suspend fun execute(request: HttpRequest): HttpResponse = coroutineScope {
        when (settings.netMode) {
            NetMode.DIRECT -> tryDirect(request)
            NetMode.INTERFACE -> tryInterface(request)
            NetMode.AUTO -> if (EchNative.available) race(request) else tryDirect(request)
        }
    }

    private suspend fun tryDirect(request: HttpRequest): HttpResponse =
        runCatching { direct.execute(request) }.getOrElse {
            // runCatching 会把 CancellationException 也接住；不重抛会破坏结构化取消
            // （race() 里 cancel 掉的那一路会继续跑到底，还把自己的失败写进日志）。
            if (it is CancellationException) throw it
            Logx.w("Router", "直连失败：${request.url.take(100)}", it)
            throwHttp("直连通道失败", it)
        }

    private suspend fun tryInterface(request: HttpRequest): HttpResponse =
        runCatching { iface.execute(request) }.getOrElse {
            if (it is CancellationException) throw it
            throwHttp("内置连接层失败", it)
        }

    private suspend fun throwHttp(prefix: String, error: Throwable): HttpResponse {
        throw HttpException("$prefix：${error.message ?: error.javaClass.simpleName}")
    }

    private suspend fun race(request: HttpRequest): HttpResponse = coroutineScope {
        val results = Channel<Result<HttpResponse>>(2)
        val startedAt = System.currentTimeMillis()
        val directJob = launch {
            val began = System.currentTimeMillis()
            val budget = minOf(request.timeoutMs.toLong(), DIRECT_BUDGET)
            val result = runCatching { withTimeout(budget) { direct.execute(request) } }
            result.onSuccess { Logx.i("Router", "直连成功 ${System.currentTimeMillis() - began}ms：${request.url.take(100)}") }
                .onFailure { Logx.w("Router", "直连失败 ${System.currentTimeMillis() - began}ms：${request.url.take(100)}", it) }
            results.send(result)
        }
        val ifaceJob = launch {
            val began = System.currentTimeMillis()
            val result = runCatching { iface.execute(request) }
            result.onSuccess { Logx.i("Router", "内置成功 ${System.currentTimeMillis() - began}ms：${request.url.take(100)}") }
                .onFailure { Logx.w("Router", "内置失败 ${System.currentTimeMillis() - began}ms：${request.url.take(100)}", it) }
            results.send(result)
        }
        var response: HttpResponse? = null
        var error: Throwable? = null
        var attempts = 0
        while (response == null && attempts < 2) {
            val result = if (attempts == 0) {
                results.receive()
            } else {
                withTimeoutOrNull(FAIL_GRACE) { results.receive() }
            }
            if (result == null) {
                Logx.w("Router", "首路失败后等待另一路超时 ${System.currentTimeMillis() - startedAt}ms：${request.url.take(100)}")
                break
            }
            Logx.i("Router", "首个结果 ${System.currentTimeMillis() - startedAt}ms 成功=${result.isSuccess}")
            attempts++
            if (result.isSuccess) {
                response = result.getOrNull()
            } else {
                error = result.exceptionOrNull()
            }
        }
        directJob.cancel()
        ifaceJob.cancel()
        response ?: throw HttpException(
            "两个通道都失败：直连/内置连接层均无响应${hint()}",
            0,
            error?.message,
        )
    }

    private companion object {
        // 直连先发、内置层延迟 120ms 赛跑，谁先成功用谁；这里只给直连一个兜底上限，
        // 不能压到 2.5s —— 弱网下直连本来就慢，压太紧会让"直连先发"变成每次请求都白等一轮。
        const val DIRECT_BUDGET = 10_000L
        const val FAIL_GRACE = 5_000L
    }

    private fun hint(): String =
        if (settings.proxyUrl.isBlank()) "（当前网络可能阻断 ECH/SNI，可在设置中填写代理）" else ""
}
