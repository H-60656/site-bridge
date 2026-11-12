package com.asmr.player.domain

enum class ScriptLanguage(val label: String, val rank: Int) {
    HANS("简体中文", 0),
    HANT("繁体中文", 1),
    UNKNOWN("中文", 2),
    JA("日文", 3),
    EN("英文", 4),
}

object ScriptLanguageRules {

    fun infer(title: String, folders: List<String>): ScriptLanguage {
        val name = title.lowercase()
        val path = folders.joinToString("/").lowercase()
        val text = "$path/$name"
        return when {
            text.contains("日文") || text.contains("日本語") || text.contains("japanese") -> ScriptLanguage.JA
            text.contains("英文") || text.contains("english") -> ScriptLanguage.EN
            text.contains("繁體") || text.contains("繁体") || text.contains("hant") || text.contains("cht") -> ScriptLanguage.HANT
            text.contains("简体") || text.contains("簡体") || text.contains("hans") || text.contains("chs") -> ScriptLanguage.HANS
            path.contains("翻譯") -> ScriptLanguage.HANT
            path.contains("翻译") -> ScriptLanguage.HANS
            path.contains("script") && name.endsWith(".txt") -> ScriptLanguage.HANS
            name.endsWith(".txt") -> ScriptLanguage.HANS
            name.endsWith(".vtt") || name.endsWith(".srt") || name.endsWith(".ass") -> ScriptLanguage.JA
            else -> ScriptLanguage.UNKNOWN
        }
    }
}
