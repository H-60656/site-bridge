package com.asmr.player.player

data class AbLoopRange(
    val startMs: Long,
    val endMs: Long,
) {
    val valid: Boolean
        get() = startMs >= 0 && endMs - startMs >= MIN_SPAN_MS

    fun clampedTo(durationMs: Long): AbLoopRange? {
        if (durationMs < MIN_SPAN_MS) return null
        val boundedEnd = endMs.coerceIn(MIN_SPAN_MS, durationMs)
        val boundedStart = startMs.coerceIn(0L, boundedEnd - MIN_SPAN_MS)
        return AbLoopRange(boundedStart, boundedEnd).takeIf { it.valid }
    }

    fun shouldLoop(positionMs: Long): Boolean = valid && positionMs >= endMs

    companion object {
        const val MIN_SPAN_MS = 1_000L
        val NONE = AbLoopRange(-1L, -1L)
    }
}
