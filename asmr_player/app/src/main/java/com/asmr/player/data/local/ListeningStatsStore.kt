package com.asmr.player.data.local

import android.content.Context
import java.time.LocalDate
import java.util.Locale

data class ListeningStats(
    val totalMs: Long = 0L,
    val todayMs: Long = 0L,
)

data class DailyListening(
    val date: LocalDate,
    val durationMs: Long,
)

fun formatListeningDuration(milliseconds: Long): String {
    if (milliseconds < 60_000L) return "<1 分钟"
    val minutes = milliseconds / 60_000L
    if (minutes < 60L) return "$minutes 分钟"
    val hours = minutes / 60.0
    return String.format(Locale.US, "%.1f 小时", hours)
}

class ListeningStatsStore(context: Context) {

    private val prefs = context.getSharedPreferences("listening_stats", Context.MODE_PRIVATE)
    private var pendingMs = 0L

    @Synchronized
    fun add(durationMs: Long) {
        if (durationMs <= 0L) return
        pendingMs += durationMs
        if (pendingMs >= FLUSH_MS) flush()
    }

    @Synchronized
    fun snapshot(): ListeningStats {
        val today = LocalDate.now().toString()
        return ListeningStats(
            totalMs = prefs.getLong(KEY_TOTAL, 0L) + pendingMs,
            todayMs = prefs.getLong(keyForDay(today), 0L) + pendingMs,
        )
    }

    @Synchronized
    fun recentDays(days: Int = 7): List<DailyListening> {
        val count = days.coerceIn(1, 31)
        val today = LocalDate.now()
        return (count - 1 downTo 0).map { offset ->
            val date = today.minusDays(offset.toLong())
            val stored = prefs.getLong(keyForDay(date.toString()), 0L)
            DailyListening(date, stored + if (offset == 0) pendingMs else 0L)
        }
    }

    @Synchronized
    fun persist() {
        flush()
    }

    private fun flush() {
        if (pendingMs <= 0L) return
        val duration = pendingMs
        pendingMs = 0L
        val today = LocalDate.now().toString()
        val total = prefs.getLong(KEY_TOTAL, 0L) + duration
        val daily = prefs.getLong(keyForDay(today), 0L) + duration
        prefs.edit()
            .putLong(KEY_TOTAL, total)
            .putLong(keyForDay(today), daily)
            .apply()
    }

    private fun keyForDay(day: String): String = "day_$day"

    companion object {
        private const val KEY_TOTAL = "total_ms"
        private const val FLUSH_MS = 60_000L
    }
}
