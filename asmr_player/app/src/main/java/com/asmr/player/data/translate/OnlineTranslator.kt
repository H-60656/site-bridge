package com.asmr.player.data.translate

import com.asmr.player.AsmrApp
import com.asmr.player.data.remote.NetworkFactory
import com.asmr.player.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.random.Random

enum class TranslationProvider(val id: String, val label: String) {
    FREE("free", "免费直连"),
    BING("bing", "Bing 免费"),
    SOGOU("sogou", "搜狗免费"),
    YOUDAO("youdao", "有道免费"),
    MYMEMORY("mymemory", "MyMemory"),
    DEEPL("deepl", "DeepL"),
    BAIDU("baidu", "百度翻译"),
    GOOGLE("google", "Google Cloud"),
    OPENAI("openai", "OpenAI 兼容"),
    ;

    val free: Boolean
        get() = this == FREE || this == BING || this == SOGOU || this == YOUDAO || this == MYMEMORY

    companion object {
        fun fromId(id: String?): TranslationProvider =
            entries.firstOrNull { it.id == id } ?: FREE
    }
}

data class TranslationConfig(
    val provider: TranslationProvider = TranslationProvider.FREE,
    val apiKey: String = "",
    val appId: String = "",
    val baseUrl: String = DEFAULT_BASE_URL,
    val model: String = DEFAULT_MODEL,
    val proxyUrl: String = "",
) {
    val ready: Boolean
        get() = when (provider) {
            TranslationProvider.FREE,
            TranslationProvider.BING,
            TranslationProvider.SOGOU,
            TranslationProvider.YOUDAO,
            TranslationProvider.MYMEMORY -> true

            TranslationProvider.DEEPL, TranslationProvider.GOOGLE -> apiKey.isNotBlank()
            TranslationProvider.BAIDU -> appId.isNotBlank() && apiKey.isNotBlank()
            TranslationProvider.OPENAI -> apiKey.isNotBlank() &&
                (baseUrl.isNotBlank() || proxyUrl.isNotBlank()) && model.isNotBlank()
        }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
        const val DEFAULT_MODEL = "gpt-4o-mini"
    }
}

object OnlineTranslator {

    private const val CACHE_LIMIT = 1024
    private const val MAX_DISK_CACHE = 40
    private const val CACHE_RETENTION_MS = 7L * 24 * 3600 * 1000
    private const val MAX_PARALLEL = 2
    private const val MAX_BATCH_UNITS = 4
    private const val MIN_REQUEST_GAP_MS = 600L
    private const val MAX_RETRIES = 2
    private const val BING_PAGE = "https://cn.bing.com/Translator"
    private const val BING_TOKEN_TTL_MS = 30L * 60 * 1000
    private const val SOGOU_PAGE = "https://fanyi.sogou.com/text"
    private const val SOGOU_API = "https://fanyi.sogou.com/api/transpc/text/result"
    private const val SOGOU_SECRET = "109984457"
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private val client = NetworkFactory.http.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    private val diskMutex = Mutex()
    private val paceMutex = Mutex()
    private val semaphore = Semaphore(MAX_PARALLEL)
    private val cache = mutableMapOf<String, String>()
    private val cacheTimes = mutableMapOf<String, Long>()
    private var lastRequestAt = 0L
    private var bingAccessValue: BingAccess? = null
    private var sogouCookieValue: String? = null

    private data class BingAccess(
        val ig: String,
        val iid: String,
        val key: String,
        val token: String,
        val at: Long,
    )

    suspend fun test(config: TranslationConfig): String {
        require(config.ready) { "翻译服务未配置完整" }
        return withContext(Dispatchers.IO) {
            translateChunk(listOf("こんにちは、今日も一緒に寝ようね。"), config).firstOrNull().orEmpty()
        }
    }

    suspend fun cacheSizeBytes(): Long = withContext(Dispatchers.IO) {
        diskMutex.withLock {
            val dir = cacheDir() ?: return@withLock 0L
            pruneDir(dir)
            dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
        }
    }

    suspend fun clearCache() = withContext(Dispatchers.IO) {
        diskMutex.withLock {
            synchronized(cache) {
                cache.clear()
                cacheTimes.clear()
            }
            cacheDir()?.listFiles()?.forEach { it.delete() }
        }
    }

