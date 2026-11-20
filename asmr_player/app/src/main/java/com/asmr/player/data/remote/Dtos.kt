package com.asmr.player.data.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class TagDto(
    val id: Long? = null,
    val name: String = "",
)

@Serializable
data class VaDto(
    val id: String? = null,
    val name: String = "",
)

@Serializable
data class CircleDto(
    val id: Long? = null,
    val name: String = "",
)

@Serializable
data class LanguageEditionDto(
    val lang: String = "",
    val label: String = "",
)

@Serializable
data class TranslationInfoDto(
    val lang: String = "",
)

@Serializable
data class WorkDto(
    val id: Long,
    val title: String = "",
    val name: String = "",
    @SerialName("circle_id") val circleId: Long? = null,
    val nsfw: Boolean = false,
    val release: String? = null,
    @SerialName("create_date") val createDate: String? = null,
    @SerialName("dl_count") val dlCount: Int = 0,
    val price: Int = 0,
    @SerialName("rate_average_2dp") val rate: Double = 0.0,
    @SerialName("rate_count") val rateCount: Int = 0,
    val duration: Double = 0.0,
    val tags: List<TagDto> = emptyList(),
    val vas: List<VaDto> = emptyList(),
    val circle: CircleDto? = null,
    @SerialName("has_subtitle") val hasSubtitle: Boolean = false,
    @SerialName("language_editions") val languageEditions: List<LanguageEditionDto> = emptyList(),
    @SerialName("cover_url") val coverUrl: String? = null,
    @SerialName("thumbnail_url") val thumbnailUrl: String? = null,
    @SerialName("mainCoverUrl") val mainCoverUrl: String? = null,
    @SerialName("samCoverUrl") val samCoverUrl: String? = null,
    @SerialName("thumbnailCoverUrl") val thumbnailCoverUrl: String? = null,
    @SerialName("translation_info") val translationInfo: TranslationInfoDto? = null,
)

@Serializable
data class PaginationDto(
    val currentPage: Int = 1,
    val pageSize: Int = 20,
    val totalCount: Int = 0,
)

@Serializable
data class WorkPageDto(
    val works: List<WorkDto> = emptyList(),
    val recommended: List<WorkDto> = emptyList(),
    val pagination: PaginationDto = PaginationDto(),
)

@Serializable
data class PopularRequest(
    val keyword: String = " ",
    val page: Int = 1,
    val pageSize: Int = 20,
    val subtitle: Int = 0,
    val localSubtitledWorks: List<String> = emptyList(),
    val withPlaylistStatus: List<String> = emptyList(),
)

@Serializable
data class TrackDto(
    val hash: String = "",
    val title: String = "",
    @SerialName("work_id") val workId: String = "",
    @SerialName("work_title") val workTitle: String = "",
    @SerialName("stream_url") val streamUrl: String = "",
    @SerialName("download_url") val downloadUrl: String = "",
    val duration: Double = 0.0,
    val size: Long = 0,
    val folders: List<String> = emptyList(),
)

@Serializable
data class TrackNodeDto(
    val type: String = "",
    val title: String = "",
    val hash: String = "",
    val children: List<TrackNodeDto> = emptyList(),
    val work: TrackWorkDto? = null,
    val workTitle: String = "",
    @SerialName("mediaStreamUrl") val mediaStreamUrl: String = "",
    @SerialName("mediaDownloadUrl") val mediaDownloadUrl: String = "",
    val duration: Double = 0.0,
    val size: Long = 0,
)

@Serializable
data class TrackWorkDto(
    val id: Long = 0L,
    @SerialName("source_id") val sourceId: String? = null,
    @SerialName("source_type") val sourceType: String? = null,
)

@Serializable
data class TrackListDto(
    @SerialName("work_id") val workId: String = "",
    val count: Int = 0,
    val tracks: List<TrackDto> = emptyList(),
)

@Serializable
data class HealthDto(
    val ok: Boolean = false,
    val detail: String? = null,
)
