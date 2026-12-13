package com.hewei.hukori.runtime

import java.util.UUID

/** Retains lifecycle tokens only, never message text/PDU hashes or timestamp-based dedup keys. */
class SmsReceptionLedger(private val limit: Int = 1024, private val byteLimit: Int = 1024 * 1024) {
    class Reception internal constructor(val id: String, internal val rawKey: String,
        val receivedAt: Long, val generation: Long) {
        internal var phases = 0
        internal var closed = false
        internal var blocked = false
    }
    private val receivers = BoundedIdentityLedger<Reception>(limit)
    private val pending = HashMap<String, Reception>()
    private var bytes = 0
    @Synchronized fun reception(receiver: Any, rawKey: String, receivedAt: Long = 0, generation: Long = 0): Reception {
        receivers[receiver]?.let { return it }
        require(rawKey.length in 1..4096) { "sms_lifecycle_key_invalid" }
        val existing = pending[rawKey]
        val token = existing ?: run {
            check(pending.size < limit && bytes + rawKey.length * 2 <= byteLimit) { "sms_lifecycle_ledger_full" }
            Reception(UUID.randomUUID().toString(), rawKey, receivedAt, generation)
        }
        receivers.put(receiver, token)
        if (existing == null) { pending[rawKey] = token; bytes += rawKey.length * 2 }
        return token
    }
    @Synchronized fun find(receiver: Any): Reception? = receivers[receiver]
    @Synchronized fun mark(token: Reception, phase: String): Boolean {
        val flag = when (phase) { "PREFILTER" -> 1; "DELIVERY" -> 2; else -> error("sms_phase") }
        if (token.closed || token.phases and flag != 0 || phase == "DELIVERY" && token.blocked) return false
        token.phases = token.phases or flag
        return true
    }
    /** A rejected queue admission did not publish the phase; an actual later callback may retry. */
    @Synchronized fun unmark(token: Reception, phase: String) {
        val flag = when (phase) { "PREFILTER" -> 1; "DELIVERY" -> 2; else -> error("sms_phase") }
        token.phases = token.phases and flag.inv()
    }
    @Synchronized fun pending(rawKey: String): Reception? = pending[rawKey]
    /** Some vendor pipelines dispatch an explicitly blocked SMS to their spam application. */
    @Synchronized fun blocked(token: Reception) { token.blocked = true }
    /** Observed completed deletion removes just its generation, allowing identical later SMS. */
    @Synchronized fun deleted(token: Reception) {
        token.closed = true
        if (pending.remove(token.rawKey, token)) bytes -= token.rawKey.length * 2
    }
    @Synchronized fun clear() { receivers.clear(); pending.clear(); bytes = 0 }
    @Synchronized fun pendingCount() = pending.size
}
