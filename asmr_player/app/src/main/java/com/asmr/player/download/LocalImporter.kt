package com.asmr.player.download

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.asmr.player.AsmrApp
import com.asmr.player.data.local.DownloadEntity
import com.asmr.player.data.local.DownloadState
import com.asmr.player.data.local.storedLocation
import com.asmr.player.data.local.WorkCache
import com.asmr.player.data.repo.LibraryRepository
import com.asmr.player.data.script.ScriptTextDecoder
import com.asmr.player.domain.AudioOrdering
import com.asmr.player.domain.AudioTrack
import com.asmr.player.domain.ScriptRef
import com.asmr.player.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

object LocalImporter {

    private val audioExt = setOf("wav", "mp3", "flac", "m4a", "ogg", "opus", "aac")
    private val coverNames = setOf("cover.jpg", "cover.jpeg", "cover.png", "cover.webp")
    private val scriptExt = setOf("lrc", "srt", "vtt", "ass", "ssa", "txt")
    private val scanMutex = Mutex()

    private data class Entry(val name: String, val size: Long, val path: String, val uri: String, val modified: Long = 0L)

    private data class Folder(val key: String, val name: String, val entries: List<Entry>)

    suspend fun scan(context: Context, library: LibraryRepository): Int = withContext(Dispatchers.IO) {
        if (!scanMutex.tryLock()) return@withContext 0
        try {
            scanFolders(context, library)
        } finally {
            scanMutex.unlock()
        }
    }

    private suspend fun scanFolders(context: Context, library: LibraryRepository): Int {
        val folders = mutableListOf<Folder>()
        runCatching { folders += privateFolders(context) }
            .onFailure { AppLog.w("LOCAL", "扫描私有目录失败：${it.message}") }
        runCatching { folders += externalFolders(context) }
            .onFailure { AppLog.w("LOCAL", "扫描应用外置目录失败：${it.message}") }
        runCatching { folders += publicFolders(context) }
            .onFailure { AppLog.w("LOCAL", "扫描下载目录失败：${it.message}") }
        runCatching { folders += treeFolders(context) }
            .onFailure { AppLog.w("LOCAL", "扫描所选目录失败：${it.message}") }
        val selected = folders.filter { it.entries.any { entry -> isAudio(entry.name) } }
            .groupBy { workIdOf(it.name) }
            .map { (_, list) -> list.maxWith(compareBy<Folder> { it.entries.size }.thenBy { it.key }) }
        var imported = 0
        for (folder in selected) {
            runCatching { if (importFolder(context, library, folder)) imported++ }
                .onFailure { AppLog.w("LOCAL", "导入 ${folder.name} 失败：${it.message}") }
        }
        selected.forEach { folder ->
            runCatching { dedupeDownloads(library, workIdOf(folder.name)) }
                .onFailure { AppLog.w("LOCAL", "去重 ${folder.name} 失败：${it.message}") }
        }
        if (imported > 0) AppLog.i("LOCAL", "识别本地作品 $imported 个")
        return imported
    }

    private suspend fun dedupeDownloads(library: LibraryRepository, workId: Long) {
        val rows = library.downloadsOf(workId)
        rows.groupBy { normalizeKey(it) }.forEach { (_, group) ->
            if (group.size <= 1) return@forEach
            val keeper = group.sortedWith(
                compareBy<DownloadEntity> { if (it.state == DownloadState.DONE) 0 else 1 }
                    .thenBy { if (DownloadStorage.isReadable(AsmrApp.instance, it.storedLocation())) 0 else 1 }
                    .thenBy { if (it.scriptPath.isNotBlank() && DownloadStorage.isReadable(AsmrApp.instance, it.scriptPath)) 0 else 1 }
                    .thenBy { it.trackHash.startsWith("local-") }
                    .thenByDescending { it.createdAt },
            ).first()
            group.filter {
                it.trackHash != keeper.trackHash &&
                    (it.trackHash.startsWith("local-") || !DownloadStorage.isReadable(AsmrApp.instance, it.storedLocation()))
            }.forEach { duplicate ->
                    if (keeper.scriptPath.isBlank() && duplicate.scriptPath.isNotBlank() &&
                        DownloadStorage.isReadable(AsmrApp.instance, duplicate.scriptPath)
                    ) {
                        library.replaceScriptPath(keeper.trackHash, duplicate.scriptPath)
                    }
                    library.deleteDownload(duplicate.trackHash)
                    AppLog.i("LOCAL", "去重本地记录 ${duplicate.fileName} work=$workId")
                }
        }
    }

