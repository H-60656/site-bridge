package com.nightread.pixiv.ui

import android.app.Activity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import com.nightread.pixiv.core.Container
import com.nightread.pixiv.ui.theme.ReaderTheme

private val qualityLabels = listOf("自动（按控件宽度）", "高清（大图 + 高质量）", "原图（不压缩）")
private val themeLabels = listOf("跟随系统", "浅色", "深色")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(nav: NavHostController) {
    val context = LocalContext.current
    var themeMode by remember { mutableIntStateOf(Container.settings.themeMode) }
    var imageQuality by remember { mutableIntStateOf(Container.settings.imageQuality) }
    var fontSize by remember { mutableFloatStateOf(Container.settings.fontSize) }
    var lineHeight by remember { mutableFloatStateOf(Container.settings.lineHeight) }
    var serif by remember { mutableStateOf(Container.settings.serifFont) }
    var readerTheme by remember { mutableIntStateOf(Container.settings.readerTheme) }
    var showLogout by remember { mutableStateOf(false) }
    var loggedIn by remember { mutableStateOf(Container.settings.loggedIn) }

    Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState())) {
        TopAppBar(
            title = { Text("设置", style = MaterialTheme.typography.titleLarge) },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )

        AccountCard(
            loggedIn = loggedIn,
            name = Container.settings.userName,
            userId = Container.settings.userId,
            tokenValid = Container.settings.tokenExpiresAt - 60_000L > System.currentTimeMillis(),
            onLogin = { nav.navigate("login") },
            onLogout = { showLogout = true },
        )

        SettingGroup("外观") {
            ChoiceRow("主题", themeLabels, themeMode) { index ->
                themeMode = index
                Container.settings.themeMode = index
                // LocalContext 常常是 ContextThemeWrapper，直接 as? Activity 会失败：
                // 设置已经存进 prefs 但界面毫无变化，用户以为没生效。
                val host = findHostActivity(context)
                if (host != null) {
                    host.recreate()
                } else {
                    android.widget.Toast.makeText(context, "主题已保存，重启应用后生效", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            ChoiceRow("图片质量", qualityLabels, imageQuality) { index ->
                imageQuality = index
                Container.settings.imageQuality = index
            }
        }

        SettingGroup("阅读偏好") {
            SliderRow("字号 ${"%.1f".format(fontSize)}", fontSize, 14f..24f) { value ->
                fontSize = value
                Container.settings.fontSize = value
            }
            SliderRow("行高 ${"%.2f".format(lineHeight)}", lineHeight, 1.2f..2.2f) { value ->
                lineHeight = value
                Container.settings.lineHeight = value
            }
            SwitchRow("衬线字体", "正文使用宋体风格字体", serif) {
                serif = it
                Container.settings.serifFont = it
            }
            ChoiceRow("阅读配色", ReaderTheme.values().map { it.label }, readerTheme) { index ->
                readerTheme = index
                Container.settings.readerTheme = index
            }
        }

        SettingGroup("更多") {
            NavRow("下载与离线", "整本缓存、队列进度、离线插图") { nav.navigate("downloads") }
            NavRow("书架收藏分组", "默认打开收藏，长按可缓存整本") { nav.navigate("shelf") }
            NavRow("网络与高级设置", "连接方式、代理、长按行为、存储与日志") { nav.navigate("advanced") }
        }

        Text(
            "夜读 Pixiv ${com.nightread.pixiv.BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )

        Spacer(Modifier.height(40.dp))
    }

    if (showLogout) {
        AlertDialog(
            onDismissRequest = { showLogout = false },
            title = { Text("退出登录") },
            text = { Text("将清除本机保存的令牌，已缓存的内容不受影响。") },
            confirmButton = {
                TextButton(onClick = {
                    Container.oauth.logout()
                    loggedIn = false
                    showLogout = false
                }) { Text("退出") }
            },
            dismissButton = { TextButton(onClick = { showLogout = false }) { Text("取消") } },
        )
    }
}

/** 沿 ContextWrapper.baseContext 找到真正承载界面的 Activity。 */
private fun findHostActivity(context: android.content.Context): Activity? {
    var current: android.content.Context? = context
    while (current is android.content.ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}
