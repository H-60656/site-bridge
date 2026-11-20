package com.asmr.player.ui.screens.player

import com.asmr.player.domain.ScriptLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptParserTest {

    @Test
    fun hentaiWebVttParsesInTimelineOrder() {
        val raw = """
            WEBVTT

            00:00:01.000 --> 00:00:03.000
            こんにちは

            00:00:04.000 --> 00:00:06.000
            一緒に寝よう
        """.trimIndent()
        val cues = ScriptParser.parse(raw)
        assertEquals(2, cues.size)
        assertEquals(1_000L, cues[0].startMs)
        assertEquals("こんにちは", cues[0].text)
        assertEquals("一緒に寝よう", cues[1].text)
        assertEquals(ScriptLanguage.JA, ScriptParser.detect(raw))
    }

    @Test
    fun serializedPartialTranslationKeepsTimingAndShowsTranslatedText() {
        val translated = listOf(
            Cue(1_000L, 3_000L, "你好"),
            Cue(4_000L, 6_000L, "一起睡吧"),
        )
        val srt = ScriptParser.toSrt(translated)
        val parsed = ScriptParser.parse(srt)
        assertEquals(2, parsed.size)
        assertTrue(parsed.first().text.contains("你好"))
        assertEquals(1_000L, parsed.first().startMs)
    }
}