    private fun normalizeKey(row: DownloadEntity): String =
        TrackNames.normalize(row.trackTitle.ifBlank { row.fileName })

    private fun privateFolders(context: Context): List<Folder> {
        val root = File(context.filesDir, "downloads")
        return root.listFiles().orEmpty().filter { it.isDirectory }.map { dir ->
            Folder(dir.absolutePath, dir.name, filesOf(dir))
        }
    }

    private fun externalFolders(context: Context): List<Folder> {
        val root = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return emptyList()
        val base = File(root, "ASMR")
        return base.listFiles().orEmpty().filter { it.isDirectory }.map { dir ->
            Folder(dir.absolutePath, dir.name, filesOf(dir))
        }
    }

    private suspend fun treeFolders(context: Context): List<Folder> {
        val tree = AsmrApp.instance.settings.settings.first().downloadTree
        if (tree.isBlank() || !DownloadStorage.hasTreePermission(context, tree)) return emptyList()
        val treeUri = android.net.Uri.parse(tree)
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val root = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootId)
        val folders = mutableListOf<Folder>()
        context.contentResolver.query(root, documentProjection, null, null, null)?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val typeIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                if (cursor.getString(typeIndex) != DocumentsContract.Document.MIME_TYPE_DIR) continue
                val docId = cursor.getString(idIndex) ?: continue
                val name = cursor.getString(nameIndex) ?: docId.substringAfterLast('/')
                folders += Folder(docId, name, treeEntries(context, treeUri, docId, 2))
            }
        }
        return folders
    }

    private fun treeEntries(context: Context, treeUri: android.net.Uri, docId: String, depth: Int): List<Entry> {
        if (depth <= 0) return emptyList()
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val result = mutableListOf<Entry>()
        context.contentResolver.query(children, documentProjection, null, null, null)?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val typeIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
            val modifiedIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            while (cursor.moveToNext()) {
                val childDoc = cursor.getString(idIndex) ?: continue
                val childName = cursor.getString(nameIndex) ?: childDoc.substringAfterLast('/')
                if (cursor.getString(typeIndex) == DocumentsContract.Document.MIME_TYPE_DIR) {
                    result += treeEntries(context, treeUri, childDoc, depth - 1)
                } else {
                    result += Entry(
                        name = childName,
                        size = cursor.getLong(sizeIndex),
                        path = "",
                        uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childDoc).toString(),
                        modified = cursor.getLong(modifiedIndex),
                    )
                }
            }
        }
        return result
    }

    private val documentProjection = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
    )

    private fun filesOf(dir: File): List<Entry> = dir.listFiles().orEmpty()
        .flatMap { file ->
            if (file.isFile) {
                listOf(Entry(file.name, file.length(), file.absolutePath, "", file.lastModified()))
            } else {
                file.listFiles().orEmpty().filter { it.isFile }
                    .map { Entry(it.name, it.length(), it.absolutePath, "", it.lastModified()) }
            }
        }

    private fun publicFolders(context: Context): List<Folder> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return preQPublicFolders(context)
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )
        val groups = mutableMapOf<String, MutableList<Entry>>()
        context.contentResolver.query(
            collection,
            projection,
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
            arrayOf("${Environment.DIRECTORY_DOWNLOADS}/ASMR/%"),
            null,
        )?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val relIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
            val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val modifiedIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameIndex) ?: continue
                val relative = (cursor.getString(relIndex) ?: "").trimEnd('/')
                if (relative.isBlank()) continue
                val work = relative.removePrefix("${Environment.DIRECTORY_DOWNLOADS}/ASMR/").substringBefore('/')
                if (work.isBlank()) continue
                val key = "${Environment.DIRECTORY_DOWNLOADS}/ASMR/$work"
                val size = cursor.getLong(sizeIndex)
                val modified = cursor.getLong(modifiedIndex) * 1000L
                val uri = ContentUris.withAppendedId(collection, cursor.getLong(idIndex)).toString()
                groups.getOrPut(key) { mutableListOf() } += Entry(name, size, "", uri, modified)
            }
        }
        return groups.map { (key, entries) -> Folder(key, key.substringAfterLast('/'), entries) }
    }

    private fun preQPublicFolders(context: Context): List<Folder> {
        val base = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ASMR")
        return base.listFiles().orEmpty().filter { it.isDirectory }.map { dir ->
            Folder(dir.absolutePath, dir.name, filesOf(dir))
        }
    }

    private suspend fun importFolder(context: Context, library: LibraryRepository, folder: Folder): Boolean {
        val manifestEntry = folder.entries.firstOrNull { it.name.equals("manifest.json", true) }
        val manifest = manifestEntry?.let { runCatching { OfflineManifest.parse(JSONObject(readText(context, it))) }.getOrNull() }
        val workId = manifest?.workId ?: workIdOf(folder.name)
        val title = manifest?.title?.takeIf { it.isNotBlank() }
            ?: WorkCache.readMeta(context, workId)?.optString("title").orEmpty().takeIf { it.isNotBlank() }
            ?: folder.name
        val audio = folder.entries.filter { isAudio(it.name) }
        if (audio.isEmpty()) return false

        val tracks = manifest?.tracks?.mapNotNull { track ->
            val file = audio.firstOrNull { it.name.startsWith(track.hash.substringAfterLast('/').take(12)) }
            file?.let { track to it }
        } ?: audio.map { file ->
            val hash = "local-" + sha1(folder.key + "/" + file.name).take(20)
            ManifestTrack(hash, trackTitle(file.name), emptyList(), file.size, locationOf(file), emptyList()) to file
        }
        if (tracks.isEmpty()) return false

        val manifestTracks = tracks.map { (track, file) -> track.copy(size = file.size) }
        val localScripts = importScripts(context, workId, tracks, folder.entries)
        if (localScripts.isNotEmpty()) {
            AppLog.i("LOCAL", "识别字幕 ${localScripts.size} 条 work=$workId")
        }
        val cover = folder.entries.firstOrNull { it.name.lowercase() in coverNames }
        if (cover != null) cacheCover(context, workId, cover)
        val coverPath = WorkCache.coverUri(context, workId).orEmpty()

        val resolved = WorkManifest(
            workId = workId,
            title = title,
            circle = manifest?.circle.orEmpty(),
            tags = manifest?.tags.orEmpty(),
            authors = manifest?.authors.orEmpty(),
            language = manifest?.language.orEmpty(),
            coverPath = coverPath.ifBlank { manifest?.coverPath.orEmpty() },
            nsfw = manifest?.nsfw ?: false,
            signature = OfflineManifest.signature(manifestTracks.map { audioTrack(it, workId, title, false) }),
            updatedAt = manifest?.updatedAt ?: System.currentTimeMillis(),
            syncedAt = System.currentTimeMillis(),
            tracks = manifestTracks,
            upstreamSignature = manifest?.upstreamSignature.orEmpty(),
            upstreamTotal = manifest?.upstreamTotal ?: manifestTracks.size,
        )
        OfflineManifest.write(context, resolved)
        WorkCache.saveLibraryMeta(
            context = context,
            workId = workId,
            title = title,
            circle = resolved.circle,
            tags = resolved.tags,
            authors = resolved.authors,
            language = resolved.language,
            coverPath = resolved.coverPath,
            nsfw = resolved.nsfw,
        )

        val hashes = manifestTracks.map { it.hash }
        val existing = library.findDownloads(hashes)
        existing.forEach { (hash, row) ->
            val script = localScripts[hash]
            if (script != null && row.scriptPath.isBlank()) library.replaceScriptPath(hash, script)
        }
        val complete = hashes.all { hash ->
            val row = existing[hash] ?: return@all false
            row.state == DownloadState.DONE && DownloadStorage.isReadable(context, row.storedLocation())
        }
        if (complete) return false

        var inserted = false
        manifestTracks.forEachIndexed { index, track ->
            val file = tracks[index].second
            val current = existing[track.hash]
            if (current != null && current.state == DownloadState.DONE &&
                DownloadStorage.isReadable(context, current.storedLocation())
            ) return@forEachIndexed
            val entity = DownloadEntity(
                trackHash = track.hash,
                workId = workId,
                workTitle = title,
                trackTitle = track.title.ifBlank { trackTitle(file.name) },
                coverPath = resolved.coverPath,
                sourceUrl = track.sourceUrl.ifBlank { locationOf(file) },
                fileName = file.name,
                localPath = file.path,
                localUri = file.uri,
                folders = track.folders.joinToString(" / "),
                scripts = track.scripts.mapNotNull { url ->
                    url.takeIf { it.isNotBlank() }?.let { ScriptRef(it, track.title, track.folders).encode() }
                }.joinToString("\n"),
                scriptPath = localScripts[track.hash].orEmpty(),
                totalBytes = file.size,
                downloadedBytes = file.size,
                state = DownloadState.DONE,
                createdAt = file.modified.takeIf { it > 0L } ?: System.currentTimeMillis(),
                nsfw = resolved.nsfw,
                errorMessage = "",
            )
            library.upsertDownload(entity)
            inserted = true
        }
        return inserted
    }

    private suspend fun importScripts(
        context: Context,
        workId: Long,
        tracks: List<Pair<ManifestTrack, Entry>>,
        entries: List<Entry>,
    ): Map<String, String> {
        val scripts = entries.filter { it.name.substringAfterLast('.', "").lowercase() in scriptExt }
        if (scripts.isEmpty()) return emptyMap()
        var matched = tracks.map { (track, audio) ->
            track to scriptFor(audio, scripts)
        }
        if (matched.all { it.second == null } && scripts.size == tracks.size) {
            matched = tracks.sortedBy { stem(it.second.name) }
                .zip(scripts.sortedBy { stem(it.name) })
                .map { (pair, script) -> pair.first to script }
        }
        val result = mutableMapOf<String, String>()
        matched.forEach { (track, script) ->
            if (script == null) return@forEach
            runCatching {
                val text = readText(context, script)
                if (text.isBlank()) return@runCatching
                val target = File(context.filesDir, "local_scripts/$workId").apply { mkdirs() }
                    .resolve(track.hash.replace('/', '_') + ".vtt")
                target.writeText(text)
                result[track.hash] = target.absolutePath
            }.onFailure { AppLog.w("LOCAL", "字幕复制失败 ${script.name}：${it.message}") }
        }
        return result
    }

    private fun scriptFor(audio: Entry, scripts: List<Entry>): Entry? {
        val target = stem(audio.name)
        if (target.isBlank()) return null
        return scripts.firstOrNull { script ->
            val name = stem(script.name)
            name == target || name.startsWith(target) || target.startsWith(name) ||
                name.contains(target) || target.contains(name)
        } ?: scripts.singleOrNull()?.takeIf { scripts.size == 1 }
    }

    private fun stem(name: String): String =
        TrackNames.stripExtensions(name).trim().lowercase()

    private fun audioTrack(track: ManifestTrack, workId: Long, title: String, nsfw: Boolean): AudioTrack = AudioTrack(
        hash = track.hash,
        workId = workId,
        workTitle = title,
        title = track.title,
        streamUrl = track.sourceUrl,
        downloadUrl = track.sourceUrl,
        durationSec = 0.0,
        size = track.size,
        folders = track.folders,
        nsfw = nsfw,
        scripts = track.scripts.map { ScriptRef(it, track.title, track.folders) },
    ).let { it.copy(versionGroup = AudioOrdering.tag(it)) }

    private fun cacheCover(context: Context, workId: Long, entry: Entry) {
        runCatching {
            val bytes = if (entry.uri.isNotBlank()) {
                context.contentResolver.openInputStream(android.net.Uri.parse(entry.uri))?.use { it.readBytes() }
            } else {
                File(entry.path).readBytes()
            } ?: return@runCatching
            if (bytes.isNotEmpty()) WorkCache.saveCover(context, workId, bytes)
        }.onFailure { AppLog.w("LOCAL", "封面复制失败 work=$workId：${it.message}") }
    }

    private fun readText(context: Context, entry: Entry): String =
        if (entry.uri.isNotBlank()) {
            context.contentResolver.openInputStream(android.net.Uri.parse(entry.uri))?.use {
                ScriptTextDecoder.decode(it.readBytes())
            }.orEmpty()
        } else {
            ScriptTextDecoder.decode(File(entry.path).readBytes())
        }

    private fun isAudio(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in audioExt

    private fun trackTitle(name: String): String {
        val base = TrackNames.stripExtensions(name)
        val prefix = base.substringBefore('_')
        return if (prefix.length == 12 && prefix.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            base.substringAfter('_', base)
        } else base
    }

    private fun locationOf(entry: Entry): String = entry.uri.ifBlank { entry.path }

    private fun workIdOf(name: String): Long {
        name.toLongOrNull()?.let { if (it > 0L) return it }
        val digest = MessageDigest.getInstance("SHA-1").digest(name.toByteArray())
        val value = digest.take(8).fold(0L) { acc, byte -> (acc shl 8) or (byte.toLong() and 0xFF) }
        return -(value and Long.MAX_VALUE).let { if (it == 0L) -1L else it }
    }

    private fun sha1(text: String): String =
        MessageDigest.getInstance("SHA-1").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
