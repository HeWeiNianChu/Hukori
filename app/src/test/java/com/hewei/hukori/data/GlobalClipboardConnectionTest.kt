package com.hewei.hukori.data

import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.GlobalClipboardEditorDraft
import com.hewei.hukori.store.UserStores
import com.hewei.hukori.store.proto.StoreProto as P
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class GlobalClipboardConnectionTest {
    @get:Rule val temporary = TemporaryFolder()
    private class Store : IHukoriStore.Stub() {
        var dead = false
        var draft: P.Entry? = null
        var lastUser = -1
        var unregisterFailure: Throwable? = null
        override fun request(request: ByteArray): ByteArray {
            if (dead) throw DeadObjectException()
            val value = P.Request.parseFrom(request)
            lastUser = value.userId
            val reply = P.Response.newBuilder().setVersion(StoreEndpoint.VERSION)
            when (value.operation) {
                "commit" -> {
                    val change = value.mutation
                    if (change.putsCount != 0) draft = change.putsList.single()
                    if (change.removesCount != 0) draft = null
                    reply.commit = P.Commit.getDefaultInstance()
                }
                "entry" -> draft?.let { reply.addEntries(it).setTotalBytes(it.value.size().toLong()) }
                else -> error("Unexpected operation ${value.operation}")
            }
            return reply.build().toByteArray()
        }
        override fun getTransportVersion() = 4
        override fun registerClipboardListener(listener: IHukoriClipboardListener) = Unit
        override fun unregisterClipboardListener(listener: IHukoriClipboardListener) {
            unregisterFailure?.let { throw it }
            if (dead) throw DeadObjectException()
        }
        override fun registerListener(listener: IHukoriStoreListener) = Unit
        override fun unregisterListener(listener: IHukoriStoreListener) = Unit
        override fun openClipboard(id: String, kind: String): ParcelFileDescriptor = error("unused")
        override fun openRule(request: ByteArray): ParcelFileDescriptor = error("unused")
        override fun openGesture(id: String): ParcelFileDescriptor = error("unused")
        override fun commitGesture(mutation: ParcelFileDescriptor): ByteArray = error("unused")
    }

    @Test fun failedDraftCanSettleOnSameUserReconnectWithoutCrossingUsers() {
        val old = Store().apply { dead = true }
        val drafts = GlobalClipboardDraftRepository(StoreClient(old, 10))
        val value = GlobalClipboardEditorDraft(text = "pending content")
        assertThrows(DeadObjectException::class.java) { drafts.save(value) }
        val next = Store()
        assertThrows(IllegalArgumentException::class.java) { drafts.reconnect(StoreClient(next, 11)) }
        drafts.reconnect(StoreClient(next, 10))
        drafts.save(value)
        assertEquals(10, next.lastUser)
        assertEquals("clipboard:10:editor", next.draft?.key)
        assertEquals(value, drafts.load())
        drafts.clear()
        assertNull(drafts.load())
    }

    @Test fun listenerCleanupAcceptsProcessDeathButRetainsOtherFailures() {
        val store = Store()
        val subscription = StoreClient(store, 0).observeClipboard {}
        store.unregisterFailure = IllegalStateException("temporary failure")
        assertThrows(IllegalStateException::class.java) { subscription.close() }
        store.unregisterFailure = null
        store.dead = true
        subscription.close()
    }

    @Test fun endpointBoundsSubscriptionsAndReleasesCapacityOnUnregister() {
        val users = UserStores(temporary.newFolder("bounded-stores"))
        val endpoint = StoreEndpoint(users, { 0 })
        val listeners = List(33) { object : IHukoriClipboardListener.Stub() {
            override fun onClipboardChanged(generation: Long) = Unit
        } }
        try {
            listeners.take(32).forEach(endpoint::registerClipboardListener)
            endpoint.registerClipboardListener(listeners.first())
            assertThrows(IllegalStateException::class.java) { endpoint.registerClipboardListener(listeners.last()) }
            endpoint.unregisterClipboardListener(listeners.first())
            endpoint.registerClipboardListener(listeners.last())
        } finally {
            endpoint.close()
            assertTrue(endpoint.awaitClosed(3000))
            users.close()
        }
    }

    @Test fun pausedEndpointStillAllowsAuthenticatedListenerCleanup() {
        val users = UserStores(temporary.newFolder("stores"))
        val gate = GenerationGate()
        var authorized = true
        val endpoint = StoreEndpoint(users, { check(authorized); 0 }, gate = gate)
        val listener = object : IHukoriClipboardListener.Stub() {
            override fun onClipboardChanged(generation: Long) = Unit
        }
        try {
            endpoint.registerClipboardListener(listener)
            gate.pause()
            assertThrows(IllegalStateException::class.java) { endpoint.registerClipboardListener(listener) }
            authorized = false
            assertThrows(IllegalStateException::class.java) { endpoint.unregisterClipboardListener(listener) }
            authorized = true
            endpoint.unregisterClipboardListener(listener)
            endpoint.close()
            authorized = false
            endpoint.unregisterClipboardListener(listener)
            assertTrue(endpoint.awaitClosed(3000))
        } finally {
            endpoint.close()
            assertTrue(endpoint.awaitClosed(3000))
            users.close()
        }
    }
}
