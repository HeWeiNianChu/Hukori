package com.hewei.hukori.store

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.TreeMap
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.concurrent.withLock

internal object BatchLmdb {
    init {System.loadLibrary("hukori_lmdb")}
    external fun open(path:String):Long
    external fun begin(environment:Long,write:Boolean):Long
    external fun end(transaction:Long,commit:Boolean)
    external fun get(transaction:Long,key:ByteArray):ByteArray?
    external fun getMany(transaction:Long,keys:Array<ByteArray>):Array<ByteArray?>
    external fun scan(transaction:Long,prefix:ByteArray,after:ByteArray,limit:Int):Array<ByteArray?>
    external fun apply(transaction:Long,packed:ByteArray)
}

/** Native read snapshots can overlap a writer. Handles never escape their creator thread. */
class BatchLmdbKeyValueStore(directory:File):KeyValueStore {
    override val engine="lmdb-batch-sync"
    private val lifecycle=ReentrantReadWriteLock()
    private val writer=ReentrantLock()
    @Volatile private var closed=false
    private val environment:Long
    init{check(directory.isDirectory||directory.mkdirs());environment=BatchLmdb.open(directory.path)}
    private class Tx(val handle:Long,val writable:Boolean):KeyValueStore.Writer {
        private val pending=TreeMap<String,ByteArray?>()
        private var buffered=0
        override fun get(key:String):ByteArray?=if(pending.containsKey(key))pending[key] else BatchLmdb.get(handle,key.toByteArray())
        override fun getMany(keys:List<String>):Map<String,ByteArray> {
            require(keys.size<=200)
            val missing=keys.filter{!pending.containsKey(it)}
            val values=if(missing.isEmpty())emptyArray() else BatchLmdb.getMany(handle,missing.map{it.toByteArray()}.toTypedArray())
            return buildMap{missing.forEachIndexed{i,k->values[i]?.let{put(k,it)}};keys.forEach{k->if(pending.containsKey(k))pending[k]?.let{put(k,it)}}}
        }
        override fun put(key:String,value:ByteArray){check(writable);buffered-=(pending[key]?.size ?: 0);pending[key]=value;buffered+=value.size+key.length*2+8;if(buffered>=1024*1024)flush()}
        override fun delete(key:String){check(writable);buffered-=(pending[key]?.size ?: 0);pending[key]=null;buffered+=key.length*2+8;if(buffered>=1024*1024)flush()}
        fun flush() {
            if(pending.isEmpty())return
            val bytes=ByteArrayOutputStream();DataOutputStream(bytes).use {out->pending.forEach{(key,value)->
                val encoded=key.toByteArray();out.writeInt(encoded.size);out.writeInt(value?.size ?: -1);out.write(encoded);value?.let{out.write(it)}
            }}
            BatchLmdb.apply(handle,bytes.toByteArray());pending.clear();buffered=0
        }
        override fun scan(prefix:String,after:String,limit:Int):List<Pair<String,ByteArray>> {
            if(writable)flush()
            val rows=BatchLmdb.scan(handle,prefix.toByteArray(),after.toByteArray(),limit)
            return buildList{for(i in rows.indices step 2){val key=rows[i]?:break;add(key.toString(Charsets.UTF_8) to requireNotNull(rows[i+1]))}}
        }
    }
    override fun <T> read(block:(KeyValueStore.Reader)->T):T=lifecycle.read {
        check(!closed);val tx=BatchLmdb.begin(environment,false)
        try{block(Tx(tx,false))}finally{BatchLmdb.end(tx,false)}
    }
    override fun <T> write(block:(KeyValueStore.Writer)->T):T=lifecycle.read {writer.withLock {
        check(!closed);val handle=BatchLmdb.begin(environment,true);var ended=false
        try{val tx=Tx(handle,true);val result=block(tx);tx.flush();ended=true;BatchLmdb.end(handle,true);result}
        finally{if(!ended)BatchLmdb.end(handle,false)}
    }}
    override fun close()=lifecycle.write{if(!closed){closed=true;NativeLmdb.close(environment)}}
}
