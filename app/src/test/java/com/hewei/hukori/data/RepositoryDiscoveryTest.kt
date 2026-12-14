package com.hewei.hukori.data

import android.app.Application
import android.database.ContentObserver
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.hewei.hukori.ipc.IHukoriRuntime
import com.hewei.hukori.ipc.IHukoriStore
import com.hewei.hukori.ipc.IHukoriStoreListener
import com.hewei.hukori.ipc.Protocol
import com.hewei.hukori.model.Wire
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.ThreadPoolExecutor

/** Actual Repository + ContentResolver/observer handoff; Binder death is explicitly injected. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class RepositoryDiscoveryTest {
    private class Store : IHukoriStore.Stub() {
        var death: IBinder.DeathRecipient? = null
        val unlinked=java.util.concurrent.CountDownLatch(1)
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) { death = recipient }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            if (death !== recipient) return false
            death = null
            unlinked.countDown()
            return true
        }
        override fun request(request: ByteArray): ByteArray = P.Response.newBuilder()
            .setVersion(1).setLibraryVersion(3).setEngine("pending").build().toByteArray()
        override fun registerClipboardListener(listener: com.hewei.hukori.ipc.IHukoriClipboardListener) {}
        override fun unregisterClipboardListener(listener: com.hewei.hukori.ipc.IHukoriClipboardListener) {}
        override fun openClipboard(id: String, kind: String): android.os.ParcelFileDescriptor = error("not supported in this fixture")
        override fun getTransportVersion() = 3
        override fun registerListener(listener: IHukoriStoreListener) = Unit
        override fun unregisterListener(listener: IHukoriStoreListener) = Unit
        override fun openRule(request: ByteArray): ParcelFileDescriptor = error("Not used")
        override fun openGesture(id: String): ParcelFileDescriptor = error("Not used")
        override fun commitGesture(mutation: ParcelFileDescriptor): ByteArray = error("Not used")
    }
    private class Fixture : AutoCloseable {
        val context: Application = RuntimeEnvironment.getApplication()
        val repo = Repository(context)
        val observations = ArrayBlockingQueue<Pair<IBinder?, IBinder?>>(16)
        private val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) {
                check(observations.offer(repo.runtime.value?.asBinder() to repo.client?.remote?.asBinder()))
            }
        }
        private val notifier = field(repo, "peerReadyNotifier") as PeerReadyNotifier
        private val io = field(repo, "io") as ScheduledThreadPoolExecutor
        init {
            io.submit {}.get(3, TimeUnit.SECONDS)
            context.contentResolver.registerContentObserver(
                Uri.parse("content://${Wire.AUTHORITY}/${Protocol.PEER_READY_PATH}"), false, observer)
        }
        fun next(): Pair<IBinder?, IBinder?> = requireNotNull(observations.poll(3, TimeUnit.SECONDS)) {
            "No discovery notification for changed backend identity"
        }
        fun stopNotifications() {
            (field(notifier, "worker") as ThreadPoolExecutor).shutdown()
            check(notifier.awaitClosed(3000))
        }
        override fun close() {
            context.contentResolver.unregisterContentObserver(observer)
            repo.closeStartup()
            repo.closeApplicationDirectory()
            io.shutdown(); check(io.awaitTermination(3, TimeUnit.SECONDS))
            stopNotifications()
            for (name in listOf("external")) {
                val lazy = field(repo, name + "\$delegate") as Lazy<*>
                if (lazy.isInitialized()) (field(requireNotNull(lazy.value), "scope") as CoroutineScope).cancel()
            }
        }
    }
    companion object {
        private fun field(value: Any, name: String): Any? = value.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(value)
        private fun runtime(): Binder {
            val binder = Binder()
            val endpoint = Proxy.newProxyInstance(IHukoriRuntime::class.java.classLoader,
                arrayOf(IHukoriRuntime::class.java)) { proxy, method, args ->
                when (method.name) {
                    "asBinder" -> binder
                    "getProtocolVersion" -> 0 // Excludes unrelated host attachments in this isolated test.
                    "equals" -> proxy === args?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "owned-runtime"
                    else -> when (method.returnType) {
                        Boolean::class.javaPrimitiveType -> false
                        Int::class.javaPrimitiveType -> 0
                        Long::class.javaPrimitiveType -> 0L
                        else -> null
                    }
                }
            } as IHukoriRuntime
            binder.attachInterface(endpoint, "com.hewei.hukori.ipc.IHukoriRuntime")
            return binder
        }
    }
    @Test fun storePublishedAfterRuntimeHasItsOwnNotification() = Fixture().use { f ->
        val runtime = runtime(); val store = Store()
        f.repo.connect(runtime)
        assertEquals(runtime to null, f.next())
        f.repo.connectStore(store)
        assertEquals(runtime to store, f.next())
        f.repo.registerRuntime(runtime, store)
        f.stopNotifications()
        assertTrue("Same identities must stay silent", f.observations.isEmpty())
    }
    @Test fun replacementPublishesNewStoreAndOldDeathCannotClearIt() = Fixture().use { f ->
        val first = Store(); val second = Store()
        f.repo.connectStore(first); assertEquals(null to first, f.next())
        val lateDeath = requireNotNull(first.death)
        f.repo.connectStore(second); assertEquals(null to second, f.next())
        assertTrue(first.unlinked.await(3,TimeUnit.SECONDS))
        assertNull(first.death)
        lateDeath.binderDied()
        f.stopNotifications()
        assertSame(second, f.repo.client?.remote)
        assertTrue(f.observations.isEmpty())
    }
    @Test fun currentStoreDeathNotifiesUnavailableState() = Fixture().use { f ->
        val store = Store()
        f.repo.connectStore(store); assertEquals(null to store, f.next())
        requireNotNull(store.death).binderDied()
        assertEquals(null to null, f.next())
        assertNull(f.repo.client)
        assertEquals(StoreConnectionState.READ_ONLY_CACHE, f.repo.connection.value)
    }
    @Test fun retirementNotifiesEvenWhenOnlyStoreWasAvailable() = Fixture().use { f ->
        val store = Store()
        f.repo.connectStore(store); assertEquals(null to store, f.next())
        assertTrue(f.repo.retireRuntime())
        assertEquals(null to null, f.next())
        assertNull(store.death)
        assertNull(f.repo.client)
    }
}
