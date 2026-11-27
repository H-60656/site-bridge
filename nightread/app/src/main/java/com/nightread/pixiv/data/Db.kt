package com.nightread.pixiv.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.nightread.pixiv.core.Logx

class Db(context: Context) : SQLiteOpenHelper(context, NAME, null, VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE history (
                novel_id INTEGER PRIMARY KEY,
                title TEXT NOT NULL,
                cover TEXT,
                author TEXT,
                author_id INTEGER DEFAULT 0,
                series_id INTEGER DEFAULT 0,
                series_title TEXT,
                chapter_index INTEGER DEFAULT 0,
                total_chapters INTEGER DEFAULT 0,
                progress REAL DEFAULT 0,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE shelf (
                novel_id INTEGER PRIMARY KEY,
                title TEXT NOT NULL,
                cover TEXT,
                author TEXT,
                author_id INTEGER DEFAULT 0,
                series_id INTEGER DEFAULT 0,
                series_title TEXT,
                chapter_index INTEGER DEFAULT 0,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE bookmarks (
                novel_id INTEGER PRIMARY KEY,
                title TEXT NOT NULL,
                cover TEXT,
                author TEXT,
                author_id INTEGER DEFAULT 0,
                series_id INTEGER DEFAULT 0,
                series_title TEXT,
                chapter_index INTEGER DEFAULT 0,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE downloads (
                novel_id INTEGER PRIMARY KEY,
                series_id INTEGER DEFAULT 0,
                series_title TEXT,
                title TEXT NOT NULL,
                chapter_index INTEGER DEFAULT 0,
                cover TEXT,
                author_id INTEGER DEFAULT 0,
                author_name TEXT,
                state TEXT DEFAULT 'done',
                error TEXT DEFAULT '',
                attempts INTEGER DEFAULT 0,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS saf_files (
                novel_id INTEGER PRIMARY KEY,
                folder TEXT,
                dir_doc TEXT,
                text_doc TEXT,
                cover_doc TEXT,
                images_doc TEXT,
                checked_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS author_works (
                novel_id INTEGER PRIMARY KEY,
                author_id INTEGER NOT NULL,
                author_name TEXT,
                title TEXT,
                series_id INTEGER DEFAULT 0,
                series_title TEXT,
                cover TEXT,
                chapter_index INTEGER DEFAULT 0,
                page_count INTEGER DEFAULT 0,
                create_date TEXT,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_author_works_author ON author_works(author_id)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS chapter_cache (
                novel_id INTEGER PRIMARY KEY,
                series_id INTEGER DEFAULT 0,
                chapter_index INTEGER DEFAULT 0,
                state TEXT NOT NULL DEFAULT 'cached',
                reason TEXT DEFAULT '',
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_chapter_cache_series ON chapter_cache(series_id, state)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS offline_images (
                url_hash TEXT NOT NULL,
                novel_id INTEGER NOT NULL,
                PRIMARY KEY(url_hash, novel_id)
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE downloads ADD COLUMN state TEXT DEFAULT 'done'")
            db.execSQL("ALTER TABLE downloads ADD COLUMN error TEXT DEFAULT ''")
            db.execSQL("ALTER TABLE downloads ADD COLUMN attempts INTEGER DEFAULT 0")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS offline_images (
                    url_hash TEXT NOT NULL,
                    novel_id INTEGER NOT NULL,
                    PRIMARY KEY(url_hash, novel_id)
                )
                """.trimIndent(),
            )
        }
        if (oldVersion < 3) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS shelf (
                    novel_id INTEGER PRIMARY KEY,
                    title TEXT NOT NULL,
                    cover TEXT,
                    author TEXT,
                    updated_at INTEGER NOT NULL
                )
                """.trimIndent(),
            )
        }
        if (oldVersion < 9) {
            addColumnIfMissing(db, "shelf", "chapter_index", "INTEGER DEFAULT 0")
            addColumnIfMissing(db, "bookmarks", "chapter_index", "INTEGER DEFAULT 0")
        }
        if (oldVersion < 8) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS author_works (
                    novel_id INTEGER PRIMARY KEY,
                    author_id INTEGER NOT NULL,
                    author_name TEXT,
                    title TEXT,
                    series_id INTEGER DEFAULT 0,
                    series_title TEXT,
                    cover TEXT,
                    chapter_index INTEGER DEFAULT 0,
                    page_count INTEGER DEFAULT 0,
                    create_date TEXT,
                    updated_at INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_author_works_author ON author_works(author_id)")
        }
        if (oldVersion < 7) {
            addColumnIfMissing(db, "history", "author_id", "INTEGER DEFAULT 0")
            addColumnIfMissing(db, "shelf", "author_id", "INTEGER DEFAULT 0")
            addColumnIfMissing(db, "bookmarks", "author_id", "INTEGER DEFAULT 0")
        }
        if (oldVersion < 6) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS saf_files (
                    novel_id INTEGER PRIMARY KEY,
                    folder TEXT,
                    dir_doc TEXT,
                    text_doc TEXT,
                    cover_doc TEXT,
                    images_doc TEXT,
                    checked_at INTEGER NOT NULL
                )
                """.trimIndent(),
            )
        }
        if (oldVersion < 5) {
            addColumnIfMissing(db, "downloads", "author_id", "INTEGER DEFAULT 0")
            addColumnIfMissing(db, "downloads", "author_name", "TEXT")
        }
        if (oldVersion < 4) {
            addColumnIfMissing(db, "shelf", "series_id", "INTEGER DEFAULT 0")
            addColumnIfMissing(db, "shelf", "series_title", "TEXT")
            addColumnIfMissing(db, "bookmarks", "series_id", "INTEGER DEFAULT 0")
            addColumnIfMissing(db, "bookmarks", "series_title", "TEXT")
            addColumnIfMissing(db, "history", "series_id", "INTEGER DEFAULT 0")
            addColumnIfMissing(db, "history", "series_title", "TEXT")
        }
        if (oldVersion < 10) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS chapter_cache (
                    novel_id INTEGER PRIMARY KEY,
                    series_id INTEGER DEFAULT 0,
                    chapter_index INTEGER DEFAULT 0,
                    state TEXT NOT NULL DEFAULT 'cached',
                    reason TEXT DEFAULT '',
                    updated_at INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_chapter_cache_series ON chapter_cache(series_id, state)")
            db.execSQL(
                """
                INSERT OR IGNORE INTO chapter_cache (novel_id,series_id,chapter_index,state,reason,updated_at)
                SELECT novel_id,series_id,chapter_index,'cached','',updated_at FROM downloads WHERE state='done'
                """.trimIndent(),
            )
        }
    }

    private fun addColumnIfMissing(db: SQLiteDatabase, table: String, column: String, type: String) {
        // 探测失败时原来当"列已存在"处理（getOrDefault(true)），于是 ALTER 被跳过、
        // 库停在 VERSION 9 却缺列，之后每次读写这一列都抛 no such column 且无从恢复。
        // 宁可多试一次 ALTER（失败会被 runCatching 吞掉并记日志），也不能默认跳过。
        val exists = runCatching {
            db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
                var found = false
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == column) {
                        found = true
                        break
                    }
                }
                found
            }
        }.onFailure { Logx.w("Db", "探测列失败 $table.$column：${it.message}") }.getOrDefault(false)
        if (exists) return
        runCatching { db.execSQL("ALTER TABLE $table ADD COLUMN $column $type") }
            .onFailure { Logx.w("Db", "补列失败 $table.$column：${it.message}") }
    }

    companion object {
        private const val NAME = "nightread.db"
        private const val VERSION = 10
    }
}
