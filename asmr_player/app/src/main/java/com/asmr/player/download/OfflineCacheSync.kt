package com.asmr.player.download

import android.content.Context
import com.asmr.player.data.local.DownloadEntity
import com.asmr.player.data.local.DownloadState
import com.asmr.player.data.local.WorkCache
import com.asmr.player.data.local.storedLocation
import com.asmr.player.data.remote.ApiUrls
import com.asmr.player.data.remote.EchTunnel
import com.asmr.player.data.remote.NetworkDiagnostics
import com.asmr.player.data.remote.Upstream
import com.asmr.player.data.repo.AsmrRepository
import com.asmr.player.domain.SourceId
import com.asmr.player.data.repo.LibraryRepository
import com.asmr.player.domain.ScriptRef
import com.asmr.player.domain.WorkDetail
import com.asmr.player.util.AppLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import okhttp3.Request
import java.io.File

data class CacheStatus(
    val workId: Long,
    val expectedTracks: Int,
    val cachedTracks: Int,
    val audioMissing: Int,
    val scriptMissing: Int,
    val coverCached: Boolean,
    val metaCached: Boolean,
    val upstreamChanged: Boolean,
    val checkedAt: Long,
) {
    val complete: Boolean
        get() = audioMissing == 0 && scriptMissing == 0 && coverCached && metaCached
}

object OfflineCacheSync {

    private const val MAX_CONSECUTIVE_FAILURES = 2
    private const val SYNC_INTERVAL_MS = 400L
    private const val MAX_NETWORK_CHECKS = 5
    private const val MIN_SYNC_GAP_MS = 10L * 60 * 1000
    private const val SCRIPT_REPAIR_GAP_MS = 300L
    private val _status = MutableStateFlow<Map<Long, CacheStatus>>(emptyMap())
    val status: StateFlow<Map<Long, CacheStatus>> = _status.asStateFlow()

    suspend fun run(context: Context, asmr: AsmrRepository, library: LibraryRepository) {
        val downloads = library.downloads.first()
        val ids = (manifestIds(context) + downloads.map { it.workId }).distinct().sorted()
        if (ids.isEmpty()) {
            AppLog.i("CACHE", "没有缓存清单，跳过同步")
            return
        }
        val manifests = manifestIds(context)
            .mapNotNull { id -> OfflineManifest.read(context, id)?.let { id to it } }
            .toMap()
        val ordered = ids.sortedBy { manifests[it]?.syncedAt ?: 0L }
        val budget = networkBudget(context)
        AppLog.i("CACHE", "清单 ${ids.size} 个，本轮联网检查额度 $budget")
        var online = false
        if (budget > 0) {
            online = ids.map(SourceId::ofId).distinct().any { source ->
                asmr.health(source).isSuccess
            }
        }
        if (!online) NetworkDiagnostics.probe()
        var checks = 0
        var failures = 0
        for (id in ordered) {
            val current = OfflineManifest.read(context, id)
            val rows = downloads.filter { it.workId == id }
            var remote: WorkDetail? = null
            if (online && checks < budget) {
                checks++
                remote = asmr.detail(id, preferCache = false).getOrNull()
                if (remote == null) {
                    failures++
                    if (failures >= MAX_CONSECUTIVE_FAILURES) {
                        online = false
                        AppLog.w("CACHE", "连续 $failures 次取不到上游数据，本轮只做本地校验")
                    }
                } else {
                    failures = 0
                }
            }
            if (remote != null) {
                syncWork(context, current, remote, rows)
                delay(SYNC_INTERVAL_MS)
            } else if (current == null && rows.isNotEmpty()) {
                val built = build(workId = id, rows = rows, remote = null)
                if (built != null) {
                    OfflineManifest.write(context, built)
                    WorkCache.saveMeta(context, id, OfflineManifest.metaJson(built))
                    AppLog.i("CACHE", "离线建立清单 work=$id 轨道=${built.tracks.size}")
                }
            }
        }
        if (checks > 0) markNetworkCheck(context)
        verifyAll(context, library)
        repairScripts(context, library, online)
        AppLog.i(
            "CACHE",
            "同步完成，联网检查 $checks 个，${_status.value.count { it.value.complete }}/${ids.size} 个作品缓存完整",
        )
    }

    suspend fun verifyAll(context: Context, library: LibraryRepository) {
        val result = mutableMapOf<Long, CacheStatus>()
        for (id in manifestIds(context)) {
            val manifest = OfflineManifest.read(context, id) ?: continue
            val previous = _status.value[id]
            result[id] = verify(context, manifest, library)
                .copy(upstreamChanged = previous?.upstreamChanged ?: false)
        }
        _status.value = result
    }

