package com.asmr.player.ui.screens.settings

import com.asmr.player.data.remote.EchState
import com.asmr.player.data.remote.RouteResult
import com.asmr.player.data.remote.SourceMode
import com.asmr.player.domain.SourceId
import org.junit.Assert.assertEquals
import org.junit.Test

class ChannelStatusTest {

    @Test
    fun hentaiSourceAlwaysUsesSiteChannel() {
        assertEquals(ChannelKind.SITE, channelKind(SourceId.ASMR_HENTAI, false, SourceMode.DIRECT))
        assertEquals(ChannelKind.SITE, channelKind(SourceId.ASMR_HENTAI, true, SourceMode.PROXY))
    }

    @Test
    fun moonSourceUsesItsOwnSiteChannel() {
        assertEquals(ChannelKind.SITE, channelKind(SourceId.ASMR_MOON, false, SourceMode.DIRECT))
        assertEquals(ChannelKind.SITE, channelKind(SourceId.ASMR_MOON, true, SourceMode.PROXY))
        assertEquals("ASMR Moon 站点直连", channelTitle(ChannelKind.SITE, SourceId.ASMR_MOON))
    }

    @Test
    fun firstRequestShowsPending() {
        assertEquals(ChannelKind.PENDING, channelKind(SourceId.ASMR_ONE, false, SourceMode.DIRECT))
    }

    @Test
    fun directAndBackupRoutesAreDistinguished() {
        assertEquals(ChannelKind.BUILTIN, channelKind(SourceId.ASMR_ONE, true, SourceMode.DIRECT))
        assertEquals(ChannelKind.BACKUP, channelKind(SourceId.ASMR_ONE, true, SourceMode.PROXY))
    }

    @Test
    fun titlesMatchChannelAndTunnelStates() {
        assertEquals("内置 ECH 直连", channelTitle(ChannelKind.BUILTIN))
        assertEquals("备用接口", channelTitle(ChannelKind.BACKUP))
        assertEquals("就绪 · 本地端口 4567", echTitle(EchState.READY, 4567))
        assertEquals("不可用", echTitle(EchState.UNAVAILABLE, 0))
    }

    @Test
    fun requestResultDoesNotHideFailures() {
        assertEquals("请求失败", requestResultTitle(ChannelKind.BUILTIN, RouteResult.FAILED))
        assertEquals("内置通道成功", requestResultTitle(ChannelKind.BUILTIN, RouteResult.BUILTIN_OK))
        assertEquals("备用接口成功", requestResultTitle(ChannelKind.BACKUP, RouteResult.BACKUP_OK))
        assertEquals("等待首次请求", requestResultTitle(ChannelKind.PENDING, RouteResult.IDLE))
        assertEquals("站点直连", requestResultTitle(ChannelKind.SITE, RouteResult.IDLE))
    }
}
