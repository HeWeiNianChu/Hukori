package com.hewei.hukori.runtime

/** Paired-only ACL state. Initial connected devices have unknown transport (0). An ambiguous
 * disconnect requests one device refresh; it never guesses OFF or re-enumerates all devices. */
class BluetoothPeerSnapshots(private val capacity: Int = 256) {
    data class Device(val address: String, val name: String?, val paired: Boolean, val connected: Boolean)
    sealed interface Event {
        val address: String
        data class Connected(override val address: String, val transport: Int) : Event
        data class Disconnected(override val address: String, val transport: Int) : Event
        data class Bond(override val address: String, val paired: Boolean) : Event
        data class Name(override val address: String) : Event
    }
    data class Ticket(val epoch: Long, val address: String, val revision: Long)
    private data class Row(var name: String?, var paired: Boolean?, val transports: MutableSet<Int>, var uncertain: Boolean = false)
    private val rows = LinkedHashMap<String, Row>()
    private val revisions = HashMap<String, Long>()
    private val buffered = ArrayList<Event>()
    private val refresh = LinkedHashSet<String>()
    private var epoch = 0L
    private var nextRevision = 0L
    private var accepting = true
    private var seeding = true
    private var fault: String? = null
    @Synchronized fun begin(): Long { epoch++; accepting = true; seeding = true; fault = null; rows.clear(); revisions.clear(); buffered.clear(); refresh.clear(); return epoch }
    @Synchronized fun off() { begin(); accepting = false; seeding = false }
    @Synchronized fun budgetFailure() = fault
    @Synchronized fun current(generation: Long) = generation == epoch
    @Synchronized fun hasRefresh() = !seeding && refresh.isNotEmpty()
    @Synchronized fun seed(generation: Long, devices: List<Device>): Boolean {
        if(generation != epoch || !seeding) return false
        if(devices.size > capacity) { fail(); return false }
        devices.filter { it.paired }.forEach { rows[it.address] = Row(it.name, true, if(it.connected) mutableSetOf(0) else mutableSetOf()) }
        seeding = false
        revisions.clear()
        buffered.toList().forEach { event -> revisions[event.address] = ++nextRevision; apply(event) }
        buffered.clear()
        return true
    }
    @Synchronized fun event(event: Event) {
        if(!accepting) return
        // Name/disconnect broadcasts for nearby unpaired devices do not belong to this cache.
        // During seeding they remain buffered because paired membership is not known yet.
        if(!seeding && event.address !in rows && (event is Event.Name || event is Event.Disconnected)) return
        if(revisions.size >= capacity && event.address !in revisions) { fail(); return }
        revisions[event.address] = ++nextRevision
        if(seeding) { if(buffered.size >= capacity) fail() else buffered += event } else apply(event)
    }
    private fun apply(event: Event) {
        if(event.address !in rows && (event is Event.Name || event is Event.Disconnected)) {
            revisions.remove(event.address); return
        }
        if(event is Event.Bond && !event.paired) { rows.remove(event.address); refresh.remove(event.address); revisions.remove(event.address); return }
        if(rows.size >= capacity && event.address !in rows) { fail(); return }
        val row = rows.getOrPut(event.address) { Row(null, null, mutableSetOf()) }
        when(event) {
            is Event.Connected -> { row.transports += event.transport; row.uncertain = false; if(row.paired == null) refresh += event.address }
            is Event.Disconnected -> {
                if(event.transport == 0 || 0 in row.transports) { row.uncertain = true; refresh += event.address }
                else row.transports -= event.transport
            }
            is Event.Bond -> { row.paired = true; row.uncertain = true; refresh += event.address }
            is Event.Name -> { row.name = null; refresh += event.address }
        }
    }
    @Synchronized fun takeRefresh(): List<Ticket> = if(seeding) emptyList() else refresh.map { Ticket(epoch, it, revisions[it] ?: 0) }.also { refresh.clear() }
    @Synchronized fun resolve(ticket: Ticket, device: Device): Boolean {
        if(ticket.epoch != epoch || seeding || revisions[ticket.address] != ticket.revision) return false
        if(!device.paired) { rows.remove(ticket.address); revisions.remove(ticket.address) }
        else rows[ticket.address] = Row(device.name, true, if(device.connected) mutableSetOf(0) else mutableSetOf())
        return true
    }
    @Synchronized fun failed(ticket: Ticket) {
        if(ticket.epoch == epoch && revisions[ticket.address] == ticket.revision) rows[ticket.address]?.uncertain = true
    }
    @Synchronized fun snapshot(): ConnectivitySnapshot? {
        fault?.let { return ConnectivitySnapshot.Unavailable(it) }
        if(seeding) return null
        if(rows.values.any { it.uncertain || it.paired == null }) return ConnectivitySnapshot.Unavailable("蓝牙设备状态正在确认")
        return ConnectivitySnapshot.Peers(rows.mapNotNull { (address, row) ->
            if(row.paired == true && row.transports.isNotEmpty()) ConnectivitySnapshot.Peer(row.name, address) else null
        })
    }
    private fun fail() { fault = "蓝牙事件或配对设备超过缓存预算"; buffered.clear(); refresh.clear() }
}
