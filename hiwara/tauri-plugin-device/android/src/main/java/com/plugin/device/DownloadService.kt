package com.plugin.device

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * 下载前台服务。
 *
 * 为什么需要它：Rust 侧的下载跑在进程内的 tokio 线程里，WebView 一进后台、
 * 或者用户锁屏，Android 会先把进程降权、再在内存紧张时直接回收 —— 表现就是
 * 「切出去一会儿回来，下载没了，进度还归零」。
 *
 * 一个 `dataSync` 类型的前台服务能做两件事：
 *   1. 把进程优先级提到前台级别，不参与后台清理；
 *   2. 配一把 PARTIAL_WAKE_LOCK，避免 CPU 休眠把下载网络流挂住。
 *
 * 通知本身只是前台服务的「门票」（Android 要求必须有可见通知），顺带当进度显示。
 */
class DownloadService : Service() {

    companion object {
        const val CHANNEL_ID = "hiwara_downloads"
        const val CHANNEL_NAME = "下载"
        const val NOTIFICATION_ID = 0x4849

        const val ACTION_START = "com.plugin.device.action.DOWNLOAD_START"
        const val ACTION_UPDATE = "com.plugin.device.action.DOWNLOAD_UPDATE"
        const val ACTION_STOP = "com.plugin.device.action.DOWNLOAD_STOP"

        const val EXTRA_TITLE = "title"
        const val EXTRA_TEXT = "text"
        const val EXTRA_PROGRESS = "progress"
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val title = intent?.getStringExtra(EXTRA_TITLE) ?: "正在缓存视频"
                val text = intent?.getStringExtra(EXTRA_TEXT) ?: ""
                val progress = intent?.getIntExtra(EXTRA_PROGRESS, -1) ?: -1
                if (!running) {
                    startForegroundInternal(title, text, progress)
                } else {
                    notify(title, text, progress)
                }
            }
        }
        // 被杀后不要系统自己重启：队列状态由 Rust 侧持久化，重启时自己恢复
        return START_NOT_STICKY
    }

    private fun startForegroundInternal(title: String, text: String, progress: Int) {
        ensureChannel(this)
        val notification = buildNotification(this, title, text, progress)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        running = true
        acquireWakeLock()
    }

    private fun notify(title: String, text: String, progress: Int) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(this, title, text, progress))
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hiwara:download").apply {
                setReferenceCounted(false)
                acquire(12 * 60 * 60 * 1000L) // 12 小时上限，防止忘了释放把电池耗干
            }
        } catch (e: Exception) {
            // 拿不到唤醒锁不影响前台服务本身，只是锁屏时可能被 CPU 休眠拖慢
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    override fun onDestroy() {
        releaseWakeLock()
        running = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        super.onDestroy()
    }

    private fun buildNotification(context: Context, title: String, text: String, progress: Int): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }

        builder.setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)

        // 点击通知回到 App（图标就是应用入口 Activity）
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        if (launch != null) {
            launch.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            builder.setContentIntent(PendingIntent.getActivity(context, 0, launch, flags))
        }

        if (progress in 0..100) {
            builder.setProgress(100, progress, false)
        } else {
            builder.setProgress(0, 0, true)
        }

        return builder.build()
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
            description = "视频缓存进度"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }
}
