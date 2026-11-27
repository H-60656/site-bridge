package com.asmr.player.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BookmarkCodecTest {

    @Test
    fun roundTripKeepsPositionAndLabel() {
        val items = listOf(
            TrackBookmark(12_000L, 100L, "耳语"),
            TrackBookmark(3_000L, 200L, "开头"),
        )
        val decoded = BookmarkCodec.decode(BookmarkCodec.encode(items))
        assertEquals(listOf(items[1], items[0]), decoded)
    }

    @Test
    fun labelWithSeparatorsSurvives() {
        val item = TrackBookmark(5_000L, 300L, "第一段\t第二段\n换行")
        val decoded = BookmarkCodec.decode(BookmarkCodec.encode(listOf(item)))
        assertEquals(item, decoded.single())
    }

    @Test
    fun malformedLinesAreIgnored() {
        val decoded = BookmarkCodec.decode("bad\n-1\t100\tx\n5000\t0\tx\n7000\t900\tok")
        assertEquals(listOf(TrackBookmark(7_000L, 900L, "ok")), decoded)
    }

    @Test
    fun mergeKeepsBothSourcesAndDeduplicatesByCreatedAt() {
        val existing = listOf(TrackBookmark(2_000L, 10L, "旧"), TrackBookmark(8_000L, 20L, "旧2"))
        val incoming = listOf(TrackBookmark(1_000L, 30L, "新"), TrackBookmark(9_000L, 10L, "重复"))
        val merged = BookmarkCodec.merge(existing, incoming)
        assertEquals(listOf(1_000L, 2_000L, 8_000L), merged.map { it.positionMs })
        assertEquals(listOf("新", "旧", "旧2"), merged.map { it.label })
    }

    @Test
    fun mergeRespectsLimitAndKeepsHighestPositions() {
        val items = (1..150L).map { TrackBookmark(it * 1_000L, it, "b$it") }
        val merged = BookmarkCodec.merge(emptyList(), items, limit = 100)
        assertEquals(100, merged.size)
        assertEquals(51_000L, merged.first().positionMs)
        assertEquals(150_000L, merged.last().positionMs)
    }

    @Test
    fun duplicateCreatedAtIsDeduplicated() {
        val raw = "1000\t10\ta\n2000\t10\tb"
        val decoded = BookmarkCodec.decode(raw)
        assertEquals(1, decoded.size)
        assertTrue(decoded.single().positionMs in setOf(1_000L, 2_000L))
    }
}
