package com.asmr.player.data.local

import org.junit.Assert.assertEquals
import org.junit.Test

class ListeningStatsTest {

    @Test
    fun formatsShortDurations() {
        assertEquals("<1 分钟", formatListeningDuration(0L))
        assertEquals("<1 分钟", formatListeningDuration(59_999L))
        assertEquals("1 分钟", formatListeningDuration(60_000L))
        assertEquals("59 分钟", formatListeningDuration(59 * 60_000L))
    }

    @Test
    fun formatsHoursWithOneDecimal() {
        assertEquals("1.0 小时", formatListeningDuration(60 * 60_000L))
        assertEquals("3.5 小时", formatListeningDuration(210 * 60_000L))
    }
}
