package com.asmr.player.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class ScriptAlbumMatchTest {

    @Test
    fun prefersTheScriptFromTheCurrentTrackFolder() {
        val scripts = listOf(
            ref("简体中文", "zh"),
            ref("日本語", "ja"),
        )
        assertEquals(listOf("ja"), scripts.forAlbum("日本語").map { it.url })
    }

    @Test
    fun allowsAllCandidatesWhenTheExactFolderIsMissing() {
        val scripts = listOf(
            ref("简体中文", "zh"),
            ref("日本語", "ja"),
        )
        assertEquals(listOf("zh", "ja"), scripts.forAlbum("English").map { it.url })
    }

    @Test
    fun allowsAScriptFromAnotherFolderWhenThereIsNoExactMatch() {
        val scripts = listOf(ref("简体中文", "zh"))
        assertEquals(listOf("zh"), scripts.forAlbum("日本語").map { it.url })
    }

    @Test
    fun selectsTheHighestPriorityLanguageAcrossFolders() {
        val scripts = listOf(
            ref("日本語/特典", "ja-special", "01.vtt"),
            ref("简体中文/特典", "zh-special", "01.vtt"),
            ref("English/特典", "en-special", "01.vtt"),
        )
        assertEquals(
            listOf("zh-special"),
            scripts.forTrack("日本語", "01.mp3").minByOrNull { it.language.rank }?.let { listOf(it.url) },
        )
    }

    @Test
    fun matchesTheScriptTitleToTheCurrentAudioTitle() {
        val scripts = listOf(
            ref("日本語", "ja-01", "01.vtt"),
            ref("日本語", "ja-02", "02.vtt"),
        )
        assertEquals(listOf("ja-02"), scripts.forTrack("日本語", "02.mp3").map { it.url })
    }

    @Test
    fun keepsHentaiAiScriptsInTheSameFolder() {
        val scripts = listOf(
            ref("a_x3n", "ja", "AI 日文字幕"),
            ref("a_x3n", "en", "AI 英文字幕"),
        )
        assertEquals(2, scripts.forTrack("a_x3n", "a_x3n").size)
    }

    @Test
    fun acceptsTheOnlyScriptInTheCurrentFolderEvenWhenItsTitleIsTranslated() {
        val scripts = listOf(ref("日本語", "zh-title", "01 中文字幕.vtt"))
        assertEquals(listOf("zh-title"), scripts.forTrack("日本語", "01 日文音轨.mp3").map { it.url })
    }

    @Test
    fun allowsTheSameLanguageInAnotherFolder() {
        val scripts = listOf(ref("日本語/特典", "ja-special", "01.vtt"))
        assertEquals(listOf("ja-special"), scripts.forTrack("日本語", "01.mp3").map { it.url })
    }

    @Test
    fun acceptsADifferentLanguageWhenTheTitleMatches() {
        val scripts = listOf(ref("简体中文/特典", "zh-special", "01.vtt"))
        assertEquals(listOf("zh-special"), scripts.forTrack("日本語", "01.mp3").map { it.url })
    }

    private fun ref(folder: String, url: String, title: String = "01.vtt"): ScriptRef =
        ScriptRef(
            url = url,
            title = title,
            folders = folder.split("/").filter { it.isNotBlank() },
        )
}
