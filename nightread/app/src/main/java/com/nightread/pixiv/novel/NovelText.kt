package com.nightread.pixiv.novel

import com.nightread.pixiv.net.NovelJson
import org.json.JSONObject

sealed class ContentBlock {
    data class Heading(val text: String) : ContentBlock()
    data class Text(val runs: List<TextRun>) : ContentBlock()
    data class Image(val id: String, val url: String?, val largeUrl: String?) : ContentBlock()
    data object Spacer : ContentBlock()
}

sealed class TextRun {
    data class Plain(val text: String) : TextRun()
    data class Ruby(val base: String, val ruby: String) : TextRun()
}

data class NovelText(val novelId: Long, val text: String, val images: Map<String, Map<String, String>>, val fetchedAt: Long) {

    fun imageUrl(id: String, preferLarge: Boolean = false): String? {
        val entry = images[id] ?: return null
        val order = if (preferLarge) listOf("original", "large", "medium", "thumb") else listOf("large", "medium", "original", "thumb")
        for (key in order) {
            entry[key]?.let { if (it.isNotBlank()) return it }
        }
        return entry.values.firstOrNull()
    }

    fun toJson(): String {
        val imagesJson = JSONObject()
        images.forEach { (id, urls) ->
            val entry = JSONObject()
            urls.forEach { (key, value) -> entry.put(key, value) }
            imagesJson.put(id, entry)
        }
        return JSONObject()
            .put("novel_id", novelId)
            .put("text", text)
            .put("images", imagesJson)
            .put("fetched_at", fetchedAt)
            .toString()
    }

    companion object {
        fun fromJson(json: JSONObject): NovelText {
            val images = mutableMapOf<String, Map<String, String>>()
            val imagesJson = json.optJSONObject("images")
            if (imagesJson != null) {
                val keys = imagesJson.keys()
                while (keys.hasNext()) {
                    val id = keys.next()
                    val entry = imagesJson.optJSONObject(id) ?: continue
                    val urls = mutableMapOf<String, String>()
                    val urlKeys = entry.keys()
                    while (urlKeys.hasNext()) {
                        val key = urlKeys.next()
                        urls[key] = entry.optString(key)
                    }
                    if (urls.isNotEmpty()) images[id] = urls
                }
            }
            return NovelText(
                novelId = json.optLong("novel_id"),
                text = json.optString("text"),
                images = images,
                fetchedAt = json.optLong("fetched_at"),
            )
        }

        fun empty(novelId: Long) = NovelText(novelId, "", emptyMap(), 0L)
    }
}

object NovelTextParser {

    private const val MARKER = "novel:"

    fun extractNovelJson(html: String): JSONObject? {
        var marker = html.indexOf(MARKER)
        while (marker >= 0) {
            val brace = html.indexOf('{', marker)
            if (brace < 0) return null
            val payload = balanced(html, brace)
            if (payload != null) {
                val json = runCatching { JSONObject(payload) }.getOrNull()
                if (json != null && json.has("text")) return json
            }
            marker = html.indexOf(MARKER, marker + 1)
        }
        return null
    }

    fun extractImages(html: String): Map<String, Map<String, String>> {
        val keys = listOf("textEmbeddedImages", "text_embedded_images", "embeddedImages", "embedded_images")
        for (key in keys) {
            var index = html.indexOf(key)
            while (index >= 0) {
                val start = html.indexOf('{', index)
                if (start < 0) break
                val payload = balanced(html, start)
                if (payload != null) {
                    val images = runCatching {
                        NovelJson.images(JSONObject().put(key, JSONObject(payload)))
                    }.getOrNull()
                    if (!images.isNullOrEmpty()) return images
                }
                index = html.indexOf(key, index + 1)
            }
        }
        return emptyMap()
    }

    private fun balanced(text: String, start: Int): String? {
        if (start >= text.length) return null
        val opener = text[start]
        if (opener != '{' && opener != '[') return null
        val closer = if (opener == '{') '}' else ']'
        var depth = 0
        var inString = false
        var escaped = false
        var index = start
        while (index < text.length) {
            val ch = text[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    opener -> depth++
                    closer -> {
                        depth--
                        if (depth == 0) return text.substring(start, index + 1)
                    }
                }
            }
            index++
        }
        return null
    }

    fun parse(text: NovelText): List<ContentBlock> {
        if (text.text.isEmpty()) return emptyList()
        val blocks = mutableListOf<ContentBlock>()
        val pages = text.text.split("[newpage]")
        pages.forEachIndexed { pageIndex, page ->
            if (pageIndex > 0) blocks.add(ContentBlock.Spacer)
            page.split("\n").forEach { rawLine ->
                appendLine(blocks, rawLine, text)
            }
        }
        return blocks
    }

    private fun appendLine(blocks: MutableList<ContentBlock>, rawLine: String, text: NovelText) {
        var line = rawLine.trimEnd()
        if (line.isBlank()) {
            if (blocks.isNotEmpty() && blocks.last() !is ContentBlock.Spacer) blocks.add(ContentBlock.Spacer)
            return
        }
        val chapter = Regex("^\\[chapter:(.*)]$").find(line)
        if (chapter != null) {
            blocks.add(ContentBlock.Heading(chapter.groupValues[1].trim()))
            return
        }
        val parts = splitImages(line)
        var wrote = false
        parts.forEach { part ->
            when (part) {
                is Part.Image -> {
                    blocks.add(ContentBlock.Image(part.id, text.imageUrl(part.id), text.imageUrl(part.id, true)))
                    wrote = true
                }
                is Part.Text -> {
                    val runs = parseRuns(part.value)
                    if (runs.isNotEmpty()) {
                        blocks.add(ContentBlock.Text(runs))
                        wrote = true
                    }
                }
            }
        }
        if (!wrote) {
            val runs = parseRuns(line)
            if (runs.isNotEmpty()) blocks.add(ContentBlock.Text(runs))
        }
    }

    private sealed class Part {
        data class Text(val value: String) : Part()
        data class Image(val id: String) : Part()
    }

    private fun splitImages(line: String): List<Part> {
        val regex = Regex("\\[uploadedimage:([^]]+)]")
        val result = mutableListOf<Part>()
        var last = 0
        regex.findAll(line).forEach { match ->
            if (match.range.first > last) result.add(Part.Text(line.substring(last, match.range.first)))
            result.add(Part.Image(match.groupValues[1].trim()))
            last = match.range.last + 1
        }
        if (last < line.length) result.add(Part.Text(line.substring(last)))
        return result
    }

    private fun parseRuns(line: String): List<TextRun> {
        val regex = Regex("\\[\\[rb:(.+?)>(.+?)]]")
        val runs = mutableListOf<TextRun>()
        var last = 0
        regex.findAll(line).forEach { match ->
            if (match.range.first > last) {
                val plain = line.substring(last, match.range.first)
                if (plain.isNotEmpty()) runs.add(TextRun.Plain(plain))
            }
            runs.add(TextRun.Ruby(match.groupValues[1], match.groupValues[2]))
            last = match.range.last + 1
        }
        if (last < line.length) {
            val tail = line.substring(last)
            if (tail.isNotEmpty()) runs.add(TextRun.Plain(tail))
        }
        return runs
    }
}
