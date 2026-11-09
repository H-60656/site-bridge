package com.asmr.player.download

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import com.asmr.player.util.AppLog

object DownloadRuntime {

    private val cancelled = mutableSetOf<String>()
    private val paused = mutableSetOf<String>()

    @Synchronized
    fun cancel(trackHash: String) {
        cancelled.add(trackHash)
    }

    @Synchronized
    fun isCancelled(trackHash: String): Boolean = cancelled.contains(trackHash)

    @Synchronized
    fun clear(trackHash: String) {
        cancelled.remove(trackHash)
    }

    @Synchronized
    fun pause(trackHash: String) {
        paused.add(trackHash)
    }

    @Synchronized
    fun resume(trackHash: String) {
        paused.remove(trackHash)
        cancelled.remove(trackHash)
    }

    @Synchronized
    fun isPaused(trackHash: String): Boolean = paused.contains(trackHash)

    @Synchronized
    fun clearState(trackHash: String) {
        paused.remove(trackHash)
        cancelled.remove(trackHash)
    }

    fun startService(context: Context) {
        val intent = Intent(context, DownloadService::class.java)
        try {
            ContextCompat.startForegroundService(context, intent)
        } catch (error: Exception) {
            // API 31+ 从后台（如 FileSweeper 的 appScope/IO）启动前台服务会被系统拒绝；
            // 记录后优雅返回，避免调用协程静默死亡、下载永远不恢复。其它异常照旧向上抛，
            // 前台合法调用者行为不变。类名引用放在 SDK 判断之后，旧平台不会解析到它。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                error is ForegroundServiceStartNotAllowedException
            ) {
                AppLog.w("DL", "后台启动下载服务被系统拒绝，等待前台时机重试", error)
                return
            }
            throw error
        }
    }
}
