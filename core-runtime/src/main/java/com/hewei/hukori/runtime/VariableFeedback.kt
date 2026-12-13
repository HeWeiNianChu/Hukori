package com.hewei.hukori.runtime

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Cancellation identity, NOT a visited-rule/reentry guard. Normal completion never cancels it. */
class VariableFeedback {
    private data class Participant(val epoch: AtomicLong?, val version: Long)
    private val stopped = AtomicBoolean()
    private val participants = ConcurrentHashMap<String, Participant>()
    val cancelled get() = stopped.get() || participants.values.any { it.epoch?.get()?.let { now -> now != it.version } == true }
    fun cancel() { stopped.set(true) }
    internal fun join(rule: String, epoch: AtomicLong? = null) {
        // A second visit retains the original cancellation generation, but is always runnable.
        participants.putIfAbsent(rule, Participant(epoch, epoch?.get() ?: 0))
    }
    fun includes(rule: String) = participants.containsKey(rule)
}
