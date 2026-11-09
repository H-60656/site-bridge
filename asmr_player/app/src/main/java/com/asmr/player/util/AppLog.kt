package com.asmr.player.util

import android.content.Context
import android.os.Build
import android.util.Log
import com.asmr.player.AsmrApp
import com.asmr.player.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

object AppLog {

    private const val MAX_BYTES = 2L * 1024 * 1024
    private const val FILE_NAME = "app.log"
    private const val BACKUP_NAME = "app.log.1"

    private val timeFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }

    private val lineTime = Regex("^(\\d{2})-(\\d{2}) (\\d{2}):(\\d{2}):(\\d{2})\\.(\\d{3})")

    private fun threadName(): String {
        val thread = Thread.currentThread()
        return "${thread.id}:${thread.name.take(16)}"
    }

    fun d(tag: String, message: String) = write("D", tag, message, null)

    fun i(tag: String, message: String) = write("I", tag, message, null)

    fun w(tag: String, message: String, error: Throwable? = null) = write("W", tag, message, error)

    fun e(tag: String, message: String, error: Throwable? = null) = write("E", tag, message, error)

    fun section(title: String) = write("I", "APP", "===== $title =====", null)

    private fun write(level: String, tag: String, message: String, error: Throwable?) {
        val line = buildString {
            append(timeFormat.get()!!.format(Date()))
            append(" [").append(threadName()).append("] ")
            append(level).append('/').append(tag).append(' ')
            append(message)
            error?.let {
                append('\n')
                append(Log.getStackTraceString(it))
            }
        }
        when (level) {
            "E" -> Log.e(tag, message, error)
            "W" -> Log.w(tag, message, error)
            "D" -> Log.d(tag, message)
            else -> Log.i(tag, message)
        }
        runCatching { appendToFile("$line\n") }
    }

    @Synchronized
    private fun appendToFile(text: String) {
        val context = runCatching { AsmrApp.instance }.getOrNull() ?: return
        val dir = logDir(context)
        val file = File(dir, FILE_NAME)
        file.appendText(text)
        if (file.length() <= MAX_BYTES) return
        val backup = File(dir, BACKUP_NAME)
        if (backup.exists()) backup.delete()
        file.copyTo(backup, overwrite = true)
        file.delete()
    }

    private fun logDir(context: Context): File =
        File(context.filesDir, "logs").apply { if (!exists()) mkdirs() }

    fun cleanup(retentionDays: Int) {
        val context = runCatching { AsmrApp.instance }.getOrNull() ?: return
        val cutoff = System.currentTimeMillis() - retentionDays.coerceIn(1, 90) * 24L * 3600 * 1000
        val dir = logDir(context)
        listOf(FILE_NAME, BACKUP_NAME).forEach { name ->
            val file = File(dir, name)
            if (!file.exists()) return@forEach
            runCatching {
                val lines = file.readLines()
                val kept = filterSince(lines, cutoff)
                if (kept.size == lines.size) return@forEach
                if (kept.isEmpty()) {
                    file.delete()
                } else {
                    file.writeText(kept.joinToString("\n", postfix = "\n"))
                }
                Log.i("LOG", "清理过时日志 $name：${lines.size} 行 -> ${kept.size} 行")
            }
        }
    }

    fun dump(hours: Int = 24): String {
        val context = runCatching { AsmrApp.instance }.getOrNull()
        val window = hours.coerceIn(1, 168)
        val header = buildString {
            appendLine("应用：com.asmr.player ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("设备：${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            appendLine("范围：最近 $window 小时")
            appendLine("模式：${runCatching { context?.let { AsmrApp.instance.asmr.mode.value.name } }.getOrNull() ?: "unknown"}")
            appendLine("-----")
        }
        if (context == null) return header
        val cutoff = System.currentTimeMillis() - window * 3600L * 1000
        val dir = logDir(context)
        val body = buildString {
            listOf(BACKUP_NAME, FILE_NAME).forEach { name ->
                val file = File(dir, name)
                if (!file.exists()) return@forEach
                val kept = runCatching { filterSince(file.readLines(), cutoff) }.getOrElse {
                    listOf("<读取失败:${it.message}>")
                }
                if (kept.isEmpty()) return@forEach
                appendLine("##### $name（范围内 ${kept.size} 行）#####")
                appendLine(kept.joinToString("\n"))
            }
        }
        return header + body.ifBlank { "最近 $window 小时内暂无日志\n" }
    }

    private fun filterSince(lines: List<String>, cutoff: Long): List<String> {
        val kept = ArrayList<String>(lines.size)
        var keeping = false
        lines.forEach { line ->
            val match = lineTime.find(line)
            if (match != null) keeping = timestampOf(match) >= cutoff
            if (keeping) kept.add(line)
        }
        return kept
    }

    private fun timestampOf(match: MatchResult): Long {
        val now = Calendar.getInstance()
        val calendar = Calendar.getInstance().apply {
            clear()
            set(
                now.get(Calendar.YEAR),
                match.groupValues[1].toInt() - 1,
                match.groupValues[2].toInt(),
                match.groupValues[3].toInt(),
                match.groupValues[4].toInt(),
                match.groupValues[5].toInt(),
            )
            set(Calendar.MILLISECOND, match.groupValues[6].toInt())
        }
        if (calendar.timeInMillis > System.currentTimeMillis() + 24L * 3600 * 1000) {
            calendar.add(Calendar.YEAR, -1)
        }
        return calendar.timeInMillis
    }

    fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                write(
                    "E",
                    "CRASH",
                    "uncaught in ${thread.name}: ${error.javaClass.name}: ${error.message}",
                    error,
                )
            }
            previous?.uncaughtException(thread, error)
        }
    }
}
