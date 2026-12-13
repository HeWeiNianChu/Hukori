@file:Suppress("UNUSED_PARAMETER")
package com.hewei.hukori.hook

import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.runtime.HukoriMethodContracts
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference

class HukoriNotificationContractsTest {
    class Notice
    class OldRecord(@JvmField val sbn:Notice)
    class NewRecord(private val value:Notice) {fun getSbn()=value}
    class WrongRecord(@JvmField val sbn:String)
    open class OldCancel {var args=listOf<Any?>();fun cancelNotificationWithTag(pkg:String,tag:String?,id:Int,user:Int) {args=listOf(pkg,tag,id,user)} }
    class NewCancel:OldCancel() {fun cancelNotificationWithTag(pkg:String,op:String,tag:String?,id:Int,user:Int) {args=listOf(pkg,op,tag,id,user)} }
    class WrongCancel {fun cancelNotificationWithTag(pkg:String,tag:String?,id:Int,user:Int)=false}
    @Test fun recordAndCancelFamiliesAreExactAndPreserveUserAndOpPackage() {
        val notice=Notice()
        for(record in listOf(OldRecord(notice),NewRecord(notice)))assertSame(notice,HukoriNotificationContracts.record(record.javaClass,Notice::class.java).read(record))
        assertThrows(NoSuchFieldException::class.java) { HukoriNotificationContracts.record(WrongRecord::class.java,Notice::class.java) }
        for(target in listOf(OldCancel(),NewCancel())) {
            val route=HukoriNotificationContracts.cancel(target.javaClass);assertTrue(target.args.isEmpty())
            HukoriMethodContracts.invoke(route.method,target,*route.arguments("owner","android",null,5,10))
            assertEquals(if(target is NewCancel)listOf("owner","android",null,5,10) else listOf("owner",null,5,10),target.args)
        }
        assertThrows(NoSuchMethodException::class.java) { HukoriNotificationContracts.cancel(WrongCancel::class.java) }
    }
    @Test fun timedOutQueuedReadIsRemovedAndLateRunnableDoesNotReadOrLeakAdmission() {
        val gate=GenerationGate();var queued:Runnable?=null;var removed=0;var reads=0
        assertThrows(TimeoutException::class.java) {
            HukoriReadinessDispatch.read(gate,{queued=it;true},{assertSame(queued,it);removed++},1) {reads++}
        }
        assertEquals(0L,gate.active);assertEquals(1,removed);queued!!.run();assertEquals(0,reads)
    }
    @Test fun timeoutKeepsActuallyRunningReadOwnedUntilPhysicalExit() {
        val gate=GenerationGate();val entered=CountDownLatch(1);val release=CountDownLatch(1);val exited=CountDownLatch(1)
        val worker=AtomicReference<Thread>();var removed=0
        try {
            assertThrows(TimeoutException::class.java) {
                HukoriReadinessDispatch.read(gate,{task->
                    worker.set(Thread { try {task.run()} finally {exited.countDown()} }.apply {start()})
                    assertTrue(entered.await(3,TimeUnit.SECONDS));true
                },{removed++},1) { entered.countDown();assertTrue(release.await(3,TimeUnit.SECONDS));42 }
            }
            assertEquals(1L,gate.active);assertEquals(0,removed);assertTrue(gate.pause())
        } finally {release.countDown()}
        assertTrue(exited.await(3,TimeUnit.SECONDS));assertEquals(0L,gate.active)
    }
    @Test fun readinessFailureAndRejectedDispatchReleaseTheirOwnLease() {
        val gate=GenerationGate()
        assertThrows(IllegalStateException::class.java) { HukoriReadinessDispatch.read(gate,{false},{},1) {error("unused")} }
        assertEquals(0L,gate.active)
        assertThrows(ExecutionException::class.java) { HukoriReadinessDispatch.read(gate,{it.run();true},{},100) {error("read failed")} }
        assertEquals(0L,gate.active)
    }
}
