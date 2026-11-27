package com.asmr.player.data.prefs

import kotlin.math.abs

enum class AudioPreset(val id: String, val label: String) {
    OFF("off", "关闭"),
    BASS("bass", "低音增强"),
    VOCAL("vocal", "人声清晰"),
    NIGHT("night", "夜间柔和");

    fun gainForFrequency(centerHz: Int): Float =
        bandGains().minByOrNull { abs(it.key - centerHz) }?.value ?: 0f

    fun bandGains(): Map<Int, Float> = when (this) {
        OFF -> emptyMap()
        BASS -> mapOf(60 to 5f, 230 to 2f, 910 to -1f, 3_600 to 0f, 14_000 to 0f)
        VOCAL -> mapOf(60 to -3f, 230 to -1f, 910 to 3f, 3_600 to 4f, 14_000 to 1f)
        NIGHT -> mapOf(60 to -5f, 230 to -2f, 910 to 1f, 3_600 to 2f, 14_000 to -1f)
    }

    companion object {
        fun fromId(id: String): AudioPreset = entries.firstOrNull { it.id == id } ?: OFF
    }
}

data class AudioTuning(
    val gainDb: Int = 0,
    val preset: AudioPreset = AudioPreset.OFF,
) {
    companion object {
        const val MAX_GAIN_DB = 12
    }
}
