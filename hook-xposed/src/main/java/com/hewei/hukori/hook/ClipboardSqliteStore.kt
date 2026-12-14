package com.hewei.hukori.hook

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteStatement
import com.hewei.hukori.model.*
import java.io.File

/** Owned by one history writer. Corruption never deletes data or marks the rule store read-only. */
internal class ClipboardSqliteStore(directory: File) : GlobalClipboardPersistence {
    private val database: SQLiteDatabase
    private val supportsUpsert: Boolean
    val trigramAvailable: Boolean

    init {
        require(directory.isDirectory || directory.mkdirs()) { "clipboard_directory_unavailable" }
        check(directory.setReadable(false, false) && directory.setWritable(false, false) && directory.setExecutable(false, false))
        check(directory.setReadable(true, true) && directory.setWritable(true, true) && directory.setExecutable(true, true))
        database = SQLiteDatabase.openDatabase(File(directory, "clipboard.db").path, null,
            SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING,
            { throw SQLiteDatabaseCorruptException("clipboard_corrupt") })
        try {
            database.execSQL("PRAGMA synchronous=NORMAL")
            database.execSQL("PRAGMA temp_store=MEMORY")
            database.beginTransactionNonExclusive()
            check(database.version in 0..3) { "clipboard_schema_newer" }
            database.execSQL("CREATE TABLE IF NOT EXISTS clip_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            database.execSQL("""CREATE TABLE IF NOT EXISTS clip_entries (
                id TEXT PRIMARY KEY, seq INTEGER NOT NULL, pinned INTEGER NOT NULL,
                sort_key INTEGER NOT NULL, content_hash TEXT NOT NULL, source_package TEXT NOT NULL,
                updated_at INTEGER NOT NULL, text TEXT NOT NULL, body TEXT NOT NULL)""")
            if (database.version < 2) database.execSQL("ALTER TABLE clip_entries ADD COLUMN listing TEXT")
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_clip_order ON clip_entries(pinned DESC, sort_key DESC, seq DESC)")
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_clip_hash ON clip_entries(content_hash)")
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_clip_source ON clip_entries(source_package, updated_at DESC)")
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_clip_time ON clip_entries(updated_at DESC)")
            // Android's SQLite builds differ. Only advertise FTS after the actual tokenizer prepares.
            trigramAvailable = try {
                if (database.version < 3) database.execSQL("DROP TABLE IF EXISTS clip_fts")
                val exists = database.rawQuery("SELECT 1 FROM sqlite_master WHERE name='clip_fts'", null).use { it.moveToFirst() }
                database.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS clip_fts USING fts5(text, content='clip_entries', content_rowid='rowid', tokenize='trigram')")
                database.execSQL("""CREATE TRIGGER IF NOT EXISTS clip_fts_insert AFTER INSERT ON clip_entries BEGIN
                    INSERT INTO clip_fts(rowid, text) VALUES(new.rowid, new.text); END""")
                database.execSQL("""CREATE TRIGGER IF NOT EXISTS clip_fts_delete AFTER DELETE ON clip_entries BEGIN
                    INSERT INTO clip_fts(clip_fts, rowid, text) VALUES('delete', old.rowid, old.text); END""")
                database.execSQL("""CREATE TRIGGER IF NOT EXISTS clip_fts_update AFTER UPDATE ON clip_entries BEGIN
                    INSERT INTO clip_fts(clip_fts, rowid, text) VALUES('delete', old.rowid, old.text);
                    INSERT INTO clip_fts(rowid, text) VALUES(new.rowid, new.text); END""")
                if (!exists) database.execSQL("INSERT INTO clip_fts(clip_fts) VALUES('rebuild')")
                true
            } catch (failure: SQLiteException) {
                val message = failure.message.orEmpty()
                if ("no such module" !in message && "tokenizer" !in message) throw failure
                false
            }
            // Probe once, before any write. Never retry a partially executed batch as a legacy write.
            supportsUpsert = try {
                database.compileStatement(upsertSql(BATCH_ROWS)).close()
                true
            } catch (failure: SQLiteException) {
                if ("syntax error" !in failure.message.orEmpty()) throw failure
                false
            }
            database.version = 3
            database.setTransactionSuccessful()
            database.endTransaction()
        } catch (failure: Throwable) {
            if (database.inTransaction()) database.endTransaction()
            database.close()
            throw failure
        }
    }

    override fun load(id: String): GlobalClipboardEntry? = database.rawQuery(
        "SELECT body FROM clip_entries WHERE id=?", arrayOf(id)).use { cursor ->
        if (cursor.moveToFirst()) decode(cursor.getString(0)) else null
    }

    override fun listing(id: String): GlobalClipboardEntry? = database.rawQuery(
        "SELECT coalesce(listing, body), listing IS NULL FROM clip_entries WHERE id=?", arrayOf(id)).use { cursor ->
        if (!cursor.moveToFirst()) null
        else if (cursor.getInt(1) != 0) decode(cursor.getString(0)).listing()
        else decode(cursor.getString(0))
    }

    override fun imageMetadata(id: String): GlobalClipboardEntry? = listing(id)

    override fun textCandidates(patterns: List<String>, all: Boolean, exact: Boolean): Set<String> {
        require(patterns.isNotEmpty() && patterns.size <= 64)
        // FTS is a candidate filter only; the model still verifies case and full semantics.
        // Short/NUL-containing strings use instr/equality, avoiding trigram false negatives.
        val useTrigrams = trigramAvailable && !exact && patterns.all {
            it.codePointCount(0, it.length) >= 3 && '\u0000' !in it && it.none(Char::isSurrogate)
        }
        val expression: String
        val arguments: Array<String>
        if (useTrigrams) {
            expression = "SELECT id FROM clip_entries WHERE rowid IN (SELECT rowid FROM clip_fts WHERE clip_fts MATCH ?)"
            arguments = arrayOf(patterns.joinToString(if (all) " AND " else " OR ") {
                "\"" + it.replace("\"", "\"\"") + "\""
            })
        } else {
            val predicate = if (exact) "text = ? COLLATE BINARY" else "instr(text, ?) > 0"
            expression = "SELECT id FROM clip_entries WHERE " + patterns.joinToString(if (all) " AND " else " OR ") { predicate }
            arguments = patterns.toTypedArray()
        }
        return database.rawQuery(expression, arguments).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
    }

    override fun visit(consumer: (GlobalClipboardEntry) -> Unit) {
        database.rawQuery("SELECT body FROM clip_entries ORDER BY updated_at ASC, seq ASC", null).use { cursor ->
            while (cursor.moveToNext()) consumer(decode(cursor.getString(0)))
        }
    }

    private fun decode(body: String): GlobalClipboardEntry {
        require(body.length <= 1024 * 1024) { "clipboard_row_too_large" }
        DictionaryValues.checkJsonDepth(body)
        return Wire.json.decodeFromString(GlobalClipboardEntry.serializer(), body)
    }

    private fun meta(key: String): String? = database.rawQuery("SELECT value FROM clip_meta WHERE key=?", arrayOf(key)).use {
        if (it.moveToFirst()) it.getString(0) else null
    }
    override fun settings() = meta("settings")?.let { Wire.json.decodeFromString<GlobalClipboardSettings>(it) } ?: GlobalClipboardSettings()
    override fun generation() = meta("generation")?.toLong() ?: 0L
    override fun sequence() = meta("sequence")?.toLong() ?: 0L

    private companion object {
        const val BATCH_ROWS = 25
        const val BATCH_CHARS = 64 * 1024
        const val INSERT = """INSERT INTO clip_entries(seq,pinned,sort_key,content_hash,source_package,
            updated_at,text,body,listing,id) VALUES """
        const val VALUES = "(?,?,?,?,?,?,?,?,?,?)"
        const val UPDATE = """UPDATE clip_entries SET seq=?, pinned=?, sort_key=?, content_hash=?,
            source_package=?, updated_at=?, text=?, body=?, listing=? WHERE id=?"""
        const val CONFLICT = """ ON CONFLICT(id) DO UPDATE SET seq=excluded.seq, pinned=excluded.pinned,
            sort_key=excluded.sort_key, content_hash=excluded.content_hash, source_package=excluded.source_package,
            updated_at=excluded.updated_at, text=excluded.text, body=excluded.body, listing=excluded.listing"""

        fun upsertSql(size: Int) = INSERT + List(size) { VALUES }.joinToString(",") + CONFLICT
    }

    private class EncodedEntry(val row: GlobalClipboardEntry) {
        val body = Wire.json.encodeToString(GlobalClipboardEntry.serializer(), row)
        // NULL already means derive the listing from the body for migrated rows.
        val listing = if (row.text == row.preview && row.htmlText == null && row.items.isEmpty() &&
            row.images.isEmpty() && row.uri == null && row.mimeTypes.size <= 4) null
        else Wire.json.encodeToString(GlobalClipboardEntry.serializer(), row.copy(text = row.preview, htmlText = null,
            items = emptyList(), bodyComplete = false))

        fun bind(statement: SQLiteStatement, offset: Int = 0) = with(statement) {
            bindLong(offset + 1, row.seq)
            bindLong(offset + 2, if (row.pinned) 1L else 0L)
            bindLong(offset + 3, if (row.pinned) row.pinnedAt else row.updatedAt)
            bindString(offset + 4, row.contentHash)
            bindString(offset + 5, row.sourcePackage)
            bindLong(offset + 6, row.updatedAt)
            bindString(offset + 7, row.text)
            bindString(offset + 8, body)
            if (listing == null) bindNull(offset + 9) else bindString(offset + 9, listing)
            bindString(offset + 10, row.id)
        }
    }

    private fun writeEntries(rows: Collection<GlobalClipboardEntry>) {
        if (rows.isEmpty()) return
        if (!supportsUpsert) {
            // Preserve the rowid used by the external-content FTS triggers on older SQLite too.
            database.compileStatement(UPDATE).use { change ->
                database.compileStatement(INSERT + VALUES).use { add ->
                    for (row in rows) {
                        val entry = EncodedEntry(row)
                        entry.bind(change)
                        if (change.executeUpdateDelete() == 0) {
                            entry.bind(add)
                            check(add.executeInsert() != -1L)
                        }
                    }
                }
            }
            return
        }
        // Deduplication can supply lazy, full bodies. Never materialize the whole collection.
        val batch = ArrayList<EncodedEntry>(BATCH_ROWS)
        var chars = 0
        fun submit() {
            database.compileStatement(upsertSql(batch.size)).use { statement ->
                batch.forEachIndexed { index, entry -> entry.bind(statement, index * 10) }
                check(statement.executeUpdateDelete() == batch.size)
            }
            batch.clear()
            chars = 0
        }
        for (row in rows) {
            val entry = EncodedEntry(row)
            val size = entry.body.length + entry.listing.orEmpty().length + row.text.length
            if (batch.isNotEmpty() && chars + size > BATCH_CHARS) submit()
            batch.add(entry)
            chars += size
            if (batch.size == BATCH_ROWS || chars >= BATCH_CHARS) submit()
        }
        if (batch.isNotEmpty()) submit()
    }

    override fun commit(upserts: Collection<GlobalClipboardEntry>, deleted: Set<String>, settings: GlobalClipboardSettings,
        generation: Long, sequence: Long) {
        database.beginTransactionNonExclusive()
        try {
            deleted.forEach { id ->
                database.delete("clip_entries", "id=?", arrayOf(id))
            }
            writeEntries(upserts)
            mapOf("settings" to Wire.json.encodeToString(settings), "generation" to generation.toString(), "sequence" to sequence.toString()).forEach { (key, value) ->
                check(database.insertWithOnConflict("clip_meta", null, ContentValues().apply { put("key", key); put("value", value) },
                    SQLiteDatabase.CONFLICT_REPLACE) != -1L)
            }
            database.setTransactionSuccessful()
        } finally { database.endTransaction() }
    }

    override fun close() = database.close()
}
