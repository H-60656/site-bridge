package com.asmr.player.ui.screens.player

import com.asmr.player.data.translate.TranslationText
import com.asmr.player.data.translate.TranslationValidator

object TranslatedScriptValidator {

    fun isUsable(original: String, translated: String, sourceLang: String): Boolean {
        val originalCues = ScriptParser.parse(original)
        val translatedCues = ScriptParser.parse(translated)
        if (originalCues.isEmpty() || originalCues.size != translatedCues.size) return false
        return originalCues.indices.all { index ->
            originalCues[index].startMs == translatedCues[index].startMs &&
                (
                    !TranslationText.needsTranslation(originalCues[index].text) ||
                        TranslationValidator.isTranslated(
                            originalCues[index].text,
                            translatedCues[index].text,
                            sourceLang,
                        )
                    )
        }
    }
}
