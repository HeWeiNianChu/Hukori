package com.hewei.hukori.runtime

import java.util.concurrent.*
import java.util.concurrent.atomic.*

/** Conflates display invalidations by subscription, never state writes or business actions. */
internal class KeyedVariableEvents:AutoCloseable {
    data class Key(val owner:String,val name:String)
    private val entries=ConcurrentHashMap<Key,CopyOnWriteArraySet<Subscription>>()
    // Registration and final removal are short in-memory operations. Delivery never
    // takes this gate, and no subscriber callback executes under it.
    private val registrations=Any()
    internal val retainedKeyCount:Int get()=entries.size
    private val count=AtomicInteger()
    private val closed=AtomicBoolean()
    // Branch-local registries usually have no subscribers. Allocate the bounded
    // delivery queue only when a first subscription is admitted under registrations.
    @Volatile private var worker:ThreadPoolExecutor?=null
    private fun prepareWorker() {
        if(worker==null)worker=ThreadPoolExecutor(0,1,10,TimeUnit.SECONDS,ArrayBlockingQueue<Runnable>(4096),
            {r->Thread(r,"HukoriVariableEvents").apply { isDaemon=true }},ThreadPoolExecutor.AbortPolicy())
    }
    inner class Subscription(val keys:Set<Key>,val callback:(Long)->Unit):AutoCloseable,Runnable {
        val live=AtomicBoolean(true)
        val revision=AtomicLong()
        val queued=AtomicBoolean()
        fun signal(value:Long) {
            revision.accumulateAndGet(value,::maxOf)
            if(live.get() && queued.compareAndSet(false,true)) try { checkNotNull(worker).execute(this) }
            catch(t:RejectedExecutionException) { queued.set(false);if(!closed.get())throw t }
        }
        override fun run() {
            val seen=revision.get()
            try { if(live.get())callback(seen) }
            catch(_:Throwable) { close() } // A failed subscriber cannot crash the host process.
            finally {
                queued.set(false)
                if(live.get() && revision.get()!=seen)signal(revision.get())
            }
        }
        override fun close() { synchronized(registrations) {
            if(live.compareAndSet(true,false)) {
                keys.forEach { key->entries.computeIfPresent(key) {_,list->list.remove(this);list.takeIf { it.isNotEmpty() } } }
                worker?.remove(this);count.decrementAndGet()
            }
        } }
    }
    fun subscribe(owner:String,names:Set<String>,callback:(Long)->Unit):AutoCloseable = synchronized(registrations) {
        check(!closed.get());require(names.size in 1..128)
        if(count.incrementAndGet()>2048) { count.decrementAndGet();error("变量订阅达到上限") }
        prepareWorker()
        val sub=Subscription(names.map { Key(owner,it) }.toSet(),callback)
        sub.keys.forEach { entries.compute(it) {_,set->(set ?: CopyOnWriteArraySet()).also { it.add(sub) } } }
        sub
    }
    fun signal(owner:String,name:String,revision:Long) { entries[Key(owner,name)]?.forEach { it.signal(revision) } }
    fun invalidate(revision:Long) { entries.values.flatMap { it }.distinct().forEach { it.signal(revision) } }
    fun awaitClosed(timeoutMs:Long)=worker?.awaitTermination(timeoutMs,TimeUnit.MILLISECONDS) ?: closed.get()
    override fun close() {
        synchronized(registrations) {
            if(!closed.compareAndSet(false,true))return
            entries.values.flatMap { it }.distinct().forEach { it.close() }
        }
        worker?.shutdown()
    }
}
