package com.asmr.player.data.translate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationValidatorTest {

    @Test
    fun rejectsEchoedJapanese() {
        assertTrue(TranslationValidator.isUntranslated("先生お待ちしていました", "先生お待ちしていました", "ja"))
        assertTrue(TranslationValidator.isUntranslated("こんにちは", "こんにちは", "ja"))
    }

    @Test
    fun rejectsJapaneseOutputThatStillContainsHiragana() {
        assertTrue(TranslationValidator.isUntranslated("先生お待ちしていました", "老师，您久等了。先生お待ち", "ja"))
    }

    @Test
    fun acceptsChineseWithKatakanaProperNouns() {
        assertFalse(TranslationValidator.isUntranslated("カモミールティーをどうぞ", "请喝洋甘菊茶（カモミールティー）。", "ja"))
    }

    @Test
    fun rejectsAllKatakanaOutput() {
        assertTrue(TranslationValidator.isUntranslated("カモミールティーをどうぞ", "カモミールティー", "ja"))
    }

    @Test
    fun acceptsChineseAndEnglishForOtherLanguages() {
        assertFalse(TranslationValidator.isUntranslated("hello", "你好", "en"))
        assertFalse(TranslationValidator.isUntranslated("hello", "你好", "ja"))
        assertTrue(TranslationValidator.isUntranslated("hello", "hello", "en"))
    }
}
