package com.nightread.pixiv.core

import android.content.Context

enum class NetMode { AUTO, DIRECT, INTERFACE }

class AppSettings(context: Context) {

    private val prefs = context.getSharedPreferences("nightread_settings", Context.MODE_PRIVATE)

    var netMode: NetMode
        get() = runCatching { NetMode.valueOf(prefs.getString("net_mode", NetMode.AUTO.name)!!) }
            .getOrDefault(NetMode.AUTO)
        set(value) = prefs.edit().putString("net_mode", value.name).apply()

    var proxyUrl: String
        get() = prefs.getString("proxy_url", "") ?: ""
        set(value) = prefs.edit().putString("proxy_url", value.trim()).apply()

    var accessToken: String
        get() = prefs.getString("access_token", "") ?: ""
        set(value) = prefs.edit().putString("access_token", value).apply()

    var refreshToken: String
        get() = prefs.getString("refresh_token", "") ?: ""
        set(value) = prefs.edit().putString("refresh_token", value).apply()

    var tokenExpiresAt: Long
        get() = prefs.getLong("token_expires_at", 0L)
        set(value) = prefs.edit().putLong("token_expires_at", value).apply()

    var userName: String
        get() = prefs.getString("user_name", "") ?: ""
        set(value) = prefs.edit().putString("user_name", value).apply()

    var userId: Long
        get() = prefs.getLong("user_id", 0L)
        set(value) = prefs.edit().putLong("user_id", value).apply()

    var fontSize: Float
        get() = prefs.getFloat("reader_font_size", 17f)
        set(value) = prefs.edit().putFloat("reader_font_size", value).apply()

    var downloadDirUri: String
        get() = prefs.getString("download_dir_uri", "") ?: ""
        set(value) = prefs.edit().putString("download_dir_uri", value).apply()

    var lineHeight: Float
        get() = prefs.getFloat("reader_line_height", 1.7f)
        set(value) = prefs.edit().putFloat("reader_line_height", value).apply()

    var serifFont: Boolean
        get() = prefs.getBoolean("reader_serif", true)
        set(value) = prefs.edit().putBoolean("reader_serif", value).apply()

    var readerTheme: Int
        get() = prefs.getInt("reader_theme", 0)
        set(value) = prefs.edit().putInt("reader_theme", value).apply()

    var pageStepRatio: Float
        get() = prefs.getFloat("page_step_ratio", 0.9f).coerceIn(0.5f, 1.0f)
        set(value) = prefs.edit().putFloat("page_step_ratio", value.coerceIn(0.5f, 1.0f)).apply()

    var confirmDelete: Boolean
        get() = prefs.getBoolean("confirm_delete", true)
        set(value) = prefs.edit().putBoolean("confirm_delete", value).apply()

    var logExportHours: Int
        get() = prefs.getInt("log_export_hours", 72).coerceIn(1, 168)
        set(value) = prefs.edit().putInt("log_export_hours", value.coerceIn(1, 168)).apply()

    var logRetentionDays: Int
        get() = prefs.getInt("log_retention_days", 14).coerceIn(1, 90)
        set(value) = prefs.edit().putInt("log_retention_days", value.coerceIn(1, 90)).apply()

    var shelfOnRead: Boolean
        get() = prefs.getBoolean("shelf_on_read", true)
        set(value) = prefs.edit().putBoolean("shelf_on_read", value).apply()

    var smoothTurn: Boolean
        get() = prefs.getBoolean("smooth_turn", false)
        set(value) = prefs.edit().putBoolean("smooth_turn", value).apply()

    var volumeTurn: Boolean
        get() = prefs.getBoolean("volume_turn", true)
        set(value) = prefs.edit().putBoolean("volume_turn", value).apply()

    var longPressEnabled: Boolean
        get() = prefs.getBoolean("long_press_enabled", true)
        set(value) = prefs.edit().putBoolean("long_press_enabled", value).apply()

    var longPressBookmark: Boolean
        get() = prefs.getBoolean("long_press_bookmark", true)
        set(value) = prefs.edit().putBoolean("long_press_bookmark", value).apply()

