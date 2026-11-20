package com.asmr.player.data.remote

import com.asmr.player.util.AppLog
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object TunnelGuard {

    private const val THRESHOLD = 8
    private const val COOLDOWN_MS = 20_000L
    private const val PROBE_GAP_MS = 5_000L

    private class HostState {
        val consecutive = AtomicInteger()
        val blockedUntil = AtomicLong()
        val probeAt = AtomicLong()
    }

    private val states = ConcurrentHashMap<String, HostState>()

    private fun stateOf(host: String): HostState =
        states.computeIfAbsent(host) { HostState() }

    fun blocked(host: String): Boolean =
        System.currentTimeMillis() < stateOf(host).blockedUntil.get()

    fun remainingMs(host: String): Long =
        (stateOf(host).blockedUntil.get() - System.currentTimeMillis()).coerceAtLeast(0L)

    private fun allow(host: String): Boolean {
        val state = stateOf(host)
        if (!blocked(host)) return true
        val now = System.currentTimeMillis()
        val last = state.probeAt.get()
        return now - last >= PROBE_GAP_MS && state.probeAt.compareAndSet(last, now)
    }

    private fun onSuccess(host: String) {
        val state = stateOf(host)
        if (state.consecutive.getAndSet(0) >= THRESHOLD) {
            AppLog.i("NET", "隧道恢复正常，解除冷却 host=$host")
        }
        state.blockedUntil.set(0L)
        state.probeAt.set(0L)
    }

    private fun onFailure(host: String, url: String) {
        val state = stateOf(host)
        val count = state.consecutive.incrementAndGet()
        val now = System.currentTimeMillis()
        if (count >= THRESHOLD) {
            state.blockedUntil.set(now + COOLDOWN_MS)
            if (count == THRESHOLD || count % THRESHOLD == 0) {
                AppLog.e("NET", "隧道连续失败 $count 次，暂停请求 ${COOLDOWN_MS / 1000}s 后单次探测 host=$host")
            }
        } else if (count == 1 || count % 3 == 0) {
            AppLog.w("NET", "隧道请求失败 连续=$count host=$host path=${url.substringBefore('?').take(60)}")
        }
    }

    private fun isCover(url: String): Boolean =
        url.contains("api%2Fcover", true) || url.contains("api/cover", true)

    private fun upstreamHost(requestUrl: String): String? {
        val upstream = runCatching { URI(requestUrl).rawQuery }
            .getOrNull()
            ?.split('&')
            ?.firstOrNull { it.startsWith("u=") }
            ?.substringAfter('=')
            ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
            ?: return null
        return runCatching { URI(upstream).host }.getOrNull()?.lowercase()
    }

    class GuardInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val host = upstreamHost(request.url.toString())
            val tunneled = request.url.host.let { it == "127.0.0.1" || it == "localhost" } &&
                host != null && !isCover(request.url.toString())
            if (tunneled && !allow(host!!)) {
                throw IOException("隧道冷却中，跳过请求")
            }
            return try {
                val response = chain.proceed(request)
                if (tunneled && response.code < 500) onSuccess(host!!) else if (tunneled) onFailure(host!!, request.url.toString())
                response
            } catch (error: IOException) {
                if (tunneled) onFailure(host!!, request.url.toString())
                throw error
            }
        }
    }
}
