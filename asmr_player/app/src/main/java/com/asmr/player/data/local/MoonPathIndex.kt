package com.asmr.player.data.local

import android.content.SharedPreferences

class MoonPathIndex(
    private val prefs: SharedPreferences? = null,
) {

    private val lock = Any()
    private val idToPath = HashMap<Long, String>()
    private val pathToId = HashMap<String, Long>()
    private var nextId = 1L

    init {
        prefs?.all?.forEach { (key, value) ->
            if (!key.startsWith(PREFIX) || value !is String) return@forEach
            val id = key.removePrefix(PREFIX).toLongOrNull() ?: return@forEach
            val path = value.takeIf { it.isNotBlank() } ?: return@forEach
            if (id <= 0L) return@forEach
            idToPath[id] = path
            pathToId[path] = id
            if (id >= nextId) nextId = id + 1
        }
    }

    fun idFor(path: String): Long = synchronized(lock) {
        val key = normalize(path)
        pathToId[key]?.let { return it }
        val id = nextId++
        idToPath[id] = key
        pathToId[key] = id
        prefs?.edit()?.putString(PREFIX + id, key)?.apply()
        id
    }

    fun pathFor(id: Long): String? = synchronized(lock) { idToPath[id] }

    companion object {
        private const val PREFIX = "moon_path_"

        fun normalize(path: String): String {
            val segments = path.split('/').filter { it.isNotBlank() }
            return if (segments.isEmpty()) "/" else segments.joinToString("/", prefix = "/")
        }

        fun nameOf(path: String): String =
            normalize(path).substringAfterLast('/').ifBlank { "ASMR Moon" }
    }
}
