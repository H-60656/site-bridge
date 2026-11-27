package com.asmr.player.domain

object PlaybackScope {

    data class Selection(
        val tracks: List<AudioTrack>,
        val index: Int,
        val positionMs: Long,
    )

    fun select(
        tracks: List<AudioTrack>,
        preferredHash: String? = null,
        preferredPositionMs: Long = 0L,
    ): Selection {
        if (tracks.isEmpty()) return Selection(emptyList(), 0, 0L)
        val ordered = AudioOrdering.apply(tracks, qualityFirst = false)
        val preferred = preferredHash?.let { hash -> ordered.firstOrNull { it.hash == hash } }
        val scoped = preferred
            ?.versionGroup
            ?.takeIf { it.isNotBlank() }
            ?.let { group -> ordered.filter { it.versionGroup == group } }
            ?: AudioOrdering.bestGroup(ordered)
        val index = preferred
            ?.let { track -> scoped.indexOfFirst { it.hash == track.hash } }
            ?.takeIf { it >= 0 }
            ?: 0
        val position = if (preferred != null && index >= 0) preferredPositionMs.coerceAtLeast(0L) else 0L
        return Selection(scoped, index, position)
    }
}
