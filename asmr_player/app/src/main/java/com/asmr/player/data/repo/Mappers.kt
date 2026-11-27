package com.asmr.player.data.repo

import com.asmr.player.data.remote.TrackDto
import com.asmr.player.data.remote.TrackNodeDto
import com.asmr.player.data.remote.Upstream
import com.asmr.player.data.remote.WorkDto
import com.asmr.player.domain.AudioOrdering
import com.asmr.player.domain.AudioTrack
import com.asmr.player.domain.ScriptRef
import com.asmr.player.domain.SourceId
import com.asmr.player.domain.WorkItem
import com.asmr.player.domain.scriptTitleKey

fun WorkDto.toWorkItem(): WorkItem {
    val editionLabel = languageEditions
        .firstOrNull { it.lang == translationInfo?.lang }
        ?.label
        ?.takeIf { it.isNotBlank() }
        ?: languageEditions.firstOrNull()?.label?.takeIf { it.isNotBlank() }
    val source = SourceId.ofId(id)
    val directCover = mainCoverUrl?.takeIf { it.isNotBlank() }
        ?: coverUrl?.takeIf { it.isNotBlank() }
    val directThumb = thumbnailCoverUrl?.takeIf { it.isNotBlank() }
        ?: directCover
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
        coverPath = if (source != SourceId.ASMR_ONE) {
            directCover.orEmpty()
        } else {
            Upstream.coverUrl(id, "main")
        },
        thumbPath = if (source != SourceId.ASMR_ONE) {
            directThumb.orEmpty()
        } else {
            Upstream.coverUrl(id, "240x240")
        },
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
).let { it.copy(versionGroup = AudioOrdering.tag(it)) }

fun List<TrackNodeDto>.toAudioTracks(hasSubtitle: Boolean = false): List<AudioTrack> {
    val scripts = mutableMapOf<String, MutableList<ScriptRef>>()
    val folderScripts = mutableMapOf<String, MutableList<ScriptRef>>()
    val folderTexts = mutableMapOf<String, MutableList<ScriptRef>>()
    val folderAudios = mutableMapOf<String, MutableList<AudioTrack>>()
    val folderAudioIndex = mutableMapOf<String, MutableMap<String, Int>>()
    val allScripts = mutableListOf<ScriptRef>()
    val audios = mutableListOf<AudioTrack>()

    fun folderKey(path: List<String>): String = path.joinToString("/")

    fun walk(nodes: List<TrackNodeDto>, folders: List<String>) {
        nodes.forEach { node ->
            when (node.type) {
                "folder" -> walk(node.children, folders + node.title)
                "text" -> {
                    val urls = listOf(node.mediaStreamUrl, node.mediaDownloadUrl)
                        .filter { it.isNotBlank() }
                        .distinct()
                    urls.forEach { url ->
                        val ref = ScriptRef(
                            url = url,
                            title = node.title,
                            folders = folders,
                        )
                        scripts.getOrPut(scriptTitleKey(node.title)) { mutableListOf() } += ref
                        folderScripts.getOrPut(folderKey(folders) + "|" + scriptTitleKey(node.title)) {
                            mutableListOf()
                        } += ref
                        if (ref.url == urls.firstOrNull()) {
                            folderTexts.getOrPut(folderKey(folders)) { mutableListOf() } += ref
                        }
                        allScripts += ref
                    }
                }
                "audio" -> {
                    val track = AudioTrack(
                        hash = node.hash,
                        workId = node.work?.id ?: 0L,
                        workTitle = node.workTitle,
                        title = node.title.ifBlank { node.hash },
                        streamUrl = node.mediaStreamUrl.ifBlank { node.mediaDownloadUrl },
                        downloadUrl = node.mediaDownloadUrl.ifBlank { node.mediaStreamUrl },
                        durationSec = node.duration,
                        size = node.size,
                        folders = folders,
                    ).let { it.copy(versionGroup = AudioOrdering.tag(it)) }
                    audios += track
                    val folder = folderKey(folders)
                    val folderList = folderAudios.getOrPut(folder) { mutableListOf() }
                    folderAudioIndex.getOrPut(folder) { mutableMapOf() }[track.hash] = folderList.size
                    folderList += track
                }
                else -> walk(node.children, folders)
            }
        }
    }
    walk(this, emptyList())
    return audios.map { track ->
        val key = scriptTitleKey(track.title)
        val folder = folderKey(track.folders)
        val position = folderAudioIndex[folder]?.get(track.hash) ?: -1
        val folderMatch = folderScripts[folder + "|" + key].orEmpty()
        val positional = folderTexts[folder]
            ?.getOrNull(position)
            ?.copy(title = track.title)
        val crossPositional = if (folderMatch.isEmpty() && positional == null) {
            val folderAudioCount = folderAudios[folder]?.size ?: 0
            folderTexts.mapNotNull { (otherFolder, texts) ->
                if (otherFolder == folder || folderAudios[otherFolder]?.size != folderAudioCount) {
                    null
                } else {
                    texts.getOrNull(position)?.copy(title = track.title)
                }
            }
        } else {
            emptyList()
        }
        val globalMatch = if (track.folders.isEmpty()) scripts[key].orEmpty() else emptyList()
        val matched = (folderMatch + listOfNotNull(positional) + crossPositional + globalMatch)
            .distinctBy { it.url }
            .sortedBy { it.language.rank }
        track.copy(scripts = matched.ifEmpty {
            if (hasSubtitle && audios.size == 1 && track.folders.isEmpty()) {
                allScripts.sortedBy { it.language.rank }
            } else {
                emptyList()
            }
        })
    }
}
