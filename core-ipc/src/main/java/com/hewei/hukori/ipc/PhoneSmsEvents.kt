package com.hewei.hukori.ipc

import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.serialization.json.JsonPrimitive

/** Validate again at the receiver before admitting SMS into its dedicated bounded queue. */
object PhoneSmsEvents {
    fun decode(identity: HookPeerIdentity, envelope: P.Event, ownerId: String, revision: Long,
        user: Int, normal: Boolean, blocked: Boolean): TriggerEvent {
        require(PhoneNativeEvents.accepts(identity.uid, identity.process, identity.packages))
        require(envelope.ruleId == ownerId && envelope.revision == revision && envelope.userId == user)
        require(envelope.triggerEvent.size() in 1..TelephonyTriggers.MAX_SMS_BYTES)
        val json = envelope.triggerEvent.toStringUtf8()
        DictionaryValues.checkJsonDepth(json)
        val event = Wire.json.decodeFromString<TriggerEvent>(json)
        require(event.userId == user && TelephonyTriggers.validSmsEvent(event))
        val phase = (event.values["phase"] as JsonPrimitive).content
        require(phase == "DELIVERY" && normal || phase == "PREFILTER" && blocked)
        return event
    }
}
