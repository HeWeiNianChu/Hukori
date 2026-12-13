package com.hewei.hukori.hook

import java.util.concurrent.*

/** One FIFO for callbacks to the system, without per-peer lanes or cancellable send tickets. */
internal class InputReplyQueue : AutoCloseable {
    private val lock=Any()
    private val runningHere=ThreadLocal<Boolean>()
    private var count=0
    private var closed=false
    private val executor=ThreadPoolExecutor(1,1,10,TimeUnit.SECONDS,ArrayBlockingQueue(64),
        { r -> Thread({ runningHere.set(true);try { r.run() } finally { runningHere.remove() } },"hukori-input-reply").apply { isDaemon=true } }).apply { allowCoreThreadTimeOut(true) }

    fun submit(reserved:Int=0,block:()->Unit) {
        synchronized(lock) {
            if(closed || count>=64-reserved)throw RejectedExecutionException("输入回执队列已满或关闭")
            count++
            try { executor.execute {
                try { block() } finally { synchronized(lock) { count-- } }
            } } catch(t:Throwable) { count--;throw t }
        }
    }
    fun isIdle()=synchronized(lock) { count==0 } && executor.activeCount==0 && executor.queue.isEmpty()
    fun awaitClosed(timeoutMs:Long):Boolean {
        if(runningHere.get()==true)return false
        runningHere.remove()
        return executor.awaitTermination(timeoutMs.coerceAtLeast(0),TimeUnit.MILLISECONDS)
    }
    override fun close() { synchronized(lock) { closed=true;executor.shutdown() } }
}
