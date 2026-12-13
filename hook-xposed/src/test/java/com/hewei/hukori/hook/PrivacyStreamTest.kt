package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque

class PrivacyStreamTest {
    private val key = PrivacyObservations.Key(10001,"test.app",27,"default:0",null)
    private class Rig {
        var revision = 1L; var user = 0; var full = false
        val pending = ArrayDeque<() -> Unit>()
        val edges = mutableListOf<PrivacyObservations.Edge>()
        val problems = mutableListOf<String?>()
        val stream = PrivacyStream(36, { revision }, { user }, { edge, _, _ -> edges += edge }, problems::add,
            postForTest = { if (full) false else { pending.add(it); true } })
        fun drain() { while(pending.isNotEmpty()) pending.removeFirst().invoke() }
        fun seed(rows: List<PrivacyObservations.Snapshot> = emptyList()): PrivacyStream.Token = stream.beginBaseline().also { stream.seed(it,rows) }
    }
    @Test fun queuedStartAndStopRemainOrderedEvenWhenBothPrecedeDelivery() {
        val r = Rig(); val t=r.seed()
        r.stream.accept(t,PrivacyObservations.Snapshot(key,true),1)
        r.stream.accept(t,PrivacyObservations.Snapshot(key,false),2)
        r.drain(); assertEquals(listOf(true,false),r.edges.map { it.started })
    }
    @Test fun explicitSourceReplacementDiscardsOldEventsAndRebaselinesWithoutSyntheticStart() {
        val r=Rig(); val old=r.seed(); r.stream.accept(old,PrivacyObservations.Snapshot(key,true),1)
        r.revision++; assertNotNull(r.stream.capture())
        val next=r.seed(listOf(PrivacyObservations.Snapshot(key,true)))
        r.stream.accept(old,PrivacyObservations.Snapshot(key,false),2)
        r.stream.accept(next,PrivacyObservations.Snapshot(key,false),3)
        r.drain(); assertEquals(listOf(false),r.edges.map { it.started }); assertTrue(r.stream.stats.stale.get()>0)
    }
    @Test fun overflowStopsPublicationUntilExplicitSuccessfulBaseline() {
        val r=Rig(); val t=r.seed(); r.drain(); r.full=true
        r.stream.accept(t,PrivacyObservations.Snapshot(key,true),1)
        assertNull(r.stream.capture()); assertEquals(1,r.stream.stats.overflow.get())
        assertTrue(r.problems.last()!!.contains("未送达"))
        r.full=false; val next=r.seed(listOf(PrivacyObservations.Snapshot(key,true)))
        r.stream.accept(next,PrivacyObservations.Snapshot(key,false),2); r.drain()
        assertEquals(listOf(false),r.edges.map { it.started }); assertNull(r.problems.last())
    }
    @Test fun closingAndChangingUserInvalidatePendingSnapshots() {
        for (close in listOf(true,false)) {
            val r=Rig(); val t=r.seed(); r.stream.accept(t,PrivacyObservations.Snapshot(key,true),1)
            if(close) r.stream.close() else r.user=10
            r.drain(); assertNull(r.stream.capture()); assertTrue(r.edges.isEmpty())
        }
    }
    @Test fun corruptStateIsReportedAndDoesNotEscapeTheWorker() {
        val r=Rig(); val t=r.seed()
        r.stream.accept(t,PrivacyObservations.Snapshot(key.copy(packageName=""),true),1)
        r.drain(); assertNull(r.stream.capture()); assertTrue(r.edges.isEmpty()); assertEquals(1,r.stream.stats.failed.get())
    }
    @Test fun captureFailureDoesNotPublishAlreadyQueuedChanges() {
        val r=Rig(); val t=r.seed(); r.stream.accept(t,PrivacyObservations.Snapshot(key,true),1)
        r.stream.fail("owned failure"); r.drain(); assertTrue(r.edges.isEmpty()); assertNull(r.stream.capture())
    }
    @Test fun rulePublicationPreservesQueuedEdgesAndDoesNotRequireANewBaseline() {
        var revision=1L
        val pending=ArrayDeque<()->Unit>()
        val seen=mutableListOf<Pair<Boolean,Long>>()
        val stream=PrivacyStream(36,{revision},{0},{edge,_,rev->seen+=edge.started to rev},{},
            postForTest={pending.add(it);true})
        val initial=stream.beginBaseline();stream.seed(initial,emptyList())
        stream.accept(requireNotNull(stream.capture()),PrivacyObservations.Snapshot(key,true),10)
        revision=2
        assertFalse(stream.needsBaseline)
        stream.accept(requireNotNull(stream.capture()),PrivacyObservations.Snapshot(key,false),20)
        while(pending.isNotEmpty())pending.removeFirst().invoke()
        assertEquals(listOf(true to 1L,false to 2L),seen)
        stream.close()
    }

}
