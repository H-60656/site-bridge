package com.asmr.player.ui.screens.player

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class JapaneseScriptTest {

    @Test
    fun emitsTranslatedPrefixBeforeWholeScriptFinishes() = runBlocking {
        val cues = (0 until 10).map { index ->
            Cue(index * 1_000L, index * 1_000L + 800L, "原文$index")
        }
        val progress = mutableListOf<Pair<Int, String>>()
        val result = JapaneseScript.translateWith(
            cues = cues,
            sourceLang = "ja",
            translator = { texts -> texts.map { "译文${it.removePrefix("原文")}" } },
            onProgress = { partial, done, _ ->
                progress += done to partial.first().text
            },
        )
        assertEquals(8, progress.first().first)
        assertEquals("译文0", progress.first().second)
        assertEquals(10, progress.last().first)
        assertEquals("译文9", result.last().text)
    }

    @Test
    fun translatesCueAtPlaybackPositionBeforeEarlierCues() = runBlocking {
        val cues = (0 until 20).map { index ->
            Cue(index * 1_000L, index * 1_000L + 800L, "原文$index")
        }
        val batches = mutableListOf<List<String>>()
        var firstPartial: List<Cue>? = null
        val result = JapaneseScript.translateWith(
            cues = cues,
            sourceLang = "ja",
            translator = { texts ->
                batches += texts
                texts.map { "译文${it.removePrefix("原文")}" }
            },
            priorityStartMs = 9_000L,
            onProgress = { partial, _, _ ->
                if (firstPartial == null) firstPartial = partial
            },
        )
        assertEquals("原文9", batches.first().first())
        assertEquals("原文0", firstPartial?.first()?.text)
        assertEquals("译文9", result[9].text)
        assertEquals("译文0", result.first().text)
    }

    @Test
    fun retriesFailedBatchSoNoJapaneseRemains() = runBlocking {
        val cues = (0 until 10).map { index ->
            Cue(index * 1_000L, index * 1_000L + 800L, "原文$index")
        }
        var calls = 0
        val result = JapaneseScript.translateWith(
            cues = cues,
            sourceLang = "ja",
            translator = { texts ->
                calls += 1
                if (calls == 1) throw IllegalStateException("临时失败")
                texts.map { "译文${it.removePrefix("原文")}" }
            },
        )
        assertEquals("译文0", result.first().text)
        assertEquals("译文9", result.last().text)
    }

    @Test
    fun doesNotTreatEchoedJapaneseAsTranslated() = runBlocking {
        val cues = listOf(
            Cue(0L, 2_000L, "先生お待ちしていました"),
            Cue(2_000L, 4_000L, "こんにちは"),
        )
        val result = JapaneseScript.translateWith(
            cues = cues,
            sourceLang = "ja",
            translator = { texts -> texts },
        )
        assertEquals(cues.map { it.text }, result.map { it.text })
    }
}
