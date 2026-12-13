package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test

class BluetoothPeerSnapshotsTest {
    private val address = "AA:BB:CC:DD:EE:FF"
    private fun device(connected: Boolean = true, name: String? = "headset", paired: Boolean = true) = BluetoothPeerSnapshots.Device(address, name, paired, connected)
    private fun peers(cache: BluetoothPeerSnapshots) = (cache.snapshot() as ConnectivitySnapshot.Peers).connected
    @Test fun baselineIncludesExistingPairedConnectionsOnly() {
        val c = BluetoothPeerSnapshots(); val epoch = c.begin()
        c.seed(epoch, listOf(device(), BluetoothPeerSnapshots.Device("11", "other", false, true)))
        assertEquals(listOf(ConnectivitySnapshot.Peer("headset", address)), peers(c))
        repeat(1000) { assertEquals(1, peers(c).size) }; assertTrue(c.takeRefresh().isEmpty())
    }
    @Test fun bufferedConnectAndUnpairOverrideOlderBaseline() {
        val c = BluetoothPeerSnapshots(); val epoch = c.begin()
        c.event(BluetoothPeerSnapshots.Event.Connected(address, 1)); c.seed(epoch, listOf(device(false)))
        assertEquals(1, peers(c).size)
        val next = c.begin(); c.event(BluetoothPeerSnapshots.Event.Bond(address, false)); c.seed(next, listOf(device()))
        assertTrue(peers(c).isEmpty())
    }
    @Test fun dualTransportDisconnectKeepsOtherConnection() {
        val c = BluetoothPeerSnapshots(); c.seed(c.begin(), listOf(device(false)))
        c.event(BluetoothPeerSnapshots.Event.Connected(address, 1)); c.event(BluetoothPeerSnapshots.Event.Connected(address, 2))
        c.event(BluetoothPeerSnapshots.Event.Disconnected(address, 1)); assertEquals(1, peers(c).size); assertFalse(c.hasRefresh())
        c.event(BluetoothPeerSnapshots.Event.Disconnected(address, 2)); assertTrue(peers(c).isEmpty())
    }
    @Test fun ambiguousDisconnectGetsOneTargetedRefreshAndStaleReplyCannotWin() {
        val c = BluetoothPeerSnapshots(); c.seed(c.begin(), listOf(device()))
        c.event(BluetoothPeerSnapshots.Event.Disconnected(address, 1))
        assertTrue(c.snapshot() is ConnectivitySnapshot.Unavailable)
        val ticket = c.takeRefresh().single(); assertTrue(c.takeRefresh().isEmpty())
        c.event(BluetoothPeerSnapshots.Event.Connected(address, 2))
        assertFalse(c.resolve(ticket, device(false))); assertEquals(1, peers(c).size)
    }
    @Test fun offAndNewEpochRejectOldEventsAndQueries() {
        val c = BluetoothPeerSnapshots(); val old = c.begin(); c.off()
        assertFalse(c.seed(old, listOf(device())))
        c.event(BluetoothPeerSnapshots.Event.Connected(address, 1)); assertTrue(peers(c).isEmpty())
        c.seed(c.begin(), listOf(device())); c.event(BluetoothPeerSnapshots.Event.Name(address))
        val ticket = c.takeRefresh().single(); c.off(); assertFalse(c.resolve(ticket, device())); assertTrue(peers(c).isEmpty())
    }
    @Test fun renameUnpairAndRepairCannotResurrectOldIdentity() {
        val c = BluetoothPeerSnapshots(); c.seed(c.begin(), listOf(device()))
        c.event(BluetoothPeerSnapshots.Event.Name(address)); val old = c.takeRefresh().single()
        assertNull(peers(c).single().name)
        c.event(BluetoothPeerSnapshots.Event.Bond(address, false)); c.event(BluetoothPeerSnapshots.Event.Bond(address, true))
        assertFalse(c.resolve(old, device(name = "old")))
        assertTrue(c.resolve(c.takeRefresh().single(), device(name = "new")))
        assertEquals("new", peers(c).single().name)
    }
    @Test fun eventAndDeviceBudgetsFailClosed() {
        val c = BluetoothPeerSnapshots(2); val epoch = c.begin()
        repeat(3) { c.event(BluetoothPeerSnapshots.Event.Connected(it.toString(), 1)) }
        c.seed(epoch, emptyList()); assertTrue(c.snapshot() is ConnectivitySnapshot.Unavailable)
    }
    @Test fun repeatedPairUnpairDoesNotGrowTombstonesOrRetainDevices() {
        val c = BluetoothPeerSnapshots(2); c.seed(c.begin(), emptyList())
        repeat(1000) {
            val a = it.toString(); c.event(BluetoothPeerSnapshots.Event.Bond(a, true))
            c.resolve(c.takeRefresh().single(), BluetoothPeerSnapshots.Device(a, "name", true, true))
            c.event(BluetoothPeerSnapshots.Event.Bond(a, false))
        }
        assertTrue(peers(c).isEmpty())
    }
    @Test fun unrelatedUnpairedNameAndDisconnectEventsDoNotQueryOrConsumeBudget() {
        val c = BluetoothPeerSnapshots(2); c.seed(c.begin(), listOf(device()))
        repeat(1000) {
            c.event(BluetoothPeerSnapshots.Event.Name("unpaired-$it"))
            c.event(BluetoothPeerSnapshots.Event.Disconnected("unpaired-$it", 1))
        }
        assertFalse(c.hasRefresh()); assertEquals(1, peers(c).size)
    }

    @Test fun replayedUnpairRepairKeepsRefreshRevisionAndIgnoresUnpairedNames() {
        val c = BluetoothPeerSnapshots(); val epoch = c.begin()
        c.event(BluetoothPeerSnapshots.Event.Name("unpaired"))
        c.event(BluetoothPeerSnapshots.Event.Bond(address, false))
        c.event(BluetoothPeerSnapshots.Event.Bond(address, true))
        c.seed(epoch, listOf(device()))
        val ticket = c.takeRefresh().single(); assertEquals(address, ticket.address)
        assertTrue(c.resolve(ticket, device(name = "paired again")))
        assertEquals("paired again", peers(c).single().name)
    }

}
