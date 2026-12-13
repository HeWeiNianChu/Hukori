package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque

class KeepAwakeControllerTest {
    private fun plan(vararg values:Pair<String,String>)=SystemControls.parse(ScriptNode(provider=SystemControls.AWAKE,configuration=values.associate { it.first to JsonPrimitive(it.second) }))
    private class Platform:KeepAwakePlatform {
        var now=100L;var on=true
        var reads=0;var subscriptions=0;var locks=0;var alarms=0;var at=0L
        var failSourceClose=false;var failRegistration=false;var early:Boolean?=null
        lateinit var event:(Boolean?)->Unit
        lateinit var deadlineEvent:()->Unit
        val queue=ArrayDeque<()->Unit>()
        override fun interactive():Boolean { reads++;return on }
        override fun subscribe(event:(Boolean?)->Unit):AutoCloseable {
            this.event=event;subscriptions++;early?.let(event)
            val handle=AutoCloseable { if(failSourceClose)error("source cleanup failed");subscriptions-- }
            if(failRegistration)throw ControlBindingFailure(handle,IllegalStateException("registration partially failed"))
            return handle
        }
        override fun acquire():AutoCloseable { locks++;return AutoCloseable { locks-- } }
        override fun deadline(at:Long,event:()->Unit):AutoCloseable { this.at=at;deadlineEvent=event;alarms++;return AutoCloseable { alarms-- } }
        fun drain() { while(queue.isNotEmpty())queue.removeFirst().invoke() }
        fun controller()=KeepAwakeController(this,{now}) { queue.addLast(it) }
    }
    @Test fun productionControllerReusesSourceAndReleasesSleepAlarmAndWakeLock() {
        val p=Platform();val c=p.controller()
        c.configure(plan("duration" to "TIMED","seconds" to "10","afterSleep" to "RESUME"),RunToken())
        assertEquals(1,p.subscriptions);assertEquals(1,p.locks);assertEquals(10100L,p.at)
        p.now=1000;p.event(false);p.drain();assertEquals(0,p.locks);assertTrue(c.snapshot().enabled)
        p.now=8000;p.event(true);p.drain();assertEquals(1,p.locks);assertEquals(10100L,p.at)
        assertEquals(1,p.reads)
        p.now=10100;p.deadlineEvent();p.drain()
        assertTrue(c.idle);assertEquals(0,p.locks);assertEquals(0,p.alarms);assertEquals(0,p.subscriptions)
        p.event(true);p.drain();assertFalse(c.snapshot().enabled);assertEquals(0,p.locks)
    }
    @Test fun endOnSleepCannotBeUndoneByRapidWakeAndEventsAreCoalesced() {
        val p=Platform();val c=p.controller();c.configure(plan(),RunToken())
        p.event(false);repeat(1000) { p.event(true) }
        assertEquals(1,p.queue.size);p.drain();assertTrue(c.idle);assertEquals(0,p.locks)
    }
    @Test fun replacementKeepsOneSourceAndOldAlarmCannotExpireNewConfiguration() {
        val p=Platform();val c=p.controller()
        c.configure(plan("duration" to "TIMED","seconds" to "1"),RunToken());val stale=p.deadlineEvent
        p.now=500;c.configure(plan("duration" to "TIMED","seconds" to "10"),RunToken())
        assertEquals(1,p.subscriptions);assertEquals(1,p.alarms);assertEquals(1,p.locks)
        p.now=1500;stale();assertTrue(p.queue.isEmpty());assertTrue(c.snapshot().active)
        c.configure(plan("operation" to "DISABLE"),RunToken());assertTrue(c.idle)
    }
    @Test fun registrationCallbackBeatsBaselineAndPartialFailureRetainsRetryHandle() {
        val p=Platform().apply { early=false };val c=p.controller()
        c.configure(plan("afterSleep" to "RESUME"),RunToken());p.drain()
        assertFalse(c.snapshot().active);assertEquals(0,p.locks);c.close();assertTrue(c.idle)
        val bad=Platform().apply { failRegistration=true;failSourceClose=true;early=true };val failed=bad.controller()
        assertThrows(ControlBindingFailure::class.java) { failed.configure(plan(),RunToken()) }
        assertFalse(failed.idle);assertFalse(failed.snapshot().enabled);assertEquals(0,bad.locks)
        bad.failSourceClose=false;failed.close();bad.drain();assertTrue(failed.idle);assertEquals(0,bad.subscriptions)
    }
    @Test fun oneCleanupFailureDoesNotPreventOtherOwnedResourcesBeingReleased() {
        val p=Platform();val c=p.controller();c.configure(plan("duration" to "TIMED"),RunToken())
        p.failSourceClose=true
        assertThrows(IllegalStateException::class.java) { c.close() }
        assertEquals(0,p.locks);assertEquals(0,p.alarms);assertEquals(1,p.subscriptions);assertFalse(c.idle)
        p.failSourceClose=false;c.close();assertTrue(c.idle)
    }
    @Test fun unknownSourceReleasesOnlyTheLockAndValidEventRestoresOriginalDeadline() {
        val p=Platform();val c=p.controller()
        c.configure(plan("duration" to "TIMED","seconds" to "10","afterSleep" to "RESUME"),RunToken())
        p.now=1000;p.event(null)
        assertFalse(c.snapshot().ready);assertFalse(c.snapshot().active);assertTrue(c.snapshot().enabled)
        p.drain();assertEquals(0,p.locks);assertEquals(1,p.alarms);assertEquals(1,p.subscriptions)
        p.now=2000;p.event(true);p.drain()
        assertEquals(1,p.locks);assertEquals(10100L,p.at);assertEquals(1,p.reads)
        c.configure(plan("operation" to "TOGGLE"),RunToken());assertTrue(c.idle)
    }
    @Test fun earlyInvalidityCannotBeOverwrittenByBaselineAndDeadlineLogicalStateDoesNotWaitForQueue() {
        val p=Platform();val c=p.controller()
        c.configure(plan("duration" to "TIMED","seconds" to "1","afterSleep" to "RESUME"),RunToken())
        p.now=1100;p.deadlineEvent()
        assertFalse(c.snapshot().enabled);assertEquals(1,p.locks);assertEquals(1,p.queue.size)
        p.drain();assertTrue(c.idle)
        val state=KeepAwakeState {0};val epoch=state.beginSource();state.event(epoch,null)
        state.configure(true,true,null);state.initialize(epoch,true)
        assertFalse(state.snapshot().ready);assertFalse(state.wantsLock())
        state.event(epoch,true);assertTrue(state.snapshot().ready);assertTrue(state.wantsLock())
    }
}
