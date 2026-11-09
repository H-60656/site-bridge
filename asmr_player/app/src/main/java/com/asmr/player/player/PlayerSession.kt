package com.asmr.player.player

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class SavedSession(
    val workId: Long,
    val coverPath: String,
    val nsfw: Boolean,
    val index: Int,
    val positionMs: Long,
    val hashes: List<String>,
    val updatedAt: Long,
)

object PlayerSession {

    private const val PREFS = "player_session"
    private const val KEY = "session"
    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    fun save(context: Context, session: SavedSession) {
        if (session.workId <= 0L || session.hashes.isEmpty()) return
        val json = JSONObject().apply {
            put("workId", session.workId)
            put("coverPath", session.coverPath)
            put("nsfw", session.nsfw)
            put("index", session.index)
            put("positionMs", session.positionMs)
            put("updatedAt", session.updatedAt)
            put("hashes", JSONArray().apply { session.hashes.forEach { put(it) } })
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
            val session = SavedSession(
                workId = json.optLong("workId"),
                coverPath = json.optString("coverPath"),
                nsfw = json.optBoolean("nsfw"),
                index = json.optInt("index"),
                positionMs = json.optLong("positionMs"),
                hashes = json.optJSONArray("hashes")?.let { array ->
                    List(array.length()) { array.optString(it) }
                }.orEmpty(),
                updatedAt = json.optLong("updatedAt"),
            )
            if (System.currentTimeMillis() - session.updatedAt > MAX_AGE_MS) null else session
        }.getOrNull()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }
}
