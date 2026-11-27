package com.asmr.player.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.asmr.player.AsmrApp
import com.asmr.player.R
import com.asmr.player.data.local.DownloadEntity
import com.asmr.player.data.local.DownloadState
import com.asmr.player.data.local.WorkCache
import com.asmr.player.data.remote.ApiUrls
import com.asmr.player.data.remote.BaseUrl
import com.asmr.player.data.remote.EchTunnel
import com.asmr.player.data.remote.Upstream
import com.asmr.player.domain.SourceId
import com.asmr.player.player.QueueSubtitlePrefetcher
import com.asmr.player.util.AppLog
import com.asmr.player.util.NetworkPolicy
import com.asmr.player.util.formatSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var worker: Job? = null
    private val client: OkHttpClient = Upstream.media

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        if (worker?.isActive != true) {
            worker = scope.launch { runQueue() }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun startAsForeground() {
        val notification = buildNotification("准备下载", "等待队列", 0, true)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    private val claimed = mutableSetOf<String>()

    private suspend fun nextPending(): DownloadEntity? {
        val pending = AsmrApp.instance.library.pendingDownloads()
        return synchronized(claimed) {
            pending.firstOrNull { it.trackHash !in claimed }?.also { claimed.add(it.trackHash) }
        }
    }

    private suspend fun runQueue() {
        try {
            val library = AsmrApp.instance.library
            val concurrency = AsmrApp.instance.settings.settings.first().downloadConcurrency.coerceIn(1, 3)
            coroutineScope {
                repeat(concurrency) {
                    launch(Dispatchers.IO) {
                        var idleRounds = 0
                        while (true) {
                            val next = nextPending()
                            if (next == null) {
                                if (++idleRounds >= 4) break
                                delay(700)
                                continue
                            }
                            idleRounds = 0
                            try {
                                when {
                                    DownloadRuntime.isCancelled(next.trackHash) -> {
                                        DownloadRuntime.clearState(next.trackHash)
                                        library.updateDownloadProgress(next.trackHash, DownloadState.CANCELLED, 0L)
                                    }
                                    DownloadRuntime.isPaused(next.trackHash) ->
                                        library.updateDownloadProgress(next.trackHash, DownloadState.PAUSED, 0L)
                                    else -> downloadOne(next)
                                }
                            } finally {
                                synchronized(claimed) { claimed.remove(next.trackHash) }
                                DownloadRuntime.clearState(next.trackHash)
                            }
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            AppLog.e("DL", "下载队列异常终止", error)
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                ServiceCompat.stopForeground(this@DownloadService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private suspend fun downloadOne(entity: DownloadEntity) {
        val library = AsmrApp.instance.library
        val settings = AsmrApp.instance.settings
        if (settings.settings.first().wifiOnlyDownload && !NetworkPolicy.isWifiOrEthernet(this)) {
            AppLog.w("DL", "跳过 ${entity.trackTitle}：仅 WiFi 下载已开启但当前不是 WiFi")
            library.markDownloadFailed(entity.trackHash, "仅 WiFi 下载已开启，请连接 WiFi 或有线网络后重试")
            return
        }
        library.updateDownloadProgress(entity.trackHash, DownloadState.RUNNING, 0L)
        library.setDownloadError(entity.trackHash, "")
        notifyProgress(entity, 0L, entity.totalBytes)
        val baseUrl = settings.baseUrl.first()
        val urls = linkedSetOf<String>()
        urls += EchTunnel.wrap(entity.sourceUrl)
        if (!SourceId.isMoon(entity.workId) && BaseUrl.isUsable(baseUrl)) {
            urls += ApiUrls.stream(baseUrl, entity.sourceUrl)
        }
        urls += entity.sourceUrl
        AppLog.i("DL", "开始下载 ${entity.trackTitle} / ${entity.workTitle} 候选地址=${urls.size} 大小=${entity.totalBytes}")
        val tree = settings.settings.first().downloadTree
        var lastError = "未知错误"
        urls.forEach { url ->
            var attempt = 0
            while (attempt < MAX_ATTEMPTS) {
                try {
                    if (tree.isNotBlank()) downloadToDocument(entity, url, tree)
                    else downloadToPublic(entity, url)
                    AppLog.i("DL", "完成 ${entity.trackTitle}")
                    QueueSubtitlePrefetcher.prefetchDownloads(listOf(entity.copy(state = DownloadState.DONE)))
                    return
                } catch (cancelled: DownloadCancelled) {
                    library.updateDownloadProgress(entity.trackHash, DownloadState.CANCELLED, 0L)
                    return
                } catch (paused: DownloadPaused) {
                    library.updateDownloadProgress(
                        entity.trackHash,
                        DownloadState.PAUSED,
                        partialSize(entity, tree),
                    )
                    return
                } catch (treeError: TreePermissionException) {
                    requestDownloadTreePermission()
                    library.updateDownloadProgress(entity.trackHash, DownloadState.FAILED, 0L)
                    library.setDownloadError(entity.trackHash, "所选目录权限失效，请在弹窗中重新选择下载目录")
                    AppLog.e("DL", "SAF 目录权限失效，已请求重新授权", treeError)
                    return
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    lastError = error.message ?: error.javaClass.simpleName
                    attempt++
                    AppLog.w(
                        "DL",
                        "第 ${attempt}/${MAX_ATTEMPTS} 次失败 ${entity.trackTitle} @ $url：$lastError",
                        error,
                    )
                    if (attempt < MAX_ATTEMPTS) delay(RETRY_BASE_DELAY_MS * attempt)
                }
            }
        }
        library.updateDownloadProgress(entity.trackHash, DownloadState.FAILED, 0L)
        library.setDownloadError(entity.trackHash, lastError)
        AppLog.e("DL", "最终失败 ${entity.trackTitle}：$lastError")
    }

    private fun partialSize(entity: DownloadEntity, tree: String): Long =
        File(cacheDir, tempName(entity.trackHash)).length()

    private fun tempName(trackHash: String): String =
        "dl_${trackHash.replace('/', '_')}.part"

    private suspend fun fetchTo(entity: DownloadEntity, url: String, temp: File) {
        val library = AsmrApp.instance.library
        val start = if (temp.exists()) temp.length() else 0L
        val hentai = url.contains("asmrhentai.net")
        val moon = url.contains("asmrmoon.com")
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "*/*")
        if (start > 0 || hentai) builder.header("Range", "bytes=$start-")
        if (hentai) builder.header("Referer", "https://asmrhentai.net/")
        if (moon) builder.header("Referer", "https://asmrmoon.com/")
        client.newCall(builder.build()).execute().use { response ->
            // 416 = Range 越过文件末尾。只可能是临时文件其实已完整（上次写文档失败留下了它），
            // 若继续保留下次仍会 416，所以清掉临时文件，让下一次尝试从 0 开始。
            if (response.code == 416 && start > 0) {
                if (entity.totalBytes > 0 && start >= entity.totalBytes) return
                temp.delete()
                throw IOException("HTTP 416：临时文件已失效，已清理，重新下载")
            }
            val resumed = response.code == 206 && start > 0
            if (resumed) {
                val rangeStart = response.header("Content-Range")
                    ?.substringAfter("bytes ", "")
                    ?.substringBefore("-")
                    ?.trim()
                    ?.toLongOrNull()
                if (rangeStart != null && rangeStart != start) {
                    temp.delete()
                    throw IOException("Range 起点不一致：$rangeStart != $start")
                }
            }
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("响应为空")
            val length = body.contentLength()
            val total = if (resumed) start + length.coerceAtLeast(0) else length
            var downloaded = if (resumed) start else 0L
            var lastUpdate = 0L
            FileOutputStream(temp, resumed).use { output ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        if (DownloadRuntime.isCancelled(entity.trackHash)) throw DownloadCancelled()
                        if (DownloadRuntime.isPaused(entity.trackHash)) throw DownloadPaused()
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastUpdate >= 500L) {
                            lastUpdate = now
                            library.updateDownloadProgress(entity.trackHash, DownloadState.RUNNING, downloaded)
                            notifyProgress(entity, downloaded, if (total > 0) total else entity.totalBytes)
                        }
                    }
                }
            }
            val expected = when {
                total > 0 -> total
                entity.totalBytes > 0 -> entity.totalBytes
                else -> -1L
            }
            if (expected > 0 && downloaded != expected) {
                throw IOException("响应体不完整 $downloaded/$expected")
            }
        }
    }

    private suspend fun downloadToDocument(entity: DownloadEntity, url: String, tree: String) {
        val library = AsmrApp.instance.library
        val temp = File(cacheDir, tempName(entity.trackHash))
        fetchTo(entity, url, temp)
        val fileName = DownloadFiles.fileName(entity.trackHash, entity.trackTitle, audioExtension(temp))
        val document = DownloadStorage.createDocument(this, tree, entity.workId, fileName)
            ?: throw TreePermissionException()
        val written = try {
            writeDocument(entity, document, temp)
        } catch (error: Throwable) {
            DownloadStorage.delete(this, document.toString())
            throw error
        }
        val location = DownloadStorage.locationOf(document)
        val displayName = DownloadStorage.displayName(this, location) ?: fileName
        library.finishDownload(entity.trackHash, location, displayName, written)
        saveArtifacts(entity)
        OfflineCacheSync.refresh(this, library, entity.workId)
    }

    private suspend fun downloadToPublic(entity: DownloadEntity, url: String) {
        val library = AsmrApp.instance.library
        val temp = File(cacheDir, tempName(entity.trackHash))
        fetchTo(entity, url, temp)
        val fileName = DownloadFiles.fileName(entity.trackHash, entity.trackTitle, audioExtension(temp))
        if (DownloadStorage.hasNoMedia(entity.workId)) {
            AppLog.i("DL", "检测到 .nomedia：文件仍走 MediaStore，隐藏目录不影响本应用读取 content URI")
        }
        val document = DownloadStorage.createPublicDocument(this, entity.workId, fileName)
            ?: throw IOException("无法写入系统下载目录")
        val written = try {
            writeDocument(entity, document, temp)
        } catch (error: Throwable) {
            // 写入失败时删掉处于 pending 状态的空文档，避免在系统下载目录留下垃圾。
            DownloadStorage.delete(this, document.toString())
            throw error
        }
        DownloadStorage.publish(this, document)
        val published = DownloadStorage.publicSize(this, document)
        if (published > 0L && published != written) {
            DownloadStorage.delete(this, document.toString())
            throw IOException("落盘校验失败：预期 $written 字节，实际 $published 字节")
        }
        val location = DownloadStorage.locationOf(document)
        val displayName = DownloadStorage.displayName(this, location) ?: fileName
        library.finishDownload(entity.trackHash, location, displayName, written)
        saveArtifacts(entity)
        OfflineCacheSync.refresh(this, library, entity.workId)
    }

    private suspend fun saveArtifacts(entity: DownloadEntity) {
        try {
            saveScript(entity)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            AppLog.e("DL", "字幕落盘失败 ${entity.trackTitle}", error)
        }
        try {
            saveMetadata(entity)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            AppLog.e("DL", "缓存元数据写入失败 ${entity.trackTitle}", error)
        }
    }

    /** 把临时文件写入目标文档，返回最终字节数（Provider 无法报告长度时回退到临时文件大小）。 */

    private fun audioExtension(temp: File): String =
        AudioSniffer.extension(DownloadFiles.readHeader(temp)) ?: "wav"

    private fun writeDocument(entity: DownloadEntity, document: android.net.Uri, temp: File): Long {
        val sourceSize = temp.length()
        if (sourceSize <= 0L) throw IOException("下载结果为空文件")
        contentResolver.openOutputStream(document)?.use { output ->
            temp.inputStream().use { input -> input.copyTo(output) }
        } ?: throw IOException("无法写入目标文件")
        // 部分 SAF Provider 对 openAssetFileDescriptor().length 返回 -1（长度未知），
        // 此时不能当作"写入 0 字节"处理，只有确实为 0 才失败。
        val written = downloadedPathSize(document)
        if (written == 0L) throw IOException("写入结果为 0 字节")
        if (written > 0L && written != sourceSize) {
            throw IOException("落盘校验失败：预期 $sourceSize 字节，实际 $written 字节")
        }
        temp.delete()
        return if (written > 0L) written else sourceSize
    }

    private suspend fun saveScript(entity: DownloadEntity) {
        val tree = AsmrApp.instance.settings.settings.first().downloadTree
        ScriptFetcher.save(this, entity, tree)
    }

    private suspend fun saveMetadata(entity: DownloadEntity) {
        val settings = AsmrApp.instance.settings
        val tree = settings.settings.first().downloadTree
        val detail = AsmrApp.instance.asmr.detail(entity.workId).getOrNull()
        val work = detail?.work
        WorkCache.saveLibraryMeta(
            context = this,
            workId = entity.workId,
            title = work?.title ?: entity.workTitle,
            circle = work?.circleName.orEmpty(),
            tags = work?.tags.orEmpty(),
            authors = detail?.authorNames.orEmpty(),
            language = work?.languageLabel.orEmpty(),
            coverPath = work?.coverPath ?: entity.coverPath,
            nsfw = work?.nsfw ?: entity.nsfw,
        )
        cacheCover(entity)
        val payload = OfflineManifest.read(this, entity.workId)?.toJson() ?: return
        val uri = if (tree.isBlank()) {
            DownloadStorage.createPublicDocument(this, entity.workId, "manifest.json")
        } else {
            DownloadStorage.createDocument(this, tree, entity.workId, "manifest.json")
        } ?: return
        runCatching {
            contentResolver.openOutputStream(uri)?.use { it.write(payload.toString(2).toByteArray()) }
            if (tree.isBlank()) DownloadStorage.publish(this, uri)
        }.onFailure { AppLog.e("DL", "元数据写入失败", it) }
    }

    private suspend fun cacheCover(entity: DownloadEntity) {
        if (WorkCache.coverFile(this, entity.workId).exists()) return
        val path = entity.coverPath.ifBlank { ApiUrls.coverPath(entity.workId) }
        withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder().url(EchTunnel.wrap(path)).build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    val bytes = response.body?.bytes() ?: throw IOException("封面内容为空")
                    WorkCache.saveCover(this@DownloadService, entity.workId, bytes)
                    AppLog.i("COVER", "已缓存作品封面 work=${entity.workId} bytes=${bytes.size}")
                }
            }.onFailure { AppLog.w("COVER", "封面缓存失败 work=${entity.workId}：${it.message}") }
        }
    }

    private fun downloadedPathSize(uri: android.net.Uri): Long = runCatching {
        contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
    }.getOrDefault(0L)

    private val speedMarks = java.util.concurrent.ConcurrentHashMap<String, Triple<Long, Long, Double>>()

    private fun speedSuffix(hash: String, downloaded: Long, total: Long): String {
        val now = SystemClock.elapsedRealtime()
        val prev = speedMarks[hash]
        val instant = if (prev == null || now <= prev.second) 0.0
        else (downloaded - prev.first).toDouble() / ((now - prev.second) / 1000.0)
        val smooth = if (prev == null) instant else prev.third * 0.7 + instant * 0.3
        speedMarks[hash] = Triple(downloaded, now, smooth)
        if (smooth <= 0.0) return ""
        val remaining = if (total > downloaded) (total - downloaded) / smooth else 0.0
        val eta = when {
            remaining <= 0.0 -> ""
            remaining >= 60 -> " · 剩余 ${(remaining / 60).toInt()}m"
            else -> " · 剩余 ${remaining.toInt()}s"
        }
        return " · ${"%.1f".format(smooth / 1024.0 / 1024.0)} MB/s" + eta
    }

    private fun notifyProgress(entity: DownloadEntity, downloaded: Long, total: Long) {
        val percent = if (total > 0) {
            ((downloaded * 100L) / total).coerceIn(0L, 100L).toInt()
        } else {
            0
        }
        val base = if (total > 0) {
            "${formatSize(downloaded)} / ${formatSize(total)}"
        } else {
            formatSize(downloaded)
        }
        val text = base + speedSuffix(entity.trackHash, downloaded, total)
        val notification = buildNotification(
            entity.trackTitle,
            text,
            percent,
            total <= 0L,
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(
        title: String,
        text: String,
        progress: Int,
        indeterminate: Boolean,
    ): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_stat_music)
        .setContentTitle(title)
        .setContentText(text)
        .setProgress(100, progress, indeterminate)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .build()

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_download),
            NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun requestDownloadTreePermission() {
        runCatching {
            startActivity(
                Intent(this, com.asmr.player.MainActivity::class.java).apply {
                    action = com.asmr.player.MainActivity.ACTION_PICK_DOWNLOAD_TREE
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
            )
        }
    }

    private class DownloadCancelled : Exception()

    private class DownloadPaused : Exception()

    private class TreePermissionException : Exception()

    companion object {
        private const val CHANNEL_ID = "asmr_download"
        private const val NOTIFICATION_ID = 2001
        private const val MAX_ATTEMPTS = 3
        private const val RETRY_BASE_DELAY_MS = 1_000L
    }
}
