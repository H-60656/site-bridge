package com.asmr.player.data.translate

object TranslationLanguage {

    enum class Source(val code: String, val label: String) {
        JAPANESE("ja", "日文"),
        ENGLISH("en", "英文"),
    }

    private val kana = Regex("[\\u3040-\\u30ff\\uff66-\\uff9d]")
    private val cjk = Regex("[\\u3400-\\u9fff]")
    private val latin = Regex("[A-Za-z]")

    fun detect(text: String): Source? {
        if (kana.containsMatchIn(text)) return Source.JAPANESE
        if (cjk.containsMatchIn(text)) return null
        if (latin.containsMatchIn(text)) return Source.ENGLISH
        return null
    }

    fun label(text: String): String? = detect(text)?.label
}
