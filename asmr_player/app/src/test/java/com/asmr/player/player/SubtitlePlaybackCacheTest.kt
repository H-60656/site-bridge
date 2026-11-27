package com.asmr.player.player

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubtitlePlaybackCacheTest {

    @After
    fun tearDown() {
        SubtitlePlaybackCache.clear()
    }

    @Test
    fun publishesMediaIdentityAlongsideSubtitle() {
        SubtitlePlaybackCache.publish("track-a", "https://example/a.vtt", "第一句", "日语", false)
        val value = SubtitlePlaybackCache.state.value
        assertEquals("track-a", value?.mediaId)
        assertEquals("https://example/a.vtt", value?.url)
        assertEquals("第一句", value?.text)
    }

    @Test
    fun blankSubtitleDoesNotReplacePreviousValue() {
        SubtitlePlaybackCache.publish("track-a", "https://example/a.vtt", "第一句", "日语", false)
        SubtitlePlaybackCache.publish("track-b", "https://example/b.vtt", " ", "日语", false)
        assertEquals("track-a", SubtitlePlaybackCache.state.value?.mediaId)
    }

    @Test
    fun clearRemovesValue() {
        SubtitlePlaybackCache.publish("track-a", "https://example/a.vtt", "第一句", "日语", false)
        SubtitlePlaybackCache.clear()
        assertNull(SubtitlePlaybackCache.state.value)
    }
}
