package com.asmr.player.ui.screens.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslatedScriptValidatorTest {

    private val original = """
        1
        00:00:01,000 --> 00:00:03,000
        先生お待ちしていました

        2
        00:00:04,000 --> 00:00:06,000
        こんにちは
    """.trimIndent()

    @Test
    fun acceptsTranslatedScriptWithSameTimeline() {
        val translated = """
            1
            00:00:01,000 --> 00:00:03,000
            老师，我一直在等您。

            2
            00:00:04,000 --> 00:00:06,000
            你好。
        """.trimIndent()
        assertTrue(TranslatedScriptValidator.isUsable(original, translated, "ja"))
    }

    @Test
    fun rejectsJapaneseEcho() {
        assertFalse(TranslatedScriptValidator.isUsable(original, original, "ja"))
    }

    @Test
    fun rejectsChangedTimelineOrMissingCue() {
        val translated = """
            1
            00:00:02,000 --> 00:00:03,000
            老师，我一直在等您。
        """.trimIndent()
        assertFalse(TranslatedScriptValidator.isUsable(original, translated, "ja"))
    }

    @Test
    fun acceptsUnchangedPunctuationOnlyCue() {
        val source = """
            1
            00:00:01,000 --> 00:00:03,000
            ……
        """.trimIndent()
        assertTrue(TranslatedScriptValidator.isUsable(source, source, "ja"))
    }
}
