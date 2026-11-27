package com.asmr.player.data.translate

import com.asmr.player.domain.ScriptLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class SubtitleTranslationCacheTest {

    @Test
    fun storesAndClearsTranslatedSubtitle() {
        val config = TranslationConfig()
        val key = SubtitleTranslationCache.key("字幕原文", "ja", config)
        SubtitleTranslationCache.put(key, "翻译后的字幕")
        assertEquals("翻译后的字幕", SubtitleTranslationCache.get(key))
        SubtitleTranslationCache.clear()
        assertNull(SubtitleTranslationCache.get(key))
    }

    @Test
    fun persistsAcrossAttach() {
        val file = Files.createTempFile("subtitle-cache", ".json").toFile()
        file.delete()
        SubtitleTranslationCache.clear()
        SubtitleTranslationCache.attach(file)
        val config = TranslationConfig()
        val key = SubtitleTranslationCache.key("永続化テスト", "ja", config)
        SubtitleTranslationCache.put(key, "持久化测试")
        var waited = 0
        while (waited < 100 && !(file.exists() && file.length() > 0)) {
            Thread.sleep(10)
            waited++
        }
        Thread.sleep(50)
        assertTrue(file.exists())
        SubtitleTranslationCache.attach(file)
        assertEquals("持久化测试", SubtitleTranslationCache.get(key))
        SubtitleTranslationCache.clear()
        assertFalse(file.exists())
    }

    @Test
    fun cacheKeyIsStableAndTextSpecific() {
        val config = TranslationConfig()
        val first = SubtitleTranslationCache.key("字幕原文", "ja", config)
        assertEquals(first, SubtitleTranslationCache.key("字幕原文", "ja", config))
        assertNotEquals(first, SubtitleTranslationCache.key("字幕原文二", "ja", config))
        SubtitleTranslationCache.remove(first)
    }

    @Test
    fun mapsOnlyJapaneseAndEnglishToSourceCodes() {
        assertNotNull(SubtitleTranslationCache.sourceLang(ScriptLanguage.JA))
        assertNotNull(SubtitleTranslationCache.sourceLang(ScriptLanguage.EN))
        assertNull(SubtitleTranslationCache.sourceLang(ScriptLanguage.HANS))
        assertNull(SubtitleTranslationCache.sourceLang(ScriptLanguage.HANT))
        assertNull(SubtitleTranslationCache.sourceLang(ScriptLanguage.UNKNOWN))
    }

    @Test
    fun clearRemovesPendingPersistence() {
        val file = Files.createTempFile("subtitle-cache-clear", ".json").toFile()
        file.delete()
        SubtitleTranslationCache.clear()
        SubtitleTranslationCache.attach(file)
        val key = SubtitleTranslationCache.key("消去テスト", "ja", TranslationConfig())
        SubtitleTranslationCache.put(key, "清空测试")
        SubtitleTranslationCache.clear()
        Thread.sleep(200)
        assertFalse(file.exists())
        assertNull(SubtitleTranslationCache.get(key))
    }

    @Test
    fun autoTranslationRespectsTheEnabledSwitch() {
        assertEquals("ja", SubtitleTranslationCache.autoSourceLang(ScriptLanguage.JA, true))
        assertEquals("en", SubtitleTranslationCache.autoSourceLang(ScriptLanguage.EN, true))
        assertNull(SubtitleTranslationCache.autoSourceLang(ScriptLanguage.JA, false))
        assertNull(SubtitleTranslationCache.autoSourceLang(ScriptLanguage.HANS, true))
    }
}
