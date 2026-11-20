package com.asmr.player.data.translate

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.asmr.player.util.AppLog
import com.github.luben.zstd.ZstdInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

object BergamotEngine {

    private const val ASSET_HOST = "https://appassets.local"
    private const val MODEL_BASE = "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models-v2/"
    private const val READY_TIMEOUT_MS = 180_000L
    private const val TRANSLATE_TIMEOUT_MS = 180_000L

    sealed class State {
        object Idle : State()
        data class Downloading(val downloaded: Long, val total: Long, val current: String) : State()
        object Ready : State()
        data class Failed(val message: String) : State()
    }

    private data class ModelSource(
        val url: String,
        val name: String,
        val size: Long,
        val bytes: Long,
        val sha256: String,
    )

    private val sources = listOf(
        ModelSource(
            MODEL_BASE + "74c6f502-909a-4683-a5f3-e1283ad086a9.zst",
            "model.jaen.intgemm.alphas.bin",
            31_973_916L,
            43_977_787L,
            "3a603e20bfe1be86071913f9e23ab5129075bc0a8490151020ac4821e4f17302",
        ),
        ModelSource(
            MODEL_BASE + "9c331ae2-c079-425a-908b-c1a3192dcfaa.zst",
            "vocab.jaen.spm",
            617_539L,
            1_443_222L,
            "5cb217758bae05877bb3f0c2f612e4e7c1e4cb03c10db11f4a47098d7ae62919",
        ),
        ModelSource(
            MODEL_BASE + "55f9a9f0-891f-448b-85b7-d62488b45b1e.zst",
            "lex.50.50.jaen.s2t.bin",
            3_359_102L,
            9_348_172L,
            "525f412f0d210536c2933c78ae395fa0bf2b5ee6cc5dda61ebc2e79410ebaee4",
        ),
        ModelSource(
            MODEL_BASE + "321191b6-2c42-4bca-84ec-b7b074b67bd6.zst",
            "model.enzh.intgemm.alphas.bin",
            32_923_790L,
            43_849_787L,
            "4e5accc141373565ddc8fa1565bceaa8d0c3482a82cab8131c719ebcc6c2157c",
        ),
        ModelSource(
            MODEL_BASE + "900beaed-2dba-4a88-ad7c-852ec9e73f6a.zst",
            "lex.50.50.enzh.s2t.bin",
            2_499_275L,
            6_506_248L,
            "4a5e5827788060f1d718a8132b69440929387514a045796e9b77f935db68c055",
        ),
        ModelSource(
            MODEL_BASE + "83278466-fec4-4944-a99d-c2372fa9de88.zst",
            "srcvocab.enzh.spm",
            348_078L,
            806_952L,
            "bd9b65504acc6d9726dd281f7defc2adb7c2c22d0688fe2f84697de25197c8c5",
        ),
        ModelSource(
            MODEL_BASE + "84236654-1b66-42fc-9ba2-74c37f27e5eb.zst",
            "trgvocab.enzh.spm",
            354_994L,
            772_004L,
            "aded6993c36e440284d11cec3f6b8aef9c0e43188a772d80be342a713adf223d",
        ),
    )

    private val totalBytes = sources.sumOf { it.size }

    private var context: Context? = null
    private var webView: WebView? = null
    private var prepared = false
    private var modelsReady = false
    private val modelMutex = Mutex()
    private val prepareMutex = Mutex()
    private val ready = CompletableDeferred<Unit>()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<List<String>>>()
    private val counter = AtomicLong()
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    fun init(appContext: Context) {
        context = appContext.applicationContext
    }

    fun isReady(): Boolean = prepared

    suspend fun preload() {
        if (context == null) throw IllegalStateException("火狐翻译引擎未初始化")
        ensureModels()
    }

    suspend fun translate(texts: List<String>, sourceLang: String): List<String> {
        if (texts.isEmpty()) return emptyList()
        if (context == null) throw IllegalStateException("火狐翻译引擎未初始化")
        prepare()
        return withContext(Dispatchers.Main) {
            val view = webView ?: throw IllegalStateException("火狐翻译 WebView 未创建")
            val id = counter.incrementAndGet().toString()
            val result = CompletableDeferred<List<String>>()
            pending[id] = result
            val payload = JSONArray().apply { texts.forEach { put(it) } }.toString()
            val script = "window.translateBatch(" +
                JSONObject.quote(payload) + ", " +
                JSONObject.quote(sourceLang) + ", " +
                JSONObject.quote(id) + ")"
            view.evaluateJavascript(script, null)
            try {
                withTimeout(TRANSLATE_TIMEOUT_MS) { result.await() }
            } finally {
                pending.remove(id)
            }
        }
    }

    private suspend fun prepare() {
        prepareMutex.withLock {
            if (prepared) return
            ensureModels()
            withContext(Dispatchers.Main) {
                if (webView == null) createWebView()
            }
            withTimeout(READY_TIMEOUT_MS) { ready.await() }
            prepared = true
        }
    }

