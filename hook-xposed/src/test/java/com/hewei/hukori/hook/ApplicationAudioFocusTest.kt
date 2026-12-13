package com.hewei.hukori.hook

import android.content.Context
import android.content.ContextWrapper
import android.media.AudioFocusRequest as PlatformAudioFocusRequest
import android.media.AudioManager
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAudioManager
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [ApplicationAudioFocusTest.ControlledAudioManager::class])
class ApplicationAudioFocusTest {
    @Implements(AudioManager::class)
    class ControlledAudioManager : ShadowAudioManager() {
        var requests = 0
        var abandons = 0
        var onRequest: () -> Unit = {}
        var onAbandon: () -> Unit = {}
        var abandonResult = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        var request: PlatformAudioFocusRequest? = null

        @Implementation(minSdk = 26)
        override fun requestAudioFocus(value: PlatformAudioFocusRequest): Int {
            requests++
            request = value
            onRequest()
            return AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }

        @Implementation(minSdk = 26)
        override fun abandonAudioFocusRequest(value: PlatformAudioFocusRequest): Int {
            abandons++
            onAbandon()
            return abandonResult
        }
    }

    private class Fixture : AutoCloseable {
        val app: Context = RuntimeEnvironment.getApplication()
        val manager = requireNotNull(app.getSystemService(AudioManager::class.java))
        val audio = Shadow.extract<ControlledAudioManager>(manager).also {
            it.requests = 0; it.abandons = 0; it.request = null
        }
        var lookups = 0
        var onLookup: () -> Unit = {}
        var onSourceRead: () -> Unit = {}
        private val sources = mutableMapOf<String, RuleDefinition>()
        private val executions = mutableListOf<ExecutionResources>()
        val focus = ApplicationAudioFocus(object : ContextWrapper(app) {
            override fun getSystemService(name: String): Any? = if(name == Context.AUDIO_SERVICE) {
                lookups++
                onLookup()
                manager
            } else super.getSystemService(name)
        }, 0, { _, work -> work() }, { id -> onSourceRead(); sources[id] })

        fun token(command: String = "source"): RunToken {
            val origin = sources.getOrPut(command) { RuleDefinition(id = command, name = command, hook = null, automatic = false, enabled = true) }
            val resources = ExecutionResources().also(executions::add)
            return RunToken(executionResources = resources).also {
                // Runtime tests cover engine propagation; this fixture controls the platform boundary.
                ReflectionHelpers.setField(it, "commandOwner", command)
                ReflectionHelpers.setField(it, "commandDefinition", origin)
            }
        }

        fun unpublish(command: String) { sources.remove(command) }

        fun execute(token: RunToken, persistent: Boolean = false, id: String = "focus", operation: String = "REQUEST"): Map<*, *> =
            focus.execute(ApplicationServices.parse(ScriptNode(provider = ApplicationServices.FOCUS,
                configuration = mapOf("operation" to JsonPrimitive(operation), "focusId" to JsonPrimitive(id),
                    "lifetime" to JsonPrimitive(if(persistent) "PERSISTENT" else "EXECUTION")))), token) as Map<*, *>

        override fun close() {
            audio.onRequest = {}; audio.onAbandon = {}; onSourceRead = {}; onLookup = {}
            audio.abandonResult = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            try { executions.forEach { it.close() } } finally { focus.close() }
        }
    }

    @Test fun cancelledAtEntryDoesNotLookUpServiceOrRequestFocus() = Fixture().use { f ->
        val token = f.token().apply { cancelled = true }
        assertThrows(CancellationException::class.java) { f.execute(token) }
        assertEquals(0, f.lookups); assertEquals(0, f.audio.requests); assertEquals(0, f.audio.abandons)
        assertTrue(f.focus.empty)
    }

    @Test fun cancellationDuringServiceLookupPreventsSubmissionAndAllowsLaterRequest() = Fixture().use { f ->
        val token = f.token()
        f.onLookup = { token.cancelled = true }
        assertThrows(CancellationException::class.java) { f.execute(token) }
        assertEquals(1, f.lookups); assertEquals(0, f.audio.requests); assertEquals(0, f.audio.abandons)
        assertTrue(f.focus.empty)
        assertEquals("COMPLETED", f.execute(f.token())["status"])
        assertEquals(1, f.audio.requests); assertEquals(1, f.lookups)
    }

    @Test fun deadlineDuringServiceLookupPreventsSubmission() = Fixture().use { f ->
        val token = f.token()
        f.onLookup = { token.deadlineNanos = System.nanoTime() - 1 }
        assertThrows(DeadlineExceeded::class.java) { f.execute(token) }
        assertEquals(0, f.audio.requests); assertEquals(0, f.audio.abandons)
        assertTrue(f.focus.empty)
    }

