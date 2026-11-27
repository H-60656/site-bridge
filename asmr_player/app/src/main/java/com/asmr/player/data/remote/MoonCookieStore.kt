package com.asmr.player.data.remote

import android.content.Context
import android.webkit.CookieManager
import com.asmr.player.AsmrApp
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl

object MoonCookieStore : CookieJar {

    private const val PREFS = "moon_cookie"
    private const val HOST = "asmrmoon.com"
    private const val TTL_MS = 30L * 60L * 1000L
    private const val KEY_SAVED_AT = "saved_at"
    private const val KEY_PREFIX = "cookie_"

    fun syncFromWebView(): Boolean {
        CookieManager.getInstance().flush()
        val header = CookieManager.getInstance().getCookie(AsmrMoonSource.VERIFY_URL) ?: return false
        val cookies = parseHeader(header)
        save(cookies)
        return cookies.containsKey("cf_clearance")
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (!isMoonHost(url.host) || cookies.isEmpty()) return
        save(cookies.associate { it.name to it.value })
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        if (!isMoonHost(url.host)) return emptyList()
        val prefs = prefs()
        val savedAt = prefs.getLong(KEY_SAVED_AT, 0L)
        if (savedAt <= 0L || System.currentTimeMillis() - savedAt > TTL_MS) {
            if (savedAt > 0L) clear()
            return emptyList()
        }
        return prefs.all.entries.mapNotNull { (key, value) ->
            if (!key.startsWith(KEY_PREFIX) || value !is String || value.isBlank()) return@mapNotNull null
            val name = key.removePrefix(KEY_PREFIX)
            if (name.isBlank()) return@mapNotNull null
            runCatching {
                Cookie.Builder()
                    .name(name)
                    .value(value)
                    .domain(HOST)
                    .path("/")
                    .build()
            }.getOrNull()
        }
    }

    fun clear() {
        prefs().edit().clear().apply()
    }

    private fun save(cookies: Map<String, String>) {
        if (cookies.isEmpty()) return
        val edit = prefs().edit()
        cookies.forEach { (name, value) ->
            if (name.isNotBlank() && value.isNotBlank()) edit.putString(KEY_PREFIX + name, value)
        }
        edit.putLong(KEY_SAVED_AT, System.currentTimeMillis()).apply()
    }

    private fun parseHeader(header: String): Map<String, String> =
        header.split(';').mapNotNull { part ->
            val index = part.indexOf('=')
            if (index <= 0) return@mapNotNull null
            val name = part.substring(0, index).trim()
            val value = part.substring(index + 1).trim()
            if (name.isBlank() || value.isBlank()) null else name to value
        }.toMap()

    private fun isMoonHost(host: String): Boolean =
        host == HOST || host.endsWith(".$HOST")

    private fun prefs() = AsmrApp.instance.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
