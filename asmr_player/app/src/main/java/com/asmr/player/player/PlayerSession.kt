package com.asmr.player.player

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class SavedQueueItem(
    val workId: Long,
    val hash: String,
    val title: String,
    val artist: String,
    val coverPath: String,
    val nsfw: Boolean,
    val folders: String,
)

data class SavedSession(
    val items: List<SavedQueueItem>,
    val index: Int,
    val positionMs: Long,
    val updatedAt: Long,
)

object PlayerSession {

    private const val PREFS = "player_session"
    private const val KEY = "session"
    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    fun save(context: Context, session: SavedSession) {
        if (session.items.isEmpty()) return
        val json = JSONObject().apply {
            put("index", session.index)
            put("positionMs", session.positionMs)
            put("updatedAt", session.updatedAt)
            put("items", JSONArray().apply {
                session.items.forEach { item ->
                    put(JSONObject().apply {
                        put("workId", item.workId)
                        put("hash", item.hash)
                        put("title", item.title)
                        put("artist", item.artist)
                        put("coverPath", item.coverPath)
                        put("nsfw", item.nsfw)
                        put("folders", item.folders)
                    })
                }
            })
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, json.toString())
            .apply()
    }

    fun load(context: Context): SavedSession? {
        val text = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return null
        return runCatching {
            val json = JSONObject(text)
            val items = json.optJSONArray("items")?.let { array ->
                List(array.length()) { position ->
                    array.optJSONObject(position)?.let { item ->
                        SavedQueueItem(
                            workId = item.optLong("workId"),
                            hash = item.optString("hash"),
                            title = item.optString("title"),
                            artist = item.optString("artist"),
                            coverPath = item.optString("coverPath"),
                            nsfw = item.optBoolean("nsfw"),
                            folders = item.optString("folders"),
                        )
                    }
                }.filterNotNull()
            }.orEmpty()
            val restored = items.ifEmpty {
                val workId = json.optLong("workId")
                val coverPath = json.optString("coverPath")
                val nsfw = json.optBoolean("nsfw")
                json.optJSONArray("hashes")?.let { array ->
                    List(array.length()) { position ->
                        SavedQueueItem(
                            workId = workId,
                            hash = array.optString(position),
                            title = "",
                            artist = "",
                            coverPath = coverPath,
                            nsfw = nsfw,
                            folders = "",
                        )
                    }
                }.orEmpty()
            }
            if (restored.isEmpty()) return@runCatching null
            val session = SavedSession(
                items = restored,
                index = json.optInt("index"),
                positionMs = json.optLong("positionMs"),
                updatedAt = json.optLong("updatedAt"),
            )
            if (System.currentTimeMillis() - session.updatedAt > MAX_AGE_MS) null else session
        }.getOrNull()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }
}
