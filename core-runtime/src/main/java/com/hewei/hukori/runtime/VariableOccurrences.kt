package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Business occurrences are independent of coalesced UI invalidations and persistence flushes. */
data class VariableOccurrence(val id:String,val revision:Long,val values:Map<String,JsonElement>,
    val capturedNanos:Long,val feedback:VariableFeedback,val timestamp:Long=System.currentTimeMillis()) {
    fun event(user:Int)=TriggerEvent(id=id,provider=VariableTriggers.ID,userId=user,values=values,capturedNanos=capturedNanos,timestamp=timestamp)
}
class VariableOccurrences : AutoCloseable {
    private class Listener(val callback:(VariableOccurrence)->Unit) {val active=AtomicBoolean(true)}
    private data class Delivery(val occurrence:VariableOccurrence,val listeners:List<Listener>,val epoch:Long)
    private val lock=ReentrantLock()
    private val listeners=LinkedHashSet<Listener>()
    private val session=java.util.UUID.randomUUID().toString()
    private var suppressed=0
    private var closed=false
    private var epoch=0L
    val failures=java.util.concurrent.atomic.AtomicLong()
    @Volatile var lastError:String="";private set
    private fun failed(error:Throwable) { failures.incrementAndGet();lastError=(error.message ?: error.javaClass.simpleName).take(256) }
    private val worker=BoundedEventWorker<Delivery>("hukori-variable-events",256,4L*1024*1024,{d->
        if(lock.withLock{!closed && d.epoch==epoch})d.listeners.forEach { listener ->
            if(listener.active.get())try { listener.callback(d.occurrence) } catch(error:Throwable) { failed(error) }
        }
    },::failed)
    val overflow get()=worker.overflow.get()
    fun <T> commit(owner:String,block:()->T):T=if(owner.isEmpty())lock.withLock(block)else block()
    fun <T> batch(owner:String,block:()->T):T=commit(owner) {
        if(owner.isNotEmpty())block()else {suppressed++;try{block()}finally{suppressed--}}
    }
    fun subscribe(callback:(VariableOccurrence)->Unit):AutoCloseable=lock.withLock {
        check(!closed){"变量事件源已关闭"}
        val listener=Listener(callback);listeners.add(listener)
        AutoCloseable{lock.withLock{listener.active.set(false);listeners.remove(listener)}}
    }
    fun invalidate()=lock.withLock{epoch++}
    /** Called after the new Cell is visible, under the short commit ordering lock. */
    fun publish(owner:String,name:String,old:VariableRegistry.Cell?,next:VariableRegistry.Cell?,revision:Long,oldName:String=name) {
        if(owner.isNotEmpty())return
        lock.withLock {
            if(closed || suppressed>0 || listeners.isEmpty() || oldName==name && same(old,next))return
            val values=buildMap<String,JsonElement> {
                put("name",JsonPrimitive(name));put("oldName",JsonPrimitive(oldName));put("revision",JsonPrimitive(revision))
                put("operation",JsonPrimitive(when {old==null->"ADD";next==null->"DELETE";oldName!=name->"RENAME";else->"UPDATE"}))
                snapshot("old",old,this);snapshot("new",next,this)
            }
            val occurrence=VariableOccurrence("$session:$revision",revision,values,System.nanoTime(),VariableInvocation.current()?.token?.variableFeedback ?: VariableFeedback())
            worker.offer(Delivery(occurrence,listeners.toList(),epoch),values.toString().length*3L+512)
        }
    }
    private fun snapshot(prefix:String,cell:VariableRegistry.Cell?,out:MutableMap<String,JsonElement>) {
        val d=cell?.definition
        out["${prefix}Exists"]=JsonPrimitive(d!=null);out["${prefix}IsSet"]=JsonPrimitive(d?.isSet==true)
        out["${prefix}Type"]=d?.let{JsonPrimitive(VariableKind.of(it).label)} ?: JsonNull
        val status=when { d==null->"MISSING";d.secret->"SECRET";!d.isSet->"UNSET";d.type==VariableType.OBJECT || DictionaryValues.objects(d.dictionary)>0->"OBJECT";!fits(d)->"OVERSIZE";else->"AVAILABLE" }
        out["${prefix}ValueStatus"]=JsonPrimitive(status)
        out["${prefix}Value"]=if(status!="AVAILABLE")JsonNull else when {
            d!!.dictionary!=null->DictionaryValues.json(requireNotNull(d.dictionary))
            d.items!=null->JsonArray(requireNotNull(d.items).map{primitive(d.type,it)})
            else->primitive(d.type,d.scalar)
        }
    }
    private fun primitive(type:VariableType,value:String):JsonElement=when(type) {
        VariableType.INT64->JsonPrimitive(value.toLong());VariableType.BOOLEAN->JsonPrimitive(value.toBooleanStrict());else->JsonPrimitive(value)
    }
    private fun fits(value:VariableValue):Boolean {
        var left=32*1024L
        fun charge(size:Long):Boolean {left-=size;return left>=0}
        fun dictionary(n:DictionaryValue):Boolean {
            if(!charge(64+n.scalar.length*6L))return false
            return n.items.all(::dictionary) && n.entries.all{(k,v)->charge(k.length*6L+16) && dictionary(v)}
        }
        return charge(value.scalar.length*6L+64) && value.items.orEmpty().all{charge(it.length*6L+16)} && (value.dictionary?.let(::dictionary) ?: true)
    }
    override fun close() {lock.withLock{closed=true;epoch++;listeners.forEach{it.active.set(false)};listeners.clear()};worker.close()}
    fun awaitClosed(timeoutMs:Long)=worker.awaitClosed(timeoutMs)
    companion object {
        fun same(a:VariableRegistry.Cell?,b:VariableRegistry.Cell?):Boolean {
            if(a===b)return true
            if(a==null || b==null)return false
            val x=a.definition;val y=b.definition
            if(x.type!=y.type || x.isSet!=y.isSet || (x.items==null)!=(y.items==null))return false
            if(!x.isSet)return true
            return when(x.type) {
                VariableType.OBJECT->a.value===b.value
                VariableType.DICTIONARY->x.dictionary?.let{left->y.dictionary?.let{DictionaryValues.same(left,it)}} ?: (y.dictionary==null)
                else->x.scalar==y.scalar && x.items==y.items
            }
        }
    }
}
