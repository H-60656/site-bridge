package com.asmr.player.ui.screens.player

import com.asmr.player.data.translate.OnlineTranslator
import com.asmr.player.data.translate.TranslationConfig

object JapaneseScript {

    suspend fun translate(
        cues: List<Cue>,
        config: TranslationConfig,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): List<Cue> {
        if (cues.isEmpty()) return cues
        val texts = cues.map { it.text }
        val translated = OnlineTranslator.translate(texts, config, onProgress)
        return cues.mapIndexed { index, cue ->
            val value = translated.getOrNull(index).orEmpty()
            if (cue.text.isBlank() || value.isBlank()) cue else cue.copy(text = value)
        }
    }

    suspend fun test(config: TranslationConfig): String = OnlineTranslator.test(config)
}
