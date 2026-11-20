package com.asmr.player.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface FavoriteDao {

    @Query("SELECT * FROM favorites ORDER BY savedAt DESC")
    fun observeAll(): Flow<List<FavoriteEntity>>

    @Query("SELECT * FROM favorites WHERE workId = :workId LIMIT 1")
    suspend fun find(workId: Long): FavoriteEntity?

    @Query("SELECT workId FROM favorites")
    fun observeIds(): Flow<List<Long>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: FavoriteEntity)

    @Query("UPDATE favorites SET status = :status WHERE workId = :workId")
    suspend fun updateStatus(workId: Long, status: Int)

    @Query("UPDATE favorites SET hall = :hall WHERE workId = :workId")
    suspend fun updateHall(workId: Long, hall: Boolean)

    @Query("DELETE FROM favorites WHERE workId = :workId")
    suspend fun delete(workId: Long)
}

@Dao
interface HistoryDao {

    @Query("SELECT * FROM history ORDER BY updatedAt DESC LIMIT 200")
    fun observeAll(): Flow<List<HistoryEntity>>

    @Query("SELECT * FROM history")
    suspend fun all(): List<HistoryEntity>

    @Query("SELECT * FROM history WHERE trackHash = :hash LIMIT 1")
    suspend fun find(hash: String): HistoryEntity?

    @Query("SELECT * FROM history WHERE workId = :workId LIMIT 1")
    suspend fun findWork(workId: Long): HistoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: HistoryEntity)

    @Query("DELETE FROM history")
    suspend fun clear()

    @Query("DELETE FROM history WHERE workId = :workId")
    suspend fun delete(workId: Long)
}

@Dao
interface DownloadDao {

    @Query("SELECT * FROM downloads ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads WHERE state = :state ORDER BY createdAt ASC")
    suspend fun byState(state: Int): List<DownloadEntity>

    @Query("SELECT * FROM downloads WHERE workId = :workId ORDER BY createdAt ASC")
    suspend fun byWork(workId: Long): List<DownloadEntity>

    @Query("SELECT * FROM downloads WHERE trackHash = :hash LIMIT 1")
    suspend fun find(hash: String): DownloadEntity?

    @Query("SELECT * FROM downloads WHERE trackHash IN (:hashes)")
    suspend fun byHashes(hashes: List<String>): List<DownloadEntity>

    @Query("UPDATE downloads SET localPath = :path, localUri = '' WHERE trackHash = :hash")
    suspend fun updateFilePath(hash: String, path: String)

    @Query("UPDATE downloads SET localUri = :uri, localPath = '' WHERE trackHash = :hash")
    suspend fun updateFileUri(hash: String, uri: String)

    @Query("UPDATE downloads SET scriptPath = :path WHERE trackHash = :hash")
    suspend fun updateScriptPath(hash: String, path: String)

    @Query("UPDATE downloads SET fileName = :name WHERE trackHash = :hash")
    suspend fun updateFileName(hash: String, name: String)

    @Query("UPDATE downloads SET trackHash = :newHash, trackTitle = :title, workTitle = :workTitle WHERE trackHash = :oldHash")
    suspend fun rekey(oldHash: String, newHash: String, title: String, workTitle: String)

    // 只清"失败/已取消"的占位记录。DONE 行是已下载列表的唯一数据源，删掉会让文件失去入口。
    @Query("DELETE FROM downloads WHERE state IN (3, 4)")
    suspend fun deleteFailedAndCancelled()

    @Query("UPDATE downloads SET state = :state WHERE trackHash = :hash")
    suspend fun updateState(hash: String, state: Int)

    @Query("UPDATE downloads SET state = :state, downloadedBytes = :bytes WHERE trackHash = :hash")
    suspend fun updateProgress(hash: String, state: Int, bytes: Long)

    @Transaction
    suspend fun finishDownload(hash: String, path: String, isUri: Boolean, name: String, bytes: Long) {
        if (isUri) updateFileUri(hash, path) else updateFilePath(hash, path)
        updateFileName(hash, name)
        updateProgress(hash, DownloadState.DONE, bytes)
    }

    @Query("UPDATE downloads SET state = :state, errorMessage = :message WHERE trackHash = :hash")
    suspend fun markFailed(hash: String, state: Int, message: String)

    @Query("UPDATE downloads SET errorMessage = :message WHERE trackHash = :hash")
    suspend fun updateError(hash: String, message: String)

    @Query("DELETE FROM downloads WHERE workId = :workId")
    suspend fun deleteWork(workId: Long)

    @Query("DELETE FROM downloads WHERE trackHash = :hash")
    suspend fun delete(hash: String)

    @Query("SELECT * FROM downloads WHERE localPath = :path OR localUri = :path LIMIT 1")
    suspend fun findByPath(path: String): DownloadEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: DownloadEntity)
}

@Dao
interface MetaTranslationDao {

    @Query("SELECT * FROM meta_translations")
    fun observeAll(): Flow<List<MetaTranslationEntity>>

    @Query("SELECT * FROM meta_translations")
    suspend fun all(): List<MetaTranslationEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<MetaTranslationEntity>)
}
