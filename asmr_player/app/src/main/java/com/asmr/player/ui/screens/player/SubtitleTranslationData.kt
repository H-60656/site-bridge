package com.asmr.player.ui.screens.player

import com.asmr.player.data.translate.TranslationText

internal object SubtitleTranslationData {

    private const val MAX_SEGMENT_CUES = 3
    private const val MAX_SEGMENT_CHARS = 180
    private const val MAX_GAP_MS = 700L
    private const val MIN_OVERLAP_MS = -1_000L
    private const val SHORT_FRAGMENT_CHARS = 8
    private val TERMINAL = Regex("[。！？!?…]+[\"'”’」』）)]*$")
    private val CONTINUATION = Regex("[,，、…—―~〜-]$")
    private val FINAL = Regex(
        "(ました|ません|ます|です|でした|でしょう|だろう|ください|くださる|でしょ|だろ|た|て|で|る|い|か|ね|よ|わ|な|の|たい|ない|れる|られる|ず|から|けど|ので|のに|なら|たら|ば|し|たり|ながら)$",
    )
    private val CLAUSE = Regex("(?<=[，。！？；：、])")
    private val BOUNDARY = setOf('，', '。', '！', '？', '；', '：', '、')

    data class Segment(
        val range: IntRange,
        val text: String,
        val cues: List<Cue>,
    ) {
        val cueCount: Int
            get() = range.last - range.first + 1
    }

    fun segments(cues: List<Cue>, sourceLang: String): List<Segment> {
        if (cues.isEmpty()) return emptyList()
        val result = mutableListOf<Segment>()
        var start = 0
        while (start < cues.size) {
            var end = start
            var chars = TranslationText.normalize(cues[start].text).length
            while (end + 1 < cues.size) {
                val currentEnd = end - start + 1
                if (currentEnd >= MAX_SEGMENT_CUES) break
                val current = TranslationText.normalize(cues[end].text)
                if (TERMINAL.containsMatchIn(current) || !canContinue(current)) break
                val gap = cues[end + 1].startMs - cues[end].endMs
                if (gap > MAX_GAP_MS || gap < MIN_OVERLAP_MS) break
                val next = TranslationText.normalize(cues[end + 1].text)
                if (next.isBlank() || chars + next.length > MAX_SEGMENT_CHARS) break
                end += 1
                chars += next.length
            }
            result += Segment(
                range = start..end,
                text = TranslationText.join(cues.subList(start, end + 1).map { it.text }, sourceLang),
                cues = cues.subList(start, end + 1),
            )
            start = end + 1
        }
        return result
    }

    fun distribute(segment: Segment, translated: String): List<String> {
        val clean = translated.trim()
        val count = segment.cueCount
        if (count <= 1) return listOf(clean)
        if (clean.isEmpty()) return List(count) { "" }
        if (clean.length < count) return listOf(clean) + List(count - 1) { "" }
        val clauses = clean.split(CLAUSE).map { it.trim() }.filter { it.isNotBlank() }
        if (clauses.size == count) return clauses
        val weights = segment.cues.map { TranslationText.normalize(it.text).length.coerceAtLeast(1) }
        val total = weights.sum()
        val output = mutableListOf<String>()
        var start = 0
        var accumulated = 0
        for (index in 0 until count - 1) {
            accumulated += weights[index]
            val remaining = count - index - 1
            val max = clean.length - remaining
            val target = (clean.length * accumulated / total).coerceIn(start + 1, max)
            val boundary = boundaryNear(clean, start, target, max)
            output += clean.substring(start, boundary).trim()
            start = boundary
        }
        output += clean.substring(start).trim()
        return output
    }

    private fun canContinue(text: String): Boolean =
        CONTINUATION.containsMatchIn(text) ||
            (text.length <= SHORT_FRAGMENT_CHARS && !FINAL.containsMatchIn(text))

    private fun boundaryNear(text: String, start: Int, target: Int, max: Int): Int {
        val window = (text.length / 8).coerceAtLeast(3)
        val lower = (target - window).coerceAtLeast(start + 1)
        for (index in target downTo lower) {
            if (index <= max && text[index - 1] in BOUNDARY) return index
        }
        return target
    }
}
