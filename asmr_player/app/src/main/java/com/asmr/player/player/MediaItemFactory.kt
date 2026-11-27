package com.asmr.player.player

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.asmr.player.AsmrApp
import com.asmr.player.data.remote.ApiUrls
import com.asmr.player.data.remote.BaseUrl
import com.asmr.player.data.remote.EchTunnel
import com.asmr.player.data.remote.SourceMode
import com.asmr.player.domain.AudioTrack
import com.asmr.player.domain.SourceId
import com.asmr.player.domain.orderedForPlayback
import com.asmr.player.download.AudioSniffer
import com.asmr.player.download.DownloadFiles
import java.io.File

object PlaybackExtras {
    const val KEY_WORK_ID = "work_id"
    const val KEY_COVER_PATH = "cover_path"
    const val KEY_TRACK_HASH = "track_hash"
    const val KEY_SCRIPTS = "scripts"
    const val KEY_NSFW = "nsfw"
    const val KEY_SOURCE_WORK_TITLE = "source_work_title"
    const val KEY_SOURCE_TRACK_TITLE = "source_track_title"
}

object MediaItemFactory {

    fun create(
        track: AudioTrack,
        baseUrl: String,
        coverPath: String,
        localPath: String?,
        mode: SourceMode,
        nsfw: Boolean = false,
        displayTitle: String = track.title,
        displayWorkTitle: String = track.workTitle,
    ): MediaItem {
        val localUri = validLocalUri(localPath)
        val remoteUri = if (SourceId.isMoon(track.workId)) {
            Uri.parse(EchTunnel.wrap(track.streamUrl))
        } else if (mode == SourceMode.PROXY && BaseUrl.isUsable(baseUrl)) {
            Uri.parse(ApiUrls.stream(baseUrl, track.streamUrl))
        } else {
            Uri.parse(EchTunnel.wrap(track.streamUrl))
        }
        val absolute = remoteUri.takeIf { !it.scheme.isNullOrBlank() }
            ?: Uri.parse(track.streamUrl)
        val remote = absolute.takeIf { !it.scheme.isNullOrBlank() }
            ?: Uri.parse("https://api.asmr.one/api/media/stream/${track.hash}")
        val uri = localUri ?: remote
        val artwork = ApiUrls.resolveCover(coverPath, baseUrl, mode).takeIf { it.isNotBlank() }
        val extras = Bundle().apply {
            putLong(PlaybackExtras.KEY_WORK_ID, track.workId)
            putString(PlaybackExtras.KEY_COVER_PATH, coverPath)
            putString(PlaybackExtras.KEY_TRACK_HASH, track.hash)
            putString(PlaybackExtras.KEY_SCRIPTS, track.scripts.orderedForPlayback().joinToString("\n") { it.encode() })
            putBoolean(PlaybackExtras.KEY_NSFW, nsfw)
            putString(PlaybackExtras.KEY_SOURCE_WORK_TITLE, track.workTitle)
            putString(PlaybackExtras.KEY_SOURCE_TRACK_TITLE, track.title)
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(displayTitle)
            .setArtist(displayWorkTitle)
            .setAlbumTitle(track.folders.joinToString(" / "))
            .setArtworkUri(if (nsfw) null else artwork?.let(Uri::parse))
            .setIsPlayable(true)
            .setExtras(extras)
            .build()
        com.asmr.player.util.AppLog.i(
            "PLAY",
            "媒体地址 scheme=${uri.scheme} local=${localUri != null} ${uri.toString().take(80)}",
        )
        com.asmr.player.util.AppLog.i(
            "COVER",
            "媒体封面 work=${track.workId} path=${coverPath.ifBlank { "空" }.take(60)} " +
                "url=${artwork?.take(70) ?: "空"} nsfw=$nsfw",
        )
        return MediaItem.Builder()
            .setUri(uri)
            .setMediaId(track.hash)
            .setMediaMetadata(metadata)
            .build()
    }

    private fun validLocalUri(path: String?): Uri? {
        if (path.isNullOrBlank()) return null
        return if (path.startsWith("content:")) {
            val uri = Uri.parse(path)
            if (looksLikeAudio(uri)) uri else null
        } else {
            val file = File(path)
            if (!file.exists() || file.length() <= 0L) return null
            val header = DownloadFiles.readHeader(file)
            if (header.isEmpty() || AudioSniffer.extension(header) == null) return null
            Uri.fromFile(file)
        }
    }

    private fun looksLikeAudio(uri: Uri): Boolean = runCatching {
        AsmrApp.instance.contentResolver.openInputStream(uri)?.use { stream ->
            val buffer = ByteArray(12)
            val read = stream.read(buffer)
            read > 0 && AudioSniffer.extension(buffer.copyOf(read)) != null
        } ?: false
    }.getOrDefault(false)
}
