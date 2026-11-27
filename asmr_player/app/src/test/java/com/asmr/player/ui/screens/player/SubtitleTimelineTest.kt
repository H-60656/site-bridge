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
    fun gapBetweenCuesHidesSubtitle() {
        val gapped = listOf(Cue(0L, 2_000L, "第一句"), Cue(5_000L, 7_000L, "第二句"))
        assertEquals(-1, SubtitleTimeline.activeIndex(gapped, 3_000L))
        assertEquals(1, SubtitleTimeline.activeIndex(gapped, 6_000L))
    }

    @Test
    fun overlappingCuesPreferTheLaterStart() {
        val overlapping = listOf(
            Cue(0L, 6_000L, "长句"),
            Cue(2_000L, 4_000L, "插入句"),
        )
        assertEquals(1, SubtitleTimeline.activeIndex(overlapping, 3_000L))
        assertEquals(0, SubtitleTimeline.activeIndex(overlapping, 5_000L))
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
