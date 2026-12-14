package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ClipboardSqliteStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun row(id: String, text: String) = GlobalClipboardEntry(id = id, seq = 1,
        kind = GlobalClipboardEntryKind.TEXT, text = text, createdAt = 1)

    @Test fun diskSearchPreservesShortUnicodeQuotedAndAllSemantics() {
        ClipboardSqliteStore(temporary.newFolder()).use { store ->
            val rows = listOf(row("one", "Alpha needle"), row("two", "needle \"quoted\""),
                row("three", "中文字符"), row("four", "a\u0000b"))
            store.commit(rows, emptySet(), GlobalClipboardSettings(), 1, 1)
            assertEquals(setOf("one", "two"), store.textCandidates(listOf("needle"), false, false))
            assertEquals(setOf("two"), store.textCandidates(listOf("needle", "quoted"), true, false))
            assertEquals(setOf("three"), store.textCandidates(listOf("中文"), false, false))
            assertEquals(setOf("four"), store.textCandidates(listOf("a\u0000b"), false, true))
            assertEquals(rows[1], store.load("two"))
        }
    }

    @Test fun updatesDeletesAndReopenKeepTheSearchIndexConsistent() {
        val directory = temporary.newFolder()
        val original = row("one", "before needle")
        val updated = original.withText("after replacement", 2)
        ClipboardSqliteStore(directory).use { store ->
            store.commit(listOf(original, row("two", "other needle")), emptySet(), GlobalClipboardSettings(), 1, 1)
            store.commit(listOf(updated), setOf("two"), GlobalClipboardSettings(), 2, 2)
            assertEquals(emptySet<String>(), store.textCandidates(listOf("needle"), false, false))
            assertEquals(setOf("one"), store.textCandidates(listOf("replacement"), false, false))
        }
        ClipboardSqliteStore(directory).use { store ->
            assertEquals(updated, store.load("one"))
            assertEquals(setOf("one"), store.textCandidates(listOf("replacement"), false, false))
            assertEquals(2L, store.generation())
            store.commit(emptyList(), setOf("one"), GlobalClipboardSettings(), 3, 3)
            assertEquals(emptySet<String>(), store.textCandidates(listOf("replacement"), false, false))
        }
    }

    @Test fun versionOneMigratesWithoutLosingBodySettingsOrIdentity() {
        val directory = temporary.newFolder()
        val original = row("old", "migration needle")
        val path = java.io.File(directory, "clipboard.db").path
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(path, null).use { database ->
            database.execSQL("CREATE TABLE clip_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            database.execSQL("CREATE TABLE clip_entries (id TEXT PRIMARY KEY, seq INTEGER NOT NULL, pinned INTEGER NOT NULL, sort_key INTEGER NOT NULL, content_hash TEXT NOT NULL, source_package TEXT NOT NULL, updated_at INTEGER NOT NULL, text TEXT NOT NULL, body TEXT NOT NULL)")
            database.execSQL("INSERT INTO clip_entries VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)", arrayOf<Any>(
                original.id, original.seq, 0, original.updatedAt, original.contentHash, original.sourcePackage,
                original.updatedAt, original.text, Wire.json.encodeToString(original)))
            database.version = 1
        }
        ClipboardSqliteStore(directory).use { store ->
            assertEquals(original, store.load("old"))
            assertEquals(original.listing(), store.listing("old"))
            assertEquals(setOf("old"), store.textCandidates(listOf("needle"), false, false))
            store.commit(listOf(original.withText("changed", 3)), emptySet(), GlobalClipboardSettings(), 1, 1)
            assertEquals(emptySet<String>(), store.textCandidates(listOf("needle"), false, false))
        }
    }

    @Test fun pendingOverlayParticipatesInIndexedSearchBeforeItsFlush() {
        val store = ClipboardSqliteStore(temporary.newFolder())
        val rows = (1..600).map { row("entry-$it", "old-$it") }
        store.commit(rows, emptySet(), GlobalClipboardSettings(retentionLimit = 1000), 1, 1)
        GlobalClipboardHistory(store).use { history ->
            history.edit("entry-1", "needle", 2)
            history.add(row("new", "needle"))
            val result = history.search(GlobalClipboardMatcher(GlobalClipboardQuery(text = "needle")), GlobalClipboardScope.DEFAULT).toList()
            assertEquals(setOf("entry-1", "new"), result.map { it.id }.toSet())
        }
    }
}
