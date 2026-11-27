package com.nightread.pixiv.data

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.nightread.pixiv.core.AppSettings
import com.nightread.pixiv.core.Logx
import com.nightread.pixiv.novel.NovelText
import org.json.JSONObject

private const val COVER_TTL_MS = 10 * 60 * 1000L
private const val READY_TTL_MS = 5_000L
private const val COVER_JPEG = "cover.jpg"
private const val COVER_PNG = "cover.png"
private val COVER_VARIANTS = listOf(COVER_JPEG, COVER_PNG, "cover.gif", "cover.webp")

class SafArchive(
    private val context: Context,
    private val settings: AppSettings,
    private val images: ImageStore,
    private val meta: NovelMetaStore,
    private val index: SafIndexStore,
) {

    private data class CoverHit(val tree: String, val uri: Uri?, val at: Long)

    private val coverCache = java.util.concurrent.ConcurrentHashMap<Long, CoverHit>()

    /**
     * 索引在 UI 组合（封面）与下载工作线程（归档）之间共享；`@Volatile` 只保证引用可见，
     * 挡不住 HashMap 的结构性破坏，所以内部一律用 ConcurrentHashMap。
     */
    private class BookIndex(
        val tree: String,
        val books: MutableMap<Long, String> = java.util.concurrent.ConcurrentHashMap(),
        val children: MutableMap<String, Map<String, String>> = java.util.concurrent.ConcurrentHashMap(),
        val texts: MutableMap<Long, String> = java.util.concurrent.ConcurrentHashMap(),
    )

    @Volatile
    private var bookIndex: BookIndex? = null

    @Volatile
    private var readyTree: String = ""
    @Volatile
    private var readyAt: Long = 0L
    @Volatile
    private var readyValue: Boolean = false

    fun enabled(): Boolean = settings.downloadDirUri.isNotBlank()

    fun mirror(entry: DownloadEntry, text: NovelText): Boolean {
        val treeUri = settings.downloadDirUri
        if (treeUri.isBlank()) return false
        return runCatching {
            val tree = Uri.parse(treeUri)
            val resolver = context.contentResolver
            if (!permitted(resolver, tree)) {
                Logx.w("SafArchive", "下载目录授权失效，跳过归档")
                return@runCatching false
            }
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            val bookId = ensurePath(resolver, tree, rootId, entry) ?: return@runCatching false
            // 返回值原来被丢掉：text.json 写失败也算成功，行标 done 但正文读不出来。
            if (!write(resolver, tree, bookId, "meta.json", metaJson(entry).toByteArray(), "application/json")) {
                return@runCatching false
            }
            if (!write(resolver, tree, bookId, "text.json", text.toJson().toByteArray(), "application/json")) {
                return@runCatching false
            }
            val imageDir = ensureDir(resolver, tree, bookId, "images") ?: return@runCatching false
            val imageId = DocumentsContract.getDocumentId(imageDir)
            imageUrls(text).forEach { url ->
                val bytes = images.read(url) ?: return@forEach
                write(resolver, tree, imageId, imageName(url, bytes), bytes, "image/*")
            }
            true
        }.onFailure { Logx.w("SafArchive", "写入下载目录失败：${it.message ?: it.javaClass.simpleName}") }
            .getOrDefault(false)
            .also { ok -> if (ok) invalidateCoverCache() }
    }

    fun remove(entry: DownloadEntry) {
        val treeUri = settings.downloadDirUri
        if (treeUri.isBlank()) return
        runCatching {
            val tree = Uri.parse(treeUri)
            val resolver = context.contentResolver
            if (!permitted(resolver, tree)) return@runCatching
            val row = index.find(entry.novelId)
            val target = if (row != null && row.dirDoc.isNotBlank()) {
                DocumentsContract.buildDocumentUriUsingTree(tree, row.dirDoc)
            } else {
                val rootId = DocumentsContract.getTreeDocumentId(tree)
                findChild(resolver, tree, rootId, folderName(entry))
                    ?: findBookDir(resolver, tree, rootId, entry.novelId, 0)
            }
            if (target == null) {
                index.remove(entry.novelId)
                invalidateCoverCache()
                return@runCatching
            }
            if (!runCatching { DocumentsContract.deleteDocument(resolver, target) }.getOrDefault(false)) {
                findBookDir(resolver, tree, DocumentsContract.getTreeDocumentId(tree), entry.novelId, 0)?.let { found ->
                    runCatching { DocumentsContract.deleteDocument(resolver, found) }
                }
            }
            index.remove(entry.novelId)
            invalidateCoverCache()
        }.onFailure { Logx.w("SafArchive", "删除归档失败：${it.message ?: it.javaClass.simpleName}") }
    }

    fun tidy(entries: List<DownloadEntry>): Int {
        val treeUri = settings.downloadDirUri
        if (treeUri.isBlank() || !enabled()) return 0
        return runCatching {
            val tree = Uri.parse(treeUri)
            val resolver = context.contentResolver
            if (!permitted(resolver, tree)) return@runCatching 0
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            var changed = 0
            entries.forEach { entry ->
                val found = findBookDirWithParent(resolver, tree, rootId, entry.novelId, 0) ?: return@forEach
                val segments = pathSegments(entry)
                val bookName = segments.last()
                var targetParent = rootId
                for (name in segments.dropLast(1)) {
                    val dir = ensureDir(resolver, tree, targetParent, name) ?: return@forEach
                    targetParent = DocumentsContract.getDocumentId(dir)
                }
                val existing = findChild(resolver, tree, targetParent, bookName)
                if (existing == null || DocumentsContract.getDocumentId(existing) != found.second) {
                    val moved = runCatching {
                        DocumentsContract.moveDocument(
                            resolver,
                            DocumentsContract.buildDocumentUriUsingTree(tree, found.second),
                            DocumentsContract.buildDocumentUriUsingTree(tree, found.first),
                            DocumentsContract.buildDocumentUriUsingTree(tree, targetParent),
                        )
                    }.isSuccess
                    if (moved) {
                        changed++
                    } else if (copyTree(resolver, tree, found.second, targetParent)) {
                        runCatching { DocumentsContract.deleteDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, found.second)) }
                        changed++
                        Logx.i("SafArchive", "目录整理改为复制：${entry.title}")
                    } else {
                        return@forEach
                    }
                }
                val target = findChild(resolver, tree, targetParent, bookName)
                if (target != null) {
                    val shown = displayName(resolver, tree, target)
                    if (shown != null && shown != bookName) {
                        if (renameTo(resolver, tree, DocumentsContract.getDocumentId(target), bookName)) changed++
                    }
                }
            }
            changed += pruneEmpty(resolver, tree, rootId, 0)
            if (changed > 0) Logx.i("SafArchive", "目录整理完成，调整 $changed 处")
            changed
        }.onFailure { Logx.w("SafArchive", "目录整理失败：${it.message ?: it.javaClass.simpleName}") }
            .getOrDefault(0)
    }

    private fun findBookDirWithParent(
        resolver: ContentResolver,
        tree: Uri,
        parentId: String,
        novelId: Long,
        depth: Int,
    ): Pair<String, String>? {
        if (depth > 3) return null
        listEntries(resolver, tree, parentId).filter { it.dir }.forEach { entry ->
            if (entry.name.endsWith("-$novelId")) return parentId to entry.id
            findBookDirWithParent(resolver, tree, entry.id, novelId, depth + 1)?.let { return it }
        }
        return null
    }

    private fun pruneEmpty(resolver: ContentResolver, tree: Uri, parentId: String, depth: Int): Int {
        if (depth > 2) return 0
        var removed = 0
        listEntries(resolver, tree, parentId).filter { it.dir }.forEach { entry ->
            // 只清理本 App 自己建的目录（`<名字>-<id>` 与 `images`）。
            // 原来把深度 ≤2 的所有空目录都删了 —— 用户自己在下载根目录下建的空文件夹
            // 会在每次启动的 tidy() 里被无声删掉。
            if (!isManagedDir(entry.name)) return@forEach
            val children = listEntries(resolver, tree, entry.id)
            if (children.isEmpty()) {
                if (runCatching {
                        DocumentsContract.deleteDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, entry.id))
                    }.getOrDefault(false)
                ) {
                    removed++
                    Logx.i("SafArchive", "删除空目录 ${entry.name}")
                }
            } else {
                removed += pruneEmpty(resolver, tree, entry.id, depth + 1)
            }
        }
        return removed
    }

    private fun isManagedDir(name: String): Boolean =
        name == "images" || Regex("""-\d+$""").containsMatchIn(name)

    fun removeAll(entries: List<DownloadEntry>): Int {
        var removed = 0
        entries.forEach { if (runCatching { remove(it) }.isSuccess) removed++ }
        index.clear()
        invalidateCoverCache()
        return removed
    }

    private fun findBookDir(resolver: ContentResolver, tree: Uri, parentId: String, novelId: Long, depth: Int): Uri? {
        if (depth > 3) return null
        listEntries(resolver, tree, parentId).filter { it.dir }.forEach { entry ->
            if (entry.name.endsWith("-$novelId")) {
                return DocumentsContract.buildDocumentUriUsingTree(tree, entry.id)
            }
            findBookDir(resolver, tree, entry.id, novelId, depth + 1)?.let { return it }
        }
        return null
    }

    fun ready(): Boolean {
        val treeUri = settings.downloadDirUri
        if (treeUri.isBlank()) return false
        val now = System.currentTimeMillis()
        if (treeUri == readyTree && now - readyAt < READY_TTL_MS) return readyValue
        val value = runCatching { permitted(context.contentResolver, Uri.parse(treeUri)) }.getOrDefault(false)
        readyTree = treeUri
        readyValue = value
        readyAt = now
        return value
    }

    fun textIds(): Set<Long> = runCatching { ensureIndex()?.texts?.keys?.toSet() ?: emptySet() }.getOrDefault(emptySet())

    fun hasText(novelId: Long): Boolean {
        val treeUri = settings.downloadDirUri
        if (treeUri.isBlank()) return false
        return runCatching {
            val tree = Uri.parse(treeUri)
            val idx = ensureIndex() ?: return false
            idx.texts[novelId]?.let { if (it.isNotBlank()) return true }
            val bookId = idx.books[novelId] ?: return false
            childMap(context.contentResolver, tree, bookId)["text.json"] != null
        }.getOrDefault(false)
    }

    fun novelIds(): List<Long> {
        if (settings.downloadDirUri.isBlank()) return emptyList()
        return ensureIndex()?.books?.keys?.toList() ?: emptyList()
    }

    data class Usage(val books: Int, val textBytes: Long, val imageBytes: Long, val images: Int)

    fun usage(): Usage {
        val treeUri = settings.downloadDirUri
        if (treeUri.isBlank()) return Usage(0, 0L, 0L, 0)
        return runCatching {
            val tree = Uri.parse(treeUri)
            val resolver = context.contentResolver
            var textBytes = 0L
            var imageBytes = 0L
            var images = 0
            val rows = index.all()
            rows.forEach { row ->
                if (row.textDoc.isNotBlank()) {
                    textBytes += documentSize(resolver, tree, row.textDoc)
                }
                if (row.imagesDoc.isNotBlank()) {
                    val children = childMap(resolver, tree, row.imagesDoc)
                    images += children.size
                    children.values.forEach { imageBytes += documentSize(resolver, tree, it) }
                }
            }
            Usage(rows.size, textBytes, imageBytes, images)
        }.getOrDefault(Usage(0, 0L, 0L, 0))
    }

    private fun documentSize(resolver: ContentResolver, tree: Uri, docId: String): Long = runCatching {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
        resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        } ?: 0L
    }.getOrDefault(0L)

    fun readText(novelId: Long): NovelText? {
        val treeUri = settings.downloadDirUri
        if (treeUri.isBlank()) return null
        return runCatching {
            val tree = Uri.parse(treeUri)
            val resolver = context.contentResolver
            val idx = ensureIndex() ?: return null
            val fileId = idx.texts[novelId]?.takeIf { it.isNotBlank() }
                ?: idx.books[novelId]?.let { childMap(resolver, tree, it)["text.json"] }
                ?: return null
            val file = DocumentsContract.buildDocumentUriUsingTree(tree, fileId)
            val raw = resolver.openInputStream(file)?.use { it.readBytes() } ?: return null
            NovelText.fromJson(JSONObject(String(raw, Charsets.UTF_8)).apply { put("novel_id", novelId) })
        }.getOrNull()
    }

    fun imageUri(novelId: Long, url: String): Uri? {
        val treeUri = settings.downloadDirUri
        if (treeUri.isBlank()) return null
        return runCatching {
            val tree = Uri.parse(treeUri)
            val resolver = context.contentResolver
            val bookId = ensureIndex()?.books?.get(novelId) ?: return null
            val imageId = childMap(resolver, tree, bookId)["images"] ?: return null
            val prefix = ImageStore.hash(url)
            val fileId = childMap(resolver, tree, imageId)
                .entries.firstOrNull { it.key.substringBeforeLast('.') == prefix }?.value ?: return null
            DocumentsContract.buildDocumentUriUsingTree(tree, fileId)
        }.getOrNull()
    }

    fun coverUri(novelId: Long): Uri? {
        val treeUri = settings.downloadDirUri
        if (treeUri.isBlank()) return null
        val now = System.currentTimeMillis()
        coverCache[novelId]?.let { hit ->
            if (hit.tree == treeUri && now - hit.at < COVER_TTL_MS) return hit.uri
        }
        val resolved = resolveCoverUri(novelId, treeUri)
        coverCache[novelId] = CoverHit(treeUri, resolved, now)
        return resolved
    }

    fun invalidateCoverCache() {
        coverCache.clear()
        bookIndex = null
    }

    fun dropIndex(novelId: Long) {
        index.remove(novelId)
        coverCache.remove(novelId)
        bookIndex?.books?.remove(novelId)
        bookIndex?.texts?.remove(novelId)
    }

    private fun entryFromMeta(
        resolver: ContentResolver,
        tree: Uri,
        dirId: String,
        children: Map<String, String>,
        novelId: Long,
    ): DownloadEntry? = runCatching {
        val metaId = children["meta.json"] ?: return@runCatching null
        val raw = resolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, metaId))
            ?.use { it.readBytes() } ?: return@runCatching null
        val json = JSONObject(String(raw, Charsets.UTF_8))
        val user = json.optJSONObject("user")
        val series = json.optJSONObject("series")
        DownloadEntry(
            novelId = novelId,
            seriesId = json.optLong("seriesId", series?.optLong("id") ?: 0L),
            seriesTitle = json.optString("seriesTitle").ifBlank { series?.optString("title") ?: "" },
            title = json.optString("title").ifBlank { "novel-$novelId" },
            chapterIndex = json.optInt("chapterIndex"),
            cover = json.optString("cover"),
            updatedAt = System.currentTimeMillis(),
            authorId = user?.optLong("id") ?: 0L,
            authorName = user?.optString("name") ?: "",
        )
    }.getOrNull()

    fun migrateLegacy(entries: List<DownloadEntry>): Int {
        val treeUri = settings.downloadDirUri
        if (treeUri.isBlank() || !enabled()) return 0
        return runCatching {
            val tree = Uri.parse(treeUri)
            val resolver = context.contentResolver
            if (!permitted(resolver, tree)) return@runCatching 0
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            val byId = entries.associateBy { it.novelId }
            var moved = 0
            for (top in listEntries(resolver, tree, rootId)) {
                if (!top.dir) continue
                val name = top.name
                val docId = top.id
                val children = listEntries(resolver, tree, docId).associate { it.name to it.id }
                if (!children.containsKey("text.json")) continue
                val novelId = name.substringAfterLast('-').toLongOrNull() ?: continue
                val entry = byId[novelId] ?: entryFromMeta(resolver, tree, docId, children, novelId) ?: continue
                val segments = pathSegments(entry)
                if (segments.size <= 1) continue
                var parentId = rootId
                for (segment in segments.dropLast(1)) {
                    val dir = ensureDir(resolver, tree, parentId, segment) ?: break
                    parentId = DocumentsContract.getDocumentId(dir)
                }
                if (parentId == rootId) continue
                if (name == segments.last()) continue
                val source = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
                val sourceParent = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
                val destination = DocumentsContract.buildDocumentUriUsingTree(tree, parentId)
                val movedOk = runCatching {
                    DocumentsContract.moveDocument(resolver, source, sourceParent, destination)
                }.isSuccess
                if (movedOk) {
                    moved++
                } else if (copyTree(resolver, tree, docId, parentId)) {
                    runCatching { DocumentsContract.deleteDocument(resolver, source) }
                    moved++
                    Logx.i("SafArchive", "移动失败已改为复制：$name")
                }
            }
            moved
        }.onFailure { Logx.w("SafArchive", "迁移旧版目录失败：${it.message ?: it.javaClass.simpleName}") }
            .getOrDefault(0)
    }

    fun loadIndex() {
        val treeUri = settings.downloadDirUri
        if (treeUri.isBlank()) {
            bookIndex = null
            return
        }
        val built = BookIndex(treeUri)
        index.all().forEach { row ->
            if (row.dirDoc.isNotBlank()) {
                built.books[row.novelId] = row.dirDoc
                if (row.textDoc.isNotBlank()) built.texts[row.novelId] = row.textDoc
                val children = java.util.concurrent.ConcurrentHashMap<String, String>()
                if (row.textDoc.isNotBlank()) children["text.json"] = row.textDoc
                if (row.coverDoc.isNotBlank()) children["cover.jpg"] = row.coverDoc
                if (row.imagesDoc.isNotBlank()) children["images"] = row.imagesDoc
                if (children.isNotEmpty()) built.children[row.dirDoc] = children
            }
        }
        bookIndex = if (built.books.isEmpty()) null else built
    }

    fun syncDisk() {
        val treeUri = settings.downloadDirUri
        if (treeUri.isBlank() || !enabled()) return
        runCatching {
            val tree = Uri.parse(treeUri)
            val resolver = context.contentResolver
            if (!permitted(resolver, tree)) return@runCatching
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            val found = mutableListOf<Pair<Long, Map<String, String>>>()
            scanBooks(resolver, tree, rootId, "", 0, found)
            val known = HashMap<Long, SafRow>()
            index.all().forEach { known[it.novelId] = it }
            found.forEach { (novel, children) ->
                val dirDoc = children["dir_doc"] ?: return@forEach
                val textDoc = children["text.json"] ?: ""
                val coverDoc = children.entries.firstOrNull { it.key.startsWith("cover.") }?.value ?: ""
                val imagesDoc = children["images"] ?: ""
                val previous = known[novel]
                if (previous != null && previous.dirDoc == dirDoc && previous.textDoc == textDoc &&
                    previous.coverDoc == coverDoc && previous.imagesDoc == imagesDoc
                ) {
                    return@forEach
                }
                index.put(
                    SafRow(
                        novelId = novel,
                        folder = children["folder"] ?: "",
                        dirDoc = dirDoc,
                        textDoc = textDoc,
                        coverDoc = coverDoc,
                        imagesDoc = imagesDoc,
                        checkedAt = System.currentTimeMillis(),
                    ),
                )
            }
            val alive = found.map { it.first }.toSet()
            known.keys.filter { it !in alive }.forEach { index.remove(it) }
        }.onFailure { Logx.w("SafArchive", "刷新下载索引失败：${it.message ?: it.javaClass.simpleName}") }
        bookIndex = null
        loadIndex()
    }

    private fun scanBooks(
        resolver: ContentResolver,
        tree: Uri,
        parentId: String,
        parentName: String,
        depth: Int,
        out: MutableList<Pair<Long, Map<String, String>>>,
    ) {
        val children = childMap(resolver, tree, parentId)
        if (children.containsKey("text.json")) {
            val novel = parentName.substringAfterLast('-').toLongOrNull() ?: return
            out.add(novel to (children + mapOf("dir_doc" to parentId, "folder" to parentName)))
            return
        }
        if (depth >= 3) return
        listEntries(resolver, tree, parentId).filter { it.dir }.forEach { entry ->
            scanBooks(resolver, tree, entry.id, entry.name, depth + 1, out)
        }
    }

    private fun ensureIndex(): BookIndex? {
        val treeUri = settings.downloadDirUri
        if (treeUri.isBlank()) return null
        bookIndex?.let { if (it.tree == treeUri) return it }
        loadIndex()
        return bookIndex?.takeIf { it.tree == treeUri }
    }

    private fun childMap(resolver: ContentResolver, tree: Uri, parentId: String): Map<String, String> {
        val treeUri = tree.toString()
        bookIndex?.let { idx ->
            if (idx.tree == treeUri) idx.children[parentId]?.let { return it }
        }
        val map = runCatching {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
            resolver.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                val result = HashMap<String, String>()
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1) ?: continue
                    result[name] = cursor.getString(0)
                }
                result
            } ?: emptyMap()
        }.getOrDefault(emptyMap())
        val idx = bookIndex?.takeIf { it.tree == treeUri } ?: BookIndex(treeUri).also { bookIndex = it }
        idx.children[parentId] = map
        return map
    }

    private fun resolveCoverUri(novelId: Long, treeUri: String): Uri? {
        return runCatching {
            val tree = Uri.parse(treeUri)
            val resolver = context.contentResolver
            val bookId = ensureIndex()?.books?.get(novelId) ?: return null
            val children = childMap(resolver, tree, bookId)
            // 优先用写死的 cover.jpg / cover.png；老目录里可能是 cover.webp 之类的历史名字，仍兼容。
            val id = coverIdOf(children) ?: return null
            DocumentsContract.buildDocumentUriUsingTree(tree, id)
        }.getOrNull()
    }

    /**
     * 封面只留一个确定的名字（cover.png / cover.jpg）：先删掉另一种扩展名的残留，再写新的。
     * 以前 PNG 重下会留下旧 cover.jpg，读的时候从 HashMap 里随机挑一个。
     */
    private fun writeCover(resolver: ContentResolver, tree: Uri, bookId: String, bytes: ByteArray, ext: String): Boolean {
        val name = "cover.$ext"
        runCatching {
            for (other in COVER_VARIANTS) {
                if (other == name) continue
                findChild(resolver, tree, bookId, other)?.let { DocumentsContract.deleteDocument(resolver, it) }
            }
        }
        return write(resolver, tree, bookId, name, bytes, "image/*")
    }

    suspend fun archive(entry: DownloadEntry, text: NovelText, fetch: suspend (String) -> ByteArray?): Boolean {
        val treeUri = settings.downloadDirUri
        if (treeUri.isBlank()) return false
        return runCatching {
            val tree = Uri.parse(treeUri)
            val resolver = context.contentResolver
            if (!permitted(resolver, tree)) {
                Logx.w("SafArchive", "下载目录授权失效，无法归档")
                return@runCatching false
            }
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            val bookId = ensurePath(resolver, tree, rootId, entry) ?: return@runCatching false
            // write() 的返回值原来被丢掉，text.json 写失败也算"归档成功"，
            // 行被标成 done，读者点进去却是空章节。
            if (!write(resolver, tree, bookId, "meta.json", metaJson(entry).toByteArray(), "application/json")) {
                return@runCatching false
            }
            if (!write(resolver, tree, bookId, "text.json", text.toJson().toByteArray(), "application/json")) {
                return@runCatching false
            }
            entry.cover.takeIf { it.isNotBlank() }?.let { cover ->
                val bytes = fetch(cover)
                if (bytes != null) {
                    val ext = if (bytes.startsWithPng()) "png" else "jpg"
                    writeCover(resolver, tree, bookId, bytes, ext)
                }
            }
            val imageDir = ensureDir(resolver, tree, bookId, "images") ?: return@runCatching false
            val imageId = DocumentsContract.getDocumentId(imageDir)
            val existing = childNames(resolver, tree, imageId)
            imageUrls(text).forEach { url ->
                val hashed = ImageStore.hash(url)
                if (existing.any { it.substringBeforeLast('.') == hashed }) return@forEach
                val bytes = fetch(url) ?: return@forEach
                write(resolver, tree, imageId, imageName(url, bytes), bytes, "image/*")
            }
            index.put(
                SafRow(
                    novelId = entry.novelId,
                    folder = folderName(entry),
                    dirDoc = bookId,
                    textDoc = childMap(resolver, tree, bookId)["text.json"] ?: "",
                    // 过去用 entries.firstOrNull { startsWith("cover.") } 从 HashMap 里挑，
                    // PNG 重下之后旧 cover.jpg 还在，挑中哪个是随机的。现在写之前先清干净。
                    coverDoc = childMap(resolver, tree, bookId).let { coverIdOf(it) } ?: "",
                    imagesDoc = imageId,
                    checkedAt = System.currentTimeMillis(),
                ),
            )
            bookIndex = null
            coverCache.remove(entry.novelId)
            true
        }.onFailure { Logx.w("SafArchive", "写入下载目录失败：${it.message ?: it.javaClass.simpleName}") }
            .getOrDefault(false)
    }

    /** 封面在子项里的文档 id：先认写死的名字，再兼容历史遗留的其他 `cover.*`。 */
    private fun coverIdOf(children: Map<String, String>): String? =
        children[COVER_JPEG] ?: children[COVER_PNG]
        ?: children.entries.firstOrNull { it.key.startsWith("cover.") }?.value

    private fun bookDirId(resolver: ContentResolver, tree: Uri, novelId: Long): String? =
        ensureIndex()?.books?.get(novelId)

    private fun childNames(resolver: ContentResolver, tree: Uri, parentId: String): List<String> {
        if (parentId.isBlank()) return emptyList()
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        return runCatching {
            resolver.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                val names = mutableListOf<String>()
                while (cursor.moveToNext()) cursor.getString(1)?.let { names.add(it) }
                names
            } ?: emptyList()
        }.getOrDefault(emptyList())
    }

    private fun permitted(resolver: ContentResolver, tree: Uri): Boolean =
        runCatching { resolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission } }
            .getOrDefault(false)

    private fun ensurePath(resolver: ContentResolver, tree: Uri, rootId: String, entry: DownloadEntry): String? {
        var parentId = rootId
        for (name in pathSegments(entry)) {
            val dir = ensureDir(resolver, tree, parentId, name) ?: return null
            parentId = DocumentsContract.getDocumentId(dir)
        }
        return parentId.ifBlank { null }
    }

    private fun segment(raw: String, fallback: String): String {
        val cleaned = raw.replace(Regex("""[/\\:*?"<>|\u0000-\u001f]"""), "_")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(40)
            // 先截断再去头尾的点/空白：reverse 之后截断可能重新切出一个尾部的 ".",
            // 而 provider 会把它规范化掉，ensureNamed 就说"名字没精确命中"并删除刚建的文件，
            // 于是一本长标题永远归档失败。
            .replace(Regex("""^[.\s]+"""), "")
            .replace(Regex("""\.+${'$'}"""), "")
            .trim()
        return cleaned.ifBlank { fallback }
    }

    private fun pathSegments(entry: DownloadEntry): List<String> {
        val author = segment(entry.authorName, "未知作者")
        val series = if (entry.seriesId > 0L) {
            segment(entry.seriesTitle.ifBlank { entry.title }, "系列") + "-" + entry.seriesId
        } else {
            null
        }
        val book = segment(entry.title, "novel") + "-" + entry.novelId
        return listOfNotNull(author, series, book)
    }

    private fun folderName(entry: DownloadEntry): String = pathSegments(entry).last()

    private fun metaJson(entry: DownloadEntry): String {
        val base = runCatching { meta.raw(entry.novelId)?.let(::JSONObject) }.getOrNull() ?: JSONObject()
        return JSONObject()
            .apply {
                base.keys().forEach { key -> put(key, base.get(key)) }
                put("novelId", entry.novelId)
                put("chapterIndex", entry.chapterIndex)
                put("seriesId", entry.seriesId)
                put("seriesTitle", entry.seriesTitle)
                put("cover", entry.cover)
                put("archivedAt", System.currentTimeMillis())
            }
            .toString(2)
    }

    private fun imageUrls(text: NovelText): List<String> {
        val urls = mutableListOf<String>()
        text.images.values.forEach { entry ->
            val url = entry["original"] ?: entry["large"] ?: entry["medium"] ?: entry["thumb"]
            if (!url.isNullOrBlank()) urls.add(url)
        }
        return urls.distinct()
    }

    private fun imageName(url: String, bytes: ByteArray): String {
        val ext = when {
            url.endsWith(".png") || bytes.startsWithPng() -> "png"
            url.endsWith(".gif") -> "gif"
            else -> "jpg"
        }
        return "${ImageStore.hash(url)}.$ext"
    }

    private fun ByteArray.startsWithPng(): Boolean =
        size >= 3 && this[0] == 0x89.toByte() && this[1] == 0x50.toByte() && this[2] == 0x4E.toByte()

    private fun ensureDir(resolver: ContentResolver, tree: Uri, parentId: String, name: String): Uri? =
        ensureNamed(resolver, tree, parentId, name, DocumentsContract.Document.MIME_TYPE_DIR)

    private fun write(resolver: ContentResolver, tree: Uri, parentId: String, name: String, bytes: ByteArray, mime: String): Boolean {
        val uri = ensureNamed(resolver, tree, parentId, name, mime) ?: return false
        val ok = runCatching {
            resolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } != null
        }.getOrElse {
            runCatching { resolver.openOutputStream(uri, "w")?.use { it.write(bytes) } != null }.getOrDefault(false)
        }
        if (ok) invalidateCoverCache()
        return ok
    }

    private fun ensureNamed(resolver: ContentResolver, tree: Uri, parentId: String, name: String, mime: String): Uri? {
        findChild(resolver, tree, parentId, name)?.let { exact ->
            if (displayName(resolver, tree, exact) == name) return exact
        }
        findLooseChild(resolver, tree, parentId, name)?.let { loose ->
            val id = DocumentsContract.getDocumentId(loose)
            if (renameTo(resolver, tree, id, name) && displayName(resolver, tree, loose) == name) return loose
        }
        val created = runCatching {
            DocumentsContract.createDocument(
                resolver,
                DocumentsContract.buildDocumentUriUsingTree(tree, parentId),
                mime,
                name,
            )
        }.getOrNull() ?: return null
        if (displayName(resolver, tree, created) == name) return created
        val createdId = DocumentsContract.getDocumentId(created)
        if (renameTo(resolver, tree, createdId, name) && displayName(resolver, tree, created) == name) return created
        runCatching { DocumentsContract.deleteDocument(resolver, created) }
        Logx.w("SafArchive", "目录名未精确命中：$name")
        return null
    }

    private fun displayName(resolver: ContentResolver, tree: Uri, uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()

    private fun renameTo(resolver: ContentResolver, tree: Uri, docId: String, name: String): Boolean = runCatching {
        DocumentsContract.renameDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, docId), name) != null
    }.getOrDefault(false)

    private fun findChild(resolver: ContentResolver, tree: Uri, parentId: String, name: String): Uri? =
        runCatching {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
            resolver.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == name) {
                        return@use DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0))
                    }
                }
                null
            }
        }.getOrNull()

    private fun findLooseChild(resolver: ContentResolver, tree: Uri, parentId: String, name: String): Uri? =
        runCatching {
            val target = normalizeDirName(name)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
            resolver.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val shown = cursor.getString(1) ?: continue
                    if (normalizeDirName(shown) == target) {
                        return@use DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0))
                    }
                }
                null
            }
        }.getOrNull()

    private fun normalizeDirName(raw: String): String =
        raw.replace(Regex("""\s*[（(]\d+[）)]${'$'}"""), "").trim()

    private data class Entry(val name: String, val id: String, val dir: Boolean)

    private fun listEntries(resolver: ContentResolver, tree: Uri, parentId: String): List<Entry> =
        runCatching {
            val items = mutableListOf<Entry>()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
            resolver.query(
                children,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                ),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1) ?: continue
                    val mime = cursor.getString(2)
                    items.add(Entry(name, cursor.getString(0) ?: "", mime == DocumentsContract.Document.MIME_TYPE_DIR))
                }
            }
            items
        }.getOrDefault(emptyList())

    private fun copyTree(resolver: ContentResolver, tree: Uri, sourceParent: String, targetParent: String): Boolean {
        var ok = true
        listEntries(resolver, tree, sourceParent).forEach { entry ->
            if (entry.dir) {
                val created = ensureDir(resolver, tree, targetParent, entry.name)
                if (created == null) {
                    ok = false
                } else {
                    ok = copyTree(resolver, tree, entry.id, DocumentsContract.getDocumentId(created)) && ok
                }
            } else {
                val bytes = runCatching {
                    resolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, entry.id))?.use { it.readBytes() }
                }.getOrNull()
                if (bytes == null || !write(resolver, tree, targetParent, entry.name, bytes, "application/octet-stream")) ok = false
            }
        }
        return ok
    }

    fun dedupeDirs(): Int {
        val treeUri = settings.downloadDirUri
        if (treeUri.isBlank() || !enabled()) return 0
        return runCatching {
            val tree = Uri.parse(treeUri)
            val resolver = context.contentResolver
            if (!permitted(resolver, tree)) return@runCatching 0
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            val removed = dedupeLevel(resolver, tree, rootId, 0)
            if (removed > 0) Logx.i("SafArchive", "清理重复目录 $removed 个")
            removed
        }.onFailure { Logx.w("SafArchive", "清理重复目录失败：${it.message ?: it.javaClass.simpleName}") }
            .getOrDefault(0)
    }

    private fun dedupeLevel(resolver: ContentResolver, tree: Uri, parentId: String, depth: Int): Int {
        if (depth >= 3) return 0
        var removed = 0
        val groups = listEntries(resolver, tree, parentId)
            .filter { it.dir }
            .groupBy { normalizeDirName(it.name) }
        for ((_, list) in groups) {
            if (list.size < 2) {
                list.firstOrNull()?.let { removed += dedupeLevel(resolver, tree, it.id, depth + 1) }
                continue
            }
            val keeper = list.firstOrNull { it.name == normalizeDirName(it.name) } ?: list.first()
            list.filter { it.id != keeper.id }.forEach { duplicate ->
                val dupUri = DocumentsContract.buildDocumentUriUsingTree(tree, duplicate.id)
                var allMoved = true
                var moved = 0
                listEntries(resolver, tree, duplicate.id).forEach { child ->
                    val ok = runCatching {
                        DocumentsContract.moveDocument(
                            resolver,
                            DocumentsContract.buildDocumentUriUsingTree(tree, child.id),
                            dupUri,
                            DocumentsContract.buildDocumentUriUsingTree(tree, keeper.id),
                        ) != null
                    }.getOrDefault(false)
                    if (ok) moved++ else allMoved = false
                }
                // 原来不管 moveDocument 成功与否都 deleteDocument(dupUri)：一次跨父目录改名失败
                // 就会把重复目录里剩下的内容一起删掉，而这段代码每次启动都无人值守地跑。
                if (!allMoved || listEntries(resolver, tree, duplicate.id).isNotEmpty()) {
                    Logx.w("SafArchive", "目录重名：${duplicate.name} 只迁走 $moved 项，保留原目录不删")
                    return@forEach
                }
                if (runCatching { DocumentsContract.deleteDocument(resolver, dupUri) }.isSuccess) removed++
                Logx.w("SafArchive", "目录重名：${duplicate.name} 已并入 ${keeper.name}")
            }
            removed += dedupeLevel(resolver, tree, keeper.id, depth + 1)
        }
        return removed
    }
}
