package com.hewei.hukori.hook

import android.os.Binder
import android.os.Process
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Real production connection with exclusively local test Binder endpoints. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class SystemBarConnectionTest {
    private class Host : IHukoriSystemBarHost.Stub() {
        var value = SystemBarUiState(0, 0, 0, 1, false, false, false, false, false, session = 11)
        lateinit var observer: IHukoriSystemBarObserver
        var preparing: (() -> Unit)? = null
        var configureCalls = 0
        var abandonFailure = false
        val abandons = AtomicInteger()
        private fun encoded() = Wire.json.encodeToString(value)
        override fun prepare(user: Int, display: Int, observer: IHukoriSystemBarObserver): String {
            this.observer = observer
            preparing?.invoke()
            return encoded()
        }
        override fun read(user: Int, display: Int) = encoded()
        override fun configure(control: String): String {
            configureCalls++
            val request = Wire.json.decodeFromString<SystemBarUiControl>(control)
            value = value.copy(revision = request.revision, sequence = value.sequence + 1)
            return encoded()
        }
        override fun release(user: Int, display: Int, session: Long) = Unit
        override fun abandon(user: Int, display: Int, observer: IHukoriSystemBarObserver) {
            if (abandonFailure) error("owned abandon failure")
            check(observer.asBinder() == this.observer.asBinder())
            abandons.incrementAndGet()
        }
    }
    private fun SystemBarUiConnection.attach(host: Host) = attach(host, Binder.getCallingUid(), Binder.getCallingPid())
    private fun finish(connection: SystemBarUiConnection) {
        connection.close(); assertTrue(connection.awaitClosed(2000))
    }
    @Test fun earlyNotificationWinsAndOlderSequenceOrWrongSessionIsRejected() {
        val received = CopyOnWriteArrayList<SystemBarUiState?>()
        val connection = SystemBarUiConnection({ received += it }, {})
        val host = Host()
        host.preparing = { host.observer.changed(Wire.json.encodeToString(host.value.copy(sequence = 4, statusVisible = true))) }
        try {
            connection.attach(host)
            assertTrue(connection.prepare(0, 0).statusVisible == true)
            host.observer.changed(Wire.json.encodeToString(host.value.copy(sequence = 3)))
            host.observer.changed(Wire.json.encodeToString(host.value.copy(sequence = 99, session = 10)))
            assertTrue(received.isEmpty())
            host.observer.changed(Wire.json.encodeToString(host.value.copy(sequence = 5)))
            assertEquals(1, received.size)
            assertThrows(IllegalStateException::class.java) { connection.read(0, 0) }
        } finally { finish(connection) }
        assertEquals(1, host.abandons.get())
    }
    @Test fun replacementDuringPrepareAbandonsTheOldObserverAfterPrepareActuallyExits() {
        val connection = SystemBarUiConnection({}, {})
        val old = Host(); val replacement = Host().apply { value = value.copy(session = 22) }
        old.preparing = { connection.attach(replacement) }
        try {
            connection.attach(old)
            assertThrows(IllegalStateException::class.java) { connection.prepare(0, 0) }
            connection.prepare(0, 0)
            assertEquals(22, connection.read(0, 0).session)
        } finally { finish(connection) }
        assertEquals(1, old.abandons.get()); assertEquals(1, replacement.abandons.get())
    }
    @Test fun releaseWaitsForInFlightPreparationAndRejectsFurtherSubmission() {
        val connection = SystemBarUiConnection({}, {})
        val host = Host()
        val started = CountDownLatch(1); val finishPrepare = CountDownLatch(1)
        host.preparing = { started.countDown(); check(finishPrepare.await(3, TimeUnit.SECONDS)) }
        val executor = Executors.newSingleThreadExecutor()
        try {
            connection.attach(host)
            val preparation = executor.submit<Any> { connection.prepare(0, 0) }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val release = connection.releaseAsync(0, 0)
            assertFalse(release.isDone); assertFalse(connection.idle)
            finishPrepare.countDown()
            assertThrows(ExecutionException::class.java) { preparation.get(2, TimeUnit.SECONDS) }
            release.get(2, TimeUnit.SECONDS)
            assertThrows(ExecutionException::class.java) {
                connection.submit(SystemBarUiControl(0, 0, 1, session = 11)).get(2, TimeUnit.SECONDS)
            }
            assertEquals(0, host.configureCalls)
        } finally { finishPrepare.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS)); finish(connection) }
    }
    @Test fun failedAbandonRemainsOwnedUntilExplicitCleanupSucceeds() {
        val connection = SystemBarUiConnection({}, {})
        val host = Host()
        try {
            connection.attach(host); connection.prepare(0, 0)
            host.abandonFailure = true
            assertThrows(ExecutionException::class.java) { connection.releaseAsync(0, 0).get(2, TimeUnit.SECONDS) }
            assertFalse(connection.idle)
            host.abandonFailure = false
            connection.releaseAsync(0, 0).get(2, TimeUnit.SECONDS)
        } finally { host.abandonFailure = false; finish(connection) }
        assertEquals(1, host.abandons.get())
    }
}
