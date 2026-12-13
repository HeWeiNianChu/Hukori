package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class ScreenContentEngineTest {
    private class Clock : ScreenTaskQueue {
        data class Work(val time:Long,val task:()->Unit,var cancelled:Boolean=false)
        var time=0L;val work=ArrayList<Work>()
        override fun post(delayMs:Long,task:()->Unit):AutoCloseable {val item=Work(time+delayMs,task);work+=item;return AutoCloseable{item.cancelled=true}}
        fun advance(ms:Long) {val end=time+ms;while(true){val item=work.filter{!it.cancelled&&it.time<=end}.minByOrNull{it.time}?:break;work.remove(item);time=item.time;item.task()};time=end}
        fun live()=work.count{!it.cancelled}
        override fun close(){work.clear()}
    }
    private class Port : ScreenContentPort {
        var reads=0;var interests=emptyList<ScreenQuery>();var changed:(ScreenChange)->Unit={};var text="";var complete=true;var interactive=true;var customNodes:List<ScreenNode>?=null;var lastQuery:ScreenQuery?=null;var issues=emptyList<ScreenIssue>();var onRead:(()->Unit)?=null;var applyScope=false
        override fun setInterests(queries:List<ScreenQuery>,changed:(ScreenChange)->Unit){interests=queries;this.changed=changed}
        override fun capture(query:ScreenQuery,token:RunToken):ScreenSnapshot {reads++;lastQuery=query;return ScreenSnapshot(capturedAt=1,capturedNanos=2,durationNanos=1,userId=0,displayId=0,generation=reads.toLong(),
            windows=listOf(ScreenWindow(1,0,1,"app",bounds=ScreenRect(0,0,100,100))),nodes=customNodes ?: if(text.isEmpty())emptyList()else listOf(ScreenNode("1",1,1,packageName="app",text=text)),complete=complete,issues=issues).let { if(applyScope)it.withReadScope(query)else it }.also { onRead?.invoke() }}
        override fun isInteractive()=interactive
        override fun close(){}
        fun change(){changed(ScreenChange(0,1,packageName="app"))}
    }
    private val query=ScreenQuery(text=TextMatchSpec(listOf("target")))
    @Test fun rawObserverHasNoSyntheticInitialSampleAndPreservesEverySourceSignal() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock)
        val events=ArrayList<ScreenChange>()
        try {
            val lease=engine.observeChanges("radar",ScreenQuery(packages=setOf("app"))){events+=it}
            clock.advance(100000);assertEquals(0,port.reads);assertEquals(0,clock.live());assertTrue(events.isEmpty())
            port.changed(ScreenChange(1,packageName="app"));port.changed(ScreenChange(0,packageName="other"))
            assertTrue(events.isEmpty())
            val changes=(1..100).map { ScreenChange(0,1,capturedNanos=it.toLong(),packageName="app",eventType=32) }
            changes.forEach(port.changed)
            assertEquals(changes,events);assertEquals(0,clock.live());assertEquals(0,port.reads)
            port.interactive=false
            port.changed(ScreenChange(0,resynchronize=true))
            assertEquals(101,events.size);assertEquals(0,port.reads)
            lease.close();port.change();assertEquals(101,events.size);assertTrue(port.interests.isEmpty())
        } finally {engine.close()}
    }
    @Test fun rawEventsCoexistWithInputSnapshotsAndTheOriginalTextDeduplication() {
        val clock=Clock();val port=Port().apply{text="target"};val engine=ScreenContentEngine(port,clock)
        var raw=0;var hits=0;var snapshots=0
        try {
            val radar=engine.observeChanges("radar",ScreenQuery()){raw++}
            engine.subscribe("text",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE,ScreenOccurrence.APPEARED_OR_CHANGED)){hits++}
            val input=engine.observe("input",ScreenQuery()){snapshots++}
            clock.advance(0)
            assertEquals(0,raw);assertEquals(1,port.reads);assertEquals(1,hits);assertEquals(1,snapshots)
            repeat(100){port.change()}
            assertEquals(100,raw);assertEquals(1,clock.live())
            clock.advance(0)
            assertEquals(2,port.reads);assertEquals(1,hits);assertEquals(2,snapshots)
            radar.close();input.close();port.text="target changed";port.change();clock.advance(0)
            assertEquals(100,raw);assertEquals(2,hits);assertEquals(2,snapshots)
        } finally {engine.close()}
    }
    @Test fun failedSourceUnregistrationKeepsAnExplicitRetryWithoutRevivingTheOldCallback() {
        val clock=Clock();val port=Port();var reject=true
        val source=object:ScreenContentPort by port {
            override fun setInterests(queries:List<ScreenQuery>,changed:(ScreenChange)->Unit) {
                if(queries.isEmpty() && reject){reject=false;error("unregister failed")}
                port.setInterests(queries,changed)
            }
        }
        val engine=ScreenContentEngine(source,clock);var oldEvents=0;var newEvents=0
        try {
            val old=engine.observeChanges("same",ScreenQuery()){oldEvents++}
            assertThrows(IllegalStateException::class.java){old.close()}
            port.change();assertEquals(0,oldEvents);assertFalse(port.interests.isEmpty())
            val fresh=engine.observeChanges("same",ScreenQuery()){newEvents++}
            old.close();old.close();port.change()
            assertEquals(0,oldEvents);assertEquals(1,newEvents);assertFalse(port.interests.isEmpty())
            fresh.close();assertTrue(port.interests.isEmpty());assertEquals(0,clock.live());assertEquals(0,port.reads)
        } finally {engine.close()}
    }
    @Test fun mergedSnapshotRetainsToolMetadataOnlyWhileItsOwnerNeedsIt() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock)
        try {
            engine.observe("input",ScreenQuery()){}
            val tool=engine.observe("tool",ScreenQuery(toolTextMetadata=true,characterBounds=true)){}
            clock.advance(0)
            assertEquals(1,port.reads);assertTrue(port.lastQuery!!.toolTextMetadata);assertTrue(port.lastQuery!!.characterBounds)
            tool.close();port.change();clock.advance(0)
            assertEquals(2,port.reads);assertFalse(port.lastQuery!!.toolTextMetadata);assertFalse(port.lastQuery!!.characterBounds)
        } finally {engine.close()}
    }
    @Test fun immediateReadLeavesConsistencyRecoveryToItsSourceAndKeepsTheLease() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000}
        port.text="target"
        port.onRead={assertFalse(port.interests.isEmpty());clock.advance(40)}
        val result=engine.read(query.copy(timeoutMs=100),RunToken())
        assertTrue(result.complete);assertEquals("target",result.text);assertEquals(1,port.reads)
        assertEquals(100L,port.lastQuery!!.timeoutMs)
        assertTrue(port.interests.isEmpty());clock.advance(100000);assertEquals(1,port.reads);engine.close()
    }
    @Test fun sourceIncompleteResultIsNeverRetriedOutsideItsOriginalCapture() {
        for(issues in listOf(emptyList(),listOf(ScreenIssue("WINDOW_CHANGED","changed",1)),
            listOf(ScreenIssue("WINDOWS_CHANGED","changed")),listOf(ScreenIssue("MISSING_NODE","missing",1)),
            listOf(ScreenIssue("WINDOW_CHANGED","changed",1),ScreenIssue("NODE_BUDGET","limit",1)))) {
            val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000}
            port.complete=false;port.issues=issues
            assertFalse(engine.read(query,RunToken()).complete);assertEquals(1,port.reads)
            assertTrue(port.interests.isEmpty());assertEquals(0,clock.live());engine.close()
        }
    }
    @Test fun cancellationBeforeSourceReturnsReleasesItsReadLease() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000};val token=RunToken()
        port.onRead={token.cancelled=true}
        assertThrows(java.util.concurrent.CancellationException::class.java){engine.read(query,token)}
        assertEquals(1,port.reads);assertTrue(port.interests.isEmpty());engine.close()
    }
    @Test fun inputReadPreservesItsActionLeaseAndIndependentEventObserver() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000}
        val input=engine.acquire(query,RunToken());val snapshots=ArrayList<ScreenSnapshot>()
        val observer=engine.observe("input",query){snapshots+=it};clock.advance(0)
        val before=port.reads;val observed=snapshots.size
        port.text="target"
        assertTrue(engine.read(query,RunToken()).complete);assertEquals(before+1,port.reads)
        assertEquals(observed,snapshots.size);assertFalse(port.interests.isEmpty())
        input.close();assertFalse(port.interests.isEmpty())
        port.change();clock.advance(0);assertEquals(observed+1,snapshots.size)
        assertEquals("target",snapshots.last().text)
        observer.close();assertTrue(port.interests.isEmpty());assertEquals(0,clock.live())
        val reads=port.reads;clock.advance(100000);assertEquals(reads,port.reads);engine.close()
    }
    @Test fun inputLeaseKeepsConnectionAliveWithoutPollingAndDoesNotCloseOtherOwners() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000}
        val input=engine.acquire(query,RunToken())
        engine.read(query,RunToken());assertEquals(1,port.interests.size);assertFalse(engine.isIdle())
        val watch=engine.subscribe("other",ScreenWatchSpec(query)){};clock.advance(0)
        input.close();input.close();assertEquals(1,port.interests.size)
        val before=port.reads;clock.advance(100000);assertEquals(before,port.reads)
        watch.close();assertTrue(port.interests.isEmpty());assertTrue(engine.isIdle());engine.close()
    }
    @Test fun actionObserverReceivesFocusGeometryAndEmptySnapshotsWithoutChangingTextTriggerSemantics() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000}
        val original=ScreenNode("1",1,1,packageName="app",text="target",boundsInScreen=ScreenRect(0,0,20,20))
        port.customNodes=listOf(original)
        var hits=0;val snapshots=ArrayList<ScreenSnapshot>()
        val trigger=engine.subscribe("text",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE,ScreenOccurrence.APPEARED_OR_CHANGED)){hits++}
        val observer=engine.observe("input",ScreenQuery()){snapshots+=it}
        clock.advance(0);assertEquals(1,port.reads);assertEquals(1,hits);assertEquals(1,snapshots.size)
        port.customNodes=listOf(original.copy(focused=true,boundsInScreen=ScreenRect(0,10,20,30)))
        port.change();clock.advance(0)
        assertEquals(1,hits);assertEquals(2,snapshots.size);assertTrue(snapshots.last().nodes.single().focused)
        port.customNodes=emptyList();port.complete=false;port.change();clock.advance(0)
        assertEquals(3,snapshots.size);assertFalse(snapshots.last().complete);assertTrue(snapshots.last().nodes.isEmpty())
        observer.close();observer.close();assertFalse(port.interests.isEmpty())
        port.change();clock.advance(0);assertEquals(3,snapshots.size)
        val reads=port.reads;clock.advance(100000);assertEquals(reads,port.reads)
        trigger.close();assertTrue(port.interests.isEmpty());assertEquals(0,clock.live());engine.close()
    }
    @Test fun observerCanCloseDuringCallbackAndCannotReceiveQueuedEventsAfterRemoval() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000}
        var snapshots=0;lateinit var lease:AutoCloseable
        lease=engine.observe("input",ScreenQuery()){snapshots++;lease.close()}
        clock.advance(0);port.change();clock.advance(0)
        assertEquals(1,snapshots);assertTrue(port.interests.isEmpty());engine.close()
    }
    @Test fun idleDoesNotPollAndLastRemovalCancelsPendingSampling() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000}
        clock.advance(100000);assertEquals(0,port.reads)
        val lease=engine.subscribe("one",ScreenWatchSpec(query)){}
        clock.advance(0);assertEquals(1,port.reads)
        clock.advance(100000);assertEquals(1,port.reads)
        port.change();lease.close();clock.advance(1000)
        assertEquals(1,port.reads);assertTrue(port.interests.isEmpty());assertEquals(0,clock.live())
        engine.close()
    }
    @Test fun noisyWindowSharesOneReadAcrossManyRulesAndOnlyReappearsAfterAbsence() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000};var hits=0
        val leases=(0..9).map{engine.subscribe(it.toString(),ScreenWatchSpec(query)){hits++}}
        clock.advance(0);port.reads=0;port.text="target"
        repeat(10){port.change();clock.advance(10)}
        clock.advance(200);assertEquals(1,port.reads);assertEquals(10,hits)
        port.change();clock.advance(200);assertEquals(10,hits)
        port.text="";port.change();clock.advance(200)
        port.text="target";port.change();clock.advance(200);assertEquals(20,hits)
        leases.forEach{it.close()};engine.close()
    }
    @Test fun partialNegativeDoesNotRearmOrFireDisappearAndScreenOffDoesNotRead() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000};var hits=0
        port.text="target";engine.subscribe("a",ScreenWatchSpec(query)){hits++};clock.advance(0);assertEquals(1,hits)
        port.complete=false;port.text="";port.change();clock.advance(200)
        port.complete=true;port.text="target";port.change();clock.advance(200);assertEquals(1,hits)
        val reads=port.reads;port.interactive=false;port.change();clock.advance(10000);assertEquals(reads,port.reads)
        engine.close()
    }
    @Test fun everyChangeHasNoArtificialDelayAndKeepsChangedContents() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000};val hits=ArrayList<String>()
        engine.subscribe("a",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE,ScreenOccurrence.CHANGED)){hits+=it.match.nodes.single().text!!}
        clock.advance(0);port.text="target one";port.change();clock.advance(0)
        port.text="target two";port.change();clock.advance(0);assertEquals(listOf("target two"),hits);engine.close()
    }
    @Test fun stateInvalidationsCoalesceWithoutGrowingAReadBacklog() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000}
        engine.subscribe("a",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE)){}
        repeat(1000){port.change()}
        assertEquals(0L,engine.overflows.get());assertEquals(1,clock.live())
        assertEquals(1000L,engine.counters().getValue("coalescedEvents"));engine.close()
    }
    @Test fun initialRulesShareOneCaptureAndTransientEventTextIsNotInventedGeometry() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000}
        val hits=ArrayList<ScreenContentEngine.Hit>()
        repeat(10){engine.subscribe("$it",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE)){hit->hits+=hit}}
        clock.advance(0);assertEquals(1,port.reads)
        port.changed(ScreenChange(0,1,"123",eventText=listOf("target flash"),packageName="app",eventType=16))
        clock.advance(0);assertEquals(10,hits.size)
        assertEquals("EVENT_TEXT",hits.first().match.nodes.single().source)
        assertNull(hits.first().match.nodes.single().boundsInScreen)
        assertFalse(hits.first().match.snapshot.complete)
        engine.close()
    }
    @Test fun unavailableNativeNegativeThrowsBeforeInversionCanTurnItIntoTrue() {
        val clock=Clock();val port=Port();port.complete=false
        val engine=ScreenContentEngine(port,clock){clock.time*1_000_000};val handlers=CapabilityHandlers()
        ScreenContentRuntime.register(handlers,engine){}
        val n=ScriptNode(provider=ScreenContent.MATCH,invert=true,configuration=mapOf("patterns" to kotlinx.serialization.json.JsonPrimitive("target")))
        assertThrows(CapabilityUnavailable::class.java){handlers.prepare(n)!!.execute(emptyMap(),RunToken())}
        engine.close()
    }

    @Test fun coalescedInvalidationsReadTheLatestStateWithoutAnotherExternalEvent() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000}
        var hits=0
        engine.subscribe("a",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE)){hits++}
        repeat(1000){port.change()}
        port.text="target";clock.advance(0)
        assertEquals(1,hits);assertEquals(1,port.reads);assertEquals(0,clock.live())
        engine.close()
    }
    @Test fun conditionMatchersShareTheSameAcquisitionAndTemporaryLeaseIsReleased() {
        val clock=Clock();val port=Port();port.text="target"
        val engine=ScreenContentEngine(port,clock);val handlers=CapabilityHandlers()
        ScreenContentRuntime.register(handlers,engine){}
        val token=RunToken().apply { nativeCondition=true }
        fun condition(pattern:String)=handlers.prepare(ScriptNode(provider=ScreenContent.MATCH,configuration=mapOf("patterns" to kotlinx.serialization.json.JsonPrimitive(pattern))))!!
        assertEquals(true,condition("target").execute(emptyMap(),token))
        assertEquals(false,condition("absent").execute(emptyMap(),token))
        assertEquals(1,port.reads);assertTrue(port.interests.isEmpty());engine.close()
    }
    @Test fun staleDebounceCallbackCannotConsumeNewerEventAndSubscriptionMayCloseInsideCallback() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000};var hits=0
        lateinit var lease:AutoCloseable
        lease=engine.subscribe("a",ScreenWatchSpec(query)){hits++;lease.close()}
        clock.advance(0);port.change()
        val stale=clock.work.last().task
        clock.advance(50);port.change();port.text="target"
        stale();assertEquals(1,port.reads)
        clock.advance(200);assertEquals(1,hits);assertTrue(port.interests.isEmpty());engine.close()
    }
    @Test fun screenOffCancelsInFlightCaptureAndDoesNotDeliverTheStaleHit() {
        val entered=java.util.concurrent.CountDownLatch(1);val done=java.util.concurrent.CountDownLatch(1)
        val port=object:ScreenContentPort {
            @Volatile var interactive=true
            override fun setInterests(queries:List<ScreenQuery>,changed:(ScreenChange)->Unit){}
            override fun isInteractive()=interactive
            override fun capture(query:ScreenQuery,token:RunToken):ScreenSnapshot {
                entered.countDown()
                try { while(true) { token.check(); java.util.concurrent.locks.LockSupport.parkNanos(1_000_000) } }
                finally { done.countDown() }
            }
            override fun close(){}
        }
        val engine=ScreenContentEngine(port);val hits=java.util.concurrent.atomic.AtomicInteger()
        try {
            engine.subscribe("a",ScreenWatchSpec(query)){hits.incrementAndGet()}
            assertTrue(entered.await(2,java.util.concurrent.TimeUnit.SECONDS))
            port.interactive=false;engine.changed(ScreenChange(0))
            assertTrue(done.await(2,java.util.concurrent.TimeUnit.SECONDS));assertEquals(0,hits.get())
        } finally {engine.close()}
    }

    @Test fun partialSnapshotsDoNotInventAContentChangeByLosingKnownNodes() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000};var hits=0
        val a=ScreenNode("1",1,1,packageName="app",hintText="target hint")
        val b=ScreenNode("2",1,1,packageName="app",text="target second")
        port.customNodes=listOf(a,b)
        engine.subscribe("a",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE,ScreenOccurrence.CHANGED)){hits++};clock.advance(0)
        port.complete=false;port.customNodes=listOf(a);port.change();clock.advance(0);assertEquals(0,hits)
        port.complete=true;port.customNodes=listOf(b,a);port.change();clock.advance(0);assertEquals(0,hits)
        port.customNodes=listOf(a.copy(hintText="target changed"),b);port.change();clock.advance(0);assertEquals(1,hits)
        engine.close()
    }
    @Test fun sharedCaptureKeepsEachRulesNodeLimitAndStrictestDeadline() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000};var small=0;var big=0
        port.customNodes=listOf(ScreenNode("1",1,1,packageName="app",text="other"),ScreenNode("2",1,1,packageName="app",text="target"))
        engine.subscribe("small",ScreenWatchSpec(query.copy(maxNodes=1,timeoutMs=200))){small++}
        engine.subscribe("big",ScreenWatchSpec(query.copy(maxNodes=10))){big++}
        clock.advance(0);assertEquals(0,small);assertEquals(1,big);assertEquals(200L,port.lastQuery!!.timeoutMs)
        assertEquals(1,port.reads);engine.close()
    }

    @Test fun globalWindowInvalidationsRespectPowerSavingDebounceAndDoNotSampleTimelyRulesTwice() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000};var power=0;var timely=0
        engine.subscribe("power",ScreenWatchSpec(query)){power++}
        clock.advance(0);port.reads=0;port.text="target"
        repeat(10) {port.changed(ScreenChange(0,1,packageName="unrelated-window",resynchronize=true));clock.advance(10)}
        assertEquals(0,port.reads);clock.advance(200);assertEquals(1,port.reads);assertEquals(1,power)
        engine.subscribe("timely",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE,ScreenOccurrence.CHANGED)){timely++}
        clock.advance(0);port.text="target changed";port.reads=0
        port.changed(ScreenChange(0,1,resynchronize=true));clock.advance(0)
        assertEquals(1,port.reads);assertEquals(1,timely)
        clock.advance(200);assertEquals(2,port.reads);assertEquals(1,timely);engine.close()
    }

    @Test fun alternatingPartialPagesKeepProducingChangesAndCompletionDoesNotRepeatTheLastPage() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000}
        val hits=ArrayList<String>()
        val a=ScreenNode("A",1,1,packageName="app",text="target A")
        val b=ScreenNode("B",1,1,packageName="app",text="target B")
        port.complete=false;port.customNodes=listOf(a)
        engine.subscribe("a",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE,ScreenOccurrence.CHANGED)){hits+=it.match.nodes.single().text!!}
        clock.advance(0)
        repeat(30) { index -> port.customNodes=listOf(if(index%2==0)b else a);port.change();clock.advance(0) }
        assertEquals(30,hits.size);assertEquals(List(30){if(it%2==0)"target B" else "target A"},hits)
        port.complete=true;port.change();clock.advance(0);assertEquals(30,hits.size)
        clock.advance(10000);assertEquals(32,port.reads);assertTrue(engine.isIdle());engine.close()
    }
    @Test fun combinedOccurrenceHandlesAbsentListAndBothMatchingEditorsWithoutChangingLegacyModes() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000}
        val combo=ArrayList<ScreenOccurrence>();var appeared=0;var changed=0;var disappeared=0
        engine.subscribe("combo",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE,ScreenOccurrence.APPEARED_OR_CHANGED)){combo+=it.occurrence}
        engine.subscribe("appeared",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE,ScreenOccurrence.APPEARED)){appeared++}
        engine.subscribe("changed",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE,ScreenOccurrence.CHANGED)){changed++}
        engine.subscribe("disappeared",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE,ScreenOccurrence.DISAPPEARED)){disappeared++}
        clock.advance(0)
        repeat(15) {
            port.text="target editor";port.change();clock.advance(0)
            port.text="target trigger";port.change();clock.advance(0)
            port.text="";port.change();clock.advance(0)
        }
        assertEquals(30,combo.size);assertEquals(15,appeared);assertEquals(15,changed);assertEquals(15,disappeared)
        assertEquals(List(30){if(it%2==0)ScreenOccurrence.APPEARED else ScreenOccurrence.CHANGED},combo)
        assertEquals(30L,engine.counters().getValue("filteredAppeared"))
        engine.close()
    }
    @Test fun eventDuringCaptureSchedulesOneFreshReadInsteadOfGettingLost() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000};val hits=ArrayList<String>()
        port.text="target A"
        port.onRead={port.onRead=null;port.text="target B";repeat(30){port.change()}}
        engine.subscribe("a",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE,ScreenOccurrence.APPEARED_OR_CHANGED)){hits+=it.match.nodes.single().text!!}
        clock.advance(0);assertEquals(listOf("target A","target B"),hits);assertEquals(2,port.reads)
        assertTrue(engine.isIdle());engine.close()
    }
    @Test fun incompleteCaptureWaitsForTheNextRealEventAndNeverSchedulesARetry() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000};var hits=0
        engine.subscribe("a",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE)){hits++};clock.advance(0)
        port.complete=false;port.issues=listOf(ScreenIssue("WINDOW_CHANGED","race"));port.change();clock.advance(0)
        assertEquals(2,port.reads);assertTrue(engine.isIdle());assertEquals(0,clock.live())
        port.complete=true;port.issues=emptyList();port.text="target";clock.advance(100000)
        assertEquals(0,hits);assertEquals(2,port.reads)
        port.change();clock.advance(0);assertEquals(1,hits);assertEquals(3,port.reads);engine.close()
    }
    @Test fun nodeBudgetDoesNotCreateUnproductiveRetries() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000}
        port.complete=false;port.issues=listOf(ScreenIssue("NODE_BUDGET","limit"))
        engine.subscribe("a",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE)){}
        clock.advance(100000);assertEquals(1,port.reads);assertTrue(engine.isIdle());engine.close()
    }
    @Test fun stateEventsDoNotCreateTimersToWaitForAUiUpdate() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000};var hits=0
        engine.subscribe("a",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE)){hits++};clock.advance(0)
        port.changed(ScreenChange(0,1,eventType=2048));clock.advance(0);assertEquals(0,hits)
        port.text="target";clock.advance(10000);assertEquals(0,hits);assertEquals(2,port.reads);assertTrue(engine.isIdle())
        port.changed(ScreenChange(0,1,eventType=2048));clock.advance(0);assertEquals(1,hits);engine.close()
    }
    @Test fun resettingOrUnsubscribingCancelsPendingReadsAndCannotRemoveAReplacementWatch() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000}
        val old=engine.subscribe("a",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE)){}
        old.close();assertEquals(0,clock.live())
        val replacement=engine.subscribe("a",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE)){}
        old.close();assertFalse(port.interests.isEmpty());clock.advance(0)
        port.change();engine.reset();clock.advance(10000);assertEquals(1,port.reads);assertTrue(engine.isIdle())
        replacement.close();engine.close()
    }
    @Test fun textPayloadsStayOrderedEvenThoughTheirCaptureIsShared() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000};val hits=ArrayList<String>()
        engine.subscribe("a",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE,ScreenOccurrence.APPEARED_OR_CHANGED)){hits+=it.match.nodes.single().text!!}
        clock.advance(0)
        repeat(30) {port.changed(ScreenChange(0,1,"1",eventText=listOf("target $it"),packageName="app",eventType=16))}
        port.text="target 29";clock.advance(0)
        assertEquals(List(30){"target $it"},hits);assertEquals(2,port.reads);assertEquals(0L,engine.overflows.get());engine.close()
    }
    @Test fun textOverflowIsCountedAndStillReconcilesTheFinalScreen() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000};val hits=ArrayList<String>()
        engine.subscribe("a",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE,ScreenOccurrence.APPEARED_OR_CHANGED)){hits+=it.match.nodes.single().text!!}
        clock.advance(0)
        repeat(1000) {port.changed(ScreenChange(0,1,"1",eventText=listOf("target $it"),packageName="app",eventType=16))}
        assertEquals(1,clock.live());assertEquals(256L,engine.counters().getValue("pendingTextEvents"));assertEquals(744L,engine.overflows.get())
        port.text="target final";clock.advance(0)
        assertEquals("target final",hits.last());assertEquals(257,hits.size);assertEquals(2,port.reads)
        assertEquals(0L,engine.counters().getValue("pendingTextEvents"));assertTrue(engine.isIdle());engine.close()
    }
    @Test fun largeTextPayloadsHaveAByteBudgetAndRemovalReleasesIt() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000}
        val lease=engine.subscribe("a",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE)){};clock.advance(0)
        val text="target".repeat(1365)
        repeat(100) {port.changed(ScreenChange(0,1,"1",eventText=List(16){text},eventType=16))}
        assertTrue(engine.counters().getValue("pendingTextBytes")<=1024*1024)
        assertTrue(engine.overflows.get()>0);assertEquals(1,clock.live())
        lease.close();assertEquals(0L,engine.counters().getValue("pendingTextBytes"));assertTrue(engine.isIdle());engine.close()
    }
    @Test fun matchingTextEventUsesTheCurrentRichNodeWithoutADuplicate() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000};val hits=ArrayList<ScreenContentEngine.Hit>()
        engine.subscribe("a",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE,ScreenOccurrence.APPEARED_OR_CHANGED)){hits+=it};clock.advance(0)
        port.customNodes=listOf(ScreenNode("1",1,1,packageName="app",text="target",contentDescription="extra",boundsInScreen=ScreenRect(1,2,3,4)))
        port.changed(ScreenChange(0,1,"1",eventText=listOf("target"),packageName="app",eventType=16));clock.advance(0)
        assertEquals(1,hits.size);assertEquals("SYSTEM_NODE",hits.single().match.nodes.single().source)
        assertEquals(ScreenRect(1,2,3,4),hits.single().match.nodes.single().boundsInScreen);engine.close()
    }
    @Test fun readActionKeepsRichPartialJsonAndDoesNotScheduleWatchRetries() {
        val clock=Clock();val port=Port();port.complete=false
        port.customNodes=listOf(ScreenNode("9223372036854775807",1,1,text="target",boundsInScreen=ScreenRect(10,20,100,200)))
        port.issues=listOf(ScreenIssue("WINDOW_CHANGED","race"))
        val engine=ScreenContentEngine(port,clock);val handlers=CapabilityHandlers();ScreenContentRuntime.register(handlers,engine){}
        val result=handlers.prepare(ScriptNode(provider=ScreenContent.READ))!!.execute(emptyMap(),RunToken()) as String
        val snapshot=Wire.json.decodeFromString<ScreenSnapshot>(result)
        assertFalse(snapshot.complete);assertEquals(port.issues,snapshot.issues)
        assertEquals("9223372036854775807",snapshot.nodes.single().id);assertEquals(90,snapshot.nodes.single().boundsInScreen!!.width)
        assertEquals(0,clock.live());assertTrue(port.interests.isEmpty());engine.close()
    }
    @Test fun textReadRejectsPartialTextAndPreservesTheActualWindowFailure() {
        val clock=Clock();val port=Port().apply {
            text="partial target";complete=false
            issues=listOf(ScreenIssue("WINDOW_CHANGED","采集期间窗口内容发生变化",5),ScreenIssue("MISSING_NODE","节点不可用",85))
        }
        val engine=ScreenContentEngine(port,clock);val handlers=CapabilityHandlers();ScreenContentRuntime.register(handlers,engine){}
        try {
            val action=handlers.prepare(ScriptNode(provider=ScreenContent.READ,configuration=mapOf("output" to kotlinx.serialization.json.JsonPrimitive("TEXT"))))!!
            val error=runCatching { action.execute(emptyMap(),RunToken()) }.exceptionOrNull()
            assertTrue(error is CapabilityUnavailable)
            assertTrue(error!!.message!!.contains("WINDOW_CHANGED[窗口 5]"))
            assertTrue(error.message!!.contains("MISSING_NODE[窗口 85]"))
            assertFalse(error.message!!.contains(port.text))
            assertEquals(1,port.reads);assertTrue(port.interests.isEmpty());assertEquals(0,clock.live())
            port.complete=true;port.issues=emptyList()
            assertEquals("partial target",action.execute(emptyMap(),RunToken()))
        } finally {engine.close()}
    }
    @Test fun textReadFailureDetailsAreBoundedAndHandleUnknownReasons() {
        val clock=Clock();val port=Port().apply {complete=false}
        val engine=ScreenContentEngine(port,clock);val handlers=CapabilityHandlers();ScreenContentRuntime.register(handlers,engine){}
        try {
            val action=handlers.prepare(ScriptNode(provider=ScreenContent.READ,configuration=mapOf("output" to kotlinx.serialization.json.JsonPrimitive("TEXT"))))!!
            val unknown=runCatching {action.execute(emptyMap(),RunToken())}.exceptionOrNull()!!
            assertTrue(unknown.message!!.contains("未提供具体原因"))
            port.issues=List(100){ScreenIssue("READ_FAILED","long\n".repeat(1000),it)}
            val error=runCatching {action.execute(emptyMap(),RunToken())}.exceptionOrNull()!!
            assertTrue(error is CapabilityUnavailable);assertTrue(error.message!!.length<700)
            assertTrue(error.message!!.contains("另有 96 项"));assertFalse(error.message!!.contains('\n'))
            assertFalse(error.message!!.contains("窗口 4]"));assertTrue(port.interests.isEmpty());assertEquals(0,clock.live())
        } finally {engine.close()}
    }
    @Test fun callbackProcessingIsNotIdleAndFailuresCannotStallFutureEvents() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000};var hits=0
        engine.subscribe("a",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE,ScreenOccurrence.APPEARED_OR_CHANGED)){
            assertFalse(engine.isIdle());hits++;if(hits==1)error("consumer failed")
        }
        port.text="target A";clock.advance(0)
        port.text="target B";port.change();clock.advance(0)
        assertEquals(2,hits);assertEquals(1L,engine.failures.get());assertTrue(engine.isIdle());engine.close()
    }
    @Test fun scriptWaitReturnsTheFirstAppearanceAndClosesItsSubscription() {
        val port=Port().apply {text="target"};val engine=ScreenContentEngine(port)
        try {
            val result=ScreenApi(engine,RunToken()){}.waitFor("{\"patterns\":\"target\"}",2000) as Map<*,*>
            assertEquals("target",result["text"]);assertTrue(port.interests.isEmpty())
        } finally {engine.close()}
    }
    @Test fun cancellingAScriptWaitReleasesTheWatchWithoutPollingTheScreen() {
        val subscribed=java.util.concurrent.CountDownLatch(1);val released=java.util.concurrent.CountDownLatch(1)
        val reads=java.util.concurrent.atomic.AtomicInteger()
        val port=object:ScreenContentPort {
            override fun setInterests(queries:List<ScreenQuery>,changed:(ScreenChange)->Unit){if(queries.isNotEmpty())subscribed.countDown()else released.countDown()}
            override fun capture(query:ScreenQuery,token:RunToken):ScreenSnapshot {reads.incrementAndGet();return ScreenSnapshot(capturedAt=0,capturedNanos=0,durationNanos=0,userId=0,displayId=0,generation=1,windows=emptyList(),nodes=emptyList())}
            override fun close(){}
        }
        val engine=ScreenContentEngine(port);val executor=java.util.concurrent.Executors.newSingleThreadExecutor();val token=RunToken()
        try {
            val future=executor.submit<Any?> {ScreenApi(engine,token){}.waitFor("{}",5000)}
            assertTrue(subscribed.await(2,java.util.concurrent.TimeUnit.SECONDS));token.cancelled=true
            val failure=assertThrows(java.util.concurrent.ExecutionException::class.java){future.get(2,java.util.concurrent.TimeUnit.SECONDS)}
            assertTrue(failure.cause is java.util.concurrent.CancellationException)
            assertTrue(released.await(2,java.util.concurrent.TimeUnit.SECONDS));assertTrue(reads.get()<=1)
        } finally {executor.shutdownNow();engine.close()}
    }

    @Test fun initialSchedulingFailureReleasesTheSubscriptionAndCanBeRetried() {
        val port=Port();val queue=object:ScreenTaskQueue {
            override fun post(delayMs:Long,task:()->Unit):AutoCloseable=throw java.util.concurrent.RejectedExecutionException("closed")
            override fun close(){}
        }
        val engine=ScreenContentEngine(port,queue)
        repeat(2){assertThrows(java.util.concurrent.RejectedExecutionException::class.java){engine.subscribe("a",ScreenWatchSpec(query)){} }}
        assertTrue(port.interests.isEmpty());assertTrue(engine.isIdle());engine.close()
    }
    @Test fun repeatedSubscriptionLifecycleLeavesNoPendingReadsOrPayloads() {
        val clock=Clock();val port=Port();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000}
        repeat(200) { index ->
            val lease=engine.subscribe("same",ScreenWatchSpec(query,ScreenCaptureMode.EVERY_CHANGE)){}
            port.changed(ScreenChange(0,1,"1",eventType=16,eventText=listOf("target $index")))
            if(index%2==0)clock.advance(0)
            lease.close();assertTrue(port.interests.isEmpty());assertTrue(engine.isIdle())
            assertEquals(0L,engine.counters().getValue("pendingTextBytes"));assertEquals(0,clock.live())
        }
        val reads=port.reads;clock.advance(100000);assertEquals(reads,port.reads);engine.close()
    }
    @Test fun closingTheEngineImmediatelyReleasesAScriptWait() {
        val scheduled=java.util.concurrent.CountDownLatch(1)
        val cancelled=java.util.concurrent.atomic.AtomicBoolean()
        val queue=object:ScreenTaskQueue {
            override fun post(delayMs:Long,task:()->Unit):AutoCloseable {
                // setInterests runs during registration; the initial task is posted only once ready.
                scheduled.countDown()
                return AutoCloseable { cancelled.set(true) }
            }
            override fun close(){}
        }
        val port=object:ScreenContentPort {
            override fun setInterests(queries:List<ScreenQuery>,changed:(ScreenChange)->Unit){}
            override fun capture(query:ScreenQuery,token:RunToken)=error("The pending initial capture must be cancelled")
            override fun close(){}
        }
        val engine=ScreenContentEngine(port,queue);val executor=java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val future=executor.submit<Any?>{ScreenApi(engine,RunToken()){}.waitFor("{}",300000)}
            assertTrue(scheduled.await(2,java.util.concurrent.TimeUnit.SECONDS));engine.close()
            val error=assertThrows(java.util.concurrent.ExecutionException::class.java){future.get(2,java.util.concurrent.TimeUnit.SECONDS)}
            assertTrue("Expected cancellation, got ${error.cause}",error.cause is java.util.concurrent.CancellationException)
            assertTrue(cancelled.get());assertTrue(engine.isIdle())
        } finally {executor.shutdownNow();engine.close()}
    }
    @Test fun scriptWaitDeadlineDoesNotPerformRepeatedScreenReads() {
        val port=Port();val engine=ScreenContentEngine(port)
        try {
            assertNull(ScreenApi(engine,RunToken()){}.waitFor("{}",80))
            assertTrue(port.reads<=1);assertTrue(port.interests.isEmpty())
            val token=RunToken().apply{deadlineNanos=System.nanoTime()+80_000_000}
            assertThrows(DeadlineExceeded::class.java){ScreenApi(engine,token){}.waitFor("{}",1000)}
            assertTrue(port.reads<=2);assertTrue(port.interests.isEmpty())
        } finally {engine.close()}
    }

    @Test fun scopedScriptReadsAndFirstUseTheRequestedCoverage() {
        val port=Port().apply { customNodes=(1..8).map { ScreenNode("$it",1,1,packageName="app",text="value$it") } }
        val engine=ScreenContentEngine(port,Clock());val api=ScreenApi(engine,RunToken()){}
        try {
            val options="""{"readMode":"RANGE","nodeStart":"2","nodeEnd":"3"}"""
            assertEquals("value2\nvalue3",api.text(options));assertEquals(ScreenProjection.TEXT,port.lastQuery!!.projection)
            assertEquals(2,api.count(options))
            assertFalse(api.exists("""{"readMode":"RANGE","nodeEnd":"2","patterns":"value4"}"""))
            assertTrue(port.lastQuery!!.decisionOnly)
            val first=api.first("""{"patterns":"value"}""") as Map<*,*>
            assertEquals("1",first["id"]);assertTrue(port.lastQuery!!.decisionOnly)
            assertEquals(ScreenProjection.FULL,port.lastQuery!!.projection)
        } finally {engine.close()}
    }
    @Test fun sharedWatchBatchAppliesEachRangeAndDoesNotUseUnpositionedText() {
        val port=Port();val clock=Clock();val engine=ScreenContentEngine(port,clock){clock.time*1_000_000}
        fun nodes(first:String,third:String)=listOf(ScreenNode("1",1,1,packageName="app",text=first),
            ScreenNode("2",1,1,packageName="app",text="other"),ScreenNode("3",1,1,packageName="app",text=third))
        port.customNodes=nodes("other","target")
        val small=query.copy(readScope=ScreenReadScope(ScreenReadMode.RANGE,end=2))
        val large=query.copy(readScope=ScreenReadScope(ScreenReadMode.RANGE,end=3))
        val a=ArrayList<ScreenOccurrence>();val b=ArrayList<ScreenOccurrence>()
        try {
            engine.subscribe("small",ScreenWatchSpec(small,ScreenCaptureMode.EVERY_CHANGE,ScreenOccurrence.APPEARED_OR_CHANGED)){a+=it.occurrence}
            engine.subscribe("large",ScreenWatchSpec(large,ScreenCaptureMode.EVERY_CHANGE,ScreenOccurrence.APPEARED_OR_CHANGED)){b+=it.occurrence}
            clock.advance(0);assertEquals(1,port.reads);assertTrue(a.isEmpty());assertEquals(listOf(ScreenOccurrence.APPEARED),b)
            port.changed(ScreenChange(0,1,"3",eventText=listOf("target-transient"),packageName="app",eventType=16))
            clock.advance(0);assertTrue(a.isEmpty());assertEquals(1,b.size)
            port.customNodes=nodes("target-new","target");port.change();clock.advance(0)
            assertEquals(listOf(ScreenOccurrence.APPEARED),a)
            port.customNodes=nodes("other","target");port.change();clock.advance(0)
            port.customNodes=nodes("target-new","target");port.change();clock.advance(0)
            assertEquals(listOf(ScreenOccurrence.APPEARED,ScreenOccurrence.APPEARED),a)
            assertEquals(0,clock.live())
        } finally {engine.close()}
    }
    @Test fun aSingleBoundedWatchPassesItsRangeToTheCollector() {
        val port=Port().apply {text="target";applyScope=true};val clock=Clock();val engine=ScreenContentEngine(port,clock)
        val bounded=query.copy(readScope=ScreenReadScope(ScreenReadMode.RANGE,end=200))
        try {engine.subscribe("watch",ScreenWatchSpec(bounded)){};clock.advance(0)
            assertEquals(bounded.readScope,port.lastQuery!!.readScope)
            assertEquals(0L,engine.counters().getValue("incompleteCaptures"))
        } finally {engine.close()}
    }
    @Test fun nativeRangeCacheIsExactAndRejectsMixingSourceGenerations() {
        val port=Port().apply {text="target"};val engine=ScreenContentEngine(port,Clock())
        val handlers=CapabilityHandlers();ScreenContentRuntime.register(handlers,engine){}
        fun condition(pattern:String)=handlers.prepare(ScriptNode(provider=ScreenContent.MATCH,configuration=mapOf(
            "readMode" to kotlinx.serialization.json.JsonPrimitive("RANGE"),"nodeEnd" to kotlinx.serialization.json.JsonPrimitive("2"),
            "patterns" to kotlinx.serialization.json.JsonPrimitive(pattern))))!!
        val token=RunToken().apply {nativeCondition=true}
        try {
            assertEquals(true,condition("target").execute(emptyMap(),token))
            assertEquals(ScreenReadMode.RANGE,port.lastQuery!!.readScope.mode)
            assertEquals(true,condition("target").execute(emptyMap(),token));assertEquals(1,port.reads)
            assertThrows(CapabilityUnavailable::class.java) {condition("absent").execute(emptyMap(),token)}
            assertEquals(2,port.reads)
        } finally {engine.close()}
    }
    @Test fun sourceLeaseLivesAcrossOwnedActionsAndEndsWithTheRun() {
        val port=Port().apply {text="target"};val engine=ScreenContentEngine(port,Clock())
        val resources=ExecutionResources();val token=RunToken(executionResources=resources).apply {executionScope=42}
        try {
            repeat(3) {engine.readInExecution(query,token)}
            assertEquals(3,port.reads);assertEquals(1,port.interests.size)
            resources.close();assertTrue(port.interests.isEmpty());assertTrue(engine.isIdle())
        } finally {resources.close();engine.close()}
    }

    @Test fun failedExecutionLeaseRemovalIsRetriedByTheOwningRun() {
        val port=Port().apply {text="target"};var fail=false;var removals=0
        val source=object : ScreenContentPort by port {
            override fun setInterests(queries:List<ScreenQuery>,changed:(ScreenChange)->Unit) {
                if(queries.isEmpty()) {removals++;check(!fail) {"source removal failed"}}
                port.setInterests(queries,changed)
            }
        }
        val clock=Clock();val engine=ScreenContentEngine(source,clock)
        val resources=ExecutionResources();val token=RunToken(executionResources=resources).apply {executionScope=42}
        try {
            engine.readInExecution(query,token)
            fail=true
            assertThrows(IllegalStateException::class.java) {resources.close()}
            assertEquals(1,removals);assertEquals(1,port.interests.size)
            fail=false;resources.close()
            assertEquals(2,removals);assertTrue(port.interests.isEmpty())
            resources.close();assertEquals(2,removals)
            assertTrue(engine.isIdle());assertEquals(0,clock.live());assertEquals(1,port.reads)
        } finally {fail=false;resources.close();engine.close()}
    }
    @Test fun retryingOneReadLeasePreservesTheOtherOwners() {
        val port=Port();var fail=false;var updates=0
        val source=object : ScreenContentPort by port {
            override fun setInterests(queries:List<ScreenQuery>,changed:(ScreenChange)->Unit) {
                updates++;check(!fail) {"source update failed"};port.setInterests(queries,changed)
            }
        }
        val clock=Clock();val engine=ScreenContentEngine(source,clock)
        val first=engine.acquire(query.copy(displayId=1),RunToken())
        val second=engine.acquire(query.copy(displayId=2),RunToken())
        try {
            assertEquals(setOf(1,2),port.interests.map {it.displayId}.toSet())
            fail=true;assertThrows(IllegalStateException::class.java) {first.close()}
            assertEquals(3,updates);assertEquals(2,port.interests.size)
            fail=false;first.close();first.close()
            assertEquals(4,updates);assertEquals(listOf(2),port.interests.map {it.displayId})
            assertFalse(engine.isIdle())
            second.close();second.close()
            assertEquals(5,updates);assertTrue(port.interests.isEmpty());assertTrue(engine.isIdle())
            assertEquals(0,clock.live());assertEquals(0,port.reads)
        } finally {fail=false;first.close();second.close();engine.close()}
    }
}
