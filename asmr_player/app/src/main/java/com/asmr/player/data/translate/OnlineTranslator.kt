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
    FIREFOX("firefox", "火狐本地引擎"),
    ;

    val free: Boolean
        get() = this == FREE || this == BING || this == SOGOU || this == YOUDAO || this == MYMEMORY || this == FIREFOX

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
            TranslationProvider.MYMEMORY, TranslationProvider.FIREFOX -> true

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

    private enum class TranslationTask {
        SUBTITLE,
        METADATA,
    }

    private const val CACHE_LIMIT = 1024
    private const val MAX_DISK_CACHE = 40
    private const val CACHE_RETENTION_MS = 7L * 24 * 3600 * 1000
    private const val MAX_PARALLEL = 2
    private const val MAX_BATCH_UNITS = 4
    private const val LOCAL_BATCH_CHARS = 480
    private const val MIN_REQUEST_GAP_MS = 600L
    private const val MAX_RETRIES = 2
    private const val METADATA_BATCH_SIZE = 16
    private const val METADATA_MAX_CHARS = 1_200
    private const val BING_PAGE = "https://cn.bing.com/Translator"
    private const val BING_TOKEN_TTL_MS = 30L * 60 * 1000
    private const val SOGOU_PAGE = "https://fanyi.sogou.com/text"
    private const val SOGOU_API = "https://fanyi.sogou.com/api/transpc/text/result"
    private const val SOGOU_SECRET = "109984457"
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val KANA = Regex("[\\u3040-\\u30ff]")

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
            translateChunk(listOf("こんにちは、今日も一緒に寝ようね。"), config, "ja").firstOrNull().orEmpty()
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
        sourceLang: String = "ja",
    ): List<String> {
        require(config.ready) { "翻译服务未配置完整" }
        return withContext(Dispatchers.IO) {
            val cached = diskMutex.withLock { readDisk(texts, config, sourceLang) }
            if (cached != null) return@withContext cached
            val lineUnits = texts.map {
                val normalized = TranslationText.normalize(it)
                if (config.provider == TranslationProvider.FIREFOX) {
                    if (normalized.isBlank()) emptyList() else listOf(normalized)
                } else {
                    splitSentences(normalized)
                }
            }
            val unique = lineUnits.flatten().filter { isTranslatable(it) }.distinct()
            val translated = mutableMapOf<String, String>()
            unique.forEach { text ->
                memoryGet(cacheKey(text, config, sourceLang))
                    ?.takeIf { !isUntranslated(text, it, sourceLang) }
                    ?.let { translated[text] = it }
            }
            val missing = unique.filterNot { translated.containsKey(it) }
            onProgress(translated.size, unique.size)
            if (missing.isNotEmpty()) {
                val cachedCount = translated.size
                translated.putAll(
                    translateUnits(missing, config, sourceLang) { done, _ ->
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
                diskMutex.withLock { writeDisk(texts, result, config, sourceLang) }
            }
            result
        }
    }

    suspend fun translateMetadata(
        texts: List<String>,
        config: TranslationConfig,
        sourceLang: String = "ja",
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): List<String> {
        require(config.ready) { "翻译服务未配置完整" }
        return withContext(Dispatchers.IO) {
            val normalized = texts.map { TranslationText.normalize(it) }
            val result = normalized.toMutableList()
            val indexes = normalized.indices.filter { isTranslatable(normalized[it]) }
            val batches = mutableListOf<MutableList<Int>>()
            var current = mutableListOf<Int>()
            var chars = 0
            indexes.forEach { index ->
                val length = normalized[index].length
                if (current.isNotEmpty() &&
                    (current.size >= METADATA_BATCH_SIZE || chars + length > METADATA_MAX_CHARS)
                ) {
                    batches += current
                    current = mutableListOf()
                    chars = 0
                }
                current += index
                chars += length
            }
            if (current.isNotEmpty()) batches += current

            var done = 0
            batches.forEach { batch ->
                val sources = batch.map { normalized[it] }
                val joined = sources.joinToString("\n")
                val joinedKey = cacheKey(joined, config, sourceLang)
                val lines = when {
                    config.provider == TranslationProvider.FIREFOX -> try {
                        BergamotEngine.translate(sources, sourceLang)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        AppLog.w("TRANSLATE", "火狐离线翻译失败", error)
                        emptyList()
                    }
                    config.provider == TranslationProvider.OPENAI -> {
                        val cached = memoryGet(joinedKey)
                        if (!cached.isNullOrBlank()) {
                            cached.split('\n').map { it.trim() }
                        } else {
                            val values = requestWithRetry(
                                texts = sources,
                                config = config,
                                sourceLang = sourceLang,
                                task = TranslationTask.METADATA,
                            )
                            if (values.size == batch.size) memoryPut(joinedKey, values.joinToString("\n"))
                            values
                        }
                    }
                    else -> {
                        val cached = memoryGet(joinedKey)
                        if (!cached.isNullOrBlank()) {
                            cached.split('\n').map { it.trim() }
                        } else {
                            val response = requestWithRetry(
                                texts = listOf(joined),
                                config = config,
                                sourceLang = sourceLang,
                                task = TranslationTask.METADATA,
                            )
                            val raw = response.firstOrNull().orEmpty()
                            val split = raw.split('\n').map { it.trim() }
                            if (split.size == batch.size) memoryPut(joinedKey, raw)
                            split
                        }
                    }
                }
                if (lines.size == batch.size) {
                    batch.forEachIndexed { offset, index ->
                        val translated = lines.getOrNull(offset).orEmpty()
                        if (translated.isNotBlank()) result[index] = translated
                    }
                }
                done += batch.size
                onProgress(done, indexes.size)
            }
            result
        }
    }

    private suspend fun translateUnits(
        texts: List<String>,
        config: TranslationConfig,
        sourceLang: String,
        task: TranslationTask = TranslationTask.SUBTITLE,
        onProgress: (Int, Int) -> Unit,
    ): Map<String, String> =
        coroutineScope {
            val done = java.util.concurrent.atomic.AtomicInteger(0)
            batches(texts, config).map { batch ->
                async(Dispatchers.IO) {
                    val values = semaphore.withPermit {
                        val result = requestWithRetry(batch, config, sourceLang, task)
                        if (result.size != batch.size) {
                            emptyList()
                        } else {
                            batch.zip(result)
                                .filter { (source, target) ->
                                    target.isNotBlank() && !isUntranslated(source, target, sourceLang)
                                }
                                .onEach { (source, target) ->
                                    memoryPut(cacheKey(source, config, sourceLang), target)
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

    private suspend fun requestWithRetry(
        texts: List<String>,
        config: TranslationConfig,
        sourceLang: String,
        task: TranslationTask = TranslationTask.SUBTITLE,
    ): List<String> {
        var error: Throwable? = null
        repeat(MAX_RETRIES) { attempt ->
            if (config.provider != TranslationProvider.FIREFOX) paceRequest()
            try {
                val values = translateChunk(texts, config, sourceLang, task)
                if (validTranslation(texts, values, sourceLang)) {
                    return values
                }
                error = IllegalStateException("译文未完成或仍为原文")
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

    private fun validTranslation(texts: List<String>, values: List<String>, sourceLang: String): Boolean =
        values.size == texts.size &&
            values.all { it.isNotBlank() } &&
            values.indices.none { isUntranslated(texts[it], values[it], sourceLang) }

    private fun isUntranslated(source: String, target: String, sourceLang: String): Boolean {
        val value = target.trim()
        if (value.isEmpty() || value == source.trim()) return true
        return sourceLang == "ja" && KANA.containsMatchIn(value)
    }

    private suspend fun translateChunk(
        texts: List<String>,
        config: TranslationConfig,
        sourceLang: String,
        task: TranslationTask = TranslationTask.SUBTITLE,
    ): List<String> =
        when (config.provider) {
            TranslationProvider.FREE -> freeTranslate(texts, sourceLang)
            TranslationProvider.BING -> bing(texts, sourceLang)
            TranslationProvider.SOGOU -> sogou(texts, sourceLang)
            TranslationProvider.YOUDAO -> youdao(texts, sourceLang)
            TranslationProvider.MYMEMORY -> myMemory(texts, sourceLang)
            TranslationProvider.DEEPL -> deepl(texts, config, sourceLang)
            TranslationProvider.BAIDU -> baidu(texts, config, sourceLang)
            TranslationProvider.GOOGLE -> google(texts, config, sourceLang)
            TranslationProvider.OPENAI -> openAi(texts, config, sourceLang, task)
            TranslationProvider.FIREFOX -> BergamotEngine.translate(texts, sourceLang)
        }

    private fun batchSize(config: TranslationConfig): Int = when (config.provider) {
        TranslationProvider.FIREFOX -> 8
        else -> if (config.provider.free) 1 else MAX_BATCH_UNITS
    }

    private fun batches(texts: List<String>, config: TranslationConfig): List<List<String>> {
        if (config.provider != TranslationProvider.FIREFOX) return texts.chunked(batchSize(config))
        val result = mutableListOf<List<String>>()
        val current = mutableListOf<String>()
        var chars = 0
        val max = batchSize(config)
        texts.forEach { text ->
            if (current.isNotEmpty() &&
                (current.size >= max || chars + text.length > LOCAL_BATCH_CHARS)
            ) {
                result += current.toList()
                current.clear()
                chars = 0
            }
            current += text
            chars += text.length
        }
        if (current.isNotEmpty()) result += current.toList()
        return result
    }

    private fun freeTranslate(texts: List<String>, sourceLang: String): List<String> {
        val errors = mutableListOf<String>()
        try {
            val values = bing(texts, sourceLang)
            if (validTranslation(texts, values, sourceLang)) return values
            errors += "Bing：译文未变化"
        } catch (throwable: Throwable) {
            errors += "Bing：${throwable.message ?: "未知错误"}"
        }
        try {
            val values = sogou(texts, sourceLang)
            if (validTranslation(texts, values, sourceLang)) return values
            errors += "搜狗：译文未变化"
        } catch (throwable: Throwable) {
            errors += "搜狗：${throwable.message ?: "未知错误"}"
        }
        try {
            val values = youdao(texts, sourceLang)
            if (validTranslation(texts, values, sourceLang)) return values
            errors += "有道：译文未变化"
        } catch (throwable: Throwable) {
            errors += "有道：${throwable.message ?: "未知错误"}"
        }
        try {
            val values = myMemory(texts, sourceLang)
            if (validTranslation(texts, values, sourceLang)) return values
            errors += "MyMemory：译文未变化"
        } catch (throwable: Throwable) {
            errors += "MyMemory：${throwable.message ?: "未知错误"}"
        }
        throw IllegalStateException(errors.joinToString("；"))
    }

    private fun bing(texts: List<String>, sourceLang: String): List<String> {
        if (texts.size != 1) throw IllegalStateException("Bing 免费接口每次只能翻译一句")
        val access = bingAccess()
        val url = "https://cn.bing.com/ttranslatev3?isVertical=1&&IG=${access.ig}&IID=${access.iid}"
        val form = FormBody.Builder()
            .add("text", texts.first())
            .add("fromLang", sourceLang)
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

    private fun sogou(texts: List<String>, sourceLang: String): List<String> {
        if (texts.size != 1) throw IllegalStateException("搜狗免费接口每次只能翻译一句")
        val text = texts.first()
        val sign = md5(sourceLang + "zh-CHS" + text + SOGOU_SECRET)
        val form = FormBody.Builder()
            .add("from", sourceLang)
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

    private fun youdao(texts: List<String>, sourceLang: String): List<String> {
        if (texts.size != 1) throw IllegalStateException("有道免费接口每次只能翻译一句")
        val form = FormBody.Builder()
            .add("q", texts.first())
            .add("from", sourceLang)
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

    private fun myMemory(texts: List<String>, sourceLang: String): List<String> {
        if (texts.size != 1) throw IllegalStateException("MyMemory 每次只能翻译一句")
        val text = texts.first()
        val url = "https://api.mymemory.translated.net/get?q=" +
            URLEncoder.encode(text, "UTF-8") +
            "&langpair=" + URLEncoder.encode("$sourceLang|zh-CN", "UTF-8")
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

    private fun deepl(
        texts: List<String>,
        config: TranslationConfig,
        sourceLang: String,
    ): List<String> {
        val official = if (config.apiKey.endsWith(":fx")) {
            "https://api-free.deepl.com/v2/translate"
        } else {
            "https://api.deepl.com/v2/translate"
        }
        val endpoint = endpoint(config, "/v2/translate", official)
        val form = FormBody.Builder()
            .add("source_lang", sourceLang.uppercase())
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

    private fun baidu(
        texts: List<String>,
        config: TranslationConfig,
        sourceLang: String,
    ): List<String> {
        val query = texts.joinToString("\n")
        val salt = System.currentTimeMillis().toString()
        val sign = md5(config.appId + query + salt + config.apiKey)
        val from = if (sourceLang == "ja") "jp" else sourceLang
        val form = FormBody.Builder()
            .add("q", query)
            .add("from", from)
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

    private fun google(
        texts: List<String>,
        config: TranslationConfig,
        sourceLang: String,
    ): List<String> {
        val payload = JSONObject()
            .put("q", JSONArray().apply { texts.forEach { put(it) } })
            .put("source", sourceLang)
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

    private fun openAi(
        texts: List<String>,
        config: TranslationConfig,
        sourceLang: String,
        task: TranslationTask,
    ): List<String> {
        val base = config.proxyUrl.ifBlank { config.baseUrl }
        val endpoint = base.trimEnd('/').let {
            if (it.endsWith("/chat/completions")) it else "$it/chat/completions"
        }
        val input = JSONArray().apply { texts.forEach { put(it) } }
        val sourceLabel = if (sourceLang == "ja") "日文" else "英文"
        val messages = JSONArray()
            .put(
                JSONObject()
                    .put("role", "system")
                    .put("content", openAiInstruction(task, sourceLabel)),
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

    private fun openAiInstruction(task: TranslationTask, sourceLabel: String): String = when (task) {
        TranslationTask.SUBTITLE ->
            "你在翻译连续字幕。用户输入是 JSON 字符串数组，每一项是一条前后相接的${sourceLabel}字幕；" +
                "请逐项翻译成自然、口语化的简体中文，输出同长度 JSON 字符串数组。" +
                "要求：不合并、不拆分、不省略行；保持说话人语气、称呼和语气词；" +
                "上一行是未说完的句子时按上下文译完整，但不要添加原文没有的信息；专有名词保持统一；" +
                "只输出 JSON 数组，不要解释。"
        TranslationTask.METADATA ->
            "你在翻译 ASMR 作品元数据。用户输入是 JSON 字符串数组，每项可能是作品标题、社团名、标签、声优名或音轨名；" +
                "请逐项翻译成简体中文，输出同长度 JSON 字符串数组。" +
                "要求：标题和社团保留专有名词与作品名，标签用简短名词，声优名按中文习惯保留；" +
                "不合并、不省略行；只输出 JSON 数组，不要解释。"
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

    private fun cacheKey(text: String, config: TranslationConfig, sourceLang: String): String =
        "${config.provider.id}|${config.baseUrl}|${config.model}|${config.proxyUrl}|${sourceTag(sourceLang)}${credentialTag(config)}|$text"

    private fun diskKey(
        texts: List<String>,
        config: TranslationConfig,
        sourceLang: String,
    ): String {
        val payload = "${config.provider.id}|${config.baseUrl}|${config.model}|${config.proxyUrl}|${sourceTag(sourceLang)}${credentialTag(config)}|" +
            JSONArray().apply { texts.forEach { put(it) } }.toString()
        return MessageDigest.getInstance("SHA-1")
            .digest(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun sourceTag(sourceLang: String): String =
        if (sourceLang == "ja") "" else "$sourceLang|"

    private fun credentialTag(config: TranslationConfig): String =
        md5(config.apiKey + "|" + config.appId).take(12)

    private fun cacheDir(): File? = runCatching {
        File(AsmrApp.instance.cacheDir, "translation").apply { if (!exists()) mkdirs() }
    }.getOrNull()

    private fun readDisk(
        texts: List<String>,
        config: TranslationConfig,
        sourceLang: String,
    ): List<String>? {
        val file = cacheDir()?.let { File(it, diskKey(texts, config, sourceLang)) } ?: return null
        if (!file.exists()) return null
        if (System.currentTimeMillis() - file.lastModified() > CACHE_RETENTION_MS) {
            file.delete()
            return null
        }
        return runCatching {
            val array = JSONArray(file.readText())
            if (array.length() != texts.size) return@runCatching null
            val values = (0 until array.length()).map { array.optString(it) }
            if (values.indices.any { isUntranslated(texts[it], values[it], sourceLang) }) {
                file.delete()
                return@runCatching null
            }
            values
        }.getOrNull()
    }

    private fun writeDisk(
        texts: List<String>,
        translated: List<String>,
        config: TranslationConfig,
        sourceLang: String,
    ) {
        if (translated.size != texts.size) return
        val dir = cacheDir() ?: return
        runCatching {
            File(dir, diskKey(texts, config, sourceLang)).writeText(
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
