package com.hewei.hukori.hook

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.ipc.IHukoriPanelHost
import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.RunToken
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

/** Real Parcel and generated AIDL proxy with owned endpoints; no SystemUI process or Hook. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], manifest = Config.NONE)
class QuickSettingsTileRpcTest {
    private fun roundTrip(failure: Exception): Exception {
        val reply = Parcel.obtain()
        try {
            reply.writeException(failure)
            reply.setDataPosition(0)
            return assertThrows(Exception::class.java) { reply.readException() }
        } finally { reply.recycle() }
    }

    private class Host : IHukoriPanelHost.Stub() {
        var read: () -> Int = { 1 }
        var click: () -> Unit = {}
        var reads = 0
        var clicks = 0
        override fun readTile(userId: Int, tileSpec: String): Int = QuickSettingsTileRpc.serve {
            reads++; read()
        }
        override fun clickTile(userId: Int, tileSpec: String): Unit = QuickSettingsTileRpc.serve {
            clicks++; click()
        }
        override fun read(userId: Int): String = error("not a panel test")
        override fun control(userId: Int, provider: String, session: Long): String = error("not a panel test")
        override fun prepareReplay(userId: Int, key: String, postTime: Long, token: String) = Unit
        override fun cancelReplay(token: String) = Unit
    }

    private fun proxy(host: IHukoriPanelHost.Stub): IHukoriPanelHost {
        val transport = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                assertEquals(0, flags and IBinder.FLAG_ONEWAY)
                return try { host.onTransact(code, data, reply, flags) }
                catch (failure: Exception) {
                    // Mirror Binder.execTransactInternal's exception serialization boundary.
                    requireNotNull(reply).setDataSize(0)
                    reply.setDataPosition(0)
                    reply.writeException(failure)
                    true
                }
            }
        }
        // API 26 Binder.queryLocalInterface dereferences its descriptor before matching.
        // A null owner deliberately keeps this on the generated proxy/Parcel path.
        transport.attachInterface(null, "com.hewei.hukori.ipc.IHukoriPanelHost")
        return IHukoriPanelHost.Stub.asInterface(transport).also { assertNotSame(host, it) }
    }

    @Test fun originalCustomFailureCannotBeParceledButBoundaryPreservesItsReason() {
        val original = CapabilityUnavailable("自定义磁贴回放状态已过期")
        val reply = Parcel.obtain()
        try {
            assertSame(original, assertThrows(CapabilityUnavailable::class.java) { reply.writeException(original) })
        } finally { reply.recycle() }
        val normalized = assertThrows(IllegalStateException::class.java) {
            QuickSettingsTileRpc.serve<Int> { throw original }
        }
        assertSame(original, normalized.cause)
        val remote = roundTrip(normalized)
        assertTrue(remote is IllegalStateException)
        assertEquals("磁贴请求失败：自定义磁贴回放状态已过期", remote.message)
    }

    @Test fun generatedProxyAndProductionConnectionNeverTurnUnavailableIntoAState() {
        val host = Host().apply { read = { throw CapabilityUnavailable("no current tile") } }
        NotificationPanelConnection {}.use { connection ->
            connection.attach(proxy(host))
            val failure = assertThrows(IllegalStateException::class.java) { connection.readTile(0, "wifi") }
            assertEquals("磁贴请求失败：no current tile", failure.message)
            assertEquals(1, host.reads)
            assertEquals(0, host.clicks)
        }
    }

    @Test fun failedClickIsNotRetriedOrReportedAsSubmitted() {
        val host = Host().apply { click = { throw InvocationTargetException(TimeoutException("result unknown")) } }
        NotificationPanelConnection {}.use { connection ->
            connection.attach(proxy(host))
            val failure = assertThrows(IllegalStateException::class.java) {
                connection.clickTile(0, "wifi", RunToken())
            }
            assertEquals("磁贴请求失败：result unknown", failure.message)
            assertEquals(1, host.clicks)
            assertEquals(0, host.reads)
        }
    }

    @Test fun generatedProxyKeepsAllThreeStatesAndSuccessfulClickSubmission() {
        val host = Host()
        NotificationPanelConnection {}.use { connection ->
            connection.attach(proxy(host))
            for (state in 0..2) {
                host.read = { state }
                assertEquals(state, connection.readTile(0, "wifi"))
            }
            val result = connection.clickTile(0, "wifi", RunToken()) as Map<*, *>
            assertEquals("SUBMITTED", result["status"])
            assertEquals(1, host.clicks)
        }
    }

    @Test fun platformRejectionsAndFatalFailuresKeepTheirMeaning() {
        for (failure in listOf(SecurityException("caller"), IllegalArgumentException("spec"),
            IllegalStateException("retired"), UnsupportedOperationException("unsupported"))) {
            assertSame(failure, assertThrows(RuntimeException::class.java) {
                QuickSettingsTileRpc.serve<Int> { throw InvocationTargetException(failure) }
            })
            assertEquals(failure.javaClass, roundTrip(failure).javaClass)
        }
        val fatal = AssertionError("fatal fixture")
        assertSame(fatal, assertThrows(AssertionError::class.java) {
            QuickSettingsTileRpc.serve<Int> { throw InvocationTargetException(fatal) }
        })
        assertSame(fatal, assertThrows(AssertionError::class.java) {
            QuickSettingsTileRpc.serve<Int> { throw fatal }
        })
    }

    @Test fun reflectionTaskFailuresAreBoundedAndInterruptedWorkKeepsItsFlag() {
        val wrapped = ExecutionException(InvocationTargetException(CapabilityUnavailable("x".repeat(4096))))
        val failure = assertThrows(IllegalStateException::class.java) { QuickSettingsTileRpc.serve<Int> { throw wrapped } }
        assertSame(wrapped, failure.cause)
        assertTrue(failure.message!!.length <= 520)
        assertEquals(failure.message, roundTrip(failure).message)
        Thread.interrupted()
        try {
            assertThrows(IllegalStateException::class.java) {
                QuickSettingsTileRpc.serve<Int> { throw InterruptedException("owned worker interrupted") }
            }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
    }

    @Test fun actualHostSerializesMissingLayoutAndReleasesItsGenerationLease() {
        val gate = GenerationGate()
        val tasks = SystemBarTasks({ error("No main task is needed for a missing layout") }, {})
        val host = NotificationPanelHost(RuntimeEnvironment.getApplication(), javaClass.classLoader!!,
            gate, tasks, networkRead = { error("Network query is outside this fixture") },
            mobileRead = { error("No phone read expected in this host fixture") },
            subscriptionRead = { error("No subscription read expected in this host fixture") },
            colorRead = { error("No color read expected in this host fixture") }, sensorRead = { error("Sensor query is outside this fixture") }) { _, _, _ -> error("No Hook is installed") }
        ShadowBinder.setCallingUid(Process.SYSTEM_UID)
        try {
            val endpoint = proxy(host)
            for (call in listOf<() -> Unit>({ endpoint.readTile(0, "wifi"); Unit }, { endpoint.clickTile(0, "wifi") })) {
                val failure = assertThrows(IllegalStateException::class.java) { call() }
                assertTrue(failure.message.orEmpty().contains("com.android.systemui.Dependency"))
                assertEquals(0L, gate.active)
            }
            gate.pause()
            assertEquals("runtime_reloading", assertThrows(IllegalStateException::class.java) {
                endpoint.readTile(0, "wifi")
            }.message)
            assertEquals(0L, gate.active)
        } finally {
            host.close()
            assertTrue(host.awaitClosed(1000))
            ShadowBinder.reset()
        }
    }
}
