package com.nightread.pixiv.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.navigation.NavHostController
import com.nightread.pixiv.core.Container
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LoginScreen(nav: NavHostController) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var manualToken by remember { mutableStateOf("") }
    var masked by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<LoginStatus?>(null) }
    var pageLoading by remember { mutableStateOf(true) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    val session = remember { Container.oauth.newLoginSession() }

    fun handleCode(code: String) {
        if (busy) return
        busy = true
        status = LoginStatus("正在用授权码换取令牌…", false)
        scope.launch {
            val result = Container.oauth.exchangeCode(code, session.verifier)
            status = LoginStatus(result.message, result.success)
            busy = false
            if (result.success) nav.popBackStack()
        }
    }

    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("登录 Pixiv") },
            navigationIcon = {
                IconButton(onClick = { nav.popBackStack() }) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回")
                }
            },
            actions = {
                TextButton(onClick = { nav.popBackStack() }) { Text("跳过") }
            },
        )

        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            status?.let { StatusBanner(it) }
            if (status?.ok == true && Container.settings.loggedIn) {
                Button(onClick = { nav.popBackStack() }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    Text("完成，返回书架")
                }
            }
            if (busy) BusyLine()

            SectionCard(
                title = "方式一 · 账号授权",
                subtitle = "在下方网页里登录 Pixiv，回到 App 会自动完成授权。页面空白或一直转圈，多为网络阻断，先在设置里配好代理或切到内置连接层再试。",
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(420.dp)
                        .clip(RoundedCornerShape(14.dp)),
                ) {
                    AndroidView(
                        factory = { context ->
                            WebView(context).apply {
                                @SuppressLint("SetJavaScriptEnabled")
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                webViewClient = object : WebViewClient() {
                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        pageLoading = true
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        pageLoading = false
                                    }

                                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                        val url = request?.url?.toString().orEmpty()
                                        extractCode(url)?.let {
                                            handleCode(it)
                                            return true
                                        }
                                        return !isPixivUrl(url)
                                    }

                                    @Deprecated("Deprecated in Java")
                                    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                                        val target = url.orEmpty()
                                        extractCode(target)?.let {
                                            handleCode(it)
                                            return true
                                        }
                                        return !isPixivUrl(target)
                                    }
                                }
                                loadUrl(session.url)
                                webView = this
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                        update = { },
                        // 原来没有 onRelease：离开登录页时这个 WebView（连同 JS 引擎和
                        // Pixiv 会话、以及持有的 Activity context）会一直泄漏。
                        onRelease = { view ->
                            runCatching {
                                view.stopLoading()
                                view.loadUrl("about:blank")
                                view.clearHistory()
                                (view.parent as? android.view.ViewGroup)?.removeView(view)
                                view.destroy()
                            }
                            if (webView === view) webView = null
                        },
                    )
                    if (pageLoading) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(28.dp))
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { webView?.reload() }) { Text("重新加载") }
                }
            }

            SectionCard(
                title = "方式二 · 粘贴令牌",
                subtitle = "支持 refresh_token（先换票，可长期使用）或 access_token（直接校验，约 1 小时有效）。粘贴后点保存，结果会显示在上方。",
            ) {
                OutlinedTextField(
                    value = manualToken,
                    onValueChange = { manualToken = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("refresh_token / access_token") },
                    placeholder = { Text("粘贴时不要带 Bearer 前缀") },
                    minLines = 2,
                    maxLines = 4,
                    visualTransformation = if (masked) PasswordVisualTransformation() else VisualTransformation.None,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row {
                        TextButton(onClick = { masked = !masked }) { Text(if (masked) "显示" else "隐藏") }
                        TextButton(onClick = { clipboard.getText()?.text?.let { manualToken = it.trim() } }) { Text("粘贴") }
                        TextButton(onClick = { manualToken = "" }) { Text("清空") }
                    }
                    Button(
                        onClick = {
                            busy = true
                            status = LoginStatus("正在校验令牌…", false)
                            scope.launch {
                                val result = Container.oauth.storeManualToken(manualToken)
                                status = LoginStatus(
                                    if (result.success) result.message else "令牌不可用：${result.message}",
                                    result.success,
                                )
                                busy = false
                            }
                        },
                        enabled = !busy && manualToken.trim().length >= 10,
                    ) { Text("保存并校验") }
                }
            }

            Spacer(Modifier.height(10.dp))
            Text(
                "令牌说明：refresh_token 由 Pixiv 官方客户端或你常用的第三方工具导出；access_token 过期较快，仅用于临时验证。两者都只保存在本机，退出登录即清除。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(28.dp))
        }
    }
}

private data class LoginStatus(val text: String, val ok: Boolean)

@Composable
private fun StatusBanner(status: LoginStatus) {
    val container = if (status.ok) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.errorContainer
    val content = if (status.ok) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onErrorContainer
    Surface(
        color = container,
        contentColor = content,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 12.dp),
    ) {
        Text(
            status.text,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun BusyLine() {
    Row(
        Modifier.fillMaxWidth().padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(8.dp))
        Text(
            "处理中…",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SectionCard(title: String, subtitle: String, content: @Composable () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp),
    ) {
        Column(Modifier.padding(14.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}

private fun isPixivUrl(url: String): Boolean {
    val host = runCatching { Uri.parse(url).host }.getOrNull()?.lowercase() ?: return false
    return host == "pixiv.net" || host.endsWith(".pixiv.net")
}

private fun extractCode(url: String): String? {
    if (!url.startsWith("pixiv://") && !url.contains("callback")) return null
    val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
    return uri.getQueryParameter("code")
}
