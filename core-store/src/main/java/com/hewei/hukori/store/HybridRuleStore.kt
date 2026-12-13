package com.hewei.hukori.store

import com.hewei.hukori.store.proto.StoreProto as P
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** SQLite is authoritative. LMDB is a disposable, revision-checked materialized view. */
class HybridRuleStore(
    private val primary:IndexedRuleStore,
    private val openIndex:(reset:Boolean)->KeyValueStore,
    private val automatic:Boolean=true,
) : RuleStore {
    init { require(primary.compact) }
    override val engine="hybrid-sqlite-lmdb"
    override val backupSource get()=primary.kv
    private data class Stamp(val instance:String,val revision:Long)
    private data class Source(val stamp:Stamp,val pending:Int)
    private data class Change(val encoded:String,val revision:ByteArray?,val body:ByteArray?)
    private val worker=Executors.newSingleThreadScheduledExecutor { r->Thread(r,"hukori-read-index").apply { isDaemon=true;priority=Thread.MIN_PRIORITY } }
    private val workerLock=Any()
    private val viewLock=ReentrantReadWriteLock()
    private val queued=AtomicBoolean()
    @Volatile private var closed=false
    @Volatile private var ready:Stamp?=null
    @Volatile private var state="warming"
    @Volatile private var detail=""
    @Volatile private var resetRequested=false
    private var index:IndexedRuleStore?=null
    private var loaded=false
    private var baseInstance:String?=null
    private var retries=0
    init {
        // A current on-disk checkpoint can be admitted with only a few metadata reads.
        if(automatic)try {val s=primary.kv.read(::source);if(s.stamp.instance.isNotEmpty())loadIndex(s)}catch(e:Throwable){failed(e)}
        requestSync(40)
    }

    private fun source(r:KeyValueStore.Reader)=Source(
        Stamp(r.get("m/instance")?.toString(Charsets.UTF_8).orEmpty(),r.get("m/rules-revision")?.toString(Charsets.UTF_8)?.toLong() ?: 0),
        r.get("h/pending")?.toString(Charsets.UTF_8)?.toInt() ?: 0)
    private fun same(r:KeyValueStore.Reader)=ready==source(r).stamp
    override fun generation()=primary.generation()
    override fun entry(domain:String,key:String)=primary.entry(domain,key)
    override fun entries(domain:String,after:String,limit:Int)=primary.entries(domain,after,limit)
    override fun observeRuleStates(ids: Set<String>, callback: (SavedRuleSnapshot) -> Unit) = primary.observeRuleStates(ids, callback)
    override fun commit(mutation:P.Mutation):P.Commit {
        check(!closed)
        val result=primary.commit(mutation) // sole durable acknowledgement; no cache fsync on this path
        if(result.affectedIdsCount>0)requestSync(40)
        return result
    }
    override fun query(query:P.Query):P.Page=primary.kv.read sourceRead@{ r->
        check(!closed)
        if(same(r)) {
            try {
                viewLock.read { if(same(r))index?.queryAt(query,RuleQueries.version(r)) else null }?.let {return@sourceRead it}
            } catch(e:Throwable) {
                if(e is IllegalArgumentException || e is StoreException && e.code=="stale_cursor")throw e
                failed(e)
            }
        }
        requestSync(0)
        primary.querySnapshot(r,query) // read-your-write, including deletions, in the same authority snapshot
    }
    override fun rule(id:String):P.Rule?=primary.kv.read sourceRead@{ r->
        check(!closed)
        if(same(r)) {
            try {
                val cached=viewLock.read {if(same(r))index?.rule(id) else null}
                if(cached!=null)return@sourceRead cached
                // A missing cached rule must not hide a durable primary record.
                val body=r.get("b/${SearchIndex.hex(id)}") ?: return@sourceRead null
                resetRequested=true;ready=null;requestSync(0)
                return@sourceRead P.Rule.parseFrom(body)
            }catch(e:Throwable){failed(e)}
        }
        requestSync(0);r.get("b/${SearchIndex.hex(id)}")?.let(P.Rule::parseFrom)
    }
    override fun readIndexStatus():ReadIndexStatus=primary.kv.read { r->
        val current=source(r);val published=ready
        ReadIndexStatus(if(published==current.stamp)"ready" else if(state=="ready")"catching_up" else state,
            current.stamp.revision,published?.revision ?: 0,current.pending,detail)
    }
    override fun rebuildReadIndex() { ready=null;resetRequested=true;state="rebuilding";requestSync(0) }
    override fun afterRestore()=synchronized(workerLock) { primary.afterRestore();ready=null;resetRequested=true;requestSync(0) }
    private fun failed(error:Throwable) {
        if(error is VirtualMachineError || error is ThreadDeath)throw error
        ready=null;resetRequested=true;state="fallback";detail=(error.message ?: error.javaClass.simpleName).take(512)
        requestSync(1000)
    }
    private fun requestSync(delay:Long) {
        if(!automatic || closed || !queued.compareAndSet(false,true))return
        try {worker.schedule({
            var retry=false
            try { synchronizeIndex();retries=0 }
            catch(e:Throwable){failed(e);retry=true;retries=(retries+1).coerceAtMost(5)}
            finally {queued.set(false);if(retry)requestSync((1000L shl retries).coerceAtMost(30000))
                else if(!closed && runCatching { primary.kv.read { !same(it) } }.getOrDefault(false))requestSync(40)}
        },delay,TimeUnit.MILLISECONDS)}catch(_:java.util.concurrent.RejectedExecutionException){queued.set(false)}
    }
    /** Used by the owned benchmark/tests to measure catch-up separately from durable commit latency. */
    fun synchronizeIndex() {
        try { synchronizeLocked() } catch(e:Throwable){failed(e);throw e}
    }
    private fun synchronizeLocked()=synchronized(workerLock) {
        if(closed)return@synchronized
        val start=primary.kv.read(::source)
        if(ready==start.stamp && start.pending==0 && !resetRequested)return@synchronized
        if(start.stamp.instance.isEmpty()){ready=start.stamp;state="ready";detail="";return@synchronized}
        if(!loaded)loadIndex(start)
        if(resetRequested || baseInstance!=start.stamp.instance) rebuild(start.stamp.instance)
        drainChanges()
    }
    private fun loadIndex(start:Source) {
            try {
                viewLock.write {index=IndexedRuleStore(openIndex(false))}
                val persisted=viewLock.read {index!!.kv.read { r->
                    val identity=r.get("h/source-instance")?.toString(Charsets.UTF_8)
                    val revision=r.get("h/source-revision")?.toString(Charsets.UTF_8)?.toLongOrNull()
                    if(identity!=null&&revision!=null)Stamp(identity,revision) else null
                }}
                loaded=true
                if(persisted==start.stamp && !resetRequested) {
                    baseInstance=start.stamp.instance;ready=persisted;state="ready";detail=""
                }else if(persisted?.instance==start.stamp.instance && start.pending>0 && !resetRequested) {
                    baseInstance=start.stamp.instance;state="catching_up"
                }else resetRequested=true
            }catch(e:Throwable){failed(e);loaded=true}
    }
    private fun rebuild(instance:String) {
        state="rebuilding";ready=null;resetRequested=false
        viewLock.write {index?.close();index=null;index=IndexedRuleStore(openIndex(true))}
        baseInstance=instance
        var after=""
        while(!closed) {
            val changes=primary.kv.read { r->
                check(source(r).stamp.instance==instance){"source_replaced"}
                var bytes=0
                val keys=r.scanSizes("b/",after,200).takeWhile { (_,size)->
                    val include=bytes==0||bytes+size<=4*1024*1024;bytes+=size;include
                }.map{it.first}
                val bodies=r.getMany(keys)
                val marks=r.getMany(keys.map{"h/dirty/${it.removePrefix("b/")}"})
                keys.map {key->val id=key.removePrefix("b/");Change(id,marks["h/dirty/$id"],bodies[key])}
            }
            if(changes.isEmpty())break
            viewLock.write {index!!.applyReplica(changes.map{it.encoded to it.body})}
            acknowledge(changes)
            after="b/${changes.last().encoded}"
        }
    }
    private fun acknowledge(changes:List<Change>) {
        if(changes.none{it.revision!=null})return
        primary.kv.write { w->
            check(source(w).stamp.instance==baseInstance){"source_replaced"}
            var removed=0
            changes.forEach { c->val key="h/dirty/${c.encoded}"
                if(c.revision!=null && w.get(key)?.contentEquals(c.revision)==true){w.delete(key);removed++}
            }
            w.put("h/pending",(source(w).pending-removed).coerceAtLeast(0).toString().toByteArray())
        }
    }
    private fun drainChanges() {
        while(!closed) {
            val changes=primary.kv.read { r->
                check(source(r).stamp.instance==baseInstance){"source_replaced"}
                var bytes=0
                val marks=r.scan("h/dirty/",limit=200)
                val sizes=r.sizes(marks.map{"b/${it.first.removePrefix("h/dirty/")}"})
                val batch=marks.takeWhile { (key,_)->val size=sizes["b/${key.removePrefix("h/dirty/")}"] ?: 0
                    val include=bytes==0||bytes+size<=4*1024*1024;bytes+=size;include
                }
                val bodies=r.getMany(batch.map{"b/${it.first.removePrefix("h/dirty/")}"})
                batch.map{(key,revision)->val id=key.removePrefix("h/dirty/");Change(id,revision,bodies["b/$id"])}
            }
            if(changes.isEmpty()) {
                primary.kv.read { r->
                    val now=source(r)
                    if(now.stamp.instance!=baseInstance)throw StoreException("source_replaced")
                    if(now.pending==0) {
                        viewLock.write {
                            index!!.kv.write { w->w.put("h/source-instance",now.stamp.instance.toByteArray());w.put("h/source-revision",now.stamp.revision.toString().toByteArray()) }
                            ready=now.stamp;state="ready";detail=""
                        }
                    }
                }
                return
            }
            ready=null;state="catching_up"
            viewLock.write {index!!.applyReplica(changes.map {it.encoded to it.body})}
            acknowledge(changes)
        }
    }
    override fun close() {
        closed=true;worker.shutdown()
        synchronized(workerLock) {viewLock.write {index?.close();index=null};primary.close()}
    }
}
