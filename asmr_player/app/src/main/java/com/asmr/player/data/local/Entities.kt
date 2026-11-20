package com.asmr.player.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "favorites")
data class FavoriteEntity(
    @PrimaryKey val workId: Long,
    val title: String,
    val circle: String,
    val coverPath: String,
    val nsfw: Boolean,
    val durationSec: Double,
    val trackCount: Int,
    val savedAt: Long,
    val status: Int = FavoriteStatus.WISH,
    val hall: Boolean = false,
)

object FavoriteStatus {
    const val WISH = 0
    const val DOING = 1
    const val DONE = 2

    val all = listOf(WISH, DOING, DONE)

    fun label(status: Int): String = when (status) {
        DOING -> "在看"
        DONE -> "看完"
        else -> "想看"
    }
}

@Entity(tableName = "history", indices = [Index("workId"), Index("updatedAt")])
data class HistoryEntity(
    @PrimaryKey val workId: Long,
    val trackHash: String,
    val workTitle: String,
    val trackTitle: String,
    val coverPath: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
    val nsfw: Boolean = false,
)

@Entity(tableName = "downloads", indices = [Index("workId"), Index("state")])
data class DownloadEntity(
    @PrimaryKey val trackHash: String,
    val workId: Long,
    val workTitle: String,
    val trackTitle: String,
    val coverPath: String,
    val sourceUrl: String,
    val fileName: String,
    val localPath: String,
    val localUri: String,
    val folders: String,
    val scripts: String,
    val scriptPath: String,
    val totalBytes: Long,
    val downloadedBytes: Long,
    val state: Int,
    val createdAt: Long,
    val nsfw: Boolean = false,
    val errorMessage: String = "",
)

@Entity(tableName = "meta_translations", primaryKeys = ["kind", "source"])
data class MetaTranslationEntity(
    val kind: String,
    val source: String,
    val translated: String,
    val provider: String,
    val updatedAt: Long,
)

fun DownloadEntity.storedLocation(): String = localUri.ifBlank { localPath }

object DownloadState {
    const val QUEUED = 0
    const val RUNNING = 1
    const val DONE = 2
    const val FAILED = 3
    const val CANCELLED = 4
    const val PAUSED = 5
}
