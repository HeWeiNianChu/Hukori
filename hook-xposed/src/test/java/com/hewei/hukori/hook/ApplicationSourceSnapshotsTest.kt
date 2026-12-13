package com.hewei.hukori.hook

import com.hewei.hukori.model.ApplicationTriggers as A
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ApplicationSourceSnapshotsTest {
    private data class Container(val name:String,val children:List<Any>)
    private fun get(node:Any,name:String):Any=(node as Container).also { check(it.name==name) }.children
    private fun display(vararg activities:String)=Container("mStacks",listOf(Container("mTaskHistory",
        listOf(Container("mActivities",activities.toList())))))

    @Test fun legacyTreeIncludesEveryDisplayStackTaskAndActivityWithoutEmittingABaseline() {
        val root=Container("mActivityDisplays",listOf(display("a","b"),display("c"),display()))
        val rows=ApplicationSourceSnapshots.legacyActivities(root,::get){it as String}
        assertEquals(listOf("a","b","c"),rows)
        val model=ApplicationObservations()
        model.seedActivities(rows.mapIndexed { i,name -> ApplicationObservations.Activity(i.toLong(),
            ApplicationObservations.Owner("test.$name",0),"$name/.Main","$name.Main",i,1,"RESUMED",true) })
        assertTrue(model.visibilityCommitted().isEmpty())
    }
    @Test fun bothWideTreesAndManyDiscardedLeavesAreBounded() {
        val wide=Container("mActivityDisplays",List(8193){display()})
        assertThrows(IllegalStateException::class.java){ApplicationSourceSnapshots.legacyActivities(wide,::get){it}}
        val task=Container("mActivities",List(8192){"discarded"})
        val many=Container("mActivityDisplays",listOf(Container("mStacks",listOf(Container("mTaskHistory",List(4){task})))))
        assertThrows(IllegalStateException::class.java){ApplicationSourceSnapshots.legacyActivities<Any>(many,::get){null}}
    }
    @Test fun nestedCleanupKeepsTheOriginalProcessAndStopsItsPlaybackAfterPidIsCleared() {
        val cleanup=ApplicationSourceSnapshots.ProcessCleanup<ApplicationObservations.Process>()
        val record=Any()
        val original=ApplicationObservations.Process(10001,41,7,0,"test.app","test.app",setOf("test.app","shared.app"))
        var current=original
        val ticket=cleanup.enter(record){current}
        current=original.copy(pid=0,packages=setOf("test.app"))
        val nested=cleanup.enter(record){error("nested cleanup must keep the pre-cleanup identity")}
        assertSame(ticket,nested);assertTrue(cleanup.contains(record));assertFalse(cleanup.leave(nested))
        assertTrue(cleanup.leave(ticket));assertFalse(cleanup.contains(record))
        assertEquals(original,ticket.before)
        val model=ApplicationObservations()
        model.seedProcesses(listOf(original))
        model.seedPlayers(listOf(ApplicationObservations.Player(1,original.uid,original.pid,2)))
        val events=model.processStopped(requireNotNull(ticket.before))
        assertTrue(events.any {it.provider==A.RUNNING})
        assertTrue(events.any {it.provider==A.PLAYBACK})
        assertTrue(model.processStopped(original).isEmpty())
    }
    @Test fun failedCaptureCancellationAndEqualRecordsReleaseOnlyTheirOwnTickets() {
        val cleanup=ApplicationSourceSnapshots.ProcessCleanup<Int>()
        val first=String(charArrayOf('x'));val equal=String(charArrayOf('x'))
        assertThrows(IllegalStateException::class.java){cleanup.enter(first){error("capture")}}
        assertFalse(cleanup.contains(first))
        val a=cleanup.enter(first){1};val b=cleanup.enter(equal){2}
        assertTrue(cleanup.leave(a));assertFalse(cleanup.contains(first));assertTrue(cleanup.contains(equal))
        assertTrue(cleanup.leave(b));assertFalse(cleanup.contains(equal))
        val fresh=cleanup.enter(first){3};assertEquals(3,fresh.before);assertTrue(cleanup.leave(fresh))
    }
    @Test fun concurrentCleanupOfTheSameObjectDoesNotShareATransaction() {
        val cleanup=ApplicationSourceSnapshots.ProcessCleanup<Int>();val record=Any()
        val entered=CountDownLatch(2);val done=CountDownLatch(2)
        val failures=java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        repeat(2){index -> Thread {
            try {
                val ticket=cleanup.enter(record){index};entered.countDown()
                check(entered.await(5,TimeUnit.SECONDS));check(ticket.before==index);check(cleanup.leave(ticket))
                check(!cleanup.contains(record))
            } catch(t:Throwable){failures.add(t)} finally {done.countDown()}
        }.start()}
        assertTrue(done.await(10,TimeUnit.SECONDS));assertTrue(failures.toString(),failures.isEmpty())
    }
}
