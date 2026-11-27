package com.asmr.player.data.translate

object TranslationText {

    private val HTML_TAG = Regex("<[^>]*>")
    private val ASS_TAG = Regex("\\{[^}]*\\}")
    private val SPACE = Regex("\\s+")
    private val CONTROL = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]")
    private val ZERO_WIDTH = Regex("[\\u200B-\\u200D\\u2060\\uFEFF]")

    fun needsTranslation(raw: String): Boolean =
        raw.any { it.isLetterOrDigit() }

    fun normalize(raw: String): String =
        raw.replace(HTML_TAG, " ")
            .replace(ASS_TAG, " ")
            .replace(ZERO_WIDTH, "")
            .replace(CONTROL, "")
            .replace(SPACE, " ")
            .trim()

    fun unescapeHtml(raw: String): String =
        raw.replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&#34;", "\"")
            .replace("&#x27;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")

    fun join(parts: List<String>, sourceLang: String): String {
        val normalized = parts.map(::normalize).filter { it.isNotBlank() }
        if (normalized.isEmpty()) return ""
        if (sourceLang == "ja" || sourceLang == "zh") return normalized.joinToString("")
        val output = StringBuilder(normalized.first())
        normalized.drop(1).forEach { part ->
            val previous = output.lastOrNull()
            val next = part.firstOrNull()
            if (previous != null && next != null && previous.isLetterOrDigit() && next.isLetterOrDigit()) {
                output.append(' ')
            }
            output.append(part)
        }
        return output.toString()
    }
}
