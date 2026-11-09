package com.asmr.player.ui.screens.player

data class Cue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

enum class ScriptLanguage(val label: String, val rank: Int) {
    HANS("简体中文", 0),
    HANT("繁体中文", 1),
    UNKNOWN("中文", 2),
    JA("日文", 3),
    EN("英文", 4),
}

object ScriptParser {

    private val SIMPLIFIED = "这们说时来后发体爱声双苏让觉见过还听话对开关门问间样点动实电脑欢乐头脸温软绵".toCharArray()
    private val TRADITIONAL = "這們說時來後發體愛聲雙蘇讓覺見過還聽話對開關門問間樣點動實電腦歡樂頭臉溫軟綿".toCharArray()
    private val KANA = Regex("[\\u3040-\\u30ff]")

    fun detect(raw: String): ScriptLanguage {
        val body = raw.replace("WEBVTT", "").replace(Regex("\\d{2}:\\d{2}:\\d{2}[.,]\\d{1,3}"), "")
        val kana = KANA.findAll(body).count()
        val cjk = body.count { it.code in 0x4E00..0x9FFF }
        if (cjk == 0) return if (body.count { it.isLetter() } > 20) ScriptLanguage.EN else ScriptLanguage.UNKNOWN
        if (kana * 5 > cjk) return ScriptLanguage.JA
        val hans = SIMPLIFIED.count { body.contains(it) }
        val hant = TRADITIONAL.count { body.contains(it) }
        return when {
            hans > hant -> ScriptLanguage.HANS
            hant > hans -> ScriptLanguage.HANT
            else -> ScriptLanguage.UNKNOWN
        }
    }

    private val FULL_TIME = Regex("(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})")
    private val SHORT_TIME = Regex("(\\d{1,2}):(\\d{2})[,.](\\d{1,3})")
    private val LRC_TIME = Regex("\\[(\\d{1,2}):(\\d{2})(?:[.:](\\d{1,3}))?]")

    fun parse(raw: String): List<Cue> {
        val text = raw.replace("\r\n", "\n")
        val srt = parseSrt(text)
        if (srt.isNotEmpty()) return srt
        return parseLrc(text)
    }

    private fun parseSrt(text: String): List<Cue> {
        val cues = mutableListOf<Cue>()
        val blocks = text.split(Regex("\\n\\s*\\n"))
        blocks.forEach { block ->
            val lines = block.trim().lines()
            if (lines.isEmpty()) return@forEach
            val timeLine = lines.firstOrNull { it.contains("-->") } ?: return@forEach
            val parts = timeLine.split("-->")
            if (parts.size != 2) return@forEach
            val start = srtMillis(parts[0].trim()) ?: return@forEach
            val end = srtMillis(parts[1].trim()) ?: return@forEach
            val body = lines.dropWhile { it != timeLine }.drop(1).joinToString("\n").trim()
            if (body.isNotBlank()) cues += Cue(start, end, body)
        }
        return cues
    }

    private fun srtMillis(value: String): Long? {
        val full = FULL_TIME.find(value)
        if (full != null) {
            val (h, m, s, ms) = full.destructured
            return h.toLong() * 3_600_000 + m.toLong() * 60_000 + s.toLong() * 1_000 + fraction(ms)
        }
        val short = SHORT_TIME.find(value)
        if (short != null) {
            val (m, s, ms) = short.destructured
            return m.toLong() * 60_000 + s.toLong() * 1_000 + fraction(ms)
        }
        return null
    }

    /** 把 1–3 位毫秒片段补足到毫秒（"5"→500，"05"→50，"005"→5）。 */
    private fun fraction(raw: String): Long {
        if (raw.isEmpty()) return 0L
        return raw.padEnd(3, '0').toLong()
    }

    private fun parseLrc(text: String): List<Cue> {
        val entries = mutableListOf<Pair<Long, String>>()
        text.lines().forEach { line ->
            val matches = LRC_TIME.findAll(line).toList()
            if (matches.isEmpty()) return@forEach
            // 多时间戳行（[00:12.00][00:45.00]chorus）共用同一段歌词，
            // 文本必须从最后一个时间戳之后开始截取；每个时间戳各生成一条 cue。
            val content = line.substring(matches.last().range.last + 1).trim()
            matches.forEach { match ->
                val (m, s, ms) = match.destructured
                entries += (m.toLong() * 60_000 + s.toLong() * 1_000 + fraction(ms)) to content
            }
        }
        val sorted = entries.sortedBy { it.first }
        return sorted.mapIndexed { index, (start, content) ->
            val end = sorted.getOrNull(index + 1)?.first ?: (start + 5_000)
            Cue(start, end, content)
        }
    }
}
