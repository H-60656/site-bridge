package com.asmr.player.ui.screens.player

import com.github.liuyueyi.quick.transfer.ChineseUtils
import com.github.liuyueyi.quick.transfer.constants.TransType

object ChineseScript {

    private val CORRECTIONS = listOf(
        "着名" to "著名",
        "着作" to "著作",
        "显着" to "显著",
        "着称" to "著称",
        "着述" to "著述",
        "着书" to "著书",
        "原着" to "原著",
        "巨着" to "巨著",
        "论着" to "论著",
        "编着" to "编著",
        "遗着" to "遗著",
        "着者" to "著者",
        "着录" to "著录",
        "着译" to "著译",
        "着文" to "著文",
        "乾着" to "干着",
    )

    @Volatile
    private var loaded = false

    fun toSimplified(text: String): String {
        if (text.isBlank()) return text
        return runCatching {
            ensureLoaded()
            val converted = ChineseUtils.tw2s(text)
            CORRECTIONS.fold(converted) { value, (from, to) -> value.replace(from, to) }
        }.getOrDefault(text)
    }

    fun preload() {
        runCatching { ensureLoaded() }
    }

    @Synchronized
    private fun ensureLoaded() {
        if (loaded) return
        ChineseUtils.preLoad(true, TransType.TAIWAN_TO_SIMPLE)
        loaded = true
    }
}
