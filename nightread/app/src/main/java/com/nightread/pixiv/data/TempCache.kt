package com.nightread.pixiv.data

import android.content.Context
import java.io.File

class TempCache(context: Context) {

    private val dirs = listOf(
        File(context.cacheDir, "img"),
        File(context.cacheDir, "image_cache"),
        File(context.cacheDir, "api"),
    )

    fun prune(maxAgeMs: Long = TTL_MS): Long {
        val now = System.currentTimeMillis()
        var freed = 0L
        dirs.forEach { dir ->
            dir.walkTopDown().forEach { file ->
                if (file.isFile && now - file.lastModified() > maxAgeMs) {
                    freed += file.length()
                    file.delete()
                }
            }
        }
        return freed
    }

    fun sizeBytes(): Long = dirs.sumOf { dir ->
        if (!dir.exists()) 0L else dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun clear(): Long {
        val freed = sizeBytes()
        dirs.forEach { dir ->
            dir.walkTopDown().forEach { file -> if (file.isFile) file.delete() }
        }
        return freed
    }

    companion object {
        const val TTL_MS = 24L * 60L * 60L * 1000L
    }
}
