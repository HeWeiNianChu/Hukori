package com.hewei.hukori.hook

import com.hewei.hukori.model.ApplicationTriggers as A
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque

class ApplicationEventStreamTest {
    private class Rig(budget: Int = 100) {
        var user=0;var revision=1L;var full=false
        val pending=ArrayDeque<()->Unit>()
        val events=ArrayList<Pair<String,String>>()
        val revisions=ArrayList<Long>()
        val problems=ArrayList<String>()
        val stream=ApplicationEventStream({user},{revision},{id,_,values,_,_,rev->events+=id to values.getValue("event").jsonPrimitive.content;revisions+=rev},
            {id,_->problems+=id},postForTest={if(full)false else {pending.add(it);true}},budgetLimit=budget)
        init {stream.configure(A.ids); listOf(A.ACTIVITY,A.PROCESS,A.PLAYBACK,A.NOTIFICATION,A.WINDOW_FOCUS,A.AUDIO_FOCUS,A.TASK,A.PACKAGE).forEach(stream::begin)}
        fun drain(){while(pending.isNotEmpty())pending.removeFirst().invoke()}
    }
    private val owner=ApplicationObservations.Owner("test.app",0)
    private val process=ApplicationObservations.Process(10001,42,7,0,"test.app","test.app",setOf("test.app"))
    @Test fun processFailureStopsOnlyItsDependentsAndLeavesOtherSourcesLive() {
        val r=Rig();r.stream.invalid(A.PROCESS,"lost source")
        assertEquals(setOf(A.PROCESS,A.RUNNING,A.PLAYBACK),r.problems.toSet())
        r.stream.send(r.stream.stamp(A.WINDOW_FOCUS)){window(0,owner)};r.drain()
        assertEquals(listOf(A.WINDOW_FOCUS to "GAIN"),r.events)
        assertFalse(r.stream.healthy(A.PLAYBACK));assertTrue(r.stream.healthy(A.ACTIVITY));assertEquals("lost source",r.stream.failure(A.PLAYBACK))
    }
    @Test fun callbackFailureAndBudgetOverflowAreSourceLocal() {
        val r=Rig();r.stream.send(r.stream.stamp(A.NOTIFICATION),101){error("not reached")}
        r.stream.send(r.stream.stamp(A.AUDIO_FOCUS)){error("bad focus snapshot")}
        r.stream.send(r.stream.stamp(A.WINDOW_FOCUS)){window(0,owner)};r.drain()
        assertEquals(setOf(A.NOTIFICATION,A.AUDIO_FOCUS),r.problems.toSet())
        assertEquals(listOf(A.WINDOW_FOCUS to "GAIN"),r.events)
    }
    @Test fun oldRevisionKeepsEventsAndTheirOriginalIdentityForTheConsumerGate() {
        val r=Rig();val before=r.stream.stamp(A.PROCESS)
        r.stream.send(before){processStarted(process)};r.revision++;r.drain()
        assertEquals(setOf(A.PROCESS to "STARTED", A.RUNNING to "STARTED"), r.events.toSet())
        assertEquals(listOf(1L,1L),r.revisions)
        r.events.clear();r.revisions.clear()
        r.stream.send(r.stream.stamp(A.PROCESS)){processStopped(process)};r.drain()
        assertEquals(setOf(A.PROCESS to "STOPPED",A.RUNNING to "STOPPED"),r.events.toSet())
        assertEquals(listOf(2L,2L),r.revisions)
    }
    @Test fun retiredAndDifferentUserSnapshotsCannotPoisonTheNewBaseline() {
        for(changeUser in listOf(false,true)) {
            val r=Rig();r.stream.send(r.stream.stamp(A.PROCESS)){processStarted(process)}
            if(changeUser)r.user=10 else r.stream.retire(A.PROCESS)
            r.drain();r.user=0
            r.stream.send(r.stream.stamp(A.PROCESS)){processStopped(process)};r.drain()
            assertTrue(r.events.isEmpty())
        }
    }
    @Test fun queueRejectionInvalidatesTheSourceAndItsPendingSnapshots() {
        val r=Rig();r.stream.send(r.stream.stamp(A.WINDOW_FOCUS)){window(0,owner)}
        r.full=true;r.stream.send(r.stream.stamp(A.WINDOW_FOCUS)){window(0,null)}
        r.full=false;r.drain();assertTrue(r.events.isEmpty());assertFalse(r.stream.healthy(A.WINDOW_FOCUS))
        assertTrue(r.stream.healthy(A.PROCESS))
    }
    @Test fun budgetIsReleasedAfterDiscardAndCloseRejectsLateWork() {
        val r=Rig();r.stream.send(r.stream.stamp(A.NOTIFICATION),100){emptyList()};r.stream.retire(A.NOTIFICATION);r.drain()
        r.stream.send(r.stream.stamp(A.NOTIFICATION),100){emptyList()};r.drain();assertTrue(r.problems.isEmpty())
        r.stream.send(r.stream.stamp(A.WINDOW_FOCUS)){window(0,owner)};r.stream.close();r.drain();assertTrue(r.events.isEmpty())
    }
    @Test fun ownerCancellationUnwindsPrivacyTransactionsWithoutApplyingTheChange() {
        val owner=SourceResources();val transactions=PrivacyTransactions();val receiver=Any();var applies=0
        val row=PrivacyObservations.Snapshot(PrivacyObservations.Key(10001,"test.app",27,"default:0",null),false)
        val observer=owner.observer(object:SystemEventSources.Observer {
            override fun before(receiver:Any?,args:Array<Any?>):Any=transactions.enter(receiver!!){row}
            override fun cancelled(state:Any?){assertTrue(transactions.leave(state as PrivacyTransactions.Ticket))}
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?){applies++}
        })
        val state=observer.before(receiver,emptyArray());owner.close();observer.after(receiver,emptyArray(),state,null,null)
        assertEquals(0,applies)
        assertTrue(transactions.leave(transactions.enter(receiver){row.copy(active=true)}))
    }
    @Test fun actualWorkerExitsOnEveryRetirementAndLateCaptureCannotRestartIt() {
        repeat(8) {
            val delivered=java.util.concurrent.CountDownLatch(1)
            val callbackThread=java.util.concurrent.atomic.AtomicReference<Thread>()
            val problems=java.util.concurrent.atomic.AtomicInteger()
            val stream=ApplicationEventStream({0},{1},{_,_,_,_,_,_->callbackThread.set(Thread.currentThread());delivered.countDown()}, {_,_->problems.incrementAndGet()})
            stream.configure(setOf(A.WINDOW_FOCUS));stream.begin(A.WINDOW_FOCUS)
            val stamp=stream.stamp(A.WINDOW_FOCUS)
            try {
                stream.send(stamp){window(0,owner)}
                assertTrue(delivered.await(3,java.util.concurrent.TimeUnit.SECONDS))
            } finally {stream.close()}
            assertFalse(callbackThread.get().isAlive)
            stream.send(stamp){error("closed worker must not execute")}
            stream.captureFailed(A.WINDOW_FOCUS,"old callback")
            assertEquals(0,problems.get())
        }
    }

    @Test fun unrelatedSelectionAndRetirementKeepExistingSourceEventsAndDropItsOwnOldBaseline() {
        val r=Rig()
        r.stream.send(r.stream.stamp(A.PROCESS)){processStarted(process)}
        r.stream.send(r.stream.stamp(A.WINDOW_FOCUS)){window(0,owner)}
        r.stream.configure(setOf(A.PROCESS,A.RUNNING))
        r.stream.retire(A.WINDOW_FOCUS)
        r.revision++
        r.drain()
        assertEquals(setOf(A.PROCESS to "STARTED",A.RUNNING to "STARTED"),r.events.toSet())
        r.events.clear()
        r.stream.configure(setOf(A.PROCESS,A.RUNNING,A.WINDOW_FOCUS))
        r.stream.begin(A.WINDOW_FOCUS)
        r.stream.send(r.stream.stamp(A.WINDOW_FOCUS)){window(0,owner)}
        r.stream.send(r.stream.stamp(A.PROCESS)){processStopped(process)}
        r.drain()
        assertEquals(setOf(A.WINDOW_FOCUS to "GAIN",A.PROCESS to "STOPPED",A.RUNNING to "STOPPED"),r.events.toSet())
    }

}
