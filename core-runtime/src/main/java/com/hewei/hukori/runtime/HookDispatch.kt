package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** No monitor, blocking queue or executor submission on the intercepted thread. Ordinary owners
 * coalesce per method; waiting owners retain each occurrence in the same bounded queue. */
class HookEventQueue<T>(private val capacity:Int,private val onFailure:(T,Throwable)->Unit={_,_->},private val consume:(T)->Unit) : AutoCloseable {
    class Key internal constructor(internal val transientName:String?=null){internal val pending=java.util.concurrent.atomic.AtomicBoolean()}
    private data class Item<T>(val key:Key,val value:T)
    private val queue=ConcurrentLinkedQueue<Item<T>>()
    private val keys=ConcurrentHashMap<String,Key>()
    private val slots=AtomicInteger()
    private val sleeping=java.util.concurrent.atomic.AtomicBoolean()
    @Volatile private var closed=false
    @Volatile private var processing=false
    fun isIdleForReload():Boolean=slots.get()==0&&!processing
    val dropped=AtomicLong()
    private val worker=Thread({
        while(!closed) {
            var item=queue.poll()
            if(item==null){
                sleeping.set(true);item=queue.poll()
                if(item==null){LockSupport.park(this);sleeping.set(false);continue}
                sleeping.set(false)
            }
            processing=true
            slots.decrementAndGet();item.key.transientName?.let{keys.remove(it,item.key)};item.key.pending.set(false)
            try { runCatching { consume(item.value) }.onFailure { error -> dropped.incrementAndGet();runCatching { onFailure(item.value,error) } } }
            finally { processing=false }
        }
    },"hukori-events").apply { isDaemon=true;start() }
    fun key(name:String):Key {require(name.isNotEmpty());return Key()}
    fun offerOccurrence(create:()->T):Boolean = offer(Key(),create)
    fun offer(name:String,create:()->T):Boolean {
        val key=Key(name)
        if(keys.putIfAbsent(name,key)!=null){dropped.incrementAndGet();return false}
        return offer(key,create).also{if(!it)keys.remove(name,key)}
    }
    fun offer(key:Key,create:()->T): Boolean {
        if(closed || !key.pending.compareAndSet(false,true)) { dropped.incrementAndGet();return false }
        if(slots.incrementAndGet()>capacity) { slots.decrementAndGet();key.pending.set(false);dropped.incrementAndGet();return false }
        try { queue.add(Item(key,create()));if(sleeping.getAndSet(false))LockSupport.unpark(worker);return true }
        catch(e:Throwable) { slots.decrementAndGet();key.pending.set(false);dropped.incrementAndGet();return false }
    }
    override fun close() { closed=true;LockSupport.unpark(worker);worker.interrupt();queue.clear();keys.clear() }
    fun awaitClosed(timeoutMs:Long):Boolean { if(Thread.currentThread()===worker)return false;worker.join(timeoutMs);return !worker.isAlive }
}
/** Immutable owner-specific revision: an unrelated settings update does not invalidate pending events. */
data class HookOwner(val id:String,val revision:Long,val spec:HookSpec,val provider:String="",val commandId:String=id,
    val smsNormal:Boolean=false,val smsBlocked:Boolean=false,
    val screenshotRequested:Boolean=false,val screenshotSaved:Boolean=false)
data class MethodEvent(val owners:List<HookOwner>,val phase:Phase,val args:List<String?>,val types:List<String>,
    val result:String?,val resultType:String,val failure:String?,val user:Int,val contexts:Map<String,Map<String,String>> = emptyMap(), val capturedNanos:Long = System.nanoTime(), val occurrenceId:String = java.util.UUID.randomUUID().toString())
object HookScalars {
    fun capture(value:Any?):String?=when(value) {
        null -> null
        is String -> value.take(2048)
        is Byte,is Short,is Int,is Long,is Float,is Double,is Boolean,is Char -> value.toString().take(128)
        else -> "<${value.javaClass.name}>"
    }
}

data class MethodOwners(val all:List<HookOwner>,val before:List<HookOwner>,val after:List<HookOwner>,
    val beforeMutations:List<PreparedHookMutation>,val afterMutations:List<PreparedHookMutation>)

/** Shared production callback; verifier uses this exact path with a real API102 interceptor. */
class MethodHookCallback(private val method:java.lang.reflect.Method,private val current:()->MethodOwners?,
    private val user:()->Int,private val queue:HookEventQueue<MethodEvent>,private val guard:ThreadLocal<Boolean>,
    private val helper:()->Any,private val error:(String,Throwable)->Unit) {
    private val beforeKey=queue.key("${System.identityHashCode(method)}:before")
    private val afterKey=queue.key("${System.identityHashCode(method)}:after")
    fun invoke(receiver:Any?,arguments:()->Array<Any?>,proceed:(Array<Any?>?)->Any?):Any? {
        if(guard.get()==true||ScriptOrigin.active())return proceed(null)
        val owners=current() ?: return proceed(null)
        val scope=user();guard.set(true)
        fun publish(phase:Phase,args:Array<Any?>,result:Any?,failure:Throwable?,contexts:Map<String,Map<String,String>>) {
            val selected=if(phase==Phase.BEFORE)owners.before else owners.after;if(selected.isEmpty())return
            fun capture(selectedOwners:List<HookOwner>):MethodEvent {
                val size=minOf(args.size,16)
                val values=ArrayList<String?>(size);val types=ArrayList<String>(size)
                for(i in 0 until size){values.add(HookScalars.capture(args[i]));types.add(args[i]?.javaClass?.name ?: "null")}
                return MethodEvent(selectedOwners,phase,values,types,HookScalars.capture(result),result?.javaClass?.name ?: "null",failure?.javaClass?.name,scope,contexts)
            }
            val waiting=selected.filter { it.commandId.startsWith("hukori.wait.") }
            val ordinary=if(waiting.isEmpty())selected else selected.filterNot { it.commandId.startsWith("hukori.wait.") }
            if(ordinary.isNotEmpty())queue.offer(if(phase==Phase.BEFORE)beforeKey else afterKey) { capture(ordinary) }
            if(waiting.isNotEmpty() && !queue.offerOccurrence { capture(waiting) })
                waiting.forEach { error(it.id,CapabilityUnavailable("方法事件队列已满，事件未交付")) }
        }
        try {
            val args=try{arguments()}catch(e:Exception){owners.all.forEach { error(it.id,e) };return proceed(null)}
            if(owners.beforeMutations.isNotEmpty()||owners.afterMutations.isNotEmpty())return HookMutationCall.invoke(method,receiver,args,
                owners.beforeMutations,owners.afterMutations,helper(),error,::publish){proceed(it)}
            runCatching{publish(Phase.BEFORE,args,null,null,emptyMap())}.onFailure{failure->owners.before.forEach { error(it.id,failure) }}
            var result:Any?=null;var failure:Throwable?=null
            try{result=proceed(null);return result}catch(e:Throwable){failure=e;throw e}
            finally{runCatching{publish(Phase.AFTER,args,result,failure,emptyMap())}.onFailure{caught->owners.after.forEach { error(it.id,caught) }}}
        }finally{guard.set(false)}
    }
}
