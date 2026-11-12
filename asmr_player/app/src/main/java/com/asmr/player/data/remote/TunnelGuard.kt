package com.asmr.player.data.remote

import com.asmr.player.util.AppLog
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object TunnelGuard {

    private const val THRESHOLD = 8
    private const val COOLDOWN_MS = 20_000L
    private const val PROBE_GAP_MS = 5_000L

    private val consecutive = AtomicInteger()
    private val blockedUntil = AtomicLong()
    private val probeAt = AtomicLong()

    val blocked: Boolean
        get() = System.currentTimeMillis() < blockedUntil.get()

    fun allow(): Boolean {
        if (!blocked) return true
        val now = System.currentTimeMillis()
        val last = probeAt.get()
        return now - last >= PROBE_GAP_MS && probeAt.compareAndSet(last, now)
    }

    fun onSuccess() {
        hardReset()
    }

    fun onFailure(url: String) {
        val count = consecutive.incrementAndGet()
        val now = System.currentTimeMillis()
        if (count >= THRESHOLD) {
            blockedUntil.set(now + COOLDOWN_MS)
            if (count == THRESHOLD || count % THRESHOLD == 0) {
                AppLog.e("NET", "隧道连续失败 $count 次，暂停请求 ${COOLDOWN_MS / 1000}s 后单次探测")
            }
        } else if (count == 1 || count % 3 == 0) {
            AppLog.w("NET", "隧道请求失败 连续=$count host=${url.substringBefore('?').take(60)}")
        }
    }

    private fun hardReset() {
        if (consecutive.getAndSet(0) >= THRESHOLD) {
            AppLog.i("NET", "隧道恢复正常，解除冷却")
        }
        blockedUntil.set(0L)
        probeAt.set(0L)
    }

    private fun isCover(url: String): Boolean =
        url.contains("api%2Fcover", true) || url.contains("api/cover", true)

    class GuardInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val tunneled = request.url.host.let { it == "127.0.0.1" || it == "localhost" } &&
                !isCover(request.url.toString())
            if (tunneled && !allow()) {
                throw IOException("隧道冷却中，跳过请求")
            }
            return try {
                val response = chain.proceed(request)
                if (tunneled && response.code < 500) onSuccess() else if (tunneled) onFailure(request.url.toString())
                response
            } catch (error: IOException) {
                if (tunneled) onFailure(request.url.toString())
                throw error
            }
        }
    }
}
