package com.hewei.hukori.hook

import java.lang.ref.WeakReference

/** Weak media-result identity across a vendor's asynchronous publish, with a single deadline. */
internal class ScreenshotPendingPublication<T>(private val deadline:(Long,()->Unit)->AutoCloseable,private val overflow:()->Unit,
    private val capacity:Int=128):AutoCloseable {
    private class Entry<T>(key:Any,val value:T) { val key=WeakReference(key); var timer:AutoCloseable?=null }
    private val entries=ArrayList<Entry<T>>()
    @Synchronized fun put(key:Any,value:T) {
        entries.removeAll { if(it.key.get()==null){it.timer?.close();true}else false }
        if(entries.any{it.key.get()===key})return
        if(entries.size>=capacity){overflow();return}
        val entry=Entry(key,value);entries+=entry
        try { entry.timer=deadline(120_000){synchronized(this){entries.remove(entry)}} }
        catch(t:Throwable){entries.remove(entry);throw t}
    }
    @Synchronized fun take(key:Any):T? {
        val entry=entries.firstOrNull{it.key.get()===key}?:return null
        entry.timer?.close();entries.remove(entry);return entry.value
    }
    @Synchronized fun retained()=entries.size
    @Synchronized override fun close() {
        var failure:Throwable?=null
        val retained=ArrayList<Entry<T>>()
        entries.forEach { entry ->
            try { entry.timer?.close() }
            catch(t:Throwable) { retained+=entry; if(failure==null)failure=t else if(failure!==t)failure!!.addSuppressed(t) }
        }
        entries.clear();entries.addAll(retained)
        failure?.let { throw it }
    }
}
