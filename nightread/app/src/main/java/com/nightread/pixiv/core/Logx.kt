package com.nightread.pixiv.core

import android.content.Context
import android.os.Build
import com.nightread.pixiv.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

object Logx {

    private const val MAX_BYTES = 2L * 1024 * 1024
    private const val MAX_LINES = 800
    private const val FILE_NAME = "nightread.log"
    private const val BACKUP_NAME = "nightread.old.log"

    private val stamps = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }
    private val lineTime = Regex("^(\\d{2})-(\\d{2}) (\\d{2}):(\\d{2}):(\\d{2})\\.(\\d{3})")
    private val lock = Any()
    private val buffer = ArrayDeque<String>()
    private var directory: File? = null

    fun init(context: Context) {
        if (directory != null) return
        directory = File(context.filesDir, "logs").apply { mkdirs() }
        section("会话开始 v${BuildConfig.VERSION_NAME}")
        i("App", deviceLine())
        val retention = context.getSharedPreferences("nightread_settings", Context.MODE_PRIVATE)
            .getInt("log_retention_days", 14)
        cleanup(retention)
    }

    fun file(): File? = directory?.let { File(it, FILE_NAME) }

    fun i(tag: String, message: String) = write("I", tag, message, null)

    fun w(tag: String, message: String, error: Throwable? = null) = write("W", tag, message, error)

    fun e(tag: String, message: String, error: Throwable? = null) = write("E", tag, message, error)

    fun section(title: String) = write("I", "APP", "===== $title =====", null)

    private fun deviceLine(): String {
        val model = "${Build.MANUFACTURER} ${Build.MODEL}"
        return "设备=$model Android=${Build.VERSION.RELEASE}(SDK ${Build.VERSION.SDK_INT}) 版本=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})"
    }

    private fun threadName(): String {
        val thread = Thread.currentThread()
        return "${thread.id}:${thread.name.take(14)}"
    }

    fun snapshot(): String = synchronized(lock) { buffer.joinToString("\n") }

    fun exportText(hours: Int = 24): String {
        val window = hours.coerceIn(1, 168)
        val header = buildString {
            appendLine("应用：${BuildConfig.APPLICATION_ID} ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine(deviceLine())
            appendLine("时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            appendLine("范围：最近 $window 小时")
            appendLine("-----")
        }
        val cutoff = System.currentTimeMillis() - window * 3600L * 1000
        val body = buildString {
            val root = directory
            if (root != null) {
                listOf(BACKUP_NAME, FILE_NAME).forEach { name ->
                    val target = File(root, name)
                    if (!target.exists()) return@forEach
                    val kept = runCatching { filterSince(target.readLines(), cutoff) }.getOrDefault(emptyList())
                    if (kept.isEmpty()) return@forEach
                    appendLine("##### $name（范围内 ${kept.size} 行）#####")
                    appendLine(kept.joinToString("\n"))
                }
            }
            if (isEmpty()) {
                val kept = synchronized(lock) { filterSince(buffer.toList(), cutoff) }
                appendLine(kept.joinToString("\n"))
            }
        }
        return header + body.ifBlank { "最近 $window 小时内暂无日志\n" }
    }

    fun cleanup(retentionDays: Int) {
        val root = directory ?: return
        val cutoff = System.currentTimeMillis() - retentionDays.coerceIn(1, 90) * 24L * 3600 * 1000
        listOf(FILE_NAME, BACKUP_NAME).forEach { name ->
            val target = File(root, name)
            if (!target.exists()) return@forEach
            runCatching {
                val lines = target.readLines()
                val kept = filterSince(lines, cutoff)
                if (kept.size == lines.size) return@runCatching
                if (kept.isEmpty()) target.delete() else target.writeText(kept.joinToString("\n", postfix = "\n"))
            }
        }
    }

    private fun filterSince(lines: List<String>, cutoff: Long): List<String> {
        val kept = ArrayList<String>(lines.size)
        var keeping = false
        lines.forEach { line ->
            val match = lineTime.find(line)
            if (match != null) keeping = stampOf(match) >= cutoff
            if (keeping) kept.add(line)
        }
        return kept
    }

    private fun stampOf(match: MatchResult): Long {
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

    private fun write(level: String, tag: String, message: String, error: Throwable?) {
        val line = buildString {
            append(stamps.get()!!.format(Date()))
            append(" [").append(threadName()).append("] ")
            append(level).append('/').append(tag).append(": ").append(message)
            if (error != null) append('\n').append(stackOf(error))
        }
        synchronized(lock) {
            buffer.addLast(line)
            while (buffer.size > MAX_LINES) buffer.removeFirst()
            val target = file() ?: return
            runCatching {
                if (target.length() > MAX_BYTES) {
                    val backup = File(target.parentFile, BACKUP_NAME)
                    if (backup.exists()) backup.delete()
                    target.copyTo(backup, overwrite = true)
                    target.delete()
                }
                target.appendText(line + "\n")
            }
        }
    }

    fun stackOf(error: Throwable): String {
        val writer = StringWriter()
        error.printStackTrace(PrintWriter(writer))
        return writer.toString()
    }
}