    var longPressShelf: Boolean
        get() = prefs.getBoolean("long_press_shelf", true)
        set(value) = prefs.edit().putBoolean("long_press_shelf", value).apply()

    var longPressCache: Boolean
        get() = prefs.getBoolean("long_press_cache", true)
        set(value) = prefs.edit().putBoolean("long_press_cache", value).apply()

    var longPressHaptic: Boolean
        get() = prefs.getBoolean("long_press_haptic", true)
        set(value) = prefs.edit().putBoolean("long_press_haptic", value).apply()

    var themeMode: Int
        get() = prefs.getInt("theme_mode", 0)
        set(value) = prefs.edit().putInt("theme_mode", value).apply()

    var imageQuality: Int
        get() = prefs.getInt("image_quality", 0)
        set(value) = prefs.edit().putInt("image_quality", value).apply()

    var bridgePort: Int
        get() = prefs.getInt("bridge_port", 8765).coerceIn(1024, 65535)
        // 端口写坏（0 / >65535）会让 NanoHTTPD.start() 抛异常，而 BridgeService 只记日志，
        // 用户再也起不来服务、只能清数据；这里直接夹住。
        set(value) = prefs.edit().putInt("bridge_port", value.coerceIn(1024, 65535)).apply()

    val bridgeToken: String
        get() {
            val current = prefs.getString("bridge_token", "").orEmpty()
            if (current.isNotEmpty()) return current
            val fresh = java.util.UUID.randomUUID().toString().replace("-", "")
            prefs.edit().putString("bridge_token", fresh).apply()
            return fresh
        }

    var echEnabled: Boolean
        get() = prefs.getBoolean("ech_enabled", true)
        set(value) = prefs.edit().putBoolean("ech_enabled", value).apply()

    var imageIp: String
        get() = prefs.getString("image_ip", "") ?: ""
        set(value) = prefs.edit().putString("image_ip", value).apply()

    var compatTls: Boolean
        get() = prefs.getBoolean("compat_tls", false)
        set(value) = prefs.edit().putBoolean("compat_tls", value).apply()

    var verifiedEch: String
        get() = prefs.getString("verified_ech", "").orEmpty()
        set(value) = prefs.edit().putString("verified_ech", value).apply()

    var verifiedEchAt: Long
        get() = prefs.getLong("verified_ech_at", 0L)
        set(value) = prefs.edit().putLong("verified_ech_at", value).apply()

    var lastGoodEndpoint: String
        get() = prefs.getString("last_good_endpoint", "").orEmpty()
        set(value) = prefs.edit().putString("last_good_endpoint", value).apply()

    var preferredHosts: String
        get() = prefs.getString("preferred_hosts", "{}") ?: "{}"
        set(value) = prefs.edit().putString("preferred_hosts", value).apply()

    var dohEnabled: Boolean
        get() = prefs.getBoolean("doh_enabled", true)
        set(value) = prefs.edit().putBoolean("doh_enabled", value).apply()

    var autoStartBridge: Boolean
        get() = prefs.getBoolean("bridge_auto_start", true)
        set(value) = prefs.edit().putBoolean("bridge_auto_start", value).apply()

    var searchHistory: List<String>
        get() = prefs.getString("search_history", "").orEmpty()
            .split('\u0001')
            .filter { it.isNotBlank() }
        set(value) = prefs.edit()
            .putString("search_history", value.distinct().take(10).joinToString("\u0001"))
            .apply()

    val pendingBookmarkDeletes: Set<String>
        get() = prefs.getStringSet("pending_bookmark_deletes", emptySet()) ?: emptySet()

    fun addPendingBookmarkDelete(id: Long) {
        prefs.edit().putStringSet("pending_bookmark_deletes", pendingBookmarkDeletes + id.toString()).apply()
    }

    fun removePendingBookmarkDelete(id: Long) {
        prefs.edit().putStringSet("pending_bookmark_deletes", pendingBookmarkDeletes - id.toString()).apply()
    }

    val loggedIn: Boolean
        get() = refreshToken.isNotEmpty() || accessToken.isNotEmpty()
}