    suspend fun pruneCache() = withContext(Dispatchers.IO) {
        diskMutex.withLock {
            cacheDir()?.let { pruneDir(it) }
        }
    }

    suspend fun translate(
        texts: List<String>,
        config: TranslationConfig,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): List<String> {
        require(config.ready) { "翻译服务未配置完整" }
        return withContext(Dispatchers.IO) {
            val cached = diskMutex.withLock { readDisk(texts, config) }
            if (cached != null) return@withContext cached
            val lineUnits = texts.map { splitSentences(it) }
            val unique = lineUnits.flatten().filter { isTranslatable(it) }.distinct()
            val translated = mutableMapOf<String, String>()
            unique.forEach { text ->
                memoryGet(cacheKey(text, config))?.let { translated[text] = it }
            }
            val missing = unique.filterNot { translated.containsKey(it) }
            onProgress(translated.size, unique.size)
            if (missing.isNotEmpty()) {
                val cachedCount = translated.size
                translated.putAll(
                    translateUnits(missing, config) { done, _ ->
                        onProgress(cachedCount + done, unique.size)
                    },
                )
            }
            val result = texts.toMutableList()
            var complete = true
            lineUnits.forEachIndexed { index, units ->
                if (units.isEmpty()) return@forEachIndexed
                val missingUnit = units.firstOrNull {
                    isTranslatable(it) && translated[it].isNullOrBlank()
                }
                if (missingUnit != null) {
                    complete = false
                    result[index] = texts[index]
                } else {
                    result[index] = units.joinToString("") { translated[it] ?: it }
                }
            }
            if (complete) {
                diskMutex.withLock { writeDisk(texts, result, config) }
            }
            result
        }
    }

    private suspend fun translateUnits(
        texts: List<String>,
        config: TranslationConfig,
        onProgress: (Int, Int) -> Unit,
    ): Map<String, String> =
        coroutineScope {
            val done = java.util.concurrent.atomic.AtomicInteger(0)
            texts.chunked(batchSize(config)).map { batch ->
                async(Dispatchers.IO) {
                    val values = semaphore.withPermit {
                        val result = requestWithRetry(batch, config)
                        if (result.size != batch.size) {
                            emptyList()
                        } else {
                            batch.zip(result).filter { it.second.isNotBlank() }.onEach { (source, target) ->
                                memoryPut(cacheKey(source, config), target)
                            }
                        }
                    }
                    onProgress(done.addAndGet(batch.size), texts.size)
                    values
                }
            }.awaitAll().flatten().toMap()
        }

    fun estimateDurationMs(texts: List<String>, config: TranslationConfig): Long {
        val units = texts.sumOf { text ->
            splitSentences(text).count { isTranslatable(it) }
        }
        if (units == 0) return 0L
        val batch = batchSize(config)
        val requests = (units + batch - 1) / batch
        val waves = (requests + MAX_PARALLEL - 1) / MAX_PARALLEL
        val perWave = if (config.provider.free) 1_200L else 2_000L
        return waves * perWave + 1_500L
    }

    private suspend fun requestWithRetry(texts: List<String>, config: TranslationConfig): List<String> {
        var error: Throwable? = null
        repeat(MAX_RETRIES) { attempt ->
            paceRequest()
            try {
                val values = translateChunk(texts, config)
                if (values.size == texts.size && values.all { it.isNotBlank() }) return values
                error = IllegalStateException("译文数量或内容为空")
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                error = throwable
            }
            if (attempt < MAX_RETRIES - 1) delay(retryDelay(error))
        }
        AppLog.w("TRANSLATE", "${texts.size} 句翻译失败：${error?.message ?: "未知错误"}")
        return emptyList()
    }

    private suspend fun paceRequest() {
        paceMutex.withLock {
            val wait = MIN_REQUEST_GAP_MS - (System.currentTimeMillis() - lastRequestAt)
            if (wait > 0) delay(wait + Random.nextLong(0L, 150L))
            lastRequestAt = System.currentTimeMillis()
        }
    }

