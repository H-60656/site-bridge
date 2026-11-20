package com.nightread.pixiv.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavHostController
import com.nightread.pixiv.bridge.BridgeService
import com.nightread.pixiv.core.CheckItem
import com.nightread.pixiv.core.Container
import com.nightread.pixiv.core.Logx
import com.nightread.pixiv.core.NetMode
import com.nightread.pixiv.core.SelfTest
import com.nightread.pixiv.net.EchNative
import com.nightread.pixiv.net.Pools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdvancedSettingsScreen(nav: NavHostController) {
    val context = LocalContext.current
    var netMode by remember { mutableStateOf(Container.settings.netMode) }
    var confirmDelete by remember { mutableStateOf(Container.settings.confirmDelete) }
    var shelfOnRead by remember { mutableStateOf(Container.settings.shelfOnRead) }
    var logExportHours by remember { mutableIntStateOf(Container.settings.logExportHours) }
    var logRetentionDays by remember { mutableIntStateOf(Container.settings.logRetentionDays) }
    var proxy by remember { mutableStateOf(Container.settings.proxyUrl) }
    var echEnabled by remember { mutableStateOf(Container.settings.echEnabled) }
    var compatTls by remember { mutableStateOf(Container.settings.compatTls) }
    var dohEnabled by remember { mutableStateOf(Container.settings.dohEnabled) }
    var autoStartBridge by remember { mutableStateOf(Container.settings.autoStartBridge) }
    var longPressEnabled by remember { mutableStateOf(Container.settings.longPressEnabled) }
    var longPressBookmark by remember { mutableStateOf(Container.settings.longPressBookmark) }
    var longPressShelf by remember { mutableStateOf(Container.settings.longPressShelf) }
    var longPressCache by remember { mutableStateOf(Container.settings.longPressCache) }
    var longPressHaptic by remember { mutableStateOf(Container.settings.longPressHaptic) }
    // 初值不能是 sizeBytes()：那是 listFiles().sumOf{} 的递归遍历，写成 remember 的初值
    // 就等于在组合期先跑一遍，ON_RESUME 又跑一遍。先给 0，等 refreshSizes() 填。
    var cacheSize by remember { mutableStateOf(0L) }
    var imageSize by remember { mutableStateOf(0L) }
    var apiSize by remember { mutableStateOf(0L) }
    var tempSize by remember { mutableStateOf(0L) }
    var safUsage by remember { mutableStateOf(com.nightread.pixiv.data.SafArchive.Usage(0, 0L, 0L, 0)) }
    var statusMessage by remember { mutableStateOf("") }
    var dirCheck by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val pickDir = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            Container.settings.downloadDirUri = uri.toString()
            statusMessage = "下载目录已设置"
            Container.rescanArchive()
            scope.launch {
                val check = withContext(Dispatchers.IO) {
                    com.nightread.pixiv.data.SafFiles.probe(context, uri.toString())
                }
                dirCheck = check.detail
            }
        }
    }
    // done() 是一次 SELECT，写成 remember 初值就是在组合期查一次库；交给 refreshSizes()。
    var cacheCount by remember { mutableStateOf(0) }
    var checking by remember { mutableStateOf(false) }
    var checks by remember { mutableStateOf<List<CheckItem>>(emptyList()) }
    val createBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            scope.launch {
                val result = withContext(Dispatchers.IO) { Container.backup.exportTo(uri) }
                statusMessage = result.getOrElse { "导出失败：${it.message}" }
            }
        }
    }
    val openBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val result = withContext(Dispatchers.IO) { Container.backup.importFrom(uri) }
                statusMessage = result.getOrElse { "导入失败：${it.message}" }
            }
        }
    }

    // 首次进入与 ON_RESUME 会前后脚各触发一次，不加这道 1 秒内去重就等于跑两遍同样的
    // 四次目录遍历 + 一次 SAF 统计。用 AtomicLong 而不是 State：它不该触发重组。
    val lastRefreshAt = remember { java.util.concurrent.atomic.AtomicLong(0L) }

    fun refreshSizes(force: Boolean = false) {
        val now = android.os.SystemClock.elapsedRealtime()
        val stamp = lastRefreshAt.get()
        if (!force && now - stamp < 1000L) return
        lastRefreshAt.set(now)
        cacheCount = Container.downloads.done().size
        scope.launch {
            // 四个 sizeBytes() 都是 listFiles().sumOf { it.length() } 的递归遍历，
            // 原来直接在组合所在的 Main 线程上跑，进入设置页会卡住几百毫秒。
            val sizes = withContext(Dispatchers.IO) {
                listOf(
                    Container.cache.sizeBytes(),
                    Container.images.sizeBytes(),
                    Container.httpCache.sizeBytes(),
                    Container.tempCache.sizeBytes(),
                )
            }
            cacheSize = sizes[0]
            imageSize = sizes[1]
            apiSize = sizes[2]
            tempSize = sizes[3]
            safUsage = withContext(Dispatchers.IO) { Container.safArchive.usage() }
        }
    }

    // 只保留 ON_RESUME 这一个触发点：LaunchedEffect(Unit) 与它会在首次进入时
    // 连跑两遍（同样的四次目录遍历）。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshSizes()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState())) {
        TopAppBar(
            title = { Text("网络与高级设置", style = MaterialTheme.typography.titleLarge) },
            navigationIcon = {
                IconButton(onClick = { nav.popBackStack() }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )

        SettingGroup("网络") {
            ChoiceRow(
                "连接方式",
                listOf("自动（直连优先 + 内置并发）", "仅直连（系统 DNS / VPN）", "仅内置（DoH + ECH + IP 直连）"),
                netMode.ordinal,
            ) { index ->
                netMode = NetMode.values()[index]
                Container.settings.netMode = netMode
            }
            SwitchRow(
                "ECH 加密握手",
                if (EchNative.available) {
                    if (EchNative.hasEch) "原生 OpenSSL 就绪" else "原生库已加载，但缺少 ECH 符号"
                } else {
                    "原生层未加载：${EchNative.errorText.ifEmpty { "未知原因" }}"
                },
                echEnabled,
            ) {
                echEnabled = it
                Container.settings.echEnabled = it
            }
            SwitchRow(
                "兼容连接（最后手段）",
                "握手不带 SNI、跳过证书校验，只在 ECH 与常规直连都失败时使用",
                compatTls,
            ) {
                compatTls = it
                Container.settings.compatTls = it
            }
            SwitchRow("DoH 解析", "用加密 DNS 拿真实 IP，避免污染", dohEnabled) {
                dohEnabled = it
                Container.settings.dohEnabled = it
            }
            // AppSettings.autoStartBridge 一直有默认值 true，MainActivity 也读它，
            // 但设置页里从来没有这个开关 —— 关掉它就再也开不回来。
            SwitchRow(
                "启动时自动开启接口服务",
                "关闭后本机接口（127.0.0.1 上的 /api/*）只在关于页手动启动",
                autoStartBridge,
            ) {
                autoStartBridge = it
                Container.settings.autoStartBridge = it
            }

            OutlinedTextField(
                value = proxy,
                onValueChange = { proxy = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("HTTP / SOCKS5 代理") },
                placeholder = { Text("http://127.0.0.1:7890 或 socks5://127.0.0.1:1080") },
                singleLine = true,
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = {
                    Container.settings.proxyUrl = proxy
                    statusMessage = if (proxy.isBlank()) "已清空代理" else "代理已保存"
                }) { Text("保存代理") }
                OutlinedButton(onClick = {
                    proxy = ""
                    Container.settings.proxyUrl = ""
                    statusMessage = "已清空代理"
                }) { Text("清空") }
            }

            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = {
                Container.health.clear(Pools.API_HOST)
                Container.health.clear(Pools.OAUTH_HOST)
                Container.health.clear(Pools.IMAGE_HOST)
                Container.doh.invalidateEch()
                statusMessage = "已重置节点优选与 ECH 缓存，下次请求重新探测"
            }) { Text("重置连接缓存") }

            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("网络体检", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Button(
                    enabled = !checking,
                    onClick = {
                        checking = true
                        scope.launch {
                            checks = SelfTest.run()
                            checking = false
                        }
                    },
                ) { Text(if (checking) "检测中…" else "重新检测") }
            }
            if (checks.isNotEmpty()) {
                checks.forEach { item ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.size(8.dp).background(
                                if (item.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                CircleShape,
                            ),
                        )
                        Spacer(Modifier.size(8.dp))
                        Column {
                            Text(item.name, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                item.detail,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        SettingGroup("长按操作") {
            SwitchRow("启用长按", "关闭后长按不再触发任何动作", longPressEnabled) {
                longPressEnabled = it
                Container.settings.longPressEnabled = it
            }
            SwitchRow("长按收藏到 Pixiv", "长按直接收藏，未登录时跳过", longPressBookmark) {
                longPressBookmark = it
                Container.settings.longPressBookmark = it
            }
            SwitchRow("长按加入书架", "长按直接进书架，不弹选择面板", longPressShelf) {
                longPressShelf = it
                Container.settings.longPressShelf = it
            }
            SwitchRow("长按下载缓存", "长按立即缓存整个系列（正文与插图），单篇则缓存本篇", longPressCache) {
                longPressCache = it
                Container.settings.longPressCache = it
            }
            SwitchRow("长按震动反馈", "触发时长按给一次短震动", longPressHaptic) {
                longPressHaptic = it
                Container.settings.longPressHaptic = it
            }
        }

        SettingGroup("存储") {
            Text(
                "下载目录：${safUsage.books} 本 · 正文 ${"%.1f".format(safUsage.textBytes / 1024f / 1024f)} MB" +
                    " · 插图 ${"%.1f".format(safUsage.imageBytes / 1024f / 1024f)} MB（${safUsage.images} 张）",
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                "下载记录 $cacheCount 章 · 私有缓存正文 ${"%.1f".format(cacheSize / 1024f / 1024f)} MB · 私有缓存插图 ${"%.1f".format(imageSize / 1024f / 1024f)} MB",
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                "临时缓存 ${"%.1f".format(tempSize / 1024f / 1024f)} MB" +
                    "（其中接口响应 ${"%.1f".format(apiSize / 1024f / 1024f)} MB，超过 1 天自动清理）",
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                "正文与插图按书清理：在「下载」页按作品删除；书架长按现在是收藏 + 加入书架 + 缓存。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            SwitchRow("删除记录前确认", "关闭后删除下载记录与清空记录立即执行", confirmDelete) { value ->
                confirmDelete = value
                Container.settings.confirmDelete = value
            }
            SwitchRow("阅读即入书架", "阅读时补缓存自动加入书架；关闭后只缓存不写书架", shelfOnRead) { value ->
                shelfOnRead = value
                Container.settings.shelfOnRead = value
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "下载目录（缓存归档 + EPUB 保存位置）：${com.nightread.pixiv.data.SafFiles.display(context, Container.settings.downloadDirUri)}",
                style = MaterialTheme.typography.bodyLarge,
            )
            if (dirCheck.isNotEmpty()) {
                Text(
                    "目录状态：$dirCheck",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { pickDir.launch(null) }) { Text("选择下载目录") }
                OutlinedButton(onClick = {
                    if (Container.settings.downloadDirUri.isBlank()) {
                        dirCheck = "未选择目录，当前使用应用私有目录"
                        return@OutlinedButton
                    }
                    scope.launch {
                        val check = withContext(Dispatchers.IO) {
                            com.nightread.pixiv.data.SafFiles.probe(context, Container.settings.downloadDirUri)
                        }
                        dirCheck = check.detail
                        statusMessage = if (check.ok) "下载目录可用" else "下载目录不可用"
                    }
                }) { Text("检查目录") }
                if (Container.settings.downloadDirUri.isNotEmpty()) {
                    TextButton(onClick = {
                        Container.settings.downloadDirUri = ""
                        dirCheck = ""
                        statusMessage = "已恢复默认目录"
                        Container.rescanArchive()
                    }) { Text("恢复默认") }
                }
            }
            if (Container.settings.downloadDirUri.isNotEmpty()) {
                OutlinedButton(onClick = {
                    scope.launch {
                        statusMessage = "正在写入已有缓存…"
                        val count = withContext(Dispatchers.IO) { runCatching { Container.download.mirrorExisting() }.getOrDefault(0) }
                        statusMessage = if (count > 0) "已把 $count 本缓存写入下载目录" else "没有可写入的缓存，或目录不可用"
                    }
                }) { Text("把已有缓存写入目录") }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val freed = Container.tempCache.clear()
                    refreshSizes(force = true)
                    statusMessage = "已清理临时缓存 ${"%.1f".format(freed / 1024f / 1024f)} MB"
                }) { Text("立即清理临时缓存") }
                OutlinedButton(onClick = {
                    Container.images.clear()
                    refreshSizes(force = true)
                    statusMessage = "已清除离线插图"
                }) { Text("清除离线插图") }
            }
            Spacer(Modifier.height(6.dp))
            OutlinedButton(onClick = {
                Container.history.clear()
                statusMessage = "已清空阅读历史"
            }) { Text("清空阅读历史") }
            Spacer(Modifier.height(10.dp))
            Text(
                "备份包含书架、收藏、阅读进度与阅读设置，不含账号令牌。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { createBackup.launch("nightread-backup.json") }) { Text("导出备份") }
                OutlinedButton(onClick = { openBackup.launch(arrayOf("application/json")) }) { Text("导入备份") }
            }
        }

        SettingGroup("版本") {
            val version = remember {
                runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: ""
            }
            Text("当前版本 $version", style = MaterialTheme.typography.bodyLarge)
            Text(
                "覆盖安装由系统安装器完成，应用内不参与安装流程。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SettingGroup("日志") {
            Text(
                "日志只记录本应用的运行信息，无需 root，可直接导出为文件分享。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            ChoiceRow(
                "导出日志范围",
                listOf("最近 24 小时", "最近 72 小时", "最近 168 小时"),
                listOf(24, 72, 168).indexOf(logExportHours).coerceAtLeast(0),
            ) { index ->
                logExportHours = listOf(24, 72, 168)[index]
                Container.settings.logExportHours = logExportHours
            }
            ChoiceRow(
                "日志保留时长",
                listOf("7 天", "14 天", "30 天", "90 天"),
                listOf(7, 14, 30, 90).indexOf(logRetentionDays).coerceAtLeast(0),
            ) { index ->
                logRetentionDays = listOf(7, 14, 30, 90)[index]
                Container.settings.logRetentionDays = logRetentionDays
                Logx.cleanup(logRetentionDays)
                statusMessage = "日志保留时长已设为 $logRetentionDays 天"
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("nightread-log", Logx.exportText(logExportHours)))
                    statusMessage = "日志已复制到剪贴板（最近 $logExportHours 小时）"
                }) { Text("复制日志") }
                OutlinedButton(onClick = { exportLog(context, logExportHours) { statusMessage = it } }) {
                    Text("导出日志文件")
                }
            }
        }

        SettingGroup("关于") {
            Text("夜读 Pixiv ${com.nightread.pixiv.BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodyLarge)
            Text(
                "Compose 阅读器 + 内置连接层（DoH / ECH / IP 直连，连接复用）。仅 arm64-v8a。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            OutlinedButton(onClick = { BridgeService.start(context) }) { Text("启动内置接口服务") }
            Text(
                if (Container.isBridgeRunning()) "接口服务运行中：${Container.bridgeBase}" else "接口服务未运行",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.secondary,
            )
            TextButton(onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("nightread-bridge-token", Container.settings.bridgeToken))
                statusMessage = "接口令牌已复制"
            }) { Text("复制接口令牌（请求头 X-NightRead-Token）") }
        }

        if (statusMessage.isNotEmpty()) {
            Text(
                statusMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
        }

        Spacer(Modifier.height(40.dp))
    }
}

private fun exportLog(context: Context, hours: Int, onResult: (String) -> Unit) {
    val dir = java.io.File(context.filesDir, "logs").apply { mkdirs() }
    val file = java.io.File(dir, "nightread-export.log")
    val text = Logx.exportText(hours)
    runCatching { file.writeText(text) }.onFailure {
        onResult("写入日志失败：${it.message}")
        return
    }
    if (!file.exists() || file.length() == 0L) {
        onResult("暂无日志")
        return
    }
    val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, "夜读 Pixiv 运行日志")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching { context.startActivity(Intent.createChooser(intent, "导出日志")) }
        .onFailure { onResult("没有可用的分享应用") }
}
