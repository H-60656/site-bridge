package com.asmr.player.data.repo

import com.asmr.player.data.remote.TrackDto
import com.asmr.player.data.remote.TrackNodeDto
import com.asmr.player.data.remote.Upstream
import com.asmr.player.data.remote.WorkDto
import com.asmr.player.domain.AudioTrack
import com.asmr.player.domain.ScriptRef
import com.asmr.player.domain.WorkItem

private val audioExtensions = setOf("wav", "mp3", "m4a", "flac", "ogg", "opus", "aac")

fun WorkDto.toWorkItem(): WorkItem {
    val editionLabel = languageEditions
        .firstOrNull { it.lang == translationInfo?.lang }
        ?.label
        ?.takeIf { it.isNotBlank() }
        ?: languageEditions.firstOrNull()?.label?.takeIf { it.isNotBlank() }
    return WorkItem(
        id = id,
        title = title.ifBlank { "未命名作品" },
        circleName = (circle?.name ?: name).ifBlank { "未知社团" },
        nsfw = nsfw,
        releaseDate = release?.takeIf { it.isNotBlank() } ?: createDate?.takeIf { it.isNotBlank() },
        durationSec = duration,
        dlCount = dlCount,
        rate = rate,
        tags = tags.map { it.name }.filter { it.isNotBlank() }.take(4),
        coverPath = Upstream.coverUrl(id, "main"),
        thumbPath = Upstream.coverUrl(id, "240x240"),
        languageLabel = editionLabel,
        hasSubtitle = hasSubtitle,
    )
}

fun TrackDto.toAudioTrack(): AudioTrack = AudioTrack(
    hash = hash,
    workId = workId.toLongOrNull() ?: 0L,
    workTitle = workTitle,
    title = title.ifBlank { hash },
    streamUrl = streamUrl,
    downloadUrl = downloadUrl.ifBlank { streamUrl },
    durationSec = duration,
    size = size,
    folders = folders,
    versionGroup = folders.joinToString(" / "),
)

fun List<TrackNodeDto>.toAudioTracks(hasSubtitle: Boolean = false): List<AudioTrack> {
    val scripts = mutableMapOf<String, MutableList<ScriptRef>>()
    val folderScripts = mutableMapOf<String, MutableList<ScriptRef>>()
    val allScripts = mutableListOf<ScriptRef>()
    val audios = mutableListOf<AudioTrack>()

    fun scriptKey(title: String): String {
        var key = title.substringBeforeLast('.').substringBefore('：').substringBefore(':').trim()
        if (key.substringAfterLast('.', "").lowercase() in audioExtensions) {
            key = key.substringBeforeLast('.').trim()
        }
        return key
    }

    fun folderKey(path: List<String>): String = path.joinToString("/")

    fun walk(nodes: List<TrackNodeDto>, folders: List<String>) {
        nodes.forEach { node ->
            when (node.type) {
                "folder" -> walk(node.children, folders + node.title)
                "text" -> {
                    val url = node.mediaStreamUrl.ifBlank { node.mediaDownloadUrl }
                    if (url.isNotBlank()) {
                        val ref = ScriptRef(
                            url = url,
                            title = node.title,
                            folders = folders,
                        )
                        scripts.getOrPut(scriptKey(node.title)) { mutableListOf() } += ref
                        folderScripts.getOrPut(folderKey(folders) + "|" + scriptKey(node.title)) {
                            mutableListOf()
                        } += ref
                        allScripts += ref
                    }
                }
                "audio" -> audios += AudioTrack(
                    hash = node.hash,
                    workId = node.work?.id ?: 0L,
                    workTitle = node.workTitle,
                    title = node.title.ifBlank { node.hash },
                    streamUrl = node.mediaStreamUrl.ifBlank { node.mediaDownloadUrl },
                    downloadUrl = node.mediaDownloadUrl.ifBlank { node.mediaStreamUrl },
                    durationSec = node.duration,
                    size = node.size,
                    folders = folders,
                    versionGroup = folders.joinToString(" / ").ifBlank { "默认" },
                )
                else -> walk(node.children, folders)
            }
        }
    }
    walk(this, emptyList())
    return audios.map { track ->
        val key = scriptKey(track.title)
        val matched = (
            folderScripts[folderKey(track.folders) + "|" + key].orEmpty() +
                scripts[key].orEmpty()
            ).distinctBy { it.url }.sortedBy { it.language.rank }
        track.copy(scripts = matched.ifEmpty {
            if (hasSubtitle && audios.size == 1) allScripts.sortedBy { it.language.rank } else emptyList()
        })
    }
}
