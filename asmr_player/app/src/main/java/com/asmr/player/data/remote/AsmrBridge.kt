package com.asmr.player.data.remote

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

class UpstreamHttpException(val code: Int) : IOException("HTTP $code")

class AsmrBridge(
    private val client: OkHttpClient = Upstream.api,
) {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
        encodeDefaults = true
    }

    suspend fun works(page: Int): WorkPageDto =
        get("/api/works?page=$page").let { json.decodeFromString(it) }

    suspend fun popular(page: Int): WorkPageDto =
        post("/api/recommender/popular", json.encodeToString(PopularRequest(page = page)))
            .let { json.decodeFromString(it) }

    suspend fun search(query: String, page: Int): WorkPageDto =
        get("/api/search/${Uri.encode(query)}?page=$page").let { json.decodeFromString(it) }

    suspend fun work(id: Long): WorkDto =
        get("/api/work/$id").let { json.decodeFromString(it) }

    suspend fun tracks(id: Long): List<TrackNodeDto> =
        get("/api/tracks/$id").let { json.decodeFromString(it) }

    suspend fun health(): HealthDto {
        val request = Request.Builder()
            .url(EchTunnel.wrap(Upstream.API_ORIGIN + "/api/works?page=1"))
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .build()
        return withContext(Dispatchers.IO) {
            client.newCall(request).execute().use { response ->
                HealthDto(ok = response.isSuccessful)
            }
        }
    }

    private suspend fun get(path: String): String = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(EchTunnel.wrap(Upstream.API_ORIGIN + path))
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://asmr.one/")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw UpstreamHttpException(response.code)
            response.body?.string() ?: throw IOException("上游返回空响应")
        }
    }

    private suspend fun post(path: String, body: String): String = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(EchTunnel.wrap(Upstream.API_ORIGIN + path))
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://asmr.one/")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw UpstreamHttpException(response.code)
            response.body?.string() ?: throw IOException("上游返回空响应")
        }
    }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
    }
}
