package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Only variable events wait for admission. Wakes come from enqueue/release, never a timer. */
internal class VariableTriggerQueue(private val reserve:(String)->String?,
    private val start:(RuleDefinition,TriggerEvent,VariableFeedback,String)->Unit,
    private val release:(String,String)->Unit) : AutoCloseable {
    private data class Pending(val rule:RuleDefinition,val event:TriggerEvent,val cause:VariableFeedback,val valid:()->Boolean,val bytes:Long)
    private val lock=Any()
    private val queues=LinkedHashMap<String,java.util.ArrayDeque<Pending>>()
    private val starting=HashMap<String,Pending>()
    private var size=0;private var bytes=0L;private var closed=false
    private val scheduled=AtomicBoolean();private val signals=AtomicLong()
    val overflow=AtomicLong();val stale=AtomicLong();val failed=AtomicLong()
    @Volatile var lastError:String="";private set
    private fun failure(t:Throwable){failed.incrementAndGet();lastError=(t.message ?: t.javaClass.simpleName).take(256)}
    private val worker=BoundedEventWorker<Unit>("hukori-variable-rules",2,2,{drain()},{failure(it);scheduled.set(false)})
    fun offer(rule:RuleDefinition,event:TriggerEvent,cause:VariableFeedback,valid:()->Boolean):Boolean {
        val cost=event.values.toString().length*3L+1024
        synchronized(lock) {
            if(closed || cause.cancelled || !valid()){stale.incrementAndGet();return false}
            if(size>=256 || bytes+cost>4L*1024*1024){overflow.incrementAndGet();return false}
            cause.join(rule.id)
            queues.getOrPut(rule.id){java.util.ArrayDeque()}.addLast(Pending(rule,event,cause,valid,cost));size++;bytes+=cost
        }
        wake();return true
    }
    fun wake() {
        if(synchronized(lock){closed || size==0})return
        signals.incrementAndGet()
        if(scheduled.compareAndSet(false,true) && !worker.offer(Unit,1))scheduled.set(false)
    }
    private fun drain() {
        val observed=signals.get()
        try {
            while(true) {
                var selected:Pair<Pending,String>?=null
                synchronized(lock) {
                    if(closed)return
                    val it=queues.iterator()
                    while(it.hasNext()) {
                        val entry=it.next();val queue=entry.value
                        while(queue.isNotEmpty() && (queue.first.cause.cancelled || !queue.first.valid())) {
                            val p=queue.removeFirst();size--;bytes-=p.bytes;stale.incrementAndGet()
                        }
                        if(queue.isEmpty()){it.remove();continue}
                        val reservation=reserve(entry.key) ?: continue
                        val p=queue.removeFirst();size--;bytes-=p.bytes
                        if(queue.isEmpty())it.remove()
                        starting[reservation]=p;selected=p to reservation;break
                    }
                }
                val (p,id)=selected ?: return
                try {
                    if(p.cause.cancelled || !p.valid())release(p.rule.id,id)
                    else start(p.rule,p.event,p.cause,id)
                } catch(t:Throwable){failure(t);release(p.rule.id,id)}
                finally { synchronized(lock){starting.remove(id)} }
            }
        } finally {
            scheduled.set(false)
            // A release racing the last drain is a notification, not a state-polling retry.
            if(signals.get()!=observed)wake()
        }
    }
    fun causes(rule:String):Set<VariableFeedback> = synchronized(lock) {
        (queues.values.flatMap{it.toList()}+starting.values).filter{it.rule.id==rule || it.cause.includes(rule)}.map{it.cause}.toSet()
    }
    fun discard(causes:Set<VariableFeedback>)=synchronized(lock) {
        val it=queues.iterator()
        while(it.hasNext()) {val queue=it.next().value;val rows=queue.iterator()
            while(rows.hasNext()){val p=rows.next();if(p.cause in causes){rows.remove();size--;bytes-=p.bytes}}
            if(queue.isEmpty())it.remove()
        }
    }
    fun idle()=synchronized(lock){size==0} && worker.idle()
    override fun close(){synchronized(lock){closed=true;queues.clear();size=0;bytes=0};worker.close()}
    fun awaitClosed(ms:Long)=worker.awaitClosed(ms)
}
