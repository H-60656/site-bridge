package com.nightread.pixiv.data

import android.content.Context
import android.net.Uri
import com.nightread.pixiv.core.AppSettings
import com.nightread.pixiv.core.Logx
import com.nightread.pixiv.core.NetMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream

class BackupManager(
    private val context: Context,
    private val settings: AppSettings,
    private val shelf: NovelListStore,
    private val bookmarks: NovelListStore,
    private val history: HistoryStore,
) {

    fun exportTo(uri: Uri): Result<String> = runCatching {
        val payload = JSONObject().apply {
            put("schema", SCHEMA)
            put("app", "nightread-pixiv")
            put("exported_at", System.currentTimeMillis())
            put("shelf", listJson(shelf.all()))
            put("bookmarks", listJson(bookmarks.all()))
            put("history", historyJson(history.recent(200)))
            put("settings", settingsJson())
        }
        context.contentResolver.openOutputStream(uri)?.use { it.write(payload.toString(2).toByteArray()) }
            ?: error("无法写入备份文件")
        Logx.i("Backup", "已导出备份：书架 ${shelf.count()} 本，收藏 ${bookmarks.count()} 本，历史 ${history.count()} 条")
        "已导出：书架 ${shelf.count()} 本、收藏 ${bookmarks.count()} 本、历史 ${history.count()} 条"
    }

    fun importFrom(uri: Uri): Result<String> = runCatching {
        val text = context.contentResolver.openInputStream(uri)?.use { readLimited(it) }
            ?: error("无法读取备份文件")
        val root = JSONObject(text)
        if (root.optString("app") != "nightread-pixiv") error("不是本应用的备份文件")
        val schema = root.optInt("schema", 0)
        if (schema > SCHEMA) error("备份版本过新（$schema），当前仅支持 $SCHEMA")
        var restored = 0
        root.optJSONArray("shelf")?.let { restored += restoreList(it, shelf) }
        root.optJSONArray("bookmarks")?.let { restored += restoreList(it, bookmarks) }
        root.optJSONArray("history")?.let { restored += restoreHistory(it) }
        root.optJSONObject("settings")?.let { applySettings(it) }
        Logx.i("Backup", "备份导入完成，恢复 $restored 条记录（schema=$schema）")
        "已恢复 $restored 条记录"
    }

    private fun readLimited(input: InputStream): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            total += read
            if (total > MAX_BACKUP_BYTES) error("备份文件超过 10MB，已中止导入")
            output.write(buffer, 0, read)
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private fun listJson(entries: List<HistoryEntry>): JSONArray = JSONArray().apply {
        entries.forEach { entry ->
            put(
                JSONObject().apply {
                    put("novel_id", entry.novelId)
                    put("title", entry.title)
                    put("cover", entry.cover)
                    put("author", entry.author)
                    // 补上这三列：原来是漏的，导出再导入之后作者链接、系列分组、
                    // 章节序号全部被重置成 0，书架按系列排的顺序全乱。
                    put("author_id", entry.authorId)
                    put("series_id", entry.seriesId)
                    put("series_title", entry.seriesTitle)
                    put("chapter_index", entry.chapterIndex)
                    put("updated_at", entry.updatedAt)
                },
            )
        }
    }

    private fun historyJson(entries: List<HistoryEntry>): JSONArray = JSONArray().apply {
        entries.forEach { entry ->
            put(
                JSONObject().apply {
                    put("novel_id", entry.novelId)
                    put("title", entry.title)
                    put("cover", entry.cover)
                    put("author", entry.author)
                    put("series_id", entry.seriesId)
                    put("series_title", entry.seriesTitle)
                    put("chapter_index", entry.chapterIndex)
                    put("total_chapters", entry.totalChapters)
                    put("progress", entry.progress.toDouble())
                    put("updated_at", entry.updatedAt)
                },
            )
        }
    }

    private fun settingsJson(): JSONObject = JSONObject().apply {
        put("font_size", settings.fontSize.toDouble())
        put("line_height", settings.lineHeight.toDouble())
        put("serif_font", settings.serifFont)
        put("reader_theme", settings.readerTheme)
        put("theme_mode", settings.themeMode)
        put("image_quality", settings.imageQuality)
        put("net_mode", settings.netMode.name)
        put("proxy_url", settings.proxyUrl)
        put("bridge_port", settings.bridgePort)
        put("ech_enabled", settings.echEnabled)
        put("doh_enabled", settings.dohEnabled)
        put("long_press_enabled", settings.longPressEnabled)
        put("long_press_bookmark", settings.longPressBookmark)
        put("long_press_shelf", settings.longPressShelf)
        put("long_press_cache", settings.longPressCache)
        put("long_press_haptic", settings.longPressHaptic)
        put("search_history", JSONArray(settings.searchHistory))
        put("preferred_hosts", settings.preferredHosts)
    }

    private fun restoreList(items: JSONArray, store: NovelListStore): Int {
        var count = 0
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val id = item.optLong("novel_id", 0)
            if (id <= 0) continue
            store.restore(
                id,
                item.optString("title"),
                item.optString("cover"),
                item.optString("author"),
                item.optLong("updated_at", System.currentTimeMillis()),
                seriesId = item.optLong("series_id", 0),
                seriesTitle = item.optString("series_title"),
                authorId = item.optLong("author_id", 0),
                chapterIndex = item.optInt("chapter_index", 0),
            )
            count++
        }
        return count
    }

    private fun restoreHistory(items: JSONArray): Int {
        var count = 0
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val id = item.optLong("novel_id", 0)
            if (id <= 0) continue
            history.restore(
                id,
                item.optString("title"),
                item.optString("cover"),
                item.optString("author"),
                item.optLong("series_id", 0),
                item.optString("series_title"),
                item.optInt("chapter_index", 0),
                item.optInt("total_chapters", 0),
                item.optDouble("progress", 0.0).toFloat(),
                item.optLong("updated_at", System.currentTimeMillis()),
            )
            count++
        }
        return count
    }

    private fun applySettings(json: JSONObject) {
        if (json.has("font_size")) settings.fontSize = json.optDouble("font_size", settings.fontSize.toDouble()).toFloat()
        if (json.has("line_height")) settings.lineHeight = json.optDouble("line_height", settings.lineHeight.toDouble()).toFloat()
        if (json.has("serif_font")) settings.serifFont = json.optBoolean("serif_font", settings.serifFont)
        if (json.has("reader_theme")) settings.readerTheme = json.optInt("reader_theme", settings.readerTheme)
        if (json.has("theme_mode")) settings.themeMode = json.optInt("theme_mode", settings.themeMode)
        if (json.has("image_quality")) settings.imageQuality = json.optInt("image_quality", settings.imageQuality)
        if (json.has("net_mode")) {
            settings.netMode = runCatching { NetMode.valueOf(json.optString("net_mode")) }.getOrDefault(settings.netMode)
        }
        if (json.has("proxy_url")) settings.proxyUrl = json.optString("proxy_url", settings.proxyUrl)
        if (json.has("bridge_port")) settings.bridgePort = json.optInt("bridge_port", settings.bridgePort)
        if (json.has("ech_enabled")) settings.echEnabled = json.optBoolean("ech_enabled", settings.echEnabled)
        if (json.has("doh_enabled")) settings.dohEnabled = json.optBoolean("doh_enabled", settings.dohEnabled)
        if (json.has("long_press_enabled")) settings.longPressEnabled = json.optBoolean("long_press_enabled", settings.longPressEnabled)
        if (json.has("long_press_bookmark")) settings.longPressBookmark = json.optBoolean("long_press_bookmark", settings.longPressBookmark)
        if (json.has("long_press_shelf")) settings.longPressShelf = json.optBoolean("long_press_shelf", settings.longPressShelf)
        if (json.has("long_press_cache")) settings.longPressCache = json.optBoolean("long_press_cache", settings.longPressCache)
        if (json.has("long_press_haptic")) settings.longPressHaptic = json.optBoolean("long_press_haptic", settings.longPressHaptic)
        if (json.has("preferred_hosts")) settings.preferredHosts = json.optString("preferred_hosts", settings.preferredHosts)
        json.optJSONArray("search_history")?.let { array ->
            settings.searchHistory = (0 until array.length()).map { array.optString(it) }
        }
    }

    companion object {
        private const val SCHEMA = 1
        private const val MAX_BACKUP_BYTES = 10 * 1024 * 1024
    }
}
