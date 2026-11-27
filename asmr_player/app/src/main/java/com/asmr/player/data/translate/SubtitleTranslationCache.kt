package com.asmr.player.data.translate

import android.content.Context
import com.asmr.player.domain.ScriptLanguage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Properties

object SubtitleTranslationCache {

    private const val LIMIT = 128
    private const val FILE_NAME = "subtitle_translation.properties"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val cache = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > LIMIT
    }

    private var cacheFile: File? = null
    private var persistJob: Job? = null
    private val persistLock = Any()

    @Volatile
    private var persistVersion = 0

    fun attach(context: Context) {
        attach(File(context.filesDir, FILE_NAME))
    }

    fun attach(file: File) {
        synchronized(this) {
            cache.clear()
            cacheFile = file
            load()
        }
    }

    fun key(text: String, sourceLang: String, config: TranslationConfig): String =
        "${digest(text)}|${text.length}|$sourceLang|${config.provider.id}|${config.baseUrl}|${config.model}|" +
            "${config.proxyUrl}|${digest(config.apiKey)}|${digest(config.appId)}"

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    @Synchronized
    fun get(key: String): String? = cache[key]

    @Synchronized
    fun remove(key: String) {
        cache.remove(key)
        persist()
    }

    @Synchronized
    fun put(key: String, text: String) {
        if (text.isBlank()) return
        cache[key] = text
        persist()
    }

    @Synchronized
    fun clear() {
        cache.clear()
        persistVersion++
        persistJob?.cancel()
        persistJob = null
        synchronized(persistLock) {
            cacheFile?.delete()
        }
    }

    fun sourceLang(language: ScriptLanguage): String? = when (language) {
        ScriptLanguage.JA -> "ja"
        ScriptLanguage.EN -> "en"
        else -> null
    }

    fun autoSourceLang(language: ScriptLanguage, enabled: Boolean): String? =
        if (enabled) sourceLang(language) else null

    private fun load() {
        val file = cacheFile ?: return
        if (!file.exists()) return
        runCatching {
            val properties = Properties()
            file.inputStream().use { properties.load(it) }
            properties.stringPropertyNames().forEach { key ->
                val text = properties.getProperty(key).orEmpty()
                if (text.isNotBlank()) cache[key] = text
            }
        }
    }

    private fun persist() {
        val file = cacheFile ?: return
        val snapshot = Properties().apply {
            cache.forEach { (key, value) -> setProperty(key, value) }
        }
        val bytes = ByteArrayOutputStream().use { output ->
            snapshot.store(output, null)
            output.toByteArray()
        }
        val version = ++persistVersion
        persistJob?.cancel()
        persistJob = scope.launch {
            synchronized(persistLock) {
                if (version != persistVersion) return@launch
                runCatching {
                    file.parentFile?.mkdirs()
                    file.writeBytes(bytes)
                }
            }
        }
    }
}
