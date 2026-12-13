package com.hewei.hukori.runtime

import com.hewei.hukori.model.Language
import java.util.concurrent.atomic.AtomicBoolean

/** Each lease owns one reference; active executions retain their plans across configuration updates. */
internal class PreparedScriptPool(private val capacityBytes: Long, private val compile: (Language,String) -> PreparedScript): AutoCloseable {
    private data class Key(val language: Language,val source: String)
    private class Entry(val program: PreparedScript,val bytes: Long,var references: Int = 0)
    private val entries=HashMap<Key,Entry>()
    private var bytes=0L
    private var closed=false
    @Synchronized fun acquire(language:Language,source:String):PreparedScript {
        check(!closed)
        val key=Key(language,source)
        val entry=entries[key] ?: run {
            val cost=source.length.toLong()*2+256
            check(bytes+cost<=capacityBytes){"脚本预编译预算不足；请减少同时启用的脚本"}
            Entry(compile(language,source),cost).also{entries[key]=it;bytes+=cost}
        }
        entry.references++
        return object:PreparedScript {
            private val released=AtomicBoolean()
            override fun execute(bindings:Map<String,Any?>,token:RunToken):Any? {check(!released.get());return entry.program.execute(bindings,token)}
            override fun close(){if(released.compareAndSet(false,true))release(key,entry)}
        }
    }
    @Synchronized private fun release(key:Key,entry:Entry) {
        entry.references--
        if(entry.references==0&&entries.remove(key,entry)){bytes-=entry.bytes;entry.program.close()}
    }
    @Synchronized fun residentPrograms()=entries.size
    @Synchronized override fun close(){closed=true;entries.values.filter{it.references==0}.forEach{it.program.close()}}
}
