package com.asmr.player.data.repo

import com.asmr.player.data.remote.TrackNodeDto
import org.junit.Assert.assertEquals
import org.junit.Test

class MappersScriptMatchTest {

    @Test
    fun attachesOnlyScriptsFromTheSameLanguageFolder() {
        val nodes = listOf(
            folder(
                "简体中文",
                audio("01.mp3", "zh-audio"),
                text("01.vtt", "zh-sub"),
            ),
            folder(
                "日本語",
                audio("01.mp3", "ja-audio"),
                text("01.vtt", "ja-sub"),
            ),
        )
        val tracks = nodes.toAudioTracks(hasSubtitle = true)
        assertEquals(2, tracks.size)
        assertEquals(listOf("zh-sub"), tracks[0].scripts.map { it.url })
        assertEquals(listOf("日本語"), tracks[1].scripts.map { it.folders.joinToString("/") })
        assertEquals(listOf("ja-sub"), tracks[1].scripts.map { it.url })
    }

    @Test
    fun usesATranslatedTitleFromAnotherFolderByPosition() {
        val nodes = listOf(
            folder("日本語", audio("01 日语音轨.mp3", "ja-audio")),
            folder("简体中文", audio("01 中文音轨.mp3", "zh-audio"), text("01 中文字幕.vtt", "zh-sub")),
        )
        val tracks = nodes.toAudioTracks(hasSubtitle = true)
        assertEquals(listOf("zh-sub"), tracks[0].scripts.map { it.url })
        assertEquals(listOf("zh-sub"), tracks[1].scripts.map { it.url })
    }

    @Test
    fun pairsTranslatedSubtitleTitlesByPositionWithinTheFolder() {
        val nodes = listOf(
            folder(
                "日本語",
                audio("01 日文音轨.mp3", "a1"),
                text("01 中文字幕.vtt", "s1"),
                audio("02 日文音轨.mp3", "a2"),
                text("02 中文字幕.vtt", "s2"),
            ),
        )
        val tracks = nodes.toAudioTracks(hasSubtitle = true)
        assertEquals(listOf("s1"), tracks[0].scripts.map { it.url })
        assertEquals(listOf("s2"), tracks[1].scripts.map { it.url })
    }

    @Test
    fun usesAPositionalScriptFromAnotherFolderWhenTheCurrentFolderHasNone() {
        val nodes = listOf(
            folder("简体中文", audio("01.mp3", "zh-audio")),
            folder("日本語", audio("01.mp3", "ja-audio"), text("01.vtt", "ja-sub")),
        )
        val tracks = nodes.toAudioTracks(hasSubtitle = true)
        assertEquals(listOf("ja-sub"), tracks[0].scripts.map { it.url })
        assertEquals(listOf("ja-sub"), tracks[1].scripts.map { it.url })
    }

    private fun folder(name: String, vararg children: TrackNodeDto): TrackNodeDto =
        TrackNodeDto(type = "folder", title = name, children = children.toList())

    private fun audio(title: String, url: String): TrackNodeDto =
        TrackNodeDto(type = "audio", title = title, hash = url, mediaStreamUrl = url, duration = 1.0, size = 1L)

    private fun text(title: String, url: String): TrackNodeDto =
        TrackNodeDto(type = "text", title = title, mediaStreamUrl = url)
}
