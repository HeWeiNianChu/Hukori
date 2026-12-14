package com.hewei.hukori.hook

import android.content.ClipData
import com.hewei.hukori.model.*
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class SystemClipboardHistoryServiceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val user = AtomicInteger(0)
    private fun service(captureChanged: () -> Unit = {}, packages: () -> Unit = {}) = SystemClipboardHistoryService(
        RuntimeEnvironment.getApplication(), javaClass.classLoader!!,
        { selected -> java.io.File(temporary.root, "user-$selected") }, user::get, { _, _ -> }, captureChanged,
        { _, _, _, check -> check(); packages(); emptyList() }, {},
    )
    private fun CompletableFuture<*>.await() = get(5, TimeUnit.SECONDS)
    private fun capture(text: String) = ClipboardHistoryCapture.snapshot(ClipData.newPlainText("", text))!!
    private fun close(service: SystemClipboardHistoryService) {
        service.close()
        assertTrue(service.awaitClosed(5000))
    }

    @Test fun automaticEditSyncRequiresTheCurrentAppliedTokenAndUser() {
        val service = service()
        try {
            val clip = ClipData.newPlainText("", "same")
            service.markWrite(0, clip, "entry-1")
            assertTrue(service.isApplied(0, "entry-1", clip))
            assertFalse(service.isApplied(10, "entry-1", clip))
            assertFalse(service.isApplied(0, "entry-2", clip))
            assertFalse(service.isApplied(0, "entry-1", ClipData.newPlainText("", "same")))
            assertFalse(service.isApplied(0, "entry-1", null))
        } finally { close(service) }
    }

    @Test fun captureOwnsAppliedIdentityAcrossInterleavedSubmissionAndShutdown() {
        val service = service()
        try {
            val clip = ClipData.newPlainText("", "own")
            val token = service.markWrite(0, clip, "entry-1")
            // An external commit may occur between preparing our write and submitting it.
            service.captured(0, null, "external").completion.await()
            assertFalse(service.mayBeApplied(0, "entry-1"))
            service.captured(0, null, "android", writeToken = token).completion.await()
            assertTrue(service.isApplied(0, "entry-1", clip))
            // An external commit after ours invalidates it; returning from our Binder
            // call performs no further applied-state publication.
            service.captured(0, null, "external").completion.await()
            assertFalse(service.mayBeApplied(0, "entry-1"))
            assertFalse(service.isApplied(0, "entry-1", clip))
            service.markWrite(0, ClipData.newPlainText("", "another"), "entry-2")
            assertTrue(service.mayBeApplied(0, "entry-2"))
        } finally { close(service) }
        assertFalse(service.mayBeApplied(0, "entry-2"))
    }

    @Test fun capturedFileImageCannotUseSystemIdentityToReadAnUntrustedPath() {
        val service = service()
        val source = temporary.newFile("private-image.png").apply { writeText("private") }
        try {
            service.submit(0) { Unit }.await()
            val clip = ClipData("untrusted", arrayOf("image/png"), ClipData.Item(android.net.Uri.fromFile(source)))
            service.captured(0, ClipboardHistoryCapture.snapshot(clip), "untrusted.writer", sourceUid = 10123).completion.await()
            assertEquals(1L, service.droppedCaptures.get())
            assertEquals(0, service.submit(0) { it.size }.get(5, TimeUnit.SECONDS))
            assertEquals("private", source.readText())
            assertFalse(java.io.File(temporary.root, "user-0/clipboard/blobs").listFiles().orEmpty().any())
        } finally { close(service) }
    }

    @Test fun switchWaitsForOldWriterAndNeverPublishesItsLateResult() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val switched = CountDownLatch(1)
        val service = service(captureChanged = { if (user.get() == 10) switched.countDown() })
        try {
            val old = service.submit(0) { history ->
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                history.add(GlobalClipboardEntry(seq = 0, kind = GlobalClipboardEntryKind.TEXT, text = "old", createdAt = 1))
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            user.set(10)
            service.userChanged(0, 10)
            assertNull(service.snapshot(0))
            assertThrows(ExecutionException::class.java) { service.submit(0) { it.size }.await() }
            release.countDown()
            assertThrows(ExecutionException::class.java) { old.await() }
            assertTrue(switched.await(5, TimeUnit.SECONDS))
            assertNull(service.snapshot(0))
            assertEquals(0, service.submit(10) { it.size }.get(5, TimeUnit.SECONDS))
            assertEquals(10, user.get())
        } finally { release.countDown(); close(service) }
    }

    @Test fun overloadedCaptureStillAuthenticatesSelfWriteBeforeDroppingHistory() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val service = service(packages = {
            entered.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS))
        })
        try {
            service.submit(0) { Unit }.await()
            val inFlight = ArrayList<CompletableFuture<*>>()
            inFlight += service.captured(0, capture("first"), "").completion
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            repeat(127) { inFlight += service.captured(0, capture("queued-$it"), "").completion }
            val self = ClipData.newPlainText("", "self")
            service.markWrite(0, self, policy = "SKIP")
            val result = service.captured(0, ClipboardHistoryCapture.snapshot(self), "android").completion.get(1, TimeUnit.SECONDS)
            assertTrue(result.getValue("historySelfWrite").jsonPrimitive.boolean)
            assertEquals(1L, service.droppedCaptures.get())
            release.countDown()
            CompletableFuture.allOf(*inFlight.toTypedArray()).await()
        } finally { release.countDown(); close(service) }
    }

    @Test fun oversizedHistoryBodyKeepsAuthenticatedSelfWriteAndDoesNotRejectSystemWrite() {
        val service = service()
        try {
            val clip = ClipData.newPlainText("", "x".repeat(GlobalClipboardLimits.TEXT_CHARS + 1))
            val token = service.markWrite(0, clip, policy = "SKIP")
            assertThrows(IllegalArgumentException::class.java) { ClipboardHistoryCapture.snapshot(clip) }
            val dispatch = service.captured(0, null, "android", token)
            assertTrue(dispatch.event.getValue("historySelfWrite").jsonPrimitive.boolean)
            val replay = service.captured(0, null, "android", token)
            assertFalse(replay.event.getValue("historySelfWrite").jsonPrimitive.boolean)
        } finally { close(service) }
    }

    @Test fun triggerDispatchDoesNotWaitForHistoryWorkAndWrongUserCannotConsumeToken() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val service = service(packages = {
            entered.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS))
        })
        try {
            service.submit(0) { Unit }.await()
            val clip = ClipData.newPlainText("", "self")
            val token = service.markWrite(0, clip, policy = "SKIP")
            assertFalse(service.captured(10, null, "android", token).event.getValue("historySelfWrite").jsonPrimitive.boolean)
            val dispatch = service.captured(0, ClipboardHistoryCapture.snapshot(clip), "android")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(dispatch.completion.isDone)
            assertTrue(dispatch.event.getValue("historySelfWrite").jsonPrimitive.boolean)
            release.countDown()
            dispatch.completion.await()
        } finally { release.countDown(); close(service) }
    }

    @Test fun closeRetainsOwnershipUntilAnInFlightWriterActuallyExits() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val service = service()
        try {
            val work = service.submit(0) { entered.countDown(); release.await(5, TimeUnit.SECONDS) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            service.close()
            assertFalse(service.awaitClosed(0))
            assertThrows(ExecutionException::class.java) { service.submit(0) { Unit }.await() }
            release.countDown()
            assertThrows(ExecutionException::class.java) { work.await() }
            assertTrue(service.awaitClosed(5000))
        } finally { release.countDown(); close(service) }
    }

    @Test fun settingsCompareOnlyTheirOwnRevisionAndMutationRepliesRemainSmall() {
        val service = service()
        try {
            val settings = service.request(0, GlobalClipboardRequest(operation = "stats")).settings
            val added = service.request(0, GlobalClipboardRequest(operation = "add", text = "\u0001".repeat(65000)))
            assertFalse(added.entries.single().bodyComplete)
            assertTrue(Wire.json.encodeToString(added).toByteArray().size < 256 * 1024)
            val next = settings.copy(autoCapture = false)
            assertEquals(next, service.request(0, GlobalClipboardRequest(operation = "settings",
                settings = next, expectedSettings = settings)).settings)
            assertThrows(IllegalStateException::class.java) {
                service.request(0, GlobalClipboardRequest(operation = "settings", settings = settings, expectedSettings = settings))
            }
        } finally { close(service) }
    }
}
