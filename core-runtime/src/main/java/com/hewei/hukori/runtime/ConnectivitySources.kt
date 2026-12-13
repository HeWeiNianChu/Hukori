package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Bluetooth peer discovery cannot occupy the switch lane. Deadlines have their own executor. */
enum class ConnectivityLane {
    LOCATION, BLUETOOTH, WIFI, MOBILE_DATA, HOTSPOT, TORCH, AIRPLANE, NETWORK, BLUETOOTH_PEERS;
    companion object {
        fun of(plan: ConnectivityPlan) = plan.switch?.let { valueOf(it.name) } ?: when(plan.provider) {
            ConnectivityCapabilities.BLUETOOTH_CONNECTION -> BLUETOOTH_PEERS
            ConnectivityCapabilities.WIFI_CONNECTION -> WIFI
            else -> NETWORK
        }
    }
}
interface ConnectivityScheduler {
    fun execute(lane: ConnectivityLane, block: () -> Unit): AutoCloseable
    fun after(delayMillis: Long, block: () -> Unit): AutoCloseable
}
interface ConnectivityBinding : AutoCloseable {
    /** User, physical target and source/service incarnation; stable after bind returns. */
    val key: String
    /** Prepare only the writer. Failure must leave an existing reader usable. */
    fun prepareWrite() {}
    fun releaseWrite() {}
    /** Register before seeding. Partial registration remains owned until stopRead succeeds. */
    fun start(publish: (ConnectivitySnapshot) -> Unit)
    fun stopRead() {}
    fun write(enabled: Boolean)
}
class ConnectivityBindingFailure(val binding: ConnectivityBinding, cause: Throwable) : RuntimeException(cause)
fun interface ConnectivityBackend {
    /** Does not prepare signatures or subscriptions belonging exclusively to a reader/writer. */
    fun bind(plan: ConnectivityPlan, user: Int, invalidated: (Throwable) -> Unit): ConnectivityBinding
}
data class ConnectivityObservation(val snapshot: ConnectivitySnapshot?, val revision: Long, val ready: Boolean, val failure: Throwable?)

/** Prepared owners and actual in-flight users have independent, role-specific leases. Platform
 * calls run on the source lane, outside admission locks. Cancellation is not physical exit. */
