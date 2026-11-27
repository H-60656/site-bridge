package com.asmr.player.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeResultTest {

    @Test
    fun tcpReachableNodesDoNotMakeChannelHealthy() {
        val result = ProbeResult(
            usable = 0,
            total = 3,
            tcpReachable = 3,
            tunnel = "可尝试",
            text = "",
        )
        assertFalse(result.healthy)
    }

    @Test
    fun failuresAreReportedAsHandshakeNotTcpReachability() {
        assertEquals("1.2.3.4 连接失败", NetworkDiagnostics.nodeFailure(
            TunnelProbeNode("1.2.3.4", false, 0, "connect failed")
        ))
        assertEquals("1.2.3.4 ECH 握手失败", NetworkDiagnostics.nodeFailure(
            TunnelProbeNode("1.2.3.4", false, 0, "tls handshake failed")
        ))
        assertEquals("1.2.3.4 HTTP 502", NetworkDiagnostics.nodeFailure(
            TunnelProbeNode("1.2.3.4", true, 502, "")
        ))
    }

    @Test
    fun oneEchHandshakeMakesChannelHealthy() {
        val result = ProbeResult(
            usable = 1,
            total = 3,
            tcpReachable = 3,
            tunnel = "可尝试",
            text = "",
        )
        assertTrue(result.healthy)
    }
}
