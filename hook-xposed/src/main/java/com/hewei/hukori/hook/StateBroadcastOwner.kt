package com.hewei.hukori.hook

import com.hewei.hukori.model.StateTriggers as S

/** Values are copied at receipt; no Intent or system service escapes into the state queue. */
internal data class StateBroadcastValue(val enabled: Boolean, val mode: String? = null) {
    companion object {
        fun interruptionFilter(value: Int): StateBroadcastValue? = when (value) {
            1 -> StateBroadcastValue(false, "0") // ALL -> zen OFF
            2 -> StateBroadcastValue(true, "1")  // PRIORITY
            3 -> StateBroadcastValue(true, "2")  // NONE
            4 -> StateBroadcastValue(true, "3")  // ALARMS
            else -> null
        }
        fun booleanExtra(value: Any?): StateBroadcastValue? = (value as? Boolean)?.let(::StateBroadcastValue)
    }
}

/** prepare allocates no subscription; register/close own exactly one receiver. */
internal fun interface StateBroadcastBackend {
    fun prepare(id: String, user: Int, receive: (Boolean, () -> StateBroadcastValue?) -> Unit): StateBroadcastRegistration
}
internal interface StateBroadcastRegistration : AutoCloseable {
    fun register()
    fun initial(): StateBroadcastValue?
}

/** Serializes initial reads with receipt and queue insertion, never waits for the state worker. */
internal class StateBroadcastOwner(
    val id: String,
    private val user: Int,
    private val capture: () -> SourceEventScope.Stamp,
    private val accepts: (SourceEventScope.Stamp) -> Boolean,
    private val sample: (StateBroadcastOwner, SourceEventScope.Stamp, StateBroadcastValue?, Boolean) -> Unit,
    private val failure: (StateBroadcastOwner, SourceEventScope.Stamp, Throwable) -> Unit,
) : AutoCloseable {
    private val lock = Any()
    @Volatile var active = true
        private set
    private var registration: StateBroadcastRegistration? = null
    private var closed = false
    private var registered = false
    fun start(backend: StateBroadcastBackend) {
        synchronized(lock) {
            check(active && registration == null)
            registration = backend.prepare(id, user, ::receive)
            requireNotNull(registration).register()
            registered = true
        }
    }
    private fun receive(initial: Boolean, read: () -> StateBroadcastValue?) {
        val stamp = capture()
        synchronized(lock) {
            if (!valid(stamp)) return
            try {
                val value = read() ?: return
                if (valid(stamp)) sample(this, stamp, value, initial)
            } catch (error: Throwable) {
                if (valid(stamp)) failure(this, stamp, error)
            }
        }
    }
    fun initialize() {
        val stamp = capture()
        synchronized(lock) {
            if (!valid(stamp)) return
            try {
                val value = requireNotNull(registration).initial()
                check(value != null || id == S.AIRPLANE) { "系统状态未知；等待有效变化通知" }
                if (valid(stamp)) sample(this, stamp, value, true)
            } catch (error: Throwable) {
                if (valid(stamp)) failure(this, stamp, error)
            }
        }
    }
    private fun valid(stamp: SourceEventScope.Stamp) = active && registered && stamp.user == user && accepts(stamp)
    override fun close() {
        // A callback already waiting for the lock must not read or publish after retirement.
        active = false
        synchronized(lock) {
            if (closed) return
            registration?.close() // Retain the registration when unregister throws, for retry.
            registration = null
            closed = true
        }
    }
}
