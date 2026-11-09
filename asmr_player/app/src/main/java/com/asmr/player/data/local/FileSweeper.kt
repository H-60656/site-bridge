package com.asmr.player.data.local

import android.content.Context
import com.asmr.player.data.repo.LibraryRepository
import com.asmr.player.download.DownloadRuntime
import com.asmr.player.download.DownloadStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

object FileSweeper {

    suspend fun run(context: Context, library: LibraryRepository) = withContext(Dispatchers.IO) {
        var dirty = false
        library.downloads.first().forEach { entity ->
            when {
                entity.state == DownloadState.DONE &&
                    !DownloadStorage.isReadable(context, entity.storedLocation()) -> {
                    library.updateDownloadProgress(entity.trackHash, DownloadState.FAILED, 0L)
                    library.setDownloadError(entity.trackHash, "文件已丢失，请重新下载")
                    dirty = true
                }
                entity.state == DownloadState.RUNNING -> {
                    library.setDownloadState(entity.trackHash, DownloadState.QUEUED)
                    DownloadRuntime.clearState(entity.trackHash)
                    dirty = true
                }
            }
        }
        if (dirty) DownloadRuntime.startService(context)
    }
}
