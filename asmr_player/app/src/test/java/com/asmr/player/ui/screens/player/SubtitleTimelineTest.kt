package com.asmr.player.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubtitleTimelineTest {

    private val cues = listOf(
        Cue(0L, 4_000L, "第一句"),
        Cue(4_000L, 8_000L, "第二句"),
    )

    @Test
    fun selectsCueByStartAndEnd() {
        assertEquals(0, SubtitleTimeline.activeIndex(cues, 1_000L))
        assertEquals(1, SubtitleTimeline.activeIndex(cues, 5_000L))
        assertEquals(-1, SubtitleTimeline.activeIndex(cues, 9_000L))
    }

    @Test
    fun appliesTimingOffset() {
        assertEquals(0, SubtitleTimeline.activeIndex(cues, 5_000L, 2_000))
        assertEquals(1, SubtitleTimeline.activeIndex(cues, 5_000L, 0))
        assertNull(SubtitleTimeline.activeCue(cues, -1_000L))
    }

    @Test
    fun translatedCueSurvivesSrtRoundTripForDisplay() {
        val partial = listOf(
            Cue(0L, 4_000L, "你好"),
            Cue(4_000L, 8_000L, "第二句"),
        )
        val parsed = ScriptParser.parse(ScriptParser.toSrt(partial))
        assertEquals("你好", SubtitleTimeline.activeCue(parsed, 1_000L)?.text)
        assertEquals("第二句", SubtitleTimeline.activeCue(parsed, 5_000L)?.text)
    }
}
