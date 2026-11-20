package com.asmr.player.data.remote

import android.text.Html
import com.asmr.player.domain.SourceId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToLong

class AsmrHentaiSource(
    private val client: OkHttpClient = Upstream.api,
) {

    suspend fun works(page: Int): WorkPageDto {
        val body = JSONObject()
            .put("a", LANG)
            .put("b", (page - 1).coerceAtLeast(0))
            .put("c", 0)
            .put("d", JSONArray())
        val json = call("/Core/Discover", body)
        val items = json.optJSONArray("b").items()
        val recommended = json.optJSONArray("a").items()
        val pages = json.optInt("c", 1)
        return page(items.map { workFromItem(it) }, page, pages, recommended.map { workFromItem(it) })
    }

    suspend fun search(query: String, page: Int): WorkPageDto {
        val body = JSONObject()
            .put("a", LANG)
            .put("b", query)
            .put("c", "")
            .put("d", JSONArray())
            .put("e", (page - 1).coerceAtLeast(0))
        val json = call("/Core/Search", body)
        val items = json.optJSONArray("a").items()
        val pages = json.optInt("b", 1)
        return page(items.map { workFromItem(it) }, page, pages)
    }

    suspend fun recommendations(favoriteCodes: List<String>, limit: Int = 6): List<WorkDto> {
        val favorites = JSONArray().apply {
            favoriteCodes.asSequence().filter { it.isNotBlank() }.distinct().take(18).forEach { put(it) }
        }
        val discover = call(
            "/Core/Discover",
            JSONObject().put("a", LANG).put("b", 0).put("c", 0).put("d", favorites),
        )
        val curated = discover.optJSONArray("a").items()
            .map { workFromItem(it) }
            .distinctBy { it.id }
            .take(limit)
        if (curated.isNotEmpty()) return curated

        val codes = mutableListOf<String>()
        repeat(limit * 3) {
            if (codes.size >= limit) return@repeat
            val random = call("/Core/Random", JSONObject()).optString("a")
            if (random.isNotBlank() && random !in codes) codes += random
        }
        val items = mutableListOf<WorkDto>()
        for (code in codes) {
            val info = try {
                info(code)
            } catch (_: IOException) {
                null
            } ?: continue
            items += workFromInfo(info)
        }
        return items
    }

    suspend fun work(id: Long): WorkDto {
        val code = SourceId.hentaiCode(id) ?: throw IOException("作品编号无效")
        return workFromInfo(info(code))
    }

    suspend fun tracks(id: Long): List<TrackNodeDto> {
        val code = SourceId.hentaiCode(id) ?: throw IOException("作品编号无效")
        val json = info(code)
        return listOf(
            TrackNodeDto(
                type = "folder",
                title = "",
                children = groupNodes(
                    json.optJSONArray("h"),
                    code,
                    decode(json.optString("b")),
                    id,
                ),
            )
        )
    }

    suspend fun transcriptVtt(url: String): String {
        if (!url.startsWith(SCRIPT_PREFIX)) throw IOException("字幕地址无效")
        val parts = url.removePrefix(SCRIPT_PREFIX).split('/')
        if (parts.size != 3) throw IOException("字幕地址无效")
        val body = JSONObject()
            .put("a", parts[2])
            .put("b", parts[0])
            .put("c", parts[1])
        val json = call("/Core/Transcript", body)
        val cues = json.optJSONArray("b").items()
            .map { it.optDouble("a", 0.0) to decode(it.optString("b")) }
            .filter { it.second.isNotBlank() }
            .sortedBy { it.first }
        if (cues.isEmpty()) throw IOException("该音轨没有可用字幕")
        return vtt(cues)
    }

    private suspend fun info(code: String): JSONObject =
        call("/Core/Info", JSONObject().put("a", LANG).put("b", code))

    private suspend fun call(path: String, body: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(BASE_URL + path)
            .post(encode(body).toRequestBody(CONTENT_TYPE))
            .header("Accept", "*/*")
            .header("Accept-Language", "ja")
            .header("User-Agent", USER_AGENT)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val detail = response.body?.string().orEmpty().take(80)
                throw IOException("asmrhentai HTTP ${response.code}${detail.takeIf { it.isNotBlank() }?.let { "：$it" } ?: ""}")
            }
            val bytes = response.body?.bytes() ?: throw IOException("asmrhentai 返回空响应")
            decode(bytes)
        }
    }

    private fun encode(body: JSONObject): ByteArray {
        val source = body.toString().toByteArray(Charsets.UTF_8)
        return ByteArray(source.size) { (source[it].toInt().inv() and 0xFF).toByte() }.reversedArray()
    }

    private fun decode(bytes: ByteArray): JSONObject {
        val reversed = bytes.reversedArray()
        val plain = ByteArray(reversed.size) { (reversed[it].toInt().inv() and 0xFF).toByte() }
        return JSONObject(String(plain, Charsets.UTF_8))
    }

    private fun page(
        works: List<WorkDto>,
        page: Int,
        pages: Int,
        recommended: List<WorkDto> = emptyList(),
    ): WorkPageDto =
        WorkPageDto(
            works = works,
            recommended = recommended,
            pagination = PaginationDto(
                currentPage = page,
                pageSize = PAGE_SIZE,
                totalCount = pages.coerceAtLeast(1) * PAGE_SIZE,
            ),
        )

    private fun workFromInfo(json: JSONObject): WorkDto =
        workFromItem(json).copy(
            release = date(json.optLong("e")),
            duration = durationOf(json.optJSONArray("h")),
            tags = json.optJSONArray("f").strings().map { TagDto(name = decode(it)) },
            rateCount = 0,
        )

    private fun workFromItem(item: JSONObject): WorkDto {
        val code = item.optString("a")
        val circle = decode(item.optString("c"))
        val rating = item.optString("d")
        val cover = "$STORAGE_URL/$code/cover.avif"
        return WorkDto(
            id = SourceId.hentaiId(code),
            title = decode(item.optString("b")),
            name = circle,
            nsfw = rating != "Safe",
            circle = CircleDto(name = circle),
            hasSubtitle = true,
            languageEditions = listOf(LanguageEditionDto(lang = "ja", label = "日文")),
            translationInfo = TranslationInfoDto(lang = "ja"),
            mainCoverUrl = cover,
            thumbnailCoverUrl = cover,
        )
    }

    private fun groupNodes(
        groups: JSONArray?,
        code: String,
        workTitle: String,
        workId: Long,
    ): List<TrackNodeDto> = groups.items().map { group ->
        val tracks = group.optJSONArray("b").items().mapNotNull { track ->
            val hash = track.optString("a")
            if (hash.isBlank()) null else TrackNodeDto(
                type = "audio",
                title = decode(track.optString("b")),
                hash = hash,
                work = TrackWorkDto(id = workId, sourceId = SourceId.ASMR_HENTAI.id, sourceType = "asmrhentai"),
                workTitle = workTitle,
                mediaStreamUrl = "$STORAGE_URL/$code/$hash.opus",
                mediaDownloadUrl = "$STORAGE_URL/$code/$hash.opus",
                duration = track.optDouble("c", 0.0),
            )
        }
        TrackNodeDto(
            type = "folder",
            title = decode(group.optString("a")),
            children = tracks + groupNodes(group.optJSONArray("c"), code, workTitle, workId),
        )
    }

    private fun durationOf(groups: JSONArray?): Double {
        var total = 0.0
        groups.items().forEach { group ->
            group.optJSONArray("b").items().forEach { total += it.optDouble("c", 0.0) }
            total += durationOf(group.optJSONArray("c"))
        }
        return total
    }

    private fun vtt(cues: List<Pair<Double, String>>): String = buildString {
        append("WEBVTT\n\n")
        cues.forEachIndexed { index, (start, text) ->
            val end = cues.getOrNull(index + 1)?.first
                ?.takeIf { it > start }
                ?: (start + 4.0)
            append(vttTime(start)).append(" --> ").append(vttTime(end)).append('\n')
            append(text.replace("\r", " ").replace("\n", " ").replace("-->", "→")).append("\n\n")
        }
    }

    private fun vttTime(seconds: Double): String {
        val total = (seconds * 1000.0).roundToLong().coerceAtLeast(0L)
        val hours = total / 3_600_000
        val minutes = (total / 60_000) % 60
        val secs = (total / 1000) % 60
        val millis = total % 1000
        return String.format(Locale.US, "%02d:%02d:%02d.%03d", hours, minutes, secs, millis)
    }

    private fun date(seconds: Long): String? {
        if (seconds <= 0L) return null
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(seconds * 1000L))
    }

    private fun decode(value: String): String = runCatching {
        Html.fromHtml(value, Html.FROM_HTML_MODE_LEGACY).toString()
    }.getOrDefault(value)

    private fun JSONArray?.items(): List<JSONObject> {
        val array = this ?: return emptyList()
        return List(array.length()) { array.optJSONObject(it) }.filterNotNull()
    }

    private fun JSONArray?.strings(): List<String> {
        val array = this ?: return emptyList()
        return List(array.length()) { array.optString(it) }.filter { it.isNotBlank() }
    }

    companion object {
        const val SCRIPT_PREFIX = "asmrhentai://transcript/"
        const val STORAGE_URL = "https://newapi.asmrhentai.net/storage"
        private const val BASE_URL = "https://newapi.asmrhentai.net"
        private const val PAGE_SIZE = 24
        private const val LANG = "ja"
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
        private val CONTENT_TYPE = "f/s".toMediaType()

        fun scriptUrl(code: String, hash: String, lang: String): String =
            "$SCRIPT_PREFIX$code/$hash/$lang"
    }
}
