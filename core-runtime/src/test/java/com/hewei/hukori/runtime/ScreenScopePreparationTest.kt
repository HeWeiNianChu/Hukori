package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*

class ScreenScopePreparationTest {
    private val primary=DeviceDisplay("physical:1","main",0,1,true,true)
    private val external=DeviceDisplay("physical:2","external",2,2,false,false,1)
    private val main=DisplaySelection()
    private val all=DisplaySelection(DisplayScope.ALL)
    private inner class Port:ScreenPowerPort {
        var mainReads=0;var allReads=0;var prepares=0;var writes=0
        var failAll=false;var rejectWriter=false;var removed=false
        val enabled=HashSet<String>()
        var mainDisplay=primary
        var beforeMain:(()->Unit)?=null
        override fun displays()=error("unscoped enumeration must not be used")
        override fun displays(mainOnly:Boolean):List<DeviceDisplay> = if(mainOnly) {
            val snapshot=mainDisplay;mainReads++;beforeMain?.invoke();listOf(snapshot)
        } else { allReads++;check(!failAll) { "missing physical enumeration" };listOf(primary,external) }
        override fun prepareControl(displays:List<DeviceDisplay>) { prepares++;check(!rejectWriter) { "writer unavailable" } }
        override fun apply(display:DeviceDisplay,enabled:Boolean,connected:Boolean):Map<String,String> {
            writes++;if(enabled)this.enabled.add(display.id) else { this.enabled.remove(display.id);removed=false };return emptyMap()
        }
        override fun disconnected(id:String)=removed && id==primary.id
        override fun close() { enabled.clear() }
    }
    @Test fun mainAndCachedReadDoNotRequireFullEnumerationOrWriter() {
        val port=Port().apply { failAll=true;rejectWriter=true };val manager=ScreenControlManager(port)
        repeat(10000) { assertTrue(manager.matches(main,ScreenRunState.OFF,ScreenMatchMode.ALL)) }
        assertEquals(1,port.mainReads);assertEquals(0,port.allReads);assertEquals(0,port.prepares);assertEquals(0,port.writes)
        assertThrows(CapabilityUnavailable::class.java) { manager.matches(all,ScreenRunState.OFF,ScreenMatchMode.ANY) }
        assertTrue(manager.matches(main,ScreenRunState.OFF,ScreenMatchMode.ALL))
        assertThrows(IllegalStateException::class.java) { manager.control(main,ScreenOperation.ENABLE) }
        assertEquals(0,port.writes);manager.close()
    }
    @Test fun fullTopologyFailureDoesNotReleaseAnIndependentlyMappedMainPanel() {
        val port=Port();val manager=ScreenControlManager(port)
        manager.control(main,ScreenOperation.ENABLE)
        manager.control(all,ScreenOperation.ENABLE)
        port.failAll=true;manager.refresh()
        assertEquals(setOf(primary.id),port.enabled)
        assertTrue(manager.matches(main,ScreenRunState.ON,ScreenMatchMode.ALL))
        assertThrows(CapabilityUnavailable::class.java) { manager.matches(all,ScreenRunState.ON,ScreenMatchMode.ANY) }
        assertEquals(ScreenRunState.ON,manager.states()[primary.id])
        manager.control(all,ScreenOperation.DISABLE);assertTrue(port.enabled.isEmpty());manager.close()
    }
    @Test fun allWritersAreValidatedBeforeFirstCommitAndRepeatsReuseTheControl() {
        val port=Port().apply { rejectWriter=true };val manager=ScreenControlManager(port)
        assertThrows(IllegalStateException::class.java) { manager.control(all,ScreenOperation.ENABLE) };assertEquals(0,port.writes)
        port.rejectWriter=false;manager.control(all,ScreenOperation.ENABLE)
        val prepares=port.prepares;val writes=port.writes
        repeat(100) { manager.control(all,ScreenOperation.ENABLE) }
        assertEquals(prepares,port.prepares);assertEquals(writes,port.writes);manager.close()
    }
    @Test fun removalSurvivesCoalescedReconnectionWithTheSameTopology() {
        val port=Port();val manager=ScreenControlManager(port)
        manager.control(main,ScreenOperation.ENABLE);port.removed=true
        assertThrows(CapabilityUnavailable::class.java) { manager.matches(main,ScreenRunState.OFF,ScreenMatchMode.ALL) }
        manager.refresh()
        assertTrue(port.enabled.isEmpty());assertTrue(manager.matches(main,ScreenRunState.OFF,ScreenMatchMode.ALL));manager.close()
    }
    @Test fun invalidationDuringInitialReadCannotPublishAnOlderBaseline() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val port=Port().apply { beforeMain={ entered.countDown();check(release.await(3,TimeUnit.SECONDS)) } }
        val manager=ScreenControlManager(port);val worker=Executors.newSingleThreadExecutor()
        try {
            val read=worker.submit { assertThrows(CapabilityUnavailable::class.java) { manager.matches(main,ScreenRunState.OFF,ScreenMatchMode.ALL) } }
            assertTrue(entered.await(1,TimeUnit.SECONDS));manager.invalidateTopology("lost event");release.countDown();read.get(2,TimeUnit.SECONDS)
            assertTrue(manager.states().isEmpty());port.beforeMain=null;manager.refresh()
            assertTrue(manager.matches(main,ScreenRunState.OFF,ScreenMatchMode.ALL))
        } finally { release.countDown();worker.shutdownNow();manager.close() }
    }
    @Test fun realEventDuringInitialReadRejectsTheSnapshotAndNextQueryPreparesTheNewDisplay() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val port=Port().apply { beforeMain={ entered.countDown();check(release.await(3,TimeUnit.SECONDS)) } }
        val manager=ScreenControlManager(port);val worker=Executors.newSingleThreadExecutor()
        val replacement=primary.copy(id="physical:3",physicalId=3L)
        try {
            val initial=worker.submit<Result<Boolean>> { runCatching { manager.matches(main,ScreenRunState.OFF,ScreenMatchMode.ALL) } }
            assertTrue(entered.await(1,TimeUnit.SECONDS));port.mainDisplay=replacement
            manager.refresh();release.countDown()
            assertTrue(initial.get(2,TimeUnit.SECONDS).exceptionOrNull() is CapabilityUnavailable)
            assertTrue(manager.states().isEmpty());port.beforeMain=null
            assertTrue(manager.matches(main,ScreenRunState.OFF,ScreenMatchMode.ALL))
            assertEquals(setOf(replacement.id),manager.states().keys)
            assertEquals(2,port.mainReads);assertEquals(0,port.allReads)
        } finally { release.countDown();worker.shutdownNow();manager.close() }
    }
}
