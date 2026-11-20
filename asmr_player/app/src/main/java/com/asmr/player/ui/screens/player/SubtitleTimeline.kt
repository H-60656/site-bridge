package com.asmr.player.ui.screens.player

object SubtitleTimeline {

    fun activeIndex(cues: List<Cue>, positionMs: Long, offsetMs: Int = 0): Int {
        if (cues.isEmpty()) return -1
        val adjusted = positionMs - offsetMs
        if (adjusted < 0) return -1
        return cues.indexOfLast { adjusted >= it.startMs && adjusted < it.endMs }
    }

    fun activeCue(cues: List<Cue>, positionMs: Long, offsetMs: Int = 0): Cue? {
        val index = activeIndex(cues, positionMs, offsetMs)
        return cues.getOrNull(index)
    }
}
