package com.asmr.player.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import kotlin.math.roundToInt
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.asmr.player.BuildConfig
import com.asmr.player.data.translate.TranslationConfig
import com.asmr.player.data.translate.TranslationProvider
import com.asmr.player.domain.SourceId
import com.asmr.player.ui.components.AmbientBackground
import com.asmr.player.util.formatSize
import com.asmr.player.ui.theme.Coral
import com.asmr.player.ui.theme.InkCard
import com.asmr.player.ui.theme.InkLine
import com.asmr.player.ui.theme.TextSecondary

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    onBack: () -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val bytes by viewModel.downloadedBytes.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(Unit) { viewModel.refreshTranslationCache() }
    val overlayPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        viewModel.setSystemLyrics(Settings.canDrawOverlays(context))
    }
    val backupExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) viewModel.exportBackup(uri)
    }
    val logExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) viewModel.exportLog(uri)
    }
    val backupImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importBackup(uri)
    }
    val treePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            viewModel.setDownloadTree(uri.toString())
        }
    }

    AmbientBackground(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
        ) {
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.Rounded.ArrowBack,
                        contentDescription = "返回",
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
                Text(
                    text = "设置",
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.onBackground,
                )
            }
            Spacer(Modifier.height(16.dp))

            SettingCard(title = "备份与恢复") {
                Text(
                    text = "备份收藏（想看 / 在看 / 看完）、播放记录、作品信息与封面、全部设置；不包含音频文件与离线清单。",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = {
                            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US)
                                .format(java.util.Date())
                            backupExport.launch("asmr-backup-$stamp.json")
                        },
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Coral,
                            contentColor = Color(0xFF3A1106),
                        ),
                    ) { Text("导出备份") }
                    Spacer(Modifier.width(10.dp))
                    OutlinedButton(
                        onClick = { backupImport.launch(arrayOf("application/json", "text/plain", "*/*")) },
                        shape = RoundedCornerShape(50),
                    ) { Text("导入备份") }
                    Spacer(Modifier.width(10.dp))
                    TextButton(onClick = {
                        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US)
                            .format(java.util.Date())
                        logExport.launch("asmr-log-$stamp.txt")
                    }) { Text("导出日志", color = Coral) }
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "日志导出最近 ${state.logExportHours} 小时",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Slider(
                    value = state.logExportHours.toFloat(),
                    onValueChange = { viewModel.setLogExportHours(it.roundToInt()) },
                    valueRange = 1f..168f,
                    colors = SliderDefaults.colors(thumbColor = Coral, activeTrackColor = Coral),
                )
                Text(
                    text = "日志自动清理：保留最近 ${state.logRetentionDays} 天",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Slider(
                    value = state.logRetentionDays.toFloat(),
                    onValueChange = { viewModel.setLogRetentionDays(it.roundToInt()) },
                    valueRange = 1f..30f,
                    colors = SliderDefaults.colors(thumbColor = Coral, activeTrackColor = Coral),
                )
                Text(
                    text = "启动时按保留天数裁剪 app.log，导出时只取设定时间范围内的记录。",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
            }

            Spacer(Modifier.height(14.dp))

            SettingCard(title = "数据来源") {
                Text(
                    text = "资源来源",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SourceId.entries.forEach { source ->
                        FilterChip(
                            selected = state.sourceId == source.id,
                            onClick = { viewModel.setSource(source) },
                            label = { Text(source.label) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = Coral.copy(alpha = 0.2f),
                                selectedLabelColor = Coral,
                                labelColor = TextSecondary,
                            ),
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "切换后首页、搜索、详情与下载都按当前来源读取。ASMR Hentai 为直连新站，音轨与 AI 字幕按站点接口适配。",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
                Spacer(Modifier.height(16.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.Bolt,
                        contentDescription = null,
                        tint = Coral,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "内置 ECH 内核（已启用）",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        fontWeight = FontWeight.Medium,
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "App 内自带 TLS 1.3 + ECH 栈：钉 Cloudflare 节点 IP、加密 ClientHello 后握手，再走本地回环代理供播放器与图片加载使用。无需在电脑上跑任何服务。",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
                Spacer(Modifier.height(16.dp))
                Text(
                    text = "备用接口地址（可选）",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "若 ECH 通道仍被拦，可填一个自建 asmr-api 地址作为兜底；App 会同时请求内置通道与备用接口，优先采用内置通道的结果。地址必须是 https://（明文只在 127.0.0.1 / localhost 上放行，填局域网 http:// 会被网络策略直接拒绝）。",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
                Spacer(Modifier.height(10.dp))
                ServerField(
                    value = state.draftBaseUrl,
                    onValueChange = viewModel::onDraftChange,
                    onImeAction = { viewModel.save() },
                )
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = viewModel::save,
                        enabled = !state.saving,
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Coral,
                            contentColor = Color(0xFF3A1106),
                        ),
                    ) {
                        Text(if (state.saving) "保存中…" else "保存")
                    }
                    Spacer(Modifier.width(8.dp))
                    TextButton(
                        onClick = viewModel::testConnection,
                        enabled = !state.testing,
                    ) {
                        if (state.testing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 1.5.dp,
                                color = Coral,
                            )
                            Spacer(Modifier.width(6.dp))
                        }
                        Text("测试备用接口", color = Coral)
                    }
                }
                state.testMessage?.let { message ->
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = when (state.testOk) {
                            true -> Coral
                            false -> MaterialTheme.colorScheme.error
                            null -> TextSecondary
                        },
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
            SettingCard(title = "播放偏好") {
                SwitchRow(
                    title = "模糊敏感封面",
                    subtitle = "列表里敏感作品的封面用纯黑遮罩覆盖，不显示 18+ 标记",
                    checked = state.blurNsfw,
                    onCheckedChange = viewModel::setBlurNsfw,
                )
                Spacer(Modifier.height(8.dp))
                SwitchRow(
                    title = "收藏状态自动流转",
                    subtitle = "开始播放设为「在看」，播完设为「看完」（需先收藏该作品）",
                    checked = state.autoFavoriteStatus,
                    onCheckedChange = viewModel::setAutoFavoriteStatus,
                )
                Spacer(Modifier.height(8.dp))
                SwitchRow(
                    title = "严格 TLS 校验",
                    subtitle = "默认关闭：只保证加密；开启后三段握手回退全程强制校验证书链与域名，不再降级，证书不匹配时首页会打不开",
                    checked = state.strictTls,
                    onCheckedChange = viewModel::setStrictTls,
                )
                Spacer(Modifier.height(8.dp))
                SwitchRow(
                    title = "仅 WiFi 下载",
                    subtitle = "移动网络下下载任务直接失败并提示，避免偷跑流量",
                    checked = state.wifiOnlyDownload,
                    onCheckedChange = viewModel::setWifiOnlyDownload,
                )
                Spacer(Modifier.height(8.dp))
                SwitchRow(
                    title = "睡眠定时淡出",
                    subtitle = "定时结束时音量在 6 秒内降到 0 再暂停",
                    checked = state.sleepFade,
                    onCheckedChange = viewModel::setSleepFade,
                )
                Spacer(Modifier.height(8.dp))
                SwitchRow(
                    title = "音质优先排序",
                    subtitle = "音轨默认选最高音效，WAV/FLAC 靠前，无SE 版本扣分后置",
                    checked = state.audioQualityFirst,
                    onCheckedChange = viewModel::setAudioQualityFirst,
                )
                Spacer(Modifier.height(8.dp))
                SwitchRow(
                    title = "悬浮歌词",
                    subtitle = "播放时在控制区上方悬浮显示当前字幕，点按打开完整字幕",
                    checked = state.floatingLyrics,
                    onCheckedChange = viewModel::setFloatingLyrics,
                )
                Spacer(Modifier.height(8.dp))
                SwitchRow(
                    title = "系统级悬浮歌词",
                    subtitle = "切到别的 App 或息屏时，也用系统悬浮窗显示当前字幕（需要悬浮窗权限）",
                    checked = state.systemLyrics,
                    onCheckedChange = { checked ->
                        if (checked && !Settings.canDrawOverlays(context)) {
                            overlayPermission.launch(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}"),
                                ),
                            )
                        } else {
                            viewModel.setSystemLyrics(checked)
                        }
                    },
                )
            }

            Spacer(Modifier.height(12.dp))
            SettingCard(title = "字幕与元数据翻译") {
                SwitchRow(
                    title = "启用自动翻译",
                    subtitle = "默认开启；日文字幕整份翻译，火狐本地引擎也会自动翻译英文字幕；首页、搜索、详情和已下载作品的标题、社团、标签、声优、音轨自动翻译并持久化，同时标注原语言",
                    checked = state.autoTranslateJapanese,
                    onCheckedChange = viewModel::setAutoTranslateJapanese,
                )
                Spacer(Modifier.height(14.dp))
                val provider = TranslationProvider.fromId(state.translationProvider)
                var providerMenu by remember { mutableStateOf(false) }
                Box {
                    OutlinedButton(
                        onClick = { providerMenu = true },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Text("服务商：${provider.label}")
                    }
                    DropdownMenu(
                        expanded = providerMenu,
                        onDismissRequest = { providerMenu = false },
                    ) {
                        TranslationProvider.entries.forEach { item ->
                            DropdownMenuItem(
                                text = { Text(item.label) },
                                onClick = {
                                    providerMenu = false
                                    viewModel.setTranslationProvider(item.id)
                                },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                when (provider) {
                    TranslationProvider.FREE,
                    TranslationProvider.BING,
                    TranslationProvider.SOGOU,
                    TranslationProvider.YOUDAO,
                    TranslationProvider.MYMEMORY,
                    TranslationProvider.FIREFOX -> Unit
                    TranslationProvider.DEEPL -> {
                        TranslationField(
                            label = "DeepL API Key",
                            value = state.translationApiKey,
                            onValueChange = viewModel::setTranslationApiKey,
                            placeholder = "以 :fx 结尾的是免费版 Key",
                            password = true,
                        )
                    }
                    TranslationProvider.BAIDU -> {
                        TranslationField(
                            label = "百度翻译 AppID",
                            value = state.translationAppId,
                            onValueChange = viewModel::setTranslationAppId,
                        )
                        Spacer(Modifier.height(8.dp))
                        TranslationField(
                            label = "百度翻译密钥",
                            value = state.translationApiKey,
                            onValueChange = viewModel::setTranslationApiKey,
                            password = true,
                        )
                    }
                    TranslationProvider.GOOGLE -> {
                        TranslationField(
                            label = "Google Cloud API Key",
                            value = state.translationApiKey,
                            onValueChange = viewModel::setTranslationApiKey,
                            password = true,
                        )
                    }
                    TranslationProvider.OPENAI -> {
                        TranslationField(
                            label = "Base URL",
                            value = state.translationBaseUrl,
                            onValueChange = viewModel::setTranslationBaseUrl,
                            placeholder = TranslationConfig.DEFAULT_BASE_URL,
                        )
                        Spacer(Modifier.height(8.dp))
                        TranslationField(
                            label = "模型",
                            value = state.translationModel,
                            onValueChange = viewModel::setTranslationModel,
                            placeholder = TranslationConfig.DEFAULT_MODEL,
                        )
                        Spacer(Modifier.height(8.dp))
                        TranslationField(
                            label = "API Key",
                            value = state.translationApiKey,
                            onValueChange = viewModel::setTranslationApiKey,
                            password = true,
                        )
                    }
                }
                if (!provider.free) {
                    Spacer(Modifier.height(8.dp))
                    TranslationField(
                        label = "反代地址（可选）",
                        value = state.translationProxyUrl,
                        onValueChange = viewModel::setTranslationProxyUrl,
                        placeholder = "https://your-proxy.example.com",
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = when (provider) {
                        TranslationProvider.FREE -> "无需 Key、无需登录；优先 Bing，失败切搜狗，再切有道、MyMemory。"
                        TranslationProvider.BING -> "无需 Key、无需登录；Bing 网页翻译接口，自动获取短期令牌，令牌失效会刷新。"
                        TranslationProvider.SOGOU -> "无需 Key、无需登录；搜狗网页翻译接口，先取会话 Cookie，再按句提交。"
                        TranslationProvider.YOUDAO -> "无需 Key、无需登录；有道翻译演示接口，适合日译中，频率过高会限流。"
                        TranslationProvider.MYMEMORY -> "无需 Key、无需登录；MyMemory 公共翻译接口，匿名额度有限，超限会提示。"
                        TranslationProvider.DEEPL -> "免费版每月约 50 万字符，Key 以 :fx 结尾会自动走 api-free.deepl.com。"
                        TranslationProvider.BAIDU -> "在百度翻译开放平台申请通用文本翻译的 AppID 与密钥，按字符计费。"
                        TranslationProvider.GOOGLE -> "Google Cloud Translation v2，需要能访问 googleapis.com 的网络环境。"
                        TranslationProvider.OPENAI -> "任何兼容 /v1/chat/completions 的服务均可，模型名按服务商填写。"
                        TranslationProvider.FIREFOX -> "火狐 Bergamot 离线引擎；首次使用下载约 72MB 压缩模型（解压约 102MB），Wi‑Fi 约 1–3 分钟，首次翻译加载约 10–30 秒，之后完全离线、不占用在线额度。"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = if (provider == TranslationProvider.FIREFOX) {
                        "全部在设备本地推理，不上传文本；首次翻译前会自动下载模型，下载完成后详情页可批量翻译。低端设备首次加载会稍慢。"
                    } else if (provider.free) {
                        "日文字幕会按句拆分后逐句翻译，最多 2 路并行，请求间隔约 600ms；免费接口不需要 Key 或登录，失败会自动重试。"
                    } else {
                        "反代地址留空走官方接口；填写后按服务商标准路径拼接。日文字幕会按句拆分后分批翻译（每批最多 4 句），最多 2 路并行，请求间隔约 600ms。"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
                if (provider == TranslationProvider.FIREFOX) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = if (state.firefoxTotalBytes > 0L && state.firefoxDownloading) {
                            "${state.firefoxStatus} · ${formatSize(state.firefoxDownloadedBytes)} / ${formatSize(state.firefoxTotalBytes)}"
                        } else {
                            state.firefoxStatus
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary,
                    )
                    if (state.firefoxDownloading) {
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { state.firefoxProgress / 100f },
                            modifier = Modifier.fillMaxWidth(),
                            color = Coral,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = viewModel::preloadFirefoxModels,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        enabled = !state.firefoxDownloading,
                    ) {
                        Text(
                            if (state.firefoxDownloading) {
                                "下载中 ${state.firefoxProgress}%"
                            } else {
                                "预下载/检查离线模型"
                            },
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = viewModel::saveTranslationConfig,
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Coral,
                            contentColor = Color(0xFF3A1106),
                        ),
                    ) { Text("保存配置") }
                    Spacer(Modifier.width(8.dp))
                    TextButton(
                        onClick = viewModel::testTranslation,
                        enabled = !state.translationTesting,
                    ) {
                        if (state.translationTesting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 1.5.dp,
                                color = Coral,
                            )
                            Spacer(Modifier.width(6.dp))
                        }
                        Text("测试翻译", color = Coral)
                    }
                }
                state.translationMessage?.let { message ->
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = when (state.translationOk) {
                            true -> Coral
                            false -> MaterialTheme.colorScheme.error
                            null -> TextSecondary
                        },
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "翻译结果缓存 ${formatSize(state.translationCacheBytes)}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = viewModel::clearTranslationCache) {
                        Text("清理缓存", color = Coral)
                    }
                }
                Text(
                    text = "缓存自动保留 7 天，过期或超过 40 份后自动清理；Key 只保存在本机，导出备份时不会写入。",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
            }

            Spacer(Modifier.height(12.dp))
            SettingCard(title = "字幕样式") {
                Text(
                    text = "字号 ${state.subtitleSize.toInt()}sp",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Slider(
                    value = state.subtitleSize,
                    onValueChange = viewModel::setSubtitleSize,
                    valueRange = 12f..28f,
                    steps = 15,
                    colors = SliderDefaults.colors(thumbColor = Coral, activeTrackColor = Coral),
                )
                Text(
                    text = "横向位置 ${state.subtitleX}dp",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Slider(
                    value = state.subtitleX.toFloat(),
                    onValueChange = { viewModel.setSubtitleX(it.toInt()) },
                    valueRange = -200f..200f,
                    colors = SliderDefaults.colors(thumbColor = Coral, activeTrackColor = Coral),
                )
                Text(
                    text = "纵向位置 距底部 ${state.subtitleOffset}dp",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Slider(
                    value = state.subtitleOffset.toFloat(),
                    onValueChange = { viewModel.setSubtitleOffset(it.toInt()) },
                    valueRange = 60f..400f,
                    colors = SliderDefaults.colors(thumbColor = Coral, activeTrackColor = Coral),
                )
                Text(
                    text = "悬浮窗可直接拖动改位置；单击打开 App，长按关闭；窗内提供上一首 / 播放暂停 / 下一首 / 关闭按钮。",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
                Spacer(Modifier.height(8.dp))
                SwitchRow(
                    title = "固定悬浮窗位置",
                    subtitle = "锁定后只显示纯字幕文字，不显示底板与控制按钮，也不能拖动，最不打扰其他应用",
                    checked = state.overlayLocked,
                    onCheckedChange = viewModel::setOverlayLocked,
                )
                Spacer(Modifier.height(8.dp))
                SwitchRow(
                    title = "点击穿透",
                    subtitle = "悬浮窗不拦截任何触摸，完全不影响其他应用操作；控制按钮会隐藏",
                    checked = state.overlayClickThrough,
                    onCheckedChange = viewModel::setOverlayClickThrough,
                )
                Text(
                    text = "背景不透明度 ${(state.subtitleAlpha * 100).toInt()}%",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Slider(
                    value = state.subtitleAlpha,
                    onValueChange = viewModel::setSubtitleAlpha,
                    valueRange = 0.2f..1f,
                    colors = SliderDefaults.colors(thumbColor = Coral, activeTrackColor = Coral),
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "字幕颜色",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SubtitlePalette.forEach { color ->
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .border(
                                    width = if (state.subtitleColor == color) 2.dp else 1.dp,
                                    color = if (state.subtitleColor == color) Coral else MaterialTheme.colorScheme.outline,
                                    shape = RoundedCornerShape(50),
                                )
                                .background(Color(color or 0xFF000000.toInt()), RoundedCornerShape(50))
                                .clickable { viewModel.setSubtitleColor(color) },
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                var hexDraft by remember(state.subtitleColor) {
                    mutableStateOf(String.format("#%06X", state.subtitleColor and 0xFFFFFF))
                }
                OutlinedTextField(
                    value = hexDraft,
                    onValueChange = { value ->
                        hexDraft = value.take(7)
                        val parsed = runCatching {
                            Integer.parseInt(hexDraft.removePrefix("#"), 16)
                        }.getOrNull()
                        if (hexDraft.length == 7 && hexDraft.startsWith("#") && parsed != null) {
                            viewModel.setSubtitleColor(parsed)
                        }
                    },
                    label = { Text("自定义颜色 #RRGGBB") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Spacer(Modifier.height(12.dp))
            SettingCard(title = "数据") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "离线音频占用",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = formatSize(bytes),
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                    )
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "下载目录",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = if (state.downloadTree.isBlank()) {
                        "应用私有目录（默认，无需权限）"
                    } else {
                        // 直接显示 content:// 原文对用户没有意义，取目录名更好读。
                        treeLabel(state.downloadTree)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = { treePicker.launch(null) },
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Coral,
                            contentColor = Color(0xFF3A1106),
                        ),
                    ) {
                        Text("选择目录")
                    }
                    Spacer(Modifier.width(8.dp))
                    TextButton(
                        onClick = {
                            // 清空目录时顺手释放持久化授权，避免设置里残留已失效的 SAF 权限。
                            val previous = state.downloadTree
                            if (previous.isNotBlank()) {
                                runCatching {
                                    context.contentResolver.releasePersistableUriPermission(
                                        Uri.parse(previous),
                                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                                    )
                                }
                            }
                            viewModel.setDownloadTree("")
                        },
                    ) {
                        Text("恢复默认", color = Coral)
                    }
                }
                Spacer(Modifier.height(6.dp))
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "同时下载任务数 ${state.downloadConcurrency}",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Slider(
                    value = state.downloadConcurrency.toFloat(),
                    onValueChange = { viewModel.setDownloadConcurrency(it.roundToInt()) },
                    valueRange = 1f..3f,
                    steps = 1,
                    colors = SliderDefaults.colors(thumbColor = Coral, activeTrackColor = Coral),
                )
                Text(
                    text = "选择后通过系统文件选择器写入，已请求并持久化读写权限；下载文件按作品 ID 归档在该目录下。",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "播放记录",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = viewModel::clearHistory) {
                        Text("清空", color = Coral)
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            SettingCard(title = "关于") {
                Text(
                    text = "ASMR 播放器 v${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "播放内核 Media3 ExoPlayer · 元数据、封面与音频全部由 App 内置接口层直连上游获取，不经过任何第三方中转。",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "支持 mp3 / m4a / wav / flac / ogg。WAV 音轨体积较大，建议提前下载后再听。",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
            }

            Spacer(Modifier.height(contentPadding.calculateBottomPadding() + 24.dp))
        }
    }
}

private val SubtitlePalette = listOf(
    0xF3EC, 0xFFFFFF, 0xF6C6, 0xB8F2C9,
    0xA8D8FF, 0xFFC98A, 0xFFB4AB, 0xD9C2FF,
)

@Composable
private fun SettingCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Surface(
        color = InkCard,
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun ServerField(
    value: String,
    onValueChange: (String) -> Unit,
    onImeAction: () -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        placeholder = { Text("https://example.com", color = TextSecondary) },
        leadingIcon = {
            Icon(Icons.Rounded.Link, contentDescription = null, tint = TextSecondary)
        },
        singleLine = true,
        shape = RoundedCornerShape(14.dp),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onImeAction() }),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Coral,
            unfocusedBorderColor = InkLine,
            focusedContainerColor = Color(0x0FFFFFFF),
            unfocusedContainerColor = Color(0x0FFFFFFF),
            cursorColor = Coral,
        ),
    )
}

@Composable
private fun TranslationField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String = "",
    password: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        placeholder = { if (placeholder.isNotBlank()) Text(placeholder, color = TextSecondary) },
        singleLine = true,
        shape = RoundedCornerShape(14.dp),
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (password) KeyboardType.Password else KeyboardType.Text,
            imeAction = ImeAction.Done,
        ),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Coral,
            unfocusedBorderColor = InkLine,
            focusedContainerColor = Color(0x0FFFFFFF),
            unfocusedContainerColor = Color(0x0FFFFFFF),
            cursorColor = Coral,
        ),
    )
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary,
            )
        }
        Spacer(Modifier.width(10.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFF3A1106),
                checkedTrackColor = Coral,
                uncheckedThumbColor = TextSecondary,
                uncheckedTrackColor = InkLine,
            ),
        )
    }
}

/**
 * 把 content://com.android.externalstorage.documents/tree/primary%3AASMR 之类的 URI
 * 还原成人能读的目录名（primary:ASMR → 内部存储/ASMR）。
 */
private fun treeLabel(tree: String): String {
    val decoded = runCatching { Uri.decode(tree) }.getOrDefault(tree)
    val segment = decoded.substringAfterLast("/tree/", decoded).substringAfterLast(':')
    val cleaned = segment.substringAfterLast('/').trim()
    return if (cleaned.isBlank()) "已选择目录" else cleaned
}
