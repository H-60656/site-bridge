package com.asmr.player.domain

object AudioOrdering {

    private val HIGH = listOf("flac" to 60, "wav" to 40, "aiff" to 30, "dsf" to 30, "mp3" to 10)
    private val BOOST = listOf("高音质", "最高音效", "96k", "48k", "24bit", "32bit", "母带")
    private val NO_SE = listOf("无se", "无 se", "nose", "无效果", "无音效")

    fun tag(track: AudioTrack): String {
        val text = (track.folders + track.title).joinToString(" ").lowercase()
        val quality = when {
            text.contains("flac") -> "FLAC"
            text.contains("wav") -> "WAV"
            text.contains("mp3") -> "MP3"
            text.contains("aiff") -> "AIFF"
            else -> ""
        }
        val noSe = NO_SE.any { text.contains(it) }
        return listOfNotNull(quality.ifBlank { null }, if (noSe) "无SE" else null).joinToString(" · ")
    }

    fun score(track: AudioTrack): Int {
        val text = (track.folders + track.title).joinToString(" ").lowercase()
        var score = HIGH.sumOf { (token, value) -> if (text.contains(token)) value else 0 }
        score += BOOST.count { text.contains(it) } * 8
        score -= NO_SE.count { text.contains(it) } * 35
        return score
    }

    fun bestGroup(tracks: List<AudioTrack>): List<AudioTrack> {
        if (tracks.isEmpty()) return tracks
        val groups = tracks.groupBy { it.versionGroup }
        val best = groups.maxByOrNull { (_, list) -> list.maxOf(::score) }?.key ?: return tracks
        return groups[best].orEmpty()
    }

    fun apply(tracks: List<AudioTrack>, qualityFirst: Boolean): List<AudioTrack> =
        if (!qualityFirst) tracks else tracks.sortedByDescending(::score)
}
