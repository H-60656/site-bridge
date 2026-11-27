package com.asmr.player.data.remote

import com.asmr.player.data.local.MoonPathIndex
import com.asmr.player.domain.SourceId
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AsmrMoonSourceTest {

    @Test
    fun usesReachableHostWithLegacyFallback() {
        assertEquals("https://www.asmrmoon.com/", AsmrMoonSource.BASE_URL)
        assertEquals("https://asmrmoon.com/", AsmrMoonSource.VERIFY_URL)
    }

    @Test
    fun listsWorksFromAlistCategoryFolders() = runBlocking {
        val source = AsmrMoonSource(client(), MoonPathIndex())
        val page = source.works(1)
        assertEquals(2, page.works.size)
        assertTrue(SourceId.isMoon(page.works.first().id))
        assertEquals("婉儿别闹", page.works.first().title)
        assertEquals("中文音声", page.works.first().circle?.name)
        assertFalse(page.works.any { it.title == "使用说明" })
    }

    @Test
    fun buildsTracksAndSubtitleFromFolderFiles() = runBlocking {
        val source = AsmrMoonSource(client(), MoonPathIndex())
        val id = source.works(1).works.first().id
        val work = source.work(id)
        assertTrue(work.hasSubtitle)
        val nodes = source.tracks(id)
        val audio = nodes.flatMap { it.children }.first { it.type == "audio" }
        assertEquals(id, audio.work?.id)
        assertEquals(SourceId.ASMR_MOON.id, audio.work?.sourceId)
        assertTrue(audio.hash.startsWith("moon_"))
        assertTrue(audio.mediaStreamUrl.startsWith("https://mooncdn.asmrmoon.com/"))
        assertEquals("餐厅", audio.title)
        assertTrue(nodes.flatMap { it.children }.any { it.type == "text" && it.title == "餐厅.lrc" })
    }

    @Test
    fun searchesFilesAndDirectoriesInsideCategories() = runBlocking {
        val source = AsmrMoonSource(client(), MoonPathIndex())
        val page = source.search("婉儿", 1)
        assertEquals(1, page.works.size)
        assertTrue(SourceId.isMoon(page.works.first().id))
        assertEquals("婉儿别闹", page.works.first().title)
    }

    @Test
    fun fallsBackToCdnWhenGetFails() = runBlocking {
        val source = AsmrMoonSource(client(getFails = true), MoonPathIndex())
        val id = source.works(1).works.first().id
        val audio = source.tracks(id).flatMap { it.children }.first { it.type == "audio" }
        assertTrue(audio.mediaStreamUrl.startsWith("https://mooncdn.asmrmoon.com/"))
        assertTrue(audio.mediaStreamUrl.contains("sign=sign-%E9%A4%90%E5%8E%85.mp3"))
    }

    @Test
    fun reportsCloudflareChallenge() = runBlocking {
        val source = AsmrMoonSource(
            client(challenge = true),
            MoonPathIndex(),
        )
        val error = runCatching { source.works(1) }.exceptionOrNull()
        assertTrue(error is MoonVerificationException)
    }

    private fun client(challenge: Boolean = false, getFails: Boolean = false): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            if (challenge) {
                return@addInterceptor response(
                    chain.request(),
                    403,
                    "<html><title>正在验证 · 月盾 MOONSHIELD</title></html>",
                    "text/html",
                    mapOf("cf-mitigated" to "challenge"),
                )
            }
            val url = chain.request().url.encodedPath
            val body = requestBody(chain.request())
            val response = when (url) {
                "/api/fs/list" -> listResponse(pathOf(body))
                "/api/fs/search" -> searchResponse()
                "/api/fs/get" -> if (getFails) response(chain.request(), 500, "{}", "application/json") else getResponse(pathOf(body))
                else -> response(chain.request(), 404, "", "application/json")
            }
            response
        }
        .build()

    private fun listResponse(path: String): Response {
        val content = when (path) {
            "/" -> entries(
                dir("中文音声"),
                dir("日语音声"),
                dir("使用说明"),
            )
            "/中文音声" -> entries(dir("婉儿别闹"), file("README.md", 10))
            "/日语音声" -> entries(dir("女仆"))
            "/中文音声/婉儿别闹" -> entries(
                file("餐厅.mp3", 1024),
                file("餐厅.lrc", 32),
                file("cover.jpg", 2048),
            )
            else -> "[]"
        }
        val total = when (path) {
            "/" -> 3
            "/中文音声" -> 2
            "/日语音声" -> 1
            "/中文音声/婉儿别闹" -> 3
            else -> 0
        }
        return jsonResponse("""{"code":200,"message":"success","data":{"content":$content,"total":$total}}""")
    }

    private fun searchResponse(): Response = jsonResponse(
        """{"code":200,"message":"success","data":{"content":[{"parent":"/中文音声/婉儿别闹","name":"餐厅.mp3","is_dir":false,"size":1024},{"parent":"/中文音声","name":"婉儿别闹","is_dir":true,"size":0}],"total":2}}""",
    )

    private fun getResponse(path: String): Response {
        val url = "https://mooncdn.asmrmoon.com/" +
            path.trim('/').split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") } +
            "?sign=test"
        return jsonResponse("""{"code":200,"message":"success","data":{"raw_url":"$url"}}""")
    }

    private fun entries(vararg items: String): String = items.joinToString(",", "[", "]")

    private fun dir(name: String): String =
        """{"name":"$name","is_dir":true,"size":0,"modified":"2026-11-01T00:00:00Z","sign":"","type":1}"""

    private fun file(name: String, size: Long): String =
        """{"name":"$name","is_dir":false,"size":$size,"modified":"2026-11-01T00:00:00Z","sign":"sign-$name","type":5}"""

    private fun jsonResponse(body: String): Response = responseBody(body, "application/json")

    private fun responseBody(body: String, type: String, headers: Map<String, String> = emptyMap()): Response {
        val builder = Response.Builder()
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toResponseBody(type.toMediaType()))
        headers.forEach { (key, value) -> builder.header(key, value) }
        return builder.request(request()).build()
    }

    private fun response(
        request: okhttp3.Request,
        code: Int,
        body: String,
        type: String,
        headers: Map<String, String> = emptyMap(),
    ): Response {
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "Error")
            .body(body.toResponseBody(type.toMediaType()))
        headers.forEach { (key, value) -> builder.header(key, value) }
        return builder.build()
    }

    private fun request(): okhttp3.Request = okhttp3.Request.Builder()
        .url("https://asmrmoon.com/")
        .build()

    private fun pathOf(body: String): String =
        Regex("\"path\":\"([^\"]*)\"").find(body)?.groupValues?.get(1) ?: "/"

    private fun requestBody(request: okhttp3.Request): String {
        val body = request.body ?: return ""
        val buffer = Buffer()
        body.writeTo(buffer)
        return buffer.readUtf8()
    }
}
