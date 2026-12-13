package com.hewei.hukori.hook

import android.app.WallpaperManager
import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real framework AIDL proxy/Stub contracts with owned Robolectric Binder/Parcel objects.
 * These tests never obtain the wallpaper service and do not establish real-device completion. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], manifest = Config.NONE)
class HukoriWallpaperCallbackTest {
    private val loader get() = WallpaperManager::class.java.classLoader!!
    private fun contract() = HukoriWallpaperCallback.Contract(loader)
    private fun remote(callback: HukoriWallpaperCallback): Any {
        // No attached interface: the platform Stub must return its actual generated proxy.
        val transport = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int) =
                callback.binder.transact(code, data, reply, flags)
        }
        val stub = loader.loadClass("android.app.IWallpaperManagerCallback\$Stub")
        return requireNotNull(stub.getMethod("asInterface", IBinder::class.java).invoke(null, transport))
    }
    private fun changed(contract: HukoriWallpaperCallback.Contract, target: Any) {
        contract.type.getMethod("onWallpaperChanged").invoke(target)
    }
    private fun send(callback: HukoriWallpaperCallback, code: Int, descriptor: String,
        payload: (Parcel) -> Unit = {}): Boolean {
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(descriptor); payload(data)
            return callback.binder.transact(code, data, null, IBinder.FLAG_ONEWAY)
        } finally { data.recycle() }
    }
    private fun rejectedTransaction(callback: HukoriWallpaperCallback, code: Int, descriptor: String,
        payload: (Parcel) -> Unit = {}) {
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(descriptor); payload(data)
            // Binder returns receiver exceptions in the synchronous reply. A one-way call
            // has no exception reply; its rejection is checked by the completion count below.
            assertTrue(callback.binder.transact(code, data, reply, 0))
            reply.readException()
        } finally { data.recycle(); reply.recycle() }
    }
    @Test fun generatedRemoteProxyAndLocalInterfaceCompleteOnlyTheirOwnOperationOnce() {
        val contract = contract()
        val firstCount = AtomicInteger(); val nextCount = AtomicInteger()
        HukoriWallpaperCallback(contract) { firstCount.incrementAndGet() }.use { first ->
            HukoriWallpaperCallback(contract) { nextCount.incrementAndGet() }.use { next ->
                assertSame(first.api, first.binder.queryLocalInterface(contract.type.name))
                assertSame(first.binder, (first.api as IInterface).asBinder())
                val proxy = remote(first)
                assertNotSame(first.api, proxy)
                changed(contract, proxy)
                changed(contract, first.api)
                changed(contract, remote(first))
                assertEquals(1, firstCount.get()); assertEquals(0, nextCount.get())
                changed(contract, next.api)
                assertEquals(1, nextCount.get())
            }
        }
    }
    @Test fun colorsAreNotCompletionAndDoNotConsumeTheCompletionCallback() {
        val contract = contract(); val count = AtomicInteger()
        HukoriWallpaperCallback(contract) { count.incrementAndGet() }.use { callback ->
            val colors = contract.type.methods.single { it.name == "onWallpaperColorsChanged" }
            colors.invoke(remote(callback), null, 3, 0)
            colors.invoke(callback.api, null, 1, 0)
            assertEquals(0, count.get())
            changed(contract, remote(callback))
            assertEquals(1, count.get())
        }
    }
    @Test fun closedCallbacksCannotCompleteOrAffectAnotherOperation() {
        val contract = contract(); val oldCount = AtomicInteger(); val newCount = AtomicInteger()
        val old = HukoriWallpaperCallback(contract) { oldCount.incrementAndGet() }
        val late = remote(old)
        old.close(); old.close()
        HukoriWallpaperCallback(contract) { newCount.incrementAndGet() }.use { next ->
            changed(contract, late); changed(contract, old.api)
            assertEquals(0, oldCount.get()); assertEquals(0, newCount.get())
            changed(contract, remote(next)); assertEquals(1, newCount.get())
        }
    }
    @Test fun wrongInterfaceAndUnexpectedArgumentsCannotReportCompletion() {
        val contract = contract(); val count = AtomicInteger()
        HukoriWallpaperCallback(contract) { count.incrementAndGet() }.use { callback ->
            send(callback, contract.changed, "com.hewei.hukori.wrong.callback")
            send(callback, contract.changed, contract.type.name) { it.writeInt(1) }
            assertEquals("Rejected one-way payload must not claim completion", 0, count.get())
            assertThrows(SecurityException::class.java) {
                rejectedTransaction(callback, contract.changed, "com.hewei.hukori.wrong.callback")
            }
            assertThrows(IllegalArgumentException::class.java) {
                rejectedTransaction(callback, contract.changed, contract.type.name) { it.writeInt(1) }
            }
            assertEquals(0, count.get())
            changed(contract, remote(callback)); assertEquals(1, count.get())
        }
    }
    @Test fun descriptorAndUnknownTransactionsNeverCompleteTheOperation() {
        val contract = contract(); val count = AtomicInteger()
        HukoriWallpaperCallback(contract) { count.incrementAndGet() }.use { callback ->
            val data = Parcel.obtain(); val reply = Parcel.obtain()
            try {
                assertTrue(callback.binder.transact(IBinder.INTERFACE_TRANSACTION, data, reply, 0))
                assertEquals(contract.type.name, reply.readString())
            } finally { data.recycle(); reply.recycle() }
            assertFalse(send(callback, IBinder.FIRST_CALL_TRANSACTION + 500, contract.type.name))
            assertEquals(0, count.get())
        }
    }
    @Test fun concurrentDeliveryClaimsTheCompletionOnlyOnce() {
        val contract = contract(); val count = AtomicInteger()
        val workers = Executors.newFixedThreadPool(2)
        try {
            HukoriWallpaperCallback(contract) { count.incrementAndGet() }.use { callback ->
                val barrier = CyclicBarrier(2)
                val futures = (0..1).map { workers.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    changed(contract, callback.api)
                } }
                futures.forEach { it.get(5, TimeUnit.SECONDS) }
                assertEquals(1, count.get())
            }
        } finally {
            workers.shutdown()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
        }
    }
}
