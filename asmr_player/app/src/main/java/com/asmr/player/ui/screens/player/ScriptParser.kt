package com.asmr.player.ui.screens.player

import com.asmr.player.domain.ScriptLanguage

data class Cue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

object ScriptParser {

    private val SIMPLIFIED = "这们说时来后发体爱声双苏让觉见过还听话对开关门问间样点动实电脑欢乐头脸温软绵".toCharArray()
    private val TRADITIONAL = "這們說時來後發體愛聲雙蘇讓覺見過還聽話對開關門問間樣點動實電腦歡樂頭臉溫軟綿".toCharArray()
    private val KANA = Regex("[\\u3040-\\u30ff\\uff66-\\uff9f]")
    private val JP_PARTICLES = "のをはがにでとへ"
    private val HTML_BREAK = Regex("<br\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val HTML_TAG = Regex("<[^>]+>")
    private val TIMING = Regex("\\d{1,2}:\\d{2}(?::\\d{2})?[.,]\\d{1,3}")

    fun detect(raw: String): ScriptLanguage {
        val body = stripAss(
            raw.replace("WEBVTT", "")
                .replace(TIMING, "")
                .replace(HTML_TAG, ""),
        )
        val kana = KANA.findAll(body).count()
        val cjk = body.count { it.code in 0x4E00..0x9FFF }
        if (cjk == 0) {
            if (kana > 0) return ScriptLanguage.JA
            return if (body.count { it.isLetter() } > 0) ScriptLanguage.EN else ScriptLanguage.UNKNOWN
        }
        val particles = body.count { it in JP_PARTICLES }
        if (kana > 0 && (kana * 4 >= cjk || particles >= 2)) return ScriptLanguage.JA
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
    private val LRC_TIME = Regex("\\[(\\d{1,2}):(\\d{2})(?:[.:](\\d{1,3}))?\\]")
    private val LRC_OFFSET = Regex("\\[offset:\\s*([+-]?\\d+)\\s*\\]", RegexOption.IGNORE_CASE)
    private val NUMERIC_ENTITY = Regex("&#(x?)([0-9a-fA-F]+);")

    fun parse(raw: String): List<Cue> {
        val text = raw.replace("\r\n", "\n").replace('\r', '\n')
        val srt = parseSrt(text)
        val cues = when {
            srt.isNotEmpty() -> srt
            else -> parseLrc(text).ifEmpty { parseAss(text) }
        }
        return simplify(cues, text).sortedBy { it.startMs }
    }

    fun toSrt(cues: List<Cue>): String = cues.joinToString("\n\n") { cue ->
        "${srtTime(cue.startMs)} --> ${srtTime(cue.endMs)}\n${srtBody(cue.text)}"
    }

    private fun srtBody(text: String): String = text.lines()
        .filter { it.isNotBlank() }
        .joinToString("\n")

    private fun srtTime(millis: Long): String {
        val hour = millis / 3_600_000
        val minute = millis % 3_600_000 / 60_000
        val second = millis % 60_000 / 1_000
        val fraction = millis % 1_000
        return "%02d:%02d:%02d,%03d".format(hour, minute, second, fraction)
    }

    private fun simplify(cues: List<Cue>, text: String): List<Cue> {
        if (cues.isEmpty()) return cues
        val language = detect(text)
        if (language == ScriptLanguage.JA || language == ScriptLanguage.EN) return cues
        return cues.map { it.copy(text = ChineseScript.toSimplified(it.text)) }
    }

    private fun parseSrt(text: String): List<Cue> {
        val lines = text.lines()
        val cues = mutableListOf<Cue>()
        var index = 0
        while (index < lines.size) {
            if (!lines[index].contains("-->")) {
                index++
                continue
            }
            val parts = lines[index].split("-->", limit = 2)
            if (parts.size != 2) {
                index++
                continue
            }
            val start = srtMillis(parts[0].trim())
            if (start == null) {
                index++
                continue
            }
            val end = srtMillis(parts[1].trim())
            if (end == null) {
                index++
                continue
            }
            var bodyEnd = index + 1
            while (bodyEnd < lines.size) {
                val line = lines[bodyEnd]
                if (line.contains("-->")) break
                if (line.trimStart().startsWith("NOTE") ||
                    line.trimStart().startsWith("STYLE") ||
                    line.trimStart().startsWith("REGION")
                ) break
                if (bodyEnd > index + 1 &&
                    lines[bodyEnd - 1].isBlank() &&
                    line.trim().toIntOrNull() != null &&
                    lines.getOrNull(bodyEnd + 1)?.contains("-->") == true
                ) break
                bodyEnd++
            }
            val body = cleanText(lines.subList(index + 1, bodyEnd).joinToString("\n"))
            if (body.isNotBlank()) cues += Cue(start, end, body)
            index = bodyEnd
        }
        return cues
    }

    private fun stripAss(value: String): String {
        val out = StringBuilder(value.length)
        var depth = 0
        value.forEach { ch ->
            when {
                ch == '{' -> depth++
                ch == '}' && depth > 0 -> depth--
                depth == 0 -> out.append(ch)
            }
        }
        return out.toString()
    }

    private fun cleanText(value: String): String = decodeEntities(
        stripAss(value)
            .replace(HTML_BREAK, "\n")
            .replace(HTML_TAG, "")
            .replace("\\N", "\n")
            .replace("\\n", "\n"),
    )
        .lines()
        .joinToString("\n") { it.trim() }
        .trim()

    private fun decodeEntities(value: String): String = NUMERIC_ENTITY.replace(
        value
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'"),
    ) { match ->
        val radix = if (match.groupValues[1].isNotEmpty()) 16 else 10
        val code = match.groupValues[2].toIntOrNull(radix)
        if (code != null && Character.isValidCodePoint(code)) {
            String(Character.toChars(code))
        } else {
            match.value
        }
    }.replace("&amp;", "&")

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

    private fun parseAss(text: String): List<Cue> {
        if (!text.contains("[Events]")) return emptyList()
        val cues = mutableListOf<Cue>()
        var inEvents = false
        var format: List<String>? = null
        text.lines().forEach { raw ->
            val line = raw.trimStart()
            when {
                line.startsWith("[") -> inEvents = line.startsWith("[Events]")
                inEvents && line.startsWith("Format:") -> {
                    format = line.removePrefix("Format:").split(',').map { it.trim() }
                }
                inEvents && line.startsWith("Dialogue:") -> {
                    val fields = line.removePrefix("Dialogue:").split(',', limit = format?.size ?: 10)
                    val startIndex = format?.indexOfFirst { it.equals("Start", true) }?.takeIf { it >= 0 } ?: 1
                    val endIndex = format?.indexOfFirst { it.equals("End", true) }?.takeIf { it >= 0 } ?: 2
                    val textIndex = format?.indexOfFirst { it.equals("Text", true) }?.takeIf { it >= 0 }
                        ?: fields.lastIndex
                    if (startIndex >= fields.size || endIndex >= fields.size || textIndex >= fields.size) {
                        return@forEach
                    }
                    val start = assMillis(fields[startIndex].trim()) ?: return@forEach
                    val end = assMillis(fields[endIndex].trim()) ?: return@forEach
                    val body = cleanText(fields[textIndex])
                    if (body.isNotBlank()) cues += Cue(start, end, body)
                }
            }
        }
        return cues
    }

    private fun assMillis(value: String): Long? {
        val match = Regex("(\\d{1,2}):(\\d{2}):(\\d{2})\\.(\\d{1,3})").find(value) ?: return null
        val (h, m, s, ms) = match.destructured
        return h.toLong() * 3_600_000 + m.toLong() * 60_000 + s.toLong() * 1_000 + fraction(ms)
    }

    private fun parseLrc(text: String): List<Cue> {
        val entries = mutableListOf<Pair<Long, String>>()
        val offsetMs = LRC_OFFSET.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        text.lines().forEach { line ->
            val matches = LRC_TIME.findAll(line).toList()
            if (matches.isEmpty()) return@forEach
            // 多时间戳行（[00:12.00][00:45.00]chorus）共用同一段歌词，
            // 文本必须从最后一个时间戳之后开始截取；每个时间戳各生成一条 cue。
            val content = line.substring(matches.last().range.last + 1).trim()
            if (content.isBlank()) return@forEach
            matches.forEach { match ->
                val (m, s, ms) = match.destructured
                val start = (m.toLong() * 60_000 + s.toLong() * 1_000 + fraction(ms) + offsetMs)
                    .coerceAtLeast(0L)
                entries += start to content
            }
        }
        val sorted = entries.sortedBy { it.first }
        return sorted.mapIndexed { index, (start, content) ->
            val end = sorted.getOrNull(index + 1)?.first ?: (start + 5_000)
            Cue(start, end, content)
        }
    }
}
