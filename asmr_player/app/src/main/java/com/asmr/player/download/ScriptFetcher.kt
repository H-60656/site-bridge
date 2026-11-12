package com.asmr.player.download

import android.content.Context
import com.asmr.player.AsmrApp
import com.asmr.player.data.local.DownloadEntity
import com.asmr.player.data.local.storedLocation
import com.asmr.player.data.remote.EchTunnel
import com.asmr.player.data.remote.Upstream
import com.asmr.player.data.script.ScriptTextDecoder
import com.asmr.player.domain.ScriptRef
import com.asmr.player.util.AppLog
import com.asmr.player.ui.screens.player.ScriptParser
import okhttp3.Request
import java.io.File

object ScriptFetcher {

    private const val MAX_CANDIDATES = 3

    suspend fun save(context: Context, entity: DownloadEntity, tree: String): Boolean {
        val candidates = (ScriptRef.decode(entity.scripts).ifEmpty {
            com.asmr.player.data.local.WorkCache.readScripts(context, entity.workId)
        }).sortedBy { it.language.rank }.take(MAX_CANDIDATES)
        if (candidates.isEmpty()) return false
        var bestScore = Int.MAX_VALUE
        var bestText = ""
        candidates.forEach { ref ->
            val text = fetch(ref.url) ?: return@forEach
            val language = ScriptParser.detect(text)
            val sameVersion = entity.folders.isNotBlank() && ref.folders.joinToString(" / ") == entity.folders
            val score = language.rank * 10 + if (sameVersion) 0 else 1
            if (score < bestScore) {
                bestScore = score
                bestText = text
            }
        }
        if (bestText.isBlank()) {
            AppLog.w("SCRIPT", "字幕抓取失败 hash=${entity.trackHash}")
            return false
        }
        val uri = existingTarget(context, entity, tree) ?: run {
            AppLog.w("SCRIPT", "字幕无法创建 ${entity.fileName}.vtt")
            return false
        }
        return runCatching {
            if (uri.startsWith("content:")) {
                context.contentResolver.openOutputStream(android.net.Uri.parse(uri))?.use {
                    it.write(bestText.toByteArray())
                }
                if (tree.isBlank()) DownloadStorage.publish(context, android.net.Uri.parse(uri))
            } else {
                File(uri.removePrefix("file://")).apply { parentFile?.mkdirs() }.writeText(bestText)
            }
            val library = AsmrApp.instance.library
            library.replaceScriptPath(entity.trackHash, uri)
            AppLog.i("SCRIPT", "字幕已补齐 hash=${entity.trackHash} 语言=${ScriptParser.detect(bestText).label}")
            true
        }.getOrElse {
            AppLog.e("SCRIPT", "字幕写入失败 hash=${entity.trackHash}", it)
            false
        }
    }

    private fun existingTarget(context: Context, entity: DownloadEntity, tree: String): String? {
        val stored = entity.scriptPath
        if (stored.startsWith("content:")) {
            runCatching { context.contentResolver.openOutputStream(android.net.Uri.parse(stored))?.close() }
                .onSuccess { return stored }
        }
        val audioName = DownloadStorage.displayName(context, entity.storedLocation())
            ?: entity.fileName
        val name = TrackNames.stripExtensions(audioName) + ".vtt"
        val document = if (tree.isBlank()) {
            DownloadStorage.createPublicDocument(context, entity.workId, name)
        } else {
            DownloadStorage.createDocument(context, tree, entity.workId, name)
        } ?: return null
        return DownloadStorage.locationOf(document)
    }

    private suspend fun fetch(url: String): String? = runCatching {
        val request = Request.Builder()
            .url(EchTunnel.wrap(url))
            .header("Accept", "text/plain,*/*")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36",
            )
            .build()
        Upstream.api.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val bytes = response.body?.bytes() ?: return null
            ScriptTextDecoder.decode(bytes, response.header("Content-Type"))
        }
    }.getOrNull()
}
