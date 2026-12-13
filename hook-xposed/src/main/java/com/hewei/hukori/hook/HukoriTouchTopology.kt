package com.hewei.hukori.hook

import com.hewei.hukori.model.DeviceDisplay
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal data class HukoriTouchTargets(val displays:List<DeviceDisplay>,val revision:Long=0)

/** Two bounded topology snapshots. Display events invalidate them; only a real query refreshes. */
internal class HukoriTouchTopology(private val fetch:(Boolean)->List<DeviceDisplay>,
    private val register:(()->Unit)->Unit,private val unregister:()->Unit):AutoCloseable {
    private class Scope { val lock=ReentrantLock();@Volatile var value:HukoriTouchTargets?=null }
    private val main=Scope();private val all=Scope()
    private val lifecycle=ReentrantLock()
    private val revision=AtomicLong()
    @Volatile private var ready=false
    @Volatile private var closed=false
    private var attempted=false
    private fun invalidate() { revision.incrementAndGet();main.value=null;all.value=null }
    private fun observe() {
        if(ready)return
        lifecycle.withLock {
            check(!closed)
            if(ready)return
            if(attempted) { unregister();attempted=false }
            attempted=true
            try { register(::invalidate);ready=true }
            catch(t:Throwable) {
                try { unregister();attempted=false } catch(cleanup:Throwable) { if(t!==cleanup)t.addSuppressed(cleanup) }
                throw t
            }
        }
    }
    fun read(mainOnly:Boolean):HukoriTouchTargets {
        check(!closed);observe()
        val scope=if(mainOnly)main else all
        scope.value?.takeIf(::valid)?.let { return it }
        return scope.lock.withLock {
            scope.value?.takeIf(::valid)?.let { return@withLock it }
            val ticket=revision.get()
            val found=fetch(mainOnly).toList()
            check(found.size<=128 && found.map { it.id }.toSet().size==found.size) { "触摸显示拓扑不唯一或超出预算" }
            val result=HukoriTouchTargets(found,ticket)
            if(!valid(result))throw CapabilityUnavailable("显示来源已变化，请重新执行")
            scope.value=result;result
        }
    }
    fun valid(target:HukoriTouchTargets)=ready && !closed && revision.get()==target.revision
    override fun close()=lifecycle.withLock {
        closed=true;ready=false;invalidate()
        if(attempted) { unregister();attempted=false }
    }
}
