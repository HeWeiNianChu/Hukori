package com.hewei.hukori.hook

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteQueryBuilder
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Only a private in-memory DB and the local ContentProvider bridge; no registered provider,
 * ContentResolver call, service lookup or real message data. Run by the owned ART probe. */
class HukoriSmsProviderLimitArtTest {
    private class LegacyProvider(val db: SQLiteDatabase): ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
            SQLiteQueryBuilder().apply { tables="sms" }.query(db,projection,selection,selectionArgs,null,null,sortOrder)
        override fun insert(uri: Uri,values: ContentValues?): Uri = error("fixture forbids writes through provider")
        override fun delete(uri: Uri,selection: String?,selectionArgs: Array<out String>?): Int = error("fixture forbids delete")
        override fun update(uri: Uri,values: ContentValues?,selection: String?,selectionArgs: Array<out String>?): Int = error("fixture forbids update")
    }
    private fun art() = assumeTrue("Android SQLite fixture",System.getProperty("java.vm.name").orEmpty().contains("Dalvik"))
    @Test fun reviewedLegacySortLimitsRowsAtSQLiteAndRetainsTheSentinel() {
        art()
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE sms (_id INTEGER PRIMARY KEY,date INTEGER,sim_id INTEGER DEFAULT 0,body TEXT)")
            db.beginTransaction()
            try { repeat(1200) { index -> db.execSQL("INSERT INTO sms (_id,date,sim_id,body) VALUES(?,?,?,?)",arrayOf<Any>(index,index/2,7,"owned-$index")) };db.setTransactionSuccessful() }
            finally { db.endTransaction() }
            val provider=LegacyProvider(db)
            val plan=HukoriSmsProviderContracts.Prepared(HukoriSmsProviderContracts.Profile.NORMALIZED_SIM,true)
            val args=Bundle().apply {
                putInt(ContentResolver.QUERY_ARG_LIMIT,3)
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION,"sim_id = ?")
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,arrayOf("7"))
                putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER,plan.sortOrder(2))
            }
            provider.query(Uri.parse("content://sms"),arrayOf("_id","sim_id AS sub_id"),args,CancellationSignal())!!.use { cursor ->
                assertEquals(3,cursor.count)
                assertTrue(cursor.moveToNext());assertEquals(1199,cursor.getInt(0));assertEquals(7,cursor.getInt(1))
                assertTrue(cursor.moveToNext());assertEquals(1198,cursor.getInt(0))
                assertTrue(cursor.moveToNext());assertEquals(1197,cursor.getInt(0))
                assertFalse(cursor.moveToNext())
            }
            // The inherited legacy bridge ignores the structured limit; retain evidence
            // of that behavior so the client cap is never described as a server bound.
            args.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER,"date DESC, _id DESC")
            provider.query(Uri.parse("content://sms"),arrayOf("_id"),args,CancellationSignal())!!.use { assertEquals(1200,it.count) }
        }
    }
    @Test fun restoredRowWithoutSimIdentityIsNotRelabeledToTheCurrentSubscription() {
        art()
        SQLiteDatabase.create(null).use { db ->
            // Defaults from the retained MIUI createSmsTables statement.
            db.execSQL("CREATE TABLE sms (_id INTEGER PRIMARY KEY,sim_id INTEGER DEFAULT 0,sub_id INTEGER DEFAULT -1,body TEXT)")
            db.execSQL("INSERT INTO sms (body) VALUES ('owned historical fixture')")
            db.rawQuery("SELECT sim_id AS sub_id FROM sms",null).use { assertTrue(it.moveToFirst());assertEquals(0,it.getInt(0)) }
            db.rawQuery("SELECT _id FROM sms WHERE sim_id = ?",arrayOf("7")).use { assertEquals(0,it.count) }
            val selection=HukoriSmsSubscriptionSelection(HukoriSmsProviderContracts.Profile.NORMALIZED_SIM,7,setOf(7,8))
            db.rawQuery("SELECT sim_id FROM sms WHERE ${selection.predicate}",selection.arguments.toTypedArray()).use {
                assertTrue(it.moveToFirst());assertFalse(selection.belongs(it.getInt(0)))
                // The production reader excludes this row and marks ControlPage incomplete.
            }
            val unknown=com.hewei.hukori.runtime.ControlPage(emptyList(),false,1)
            assertThrows(com.hewei.hukori.runtime.CapabilityUnavailable::class.java) { unknown.exists { true } }
        }
    }
}
