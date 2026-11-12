package com.nightread.pixiv.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import com.nightread.pixiv.MainActivity
import com.nightread.pixiv.R
import com.nightread.pixiv.core.Container
import com.nightread.pixiv.core.Logx

class BridgeService : Service() {

    private var server: BridgeServer? = null

    override fun onCreate() {
        super.onCreate()
        Container.init(this)
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification("内置接口已启动"))
        startServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopServer()
            stopSelf()
            return START_NOT_STICKY
        }
        startServer()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopServer()
        super.onDestroy()
    }

    private fun startServer() {
        if (server != null) return
        val bridge = BridgeServer(this, Container.settings.bridgePort)
        runCatching {
            bridge.start(NanoTimeout.MILLIS, true)
            server = bridge
            Container.setBridgeRunning(true)
            Logx.i("Bridge", "接口服务已启动，端口 ${Container.settings.bridgePort}")
        }.onFailure {
            Container.setBridgeRunning(false)
            Logx.e("Bridge", "启动失败：${it.message}", it)
        }
    }

    private fun stopServer() {
        server?.stop()
        server = null
        Container.setBridgeRunning(false)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(CHANNEL_ID, "内置接口", NotificationManager.IMPORTANCE_LOW)
        channel.description = "夜读 Pixiv 内置接口服务"
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("夜读 Pixiv")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "nightread_bridge"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.nightread.pixiv.START_BRIDGE"
        const val ACTION_STOP = "com.nightread.pixiv.STOP_BRIDGE"

        fun start(context: Context) {
            val intent = Intent(context, BridgeService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, BridgeService::class.java).setAction(ACTION_STOP))
        }
    }
}

private object NanoTimeout {
    const val MILLIS = 5000
}
