package com.asmr.player.data.remote

import android.content.Context
import com.asmr.player.AsmrApp
import com.asmr.player.util.AppLog
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object SeedProvider {

    private const val PREFS = "seed_cache"
    private const val MIN_TTL_MS = 120_000L
    private const val MAX_TTL_MS = 10L * 60 * 1000
    private const val FALLBACK_TTL_MS = 5L * 60 * 1000

    private val dohEndpoints = listOf(
        "https://223.5.5.5/resolve?name=%s&type=A",
        "https://dns.alidns.com/resolve?name=%s&type=A",
        "https://cloudflare-dns.com/dns-query?name=%s&type=A",
        "https://dns.google/resolve?name=%s&type=A",
    )

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    private val memory = java.util.concurrent.ConcurrentHashMap<String, Cached>()
    private val lastRefresh = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private data class Cached(val at: Long, val addresses: List<String>, val ttlMs: Long)

    private data class Resolved(val addresses: List<String>, val ttlMs: Long)

    fun addresses(host: String): List<String> {
        val cached = memory[host] ?: readDisk(host)
        if (cached != null && System.currentTimeMillis() - cached.at < cached.ttlMs) {
            cached.addresses.takeIf { it.isNotEmpty() }?.let { return merge(it) }
        }
        val resolved = resolve(host)
        if (resolved != null && resolved.addresses.isNotEmpty()) {
            val entry = Cached(System.currentTimeMillis(), resolved.addresses, resolved.ttlMs)
            memory[host] = entry
            writeDisk(host, entry)
            AppLog.i(
                "SEED",
                "$host 动态解析 ${resolved.addresses.size} 个节点（TTL ${ttlLabel(resolved.ttlMs)}）：${resolved.addresses.joinToString(",")}",
            )
            return merge(resolved.addresses)
        }
        AppLog.w("SEED", "$host 动态解析失败，使用内置节点")
        return merge(cached?.addresses.orEmpty())
    }

    fun refreshAsync(host: String, minGapMs: Long = 30_000L) {
        val now = System.currentTimeMillis()
        val claimed = lastRefresh.compute(host) { _, last ->
            if (last != null && now - last < minGapMs) last else now
        } == now
        if (!claimed) return
        Thread({
            runCatching { refresh(host) }
        }, "seed-refresh").apply { isDaemon = true }.start()
    }

    fun refreshThrottled(host: String, minGapMs: Long = 60_000L): List<String> {
        val now = System.currentTimeMillis()
        if (now - (lastRefresh[host] ?: 0L) < minGapMs) return addresses(host)
        lastRefresh[host] = now
        return refresh(host).ifEmpty { addresses(host) }
    }

    fun refresh(host: String): List<String> {
        val resolved = resolve(host) ?: return emptyList()
        val entry = Cached(System.currentTimeMillis(), resolved.addresses, resolved.ttlMs)
        memory[host] = entry
        writeDisk(host, entry)
        AppLog.i(
            "SEED",
            "$host 刷新到 ${resolved.addresses.size} 个节点（TTL ${ttlLabel(resolved.ttlMs)}）：${resolved.addresses.joinToString(",")}",
        )
        return merge(resolved.addresses)
    }

    private fun merge(resolved: List<String>): List<String> =
        if (resolved.isEmpty()) Upstream.fallbackSeeds
        else (resolved + Upstream.fallbackSeeds.take(1)).distinct()

    private fun resolve(host: String): Resolved? {
        for (template in dohEndpoints) {
            val url = String.format(template, host)
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/dns-json")
                .build()
            val body = runCatching {
                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) response.body?.string() else null
                }
            }.getOrNull() ?: continue
            val parsed = runCatching { parseAnswers(body) }.getOrNull() ?: continue
            if (parsed.addresses.isNotEmpty()) {
                AppLog.d("SEED", "$host 来自 $url")
                return parsed
            }
        }
        return null
    }

    private fun parseAnswers(body: String): Resolved? {
        val json = JSONObject(body)
        if (json.optInt("Status", 0) != 0) return null
        val answers = json.optJSONArray("Answer") ?: return null
        val out = mutableListOf<String>()
        var minTtlMs = Long.MAX_VALUE
        for (index in 0 until answers.length()) {
            val item = answers.optJSONObject(index) ?: continue
            val ttl = item.optLong("TTL", 0L)
            if (ttl > 0) minTtlMs = minOf(minTtlMs, ttl * 1000)
            if (item.optInt("type") != 1) continue
            val data = item.optString("data")
            if (data.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")) && isPublicAddress(data)) out += data
        }
        if (out.isEmpty()) return null
        val ttlMs = clampTtl(if (minTtlMs == Long.MAX_VALUE) FALLBACK_TTL_MS else minTtlMs)
        return Resolved(out, ttlMs)
    }

    private fun isPublicAddress(value: String): Boolean {
        val parts = value.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return false
        val first = parts[0]
        val second = parts[1]
        if (first == 0 || first == 10 || first == 127 || first == 169) return false
        if (first == 192 && second == 168) return false
        if (first == 172 && second in 16..31) return false
        if (first == 100 && second in 64..127) return false
        return true
    }

    private fun clampTtl(value: Long): Long = value.coerceIn(MIN_TTL_MS, MAX_TTL_MS)

    private fun ttlLabel(ttlMs: Long): String = "${ttlMs / 1000}s"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun readDisk(host: String): Cached? = runCatching {
        val context = AsmrApp.instance
        val raw = prefs(context).getString(host, null) ?: return null
        val json = JSONObject(raw)
        val addresses = json.optJSONArray("addresses")?.let { array ->
            List(array.length()) { array.optString(it) }
        }.orEmpty()
        Cached(json.optLong("at"), addresses, clampTtl(json.optLong("ttl", FALLBACK_TTL_MS)))
    }.getOrNull()

    private fun writeDisk(host: String, cached: Cached) {
        runCatching {
            val json = JSONObject().apply {
                put("at", cached.at)
                put("ttl", cached.ttlMs)
                put("addresses", org.json.JSONArray().apply { cached.addresses.forEach { put(it) } })
            }
            prefs(AsmrApp.instance).edit().putString(host, json.toString()).apply()
        }
    }
}