    private fun retryDelay(error: Throwable?): Long {
        val message = error?.message.orEmpty()
        val base = if (
            message.contains("429") ||
            message.contains("频繁") ||
            message.contains("额度")
        ) 3_000L else 1_200L
        return base + Random.nextLong(0L, 800L)
    }

    private val sentenceEnd = Regex("(?<=[。！？!?])")

    private fun splitSentences(text: String): List<String> =
        text.split(sentenceEnd)
            .map { it.trim() }
            .filter { it.isNotBlank() }

    private fun isTranslatable(text: String): Boolean =
        text.isNotBlank() && text.any { it.isLetterOrDigit() }

    private fun translateChunk(texts: List<String>, config: TranslationConfig): List<String> =
        when (config.provider) {
            TranslationProvider.FREE -> freeTranslate(texts)
            TranslationProvider.BING -> bing(texts)
            TranslationProvider.SOGOU -> sogou(texts)
            TranslationProvider.YOUDAO -> youdao(texts)
            TranslationProvider.MYMEMORY -> myMemory(texts)
            TranslationProvider.DEEPL -> deepl(texts, config)
            TranslationProvider.BAIDU -> baidu(texts, config)
            TranslationProvider.GOOGLE -> google(texts, config)
            TranslationProvider.OPENAI -> openAi(texts, config)
        }

    private fun batchSize(config: TranslationConfig): Int =
        if (config.provider.free) 1 else MAX_BATCH_UNITS

    private fun freeTranslate(texts: List<String>): List<String> {
        val errors = mutableListOf<String>()
        try {
            return bing(texts)
        } catch (throwable: Throwable) {
            errors += "Bing：${throwable.message ?: "未知错误"}"
        }
        try {
            return sogou(texts)
        } catch (throwable: Throwable) {
            errors += "搜狗：${throwable.message ?: "未知错误"}"
        }
        try {
            return youdao(texts)
        } catch (throwable: Throwable) {
            errors += "有道：${throwable.message ?: "未知错误"}"
        }
        try {
            return myMemory(texts)
        } catch (throwable: Throwable) {
            errors += "MyMemory：${throwable.message ?: "未知错误"}"
        }
        throw IllegalStateException(errors.joinToString("；"))
    }

    private fun bing(texts: List<String>): List<String> {
        if (texts.size != 1) throw IllegalStateException("Bing 免费接口每次只能翻译一句")
        val access = bingAccess()
        val url = "https://cn.bing.com/ttranslatev3?isVertical=1&&IG=${access.ig}&IID=${access.iid}"
        val form = FormBody.Builder()
            .add("text", texts.first())
            .add("fromLang", "ja")
            .add("to", "zh-Hans")
            .add("tryFetchingGenderDebiasedTranslations", "true")
            .add("key", access.key)
            .add("token", access.token)
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Referer", BING_PAGE)
            .header("User-Agent", BROWSER_UA)
            .post(form)
            .build()
        return try {
            val array = JSONArray(execute(request))
            val translated = array.optJSONObject(0)
                ?.optJSONArray("translations")
                ?.optJSONObject(0)
                ?.optString("text")
                .orEmpty()
                .trim()
            if (translated.isBlank()) throw IllegalStateException("Bing 译文为空")
            listOf(unescape(translated))
        } catch (throwable: Throwable) {
            bingAccessValue = null
            throw throwable
        }
    }

    @Synchronized
    private fun bingAccess(): BingAccess {
        val cached = bingAccessValue
        if (cached != null && System.currentTimeMillis() - cached.at < BING_TOKEN_TTL_MS) return cached
        val request = Request.Builder()
            .url(BING_PAGE)
            .header("Referer", BING_PAGE)
            .header("User-Agent", BROWSER_UA)
            .get()
            .build()
        val html = execute(request)
        val ig = Regex("IG:\"([^\"]+)\"").find(html)?.groupValues?.get(1)
            ?: throw IllegalStateException("Bing 页面缺少 IG")
        val iid = Regex("data-iid=\"([^\"]+)\"").find(html)?.groupValues?.get(1)
            ?: throw IllegalStateException("Bing 页面缺少 IID")
        val params = Regex("var params_AbusePreventionHelper = \\[(\\d+),\"([^\"]+)\",")
            .find(html) ?: throw IllegalStateException("Bing 页面缺少访问令牌")
        val access = BingAccess(
            ig = ig,
            iid = iid,
            key = params.groupValues[1],
            token = params.groupValues[2],
            at = System.currentTimeMillis(),
        )
        bingAccessValue = access
        return access
    }

