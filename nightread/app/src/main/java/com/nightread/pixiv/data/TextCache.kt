package com.nightread.pixiv.data

import android.content.Context
import com.nightread.pixiv.core.Logx
import com.nightread.pixiv.novel.NovelText
import org.json.JSONObject
import java.io.File

data class CachedRead(val text: NovelText, val repaired: Boolean)

class TextCache(context: Context) {

    private val root = File(context.filesDir, "novels").apply { mkdirs() }
    private val marks = object : LinkedHashMap<Long, Pair<Long, Boolean>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Pair<Long, Boolean>>) = size > 64
    }
    private val markLock = Any()

    private fun fileFor(novelId: Long) = File(root, "$novelId.json")

    fun read(novelId: Long): NovelText? = load(novelId)?.text

    fun load(novelId: Long): CachedRead? {
        val file = fileFor(novelId)
        if (!file.isFile || file.length() <= 0L) return null
        val raw = runCatching { file.readText() }.getOrNull() ?: return null
        val parsed = runCatching { NovelText.fromJson(JSONObject(raw)) }.getOrNull()
        if (parsed != null && parsed.text.isNotEmpty()) {
            note(novelId, file, true)
            val stamp = parsed.fetchedAt.takeIf { it > 0L } ?: file.lastModified()
            return CachedRead(parsed.copy(novelId = novelId, fetchedAt = stamp), false)
        }
        val salvaged = salvage(raw)
        if (salvaged.isEmpty()) {
            note(novelId, file, false)
            Logx.w("Cache", "缓存不可用 novel=$novelId 长度=${raw.length} 解析=${parsed != null} 原因=${if (parsed == null) "JSON 损坏" else "正文为空"}")
            return null
        }
        val rebuilt = NovelText(novelId, salvaged, emptyMap(), file.lastModified())
        write(rebuilt)
        note(novelId, file, true)
        Logx.w("Cache", "缓存已修复 novel=$novelId 解析=${parsed != null} 正文=${salvaged.length} 字")
        return CachedRead(rebuilt, true)
    }

    fun write(text: NovelText) {
        if (text.text.isBlank()) return
        val target = fileFor(text.novelId)
        val temp = File(root, "${text.novelId}.tmp")
        runCatching {
            temp.writeText(text.toJson())
            val moved = runCatching {
                java.nio.file.Files.move(
                    temp.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
            }.isSuccess
            if (!moved) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            note(text.novelId, target, true)
        }.onFailure {
            Logx.w("Cache", "缓存写入失败 novel=${text.novelId}：${it.message}")
            runCatching { temp.delete() }
        }
    }

    fun exists(novelId: Long): Boolean = fileFor(novelId).isFile

    fun readable(novelId: Long): Boolean {
        val file = fileFor(novelId)
        if (!file.isFile || file.length() <= 0L) return false
        synchronized(markLock) {
            marks[novelId]?.let { (stamp, ok) ->
                if (stamp == file.lastModified()) return ok
            }
        }
        return load(novelId)?.text?.text?.isNotEmpty() == true
    }

    fun fetchedAt(novelId: Long): Long {
        val file = fileFor(novelId)
        if (!file.isFile) return 0L
        return runCatching {
            val json = JSONObject(file.readText())
            json.optLong("fetched_at").takeIf { it > 0L } ?: file.lastModified()
        }.getOrDefault(file.lastModified())
    }

    fun ids(): List<Long> = root.listFiles()?.mapNotNull { it.name.removeSuffix(".json").toLongOrNull() } ?: emptyList()

    fun remove(novelId: Long) {
        fileFor(novelId).delete()
        File(root, "$novelId.tmp").delete()
        synchronized(markLock) { marks.remove(novelId) }
    }

    fun clear() {
        root.listFiles()?.forEach { it.delete() }
        synchronized(markLock) { marks.clear() }
    }

    fun sizeBytes(): Long = root.listFiles()?.sumOf { it.length() } ?: 0L

    fun count(): Int = root.listFiles()?.count { it.isFile && it.name.endsWith(".json") } ?: 0

    private fun note(novelId: Long, file: File, ok: Boolean) {
        synchronized(markLock) { marks[novelId] = file.lastModified() to ok }
    }

    private fun salvage(raw: String): String {
        val marker = raw.indexOf("\"text\"")
        if (marker < 0) return ""
        val colon = raw.indexOf(':', marker)
        if (colon < 0) return ""
        val start = raw.indexOf('"', colon)
        if (start < 0) return ""
        val builder = StringBuilder()
        var escaped = false
        var index = start + 1
        while (index < raw.length) {
            val ch = raw[index]
            if (escaped) {
                builder.append('\\').append(ch)
                escaped = false
            } else if (ch == '\\') {
                escaped = true
            } else if (ch == '"') {
                break
            } else {
                builder.append(ch)
            }
            index++
        }
        if (builder.isEmpty()) return ""
        return runCatching {
            JSONObject("{\"text\":\"${builder}\"}").optString("text")
        }.getOrElse { unescapeJson(builder.toString()) }
    }

    /**
     * salvage 的兜底：原来直接 `builder.toString()` 返回**仍未解码**的 JSON 转义文本，
     * 而 load() 会把它 write() 回去 —— 读者看到满屏字面 `\n`、`\"`，且损坏被永久固化。
     */
    private fun unescapeJson(raw: String): String {
        val out = StringBuilder(raw.length)
        var index = 0
        while (index < raw.length) {
            val ch = raw[index]
            if (ch != '\\' || index == raw.length - 1) {
                out.append(ch)
                index++
                continue
            }
            when (val next = raw[index + 1]) {
                'n' -> { out.append('\n'); index += 2 }
                'r' -> { out.append('\r'); index += 2 }
                't' -> { out.append('\t'); index += 2 }
                'b' -> { out.append('\b'); index += 2 }
                'f' -> { out.append('\u000C'); index += 2 }
                '"', '\\', '/' -> { out.append(next); index += 2 }
                'u' -> {
                    val hex = raw.substring(index + 2, minOf(index + 6, raw.length))
                    val code = hex.toIntOrNull(16)
                    if (code != null) {
                        out.append(code.toChar())
                        index += 6
                    } else {
                        out.append(next)
                        index += 2
                    }
                }
                else -> { out.append(next); index += 2 }
            }
        }
        return out.toString()
    }
}
