package com.asmr.player.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AbLoopRangeTest {

    @Test
    fun requiresPositiveStartAndOneSecondSpan() {
        assertTrue(AbLoopRange(0L, 1_000L).valid)
        assertFalse(AbLoopRange(0L, 999L).valid)
        assertFalse(AbLoopRange(-1L, 5_000L).valid)
        assertFalse(AbLoopRange.NONE.valid)
    }

    @Test
    fun loopsWhenPositionReachesEnd() {
        val range = AbLoopRange(2_000L, 5_000L)
        assertFalse(range.shouldLoop(1_999L))
        assertFalse(range.shouldLoop(4_999L))
        assertTrue(range.shouldLoop(5_000L))
    }

    @Test
    fun clampsEndToDurationAndKeepsMinimumSpan() {
        val range = AbLoopRange(5_000L, 120_000L).clampedTo(100_000L)
        assertEquals(AbLoopRange(5_000L, 100_000L), range)
    }

    @Test
    fun shiftsStartBackWhenEndIsBeyondDuration() {
        val range = AbLoopRange(110_000L, 115_000L).clampedTo(100_000L)
        assertEquals(AbLoopRange(99_000L, 100_000L), range)
    }

    @Test
    fun rejectsDurationShorterThanMinimumSpan() {
        assertNull(AbLoopRange(0L, 500L).clampedTo(500L))
    }
}
