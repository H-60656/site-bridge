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
    fun srtStripsHtmlAndDecodesEntities() {
        val raw = """
            1
            00:00:01,000 --> 00:00:03,000
            <i>Hello</i> &amp; <b>world</b>
        """.trimIndent()
        val cues = ScriptParser.parse(raw)
        assertEquals("Hello & world", cues.single().text)
    }

    @Test
    fun srtConvertsHtmlBreakToNewline() {
        val raw = """
            1
            00:00:01,000 --> 00:00:03,000
            Hello<br>world
        """.trimIndent()
        val cues = ScriptParser.parse(raw)
        assertEquals("Hello\nworld", cues.single().text)
    }

    @Test
    fun srtKeepsNumericCueBody() {
        val raw = """
            1
            00:00:01,000 --> 00:00:03,000
            123

            2
            00:00:04,000 --> 00:00:06,000
            下一句
        """.trimIndent()
        val cues = ScriptParser.parse(raw)
        assertEquals(2, cues.size)
        assertEquals("123", cues[0].text)
        assertEquals("下一句", cues[1].text)
    }

    @Test
    fun kanaOnlyTextIsDetectedAsJapanese() {
        val raw = """
            1
            00:00:01,000 --> 00:00:03,000
            ああ、そうですね
        """.trimIndent()
        assertEquals(ScriptLanguage.JA, ScriptParser.detect(raw))
    }

    @Test
    fun shortLatinTextIsDetectedAsEnglish() {
        val raw = """
            1
            00:00:01,000 --> 00:00:03,000
            Hi
        """.trimIndent()
        assertEquals(ScriptLanguage.EN, ScriptParser.detect(raw))
    }

    @Test
    fun halfWidthKatakanaIsDetectedAsJapanese() {
        val raw = """
            1
            00:00:01,000 --> 00:00:03,000
            ｱｱ、そうですね
        """.trimIndent()
        assertEquals(ScriptLanguage.JA, ScriptParser.detect(raw))
    }

    @Test
    fun srtCuesAreSortedByStartEvenWhenFileOrderIsReversed() {
        val raw = """
            2
            00:00:04,000 --> 00:00:06,000
            第二句

            1
            00:00:01,000 --> 00:00:03,000
            第一句
        """.trimIndent()
        val cues = ScriptParser.parse(raw)
        assertEquals(listOf(1_000L, 4_000L), cues.map { it.startMs })
        assertEquals(listOf("第一句", "第二句"), cues.map { it.text })
    }

    @Test
    fun srtDecodesNumericAndHexEntities() {
        val raw = """
            1
            00:00:01,000 --> 00:00:03,000
            &#20320;&#x597d; &apos;hi&apos;
        """.trimIndent()
        val cues = ScriptParser.parse(raw)
        assertEquals("你好 'hi'", cues.single().text)
    }

    @Test
    fun lrcAppliesOffsetMetadata() {
        val raw = """
            [offset:+500]
            [00:10.00]第一句
            [00:20.00]第二句
        """.trimIndent()
        val cues = ScriptParser.parse(raw)
        assertEquals(2, cues.size)
        assertEquals(10_500L, cues[0].startMs)
        assertEquals(20_500L, cues[0].endMs)
        assertEquals(20_500L, cues[1].startMs)
    }

    @Test
    fun lrcExpandsMultipleTimestamps() {
        val raw = """
            [00:01.00][00:10.00]副歌
            [00:05.00]第二句
        """.trimIndent()
        val cues = ScriptParser.parse(raw)
        assertEquals(3, cues.size)
        assertEquals(listOf(1_000L, 5_000L, 10_000L), cues.map { it.startMs })
        assertEquals(listOf("副歌", "第二句", "副歌"), cues.map { it.text })
    }

    @Test
    fun assStripsOverrideTagsAndKeepsNewlines() {
        val raw = """
            [Script Info]
            Title: test

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,{\an8}第一句\N第二句
        """.trimIndent()
        val cues = ScriptParser.parse(raw)
        assertEquals(1, cues.size)
        assertEquals("第一句\n第二句", cues.single().text)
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
