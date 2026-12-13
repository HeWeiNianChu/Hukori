package com.hewei.hukori.runtime

import com.hewei.hukori.model.TriggerEvent
import com.hewei.hukori.model.TelephonyTriggers
import com.hewei.hukori.model.TouchIdleTriggers
import com.hewei.hukori.model.NfcTriggers

/** Serializes final admission with the host's user/plan publication, never with source callbacks. */
class TriggerDeliveryGate(private val lock: Any, private val user: () -> Int,
    private val plan: () -> TriggerRouter.Plan) {
    fun deliver(event: TriggerEvent, revision: Long, submit: (TriggerRouter.Plan) -> Unit): Boolean = synchronized(lock) {
        val view = plan()
        if (event.userId != user() || revision != view.revision) return@synchronized false
        submit(view)
        true
    }
    /** Authentication keeps stable counting interests across unrelated command edits.
     * The router fences each subscription by its own creation/reset timestamp. */
    fun authentication(event: TriggerEvent, submit: (TriggerRouter.Plan) -> Unit): Boolean = synchronized(lock) {
        if (event.provider != com.hewei.hukori.model.Providers.AUTHENTICATION || event.userId != user()) return@synchronized false
        submit(plan())
        true
    }
    /** Foreign application events require a scoped index and still run the owner's captured rule plan. */
    fun application(event: TriggerEvent, revision: Long, authorized: (Int, Int) -> Boolean, submit: (TriggerRouter.Plan) -> Unit): Boolean = synchronized(lock) {
        val view = plan()
        val owner = user()
        if (revision != view.revision || event.userId != owner && !authorized(owner, event.userId)) return@synchronized false
        submit(view)
        true
    }
    /** A due idle event survives unrelated edits; router fences reject disabled/replaced interests. */
    fun touchIdle(event: TriggerEvent, sourceCurrent: () -> Boolean, submit: (TriggerRouter.Plan) -> Unit): Boolean = synchronized(lock) {
        if(event.provider != TouchIdleTriggers.ID || event.userId != user() || !sourceCurrent()) return@synchronized false
        submit(plan())
        true
    }
    /** Telephony uses stable subscription fences; unrelated plan publications keep events valid. */
    fun telephony(event: TriggerEvent, sourceCurrent: () -> Boolean, submit: (TriggerRouter.Plan) -> Unit): Boolean = synchronized(lock) {
        if (event.provider !in TelephonyTriggers.ids || event.userId != user() || !sourceCurrent()) return@synchronized false
        submit(plan())
        true
    }
    /** NFC capture owners have their own revision; opening a draft must not replace rule plans. */
    fun nfc(event: TriggerEvent, sourceCurrent: () -> Boolean, submit: (TriggerRouter.Plan) -> Unit): Boolean = synchronized(lock) {
        if (event.provider != NfcTriggers.ID || event.userId != user() || !sourceCurrent()) return@synchronized false
        submit(plan())
        true
    }

}
