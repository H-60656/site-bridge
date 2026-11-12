package com.nightread.pixiv.net

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

class HttpCache(private val dir: File) {

    private data class Entry(val response: HttpResponse, val expiresAt: Long)

    data class Lookup(val response: HttpResponse, val fresh: Boolean)

    // accessOrder = true 让 get() 也重排内部链表，因此内存表的每次访问都必须在锁内：
    // 调用方来自 UI 协程、NanoHTTPD 工作线程与下载队列，属于多路并发。
    private val memory = object : LinkedHashMap<String, Entry>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > 48
    }

    private fun memoryGet(key: String): Entry? = synchronized(memory) { memory[key] }

    private fun memoryPut(key: String, entry: Entry) {
        synchronized(memory) { memory[key] = entry }
    }

    private fun memoryRemove(key: String) {
        synchronized(memory) { memory.remove(key) }
    }

    init {
        if (!dir.exists()) dir.mkdirs()
    }

    fun read(key: String): HttpResponse? {
        val now = System.currentTimeMillis()
        memoryGet(key)?.let { if (it.expiresAt > now) return it.response else memoryRemove(key) }
        val file = fileOf(key)
        if (!file.exists()) return null
        val payload = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return null
        if (payload.optLong("expiresAt", 0L) <= now) {
            file.delete()
            return null
        }
        val headers = mutableMapOf<String, String>()
        val headerJson = payload.optJSONObject("headers")
        headerJson?.keys()?.forEach { name -> headers[name] = headerJson.optString(name) }
        val response = HttpResponse(payload.optInt("code", 200), headers, payload.optString("body").toByteArray())
        memoryPut(key, Entry(response, payload.optLong("expiresAt")))
        return response
    }

    fun lookup(key: String, staleMs: Long): Lookup? {
        val now = System.currentTimeMillis()
        memoryGet(key)?.let { entry ->
            if (entry.expiresAt > now) return Lookup(entry.response, true)
            if (entry.expiresAt + staleMs > now) return Lookup(entry.response, false)
            memoryRemove(key)
        }
        val file = fileOf(key)
        if (!file.exists()) return null
        val payload = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return null
        val expiresAt = payload.optLong("expiresAt", 0L)
        if (expiresAt + staleMs <= now) {
            file.delete()
            return null
        }
        val headers = mutableMapOf<String, String>()
        payload.optJSONObject("headers")?.keys()?.forEach { name ->
            headers[name] = payload.optJSONObject("headers")!!.optString(name)
        }
        val response = HttpResponse(payload.optInt("code", 200), headers, payload.optString("body").toByteArray())
        memoryPut(key, Entry(response, expiresAt))
        return Lookup(response, expiresAt > now)
    }

    fun readStale(key: String): HttpResponse? {
        val file = fileOf(key)
        if (!file.exists()) return null
        val payload = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return null
        val headers = mutableMapOf<String, String>()
        payload.optJSONObject("headers")?.keys()?.forEach { name ->
            headers[name] = payload.optJSONObject("headers")!!.optString(name)
        }
        return HttpResponse(payload.optInt("code", 200), headers, payload.optString("body").toByteArray())
    }

    fun write(key: String, response: HttpResponse, ttlMs: Long) {
        val expiresAt = System.currentTimeMillis() + ttlMs
        memoryPut(key, Entry(response, expiresAt))
        val payload = JSONObject()
            .put("code", response.code)
            .put("headers", JSONObject().apply { response.headers.forEach { (k, v) -> put(k, v) } })
            .put("body", response.text)
            .put("expiresAt", expiresAt)
        runCatching { fileOf(key).writeText(payload.toString()) }
        trim()
    }

    fun sizeBytes(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    private fun trim() {
        val cap = 40L * 1024L * 1024L
        val files = dir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        files.forEach { file ->
            if (total > cap) {
                total -= file.length()
                file.delete()
            }
        }
    }

    fun clear() {
        synchronized(memory) { memory.clear() }
        runCatching { dir.listFiles()?.forEach { it.delete() } }
    }

    private fun fileOf(key: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        val name = digest.joinToString("") { String.format("%02x", it) }
        return File(dir, name)
    }
}
