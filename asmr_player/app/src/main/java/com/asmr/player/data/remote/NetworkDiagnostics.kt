package com.asmr.player.data.remote

import com.asmr.player.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

object NetworkDiagnostics {

    private const val TIMEOUT_MS = 2500

    suspend fun probe(): String = withContext(Dispatchers.IO) {
        val seeds = SeedProvider.addresses(Upstream.API_HOST).ifEmpty { Upstream.seedAddresses }
        val results = coroutineScope {
            seeds.map { ip ->
                async { ip to reachable(ip) }
            }.map { it.await() }
        }
        val ok = results.filter { it.second }.map { it.first }
        val bad = results.filterNot { it.second }.map { it.first }
        val tunnel = if (TunnelGuard.blocked(Upstream.API_HOST)) "冷却中" else "可尝试"
        val text = "节点 ${ok.size}/${results.size} 可连；隧道=$tunnel；可达=${ok.joinToString(",").ifBlank { "无" }}；不可达=${bad.joinToString(",").ifBlank { "无" }}"
        AppLog.w("NET", "诊断 $text")
        text
    }

    private fun reachable(ip: String): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(ip, 443), TIMEOUT_MS)
            true
        }
    }.getOrDefault(false)
}
