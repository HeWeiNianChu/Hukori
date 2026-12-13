package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class ScreenControlConcurrencyTest {
    private val main=DeviceDisplay("physical:1","main",0,1,true,true)
    private val external=DeviceDisplay("physical:2","external",2,2,false,false,1)
    private val mainSelection=DisplaySelection()
    private val externalSelection=DisplaySelection(DisplayScope.EXTERNAL)
    private inner class Port:ScreenPowerPort {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val closed=CountDownLatch(1)
        val calls=ConcurrentHashMap<String,AtomicInteger>()
        val desired=ConcurrentHashMap.newKeySet<String>()
        @Volatile var screens=listOf(main,external)
        override fun displays()=screens
        override fun apply(display:DeviceDisplay,enabled:Boolean,connected:Boolean):Map<String,String> {
            calls.computeIfAbsent(display.id) { AtomicInteger() }.incrementAndGet()
            if(display==main && enabled) { entered.countDown();check(release.await(4,TimeUnit.SECONDS)) }
            if(enabled)desired.add(display.id)else desired.remove(display.id)
            return emptyMap()
        }
        override fun close() { desired.clear();closed.countDown() }
    }
    @Test fun blockedDisplayDoesNotBlockOtherActionsOrCachedReads() {
        val port=Port();val manager=ScreenControlManager(port);val worker=Executors.newFixedThreadPool(3)
        try {
            val first=worker.submit<String> { manager.control(mainSelection,ScreenOperation.ENABLE) }
            assertTrue(port.entered.await(2,TimeUnit.SECONDS))
            val reads=worker.submit {
                assertTrue(manager.matches(externalSelection,ScreenRunState.OFF,ScreenMatchMode.ALL))
                assertThrows(CapabilityUnavailable::class.java) { manager.matches(mainSelection,ScreenRunState.ON,ScreenMatchMode.ALL) }
                assertFalse(manager.states().containsKey(main.id))
            }
            reads.get(1,TimeUnit.SECONDS)
            worker.submit { manager.control(externalSelection,ScreenOperation.ENABLE) }.get(1,TimeUnit.SECONDS)
            assertTrue(manager.matches(externalSelection,ScreenRunState.ON,ScreenMatchMode.ALL))
            port.release.countDown();first.get(2,TimeUnit.SECONDS)
            assertTrue(manager.matches(mainSelection,ScreenRunState.ON,ScreenMatchMode.ALL))
        } finally { port.release.countDown();worker.shutdownNow();manager.close() }
    }
    @Test fun samePhysicalDisplaySerializesAndQueuedCancellationDoesNotApply() {
        val port=Port();val manager=ScreenControlManager(port);val worker=Executors.newFixedThreadPool(2)
        try {
            val first=worker.submit { manager.control(mainSelection,ScreenOperation.ENABLE) }
            assertTrue(port.entered.await(2,TimeUnit.SECONDS))
            val token=RunToken()
            val queued=worker.submit {
                try { manager.control(DisplaySelection(DisplayScope.SELECTED,setOf(main.id)),ScreenOperation.DISABLE,token);error("expected cancellation") }
                catch(_:CancellationException) { }
            }
            token.cancelled=true;queued.get(1,TimeUnit.SECONDS)
            assertEquals(1,port.calls.getValue(main.id).get())
            port.release.countDown();first.get(2,TimeUnit.SECONDS)
            assertTrue(manager.matches(mainSelection,ScreenRunState.ON,ScreenMatchMode.ALL))
        } finally { port.release.countDown();worker.shutdownNow();manager.close() }
    }
    @Test fun closingRetainsPhysicalOwnershipUntilApplyReturns() {
        val port=Port();val manager=ScreenControlManager(port);val worker=Executors.newFixedThreadPool(2)
        try {
            val first=worker.submit { runCatching { manager.control(mainSelection,ScreenOperation.ENABLE) } }
            assertTrue(port.entered.await(2,TimeUnit.SECONDS))
            val closing=worker.submit { manager.close() }
            assertEquals(1L,port.closed.count)
            port.release.countDown();first.get(2,TimeUnit.SECONDS);closing.get(2,TimeUnit.SECONDS)
            assertTrue(port.desired.isEmpty());assertEquals(0L,port.closed.count)
            assertThrows(IllegalStateException::class.java) { manager.control(mainSelection,ScreenOperation.ENABLE) }
        } finally { port.release.countDown();worker.shutdownNow();manager.close() }
    }
}
