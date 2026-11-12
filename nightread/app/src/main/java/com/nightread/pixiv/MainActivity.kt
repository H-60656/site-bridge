package com.nightread.pixiv

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.Surface
import com.nightread.pixiv.bridge.BridgeService
import com.nightread.pixiv.core.Container
import com.nightread.pixiv.ui.NightReadApp
import com.nightread.pixiv.ui.theme.NightReadTheme

class MainActivity : ComponentActivity() {

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Container.init(this)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        // 设置页有"开机/启动时自动开启桥接"的开关（AppSettings.autoStartBridge），
        // 原实现无条件启动，等于把那个开关做成死的。
        if (Container.settings.autoStartBridge) runCatching { BridgeService.start(this) }
        setContent {
            val dark = when (Container.settings.themeMode) {
                1 -> false
                2 -> true
                else -> isSystemInDarkTheme()
            }
            NightReadTheme(darkTheme = dark) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    NightReadApp()
                }
            }
        }
    }
}