    private fun sogou(texts: List<String>): List<String> {
        if (texts.size != 1) throw IllegalStateException("搜狗免费接口每次只能翻译一句")
        val text = texts.first()
        val sign = md5("ja" + "zh-CHS" + text + SOGOU_SECRET)
        val form = FormBody.Builder()
            .add("from", "ja")
            .add("to", "zh-CHS")
            .add("text", text)
            .add("uuid", UUID.randomUUID().toString())
            .add("s", sign)
            .add("client", "pc")
            .add("fr", "browser_pc")
            .add("needQc", "1")
            .build()
        val request = Request.Builder()
            .url(SOGOU_API)
            .header("User-Agent", BROWSER_UA)
            .header("Referer", SOGOU_PAGE)
            .header("Origin", "https://fanyi.sogou.com")
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Accept", "application/json")
            .header("Cookie", sogouCookie())
            .post(form)
            .build()
        return try {
            val json = JSONObject(execute(request))
            val translate = json.optJSONObject("data")
                ?.optJSONObject("translate")
                ?: throw IllegalStateException("搜狗返回为空")
            val code = translate.optString("errorCode")
            val translated = translate.optString("dit").trim()
            if (code != "0" || translated.isBlank()) {
                throw IllegalStateException("搜狗免费接口失败：${code.ifBlank { "无译文" }}")
            }
            listOf(unescape(translated))
        } catch (throwable: Throwable) {
            sogouCookieValue = null
            throw throwable
        }
    }

