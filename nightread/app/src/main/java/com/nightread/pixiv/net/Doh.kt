package com.nightread.pixiv.net

import android.util.Base64
import com.nightread.pixiv.core.AppSettings
import com.nightread.pixiv.core.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class Doh(private val settings: AppSettings) {

    private data class CachedIps(val ips: List<String>, val expiresAt: Long)

    private data class CachedEchList(val options: List<ByteArray>, val expiresAt: Long)

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val pinned = when (hostname) {
                    "dns.alidns.com" -> listOf("223.5.5.5", "223.6.6.6")
                    "cloudflare-dns.com" -> listOf("104.16.248.249", "104.16.249.249")
                    else -> emptyList()
                }
                if (pinned.isEmpty()) return Dns.SYSTEM.lookup(hostname)
                return pinned.mapNotNull { ip -> runCatching { InetAddress.getByName(ip) }.getOrNull() }
            }
        })
        .build()

    private val addresses = ConcurrentHashMap<String, CachedIps>()
    private val echLists = ConcurrentHashMap<String, CachedEchList>()
    private val echLocks = ConcurrentHashMap<String, Mutex>()

    @Volatile
    var lastEchProvider: String = "none"
        private set

    @Volatile
    var lastFromFallback: Boolean = false
        private set

    private val endpoints = listOf(
        "https://dns.alidns.com/resolve",
        "https://223.5.5.5/resolve",
        "https://cloudflare-dns.com/dns-query",
    )

    /**
     * 解析 [host] 的 A 记录。
     * 静态池里的域名默认直接返回（省一次网络往返）；[force] = true 时跳过静态池、
     * 强制向 DoH 查询 —— "刷新已知 IP" 这类调用必须用 force，否则永远只会拿回池里第一条。
     */
    suspend fun resolve(host: String, force: Boolean = false): List<String> = withContext(Dispatchers.IO) {
        if (!force) {
            val known = Pools.known(host)
            if (known.isNotEmpty()) return@withContext known
        }
        val now = System.currentTimeMillis()
        if (!force) {
            addresses[host]?.takeIf { it.ips.isNotEmpty() && it.expiresAt > now }?.let { return@withContext it.ips }
        }
        val answer = query(host, 1)
        val usable = answer.values.filter(::isPublicAddress)
        if (usable.isEmpty()) return@withContext emptyList()
        addresses[host] = CachedIps(usable, now + answer.ttlMs)
        usable
    }

    suspend fun echOptions(host: String, force: Boolean = false): List<ByteArray> = withContext(Dispatchers.IO) {
        echLocks.getOrPut(host) { Mutex() }.withLock {
            loadEchOptions(host, force)
        }
    }

    private suspend fun loadEchOptions(host: String, force: Boolean): List<ByteArray> {
        val now = System.currentTimeMillis()
        if (!force) {
            echLists[host]?.takeIf { it.expiresAt > now }?.let { return it.options }
        }
        val options = mutableListOf<ByteArray>()
        storedEch()?.let { options.add(it) }
        val lookup = buildList {
            if (host.isNotBlank() && host !in ECH_LOOKUP_NAMES) add(host)
            addAll(ECH_LOOKUP_NAMES)
        }
        val fetched = withTimeoutOrNull(ECH_FETCH_BUDGET) {
            coroutineScope {
                lookup.map { name -> async(Dispatchers.IO) { name to queryValidEch(name) } }.awaitAll()
            }
        } ?: emptyList()
        for ((name, config) in fetched) {
            if (config == null) continue
            if (options.none { it.contentEquals(config) }) options.add(config)
            if (name != "builtin") lastEchProvider = name
        }
        // 兜底配置始终作为最后一档候选追加，所以不能用 options.isEmpty() 判断"是否取到了真的配置"；
        // 必须在追加之前记下来，否则 lastFromFallback 永远为 false、ECH 重试路径不会终止。
        val hadRealConfig = options.isNotEmpty()
        if (options.none { it.contentEquals(FALLBACK_ECH) }) {
            options.add(FALLBACK_ECH)
            Logx.i("Doh", "$host 追加内置兜底配置作为最后一档候选")
        }
        if (!hadRealConfig) {
            lastEchProvider = "fallback"
            lastFromFallback = true
            Logx.w("Doh", "$host 取不到 ECH 配置，只剩内置兜底值（共 ${options.size} 份）")
        } else {
            lastFromFallback = false
            Logx.i("Doh", "$host ECH 候选 ${options.size} 份，首选来源 $lastEchProvider")
        }
        echLists[host] = CachedEchList(options, now + CACHE_TTL)
        return options
    }

    suspend fun echConfig(host: String, force: Boolean = false): ByteArray? = echOptions(host, force).firstOrNull()

    suspend fun echConfig(force: Boolean = false): ByteArray? = echConfig(Pools.API_HOST, force)

    fun invalidateEch(host: String? = null) {
        if (host.isNullOrBlank()) echLists.clear() else echLists.remove(host)
        settings.verifiedEch = ""
        settings.verifiedEchAt = 0L
    }

    fun saveVerified(config: ByteArray, host: String) {
        val encoded = Base64.encodeToString(config, Base64.NO_WRAP)
        settings.verifiedEch = encoded
        settings.verifiedEchAt = System.currentTimeMillis()
        echLists[host] = CachedEchList(listOf(config), System.currentTimeMillis() + CACHE_TTL)
    }

    fun echName(config: ByteArray): String? = publicNameOf(config)

    fun acceptRetryConfig(config: ByteArray, host: String): Boolean {
        if (!isValidEch(config)) return false
        saveVerified(config, host)
        Logx.i("Doh", "已采纳边缘回传的 ECH 配置（${config.size} 字节，${publicNameOf(config)}）")
        return true
    }

    private fun storedEch(): ByteArray? {
        val encoded = settings.verifiedEch
        if (encoded.isBlank()) return null
        val decoded = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull() ?: return null
        return decoded.takeIf(::isValidEch)
    }

    private fun isValidEch(config: ByteArray): Boolean = publicNameOf(config) in ALLOWED_ECH_NAMES

    private fun publicNameOf(config: ByteArray): String? {
        if (config.size < 6) return null
        var p = 0
        val listLength = be16(config, 0)
        if (listLength + 2 != config.size) return null
        p = 2
        if (be16(config, p) != 0xfe0d) return null
        val configLength = be16(config, p + 2)
        if (p + 4 + configLength > config.size) return null
        p += 4
        p += 1
        p += 2
        val keyLength = be16(config, p)
        p += 2 + keyLength
        if (p + 2 > config.size) return null
        val suiteLength = be16(config, p)
        p += 2 + suiteLength
        if (p + 2 > config.size) return null
        p += 1
        val nameLength = config[p].toInt() and 0xff
        p += 1
        if (p + nameLength > config.size) return null
        return String(config, p, nameLength, Charsets.ISO_8859_1)
    }

    private fun be16(data: ByteArray, index: Int): Int =
        ((data[index].toInt() and 0xff) shl 8) or (data[index + 1].toInt() and 0xff)

    private fun decodeEch(value: String): ByteArray? {
        val marker = value.indexOf("ech=")
        val payload = if (marker >= 0) {
            val rest = value.substring(marker + 4).trimStart()
            if (rest.startsWith("\"")) rest.substring(1).substringBefore("\"") else rest.substringBefore(" ")
        } else {
            value.trim().removeSurrounding("\"")
        }
        if (payload.isEmpty()) return null
        return runCatching { Base64.decode(payload, Base64.DEFAULT) }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?.takeIf(::isValidEch)
    }

    private data class DohAnswer(val values: List<String>, val ttlMs: Long)

    private suspend fun queryValidEch(name: String): ByteArray? {
        if (!settings.dohEnabled) return null
        return coroutineScope {
            endpoints.map { endpoint -> async(Dispatchers.IO) { fetchEch(endpoint, name) } }
                .awaitAll()
                .firstOrNull { it != null }
        }
    }

    private fun fetchEch(endpoint: String, name: String): ByteArray? {
        val body = fetchBody(endpoint, name, 65) ?: return null
        val answer = runCatching { parseAnswers(body, 65) }.getOrNull() ?: return null
        answer.values.forEach { value -> decodeEch(value)?.let { return it } }
        return null
    }

    private fun fetchBody(endpoint: String, name: String, type: Int): String? {
        val url = runCatching {
            endpoint.toHttpUrl().newBuilder()
                .addQueryParameter("name", name)
                .addQueryParameter("type", type.toString())
                .build()
        }.getOrNull() ?: return null
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-json")
            .build()
        return runCatching {
            client.newCall(request).execute().use { response ->
                if (response.code != 200) null else response.body?.string()
            }
        }.getOrNull()
    }

    private fun query(name: String, type: Int): DohAnswer {
        if (!settings.dohEnabled) return DohAnswer(emptyList(), DEFAULT_TTL)
        for (endpoint in endpoints) {
            val body = fetchBody(endpoint, name, type)
            if (body == null) {
                Logx.w("Doh", "端点不可用：${endpoint.substringAfter("://").substringBefore("/")}")
                continue
            }
            val answer = runCatching { parseAnswers(body, type) }.getOrNull()
            if (answer == null || answer.values.isEmpty()) {
                Logx.w("Doh", "端点无 type=$type 记录：${endpoint.substringAfter("://").substringBefore("/")}")
                continue
            }
            return answer
        }
        return DohAnswer(emptyList(), DEFAULT_TTL)
    }

    private fun parseAnswers(json: String, type: Int): DohAnswer {
        val root = JSONObject(json)
        if (root.optInt("Status", 0) != 0) return DohAnswer(emptyList(), DEFAULT_TTL)
        val answers = root.optJSONArray("Answer") ?: return DohAnswer(emptyList(), DEFAULT_TTL)
        val values = mutableListOf<String>()
        var minTtl = Long.MAX_VALUE
        for (i in 0 until answers.length()) {
            val item = answers.optJSONObject(i) ?: continue
            if (item.optInt("type", -1) != type) continue
            val data = item.optString("data", "")
            if (data.isEmpty()) continue
            values.add(data)
            minTtl = minOf(minTtl, item.optLong("TTL", DEFAULT_TTL / 1000))
        }
        val ttlMs = if (minTtl == Long.MAX_VALUE) DEFAULT_TTL else (minTtl * 1000).coerceIn(MIN_TTL, MAX_TTL)
        return DohAnswer(values, ttlMs)
    }

    private fun isPublicAddress(value: String): Boolean {
        val parts = value.split(".")
        if (parts.size != 4) return false
        val numbers = parts.map { it.toIntOrNull() ?: return false }
        if (numbers.any { it < 0 || it > 255 }) return false
        val first = numbers[0]
        val second = numbers[1]
        return when {
            first == 0 || first == 10 || first == 127 -> false
            first == 169 && second == 254 -> false
            first == 172 && second in 16..31 -> false
            first == 192 && second == 168 -> false
            first == 100 && second in 64..127 -> false
            first == 198 && second in 18..19 -> false
            first >= 224 -> false
            else -> true
        }
    }

    companion object {
        private val ECH_LOOKUP_NAMES = listOf("cloudflare-ech.com")
        private val ALLOWED_ECH_NAMES = setOf("cloudflare-ech.com")
        private const val MIN_TTL = 120_000L
        private const val MAX_TTL = 600_000L
        private const val DEFAULT_TTL = 300_000L
        private const val CACHE_TTL = 10 * 60 * 1000L
        private const val ECH_FETCH_BUDGET = 8_000L

        private val FALLBACK_ECH: ByteArray = Base64.decode(
            "AEX+DQBBQQAgACAcSYks+eq/zaXe9Jwn3482PydRtEFgPGGrVj9Su21HRwAEAAEAAQASY2xvdWRmbGFyZS1lY2guY29tAAA=",
            Base64.DEFAULT,
        )

    }
}
