package com.hewei.hukori.hook

import android.content.ContextWrapper
import android.os.Binder
import android.os.IBinder
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Owned ART fixtures only: local Binder endpoints, no SystemUI connection or system calls. */
class HukoriNotificationBridgeArtTest {
    @Before fun requiresRealArt() { assumeTrue(System.getProperty("java.vm.name") == "Dalvik") }
    private class Context : ContextWrapper(null) {
        override fun getClassLoader(): ClassLoader = javaClass.classLoader!!
        override fun getSystemService(name: String): Any = error("readiness must not create a notification host")
    }
    private fun bridge() = Context().let { SystemNotificationBridge(it, SystemControlAccess(it.classLoader)) }
    private fun peer(reply: (Int, NotificationHostRequest) -> NotificationHostReply) = object : IHukoriNotificationHost.Stub() {
        override fun exchange(userId: Int, request: String, gate: IBinder): String =
            Wire.json.encodeToString(reply(userId, Wire.json.decodeFromString(request)))
    }
    @Test fun readinessUsesExistingExchangeAndOldOrUnknownHostsCannotAuthorizeSubmission() {
        bridge().use { bridge ->
            var requests = 0
            val host = peer { user, request ->
                requests++
                assertEquals(10, user)
                assertEquals(HukoriFloatingReply.OPERATION, request.operation)
                assertNull(request.publication)
                NotificationHostReply("READY", keys = mapOf("profile" to "SMALL_REPLY"))
            }
            bridge.attach(host)
            assertEquals(HukoriFloatingReply.Profile.SMALL_REPLY, bridge.floatingReady(10, RunToken()))
            assertEquals(1, requests)
            for(reply in listOf(NotificationHostReply("REJECTED", detail = "old host"),
                NotificationHostReply("SUBMITTED"), NotificationHostReply("READY", keys = mapOf("profile" to "unknown")))) {
                bridge.attach(peer { _, _ -> reply })
                assertThrows(CapabilityUnavailable::class.java) { bridge.floatingReady(10, RunToken()) }
            }
        }
    }
    @Test fun replacementAndCancellationDuringReadinessRejectTheOldReply() {
        bridge().use { bridge ->
            val ready = NotificationHostReply("READY", keys = mapOf("profile" to "COMMON"))
            val replacement = peer { _, _ -> ready }
            bridge.attach(peer { _, _ -> bridge.attach(replacement); ready })
            assertThrows(CapabilityUnavailable::class.java) { bridge.floatingReady(0, RunToken()) }
            val token = RunToken()
            bridge.attach(peer { _, _ -> token.cancelled = true; ready })
            assertThrows(java.util.concurrent.CancellationException::class.java) { bridge.floatingReady(0, token) }
        }
    }
    @Test fun unauthenticatedCallerIsRejectedBeforeParsingOrCreatingAnyHost() {
        val gate = GenerationGate()
        val host = SystemUiNotificationHost(Context(), gate) { null }
        try {
            assertThrows(IllegalStateException::class.java) { host.exchange(0, "invalid untrusted payload", Binder()) }
            assertEquals(0L, gate.active)
        } finally { gate.pause(); host.close() }
    }
}
