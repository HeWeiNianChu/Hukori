package com.hewei.hukori.store

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.os.Build
import com.hewei.hukori.store.proto.StoreProto as P
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.concurrent.withLock

/** A logical backup-compatible store with relational cards and compact secondary indexes. */
class RelationalRuleStore private constructor(private val sql:RelationalKeyValueStore,secrets:SecretCodec?,trackReplica:Boolean) : IndexedRuleStore(sql,secrets,compact=true,trackReplica=trackReplica) {
    constructor(directory:File,secrets:SecretCodec?=null,trackReplica:Boolean=false):this(RelationalKeyValueStore(directory,searchIndex = !trackReplica),secrets,trackReplica)
    override fun query(query:P.Query):P.Page=sql.query(query)
    internal override fun querySnapshot(reader:KeyValueStore.Reader,query:P.Query):P.Page=sql.querySnapshot(reader,query)
}

internal class RelationalKeyValueStore(directory:File,private val searchIndex:Boolean=true):KeyValueStore {
    override val engine="sqlite-relational-wal-full"
    private val lifecycle=ReentrantReadWriteLock()
    private val legacySnapshot=ReentrantReadWriteLock()
    private val writer=ReentrantLock()
    private val db:SQLiteDatabase
    @Volatile private var closed=false
    init {
        check(directory.isDirectory||directory.mkdirs())
        db=SQLiteDatabase.openDatabase(File(directory,"store.db").path,null,SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            {throw SQLiteDatabaseCorruptException("Relational store retained for explicit recovery")})
        try {
            check(!db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='kv'",null).use{it.moveToFirst()}){"legacy_kv_requires_explicit_migration"}
            db.enableWriteAheadLogging();db.execSQL("PRAGMA synchronous=FULL")
            if(db.version==0){
            db.beginTransactionNonExclusive()
            try {
            for(table in listOf("meta","bodies","entries"))db.execSQL("CREATE TABLE IF NOT EXISTS $table(key TEXT PRIMARY KEY COLLATE BINARY,value BLOB NOT NULL) WITHOUT ROWID")
            db.execSQL("CREATE TABLE IF NOT EXISTS cards(key TEXT PRIMARY KEY COLLATE BINARY,value BLOB NOT NULL,kind INTEGER NOT NULL,group_key TEXT NOT NULL,enabled INTEGER NOT NULL,pinned INTEGER NOT NULL,${RuleQueries.indexes.joinToString { "s$it TEXT NOT NULL" }}) WITHOUT ROWID")
            db.execSQL("CREATE TABLE IF NOT EXISTS terms(term TEXT NOT NULL,card_key TEXT NOT NULL,PRIMARY KEY(term,card_key)) WITHOUT ROWID")
            db.execSQL("CREATE INDEX IF NOT EXISTS terms_by_card ON terms(card_key,term)")
            for(sort in RuleQueries.indexes)for(mask in 0..7) {
                val columns=buildList{if(mask and 1!=0)add("kind");if(mask and 2!=0)add("group_key");if(mask and 4!=0)add("enabled");add("s$sort");add("key")}
                db.execSQL("CREATE INDEX IF NOT EXISTS card_order_${sort}_$mask ON cards(${columns.joinToString()})")
            }
            db.execSQL("CREATE VIEW IF NOT EXISTS logical_kv AS SELECT key,value FROM meta UNION ALL SELECT key,value FROM bodies UNION ALL SELECT key,value FROM entries UNION ALL SELECT key,value FROM cards")
            db.version=if(searchIndex)3 else 4;db.setTransactionSuccessful()
            }finally{db.endTransaction()}
            }else if(db.version == if(searchIndex)1 else 2) {
                db.beginTransactionNonExclusive()
                try {
                    for(sort in 3..9) db.execSQL("ALTER TABLE cards ADD COLUMN s$sort TEXT NOT NULL DEFAULT ''")
                    for(sort in RuleQueries.indexes)for(mask in 0..7) {
                        val columns=buildList{if(mask and 1!=0)add("kind");if(mask and 2!=0)add("group_key");if(mask and 4!=0)add("enabled");add("s$sort");add("key")}
                        db.execSQL("CREATE INDEX IF NOT EXISTS card_order_${sort}_$mask ON cards(${columns.joinToString()})")
                    }
                    // Rebuild the derived columns without decoding or rewriting executable bodies.
                    var after=""
                    while(true) {
                        val rows=db.rawQuery("SELECT key,value FROM cards WHERE key>? ORDER BY key LIMIT 200",arrayOf(after)).use { c -> buildList { while(c.moveToNext())add(c.getString(0) to P.Card.parseFrom(c.getBlob(1))) } }
                        rows.forEach { (key,card) -> db.execSQL("UPDATE cards SET ${RuleQueries.indexes.joinToString { "s$it=?" }} WHERE key=?", (RuleQueries.indexes.map { RuleQueries.sortKey(card,it) }+key).toTypedArray()) }
                        if(rows.size<200)break
                        after=rows.last().first
                    }
                    db.version=if(searchIndex)3 else 4; db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }else check(db.version==if(searchIndex)3 else 4){"relational_search_layout_mismatch"}
        }catch(e:Throwable){db.close();throw e}
    }
    private fun table(key:String)=when {key.startsWith("b/")->"bodies";key.startsWith("r/")->"cards";key.startsWith("e/")->"entries";else->"meta"}
    private inner class Tx:KeyValueStore.Writer {
        override fun get(key:String)=db.rawQuery("SELECT value FROM ${table(key)} WHERE key=?",arrayOf(key)).use{if(it.moveToFirst())it.getBlob(0) else null}
        override fun getMany(keys:List<String>):Map<String,ByteArray> {
            require(keys.size<=200)
            return buildMap{keys.groupBy(::table).forEach{(t,ks)->db.rawQuery("SELECT key,value FROM $t WHERE key IN (${ks.joinToString{ "?" }})",ks.toTypedArray()).use{c->while(c.moveToNext())put(c.getString(0),c.getBlob(1))}}}
        }
        override fun sizes(keys:List<String>):Map<String,Int> {
            require(keys.size<=200)
            return buildMap{keys.groupBy(::table).forEach{(t,ks)->db.rawQuery("SELECT key,length(value) FROM $t WHERE key IN (${ks.joinToString{"?"}})",ks.toTypedArray()).use{c->while(c.moveToNext())put(c.getString(0),c.getInt(1))}}}
        }
        private fun scanSql(prefix:String,after:String,limit:Int,projection:String):android.database.Cursor {
            require(limit in 1..10000)
            val t=if(prefix.isEmpty())"logical_kv" else table(prefix)
            return db.rawQuery("SELECT key,$projection FROM $t WHERE key${if(after>=prefix) ">" else ">="}? AND key<? ORDER BY key LIMIT ?",
                arrayOf(maxOf(prefix,after),prefix+'\uffff',limit.toString()))
        }
        override fun scan(prefix:String,after:String,limit:Int)=scanSql(prefix,after,limit,"value").use{c->buildList{while(c.moveToNext())add(c.getString(0) to c.getBlob(1))}}
        override fun scanSizes(prefix:String,after:String,limit:Int)=scanSql(prefix,after,limit,"length(value)").use{c->buildList{while(c.moveToNext())add(c.getString(0) to c.getInt(1))}}
        override fun put(key:String,value:ByteArray) {
            if(!key.startsWith("r/")){db.execSQL("INSERT OR REPLACE INTO ${table(key)}(key,value) VALUES (?,?)",arrayOf(key,value));return}
            val card=P.Card.parseFrom(value)
            val old=get(key)?.let(P.Card::parseFrom)
            if(!searchIndex&&old!=null){
                val columns=linkedMapOf<String,Any>("value" to value)
                if(old.command!=card.command)columns["kind"]=if(card.command)1 else 2
                if(old.group!=card.group)columns["group_key"]=SearchIndex.hex(card.group)
                if(old.enabled!=card.enabled)columns["enabled"]=if(card.enabled)1 else 0
                if(old.pinned!=card.pinned)columns["pinned"]=if(card.pinned)1 else 0
                for(sort in RuleQueries.indexes){val next=RuleQueries.sortKey(card,sort);if(next!=RuleQueries.sortKey(old,sort))columns["s$sort"]=next}
                db.execSQL("UPDATE cards SET ${columns.keys.joinToString{ "$it=?" }} WHERE key=?",(columns.values+key).toTypedArray())
            }else db.execSQL("INSERT OR REPLACE INTO cards(key,value,kind,group_key,enabled,pinned,${RuleQueries.indexes.joinToString { "s$it" }}) VALUES (${List(6+RuleQueries.indexes.count()) { "?" }.joinToString()})",
                (listOf(key,value,if(card.command)1 else 2,SearchIndex.hex(card.group),if(card.enabled)1 else 0,if(card.pinned)1 else 0)+RuleQueries.indexes.map { RuleQueries.sortKey(card,it) }).toTypedArray())
            if(searchIndex){val before=old?.let{SearchIndex.terms(it.name,it.description)}.orEmpty();val after=SearchIndex.terms(card.name,card.description)
                (before-after).forEach{db.execSQL("DELETE FROM terms WHERE term=? AND card_key=?",arrayOf(it,key))}
                (after-before).forEach{db.execSQL("INSERT OR IGNORE INTO terms(term,card_key) VALUES (?,?)",arrayOf(it,key))}}
        }
        override fun delete(key:String){if(key.startsWith("r/"))db.execSQL("DELETE FROM terms WHERE card_key=?",arrayOf(key));db.execSQL("DELETE FROM ${table(key)} WHERE key=?",arrayOf(key))}
    }
    override fun <T> read(block:(KeyValueStore.Reader)->T):T=lifecycle.read {
        check(!closed)
        if(Build.VERSION.SDK_INT>=35) {
            db.beginTransactionReadOnly()
            try {block(Tx())} finally {db.endTransaction()}
        } else legacySnapshot.read {block(Tx())}
    }
    override fun <T> write(block:(KeyValueStore.Writer)->T):T=lifecycle.read {
        check(!closed)
        fun commit():T=writer.withLock {
            db.beginTransactionNonExclusive()
            try{val result=block(Tx());db.setTransactionSuccessful();result}finally{db.endTransaction()}
        }
        if(Build.VERSION.SDK_INT>=35)commit() else legacySnapshot.write{commit()}
    }
    fun query(input:P.Query):P.Page=read {r->querySnapshot(r,input)}
    fun querySnapshot(r:KeyValueStore.Reader,input:P.Query):P.Page {
        val prepared=RuleQueries.prepare(input,RuleQueries.version(r));val q=prepared.query; val sortIndex=RuleQueries.sortIndex(q)
        val conditions=ArrayList<String>();val args=ArrayList<String>()
        if(q.kind!=0){conditions+="kind=?";args+=q.kind.toString()}
        if(q.filterGroup){conditions+="group_key=?";args+=SearchIndex.hex(q.group)}
        if(q.enabledOnly)conditions+="enabled=1"
        if(q.pinnedOnly)conditions+="pinned=1"
        val terms=SearchIndex.query(q.text)
        if(searchIndex&&terms.isNotEmpty()) {
            // Relational set intersection; exact Unicode predicate below remains authoritative.
            conditions+="key IN (SELECT card_key FROM terms WHERE term IN (${terms.joinToString{"?"}}) GROUP BY card_key HAVING count(*)=CAST(? AS INTEGER))"
            args+=terms;args+=terms.size.toString()
        }
        val where=if(conditions.isEmpty())"1" else conditions.joinToString(" AND ")
        return if(terms.isEmpty()) {
            val total=db.rawQuery("SELECT count(*) FROM cards WHERE $where",args.toTypedArray()).use{it.moveToFirst();it.getLong(0)}
            val after=prepared.start.removePrefix(prepared.prefix)
            val sql="SELECT s$sortIndex,value FROM cards WHERE $where AND s$sortIndex>? ORDER BY s$sortIndex LIMIT ?"
            val cards=db.rawQuery(sql,(args+after+(q.limit+1).toString()).toTypedArray()).use{c->buildList{while(c.moveToNext())add(prepared.prefix+c.getString(0) to P.Card.parseFrom(c.getBlob(1)))}}
            prepared.finish(cards,total)
        } else {
            var total=0L;val page=ArrayList<Pair<String,P.Card>>()
            db.rawQuery("SELECT s$sortIndex,value FROM cards WHERE $where ORDER BY s$sortIndex",args.toTypedArray()).use{c->while(c.moveToNext()){
                val card=P.Card.parseFrom(c.getBlob(1));if(RuleQueries.matches(card,q)){total++;val key=prepared.prefix+c.getString(0);if(key>prepared.start&&page.size<=q.limit)page.add(key to card)}
            }}
            prepared.finish(page,total)
        }
    }
    override fun verifyIntegrity(){read{check(db.rawQuery("PRAGMA quick_check",null).use{it.moveToFirst()&&it.getString(0)=="ok"})}}
    override fun close()=lifecycle.write{if(!closed){closed=true;db.close()}}
}
