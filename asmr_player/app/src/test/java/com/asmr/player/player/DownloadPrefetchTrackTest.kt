package com.asmr.player.player

import com.asmr.player.data.local.DownloadEntity
import com.asmr.player.data.local.DownloadState
import com.asmr.player.domain.ScriptLanguage
import com.asmr.player.domain.ScriptRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadPrefetchTrackTest {

    private fun entity(scripts: String = "", scriptPath: String = ""): DownloadEntity = DownloadEntity(
        trackHash = "hash",
        workId = 245055,
        workTitle = "作品",
        trackTitle = "第一轨",
        coverPath = "",
        sourceUrl = "https://example.com/a.mp3",
        fileName = "a.mp3",
        localPath = "/sdcard/a.mp3",
        localUri = "content://media/a.mp3",
        folders = "本篇/第一轨",
        scripts = scripts,
        scriptPath = scriptPath,
        totalBytes = 100,
        downloadedBytes = 100,
        state = DownloadState.DONE,
        createdAt = 1L,
    )

    @Test
    fun remoteScriptsAreKeptAndLanguageDetected() {
        val ref = ScriptRef("https://example.com/ja.srt", "第一轨", listOf("本篇"), ScriptLanguage.JA)
        val track = entity(scripts = ref.encode()).toPrefetchTrack()
        assertEquals(1, track?.scripts?.size)
        assertEquals(ScriptLanguage.JA, track?.scripts?.first()?.language)
        assertEquals("本篇", track?.folders?.first())
        assertEquals("content://media/a.mp3", track?.localPath)
    }

    @Test
    fun localScriptPathFallsBackToFileUrl() {
        val track = entity(scriptPath = "/sdcard/ja.srt").toPrefetchTrack()
        assertEquals("file:///sdcard/ja.srt", track?.scripts?.first()?.url)
    }

    @Test
    fun existingFileUrlIsNotPrefixedTwice() {
        val track = entity(scriptPath = "file:///sdcard/ja.srt").toPrefetchTrack()
        assertEquals("file:///sdcard/ja.srt", track?.scripts?.first()?.url)
    }

    @Test
    fun contentUriIsPreserved() {
        val track = entity(scriptPath = "content://docs/ja.srt").toPrefetchTrack()
        assertEquals("content://docs/ja.srt", track?.scripts?.first()?.url)
    }

    @Test
    fun missingScriptsProduceNoTrack() {
        assertNull(entity().toPrefetchTrack())
    }

    @Test
    fun backgroundScanOnlyTakesCompletedDownloadsWithScripts() {
        val ref = ScriptRef("https://example.com/ja.srt", "第一轨", listOf("本篇"), ScriptLanguage.JA)
        val done = entity(scripts = ref.encode())
        val running = entity(scripts = ref.encode()).copy(trackHash = "running", state = DownloadState.RUNNING)
        val noScript = entity().copy(trackHash = "none")
        val tracks = listOf(done, running, noScript).donePrefetchTracks()
        assertEquals(1, tracks.size)
        assertEquals("hash", tracks.first().hash)
    }
}
