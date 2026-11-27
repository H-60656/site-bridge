package com.asmr.player.data.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioTuningTest {

    @Test
    fun unknownPresetFallsBackToOff() {
        assertEquals(AudioPreset.OFF, AudioPreset.fromId("unknown"))
        assertEquals(AudioPreset.BASS, AudioPreset.fromId("bass"))
    }

    @Test
    fun allPresetsUseSupportedBands() {
        val allowed = setOf(60, 230, 910, 3_600, 14_000)
        AudioPreset.entries.forEach { preset ->
            assertTrue(preset.bandGains().keys.all { it in allowed })
        }
    }

    @Test
    fun offPresetHasNoBands() {
        assertTrue(AudioPreset.OFF.bandGains().isEmpty())
    }

    @Test
    fun frequencyUsesNearestBandGain() {
        assertEquals(5f, AudioPreset.BASS.gainForFrequency(60), 0.001f)
        assertEquals(5f, AudioPreset.BASS.gainForFrequency(100), 0.001f)
        assertEquals(2f, AudioPreset.BASS.gainForFrequency(230), 0.001f)
        assertEquals(0f, AudioPreset.BASS.gainForFrequency(14_000), 0.001f)
    }
}