    suspend fun verify(context: Context, manifest: WorkManifest, library: LibraryRepository): CacheStatus {
        val downloads = library.findDownloads(manifest.tracks.map { it.hash })
        val ready = manifest.tracks.mapNotNull { track ->
            val entity = downloads[track.hash] ?: return@mapNotNull null
            if (entity.state != DownloadState.DONE) return@mapNotNull null
            if (!DownloadStorage.isReadable(context, entity.storedLocation())) return@mapNotNull null
            entity
        }
        val expectsScript = manifest.tracks.any { it.scripts.isNotEmpty() } ||
            library.sharedScripts(manifest.workId).isNotEmpty()
        val scriptedTracks = manifest.tracks.filter { it.scripts.isNotEmpty() }
        val scriptMissing = if (scriptedTracks.isNotEmpty()) {
            scriptedTracks.count { track ->
                val entity = downloads[track.hash]
                entity?.scriptPath.isNullOrBlank() || !DownloadStorage.isReadable(context, entity.scriptPath)
            }
        } else if (expectsScript && ready.none { entity ->
                entity.scriptPath.isNotBlank() && DownloadStorage.isReadable(context, entity.scriptPath)
            }
        ) {
            1
        } else {
            0
        }
        return CacheStatus(
            workId = manifest.workId,
            expectedTracks = manifest.tracks.size,
            cachedTracks = ready.size,
            audioMissing = (manifest.tracks.size - ready.size).coerceAtLeast(0),
            scriptMissing = scriptMissing,
            coverCached = WorkCache.coverFile(context, manifest.workId).length() > 0L,
            metaCached = WorkCache.readMeta(context, manifest.workId) != null,
            upstreamChanged = false,
            checkedAt = System.currentTimeMillis(),
        )
    }

    suspend fun ensureAssets(context: Context, manifest: WorkManifest): Boolean {
        WorkCache.saveMeta(context, manifest.workId, OfflineManifest.metaJson(manifest))
        return ensureCover(context, manifest)
    }

    suspend fun refresh(context: Context, library: LibraryRepository, workId: Long) {
        val manifest = OfflineManifest.read(context, workId) ?: return
        val previous = _status.value[workId]
        _status.value = _status.value + (
            workId to verify(context, manifest, library).copy(
                upstreamChanged = previous?.upstreamChanged ?: false,
            )
            )
    }

    fun markUpstreamSynced(workId: Long) {
        val current = _status.value[workId] ?: return
        if (!current.upstreamChanged) return
        _status.value = _status.value + (workId to current.copy(upstreamChanged = false))
    }

    private suspend fun syncWork(
        context: Context,
        current: WorkManifest?,
        remote: WorkDetail,
        rows: List<DownloadEntity>,
    ) {
        val workId = remote.work.id
        val target = when {
            current != null && current.tracks.isNotEmpty() -> current.tracks
            rows.isNotEmpty() -> rows.map { row -> rowTrack(row, remote) }.distinctBy { it.hash }
            else -> remote.tracks.map { track ->
                ManifestTrack(
                    hash = track.hash,
                    title = track.title,
                    folders = track.folders,
                    size = track.size,
                    sourceUrl = track.streamUrl.ifBlank { track.downloadUrl },
                    scripts = track.scripts.map { it.url },
                )
            }
        }
        val audio = target.map { track ->
            OfflineManifest.audioOf(track, workId, remote.work.title, remote.work.nsfw)
        }
        val incoming = OfflineManifest.of(remote, audio)
        val changed = current != null && current.upstreamSignature.isNotBlank() &&
            current.upstreamSignature != incoming.upstreamSignature
        val remoteByHash = remote.tracks.associateBy { it.hash }
        val coversUpstream = current != null &&
            current.tracks.map { it.hash }.toSet().containsAll(remoteByHash.keys) &&
            current.tracks.all { track ->
                val remoteTrack = remoteByHash[track.hash] ?: return@all false
                val source = remoteTrack.streamUrl.ifBlank { remoteTrack.downloadUrl }
                track.sourceUrl == source &&
                    track.scripts.toSet() == remoteTrack.scripts.map { it.url }.toSet()
            }
        OfflineManifest.write(context, incoming)
        WorkCache.saveMeta(context, workId, OfflineManifest.metaJson(incoming))
        ensureCover(context, incoming)
        val previous = _status.value[workId]
        val base = previous ?: CacheStatus(
            workId = workId,
            expectedTracks = incoming.tracks.size,
            cachedTracks = 0,
            audioMissing = incoming.tracks.size,
            scriptMissing = 0,
            coverCached = WorkCache.coverFile(context, workId).length() > 0L,
            metaCached = true,
            upstreamChanged = false,
            checkedAt = System.currentTimeMillis(),
        )
        _status.value = _status.value + (
            workId to base.copy(
                expectedTracks = incoming.tracks.size,
                upstreamChanged = changed || (base.upstreamChanged && !coversUpstream),
                checkedAt = System.currentTimeMillis(),
            )
            )
        if (changed) {
            AppLog.i("CACHE", "上游清单变化 work=$workId 目标=${incoming.tracks.size} 上游=${incoming.upstreamTotal}")
        }
    }

