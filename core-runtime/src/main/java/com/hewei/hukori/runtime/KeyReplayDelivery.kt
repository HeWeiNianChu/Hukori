package com.hewei.hukori.runtime

/** The production replay transaction, with platform calls isolated behind an owned-event port. */
class KeyReplayDelivery<E>(private val port: Port<E>) {
    data class Identity(val device: Int, val display: Int, val code: Int, val pointer: Boolean = false)
    data class State(val identity: Identity, val begins: Boolean, val ends: Boolean)
    interface Port<E> {
        /** Creates a new, owned event. Projection may decline a fully intercepted pointer frame. */
        fun prepare(frame: KeyInputCapture.Frame<E>, offset: Long): E?
        fun state(event: E): State?
        fun copy(event: E): E
        fun cancelled(event: E): E
        fun release(event: E)
        fun policy(event: E, flags: Int): Int
        /** The port passes a distinct copy to the system filter, preserving this owned event. */
        fun filter(event: E, flags: Int): Boolean
        fun inject(event: E, flags: Int): Boolean
        fun filterEpoch(): Long
        fun currentUser(): Boolean
        fun clearProjection()
    }
    private class Held<E>(val event: E, var flags: Int, var epoch: Long,
        var policy: Boolean = false, var filter: Boolean = false, var injected: Boolean = false)
    private val held = LinkedHashMap<Identity, Held<E>>()
    fun hasHeld() = held.isNotEmpty()
    fun send(frame: KeyInputCapture.Frame<E>, offset: Long, valid: () -> Boolean) {
        if (!valid() || !port.currentUser()) return
        val event = port.prepare(frame, offset) ?: return
        try {
            val state = port.state(event)
            var entry = state?.let { held[it.identity] }
            if (state?.begins == true && entry == null) {
                entry = Held(port.copy(event), frame.policyFlags, port.filterEpoch())
                held[state.identity] = entry
            }
            var flags = frame.policyFlags
            if (frame.deferredPolicy && state?.identity?.pointer == false) {
                if (!valid() || !port.currentUser()) return
                // Mark entry before DOWN; remove the UP claim before invoking it. An unknown
                // write never retries that write, while a submitted DOWN gets one cancellation.
                entry?.policy = !state.ends
                val result = port.policy(event, flags)
                flags = if (result and ACTION_PASS_TO_USER != 0) flags or POLICY_PASS_TO_USER
                    else flags and POLICY_PASS_TO_USER.inv()
            }
            if (!valid() || !port.currentUser()) return
            entry?.apply {
                this.flags = flags; epoch = port.filterEpoch(); filter = state?.ends != true
                if(state?.ends==true)injected=false
            }
            val dispatch = port.filter(event, flags)
            if (!dispatch || !valid() || !port.currentUser()) return
            entry?.injected = state?.ends != true
            check(port.inject(event, flags)) { "input_replay_rejected" }
        } finally {
            val state = port.state(event)
            if (state?.ends == true) held[state.identity]?.takeIf { !it.policy && !it.filter && !it.injected }?.let {
                held.remove(state.identity);port.release(it.event)
            }
            port.release(event)
        }
    }
    /** Cancellation is a separate, once-only operation, never a retry of an uncertain input. */
    fun balance(device: Int? = null) {
        var failure: Throwable? = null
        fun attempt(block: () -> Unit) {
            try { block() } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
        }
        val entries = held.filterKeys {device==null || it.device==device}.values.toList()
        held.keys.removeAll {device==null || it.device==device}
        entries.forEach { entry ->
            attempt {try {
                // The old user's stream is discarded. Android retires its focused input state;
                // never replay policy, accessibility or native input into the newly active user.
                if (port.currentUser()) {
                    val cancel = port.cancelled(entry.event)
                    try {
                    if (entry.policy) attempt { if (port.currentUser()) port.policy(cancel, entry.flags) }
                    var dispatch = entry.injected
                    if (entry.filter && entry.epoch == port.filterEpoch()) attempt {
                        if (port.currentUser()) dispatch = port.filter(cancel, entry.flags)
                    }
                    if (dispatch) attempt {
                        if (port.currentUser()) check(port.inject(cancel, entry.flags)) { "input_cancel_rejected" }
                    }
                    } finally { attempt { port.release(cancel) } }
                }
            } finally { attempt { port.release(entry.event) } }}
        }
        if(device==null)attempt {port.clearProjection()}
        failure?.let { throw it }
    }
    companion object {
        const val ACTION_PASS_TO_USER = 1
        const val POLICY_PASS_TO_USER = 0x40000000
    }
}
