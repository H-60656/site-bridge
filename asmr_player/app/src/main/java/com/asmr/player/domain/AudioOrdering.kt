package com.asmr.player.domain

object AudioOrdering {

    private val QUALITY = mapOf(
        "flac" to 60,
        "wav" to 40,
        "aiff" to 30,
        "dsf" to 30,
        "opus" to 20,
        "mp3" to 10,
        "m4a" to 10,
        "ogg" to 5,
    )
    private val BOOST = listOf("高音质", "最高音效", "96k", "48k", "24bit", "32bit", "母带", "320k", "无损", "hires", "hi-res")
    private val NO_SE = listOf("无se", "无 se", "nose", "无效果", "无音效")
    private val AUDIO_EXTENSION = Regex("(?i)(?:\\.(?:flac|wav|aiff|dsf|opus|mp3|m4a|ogg|m3u8))$")
    private val QUALITY_TOKEN = Regex("(?i)(?<![a-z0-9])\\d{1,4}\\s*(?:kbps|khz|bit|hz|k|ch|比特|声道)(?![a-z0-9])")
    private val SEASON_EPISODE = Regex("(?i)s\\s*(\\d{1,3})\\s*e\\s*(\\d{1,4})")
    private val SERIES_TOKEN = Regex("(?i)(?:cd|disc|disk|ep|part|vol)\\s*(\\d{1,4})")
    private val CHINESE_ORDINAL = Regex("第?([零〇一二三四五六七八九十百]+)(?:集|话|章|篇|轨|部|卷|季|期)")
    private val NUMBER = Regex("(?<![A-Za-z0-9])(\\d{1,4})(?![A-Za-z0-9])")
    private val PRELUDE = listOf("序章", "序言", "前言", "预告", "intro", "prologue", "opening")
    private val FINALE = listOf("终章", "尾声", "后记", "完结感言", "ending", "finale")
    private val UNNUMBERED = listOf(999_998)
    private val FINALE_KEY = listOf(999_999)

    fun tag(track: AudioTrack): String {
        val text = text(track)
        val quality = extension(track).takeIf { it in QUALITY }
            ?: QUALITY.keys.firstOrNull { text.contains(it) }
        val noSe = NO_SE.any { text.contains(it) }
        return listOfNotNull(
            quality?.uppercase(),
            if (noSe) "无SE" else null,
        ).joinToString(" · ")
    }

    fun score(track: AudioTrack): Int {
        val text = text(track)
        val fileScore = QUALITY[extension(track)] ?: 0
        val textScore = QUALITY.filterKeys { text.contains(it) }.values.maxOrNull() ?: 0
        var score = maxOf(fileScore, textScore)
        score += BOOST.count { text.contains(it) } * 8
        score -= NO_SE.count { text.contains(it) } * 35
        return score
    }

    fun bestGroup(tracks: List<AudioTrack>): List<AudioTrack> {
        if (tracks.isEmpty()) return tracks
        val groups = tracks.groupBy { it.versionGroup }
        val best = groups.maxByOrNull { (_, list) -> list.maxOf(::score) }?.key ?: return tracks
        return naturalOrder(groups[best].orEmpty())
    }

    fun apply(tracks: List<AudioTrack>, qualityFirst: Boolean): List<AudioTrack> {
        if (tracks.size < 2) return tracks
        if (!qualityFirst) return naturalOrder(tracks)
        return tracks.groupBy { it.versionGroup }
            .entries
            .sortedByDescending { (_, list) -> list.maxOf(::score) }
            .flatMap { (_, list) -> naturalOrder(list) }
    }

    private fun naturalOrder(tracks: List<AudioTrack>): List<AudioTrack> {
        if (tracks.none { orderKey(it) != UNNUMBERED }) return tracks
        return tracks.sortedWith { left, right ->
            val leftKey = orderKey(left)
            val rightKey = orderKey(right)
            when {
                leftKey == UNNUMBERED && rightKey == UNNUMBERED -> 0
                else -> compareKeys(leftKey, rightKey).takeIf { it != 0 } ?: compareTitle(left, right)
            }
        }
    }

    private fun compareTitle(left: AudioTrack, right: AudioTrack): Int {
        val byTitle = left.title.compareTo(right.title, ignoreCase = true)
        return if (byTitle != 0) byTitle else score(right).compareTo(score(left))
    }

    private fun compareKeys(left: List<Int>, right: List<Int>): Int {
        val size = minOf(left.size, right.size)
        for (index in 0 until size) {
            val byPart = left[index].compareTo(right[index])
            if (byPart != 0) return byPart
        }
        return left.size.compareTo(right.size)
    }

    private fun orderKey(track: AudioTrack): List<Int> {
        val folderKey = track.folders.flatMap(::numbersIn)
        val titleKey = numbersIn(track.title)
        val key = folderKey + titleKey
        if (key.isNotEmpty()) return key
        val title = track.title.lowercase()
        return when {
            PRELUDE.any { title.contains(it) } -> listOf(-1)
            FINALE.any { title.contains(it) } -> FINALE_KEY
            else -> UNNUMBERED
        }
    }

    private fun numbersIn(value: String): List<Int> {
        val base = AUDIO_EXTENSION.replace(value.trim(), "").trim()
        if (base.isEmpty()) return emptyList()
        val normalized = QUALITY_TOKEN.replace(base, " ")
        val withSeason = SEASON_EPISODE.replace(normalized) { match ->
            " ${match.groupValues[1]} ${match.groupValues[2]} "
        }
        val withSeries = SERIES_TOKEN.replace(withSeason) { match ->
            " ${match.groupValues[1]} "
        }
        val withChinese = CHINESE_ORDINAL.replace(withSeries) { match ->
            chineseNumber(match.groupValues[1])?.let { " $it " } ?: match.value
        }
        return NUMBER.findAll(withChinese).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
    }

    private fun chineseNumber(value: String): Int? {
        var total = 0
        var current = 0
        for (char in value) {
            when (char) {
                '百' -> {
                    total += (if (current == 0) 1 else current) * 100
                    current = 0
                }
                '十' -> {
                    total += (if (current == 0) 1 else current) * 10
                    current = 0
                }
                else -> current = when (char) {
                    '零', '〇' -> 0
                    '一' -> 1
                    '二' -> 2
                    '三' -> 3
                    '四' -> 4
                    '五' -> 5
                    '六' -> 6
                    '七' -> 7
                    '八' -> 8
                    '九' -> 9
                    else -> return null
                }
            }
        }
        return total + current
    }

    private fun extension(track: AudioTrack): String =
        listOf(track.streamUrl, track.downloadUrl, track.title)
            .asSequence()
            .map { it.substringBefore('?').substringAfterLast('.', "") }
            .firstOrNull { it.isNotEmpty() && it.length <= 5 }
            ?.lowercase()
            .orEmpty()

    private fun text(track: AudioTrack): String =
        (track.folders + track.title).joinToString(" ").lowercase()
}
