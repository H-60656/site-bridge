package com.asmr.player.download

import android.content.ContentValues
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.asmr.player.util.AppLog
import java.io.File

object DownloadStorage {

    fun hasTreePermission(context: Context, tree: String): Boolean =
        tree.isBlank() || context.contentResolver.persistedUriPermissions.any {
            it.uri.toString() == tree && it.isReadPermission
        }

    fun hasNoMedia(workId: Long): Boolean = runCatching {
        val root = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ASMR")
        File(root, ".nomedia").exists() || File(File(root, workId.toString()), ".nomedia").exists()
    }.getOrDefault(false)

    fun publicWorkDir(workId: Long): File =
        File(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ASMR"), workId.toString())

    fun locationOf(uri: Uri): String =
        if (uri.scheme == "file") uri.path ?: uri.toString() else uri.toString()

    fun isReadable(context: Context, path: String): Boolean = when {
        path.startsWith("content:") -> {
            val uri = Uri.parse(path)
            if (DocumentsContract.isDocumentUri(context, uri)) {
                documentExists(context, uri)
            } else {
                runCatching {
                    context.contentResolver.query(
                        uri,
                        arrayOf(MediaStore.MediaColumns.SIZE),
                        null,
                        null,
                        null,
                    )?.use { it.moveToFirst() } ?: false
                }.getOrDefault(false)
            }
        }
        else -> File(path.removePrefix("file://")).exists()
    }

    fun purgeTrack(context: Context, workId: Long, trackHash: String, storedPath: String) =
        purge(context, workId, prefixesOf(listOf(trackHash)), storedPath)

    fun purgeWork(context: Context, workId: Long, trackHashes: List<String>, storedPath: String) =
        purge(context, workId, prefixesOf(trackHashes), storedPath)

    private fun prefixesOf(trackHashes: List<String>): List<String> = trackHashes
        .map { it.substringAfterLast('/').take(12) }
        .filter { it.length >= 4 }
        .distinct()

    private fun purge(context: Context, workId: Long, prefixes: List<String>, storedPath: String) {
        if (prefixes.isEmpty()) return
        val matches: (String) -> Boolean = { name ->
            var decoded = name
            repeat(2) { decoded = runCatching { java.net.URLDecoder.decode(decoded, "UTF-8") }.getOrDefault(decoded) }
            prefixes.any { decoded.contains(it) }
        }
        val dirs = listOfNotNull(
            File(context.filesDir, "downloads/$workId").takeIf { it.exists() },
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.let { File(File(it, "ASMR"), workId.toString()) },
        )
        dirs.forEach { dir -> dir.listFiles()?.forEach { file ->
            if (file.isFile && matches(file.name) && !file.delete()) {
                AppLog.w("DL", "清理残留文件失败：${file.name}")
            }
        } }
        if (workId > 0L && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) purgeMediaStore(context, workId, matches)
        if (storedPath.startsWith("content:")) {
            val uri = Uri.parse(storedPath)
            if (DocumentsContract.isDocumentUri(context, uri)) purgeSaf(context, uri, matches)
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun purgeMediaStore(context: Context, workId: Long, matches: (String) -> Boolean) {
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val paths = arrayOf(
            "${Environment.DIRECTORY_DOWNLOADS}/ASMR/$workId",
            "${Environment.DIRECTORY_DOWNLOADS}/ASMR/$workId/",
        )
        paths.forEach { path ->
            runCatching {
                context.contentResolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
                    "${MediaStore.MediaColumns.RELATIVE_PATH}=?",
                    arrayOf(path),
                    null,
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(1) ?: continue
                        if (!matches(name)) continue
                        val uri = ContentUris.withAppendedId(collection, cursor.getLong(0))
                        if (context.contentResolver.delete(uri, null, null) == 0) {
                            AppLog.w("DL", "清理残留失败：$name")
                        }
                    }
                }
            }
        }
    }

    private fun purgeSaf(context: Context, fileUri: Uri, matches: (String) -> Boolean) {
        val documentId = runCatching { DocumentsContract.getDocumentId(fileUri) }.getOrNull() ?: return
        val parentId = documentId.substringBeforeLast('/', missingDelimiterValue = "")
        if (parentId.isBlank()) return
        val children = runCatching {
            DocumentsContract.buildChildDocumentsUriUsingTree(fileUri, parentId)
        }.getOrNull() ?: return
        runCatching {
            context.contentResolver.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1) ?: continue
                    if (!matches(name)) continue
                    val childUri = DocumentsContract.buildDocumentUriUsingTree(fileUri, cursor.getString(0))
                    if (!removeDocument(context, childUri)) AppLog.w("DL", "清理残留失败：$name")
                }
            }
        }
    }

    fun displayName(context: Context, path: String): String? {
        if (path.isBlank()) return null
        if (path.startsWith("content:")) return runCatching {
            context.contentResolver.query(Uri.parse(path), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
        return File(path.removePrefix("file://")).name.takeIf { it.isNotBlank() }
    }

    fun createDocument(context: Context, tree: String, workId: Long, fileName: String): Uri? = runCatching {
        val treeUri = Uri.parse(tree)
        val resolver = context.contentResolver
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val workFolder = "$rootId/${Uri.encode(workId.toString())}"
        var workUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, workFolder)
        if (!documentExists(context, workUri)) {
            val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
            // 用 createDocument 真正返回的 URI 作为父文档，别继续依赖拼出来的 documentId。
            workUri = DocumentsContract.createDocument(
                resolver,
                rootUri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                workId.toString(),
            ) ?: return@runCatching null
        }
        // 不能假定 provider 的 child documentId 就是 Uri.encode(fileName)：
        // 重试时按 display_name 查已存在的子文档，找不到才创建，避免生成 "xxx (1).mp3"。
        val existing = findChild(context, workUri, fileName)
        if (existing != null) return@runCatching existing
        val mime = when (fileName.substringAfterLast('.', "").lowercase()) {
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "m4a" -> "audio/mp4"
            "ogg" -> "audio/ogg"
            "json" -> "application/json"
            "vtt" -> "text/vtt"
            else -> "audio/wav"
        }
        DocumentsContract.createDocument(
            resolver,
            workUri,
            mime,
            fileName,
        )
    }.getOrNull()

    fun createPublicDocument(context: Context, workId: Long, fileName: String): Uri? = runCatching {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            val dir = File(File(base, "ASMR"), workId.toString()).apply { mkdirs() }
            return@runCatching Uri.fromFile(File(dir, fileName))
        }
        val resolver = context.contentResolver
        val mime = when (fileName.substringAfterLast('.', "").lowercase()) {
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "m4a" -> "audio/mp4"
            "ogg" -> "audio/ogg"
            "json" -> "application/json"
            "vtt" -> "text/vtt"
            else -> "audio/wav"
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                "${Environment.DIRECTORY_DOWNLOADS}/ASMR/${workId}",
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        // 保持 IS_PENDING=1，由调用方写完内容后再 publish()，
        // 避免写入中途失败留下 0 字节但对其他 App 已可见的文件。
        resolver.insert(collection, values)
    }.getOrNull()

    /** 写入完成后清除 IS_PENDING，让文件进入系统可见范围。 */
    fun publish(context: Context, uri: Uri) {
        if (uri.scheme != "content") return
        runCatching {
            context.contentResolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null,
            )
        }
    }

    fun finishPublicDocument(context: Context, uri: Uri): Long {
        runCatching {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            context.contentResolver.update(uri, values, null, null)
        }
        return publicSize(context, uri)
    }

    fun publicSize(context: Context, uri: Uri): Long = if (uri.scheme != "content") -1L else runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else -1L } ?: -1L
    }.getOrDefault(-1L)

    /** 目录 URI 不能 openInputStream；改用 query 文档行判断存在性，文件/目录都适用。 */
    private fun documentExists(context: Context, uri: Uri): Boolean = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
            null,
            null,
            null,
        )?.use { cursor -> cursor.moveToFirst() } ?: false
    }.getOrDefault(false)

    /** 按 display_name 在父文档下查已存在的子文档，避免重试时重复创建同名文件。 */
    private fun findChild(context: Context, parentUri: Uri, displayName: String): Uri? = runCatching {
        val parentId = DocumentsContract.getDocumentId(parentUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(parentUri, parentId)
        var found: Uri? = null
        context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            ),
            null,
            null,
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(1) == displayName) {
                    found = DocumentsContract.buildDocumentUriUsingTree(parentUri, cursor.getString(0))
                    break
                }
            }
        }
        found
    }.getOrNull()

    fun delete(context: Context, path: String) {
        if (path.isBlank()) return
        if (path.startsWith("content:")) {
            val uri = Uri.parse(path)
            val ok = if (DocumentsContract.isDocumentUri(context, uri)) {
                removeDocument(context, uri)
            } else {
                runCatching { context.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
            }
            if (!ok) AppLog.e("DL", "删除文档失败：$path")
        } else {
            val file = File(path.removePrefix("file://"))
            if (file.exists() && !file.delete()) AppLog.e("DL", "删除文件失败：$path")
        }
    }

    fun deleteCompanions(context: Context, audioPath: String) {
        if (audioPath.isBlank()) return
        val names = mutableSetOf("meta.json")
        when {
            audioPath.startsWith("content:") -> {
                val uri = Uri.parse(audioPath)
                val audioName = runCatching {
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null }
                }.getOrNull()
                if (!audioName.isNullOrBlank()) names += audioName.substringBeforeLast('.') + ".vtt"
                if (DocumentsContract.isDocumentUri(context, uri)) {
                    deleteSafChildren(context, uri, names)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    deleteMediaStoreChildren(context, uri, names)
                }
            }
            else -> {
                val file = File(audioPath)
                names += file.name.substringBeforeLast('.') + ".vtt"
                val dir = file.parentFile ?: return
                names.forEach { File(dir, it).delete() }
            }
        }
    }

    private fun removeDocument(context: Context, uri: Uri): Boolean {
        val direct = runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
            .getOrDefault(false)
        if (direct) return true
        return runCatching { context.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
    }

    private fun deleteSafChildren(context: Context, fileUri: Uri, names: Set<String>) {
        val documentId = runCatching { DocumentsContract.getDocumentId(fileUri) }.getOrNull() ?: return
        val parentId = documentId.substringBeforeLast('/', missingDelimiterValue = "")
        if (parentId.isBlank()) return
        val children = runCatching {
            DocumentsContract.buildChildDocumentsUriUsingTree(fileUri, parentId)
        }.getOrNull() ?: return
        val resolver = context.contentResolver
        runCatching {
            resolver.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1)
                    if (name !in names) continue
                    val childUri = DocumentsContract.buildDocumentUriUsingTree(fileUri, cursor.getString(0))
                    if (!removeDocument(context, childUri)) AppLog.e("DL", "删除附属文件失败：$name")
                }
            }
        }.onFailure { AppLog.e("DL", "查询附属文件失败", it) }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun deleteMediaStoreChildren(context: Context, fileUri: Uri, names: Set<String>) {
        val relativePath = runCatching {
            context.contentResolver.query(fileUri, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: return
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        runCatching {
            context.contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
                "${MediaStore.MediaColumns.RELATIVE_PATH}=?",
                arrayOf(relativePath),
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) !in names) continue
                    val id = cursor.getLong(0)
                    val uri = ContentUris.withAppendedId(collection, id)
                    if (context.contentResolver.delete(uri, null, null) == 0) {
                        AppLog.e("DL", "删除附属文件失败：${cursor.getString(1)}")
                    }
                }
            }
        }.onFailure { AppLog.e("DL", "查询媒体附属文件失败", it) }
    }
}
