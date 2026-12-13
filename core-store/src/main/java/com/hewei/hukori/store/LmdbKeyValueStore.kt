package com.hewei.hukori.store

import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

internal object NativeLmdb {
    init { System.loadLibrary("hukori_lmdb") }
    external fun open(path: String): Long
    external fun close(id: Long)
    external fun begin(id: Long,write: Boolean): Long
    external fun end(id: Long,commit: Boolean)
    external fun get(id: Long,key: ByteArray): ByteArray?
    external fun scan(id: Long,prefix: ByteArray,after: ByteArray,limit: Int): Array<ByteArray?>
    external fun put(id: Long,key: ByteArray,value: ByteArray?)
}
class LmdbKeyValueStore(directory: File) : KeyValueStore {
    override val engine="rust-lmdb-sync"
    private val lock=ReentrantReadWriteLock()
    private val handle: Long
    init { check(directory.isDirectory || directory.mkdirs());handle=NativeLmdb.open(directory.path) }
    private class Tx(val id: Long) : KeyValueStore.Writer {
        override fun get(key: String)=NativeLmdb.get(id,key.toByteArray())
        override fun put(key: String,value: ByteArray)=NativeLmdb.put(id,key.toByteArray(),value)
        override fun delete(key: String)=NativeLmdb.put(id,key.toByteArray(),null)
        override fun scan(prefix: String,after: String,limit: Int): List<Pair<String,ByteArray>> {
            val rows=NativeLmdb.scan(id,prefix.toByteArray(),after.toByteArray(),limit)
            return buildList { for(i in rows.indices step 2) { val k=rows[i] ?: break;add(k.toString(Charsets.UTF_8) to rows[i+1]!!) } }
        }
    }
    override fun <T> read(block: (KeyValueStore.Reader)->T): T = lock.read {
        val tx=NativeLmdb.begin(handle,false)
        try { block(Tx(tx)) } finally { NativeLmdb.end(tx,false) }
    }
    override fun <T> write(block: (KeyValueStore.Writer)->T): T = lock.write {
        val tx=NativeLmdb.begin(handle,true);var ended=false
        try { val result=block(Tx(tx));ended=true;NativeLmdb.end(tx,true);result }
        finally { if(!ended) NativeLmdb.end(tx,false) }
    }
    override fun close()=lock.write { NativeLmdb.close(handle) }
}
