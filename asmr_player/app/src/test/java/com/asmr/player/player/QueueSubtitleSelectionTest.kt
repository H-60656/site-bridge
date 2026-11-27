package com.asmr.player.player

import com.asmr.player.domain.ScriptLanguage
import com.asmr.player.domain.ScriptRef
import org.junit.Assert.assertEquals
import org.junit.Test

class QueueSubtitleSelectionTest {

    @Test
    fun usesTheScriptFromTheCurrentAudioFolderFirst() {
        val scripts = listOf(
            script("zh", "简体中文", "01 中文.vtt", ScriptLanguage.HANS),
            script("ja", "日本語", "01 日文.vtt", ScriptLanguage.JA),
        )
        assertEquals("zh", selectScript(scripts, "简体中文", "01 中文音轨")?.url)
    }

    @Test
    fun fallsBackToTheHighestPriorityLanguageWithoutATitleMatch() {
        val scripts = listOf(
            script("ja", "日本語", "01 日文.vtt", ScriptLanguage.JA),
            script("zh", "简体中文", "02 中文.vtt", ScriptLanguage.HANS),
            script("en", "English", "03 英文.vtt", ScriptLanguage.EN),
        )
        assertEquals("zh", selectScript(scripts, "其他", "无匹配音轨")?.url)
    }

    @Test
    fun returnsNullWhenThereIsNoCandidate() {
        assertEquals(null, selectScript(emptyList(), "其他", "无匹配音轨"))
    }

    private fun script(url: String, folder: String, title: String, language: ScriptLanguage) =
        ScriptRef(url = url, title = title, folders = listOf(folder), language = language)
}
