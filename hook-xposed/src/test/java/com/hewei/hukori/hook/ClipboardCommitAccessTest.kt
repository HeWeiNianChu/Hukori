package com.hewei.hukori.hook

import android.content.ClipData
import android.os.PersistableBundle
import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ClipboardCommitAccessTest {
    private class Clipboard(var clip: ClipData?)
    private fun clip(token: String) = ClipData.newPlainText("", token).apply {
        description.extras = PersistableBundle().apply { putString(ClipboardHistoryCapture.SELF_WRITE_KEY, token) }
    }

    @Test fun unverifiedMonitorWrongIdentityAndRetiredSourceCannotWrite() {
        val receiver = Any(); val lock = Any(); val clipboard = Clipboard(clip("original"))
        val access = ClipboardCommitAccess { (it as Clipboard).clip }
        access.observe(0, receiver, clipboard, lock)
        assertThrows(CapabilityUnavailable::class.java) { access.replace(0, receiver, "original") { fail() } }
        synchronized(lock) { access.observe(0, receiver, clipboard, lock) }
        access.verifyMonitor(0, receiver, lock)
        assertThrows(CapabilityUnavailable::class.java) { access.verifyMonitor(0, receiver, Any()) }
        assertThrows(CapabilityUnavailable::class.java) { access.replace(10, receiver, "original") { fail() } }
        assertThrows(CapabilityUnavailable::class.java) { access.replace(0, Any(), "original") { fail() } }
        access.close()
        synchronized(lock) { access.observe(0, receiver, clipboard, lock) }
        assertThrows(CapabilityUnavailable::class.java) { access.hasToken(0, receiver, "original") }
        assertThrows(CapabilityUnavailable::class.java) { access.replace(0, receiver, "original") { fail() } }
    }

    @Test fun externalCommitBetweenPreparationAndSubmissionCannotBeOverwritten() {
        val receiver = Any(); val lock = Any(); val clipboard = Clipboard(clip("ours"))
        val access = ClipboardCommitAccess { (it as Clipboard).clip }
        synchronized(lock) { access.observe(0, receiver, clipboard, lock) }
        assertTrue(access.hasToken(0, receiver, "ours"))
        val ready = CountDownLatch(1)
        val finished: CompletableFuture<Boolean>
        synchronized(lock) {
            finished = CompletableFuture.supplyAsync {
                ready.countDown()
                access.replace(0, receiver, "ours") { clipboard.clip = clip("edited") }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            clipboard.clip = clip("external")
            access.observe(0, receiver, clipboard, lock)
        }
        assertFalse(finished.get(5, TimeUnit.SECONDS))
        assertEquals("external", ClipboardHistoryCapture.token(clipboard.clip))
        assertFalse(access.hasToken(0, receiver, "ours"))
        access.close()
    }

    @Test fun successfulReplacementOwnsRealMonitorAndRejectsAnOldToken() {
        val receiver = Any(); val lock = Any(); val clipboard = Clipboard(clip("ours"))
        val access = ClipboardCommitAccess { (it as Clipboard).clip }
        synchronized(lock) { access.observe(0, receiver, clipboard, lock) }
        assertTrue(access.replace(0, receiver, "ours") {
            assertTrue(Thread.holdsLock(lock))
            clipboard.clip = clip("edited")
            access.observe(0, receiver, clipboard, lock)
        })
        assertFalse(access.replace(0, receiver, "ours") { fail() })
        access.close()
    }
}
