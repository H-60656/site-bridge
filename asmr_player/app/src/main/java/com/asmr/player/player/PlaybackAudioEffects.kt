package com.asmr.player.player

import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import com.asmr.player.data.prefs.AudioPreset
import com.asmr.player.data.prefs.AudioTuning
import com.asmr.player.util.AppLog

class PlaybackAudioEffects {

    private var sessionId = 0
    private var loudness: LoudnessEnhancer? = null
    private var equalizer: Equalizer? = null
    private var tuning = AudioTuning()

    fun attach(audioSessionId: Int) {
        if (audioSessionId <= 0 || audioSessionId == sessionId) return
        release()
        sessionId = audioSessionId
        loudness = runCatching { LoudnessEnhancer(audioSessionId) }
            .onFailure { AppLog.w("AUDIO", "音量增益不可用", it) }
            .getOrNull()
        equalizer = runCatching { Equalizer(0, audioSessionId) }
            .onFailure { AppLog.w("AUDIO", "均衡器不可用", it) }
            .getOrNull()
        apply(tuning)
    }

    fun apply(value: AudioTuning) {
        tuning = value
        val gain = value.gainDb.coerceIn(0, AudioTuning.MAX_GAIN_DB)
        indicate(loudness, gain > 0)
        runCatching { loudness?.setTargetGain(gain * 100) }
            .onFailure { AppLog.w("AUDIO", "设置音量增益失败 gain=$gain", it) }
        val preset = value.preset
        indicate(equalizer, preset != AudioPreset.OFF)
        runCatching {
            val effect = equalizer ?: return@runCatching
            if (preset == AudioPreset.OFF) return@runCatching
            val range = effect.bandLevelRange
            val low = range.getOrNull(0)?.toInt() ?: -2_000
            val high = range.getOrNull(1)?.toInt() ?: 2_000
            for (band in 0 until effect.numberOfBands.toInt()) {
                val center = effect.getCenterFreq(band.toShort())
                val target = preset.gainForFrequency(center)
                val level = (target * 100).toInt().coerceIn(low, high).toShort()
                effect.setBandLevel(band.toShort(), level)
            }
        }.onFailure { AppLog.w("AUDIO", "设置均衡器失败 preset=${preset.id}", it) }
    }

    fun release() {
        runCatching { loudness?.release() }
        runCatching { equalizer?.release() }
        loudness = null
        equalizer = null
        sessionId = 0
    }

    private fun indicate(effect: android.media.audiofx.AudioEffect?, enabled: Boolean) {
        runCatching { effect?.enabled = enabled }
    }
}
