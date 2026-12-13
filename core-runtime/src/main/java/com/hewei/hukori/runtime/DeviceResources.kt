package com.hewei.hukori.runtime

import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger

/** Cancellation only removes queued work. Running system calls retain ownership until they return. */
class OwnedDeviceQuery<T>(block: () -> T, private val retired: (OwnedDeviceQuery<T>) -> Unit) : Runnable {
    val future = FutureTask(Callable(block))
    private val phase = AtomicInteger() // queued, running, retired
    override fun run() {
        if(phase.compareAndSet(0,1)) try { future.run() }
        finally { phase.set(2); retired(this) }
    }
    fun cancelQueued(): Boolean {
        if(!phase.compareAndSet(0,2)) return false
        future.cancel(false); retired(this); return true
    }
}

interface DeviceQueryDispatcher {
    fun isCurrentThread():Boolean
    fun post(task:Runnable):Boolean
    fun remove(task:Runnable)
}

/** Preparation stays off the UI thread; queued delivery and actual execution have distinct owners. */
class PreparedDeviceQuery<T>(private var prepare:(()->()->T)?,private val dispatcher:DeviceQueryDispatcher,
    private val retired:(PreparedDeviceQuery<T>)->Unit):Runnable {
    val future=CompletableFuture<T>()
    private val lock=Any()
    private var phase=0 // preparing queue, preparing, UI queue, UI running, retired
    private var cancelled=false
    private var read:(()->T)?=null
    private val delivery=Runnable {
        val work=synchronized(lock) {
            if(phase!=2)return@Runnable
            if(cancelled) { finish();return@Runnable }
            phase=3;requireNotNull(read).also { read=null }
        }
        try { future.complete(work()) } catch(t:Throwable) { future.completeExceptionally(t) }
        finally { finish() }
    }
    override fun run() {
        val work=synchronized(lock) {
            if(phase!=0)return
            if(cancelled) { finish();return }
            phase=1;requireNotNull(prepare).also { prepare=null }
        }
        try {
            val result=work()
            synchronized(lock) {
                if(cancelled) { finish();return }
                read=result;phase=2
                if(!dispatcher.post(delivery))throw CapabilityUnavailable("系统 UI 线程不可用")
            }
        } catch(t:Throwable) { future.completeExceptionally(t);finish() }
    }
    private fun finish() = synchronized(lock) {
        if(phase==4)return@synchronized
        phase=4;read=null;prepare=null;retired(this)
    }
    /** A running prepare/read retains this owner until its finally block, even after logical cancel. */
    fun cancel(removePreparation:(Runnable)->Unit) = synchronized(lock) {
        if(phase==4)return@synchronized
        cancelled=true;future.cancel(false)
        when(phase) {
            0 -> { removePreparation(this);finish() }
            2 -> { dispatcher.remove(delivery);finish() }
        }
    }
}

/** Per-panel power state. No wake-lock/PMS calls are permitted inside these serialized operations. */
class PanelPowerState {
    private var requested = -1
    @Volatile private var forced = false
    @Volatile var systemSleeping = false; private set
    val overriding: Boolean get() = forced && !systemSleeping
    @Synchronized fun <T> systemRequest(mode: Int, proceed: (Int) -> T): T {
        requested = mode
        return proceed(if(forced && !systemSleeping) 0 else mode)
    }
    @Synchronized fun forceOff(initialMode: Int, setMode: (Int) -> Unit) {
        if(requested < 0) requested = initialMode
        if(systemSleeping) throw CapabilityUnavailable("息屏运行已因系统休眠关闭")
        if(!forced) {
            forced = true
            try { setMode(0) } catch(t: Throwable) { forced = false; throw t }
        }
    }
    fun systemSleep() { systemSleeping = true; forced = false }
    fun stopOverriding() { forced = false }
    @Synchronized fun restore(setMode: (Int) -> Unit) {
        forced = false
        if(!systemSleeping && requested >= 0) setMode(requested)
    }
}
