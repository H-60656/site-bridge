package com.asmr.player.domain

data class WorkItem(
    val id: Long,
    val title: String,
    val circleName: String,
    val nsfw: Boolean,
    val releaseDate: String?,
    val durationSec: Double,
    val dlCount: Int,
    val rate: Double,
    val tags: List<String>,
    val coverPath: String,
    val thumbPath: String,
    val languageLabel: String?,
    val hasSubtitle: Boolean = false,
)

data class WorkPage(
    val items: List<WorkItem>,
    val page: Int,
    val totalCount: Int,
)

data class ScriptRef(
    val url: String,
    val title: String,
    val folders: List<String>,
    val language: ScriptLanguage = ScriptLanguageRules.infer(title, folders),
) {
    fun encode(): String = url + "\u0001" + folders.joinToString("/") + "\u0001" + title + "\u0001" + language.name

    companion object {
        fun decode(raw: String): List<ScriptRef> = raw.lines()
            .filter { it.contains('\u0001') }
            .mapNotNull { line ->
                val parts = line.split('\u0001')
                val url = parts.getOrNull(0).orEmpty()
                if (url.isBlank()) return@mapNotNull null
                val folderPath = parts.getOrNull(1).orEmpty()
                val title = parts.getOrNull(2).orEmpty()
                val language = parts.getOrNull(3)
                    ?.let { runCatching { ScriptLanguage.valueOf(it) }.getOrNull() }
                    ?: ScriptLanguageRules.infer(title, folderPath.split("/").filter { it.isNotBlank() })
                ScriptRef(
                    url = url,
                    title = title,
                    folders = folderPath.split("/").filter { it.isNotBlank() },
                    language = language,
                )
            }
    }
}

fun List<ScriptRef>.orderedForPlayback(): List<ScriptRef> =
    sortedWith(compareBy({ it.language.rank }, { it.folders.joinToString("/") }, { it.title }))

data class AudioTrack(
    val hash: String,
    val workId: Long,
    val workTitle: String,
    val title: String,
    val streamUrl: String,
    val downloadUrl: String,
    val durationSec: Double,
    val size: Long,
    val folders: List<String>,
    val versionGroup: String = "",
    val localPath: String? = null,
    val scripts: List<ScriptRef> = emptyList(),
    val nsfw: Boolean = false,
)

data class TrackGroup(
    val name: String,
    val tracks: List<AudioTrack>,
)

data class WorkDetail(
    val work: WorkItem,
    val tracks: List<AudioTrack>,
    val authorNames: List<String>,
    val price: Int,
    val rateCount: Int,
)
