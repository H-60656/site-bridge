package com.asmr.player.ui.screens.player

import com.asmr.player.data.translate.OnlineTranslator
import com.asmr.player.data.translate.TranslationConfig
import com.asmr.player.data.translate.TranslationText
import com.asmr.player.data.translate.TranslationValidator
import kotlinx.coroutines.CancellationException

object JapaneseScript {

    private const val BATCH_SIZE = 8
    private const val RETRY_BATCH_SIZE = 4

    suspend fun translate(
        cues: List<Cue>,
        config: TranslationConfig,
        sourceLang: String = "ja",
        priorityStartMs: Long = 0L,
        onProgress: (List<Cue>, Int, Int) -> Unit = { _, _, _ -> },
    ): List<Cue> = translateSegmentsWith(
        cues = cues,
        sourceLang = sourceLang,
        translator = { texts -> OnlineTranslator.translate(texts, config, sourceLang = sourceLang) },
        priorityStartMs = priorityStartMs,
        onProgress = onProgress,
    )

    internal suspend fun translateSegmentsWith(
        cues: List<Cue>,
        sourceLang: String,
        translator: suspend (List<String>) -> List<String>,
        priorityStartMs: Long = 0L,
        onProgress: (List<Cue>, Int, Int) -> Unit = { _, _, _ -> },
    ): List<Cue> {
        if (cues.isEmpty()) return cues
        val ordered = cues.sortedBy { it.startMs }
        val segments = SubtitleTranslationData.segments(ordered, sourceLang)
        val result = ordered.toMutableList()
        val failed = mutableListOf<Int>()
        var done = 0
        segmentRanges(segments, priorityStartMs).forEach { range ->
            val batch = range.map { segments[it] }
            val translated = translateBatch(translator, batch.map { it.text })
            batch.forEachIndexed { offset, segment ->
                val value = translated?.getOrNull(offset).orEmpty().trim()
                if (value.isNotBlank() && valid(segment.text, value, sourceLang)) {
                    val pieces = SubtitleTranslationData.distribute(segment, value)
                    if (pieces.size == segment.cueCount && pieces.all { it.isNotBlank() }) {
                        segment.range.forEachIndexed { index, cueIndex ->
                            result[cueIndex] = ordered[cueIndex].copy(text = pieces[index])
                        }
                    } else {
                        failed += range.first + offset
                    }
                } else {
                    failed += range.first + offset
                }
            }
            done += batch.sumOf { it.cueCount }
            onProgress(result.toList(), done, ordered.size)
        }
        failed.distinct().chunked(RETRY_BATCH_SIZE).forEach { indexes ->
            val batch = indexes.map { segments[it] }
            val translated = translateBatch(translator, batch.map { it.text })
            batch.forEachIndexed { offset, segment ->
                val value = translated?.getOrNull(offset).orEmpty().trim()
                if (value.isNotBlank() && valid(segment.text, value, sourceLang)) {
                    val pieces = SubtitleTranslationData.distribute(segment, value)
                    if (pieces.size == segment.cueCount && pieces.all { it.isNotBlank() }) {
                        segment.range.forEachIndexed { index, cueIndex ->
                            result[cueIndex] = ordered[cueIndex].copy(text = pieces[index])
                        }
                    }
                }
            }
            onProgress(result.toList(), ordered.size, ordered.size)
        }
        val unresolved = ordered.indices.filter { index ->
            result[index].text == ordered[index].text && TranslationText.needsTranslation(ordered[index].text)
        }
        if (unresolved.isNotEmpty()) {
            val fallback = translateWith(
                cues = unresolved.map { ordered[it] },
                sourceLang = sourceLang,
                translator = translator,
            ) { partial, done, total ->
                unresolved.forEachIndexed { offset, index ->
                    partial.getOrNull(offset)?.let { result[index] = it }
                }
                onProgress(result.toList(), ordered.size - unresolved.size + done, ordered.size)
            }
            unresolved.forEachIndexed { offset, index ->
                fallback.getOrNull(offset)?.let { result[index] = it }
            }
            onProgress(result.toList(), ordered.size, ordered.size)
        }
        return result
    }

