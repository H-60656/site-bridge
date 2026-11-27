package com.asmr.player

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.asmr.player.data.local.DownloadState
import com.asmr.player.download.DownloadRuntime
import com.asmr.player.download.LocalImporter
import com.asmr.player.player.PlayerConnection
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.asmr.player.ui.nav.AppRoot
import com.asmr.player.ui.theme.AsmrTheme

class MainActivity : ComponentActivity() {

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val treePicker =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) return@registerForActivityResult
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            lifecycleScope.launch {
                val app = application as AsmrApp
                app.settings.setDownloadTree(uri.toString())
                app.library.downloads.first()
                    .filter { it.state == DownloadState.FAILED && it.errorMessage.contains("目录权限失效") }
                    .forEach { entity ->
                        DownloadRuntime.clearState(entity.trackHash)
                        app.library.setDownloadState(entity.trackHash, DownloadState.QUEUED)
                    }
                LocalImporter.scan(app, app.library)
                DownloadRuntime.startService(applicationContext)
            }
        }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ACTION_PICK_DOWNLOAD_TREE) {
            treePicker.launch(null)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        PlayerConnection.warmUp(this)
        requestNotificationPermission()
        setContent {
            AsmrTheme {
                AppRoot(application as AsmrApp)
            }
        }
        // 冷启动（singleTop，Activity 已被回收而前台下载 Service 仍在运行）时，
        // ACTION_PICK_DOWNLOAD_TREE 只会走到 onCreate，onNewIntent 不会被调用；
        // 这里同样拉起目录选择，并消费 action，避免重建/配置变更重复弹窗。
        // 用 let 拿到非空 Intent 局部量，避免对可空的 intent 属性做不可靠的智能转换。
        intent?.let { launchIntent ->
            if (launchIntent.action == ACTION_PICK_DOWNLOAD_TREE) {
                treePicker.launch(null)
                launchIntent.action = null
            }
        }
    }

    companion object {
        const val ACTION_PICK_DOWNLOAD_TREE = "com.asmr.player.PICK_DOWNLOAD_TREE"
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
