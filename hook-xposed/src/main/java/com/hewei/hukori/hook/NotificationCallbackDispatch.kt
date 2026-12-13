package com.hewei.hukori.hook

import com.hewei.hukori.ipc.GenerationGate
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/** Count queued clicks as in-flight module work until the broadcast really finishes. */
internal fun dispatchNotificationCallback(gate:GenerationGate,executor:Executor,finish:()->Unit,work:()->Unit):Boolean {
    if(!gate.enter()) { finish();return false }
    val completed=AtomicBoolean()
    fun complete() {
        if(completed.compareAndSet(false,true))try { finish() } finally { gate.leave() }
    }
    try { executor.execute { try { work() } finally { complete() } } }
    catch(t:Throwable) { complete();throw t }
    return true
}
