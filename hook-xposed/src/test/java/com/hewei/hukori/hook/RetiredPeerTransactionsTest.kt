package com.hewei.hukori.hook

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import com.hewei.hukori.ipc.HookPeerHub
import com.hewei.hukori.ipc.HookPeerIdentity
import com.hewei.hukori.ipc.IHukoriHookPeer
import com.hewei.hukori.ipc.Protocol
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Published v42 peers may still exist until their original module generation exits. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class RetiredPeerTransactionsTest {
    private fun hub() = HookPeerHub(
        { HookPeerIdentity(Binder.getCallingUid(), Binder.getCallingPid(), 0, "test.peer", setOf("test.peer")) },
        { _, _ -> fail("Retired transactions must not publish events") },
    )

    @Test fun oldWirePayloadsAreRejectedWithoutClosingTheOrdinaryPeer() {
        val hub = hub()
        try {
            val channel = hub.connect(Binder())
            for (transaction in 11..13) {
                val request = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    request.writeInterfaceToken("com.hewei.hukori.ipc.IHukoriHookPeer")
                    if (transaction < 13) request.writeStrongBinder(Binder())
                    else request.writeByteArray("old layout observation".toByteArray())
                    val failure = assertThrows(UnsupportedOperationException::class.java) {
                        channel.asBinder().transact(transaction, request, reply, 0)
                        reply.readException()
                    }
                    assertEquals("peer_transaction_retired", failure.message)
                    assertEquals(Protocol.RUNTIME_VERSION, channel.protocolVersion)
                    assertEquals(1, hub.activeSessions)
                } finally {
                    request.recycle()
                    reply.recycle()
                }
            }
            channel.close()
            assertEquals(0, hub.activeSessions)
        } finally {
            hub.close()
            assertTrue(hub.awaitClosed(2000))
        }
    }

    @Test fun closedSessionStillRejectsReservedCallsBeforeDispatch() {
        val hub = hub()
        try {
            val channel = hub.connect(Binder())
            channel.close()
            for (invoke in listOf<() -> Unit>(
                { channel.reserved11(Binder()); Unit },
                { channel.reserved12(Binder()) },
                { channel.reserved13(byteArrayOf()) },
            )) {
                val failure = assertThrows(IllegalStateException::class.java) { invoke() }
                assertEquals("peer_session_closed", failure.message)
            }
        } finally {
            hub.close()
            assertTrue(hub.awaitClosed(2000))
        }
    }

    @Test fun generatedProxyPreservesPublishedNumbersPayloadsAndReplySemantics() {
        val seen = mutableListOf<Int>()
        val marker = Binder()
        val bytes = byteArrayOf(4, 2)
        val transport = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface("com.hewei.hukori.ipc.IHukoriHookPeer")
                assertEquals(0, flags and IBinder.FLAG_ONEWAY)
                if (code < 13) assertSame(marker, data.readStrongBinder())
                else assertArrayEquals(bytes, data.createByteArray())
                assertEquals(0, data.dataAvail())
                seen += code
                requireNotNull(reply).writeException(UnsupportedOperationException("retired"))
                return true
            }
        }
        val proxy = IHukoriHookPeer.Stub.asInterface(transport)
        assertThrows(UnsupportedOperationException::class.java) { proxy.reserved11(marker) }
        assertThrows(UnsupportedOperationException::class.java) { proxy.reserved12(marker) }
        assertThrows(UnsupportedOperationException::class.java) { proxy.reserved13(bytes) }
        assertEquals(listOf(11, 12, 13), seen)
    }
}
