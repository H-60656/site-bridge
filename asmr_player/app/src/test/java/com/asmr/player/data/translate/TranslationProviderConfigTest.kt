package com.asmr.player.data.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationProviderConfigTest {

    @Test
    fun exposesOnlyApiAndLocalProviders() {
        assertEquals(
            listOf("deepl", "baidu", "google", "openai", "firefox"),
            TranslationProvider.entries.map { it.id },
        )
    }

    @Test
    fun retiredFreeProvidersFallBackToLocalEngine() {
        listOf("free", "bing", "sogou", "youdao", "mymemory", "unknown").forEach { id ->
            assertEquals(TranslationProvider.FIREFOX, TranslationProvider.fromId(id))
        }
    }

    @Test
    fun reportsConfigurationReadinessPerProvider() {
        assertTrue(TranslationConfig().ready)
        assertTrue(TranslationConfig(provider = TranslationProvider.DEEPL, apiKey = "k").ready)
        assertFalse(TranslationConfig(provider = TranslationProvider.DEEPL).ready)
        assertFalse(TranslationConfig(provider = TranslationProvider.BAIDU, apiKey = "k").ready)
        assertTrue(
            TranslationConfig(provider = TranslationProvider.BAIDU, appId = "a", apiKey = "k").ready,
        )
        assertFalse(
            TranslationConfig(provider = TranslationProvider.OPENAI, apiKey = "k", model = "").ready,
        )
        assertTrue(
            TranslationConfig(
                provider = TranslationProvider.OPENAI,
                apiKey = "k",
                baseUrl = TranslationConfig.DEFAULT_BASE_URL,
                model = TranslationConfig.DEFAULT_MODEL,
            ).ready,
        )
    }

    @Test
    fun cacheKeySeparatesProvidersAndCredentials() {
        val local = TranslationConfig()
        val deepl = TranslationConfig(provider = TranslationProvider.DEEPL, apiKey = "secret")
        val keyA = SubtitleTranslationCache.key("同じ字幕", "ja", local)
        val keyB = SubtitleTranslationCache.key("同じ字幕", "ja", deepl)
        assertNotEquals(keyA, keyB)
        assertEquals(keyA, SubtitleTranslationCache.key("同じ字幕", "ja", TranslationConfig()))
    }
}
