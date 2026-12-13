package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class ScreenshotPendingPublicationTest {
    @Test fun asynchronousPublicationUsesObjectIdentityAndExpiresWithoutPolling() {
        val timers=ArrayList<()->Unit>();var cancelled=0
        val ledger=ScreenshotPendingPublication<String>({delay,work->assertEquals(120_000L,delay);timers+=work;AutoCloseable{cancelled++}},{fail("capacity")})
        val first=Any();val second=Any()
        ledger.put(first,"first");ledger.put(second,"second");ledger.put(first,"must-not-replace")
        assertEquals(2,timers.size);assertNull(ledger.take(Any()));assertEquals("second",ledger.take(second))
        timers[0].invoke();assertNull(ledger.take(first));assertEquals(0,ledger.retained());assertEquals(1,cancelled)
    }
    @Test fun revisionRetirementRejectsLatePublicationAndLateTimersCannotRemoveNewEntries() {
        val timers=ArrayList<()->Unit>();var cancelled=0;var overflow=0
        val ledger=ScreenshotPendingPublication<Int>({_,work->timers+=work;AutoCloseable{cancelled++}},{overflow++},1)
        val key=Any();ledger.put(key,1);ledger.put(Any(),2);assertEquals(1,overflow)
        ledger.close();assertEquals(1,cancelled);assertNull(ledger.take(key))
        ledger.put(key,3);timers[0].invoke();assertEquals(3,ledger.take(key));assertEquals(0,ledger.retained())
    }
    @Test fun failedTimerCancellationStillReleasesOtherTimersAndCanBeRetried() {
        var created=0;var closed=0;var reject=true
        val ledger=ScreenshotPendingPublication<Int>({_,_->
            val id=created++
            AutoCloseable { if(id==0 && reject) error("cancel failed") else closed++ }
        },{fail("capacity")})
        val first=Any();val second=Any();ledger.put(first,1);ledger.put(second,2)
        assertThrows(IllegalStateException::class.java) { ledger.close() }
        assertEquals(1,closed);assertEquals(1,ledger.retained())
        reject=false;ledger.close();assertEquals(2,closed);assertEquals(0,ledger.retained())
    }
}