    @Synchronized
    private fun sogouCookie(): String {
        val cached = sogouCookieValue
        if (!cached.isNullOrBlank()) return cached
        val request = Request.Builder()
            .url(SOGOU_PAGE)
            .header("User-Agent", BROWSER_UA)
            .header("Referer", SOGOU_PAGE)
            .get()
            .build()
        val cookies = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("搜狗页面 HTTP ${response.code}")
            response.headers.values("Set-Cookie")
                .mapNotNull { it.substringBefore(';').takeIf { part -> part.contains('=') } }
                .joinToString("; ")
        }
        if (cookies.isBlank()) throw IllegalStateException("搜狗页面未返回 Cookie")
        sogouCookieValue = cookies
        return cookies
    }

    private fun youdao(texts: List<String>): List<String> {
        if (texts.size != 1) throw IllegalStateException("有道免费接口每次只能翻译一句")
        val form = FormBody.Builder()
            .add("q", texts.first())
            .add("from", "ja")
            .add("to", "zh-CHS")
            .build()
        val request = Request.Builder()
            .url("https://aidemo.youdao.com/trans")
            .header("User-Agent", "Mozilla/5.0")
            .post(form)
            .build()
        val json = JSONObject(execute(request))
        val translations = json.optJSONArray("translation")
        val translated = translations?.optString(0).orEmpty().trim()
        if (translated.isBlank()) {
            throw IllegalStateException(
                "有道免费接口失败：${json.optString("errorCode").ifBlank { "无译文" }}",
            )
        }
        return listOf(unescape(translated))
    }

    private fun myMemory(texts: List<String>): List<String> {
        if (texts.size != 1) throw IllegalStateException("MyMemory 每次只能翻译一句")
        val text = texts.first()
        val url = "https://api.mymemory.translated.net/get?q=" +
            URLEncoder.encode(text, "UTF-8") +
            "&langpair=" + URLEncoder.encode("ja|zh-CN", "UTF-8")
        val request = Request.Builder().url(url).get().build()
        val json = JSONObject(execute(request))
        if (json.optInt("responseStatus", 200) != 200) {
            throw IllegalStateException(
                "MyMemory 错误 ${json.optString("responseStatus")}：${json.optString("responseDetails")}",
            )
        }
        if (json.optBoolean("quotaFinished", false)) {
            throw IllegalStateException("MyMemory 免费额度已用完")
        }
        val data = json.optJSONObject("responseData")
            ?: throw IllegalStateException("MyMemory 返回为空")
        val translated = unescape(data.optString("translatedText")).trim()
        if (translated.isBlank()) throw IllegalStateException("MyMemory 译文为空")
        return listOf(translated)
    }

    private fun deepl(texts: List<String>, config: TranslationConfig): List<String> {
        val official = if (config.apiKey.endsWith(":fx")) {
            "https://api-free.deepl.com/v2/translate"
        } else {
            "https://api.deepl.com/v2/translate"
        }
        val endpoint = endpoint(config, "/v2/translate", official)
        val form = FormBody.Builder()
            .add("source_lang", "JA")
            .add("target_lang", "ZH")
        texts.forEach { form.add("text", it) }
        val request = Request.Builder()
            .url(endpoint)
            .header("Authorization", "DeepL-Auth-Key ${config.apiKey}")
            .post(form.build())
            .build()
        val body = execute(request)
        val translations = JSONObject(body).getJSONArray("translations")
        return (0 until translations.length()).map { translations.getJSONObject(it).optString("text") }
    }

    private fun baidu(texts: List<String>, config: TranslationConfig): List<String> {
        val query = texts.joinToString("\n")
        val salt = System.currentTimeMillis().toString()
        val sign = md5(config.appId + query + salt + config.apiKey)
        val form = FormBody.Builder()
            .add("q", query)
            .add("from", "jp")
            .add("to", "zh")
            .add("appid", config.appId)
            .add("salt", salt)
            .add("sign", sign)
            .build()
        val request = Request.Builder()
            .url(endpoint(config, "/api/trans/vip/translate", "https://fanyi-api.baidu.com/api/trans/vip/translate"))
            .post(form)
            .build()
        val json = JSONObject(execute(request))
        if (json.has("error_code")) {
            throw IllegalStateException("百度翻译错误 ${json.optString("error_code")}：${json.optString("error_msg")}")
        }
        val results = json.optJSONArray("trans_result") ?: throw IllegalStateException("百度翻译返回为空")
        if (results.length() == texts.size) {
            return (0 until results.length()).map { results.getJSONObject(it).optString("dst") }
        }
        val joined = (0 until results.length()).joinToString("\n") { results.getJSONObject(it).optString("dst") }
        val lines = joined.split("\n")
        if (lines.size == texts.size) return lines
        throw IllegalStateException("百度翻译返回行数不一致")
    }

    private fun google(texts: List<String>, config: TranslationConfig): List<String> {
        val payload = JSONObject()
            .put("q", JSONArray().apply { texts.forEach { put(it) } })
            .put("source", "ja")
            .put("target", "zh-CN")
            .put("format", "text")
            .toString()
        val target = endpoint(
            config,
            "/language/translate/v2",
            "https://translation.googleapis.com/language/translate/v2",
        )
        val url = target + (if ('?' in target) "&" else "?") + "key=" +
            URLEncoder.encode(config.apiKey, "UTF-8")
        val request = Request.Builder()
            .url(url)
            .post(payload.toRequestBody(jsonType))
            .build()
        val body = execute(request)
        val translations = JSONObject(body)
            .getJSONObject("data")
            .getJSONArray("translations")
        return (0 until translations.length()).map {
            unescape(translations.getJSONObject(it).optString("translatedText"))
        }
    }

    private fun openAi(texts: List<String>, config: TranslationConfig): List<String> {
        val base = config.proxyUrl.ifBlank { config.baseUrl }
        val endpoint = base.trimEnd('/').let {
            if (it.endsWith("/chat/completions")) it else "$it/chat/completions"
        }
        val input = JSONArray().apply { texts.forEach { put(it) } }
        val messages = JSONArray()
            .put(
                JSONObject()
                    .put("role", "system")
                    .put("content", "你是日译中字幕翻译器。把用户给出的每一行日文译成自然、口语化的简体中文；保持行数一致；只输出 JSON 字符串数组，不要解释。"),
            )
            .put(JSONObject().put("role", "user").put("content", input.toString()))
        val payload = JSONObject()
            .put("model", config.model)
            .put("temperature", 0.2)
            .put("messages", messages)
            .toString()
        val request = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer ${config.apiKey}")
            .post(payload.toRequestBody(jsonType))
            .build()
        val body = execute(request)
        val content = JSONObject(body)
            .getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
            .optString("content")
            .trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = content.indexOf('[')
        val end = content.lastIndexOf(']')
        if (start < 0 || end <= start) throw IllegalStateException("OpenAI 返回格式不正确")
        val translations = JSONArray(content.substring(start, end + 1))
        if (translations.length() != texts.size) throw IllegalStateException("OpenAI 返回行数不一致")
        return (0 until translations.length()).map { translations.optString(it) }
    }

    private fun endpoint(config: TranslationConfig, path: String, official: String): String {
        val proxy = config.proxyUrl.trim().trimEnd('/')
        if (proxy.isBlank()) return official
        return if (proxy.endsWith(path)) proxy else proxy + path
    }

    private fun execute(request: Request): String {
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IllegalStateException(errorMessage(response.code, body))
            if (body.isBlank()) throw IllegalStateException("翻译服务返回为空")
            return body
        }
    }

    private fun errorMessage(code: Int, body: String): String = when (code) {
        401, 403 -> "API Key 无效或无权限"
        429 -> "请求过于频繁或额度不足"
        456 -> "翻译额度已用完"
        else -> "HTTP $code：${body.take(160)}"
    }

    private fun cacheKey(text: String, config: TranslationConfig): String =
        "${config.provider.id}|${config.baseUrl}|${config.model}|${config.proxyUrl}|${credentialTag(config)}|$text"

    private fun diskKey(texts: List<String>, config: TranslationConfig): String {
        val payload = "${config.provider.id}|${config.baseUrl}|${config.model}|${config.proxyUrl}|${credentialTag(config)}|" +
            JSONArray().apply { texts.forEach { put(it) } }.toString()
        return MessageDigest.getInstance("SHA-1")
            .digest(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun credentialTag(config: TranslationConfig): String =
        md5(config.apiKey + "|" + config.appId).take(12)

    private fun cacheDir(): File? = runCatching {
        File(AsmrApp.instance.cacheDir, "translation").apply { if (!exists()) mkdirs() }
    }.getOrNull()

    private fun readDisk(texts: List<String>, config: TranslationConfig): List<String>? {
        val file = cacheDir()?.let { File(it, diskKey(texts, config)) } ?: return null
        if (!file.exists()) return null
        if (System.currentTimeMillis() - file.lastModified() > CACHE_RETENTION_MS) {
            file.delete()
            return null
        }
        return runCatching {
            val array = JSONArray(file.readText())
            if (array.length() != texts.size) return@runCatching null
            (0 until array.length()).map { array.optString(it) }
        }.getOrNull()
    }

    private fun writeDisk(texts: List<String>, translated: List<String>, config: TranslationConfig) {
        if (translated.size != texts.size) return
        val dir = cacheDir() ?: return
        runCatching {
            File(dir, diskKey(texts, config)).writeText(
                JSONArray().apply { translated.forEach { put(it) } }.toString(),
            )
            pruneDir(dir)
        }
    }

    private fun pruneDir(dir: File) {
        val now = System.currentTimeMillis()
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        files.forEach { file ->
            if (now - file.lastModified() > CACHE_RETENTION_MS) file.delete()
        }
        val remain = dir.listFiles()?.filter { it.isFile } ?: return
        if (remain.size <= MAX_DISK_CACHE) return
        remain.sortedBy { it.lastModified() }
            .take(remain.size - MAX_DISK_CACHE)
            .forEach { it.delete() }
    }

    private fun memoryGet(key: String): String? = synchronized(cache) {
        val at = cacheTimes[key] ?: return@synchronized null
        if (System.currentTimeMillis() - at > CACHE_RETENTION_MS) {
            cache.remove(key)
            cacheTimes.remove(key)
            return@synchronized null
        }
        cache[key]
    }

    private fun memoryPut(key: String, value: String) = synchronized(cache) {
        cache[key] = value
        cacheTimes[key] = System.currentTimeMillis()
        if (cache.size > CACHE_LIMIT) {
            cache.clear()
            cacheTimes.clear()
        }
        Unit
    }

    private fun md5(value: String): String = MessageDigest.getInstance("MD5")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private fun unescape(value: String): String = value
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")
}
