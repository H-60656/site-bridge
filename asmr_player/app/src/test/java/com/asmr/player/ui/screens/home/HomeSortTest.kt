package com.asmr.player.ui.screens.home

import com.asmr.player.domain.WorkItem
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeSortTest {

    private fun work(
        id: Long,
        title: String,
        duration: Double = 0.0,
        rate: Double = 0.0,
        downloads: Int = 0,
        nsfw: Boolean = false,
        subtitle: Boolean = false,
    ): WorkItem = WorkItem(
        id = id,
        title = title,
        circleName = "",
        nsfw = nsfw,
        releaseDate = null,
        durationSec = duration,
        dlCount = downloads,
        rate = rate,
        tags = emptyList(),
        coverPath = "",
        thumbPath = "",
        languageLabel = null,
        hasSubtitle = subtitle,
    )

    @Test
    fun defaultKeepsSourceOrderAndSkipsHiddenAndRecommended() {
        val items = listOf(work(1, "b"), work(2, "a", nsfw = true), work(3, "c"))
        val shown = HomeSort.visible(items, HomeSort.DEFAULT, hideNsfw = true, recommendedIds = setOf(3))
        assertEquals(listOf(1L), shown.map { it.id })
    }

    @Test
    fun titleSortUsesDisplayTitleAndStableId() {
        val items = listOf(work(2, "原文二"), work(1, "原文一"), work(3, "原文三"))
        val shown = HomeSort.visible(
            items = items,
            mode = HomeSort.TITLE,
            hideNsfw = false,
            recommendedIds = emptySet(),
            titleOf = { if (it.id == 2L) "A" else "B" },
        )
        assertEquals(listOf(2L, 1L, 3L), shown.map { it.id })
    }

    @Test
    fun durationSortPutsUnknownDurationLast() {
        val items = listOf(work(1, "a", duration = 0.0), work(2, "b", duration = 60.0), work(3, "c", duration = 30.0))
        val shown = HomeSort.visible(items, HomeSort.DURATION, false, emptySet())
        assertEquals(listOf(2L, 3L, 1L), shown.map { it.id })
    }

    @Test
    fun rateSortBreaksTieByDownloadsThenId() {
        val items = listOf(work(3, "a", rate = 4.5, downloads = 10), work(2, "b", rate = 4.5, downloads = 20), work(1, "c", rate = 3.0))
        val shown = HomeSort.visible(items, HomeSort.RATE, false, emptySet())
        assertEquals(listOf(2L, 3L, 1L), shown.map { it.id })
    }

    @Test
    fun subtitleFilterSelectsWorksWithOrWithoutSubtitles() {
        val items = listOf(
            work(1, "a", subtitle = true),
            work(2, "b", subtitle = false),
            work(3, "c", subtitle = true),
        )
        val only = HomeSort.visible(
            items = items,
            mode = HomeSort.DEFAULT,
            hideNsfw = false,
            recommendedIds = emptySet(),
            subtitleFilter = HomeSort.SUBTITLE_ONLY,
        )
        val none = HomeSort.visible(
            items = items,
            mode = HomeSort.DEFAULT,
            hideNsfw = false,
            recommendedIds = emptySet(),
            subtitleFilter = HomeSort.SUBTITLE_NONE,
        )
        assertEquals(listOf(1L, 3L), only.map { it.id })
        assertEquals(listOf(2L), none.map { it.id })
    }
}
