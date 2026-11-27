package com.asmr.player.data.remote

import com.asmr.player.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

data class ProbeResult(
    val usable: Int,
    val total: Int,
    val tcpReachable: Int,
    val tunnel: String,
    val text: String,
) {
    val healthy: Boolean get() = usable > 0
}

object NetworkDiagnostics {

    private const val TIMEOUT_MS = 2500

    suspend fun probe(): String = diagnose().text

    suspend fun diagnose(): ProbeResult = withContext(Dispatchers.IO) {
        val seeds = SeedProvider.addresses(Upstream.API_HOST).ifEmpty { Upstream.seedAddresses }
        val results = coroutineScope {
            seeds.map { ip ->
                async { ip to reachable(ip) }
            }.map { it.await() }
        }
        val ok = results.filter { it.second }.map { it.first }
        val probe = EchTunnel.probe(Upstream.API_HOST)
        val usable = probe.nodes.filter { it.handshake && it.status in 200..299 }
        val failed = probe.nodes.filterNot { it.handshake && it.status in 200..299 }
        val tunnel = if (TunnelGuard.blocked(Upstream.API_HOST)) "冷却中" else "可尝试"
        val text = buildString {
            append("ECH 通道 ${usable.size}/${probe.nodes.size} 可用")
            if (probe.nodes.isEmpty()) append("（ECH 内核不可用或未发现节点）")
            if (probe.dynamicEch) append(" · 动态 ECH")
            append("；TCP 端口可达 ${ok.size}/${results.size}（仅端口连通，不代表通道可用）")
            if (usable.isNotEmpty()) append("；成功=${usable.joinToString(",") { it.ip }}")
            if (failed.isNotEmpty()) {
                append("；失败=${failed.joinToString("；") { nodeFailure(it) }}")
            }
            append("；隧道=$tunnel")
        }
        AppLog.w("NET", "诊断 $text")
        ProbeResult(
            usable = usable.size,
            total = probe.nodes.size,
            tcpReachable = ok.size,
            tunnel = tunnel,
            text = text,
        )
    }

    internal fun nodeFailure(node: TunnelProbeNode): String = when {
        !node.handshake && node.error.startsWith("connect") -> "${node.ip} 连接失败"
        !node.handshake && node.error.contains("tls", ignoreCase = true) -> "${node.ip} ECH 握手失败"
        !node.handshake -> "${node.ip} 打开失败"
        else -> "${node.ip} HTTP ${node.status}"
    }

    private fun reachable(ip: String): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(ip, 443), TIMEOUT_MS)
            true
        }
    }.getOrDefault(false)
}
