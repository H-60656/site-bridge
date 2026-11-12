package com.nightread.pixiv.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.nightread.pixiv.net.Novel

data class HistoryEntry(
    val novelId: Long,
    val title: String,
    val cover: String,
    val author: String,
    val seriesId: Long,
    val seriesTitle: String,
    val chapterIndex: Int,
    val totalChapters: Int,
    val progress: Float,
    val updatedAt: Long,
    val authorId: Long = 0L,
)

fun HistoryEntry.toNovel(): Novel = Novel(
    id = novelId,
    title = title,
    authorId = authorId,
    authorName = author,
    authorAvatar = "",
    caption = "",
    coverUrl = cover,
    tags = emptyList(),
    createDate = "",
    pageCount = 0,
    textLength = 0,
    bookmarkCount = 0,
    isBookmarked = false,
    seriesId = seriesId,
    seriesTitle = seriesTitle,
    xRestrict = 0,
    language = "",
    publishedAt = "",
)

class HistoryStore(private val db: Db) {

    fun recent(limit: Int = 60): List<HistoryEntry> {
        val result = mutableListOf<HistoryEntry>()
        db.readableDatabase.rawQuery(
            "SELECT novel_id,title,cover,author,series_id,series_title,chapter_index,total_chapters,progress,updated_at,author_id " +
                "FROM history ORDER BY updated_at DESC LIMIT $limit",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    HistoryEntry(
                        novelId = cursor.getLong(0),
                        title = cursor.getString(1) ?: "",
                        cover = cursor.getString(2) ?: "",
                        author = cursor.getString(3) ?: "",
                        seriesId = cursor.getLong(4),
                        seriesTitle = cursor.getString(5) ?: "",
                        chapterIndex = cursor.getInt(6),
                        totalChapters = cursor.getInt(7),
                        progress = cursor.getFloat(8),
                        updatedAt = cursor.getLong(9),
                        authorId = cursor.getLong(10),
                    ),
                )
            }
        }
        return result
    }

    fun progressOf(novelId: Long): Float {
        db.readableDatabase.rawQuery("SELECT progress FROM history WHERE novel_id=$novelId", null).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getFloat(0) else 0f
        }
    }

    /**
     * 一次取回所有非零进度：列表页原来在 item 组合里对每一行调用 progressOf()，
     * 每个 item 都是一次单独 rawQuery，滚动时主线程被 SQLite 拖住。
     */
    fun progressMap(): Map<Long, Float> {
        val result = HashMap<Long, Float>()
        db.readableDatabase.rawQuery("SELECT novel_id, progress FROM history WHERE progress > 0.01", null).use { cursor ->
            while (cursor.moveToNext()) result[cursor.getLong(0)] = cursor.getFloat(1)
        }
        return result
    }

    fun save(
        novel: Novel,
        chapterIndex: Int,
        totalChapters: Int,
        progress: Float,
        seriesTitle: String = novel.seriesTitle,
    ) {
        val values = ContentValues().apply {
            put("novel_id", novel.id)
            put("title", novel.title)
            put("cover", novel.coverUrl)
            put("author", novel.authorName)
            put("author_id", novel.authorId)
            put("series_id", novel.seriesId)
            put("series_title", seriesTitle)
            put("chapter_index", chapterIndex)
            put("total_chapters", totalChapters)
            put("progress", progress)
            put("updated_at", System.currentTimeMillis())
        }
        db.writableDatabase.insertWithOnConflict("history", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun restore(
        novelId: Long,
        title: String,
        cover: String,
        author: String,
        seriesId: Long,
        seriesTitle: String,
        chapterIndex: Int,
        totalChapters: Int,
        progress: Float,
        updatedAt: Long,
    ) {
        val values = ContentValues().apply {
            put("novel_id", novelId)
            put("title", title)
            put("cover", cover)
            put("author", author)
            put("series_id", seriesId)
            put("series_title", seriesTitle)
            put("chapter_index", chapterIndex)
            put("total_chapters", totalChapters)
            put("progress", progress)
            put("updated_at", updatedAt)
        }
        db.writableDatabase.insertWithOnConflict("history", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun updateAuthor(novelId: Long, authorId: Long, authorName: String) {
        val values = ContentValues().apply {
            put("author_id", authorId)
            put("author", authorName)
        }
        db.writableDatabase.update("history", values, "novel_id=?", arrayOf(novelId.toString()))
    }

    fun remove(novelId: Long) {
        db.writableDatabase.delete("history", "novel_id=?", arrayOf(novelId.toString()))
    }

    fun clear() {
        db.writableDatabase.delete("history", null, null)
    }

    fun count(): Int = countRows("history")

    private fun countRows(table: String): Int {
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }
}

class NovelListStore(private val db: Db, private val table: String) {

    fun all(): List<HistoryEntry> {
        val result = mutableListOf<HistoryEntry>()
        db.readableDatabase.rawQuery(
            "SELECT novel_id,title,cover,author,updated_at,series_id,series_title,author_id,chapter_index FROM $table ORDER BY updated_at DESC",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    HistoryEntry(
                        novelId = cursor.getLong(0),
                        title = cursor.getString(1) ?: "",
                        cover = cursor.getString(2) ?: "",
                        author = cursor.getString(3) ?: "",
                        seriesId = cursor.getLong(5),
                        seriesTitle = cursor.getString(6) ?: "",
                        chapterIndex = cursor.getInt(8),
                        totalChapters = 0,
                        progress = 0f,
                        updatedAt = cursor.getLong(4),
                        authorId = cursor.getLong(7),
                    ),
                )
            }
        }
        return result
    }

    fun contains(novelId: Long): Boolean =
        db.readableDatabase.rawQuery("SELECT 1 FROM $table WHERE novel_id=$novelId", null).use { it.moveToFirst() }

    fun add(novel: Novel, chapterIndex: Int = 0) {
        val values = ContentValues().apply {
            put("chapter_index", chapterIndex)
            put("novel_id", novel.id)
            put("title", novel.title)
            put("cover", novel.coverUrl)
            put("author", novel.authorName)
            put("author_id", novel.authorId)
            put("series_id", novel.seriesId)
            put("series_title", novel.seriesTitle)
            put("updated_at", System.currentTimeMillis())
        }
        db.writableDatabase.insertWithOnConflict("$table", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun restore(
        novelId: Long,
        title: String,
        cover: String,
        author: String,
        updatedAt: Long,
        seriesId: Long = 0L,
        seriesTitle: String = "",
        authorId: Long = 0L,
        chapterIndex: Int = 0,
    ) {
        val values = ContentValues().apply {
            put("novel_id", novelId)
            put("title", title)
            put("cover", cover)
            put("author", author)
            put("author_id", authorId)
            put("series_id", seriesId)
            put("series_title", seriesTitle)
            put("chapter_index", chapterIndex)
            put("updated_at", updatedAt)
        }
        db.writableDatabase.insertWithOnConflict("$table", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun updateAuthor(novelId: Long, authorId: Long, authorName: String) {
        val values = ContentValues().apply {
            put("author_id", authorId)
            put("author", authorName)
        }
        db.writableDatabase.update("$table", values, "novel_id=?", arrayOf(novelId.toString()))
    }

    fun remove(novelId: Long) {
        db.writableDatabase.delete("$table", "novel_id=?", arrayOf(novelId.toString()))
    }

    fun clear() {
        db.writableDatabase.delete("$table", null, null)
    }

    fun count(): Int {
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }
}

data class DownloadEntry(
    val novelId: Long,
    val seriesId: Long,
    val seriesTitle: String,
    val title: String,
    val chapterIndex: Int,
    val cover: String,
    val updatedAt: Long,
    val authorId: Long = 0L,
    val authorName: String = "",
    val state: String = "done",
    val error: String = "",
    val attempts: Int = 0,
)

data class SafRow(
    val novelId: Long,
    val folder: String,
    val dirDoc: String,
    val textDoc: String,
    val coverDoc: String,
    val imagesDoc: String,
    val checkedAt: Long,
)

class SafIndexStore(private val db: Db) {

    fun all(): List<SafRow> {
        val rows = mutableListOf<SafRow>()
        db.readableDatabase.rawQuery(
            "SELECT novel_id,folder,dir_doc,text_doc,cover_doc,images_doc,checked_at FROM saf_files",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                rows.add(
                    SafRow(
                        novelId = cursor.getLong(0),
                        folder = cursor.getString(1) ?: "",
                        dirDoc = cursor.getString(2) ?: "",
                        textDoc = cursor.getString(3) ?: "",
                        coverDoc = cursor.getString(4) ?: "",
                        imagesDoc = cursor.getString(5) ?: "",
                        checkedAt = cursor.getLong(6),
                    ),
                )
            }
        }
        return rows
    }

    fun put(row: SafRow) {
        val values = ContentValues().apply {
            put("novel_id", row.novelId)
            put("folder", row.folder)
            put("dir_doc", row.dirDoc)
            put("text_doc", row.textDoc)
            put("cover_doc", row.coverDoc)
            put("images_doc", row.imagesDoc)
            put("checked_at", row.checkedAt)
        }
        db.writableDatabase.insertWithOnConflict("saf_files", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun remove(novelId: Long) {
        db.writableDatabase.delete("saf_files", "novel_id=?", arrayOf(novelId.toString()))
    }

    fun clear() {
        db.writableDatabase.delete("saf_files", null, null)
    }
}

class DownloadStore(private val db: Db) {

    fun all(): List<DownloadEntry> {
        val result = mutableListOf<DownloadEntry>()
        db.readableDatabase.rawQuery(
            "SELECT novel_id,series_id,series_title,title,chapter_index,cover,updated_at,state,error,attempts,author_id,author_name FROM downloads " +
                "ORDER BY series_id DESC, chapter_index ASC",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    DownloadEntry(
                        novelId = cursor.getLong(0),
                        seriesId = cursor.getLong(1),
                        seriesTitle = cursor.getString(2) ?: "",
                        title = cursor.getString(3) ?: "",
                        chapterIndex = cursor.getInt(4),
                        cover = cursor.getString(5) ?: "",
                        updatedAt = cursor.getLong(6),
                        state = cursor.getString(7) ?: "done",
                        error = cursor.getString(8) ?: "",
                        attempts = cursor.getInt(9),
                        authorId = cursor.getLong(10),
                        authorName = cursor.getString(11) ?: "",
                    ),
                )
            }
        }
        return result
    }

    fun add(novel: Novel, chapterIndex: Int, state: String = "done") {
        val values = ContentValues().apply {
            put("state", state)
            put("error", "")
            put("attempts", 0)
            put("novel_id", novel.id)
            put("series_id", novel.seriesId)
            put("series_title", novel.seriesTitle)
            put("title", novel.title)
            put("chapter_index", chapterIndex)
            put("cover", novel.coverUrl)
            put("author_id", novel.authorId)
            put("author_name", novel.authorName)
            put("updated_at", System.currentTimeMillis())
        }
        db.writableDatabase.insertWithOnConflict("downloads", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun remove(novelId: Long) {
        db.writableDatabase.delete("downloads", "novel_id=?", arrayOf(novelId.toString()))
    }

    fun removeSeries(seriesId: Long) {
        if (seriesId <= 0) return
        db.writableDatabase.delete("downloads", "series_id=?", arrayOf(seriesId.toString()))
    }

    fun updateAuthor(novelId: Long, authorId: Long, authorName: String) {
        val values = ContentValues().apply {
            put("author_id", authorId)
            put("author_name", authorName)
        }
        db.writableDatabase.update("downloads", values, "novel_id=?", arrayOf(novelId.toString()))
    }

    fun removeAuthor(authorId: Long) {
        if (authorId <= 0) return
        db.writableDatabase.delete("downloads", "author_id=?", arrayOf(authorId.toString()))
    }

    fun contains(novelId: Long): Boolean =
        db.readableDatabase.rawQuery(
            "SELECT 1 FROM downloads WHERE novel_id=$novelId AND state='done'",
            null,
        ).use { it.moveToFirst() }

    fun done(): List<DownloadEntry> = all().filter { it.state == "done" }

    fun queue(): List<DownloadEntry> = all().filter {
        it.state == "pending" || it.state == "running" || it.state == "failed"
    }

    fun nextPending(): DownloadEntry? =
        // 只取 pending：把 running 也算进来的话，调用方 setState(running) 之后
        // 下一轮 nextPending() 还会再返回同一行，同一章被重复抓取/归档。
        all().firstOrNull { it.state == "pending" }

    fun setState(novelId: Long, state: String, error: String = "") {
        val values = ContentValues().apply {
            put("state", state)
            put("error", error)
            put("updated_at", System.currentTimeMillis())
        }
        db.writableDatabase.update("downloads", values, "novel_id=?", arrayOf(novelId.toString()))
    }

    fun requeue(novelId: Long) {
        val values = ContentValues().apply {
            put("state", "pending")
            put("error", "")
            put("attempts", 0)
            put("updated_at", System.currentTimeMillis())
        }
        db.writableDatabase.update("downloads", values, "novel_id=?", arrayOf(novelId.toString()))
    }

    fun bumpAttempts(novelId: Long): Int {
        val current = db.readableDatabase.rawQuery(
            "SELECT attempts FROM downloads WHERE novel_id=$novelId",
            null,
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        val values = ContentValues().apply { put("attempts", current + 1) }
        db.writableDatabase.update("downloads", values, "novel_id=?", arrayOf(novelId.toString()))
        return current + 1
    }

    fun clear() {
        db.writableDatabase.delete("downloads", null, null)
    }
}


class AuthorWorksStore(private val db: Db) {

    private val ttlMs = 24L * 3600L * 1000L

    fun save(authorId: Long, authorName: String, novels: List<com.nightread.pixiv.net.Novel>) {
        if (authorId <= 0L || novels.isEmpty()) return
        val now = System.currentTimeMillis()
        val values = ContentValues()
        db.writableDatabase.beginTransaction()
        runCatching {
            db.writableDatabase.delete("author_works", "author_id=?", arrayOf(authorId.toString()))
            novels.forEach { novel ->
                values.clear()
                values.put("novel_id", novel.id)
                values.put("author_id", authorId)
                values.put("author_name", novel.authorName.ifBlank { authorName })
                values.put("title", novel.title)
                values.put("series_id", novel.seriesId)
                values.put("series_title", novel.seriesTitle)
                values.put("cover", novel.coverUrl)
                values.put("page_count", novel.pageCount)
                values.put("create_date", novel.createDate)
                values.put("updated_at", now)
                db.writableDatabase.insertWithOnConflict("author_works", null, values, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.writableDatabase.setTransactionSuccessful()
        }
        runCatching { db.writableDatabase.endTransaction() }
    }

    fun list(authorId: Long): List<com.nightread.pixiv.net.Novel> = runCatching {
        db.readableDatabase.rawQuery(
            "SELECT novel_id, author_id, author_name, title, series_id, series_title, cover, page_count, create_date, updated_at" +
                " FROM author_works WHERE author_id=? ORDER BY create_date DESC",
            arrayOf(authorId.toString()),
        ).use { cursor ->
            val items = mutableListOf<com.nightread.pixiv.net.Novel>()
            while (cursor.moveToNext()) items.add(toNovel(cursor))
            items
        }
    }.getOrDefault(emptyList())

    fun updatedAt(authorId: Long): Long = runCatching {
        db.readableDatabase.rawQuery(
            "SELECT MAX(updated_at) FROM author_works WHERE author_id=?",
            arrayOf(authorId.toString()),
        ).use { if (it.moveToFirst()) it.getLong(0) else 0L }
    }.getOrDefault(0L)

    fun fresh(authorId: Long): Boolean = System.currentTimeMillis() - updatedAt(authorId) < ttlMs

    fun findByNovel(novelId: Long): com.nightread.pixiv.net.Novel? = runCatching {
        db.readableDatabase.rawQuery(
            "SELECT novel_id, author_id, author_name, title, series_id, series_title, cover, page_count, create_date, updated_at" +
                " FROM author_works WHERE novel_id=?",
            arrayOf(novelId.toString()),
        ).use { if (it.moveToFirst()) toNovel(it) else null }
    }.getOrNull()

    private fun toNovel(cursor: android.database.Cursor) = com.nightread.pixiv.net.Novel(
        id = cursor.getLong(0),
        title = cursor.getString(3) ?: "",
        authorId = cursor.getLong(1),
        authorName = cursor.getString(2) ?: "",
        authorAvatar = "",
        caption = "",
        coverUrl = cursor.getString(6) ?: "",
        tags = emptyList(),
        createDate = cursor.getString(8) ?: "",
        pageCount = cursor.getInt(7),
        textLength = 0,
        bookmarkCount = 0,
        isBookmarked = false,
        seriesId = cursor.getLong(4),
        seriesTitle = cursor.getString(5) ?: "",
        xRestrict = 0,
        language = "",
        publishedAt = "",
    )
}
