package com.hewei.hukori.hook

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import com.hewei.hukori.ipc.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import java.util.concurrent.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class QuickSettingsTileTelephonyPeerTest {
    private fun endpoint(read: () -> IntArray) = object : IHukoriTileTelephonyPeer.Stub() {
        override fun read(): IntArray = read.invoke()
        override fun readActiveSubscription(): Int = read.invoke()[0]
    }
    private fun identity(process: String = "com.android.phone") = HookPeerIdentity(
        Binder.getCallingUid(), Binder.getCallingPid(), Binder.getCallingUid() / 100000, process, setOf(process))
    private inline fun runPhone(block: () -> Unit) {
        ShadowBinder.setCallingUid(1001)
        try { block() } finally { ShadowBinder.reset() }
    }
    private fun hub(gate: GenerationGate = GenerationGate()) = HookPeerHub({ identity() }, { _, _ -> fail("No event may be submitted") }, gate)

    @Test fun activeOnlyEndpointPreservesValidationAndRetirementWithoutReadingData() = runPhone {
        val hub = hub()
        try {
            val channel = hub.connect(Binder())
            var sub = 5
            val active = object : IHukoriTileTelephonyPeer.Stub() {
                override fun read(): IntArray = error("No data-settings read is needed")
                override fun readActiveSubscription(): Int = sub
            }
            channel.attachTileTelephony(active)
            assertEquals(5, hub.readTileActiveSubscription())
            sub = -1; assertEquals(-1, hub.readTileActiveSubscription())
            sub = Int.MAX_VALUE
            assertThrows(IllegalStateException::class.java) { hub.readTileActiveSubscription() }
            channel.close()
            assertThrows(IllegalStateException::class.java) { hub.readTileActiveSubscription() }
        } finally { hub.close(); assertTrue(hub.awaitClosed(2000)) }
    }

    @Test fun exactPhoneSessionOwnsTheReadAndRetirementDropsIt() = runPhone {
        val hub = hub()
        try {
            val channel = hub.connect(Binder())
            for (value in listOf(intArrayOf(-1, -1), intArrayOf(5, 0), intArrayOf(7, 1))) {
                channel.attachTileTelephony(endpoint { value })
                val result = hub.readTileTelephony()
                assertArrayEquals(value, result); assertNotSame(value, result)
            }
            channel.close()
            assertThrows(IllegalStateException::class.java) { hub.readTileTelephony() }
            assertThrows(IllegalStateException::class.java) { channel.attachTileTelephony(endpoint { intArrayOf(5, 1) }) }
        } finally { hub.close(); assertTrue(hub.awaitClosed(2000)) }
    }

    @Test fun namesAloneCannotAuthorizeAnAppSystemUiOrOtherUserPhone() {
        for (uid in listOf(10000, Process.SYSTEM_UID, 101001)) {
            ShadowBinder.setCallingUid(uid)
            val hub = hub()
            try {
                val channel = hub.connect(Binder())
                assertThrows(IllegalArgumentException::class.java) {
                    channel.attachTileTelephony(endpoint { fail("Untrusted peer was called"); intArrayOf(5, 1) })
                }
                assertThrows(IllegalStateException::class.java) { hub.readTileTelephony() }
            } finally { hub.close(); assertTrue(hub.awaitClosed(2000)); ShadowBinder.reset() }
        }
    }

    @Test fun invalidPhoneSnapshotsAndOriginalFailureNeverBecomeDisabled() = runPhone {
        val hub = hub()
        try {
            val channel = hub.connect(Binder())
            for (value in listOf(intArrayOf(), intArrayOf(5), intArrayOf(5, 1, 2), intArrayOf(-1, 0),
                intArrayOf(5, -1), intArrayOf(-2, -1), intArrayOf(Int.MAX_VALUE, 1), intArrayOf(5, 2))) {
                channel.attachTileTelephony(endpoint { value })
                assertThrows(IllegalStateException::class.java) { hub.readTileTelephony() }
            }
            val original = SecurityException("platform refused")
            channel.attachTileTelephony(endpoint { throw original })
            assertSame(original, assertThrows(SecurityException::class.java) { hub.readTileTelephony() })
        } finally { hub.close(); assertTrue(hub.awaitClosed(2000)) }
    }

    @Test fun replacedOrRetiredEndpointCannotReturnItsOldSnapshot() = runPhone {
        val hub = hub()
        try {
            val channel = hub.connect(Binder())
            channel.attachTileTelephony(endpoint {
                channel.attachTileTelephony(endpoint { intArrayOf(6, 0) }); intArrayOf(5, 1)
            })
            assertThrows(IllegalStateException::class.java) { hub.readTileTelephony() }
            assertArrayEquals(intArrayOf(6, 0), hub.readTileTelephony())
            channel.attachTileTelephony(endpoint { channel.close(); intArrayOf(6, 1) })
            assertThrows(IllegalStateException::class.java) { hub.readTileTelephony() }
        } finally { hub.close(); assertTrue(hub.awaitClosed(2000)) }
    }

    @Test fun simultaneousPhoneSessionsCannotBeResolvedByFirstMatch() = runPhone {
        val hub = hub()
        try {
            val first = hub.connect(Binder()); val second = hub.connect(Binder())
            first.attachTileTelephony(endpoint { intArrayOf(5, 1) })
            second.attachTileTelephony(endpoint { intArrayOf(6, 0) })
            assertThrows(IllegalStateException::class.java) { hub.readTileTelephony() }
            second.close(); assertArrayEquals(intArrayOf(5, 1), hub.readTileTelephony())
        } finally { hub.close(); assertTrue(hub.awaitClosed(2000)) }
    }

    @Test fun anotherPhoneAttachedDuringReadInvalidatesTheSnapshot() = runPhone {
        val hub = hub()
        try {
            val first = hub.connect(Binder()); val second = hub.connect(Binder())
            first.attachTileTelephony(endpoint {
                second.attachTileTelephony(endpoint { intArrayOf(6, 0) }); intArrayOf(5, 1)
            })
            assertEquals("tile_telephony_peer_changed", assertThrows(IllegalStateException::class.java) { hub.readTileTelephony() }.message)
            second.close()
            first.attachTileTelephony(endpoint { intArrayOf(5, 1) })
            assertArrayEquals(intArrayOf(5, 1), hub.readTileTelephony())
        } finally { hub.close(); assertTrue(hub.awaitClosed(2000)) }
    }

    @Test fun phoneRegistryIsBoundedAndRetirementReleasesItsCapacity() = runPhone {
        val hub = hub()
        try {
            // The shared hub also limits each UID/PID to four sessions. Distinct authenticated
            // process identities reach the registry's independent global bound without weakening it.
            val channels = List(17) { index ->
                val pid = 20000 + index
                ShadowBinder.setCallingPid(pid)
                pid to hub.connect(Binder())
            }
            val value = endpoint { intArrayOf(5, 1) }
            fun withChannel(index: Int, block: (IHukoriHookPeer) -> Unit) {
                val (pid, channel) = channels[index]; ShadowBinder.setCallingPid(pid); block(channel)
            }
            (0..15).forEach { index -> withChannel(index) { it.attachTileTelephony(value) } }
            withChannel(0) { it.attachTileTelephony(value) }
            assertEquals("tile_telephony_peers_full", assertThrows(IllegalStateException::class.java) {
                withChannel(16) { it.attachTileTelephony(value) }
            }.message)
            withChannel(0) { it.close() }; withChannel(16) { it.attachTileTelephony(value) }
            (1..15).forEach { index -> withChannel(index) { it.close() } }
            assertArrayEquals(intArrayOf(5, 1), hub.readTileTelephony())
        } finally { hub.close(); assertTrue(hub.awaitClosed(2000)) }
    }

    @Test fun remoteReadDoesNotHoldSessionLockAndRetainsGenerationUntilActualExit() = runPhone {
        val gate = GenerationGate(); val hub = hub(gate); val worker = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1); val finish = CountDownLatch(1)
        try {
            val channel = hub.connect(Binder())
            channel.attachTileTelephony(endpoint { entered.countDown(); check(finish.await(5, TimeUnit.SECONDS)); intArrayOf(5, 1) })
            val task = worker.submit<IntArray> { hub.readTileTelephony() }
            assertTrue(entered.await(5, TimeUnit.SECONDS)); assertEquals(1L, gate.active)
            channel.close(); assertEquals(0, hub.activeSessions); assertEquals(1L, gate.active)
            finish.countDown()
            assertTrue(assertThrows(ExecutionException::class.java) { task.get(5, TimeUnit.SECONDS) }.cause is IllegalStateException)
            assertEquals(0L, gate.active)
        } finally { finish.countDown(); worker.shutdown(); assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS)); hub.close(); assertTrue(hub.awaitClosed(2000)) }
    }

    @Test fun phoneHostChecksSystemCallerAndRetirementBeforeResolvingPlatformMembers() {
        val gate = GenerationGate(); var loaded = false
        val loader = object : ClassLoader(null) {
            override fun loadClass(name: String): Class<*> { loaded = true; error("Platform must not be loaded") }
        }
        val host = QuickSettingsTileTelephonyHost(loader, gate)
        try {
            ShadowBinder.setCallingUid(10000)
            assertEquals("tile_telephony_caller", assertThrows(IllegalStateException::class.java) { host.read() }.message)
            assertEquals("tile_telephony_caller", assertThrows(IllegalStateException::class.java) { host.readActiveSubscription() }.message)
            ShadowBinder.setCallingUid(Process.SYSTEM_UID); gate.pause()
            assertEquals("runtime_reloading", assertThrows(IllegalStateException::class.java) { host.read() }.message)
            assertEquals("runtime_reloading", assertThrows(IllegalStateException::class.java) { host.readActiveSubscription() }.message)
            assertFalse(loaded); assertEquals(0L, gate.active)
        } finally { ShadowBinder.reset() }
    }

    @Test fun generatedProxyUsesSynchronousReadAndPreservesSnapshot() {
        val transport = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                assertEquals(IBinder.FIRST_CALL_TRANSACTION, code)
                assertEquals(0, flags and IBinder.FLAG_ONEWAY)
                data.enforceInterface("com.hewei.hukori.ipc.IHukoriTileTelephonyPeer")
                assertEquals(0, data.dataAvail())
                requireNotNull(reply).writeNoException(); reply.writeIntArray(intArrayOf(17, 0)); return true
            }
        }
        assertArrayEquals(intArrayOf(17, 0), IHukoriTileTelephonyPeer.Stub.asInterface(transport).read())
    }
    @Test fun generatedActiveOnlyProxyAppendsAfterTheExistingDataTransaction() {
        val transport = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                assertEquals(IBinder.FIRST_CALL_TRANSACTION + 1, code)
                assertEquals(0, flags and IBinder.FLAG_ONEWAY)
                data.enforceInterface("com.hewei.hukori.ipc.IHukoriTileTelephonyPeer")
                assertEquals(0, data.dataAvail())
                requireNotNull(reply).writeNoException(); reply.writeInt(17); return true
            }
        }
        assertEquals(17, IHukoriTileTelephonyPeer.Stub.asInterface(transport).readActiveSubscription())
    }

}
