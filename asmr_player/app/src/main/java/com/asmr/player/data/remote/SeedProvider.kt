package com.asmr.player.data.remote

import android.content.Context
import com.asmr.player.AsmrApp
import com.asmr.player.util.AppLog
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object SeedProvider {

    private const val TTL_MS = 6L * 60 * 60 * 1000
    private const val PREFS = "seed_cache"

    private val dohEndpoints = listOf(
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

    private data class Cached(val at: Long, val addresses: List<String>)

    fun addresses(host: String): List<String> {
        val cached = memory[host] ?: readDisk(host)
        if (cached != null && System.currentTimeMillis() - cached.at < TTL_MS) {
            cached.addresses.takeIf { it.isNotEmpty() }?.let { return merge(it) }
        }
        val resolved = resolve(host)
        if (resolved.isNotEmpty()) {
            val entry = Cached(System.currentTimeMillis(), resolved)
            memory[host] = entry
            writeDisk(host, entry)
            AppLog.i("SEED", "$host 动态解析 ${resolved.size} 个节点：${resolved.joinToString(",")}")
            return merge(resolved)
        }
        AppLog.w("SEED", "$host 动态解析失败，使用内置节点")
        return merge(cached?.addresses.orEmpty())
    }

    fun refresh(host: String): List<String> {
        val resolved = resolve(host)
        if (resolved.isEmpty()) return emptyList()
        val entry = Cached(System.currentTimeMillis(), resolved)
        memory[host] = entry
        writeDisk(host, entry)
        AppLog.i("SEED", "$host 刷新到 ${resolved.size} 个节点：${resolved.joinToString(",")}")
        return merge(resolved)
    }

    private fun merge(resolved: List<String>): List<String> =
        (resolved + Upstream.fallbackSeeds).distinct()

    private fun resolve(host: String): List<String> {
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
            val parsed = runCatching { parseAnswers(body) }.getOrNull().orEmpty()
            if (parsed.isNotEmpty()) {
                AppLog.d("SEED", "$host 来自 $url")
                return parsed
            }
        }
        return emptyList()
    }

    private fun parseAnswers(body: String): List<String> {
        val json = JSONObject(body)
        val answers = json.optJSONArray("Answer") ?: return emptyList()
        val out = mutableListOf<String>()
        for (index in 0 until answers.length()) {
            val item = answers.optJSONObject(index) ?: continue
            if (item.optInt("type") != 1) continue
            val data = item.optString("data")
            if (data.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))) out += data
        }
        return out
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun readDisk(host: String): Cached? = runCatching {
        val context = AsmrApp.instance
        val raw = prefs(context).getString(host, null) ?: return null
        val json = JSONObject(raw)
        val addresses = json.optJSONArray("addresses")?.let { array ->
            List(array.length()) { array.optString(it) }
        }.orEmpty()
        Cached(json.optLong("at"), addresses)
    }.getOrNull()

    private fun writeDisk(host: String, cached: Cached) {
        runCatching {
            val json = JSONObject().apply {
                put("at", cached.at)
                put("addresses", org.json.JSONArray().apply { cached.addresses.forEach { put(it) } })
            }
            prefs(AsmrApp.instance).edit().putString(host, json.toString()).apply()
        }
    }
}
