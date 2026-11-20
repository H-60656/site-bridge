package com.asmr.player.ui.screens.player

import com.asmr.player.data.translate.ChineseText

object ChineseScript {

    fun toSimplified(text: String): String = ChineseText.toSimplified(text)

    fun preload() = ChineseText.preload()
}
