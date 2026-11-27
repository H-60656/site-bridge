package com.asmr.player.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackScopeTest {

    private fun track(hash: String, title: String, extension: String): AudioTrack =
        AudioTrack(
            hash = hash,
            workId = 1L,
            workTitle = "作品",
            title = title,
            streamUrl = "https://example.com/$hash.$extension",
            downloadUrl = "https://example.com/$hash.$extension",
            durationSec = 60.0,
            size = 1024L,
            folders = emptyList(),
        ).let { it.copy(versionGroup = AudioOrdering.tag(it)) }

    private val tracks = listOf(
        track("mp3-1", "第1章", "mp3"),
        track("mp3-2", "第2章", "mp3"),
        track("flac-1", "第1章", "flac"),
        track("flac-2", "第2章", "flac"),
        track("flac-3", "第3章", "flac"),
    )

    @Test
    fun withoutPreferenceUsesBestVersionGroupInChapterOrder() {
        val selection = PlaybackScope.select(tracks)

        assertEquals(listOf("FLAC"), selection.tracks.map { it.versionGroup }.distinct())
        assertEquals(listOf("flac-1", "flac-2", "flac-3"), selection.tracks.map { it.hash })
        assertEquals(0, selection.index)
        assertEquals(0L, selection.positionMs)
    }

    @Test
    fun preferenceKeepsItsOwnVersionGroupAndPosition() {
        val selection = PlaybackScope.select(tracks, "mp3-2", 5_000L)

        assertEquals(listOf("MP3"), selection.tracks.map { it.versionGroup }.distinct())
        assertEquals(listOf("mp3-1", "mp3-2"), selection.tracks.map { it.hash })
        assertEquals(1, selection.index)
        assertEquals(5_000L, selection.positionMs)
    }

    @Test
    fun missingPreferenceFallsBackToBestGroupFromStart() {
        val selection = PlaybackScope.select(tracks, "deleted-track", 9_000L)

        assertEquals(listOf("flac-1", "flac-2", "flac-3"), selection.tracks.map { it.hash })
        assertEquals(0, selection.index)
        assertEquals(0L, selection.positionMs)
    }
}
