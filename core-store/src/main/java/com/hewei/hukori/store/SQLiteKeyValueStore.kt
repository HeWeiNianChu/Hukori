package com.hewei.hukori.store

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** System SQLite; key is a clustered index and value is never read for unrelated records. */
class SQLiteKeyValueStore(directory: File) : KeyValueStore {
    override val engine = "sqlite-wal-full"
    private val lock = ReentrantReadWriteLock()
    private val database: SQLiteDatabase
    init {
        check(directory.isDirectory || directory.mkdirs())
        database = SQLiteDatabase.openDatabase(File(directory,"store.db").path,null,
            SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            { throw SQLiteDatabaseCorruptException("Store corrupt; retained for explicit recovery") })
        try {
        check(!database.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='cards'",null).use{it.moveToFirst()}){"relational_store_requires_relational_adapter"}
        database.enableWriteAheadLogging()
        database.execSQL("PRAGMA synchronous=FULL")
        database.execSQL("CREATE TABLE IF NOT EXISTS kv (key TEXT PRIMARY KEY COLLATE BINARY, value BLOB NOT NULL) WITHOUT ROWID")
        } catch(e:Exception) { database.close();throw e }
    }
    private inner class Tx : KeyValueStore.Writer {
        override fun get(key: String) = database.rawQuery("SELECT value FROM kv WHERE key=?",arrayOf(key)).use { if(it.moveToFirst()) it.getBlob(0) else null }
        override fun getMany(keys:List<String>):Map<String,ByteArray> {
            if(keys.isEmpty())return emptyMap()
            require(keys.size<=200)
            return database.rawQuery("SELECT key,value FROM kv WHERE key IN (${keys.joinToString(","){"?"}})",keys.toTypedArray()).use { c ->
                buildMap { while(c.moveToNext())put(c.getString(0),c.getBlob(1)) }
            }
        }
        override fun sizes(keys:List<String>):Map<String,Int> {
            if(keys.isEmpty())return emptyMap()
            require(keys.size<=200)
            return database.rawQuery("SELECT key,length(value) FROM kv WHERE key IN (${keys.joinToString(","){"?"}})",keys.toTypedArray()).use { c->
                buildMap {while(c.moveToNext())put(c.getString(0),c.getInt(1))}
            }
        }
        override fun scanSizes(prefix:String,after:String,limit:Int)=database.rawQuery(
            "SELECT key,length(value) FROM kv WHERE key${if(after>=prefix) ">" else ">="}? AND key<? ORDER BY key LIMIT ?",
            arrayOf(maxOf(prefix,after),prefix+'\uffff',limit.toString())).use {c->buildList{while(c.moveToNext())add(c.getString(0) to c.getInt(1))}}
        override fun scan(prefix: String, after: String, limit: Int) = database.rawQuery(
            "SELECT key,value FROM kv WHERE key${if(after>=prefix) ">" else ">="}? AND key<? ORDER BY key LIMIT ?",
            arrayOf(maxOf(prefix,after),prefix+'\uffff',limit.toString())).use { c -> buildList { while(c.moveToNext()) add(c.getString(0) to c.getBlob(1)) } }
        override fun put(key: String, value: ByteArray) { database.execSQL("INSERT OR REPLACE INTO kv(key,value) VALUES (?,?)",arrayOf(key,value)) }
        override fun delete(key: String) { database.execSQL("DELETE FROM kv WHERE key=?",arrayOf(key)) }
    }
    override fun <T> read(block: (KeyValueStore.Reader)->T): T = lock.read { block(Tx()) }
    override fun <T> write(block: (KeyValueStore.Writer)->T): T = lock.write {
        database.beginTransactionNonExclusive()
        try { val result=block(Tx()); database.setTransactionSuccessful(); result }
        finally { database.endTransaction() }
    }
    override fun verifyIntegrity() = lock.read {
        check(database.rawQuery("PRAGMA quick_check",null).use { it.moveToFirst() && it.getString(0)=="ok" }) { "integrity_check_failed" }
    }
    override fun close() = lock.write { database.close() }
}