    fun build(workId: Long, rows: List<DownloadEntity>, remote: WorkDetail?): WorkManifest? {
        if (rows.isEmpty()) return null
        val tracks = rows.map { row -> rowTrack(row, remote) }.distinctBy { it.hash }
        val first = rows.first()
        val title = remote?.work?.title ?: first.workTitle
        val coverPath = remote?.work?.coverPath ?: first.coverPath
        val nsfw = remote?.work?.nsfw ?: rows.any { it.nsfw }
        return WorkManifest(
            workId = workId,
            title = title,
            circle = remote?.work?.circleName.orEmpty(),
            tags = remote?.work?.tags.orEmpty(),
            authors = remote?.authorNames.orEmpty(),
            language = remote?.work?.languageLabel.orEmpty(),
            coverPath = coverPath,
            nsfw = nsfw,
            signature = OfflineManifest.signature(
                tracks.map { OfflineManifest.audioOf(it, workId, title, nsfw) },
            ),
            updatedAt = System.currentTimeMillis(),
            syncedAt = if (remote != null) System.currentTimeMillis() else 0L,
            tracks = tracks,
            upstreamSignature = remote?.let { OfflineManifest.signature(it.tracks) }.orEmpty(),
            upstreamTotal = remote?.tracks?.size ?: tracks.size,
        )
    }

    private fun rowTrack(row: DownloadEntity, remote: WorkDetail?): ManifestTrack {
        val remoteTrack = remote?.tracks?.firstOrNull { it.hash == row.trackHash }
        return ManifestTrack(
            hash = row.trackHash,
            title = remoteTrack?.title?.ifBlank { null } ?: row.trackTitle,
            folders = remoteTrack?.folders ?: row.folders.split(" / ").filter { it.isNotBlank() },
            size = remoteTrack?.size?.takeIf { it > 0L } ?: row.totalBytes,
            sourceUrl = remoteTrack?.streamUrl?.ifBlank { null } ?: row.sourceUrl,
            scripts = remoteTrack?.scripts?.map { it.url }
                ?: ScriptRef.decode(row.scripts).map { it.url },
        )
    }

    private suspend fun ensureCover(context: Context, manifest: WorkManifest): Boolean {
        val target = WorkCache.coverFile(context, manifest.workId)
        if (target.exists() && target.length() > 0L) return true
        val path = manifest.coverPath.ifBlank { ApiUrls.coverPath(manifest.workId) }
        return runCatching {
            val request = Request.Builder().url(EchTunnel.wrap(path)).build()
            Upstream.media.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
                val bytes = response.body?.bytes() ?: throw IllegalStateException("封面内容为空")
                WorkCache.saveCover(context, manifest.workId, bytes)
            }
            true
        }.getOrElse {
            AppLog.w("CACHE", "封面缓存失败 work=${manifest.workId}：${it.message}")
            false
        }
    }

    private suspend fun repairScripts(context: Context, library: LibraryRepository, online: Boolean) {
        if (!online) return
        val repaired = repairScriptsNow(context, library, null)
        if (repaired > 0) {
            AppLog.i("CACHE", "自动补齐字幕 $repaired 条")
            verifyAll(context, library)
        }
    }

    suspend fun repairScriptsNow(context: Context, library: LibraryRepository, workId: Long?): Int {
        val tree = com.asmr.player.AsmrApp.instance.settings.settings.first().downloadTree
        var repaired = 0
        val targets = _status.value
            .filter { workId == null || it.key == workId }
            .filter { it.value.scriptMissing > 0 }
            .map { it.key }
        for (id in targets) {
            val manifest = OfflineManifest.read(context, id) ?: continue
            val downloads = library.findDownloads(manifest.tracks.map { it.hash })
            val rows = manifest.tracks
                .mapNotNull { downloads[it.hash] }
                .filter { entity ->
                    entity.state == DownloadState.DONE &&
                        !entity.trackHash.startsWith("local-") &&
                        (entity.scriptPath.isBlank() || !DownloadStorage.isReadable(context, entity.scriptPath))
                }
                .distinctBy { it.trackHash }
                .take(3)
            rows.forEach { entity ->
                if (ScriptFetcher.save(context, entity, tree)) repaired++
                delay(SCRIPT_REPAIR_GAP_MS)
            }
            if (rows.isNotEmpty()) delay(SCRIPT_REPAIR_GAP_MS)
        }
        return repaired
    }

    private fun networkBudget(context: Context): Int {
        val marker = File(context.filesDir, "work_manifest/.last_network_sync")
        val last = runCatching { marker.readText().trim().toLong() }.getOrDefault(0L)
        if (System.currentTimeMillis() - last < MIN_SYNC_GAP_MS) return 0
        return MAX_NETWORK_CHECKS
    }

    private fun markNetworkCheck(context: Context) {
        runCatching {
            File(context.filesDir, "work_manifest").mkdirs()
            File(context.filesDir, "work_manifest/.last_network_sync")
                .writeText(System.currentTimeMillis().toString())
        }
    }

    private fun manifestIds(context: Context): List<Long> {
        val dir = File(context.filesDir, "work_manifest")
        if (!dir.exists()) return emptyList()
        return dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".json") }
            ?.mapNotNull { it.nameWithoutExtension.toLongOrNull() }
            ?.sorted()
            .orEmpty()
    }
}
