package com.asmr.player.data.local

import android.content.Context
import com.asmr.player.AsmrApp
import com.asmr.player.data.repo.LibraryRepository
import com.asmr.player.download.DownloadRuntime
import com.asmr.player.download.DownloadStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

object FileSweeper {

    suspend fun run(context: Context, library: LibraryRepository) = withContext(Dispatchers.IO) {
        var dirty = false
        val tree = runCatching { AsmrApp.instance.settings.settings.first().downloadTree }.getOrDefault("")
        val treeLost = tree.isNotBlank() && !DownloadStorage.hasTreePermission(context, tree)
        library.downloads.first().forEach { entity ->
            val location = entity.storedLocation()
            val safUnreadable = treeLost && location.startsWith("content:")
            if (safUnreadable) return@forEach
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