class ConnectivitySources(private val backend: ConnectivityBackend, private val scheduler: ConnectivityScheduler,
    private val cleanupFailure: (Throwable) -> Unit = {}) : AutoCloseable {
    private val gate = Any()
    private val entries = HashMap<Pair<Int, String>, Entry>()
    private val liveEntries = HashSet<Entry>()
    private var closed = false
    val released = java.util.concurrent.CompletableFuture<Unit>()
    val cleanupFailureCount get() = synchronized(gate) { liveEntries.count { it.cleanupError != null } }
    val sourceCount get() = synchronized(gate) { entries.size }

    fun acquire(plan: ConnectivityPlan, user: Int): Lease {
        val read = !plan.action || plan.operation == ConnectivityOperation.TOGGLE
        val write = plan.action
        val entry = synchronized(gate) {
            check(!closed) { "系统连接能力已退出" }
            val id = user to plan.sampleKey
            val found = entries[id] ?: run {
                if(liveEntries.size >= 32) throw CapabilityUnavailable("系统连接状态源超过预算")
                Entry(id, plan).also { entries[id] = it; liveEntries += it }
            }
            found.retain(read, write); found
        }
        return Lease(entry, read, write).also { it.ensureReady() }
    }
    inner class Lease internal constructor(private val entry: Entry, private val read: Boolean, private val write: Boolean) : AutoCloseable {
        private val released = AtomicBoolean()
        val user get() = entry.id.first
        val valid get() = !released.get() && !entry.retired
        val sourceActive get() = !entry.retired
        val sourceReady get() = entry.view.ready
        val ready get() = entry.view.let { it.ready && (!read || it.readReady) && (!write || it.writeReady) }
        val key get() = entry.view.key ?: error("系统接口尚未准备")
        val revision get() = entry.view.revision
        val lane get() = entry.lane
        fun checkPreparation() {
            checkValid()
            val view = entry.view
            view.failure?.let { throw it }
            if(write) view.writeFailure?.let { throw it }
            if(read) view.readFailure?.let { throw it }
        }
        fun readSnapshot(): ConnectivitySnapshot? {
            checkValid()
            val view = entry.view
            view.failure?.let { throw it }
            view.readFailure?.let { throw it }
            return if(view.readReady) view.snapshot else null
        }
        fun ensureReady() { checkValid(); entry.ensureReady(read, write) }
        fun retain(): Lease = synchronized(gate) { checkValid(); entry.retain(read, write); Lease(entry, read, write) }
        fun observe(listener: () -> Unit): AutoCloseable = entry.observe(listener)
        fun observeSnapshot(listener: (ConnectivitySnapshot?, Long) -> Unit): AutoCloseable = entry.observe {
            val view = entry.view; listener(if(view.readReady) view.snapshot else null, view.revision)
        }
        /** Business consumers receive the captured View, never a later reread of shared state. */
        fun observeState(listener: (ConnectivityObservation) -> Unit): AutoCloseable = entry.observeState(listener)
        fun write(enabled: Boolean) { checkValid(); check(write); checkPreparation(); check(entry.view.writeReady); entry.binding!!.write(enabled) }
        private fun checkValid() { if(!valid) throw CancellationException("系统连接状态源已退出") }
        override fun close() {
            if(!released.compareAndSet(false, true)) return
            var notify = emptyList<() -> Unit>()
            var roleEnded = false
            val dispose = synchronized(gate) {
                entry.owners--; if(read) entry.readers--; if(write) entry.writers--
                check(entry.owners >= 0 && entry.readers >= 0 && entry.writers >= 0)
                roleEnded = read && entry.readers == 0 || write && entry.writers == 0
                if(entry.owners == 0) {
                    if(entries[entry.id] === entry) entries.remove(entry.id)
                    notify = entry.retire(); true
                } else false
            }
            notify.forEach { it() }
            if(dispose) entry.dispose() else if(roleEnded) entry.releaseUnused()
        }
    }
    internal data class View(val ready: Boolean = false, val key: String? = null,
        val readReady: Boolean = false, val writeReady: Boolean = false,
        val snapshot: ConnectivitySnapshot? = null, val failure: Throwable? = null,
        val readFailure: Throwable? = null, val writeFailure: Throwable? = null, val revision: Long = 0)
    internal inner class Entry(val id: Pair<Int, String>, val plan: ConnectivityPlan) {
        val lane = ConnectivityLane.of(plan)
        var owners = 0
        @Volatile var readers = 0
        @Volatile var writers = 0
        @Volatile var retired = false
        @Volatile var view = View()
        @Volatile var binding: ConnectivityBinding? = null
        @Volatile private var bindingCleanupError: Throwable? = null
        @Volatile private var readCleanupError: Throwable? = null
        @Volatile private var writeCleanupError: Throwable? = null
        val cleanupError get() = bindingCleanupError ?: readCleanupError ?: writeCleanupError
        private var readAttached = false // lane only, includes partially initialized resources
        private var writeAttached = false
        private val queued = AtomicBoolean()
        private val events = Any()
        private var epoch = 0L
        private var readEpoch = 0L
        private val listeners = LinkedHashSet<() -> Unit>()
        private val stateListeners = LinkedHashSet<(ConnectivityObservation) -> Unit>()
        private fun state(view: View) = ConnectivityObservation(view.snapshot, view.revision, view.readReady,
            view.failure ?: view.readFailure ?: if (retired) CancellationException("系统连接状态源已退出") else null)
        fun observeState(listener: (ConnectivityObservation) -> Unit): AutoCloseable = synchronized(events) {
            if (retired) throw CancellationException()
            require(stateListeners.size < 2048) { "连接状态订阅超过预算" }
            stateListeners += listener
            try { listener(state(view)) } catch (t: Throwable) { stateListeners -= listener; throw t }
            AutoCloseable { synchronized(events) { stateListeners -= listener } }
        }
        private fun publishState() {
            val captured = state(view)
            stateListeners.forEach { runCatching { it(captured) } }
        }
        fun retain(read: Boolean, write: Boolean) { owners++; if(read) readers++; if(write) writers++ }
        fun observe(listener: () -> Unit): AutoCloseable {
            synchronized(events) { if(retired) throw CancellationException(); listeners += listener }
            return AutoCloseable { synchronized(events) { listeners -= listener } }
        }
        private fun publish(generation: Long? = null, reading: Long? = null, transform: (View) -> View) {
            val notify = synchronized(events) {
                if(retired || generation != null && generation != epoch || reading != null && reading != readEpoch) return
                view = transform(view).copy(revision = view.revision + 1)
                publishState()
                listeners.toList()
            }
            notify.forEach { it() }
        }
        private fun report(error: Throwable, read: Boolean? = null) {
            when(read) { true -> readCleanupError = error; false -> writeCleanupError = error; null -> bindingCleanupError = error }
            runCatching { cleanupFailure(error) }
        }
        private fun releaseReader() { binding!!.stopRead(); readAttached = false; readCleanupError = null }
        private fun releaseWriter() { binding!!.releaseWrite(); writeAttached = false; writeCleanupError = null }
        private fun invalidated(generation: Long, error: Throwable) {
            // Invalidation and its empty view are one publication. An old callback must not
            // overwrite a freshly rebound source between advancing the epoch and clearing it.
            val (invalidatedEpoch, notify) = synchronized(events) {
                if(generation != epoch || retired) return
                ++epoch; ++readEpoch
                view = view.copy(ready = false, readReady = false, writeReady = false, snapshot = null,
                    failure = error, revision = view.revision + 1)
                publishState()
                epoch to listeners.toList()
            }
            notify.forEach { it() }
            try { scheduler.execute(lane) {
                if(synchronized(events) { epoch == invalidatedEpoch && !view.ready }) closeBinding()
            } } catch(t: Throwable) { report(t) }
        }
        fun ensureReady(read: Boolean, write: Boolean) {
            if(retired || view.let { it.ready && (!read || it.readReady) && (!write || it.writeReady) } || !queued.compareAndSet(false, true)) return
            // Only a real acquire/execute retries a failed role, never a timer or another role's event.
            synchronized(events) { view = view.copy(failure = null,
                readFailure = if(read) null else view.readFailure, writeFailure = if(write) null else view.writeFailure) }
            try { scheduler.execute(lane) {
                try {
                    if(retired) return@execute
                    if(!view.ready) {
                        if(!closeBinding()) return@execute
                        val generation = synchronized(events) { ++epoch }
                        val created = backend.bind(plan, id.first) { error -> invalidated(generation, error) }
                        binding = created
                        synchronized(events) {
                            if(generation != epoch || retired) return@execute
                            view = View(ready = true, key = created.key, revision = view.revision + 1)
                        }
                    }
                    val generation = synchronized(events) { epoch }
                    if(writers > 0 && !view.writeReady && view.writeFailure == null) {
                        try {
                            if(writeAttached) releaseWriter()
                            writeAttached = true; binding!!.prepareWrite()
                            publish(generation) { it.copy(writeReady = true, writeFailure = null) }
                        } catch(t: Throwable) {
                            try { releaseWriter() } catch(cleanup: Throwable) { t.addSuppressed(cleanup); report(cleanup, false) }
                            publish(generation) { it.copy(writeReady = false, writeFailure = t) }
                        }
                    }
                    if(readers > 0 && !view.readReady && view.readFailure == null) {
                        val reading = synchronized(events) { ++readEpoch }
                        try {
                            if(readAttached) releaseReader()
                            readAttached = true
                            binding!!.start { snapshot ->
                                publish(generation,reading) { it.copy(snapshot = snapshot) }
                            }
                            // An early callback cannot make a partial/failed registration ready.
                            publish(generation) { it.copy(readReady = true, readFailure = null) }
                        } catch(t: Throwable) {
                            synchronized(events) { ++readEpoch }
                            try { releaseReader() } catch(cleanup: Throwable) { t.addSuppressed(cleanup); report(cleanup, true) }
                            publish(generation) { it.copy(readReady = false, snapshot = null, readFailure = t) }
                        }
                    }
                    publish(generation) { it }
                } catch(t: Throwable) {
                    if(t is ConnectivityBindingFailure) { binding = t.binding; report(t) }
                    publish { it.copy(ready = false, readReady = false, writeReady = false, snapshot = null, failure = t) }
                } finally {
                    if(!view.ready && cleanupError == null) closeBinding()
                    queued.set(false)
                    // A newly acquired role may have arrived while the other role was preparing.
                    val next = view
                    val readNeeded=readers>0 && !next.readReady && next.readFailure==null
                    val writeNeeded=writers>0 && !next.writeReady && next.writeFailure==null
                    if(!retired && next.ready && (readNeeded || writeNeeded))ensureReady(readNeeded,writeNeeded)
                }
            } } catch(t: Throwable) { queued.set(false); publish { it.copy(failure = t) } }
        }
        fun releaseUnused() {
            if(retired || readers > 0 && writers > 0) return
            try { scheduler.execute(lane) {
                if(retired) return@execute
                var readReleased=false;var writeReleased=false
                if(readers == 0 && readAttached) {
                    synchronized(events) { ++readEpoch }
                    publish { it.copy(readReady = false, snapshot = null) }
                    try { releaseReader(); readReleased=true }
                    catch(t: Throwable) { report(t, true); publish { it.copy(readFailure = t) } }
                }
                if(writers == 0 && writeAttached) {
                    publish { it.copy(writeReady = false) }
                    try { releaseWriter(); writeReleased=true }
                    catch(t: Throwable) { report(t, false); publish { it.copy(writeFailure = t) } }
                }
                // A fresh owner can arrive while unregister/release is in progress.
                if(readReleased && readers>0 || writeReleased && writers>0)ensureReady(readReleased && readers>0,writeReleased && writers>0)
            } } catch(t: Throwable) { report(t) }
        }
        fun retire(): List<() -> Unit> = synchronized(events) {
            retired = true; ++epoch; ++readEpoch; view = View()
            publishState(); stateListeners.clear()
            listeners.toList().also { listeners.clear() }
        }
        private fun closeBinding(): Boolean {
            val old = binding ?: return true
            return try {
                old.close(); binding = null; readAttached = false; writeAttached = false
                bindingCleanupError = null; readCleanupError = null; writeCleanupError = null; true
            } catch(t: Throwable) {
                report(t); publish { it.copy(ready = false, readReady = false, writeReady = false, snapshot = null, failure = t) }; false
            }
        }
        fun dispose() {
            try { scheduler.execute(lane) {
                if(closeBinding()) synchronized(gate) {
                    liveEntries.remove(this); if(closed && liveEntries.isEmpty()) released.complete(Unit)
                }
            } } catch(t: Throwable) { report(t) }
        }
    }
    fun reset() {
        val retry = synchronized(gate) { liveEntries.filter { it.retired && it.owners == 0 && it.cleanupError != null } }
        retry.forEach { it.dispose() }
        val notify = synchronized(gate) { entries.values.flatMap { it.retire() }.also { entries.clear() } }
        notify.forEach { it() }
    }
    override fun close() { synchronized(gate) { closed = true; if(liveEntries.isEmpty()) released.complete(Unit) }; reset() }
}
