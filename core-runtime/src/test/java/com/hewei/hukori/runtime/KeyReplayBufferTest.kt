package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test

class KeyReplayBufferTest {
    private class Clock {
        var now=1000L
        val tasks=LinkedHashMap<Runnable,Long>()
        fun runNext(){val next=tasks.minByOrNull{it.value} ?: error("no callback");tasks.remove(next.key);now=maxOf(now,next.value);next.key.run()}
    }
    private fun frame(name:String,time:Long)=KeyInputCapture.Frame(name,setOf(1),time,0,true)
    @Test fun eventTimeSpacingContinuesAcrossEmptyQueueWhileAKeyIsHeld() {
        val clock=Clock();val got=ArrayList<Pair<String,Long>>();var held=false;var releases=0
        val q=KeyReplayBuffer<String>({clock.now},{at,r->clock.tasks[r]=at},{clock.tasks.remove(it)},{releases++},
            {f,offset,valid->assertTrue(valid());got.add(f.event to (f.time+offset));held=f.event=="down"},{held=false},{held},{},{throw it})
        q.offer(listOf(frame("down",100)));clock.runNext();assertTrue(q.idle());assertTrue(clock.tasks.isEmpty())
        q.offer(listOf(frame("up",180)));clock.runNext()
        assertEquals(listOf("down" to 1000L,"up" to 1080L),got);assertEquals(2,releases)
        q.close();clock.runNext();assertTrue(q.terminated.isDone)
    }
    @Test fun cancellationDuringSubmissionFencesTheRemainingWriteAndClosesOnce() {
        val clock=Clock();var writes=0;var releases=0;var resets=0
        lateinit var q:KeyReplayBuffer<String>
        q=KeyReplayBuffer({clock.now},{at,r->clock.tasks[r]=at},{clock.tasks.remove(it)},{releases++},
            {_,_,valid->assertTrue(valid());q.cancel();assertFalse(valid());if(valid())writes++},{resets++},{false},{},{throw it})
        q.offer(listOf(frame("down",100),frame("up",150)));clock.runNext();clock.runNext()
        assertEquals(0,writes);assertEquals(2,releases);assertEquals(1,resets);assertTrue(q.idle());assertTrue(clock.tasks.isEmpty())
    }
    @Test fun overloadRejectsBeforeOwnershipTransferAndUnknownWriteIsNotRetried() {
        val clock=Clock();var writes=0;var releases=0;var errors=0;var resets=0
        val q=KeyReplayBuffer<String>({clock.now},{at,r->clock.tasks[r]=at},{clock.tasks.remove(it)},{releases++},
            {_,_,_->writes++;error("unknown")},{resets++},{false},{},{errors++},capacity=2)
        assertTrue(q.offer(listOf(frame("down",100),frame("up",150))))
        assertFalse(q.offer(listOf(frame("overflow",180))));assertEquals(0,releases)
        clock.runNext();clock.runNext()
        assertEquals(1,writes);assertEquals(2,releases);assertEquals(1,errors);assertEquals(1,resets)
        assertTrue(clock.tasks.isEmpty());assertTrue(q.idle())
    }
    @Test fun unpluggingOneDeviceCannotDiscardAnotherDevicesPendingRelease() {
        val clock=Clock();val sent=ArrayList<String>();val reset=ArrayList<Int>();val released=ArrayList<String>()
        val q=KeyReplayBuffer<String>({clock.now},{at,r->clock.tasks[r]=at},{clock.tasks.remove(it)},released::add,
            {f,_,valid->if(valid())sent.add(f.event)},{error("global reset")},{true},{},{throw it},
            deviceOf={it.first().digitToInt()},resetDevice=reset::add)
        q.offer(listOf(frame("1-down",100),frame("2-up",150),frame("1-up",180)))
        q.cancelDevice(1);clock.runNext();clock.runNext()
        assertEquals(listOf(1),reset);assertEquals(listOf("2-up"),sent)
        assertEquals(setOf("1-down","1-up","2-up"),released.toSet());assertTrue(q.idle())
    }
    @Test fun notificationFailureCannotEscapeTheWorkerOrPreventNextEvent() {
        val clock=Clock();var sent=0;var failed=0
        val q=KeyReplayBuffer<String>({clock.now},{at,r->clock.tasks[r]=at},{clock.tasks.remove(it)},{},
            {_,_,_->sent++},{},{false},{error("notification")},{failed++})
        q.offer(listOf(frame("down",100),frame("up",120)));clock.runNext();clock.runNext()
        assertEquals(2,sent);assertEquals(2,failed);assertTrue(q.idle())
    }
    @Test fun postingFailureLeavesOwnershipWithCallerAndCloseRecordsCleanupFailure() {
        var released=0;var errors=0
        val q=KeyReplayBuffer<String>({1000},{_,_->error("handler stopped")},{},{released++},
            {_,_,_->fail()},{fail()},{false},{},{errors++})
        assertFalse(q.offer(listOf(frame("down",100))));assertEquals(0,released)
        q.close();assertTrue(q.terminated.isCompletedExceptionally);assertEquals(2,errors)
    }
    @Test fun failedDeviceCancellationStillBalancesOtherDevicesAndFailsRetirement() {
        val clock=Clock();var balances=0;var errors=0
        val q=KeyReplayBuffer<String>({clock.now},{at,r->clock.tasks[r]=at},{clock.tasks.remove(it)},{},
            {_,_,_->},{balances++},{false},{},{errors++},deviceOf={1},resetDevice={error("device cancel failed")})
        q.cancelDevice(1)
        val waiting=q.whenIdle()
        clock.runNext();clock.runNext()
        assertEquals(1,balances);assertEquals(1,errors)
        assertTrue(waiting.isCompletedExceptionally);assertTrue(q.whenIdle().isCompletedExceptionally)
        assertFalse(q.offer(listOf(frame("new",100))))
        q.close();clock.runNext();assertTrue(q.terminated.isCompletedExceptionally)
    }
}
