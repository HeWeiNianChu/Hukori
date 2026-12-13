package com.hewei.hukori.hook

import com.hewei.hukori.runtime.RunToken
import com.hewei.hukori.runtime.awaitCompletion
import java.util.concurrent.*

/** Isolates blocking peer Binder calls; cancellation can finish while an entered call unwinds. */
internal class ScreenPeerReads : AutoCloseable {
    private val executor=ThreadPoolExecutor(0,1,10,TimeUnit.SECONDS,ArrayBlockingQueue<Runnable>(4),
        { r -> Thread(r,"hukori-screen-transfer").apply{isDaemon=true} })
    fun <T> read(token:RunToken,deadline:Long,block:()->T):T {
        token.check()
        val task=FutureTask(Callable {token.check();block()})
        executor.execute(task)
        try {return token.awaitCompletion(task,(deadline-System.nanoTime()).coerceAtLeast(0))}
        finally {if(!task.isDone)task.cancel(false);executor.remove(task)}
    }
    fun isIdle()=executor.activeCount==0 && executor.queue.isEmpty()
    override fun close() {executor.shutdownNow().forEach { (it as? Future<*>)?.cancel(false) }}
}