    private suspend fun ensureModels() {
        modelMutex.withLock {
            if (modelsReady) return
            val directory = modelDir()
            directory.mkdirs()
            var completed = 0L
            _state.value = State.Downloading(completed, totalBytes, "")
            try {
                sources.forEach { source ->
                    val file = File(directory, source.name)
                    if (isModelValid(file, source)) {
                        completed += source.size
                        _state.value = State.Downloading(completed, totalBytes, source.name)
                        return@forEach
                    }
                    if (file.exists()) file.delete()
                    download(source, file, completed)
                    completed += source.size
                    _state.value = State.Downloading(completed, totalBytes, source.name)
                }
                modelsReady = true
                _state.value = State.Ready
                AppLog.i("BERGAMOT", "离线模型就绪：${directory.absolutePath}")
            } catch (throwable: Throwable) {
                _state.value = State.Failed(throwable.message ?: "离线模型下载失败")
                throw throwable
            }
        }
    }

    private fun isModelValid(file: File, source: ModelSource): Boolean =
        file.isFile && file.length() == source.bytes && sha256(file) == source.sha256

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { value -> "%02x".format(value.toInt() and 0xFF) }
    }

    private fun download(source: ModelSource, target: File, completed: Long) {
        val part = File(target.parentFile, target.name + ".part")
        part.delete()
        AppLog.i("BERGAMOT", "下载模型 ${source.name}")
        try {
            val request = Request.Builder().url(source.url).get().build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("模型下载失败 ${response.code} ${source.name}")
                }
                val body = response.body ?: throw IllegalStateException("模型下载为空 ${source.name}")
                val base = completed
                val progressInput = object : FilterInputStream(body.byteStream()) {
                    private var read = 0L

                    private fun advance(count: Int) {
                        read += count.toLong()
                        _state.value = State.Downloading(
                            (base + read).coerceAtMost(totalBytes),
                            totalBytes,
                            source.name,
                        )
                    }

                    override fun read(): Int {
                        val value = super.read()
                        if (value >= 0) advance(1)
                        return value
                    }

                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val count = super.read(buffer, offset, length)
                        if (count > 0) advance(count)
                        return count
                    }

                    override fun read(buffer: ByteArray): Int = read(buffer, 0, buffer.size)
                }
                ZstdInputStream(progressInput).use { input ->
                    part.outputStream().use { output -> input.copyTo(output) }
                }
            }
            if (part.length() != source.bytes || sha256(part) != source.sha256) {
                throw IllegalStateException("模型校验失败 ${source.name}")
            }
            if (!part.renameTo(target)) throw IllegalStateException("模型保存失败 ${source.name}")
        } catch (throwable: Throwable) {
            part.delete()
            throw throwable
        }
    }

    private fun modelDir(): File = File(context!!.filesDir, "bergamot/models")

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView() {
        val appContext = context ?: throw IllegalStateException("火狐翻译引擎未初始化")
        val view = WebView(appContext)
        view.setBackgroundColor(Color.TRANSPARENT)
        view.settings.javaScriptEnabled = true
        view.settings.domStorageEnabled = true
        view.settings.allowFileAccess = false
        view.settings.allowContentAccess = false
        view.settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        view.addJavascriptInterface(Bridge(), "Android")
        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                val url = request.url ?: return null
                if (url.host != "appassets.local") return null
                val path = url.path.orEmpty().removePrefix("/")
                return when {
                    path.startsWith("bergamot/") -> assetResponse(path)
                    path.startsWith("models/") -> modelResponse(path.removePrefix("models/"))
                    else -> null
                }
            }
        }
        webView = view
        view.loadUrl("$ASSET_HOST/bergamot/index.html")
    }

    private fun assetResponse(path: String): WebResourceResponse? =
        runCatching {
            val stream = context!!.assets.open(path)
            val encoding = if (mime(path).startsWith("text/") || path.endsWith(".js") || path.endsWith(".json")) {
                "UTF-8"
            } else {
                null
            }
            WebResourceResponse(mime(path), encoding, stream)
        }.getOrNull()

    private fun modelResponse(name: String): WebResourceResponse? {
        val file = File(modelDir(), name)
        if (!file.isFile) return null
        return WebResourceResponse("application/octet-stream", null, FileInputStream(file))
    }

    private fun mime(path: String): String = when {
        path.endsWith(".html") -> "text/html"
        path.endsWith(".js") -> "application/javascript"
        path.endsWith(".json") -> "application/json"
        path.endsWith(".wasm") -> "application/wasm"
        else -> "application/octet-stream"
    }

    private class Bridge {

        @JavascriptInterface
        fun onReady() {
            ready.complete(Unit)
        }

        @JavascriptInterface
        fun onResult(id: String, payload: String) {
            val values = runCatching {
                val array = JSONArray(payload)
                (0 until array.length()).map { array.optString(it) }
            }.getOrElse {
                pending[id]?.completeExceptionally(it)
                return
            }
            pending[id]?.complete(values)
        }

        @JavascriptInterface
        fun onError(id: String, message: String) {
            pending[id]?.completeExceptionally(IllegalStateException(message))
        }
    }
}