    @Test fun cancellationDuringGrantReleasesNewExecutionAndPersistentLeases() {
        for(persistent in listOf(false, true)) Fixture().use { f ->
            val token = f.token()
            f.audio.onRequest = { token.cancelled = true }
            assertThrows(CancellationException::class.java) { f.execute(token, persistent) }
            assertEquals(1, f.audio.requests); assertEquals(1, f.audio.abandons)
            assertTrue(f.focus.empty)
        }
    }

    @Test fun deadlineDuringGrantReleasesPersistentLease() = Fixture().use { f ->
        val token = f.token()
        f.audio.onRequest = { token.deadlineNanos = System.nanoTime() - 1 }
        assertThrows(DeadlineExceeded::class.java) { f.execute(token, persistent = true) }
        assertEquals(1, f.audio.requests); assertEquals(1, f.audio.abandons)
        assertTrue(f.focus.empty)
    }

    @Test fun cancelledGrantKeepsFailedCleanupForExplicitRecovery() = Fixture().use { f ->
        val token = f.token()
        f.audio.onRequest = { token.cancelled = true }
        f.audio.abandonResult = AudioManager.AUDIOFOCUS_REQUEST_FAILED
        val error = assertThrows(CancellationException::class.java) { f.execute(token, persistent = true) }
        assertEquals(1, error.suppressed.size)
        assertFalse(f.focus.empty)
        f.audio.abandonResult = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        f.execute(f.token(), persistent = true, operation = "RELEASE")
        assertTrue(f.focus.empty)
        assertEquals(1, f.audio.requests); assertEquals(2, f.audio.abandons)
    }

    @Test fun cancellationDuringFailedAcquisitionCleanupPreventsReplacementRequest() = Fixture().use { f ->
        f.audio.onRequest = { error("request reply lost") }
        f.audio.abandonResult = AudioManager.AUDIOFOCUS_REQUEST_FAILED
        val first = assertThrows(IllegalStateException::class.java) { f.execute(f.token()) }
        assertEquals(1, first.suppressed.size); assertFalse(f.focus.empty)
        val next = f.token()
        f.audio.onRequest = {}
        f.audio.abandonResult = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        f.audio.onAbandon = { next.cancelled = true }
        assertThrows(CancellationException::class.java) { f.execute(next) }
        assertEquals(1, f.audio.requests); assertEquals(2, f.audio.abandons)
        assertTrue(f.focus.empty)
    }

    @Test fun cancellationDuringLostOwnerCleanupPreventsReplacementRequest() = Fixture().use { f ->
        f.execute(f.token(), persistent = true)
        f.audio.abandonResult = AudioManager.AUDIOFOCUS_REQUEST_FAILED
        ReflectionHelpers.callInstanceMethod<AudioManager.OnAudioFocusChangeListener>(
            requireNotNull(f.audio.request), "getOnAudioFocusChangeListener").onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertFalse(f.focus.empty)
        val next = f.token()
        f.audio.abandonResult = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        f.audio.onAbandon = { next.cancelled = true }
        assertThrows(CancellationException::class.java) { f.execute(next, persistent = true) }
        assertEquals(1, f.audio.requests); assertEquals(2, f.audio.abandons)
        assertTrue(f.focus.empty)
    }

    @Test fun sourceInvalidationDoesNotRetryFailedAbandonUntilExplicitRelease() = Fixture().use { f ->
        val token = f.token()
        var reads = 0
        f.onSourceRead = { if(++reads == 2) f.unpublish("source") }
        f.audio.abandonResult = AudioManager.AUDIOFOCUS_REQUEST_FAILED
        val error = assertThrows(CapabilityUnavailable::class.java) { f.execute(token, persistent = true) }
        assertEquals(1, error.suppressed.size)
        assertEquals(1, f.audio.requests); assertEquals(1, f.audio.abandons)
        assertFalse(f.focus.empty)
        f.onSourceRead = {}
        f.audio.abandonResult = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        f.execute(f.token("recovery"), persistent = true, operation = "RELEASE")
        assertEquals(2, f.audio.abandons); assertTrue(f.focus.empty)
    }

    @Test fun cancellationDuringSourceRecheckPreservesFirstOwnerAndOtherSharedLeases() {
        for(id in listOf("focus", "another")) Fixture().use { f ->
            val original = f.token("original")
            f.execute(original, persistent = true)
            val next = f.token("next")
            var reads = 0
            f.onSourceRead = { if(++reads == 2) next.cancelled = true }
            assertThrows(CancellationException::class.java) { f.execute(next, persistent = true, id = id) }
            assertEquals(2, reads)
            assertEquals(1, f.audio.requests); assertEquals(0, f.audio.abandons)
            assertFalse(f.focus.empty)
            f.onSourceRead = {}
            assertEquals("NO_OP", f.execute(original, persistent = true)["status"])
            f.execute(original, persistent = true, operation = "RELEASE")
            assertEquals(1, f.audio.abandons); assertTrue(f.focus.empty)
        }
    }
}
