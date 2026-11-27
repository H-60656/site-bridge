package com.asmr.player.ui.screens.player

import com.asmr.player.data.translate.TranslationText
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleTranslationDataTest {

    @Test
    fun mergesOnlyTightUnfinishedFragments() {
        val cues = listOf(
            Cue(0L, 1_000L, "先生お待ち"),
            Cue(1_200L, 2_000L, "していました"),
            Cue(5_000L, 6_000L, "こんにちは"),
        )
        val segments = SubtitleTranslationData.segments(cues, "ja")
        assertEquals(2, segments.size)
        assertEquals("先生お待ちしていました", segments[0].text)
        assertEquals(2, segments[0].cueCount)
    }

    @Test
    fun doesNotMergeAfterSentenceEnd() {
        val cues = listOf(
            Cue(0L, 1_000L, "お待ちしていました。"),
            Cue(1_100L, 2_000L, "どうぞ"),
        )
        val segments = SubtitleTranslationData.segments(cues, "ja")
        assertEquals(2, segments.size)
    }

    @Test
    fun keepsRealAsmrCuesSeparateWhenTimelineIsContiguous() {
        val cues = listOf(
            Cue(0L, 4_200L, "先生お待ちしていました"),
            Cue(4_200L, 9_300L, "ああこの香りですか"),
            Cue(9_300L, 14_700L, "先生がいらっしゃるからカモミールティーを入れておいたんです"),
        )
        val segments = SubtitleTranslationData.segments(cues, "ja")
        assertEquals(3, segments.size)
        assertEquals(cues.map { it.text }, segments.map { it.text })
    }

    @Test
    fun realTranscriptDoesNotOverMerge() {
        val raw = java.io.File("src/test/resources/hentai_RJ245055_a_x3n.json").readText()
        val parsed = Regex("\"start\"\\s*:\\s*([0-9.]+),\\s*\"text\"\\s*:\\s*\"([^\"]+)\"")
            .findAll(raw)
            .map { match -> match.groupValues[1].toDouble() to match.groupValues[2] }
            .toList()
        val cues = parsed.mapIndexed { index, (start, text) ->
            val next = parsed.getOrNull(index + 1)?.first
            val end = next?.let { (it * 1_000).toLong() } ?: ((start + 5.0) * 1_000).toLong()
            Cue((start * 1_000).toLong(), end, text)
        }
        val segments = SubtitleTranslationData.segments(cues, "ja")
        assertEquals(cues.size, segments.size)
        assertEquals(cues.map { TranslationText.normalize(it.text) }, segments.map { it.text })
    }

    @Test
    fun distributesByChineseClausesWhenCountMatches() {
        val cues = listOf(
            Cue(0L, 1_000L, "先生お待ち"),
            Cue(1_100L, 2_000L, "していました"),
        )
        val segment = SubtitleTranslationData.segments(cues, "ja").first()
        val pieces = SubtitleTranslationData.distribute(segment, "老师，您久等了。")
        assertEquals(2, pieces.size)
        assertEquals("老师，", pieces[0])
        assertEquals("您久等了。", pieces[1])
    }

    @Test
    fun keepsAllTextWhenProportionalSplitHasNoPunctuation() {
        val cues = listOf(
            Cue(0L, 1_000L, "先生"),
            Cue(1_100L, 2_000L, "お待ちしていました"),
        )
        val segment = SubtitleTranslationData.segments(cues, "ja").first()
        val pieces = SubtitleTranslationData.distribute(segment, "老师您久等了")
        assertEquals(2, pieces.size)
        assertTrue(pieces.all { it.isNotBlank() })
        assertEquals("老师您久等了", pieces.joinToString(""))
    }

    @Test
    fun segmentTranslationKeepsCueCountAndProgress() = runBlocking {
        val cues = listOf(
            Cue(0L, 1_000L, "先生お待ち"),
            Cue(1_100L, 2_000L, "していました"),
        )
        val result = JapaneseScript.translateSegmentsWith(
            cues = cues,
            sourceLang = "ja",
            translator = { texts -> texts.map { "老师，您久等了。" } },
        )
        assertEquals(2, result.size)
        assertEquals("老师，", result[0].text)
        assertEquals("您久等了。", result[1].text)
    }

    @Test
    fun fallsBackToSingleCueWhenSegmentTranslationFails() = runBlocking {
        val cues = listOf(
            Cue(0L, 1_000L, "先生お待ち"),
            Cue(1_100L, 2_000L, "していました"),
        )
        var calls = 0
        val result = JapaneseScript.translateSegmentsWith(
            cues = cues,
            sourceLang = "ja",
            translator = { texts ->
                calls += 1
                when (calls) {
                    1 -> texts
                    2 -> texts.map { "译文です" }
                    else -> texts.indices.map { "译文$it" }
                }
            },
        )
        assertEquals("译文0", result[0].text)
        assertEquals("译文1", result[1].text)
    }

    @Test
    fun normalizeRemovesSubtitleNoise() {
        assertEquals("先生 お待ち", TranslationText.normalize("<i>先生</i>\u200b お待ち"))
    }
}
