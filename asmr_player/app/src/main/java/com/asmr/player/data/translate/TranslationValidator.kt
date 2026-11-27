package com.asmr.player.data.translate

object TranslationValidator {

    private fun isHiragana(value: Char): Boolean = value in '\u3040'..'\u309f'

    private fun isKana(value: Char): Boolean = value in '\u3040'..'\u30ff'

    fun isUntranslated(source: String, target: String, sourceLang: String): Boolean {
        val value = target.trim()
        if (value.isEmpty() || value == source.trim()) return true
        if (sourceLang != "ja") return false
        if (value.any(::isHiragana)) return true
        val letters = value.count { it.isLetter() }
        return letters > 0 && value.count(::isKana) == letters
    }

    fun isTranslated(source: String, target: String, sourceLang: String): Boolean =
        target.isNotBlank() && !isUntranslated(source, target, sourceLang)
}