    internal suspend fun translateWith(
        cues: List<Cue>,
        sourceLang: String,
        translator: suspend (List<String>) -> List<String>,
        priorityStartMs: Long = 0L,
        onProgress: (List<Cue>, Int, Int) -> Unit = { _, _, _ -> },
    ): List<Cue> {
        if (cues.isEmpty()) return cues
        val ordered = cues.sortedBy { it.startMs }
        val result = ordered.toMutableList()
        val failed = mutableListOf<Int>()
        var done = 0
        batchRanges(ordered, priorityStartMs).forEach { range ->
            val batch = range.map { ordered[it] }
            val translated = translateBatch(translator, batch.map { it.text })
            batch.forEachIndexed { offset, cue ->
                if (!TranslationText.needsTranslation(cue.text)) return@forEachIndexed
                val value = translated?.getOrNull(offset).orEmpty().trim()
                if (valid(cue.text, value, sourceLang)) {
                    result[range.first + offset] = cue.copy(text = value)
                } else {
                    failed += range.first + offset
                }
            }
            done += batch.size
            onProgress(result.toList(), done, ordered.size)
        }
        failed.distinct().chunked(RETRY_BATCH_SIZE).forEach { indexes ->
            val batch = indexes.map { ordered[it] }
            val translated = translateBatch(translator, batch.map { it.text })
            batch.forEachIndexed { offset, cue ->
                if (!TranslationText.needsTranslation(cue.text)) return@forEachIndexed
                val value = translated?.getOrNull(offset).orEmpty().trim()
                if (valid(cue.text, value, sourceLang)) {
                    result[indexes[offset]] = cue.copy(text = value)
                }
            }
            onProgress(result.toList(), ordered.size, ordered.size)
        }
        return result
    }

    private suspend fun translateBatch(
        translator: suspend (List<String>) -> List<String>,
        texts: List<String>,
    ): List<String>? = try {
        translator(texts)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        null
    }

    private fun valid(source: String, target: String, sourceLang: String): Boolean =
        TranslationValidator.isTranslated(source, target, sourceLang)

    private fun segmentRanges(segments: List<SubtitleTranslationData.Segment>, priorityStartMs: Long): List<IntRange> {
        if (segments.isEmpty()) return emptyList()
        val start = if (priorityStartMs > 0L) {
            segments.indexOfLast { it.cues.first().startMs <= priorityStartMs }.coerceAtLeast(0)
        } else {
            0
        }
        val ranges = mutableListOf<IntRange>()
        var cursor = start
        while (cursor < segments.size) {
            val end = (cursor + BATCH_SIZE).coerceAtMost(segments.size)
            ranges += cursor until end
            cursor = end
        }
        var left = start
        while (left > 0) {
            val from = (left - BATCH_SIZE).coerceAtLeast(0)
            ranges += from until left
            left = from
        }
        return ranges
    }

    private fun batchRanges(cues: List<Cue>, priorityStartMs: Long): List<IntRange> {
        if (cues.isEmpty()) return emptyList()
        val start = if (priorityStartMs > 0L) {
            cues.indexOfLast { it.startMs <= priorityStartMs }.coerceAtLeast(0)
        } else {
            0
        }
        val ranges = mutableListOf<IntRange>()
        var cursor = start
        while (cursor < cues.size) {
            val end = (cursor + BATCH_SIZE).coerceAtMost(cues.size)
            ranges += cursor until end
            cursor = end
        }
        var left = start
        while (left > 0) {
            val from = (left - BATCH_SIZE).coerceAtLeast(0)
            ranges += from until left
            left = from
        }
        return ranges
    }

    suspend fun test(config: TranslationConfig): String = OnlineTranslator.test(config)
}
