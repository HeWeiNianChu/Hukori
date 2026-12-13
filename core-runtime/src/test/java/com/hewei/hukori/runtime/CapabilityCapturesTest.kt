package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class CapabilityCapturesTest {
    private fun <T> withCaptures(timeout:Long=300_000,clock:()->Long=System::nanoTime,validate:(CapabilityCaptureRequest,Int)->Unit={_,_->},block:(CapabilityCaptures)->T):T {
        val timer=ScheduledThreadPoolExecutor(1).apply{removeOnCancelPolicy=true}
        val captures=CapabilityCaptures(timer,timeout,clock,validate){}
        try{return block(captures)}finally{captures.close();assertTrue(captures.awaitClosed(3000));timer.shutdownNow();assertTrue(timer.awaitTermination(3,TimeUnit.SECONDS))}
    }
    @Test fun interestIsAppUserAndOccurrenceScopedWithoutRetainedHistory()=withCaptures(clock=AtomicLong(100)::incrementAndGet) { c ->
        val ended=AtomicInteger();val results=LinkedBlockingQueue<CapabilityCaptureResult>()
        c.start("first",CapabilityCaptureRequest("PIN","owned.example",10),10,results::add){ended.incrementAndGet()}
        assertEquals(listOf("first"),c.interested("PIN",10,"owned.example"));assertTrue(c.interested("PIN",0,"owned.example").isEmpty())
        assertTrue(c.interested("PIN",10,"other.example").isEmpty());assertEquals(listOf("first"),c.interested("PIN",10))
        val stamp=c.interested("PIN",10,"owned.example")
        c.cancel("first")
        c.start("second",CapabilityCaptureRequest("PIN","owned.example",10),10,results::add){ended.incrementAndGet()}
        c.complete(stamp,CapabilityCaptureResult("CAPTURED"))
        assertTrue(c.owns("second"));assertNull(results.poll());assertEquals(1,ended.get())
        assertTrue(c.interested("PIN",10,"owned.example",101).isEmpty())
        c.cancelUser(10);assertEquals("CANCELLED",results.poll(3,TimeUnit.SECONDS)?.status);assertEquals(2,ended.get())
    }
    @Test fun malformedCapturedSnapshotYieldsAFailureReceiptOffTheCaller()=withCaptures { c ->
        val results=LinkedBlockingQueue<CapabilityCaptureResult>();val thread=LinkedBlockingQueue<String>()
        c.start("id",CapabilityCaptureRequest("PIN","owned.example"),0,{thread.add(Thread.currentThread().name);results.add(it)}){}
        val invalid=ShortcutTarget(packageName="owned.example",userId=0,id="x",intents=listOf(ShortcutIntent(extras=mapOf("bad" to ShortcutExtra("NULL","lost")))))
        c.complete(listOf("id"),CapabilityCaptureResult("CAPTURED",shortcut=invalid))
        assertEquals("FAILED",results.poll(3,TimeUnit.SECONDS)?.status);assertEquals("hukori-capture-results",thread.poll())
        assertEquals(1L,c.failures.get());assertFalse(c.owns("id"))
    }
    @Test fun singleDeadlineCompletesExactlyOnceAndReleasesItsOwner()=withCaptures(timeout=10) { c ->
        val ended=AtomicInteger();val results=LinkedBlockingQueue<CapabilityCaptureResult>()
        c.start("id",CapabilityCaptureRequest("NFC"),0,results::add){ended.incrementAndGet()}
        assertEquals("TIMEOUT",results.poll(3,TimeUnit.SECONDS)?.status)
        c.complete(listOf("id"),CapabilityCaptureResult("CAPTURED",uid="00"))
        assertNull(results.poll());assertEquals(1,ended.get());assertFalse(c.has("NFC",0))
    }
    @Test fun inFlightCallbacksCountTowardBudgetAndCloseDoesNotPretendTheyExited() {
        val timer=ScheduledThreadPoolExecutor(1).apply{removeOnCancelPolicy=true}
        val c=CapabilityCaptures(timer){};val entered=CountDownLatch(1);val released=Semaphore(0)
        try {
            c.start("busy",CapabilityCaptureRequest("NFC"),0,{entered.countDown();released.acquireUninterruptibly()}){}
            c.complete(listOf("busy"),CapabilityCaptureResult("CAPTURED",uid="00"));assertTrue(entered.await(3,TimeUnit.SECONDS))
            repeat(7){c.start("queued-$it",CapabilityCaptureRequest("NFC"),0,{fail("closed callback must not execute")}){}}
            assertEquals(8,c.outstanding())
            assertThrows(IllegalStateException::class.java) { c.start("overflow",CapabilityCaptureRequest("NFC"),0,{}){} }
            c.complete((0..6).map{"queued-$it"},CapabilityCaptureResult("CAPTURED",uid="00"))
            c.close();assertFalse(c.awaitClosed(10));assertFalse(c.idle())
            released.release();assertTrue(c.awaitClosed(3000));assertTrue(c.idle());assertEquals(0,c.outstanding())
        } finally {released.release();c.close();timer.shutdownNow();assertTrue(timer.awaitTermination(3,TimeUnit.SECONDS))}
    }
    @Test fun foreignCaptureRequiresOwnerAndTargetAndCarriesStableProfile() = withCaptures { c ->
        val profile = ApplicationProfileKey("a".repeat(32), 42).encoded
        val results = LinkedBlockingQueue<CapabilityCaptureResult>()
        c.start("foreign", CapabilityCaptureRequest("PIN", "owned.example", 10, profile), 0, results::add) {}
        assertTrue(c.interested("PIN", 10, "owned.example").isEmpty())
        assertTrue(c.interested("PIN", 0, "owned.example", owner = 0).isEmpty())
        assertEquals(listOf("foreign"), c.interested("PIN", 10, "owned.example", owner = 0))
        assertEquals(listOf("foreign"), c.owned("PIN", 0))
        val target = ShortcutTarget(packageName = "owned.example", userId = 10, id = "shortcut",
            intents = listOf(ShortcutIntent(action = "fixture.ACTION")))
        c.complete(listOf("foreign"), CapabilityCaptureResult("CAPTURED", shortcut = target))
        val received = results.poll(3, TimeUnit.SECONDS)
        assertEquals("CAPTURED", received?.status)
        assertEquals(profile, received?.shortcut?.profile)
        assertEquals(10, received?.shortcut?.userId)
    }

    @Test fun lifecycleWithdrawalAndExplicitCancellationRetireQueuedForeignResults() {
        val valid = java.util.concurrent.atomic.AtomicBoolean(true)
        withCaptures(validate = { request, _ -> if (request.profile.isNotEmpty()) check(valid.get()) { "profile withdrawn" } }) { c ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val results = LinkedBlockingQueue<CapabilityCaptureResult>()
            val ended = AtomicInteger()
            val profile = ApplicationProfileKey("a".repeat(32), 42).encoded
            try {
                c.start("busy", CapabilityCaptureRequest("NFC"), 0, { entered.countDown(); release.await(3, TimeUnit.SECONDS) }) {}
                c.complete(listOf("busy"), CapabilityCaptureResult("CAPTURED", uid = "00"))
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                for (id in listOf("withdrawn", "cancelled")) {
                    c.start(id, CapabilityCaptureRequest("PIN", "owned.example", 10, profile), 0, results::add) { ended.incrementAndGet() }
                    c.complete(listOf(id), CapabilityCaptureResult("CAPTURED", shortcut = ShortcutTarget(
                        packageName = "owned.example", userId = 10, id = id, intents = listOf(ShortcutIntent(action = "fixture.ACTION")))))
                }
                valid.set(false)
                c.revalidate()
                c.cancel("cancelled")
                // A marker behind both results makes the no-late-delivery assertion deterministic.
                val drained = CountDownLatch(1)
                c.start("marker", CapabilityCaptureRequest("NFC"), 0, { drained.countDown() }) {}
                c.complete(listOf("marker"), CapabilityCaptureResult("CAPTURED", uid = "00"))
                release.countDown()
                assertTrue(drained.await(3, TimeUnit.SECONDS))
                assertEquals("CANCELLED", results.poll()?.status)
                assertNull(results.poll())
                assertEquals(2, ended.get())
            } finally { release.countDown() }
        }
    }

}
