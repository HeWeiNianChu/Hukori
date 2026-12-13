package com.hewei.hukori.ipc

import com.hewei.hukori.model.AuthenticationSpec
import com.hewei.hukori.model.Providers
import com.hewei.hukori.model.NfcNativeEvents
import com.hewei.hukori.model.NfcTriggers
import com.hewei.hukori.model.FileMediaTriggers
import com.hewei.hukori.model.PhoneNativeEvents
import com.hewei.hukori.model.ScreenshotTriggers
import com.hewei.hukori.model.ScreenshotNativeEvents
import com.hewei.hukori.model.TriggerEvent
import com.hewei.hukori.model.Wire
import com.hewei.hukori.model.DictionaryValues
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import com.hewei.hukori.model.TelephonyTriggers
import com.hewei.hukori.store.proto.StoreProto as P

/** Shared by plan projection and the authenticated Binder submit boundary. No Android calls. */
internal object HookPeerEventPolicy {
    fun owns(identity: HookPeerIdentity, user: Int, owner: P.Owner, native: Boolean): Boolean {
        if (owner.spec.packageName !in identity.packages || owner.spec.processName != identity.process) return false
        if (native && owner.provider == NfcTriggers.ID) return NfcNativeEvents.accepts(identity.uid, identity.process, identity.packages)
        if (native && owner.provider == TelephonyTriggers.SMS)
            return PhoneNativeEvents.accepts(identity.uid, identity.process, identity.packages)
        if (native && owner.provider == ScreenshotTriggers.ID && !ScreenshotNativeEvents.accepts(identity.process, identity.packages, owner.spec.processName)) return false
        return native && owner.provider==FileMediaTriggers.SCREEN_RECORD && owner.spec.packageName=="com.android.systemui" || identity.user == user || identity.process == "com.android.systemui" && identity.process in identity.packages ||
            native && owner.provider == ScreenshotTriggers.ID &&
                ScreenshotNativeEvents.usesActiveUser(identity.process, identity.packages, owner.spec.processName)
    }

    fun validate(identity: HookPeerIdentity, user: Int, owners: Map<String, P.Owner>, version: Int, bytes: ByteArray) {
        require(bytes.size <= TelephonyTriggers.MAX_SMS_BATCH_BYTES)
        val batch = P.Events.parseFrom(bytes)
        require(batch.eventsCount <= 32)
        val smsOnly = batch.eventsCount == 1 && owners[batch.getEvents(0).ruleId]?.provider == TelephonyTriggers.SMS
        require(bytes.size <= 256 * 1024 || smsOnly)
        for (event in batch.eventsList) {
            val owner = owners[event.ruleId] ?: error("unknown_owner")
            val native = !event.triggerEvent.isEmpty
            require(owns(identity, user, owner, native) && event.userId == user && event.revision == owner.revision)
            require(event.packageName in identity.packages && event.processName == identity.process)
            require(event.packageName == owner.spec.packageName && event.processName == owner.spec.processName &&
                event.method == owner.spec.methodName && event.phase == owner.spec.phase)
            require(event.occurrenceId.length <= 128)
            require(event.triggerEvent.size() <= if (owner.provider == TelephonyTriggers.SMS) TelephonyTriggers.MAX_SMS_BYTES else 64 * 1024)
            require(!native || owner.provider in setOf("system.authentication", ScreenshotTriggers.ID, TelephonyTriggers.SMS, NfcTriggers.ID) + FileMediaTriggers.peers)
            if (native && owner.provider != TelephonyTriggers.SMS && version >= com.hewei.hukori.model.ControlCapabilities.MIN_RUNTIME_VERSION)
                require(event.nativePlanRevision > 0) { "native_capture_revision_required" }
            require(owner.provider != TelephonyTriggers.SMS || native && smsOnly && version >= TelephonyTriggers.MIN_RUNTIME_VERSION)
            if (owner.provider == Providers.AUTHENTICATION && owner.spec.methodName == AuthenticationSpec.COUNT_SOURCE_METHOD)
                require(native && version >= AuthenticationSpec.COUNT_RUNTIME_VERSION) { "authentication_count_source_requires_update" }
            if(owner.provider==NfcTriggers.ID) {
                require(native && version>=NfcNativeEvents.MIN_RUNTIME_VERSION && event.triggerEvent.size()<=2048)
                require(event.nativePlanRevision==owner.revision) { "nfc_capture_owner_changed" }
                val json=event.triggerEvent.toStringUtf8();DictionaryValues.checkJsonDepth(json,16)
                val payload=Wire.json.decodeFromString<TriggerEvent>(json)
                require(payload.userId==user && NfcNativeEvents.valid(payload))
            }
            if (owner.provider in FileMediaTriggers.peers) {
                require(native && version >= FileMediaTriggers.MIN_RUNTIME_VERSION)
                val json=event.triggerEvent.toStringUtf8(); DictionaryValues.checkJsonDepth(json)
                val payload=Wire.json.decodeFromString<TriggerEvent>(json)
                require(payload.provider==owner.provider && payload.userId==user && FileMediaTriggers.validEvent(payload))
            }
            if (owner.provider == ScreenshotTriggers.ID) {
                require(native && version >= ScreenshotTriggers.MIN_RUNTIME_VERSION)
                val json=event.triggerEvent.toStringUtf8(); DictionaryValues.checkJsonDepth(json)
                val payload=Wire.json.decodeFromString<TriggerEvent>(json)
                require(payload.userId == user && ScreenshotTriggers.validEvent(payload))
                require(ScreenshotNativeEvents.allowsStage(owner.screenshotRequested,owner.screenshotSaved,(payload.values["stage"] as? JsonPrimitive)?.contentOrNull))
            }
            require(event.argsCount <= 16 && event.argsList.all { it.value.length <= 2048 && it.type.length <= 256 } &&
                event.result.value.length <= 2048 && event.contextCount <= 32 && event.contextMap.all { it.key.length <= 128 && it.value.length <= 2048 })
        }
    }
}
