package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*

class SystemTouchReaderTest {
    private class Ui(val automatic:Boolean=true):DeviceQueryDispatcher,AutoCloseable {
        private val thread=ThreadLocal<Boolean>()
        private val worker=Executors.newSingleThreadExecutor()
        val queued=LinkedBlockingQueue<Runnable>()
        var posted:CountDownLatch?=null
        override fun isCurrentThread()=thread.get()==true
        override fun post(task:Runnable):Boolean {
            if(automatic)worker.execute { thread.set(true);try { task.run() } finally { thread.remove() } }
            else queued.add(task)
            posted?.countDown();return true
        }
        override fun remove(task:Runnable) { queued.remove(task) }
        fun awaitIdle() {
            worker.submit {}.get(3, TimeUnit.SECONDS)
        }
        override fun close() { worker.shutdown();check(worker.awaitTermination(3,TimeUnit.SECONDS)) }
    }
    private class Access(override val ui:Ui):HukoriTouchAccess {
        class Address { var physical=1L;fun getPhysicalDisplayId()=physical }
        val address=Address()
        private val physicalIds=HukoriPhysicalIds().apply { read(address) }
        var prepareCount=0;var reads=0;var rawReads=0;var failRaw=false
        var mappingChecks=0
        var rawWork:(()->Unit)?=null
        override fun prepareDispatched() { assertFalse(ui.isCurrentThread());prepareCount++ }
        override fun prepareRaw() { if(failRaw)throw CapabilityUnavailable("no native snapshot") }
        override fun selected(selection:DisplaySelection):HukoriTouchTargets {
            assertFalse(ui.isCurrentThread());return HukoriTouchTargets(listOf(DeviceDisplay("physical:1","main",0,1,true,true)))
        }
        override fun validateRawSelection(targets:HukoriTouchTargets) {
            assertFalse(ui.isCurrentThread());mappingChecks++
            physicalIds.validateMapping(targets.displays) { address }
        }
        override fun touchMillis(displays:List<DeviceDisplay>):Long { assertTrue(ui.isCurrentThread());reads++;return 1234L }
        override fun rawRecords():List<RawTouchSnapshot.Record> { rawReads++;rawWork?.invoke();return listOf(RawTouchSnapshot.Record(4,0,1_000_000)) }
    }
    private val dispatched=TouchIdleSpec()
    private val raw=TouchIdleSpec(source=TouchSource.RAW_DEVICE)
    @Test fun rawSamplingRejectsAReusedLogicalDisplayBeforeAndDuringTheNativeRead() {
        Ui().use { ui ->
            val access=Access(ui);val reader=SystemTouchReader(access,{0},{2000L})
            try {
                access.address.physical=2L
                assertThrows(CapabilityUnavailable::class.java) { reader.readMillis(raw,RunToken()) }
                assertEquals(0,access.rawReads)
                access.address.physical=1L;access.rawWork={ access.address.physical=2L }
                assertThrows(CapabilityUnavailable::class.java) { reader.readMillis(raw,RunToken()) }
                assertEquals(1,access.rawReads)
                access.address.physical=1L;access.rawWork=null
                assertEquals(1999L,reader.readMillis(raw,RunToken()))
                val checked=access.mappingChecks
                assertEquals(1234L,reader.readMillis(dispatched,RunToken()))
                assertEquals(checked,access.mappingChecks)
            } finally {
                // A delivered result can precede the query's retirement callback.
                try { ui.awaitIdle() } finally { reader.close() }
            }
            assertTrue(reader.isIdle())
        }
    }
    @Test fun productionReaderPreparesOffUiAndSamplesEachActionWithoutCouplingSources() {
        Ui().use { ui ->
            val access=Access(ui).apply { failRaw=true };val reader=SystemTouchReader(access,{0},{2000L})
            try {
                assertEquals(1234L,reader.readMillis(dispatched,RunToken()));assertEquals(1234L,reader.readMillis(dispatched,RunToken()))
                assertEquals(2,access.reads);assertEquals(0,access.rawReads)
                assertThrows(CapabilityUnavailable::class.java) { reader.readMillis(raw,RunToken()) }
                access.failRaw=false;assertEquals(1999L,reader.readMillis(raw,RunToken()));assertEquals(1,access.rawReads)
            } finally {
                // A delivered result can precede the query's retirement callback.
                try { ui.awaitIdle() } finally { reader.close() }
            }
            assertTrue(reader.isIdle())
        }
    }
    @Test fun uiPendingLimitIncludesQueuedDeliveryAndCancellationActuallyRemovesIt() {
        Ui(false).use { ui ->
            ui.posted=CountDownLatch(8)
            val access=Access(ui);val reader=SystemTouchReader(access,{0},{2000L})
            val callers=Executors.newFixedThreadPool(8);val tokens=List(8) { RunToken() }
            try {
                val pending=tokens.map { token -> callers.submit<Result<Long>> { runCatching { reader.readMillis(dispatched,token) } } }
                assertTrue(ui.posted!!.await(1,TimeUnit.SECONDS))
                val error=assertThrows(CapabilityUnavailable::class.java) { reader.readMillis(dispatched,RunToken()) }
                assertEquals("系统触摸查询队列已满",error.message);assertEquals(8,ui.queued.size)
                tokens.forEach { it.cancelled=true };pending.forEach { assertTrue(it.get(2,TimeUnit.SECONDS).exceptionOrNull() is CancellationException) }
                assertTrue(ui.queued.isEmpty());assertEquals(0,access.reads)
            } finally { tokens.forEach { it.cancelled=true };reader.close();callers.shutdownNow() }
        }
    }
    @Test fun runningNativeQueryRetainsOwnershipAfterCancellationWhileDispatchedCanStillRun() {
        Ui().use { ui ->
            val entered=CountDownLatch(1);val release=CountDownLatch(1)
            val access=Access(ui).apply { rawWork={ entered.countDown();check(release.await(8,TimeUnit.SECONDS)) } }
            val reader=SystemTouchReader(access,{0},{2000L});val callers=Executors.newSingleThreadExecutor();val token=RunToken()
            try {
                val pending=callers.submit<Result<Long>> { runCatching { reader.readMillis(raw,token) } }
                assertTrue(entered.await(1,TimeUnit.SECONDS));token.cancelled=true
                assertTrue(pending.get(2,TimeUnit.SECONDS).exceptionOrNull() is CancellationException)
                assertFalse(reader.isIdle());assertEquals(1234L,reader.readMillis(dispatched,RunToken()))
                assertThrows(IllegalStateException::class.java) { reader.close() };assertFalse(reader.isIdle())
                release.countDown();reader.close();assertTrue(reader.isIdle())
            } finally { release.countDown();reader.close();callers.shutdownNow() }
        }
    }
    @Test fun queuedUiCannotPublishAfterTheExecutionUserChanges() {
        Ui(false).use { ui ->
            ui.posted=CountDownLatch(1);var user=0
            val access=Access(ui);val reader=SystemTouchReader(access,{user},{2000L});val caller=Executors.newSingleThreadExecutor()
            try {
                val pending=caller.submit<Result<Long>> { runCatching { reader.readMillis(dispatched,RunToken()) } }
                assertTrue(ui.posted!!.await(1,TimeUnit.SECONDS));user=10
                // The user check precedes the platform touch callback, so this need not be a UI thread.
                ui.queued.remove().run()
                assertTrue(pending.get(2,TimeUnit.SECONDS).exceptionOrNull() is CancellationException);assertEquals(0,access.reads)
            } finally { reader.close();caller.shutdownNow() }
        }
    }
}
