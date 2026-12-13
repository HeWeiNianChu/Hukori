package com.hewei.hukori.ipc

import com.google.protobuf.ByteString
import com.hewei.hukori.model.*
import com.hewei.hukori.store.RuleCodec
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class PhoneSmsPolicyTest {
    private val phone = HookPeerIdentity(1001, 42, 0, "com.android.phone", setOf("com.android.phone"))
    private fun owner(provider: String = TelephonyTriggers.SMS, process: String = phone.process) = P.Owner.newBuilder()
        .setId("owner:$provider").setRevision(7).setProvider(provider).setSmsNormal(true).setSmsBlocked(true)
        .setSpec(RuleCodec.hook(HookSpec(packageName = process, processName = process, className = "owned.Fixture", methodName = "event"))).build()
    private fun body(phase: String = "DELIVERY", user: Int = 10) = TriggerEvent(id = "owned", provider = TelephonyTriggers.SMS, userId = user, timestamp = 1000, capturedNanos = 1,
        values = mapOf("smsId" to JsonPrimitive("reception"), "body" to JsonPrimitive("original\r\n短信"),
            "format" to JsonPrimitive("3gpp"), "phase" to JsonPrimitive(phase), "partCount" to JsonPrimitive(1), "receivedAt" to JsonPrimitive(1000)))
    private fun event(owner: P.Owner = owner(), body: TriggerEvent? = body()) = P.Event.newBuilder()
        .setRuleId(owner.id).setRevision(owner.revision).setUserId(10).setPackageName(owner.spec.packageName)
        .setProcessName(owner.spec.processName).setMethod(owner.spec.methodName).setPhase(owner.spec.phase)
        .apply { body?.let { setTriggerEvent(ByteString.copyFromUtf8(Wire.json.encodeToString(it))) } }.build()
    private fun validate(events: List<P.Event>, owner: P.Owner = owner(), identity: HookPeerIdentity = phone, version: Int = TelephonyTriggers.MIN_RUNTIME_VERSION) =
        HookPeerEventPolicy.validate(identity, 10, mapOf(owner.id to owner), version, P.Events.newBuilder().addAllEvents(events).build().toByteArray())

    @Test fun smsCrossUserProjectionDoesNotExtendToMethodsOrOtherProviders() {
        assertTrue(HookPeerEventPolicy.owns(phone, 10, owner(), native = true))
        assertFalse(HookPeerEventPolicy.owns(phone, 10, owner(), native = false))
        assertFalse(HookPeerEventPolicy.owns(phone, 10, owner(""), native = false))
        assertFalse(HookPeerEventPolicy.owns(phone, 10, owner(Providers.AUTHENTICATION), native = true))
        val systemUi = HookPeerIdentity(10002, 4, 0, "com.android.systemui", setOf("com.android.systemui"))
        assertTrue(HookPeerEventPolicy.owns(systemUi, 10, owner(ScreenshotTriggers.ID, systemUi.process), native = true))
        assertTrue(HookPeerEventPolicy.owns(phone.copy(user = 10), 10, owner(""), native = false))
    }
    @Test fun authenticatedSmsNeedsExactUidProcessPackageRevisionUserAndProtocol() {
        val valid = event(); validate(listOf(valid))
        listOf(phone.copy(uid = 10123), phone.copy(process = "com.android.phone:other"), phone.copy(packages = setOf("other"))).forEach {
            assertThrows(IllegalArgumentException::class.java) { validate(listOf(valid), identity = it) }
        }
        listOf(valid.toBuilder().setRevision(8).build(), valid.toBuilder().setUserId(0).build(),
            valid.toBuilder().setMethod("forged").build(), event(body = null)).forEach {
            assertThrows(IllegalArgumentException::class.java) { validate(listOf(it)) }
        }
        assertThrows(IllegalArgumentException::class.java) { validate(listOf(valid), version = TelephonyTriggers.MIN_RUNTIME_VERSION - 1) }
        assertThrows(IllegalArgumentException::class.java) { validate(listOf(valid, valid)) }
    }
    @Test fun smsBudgetDoesNotRaiseScreenshotOrAuthenticationPayloadLimits() {
        val large = event().toBuilder().setTriggerEvent(ByteString.copyFrom(ByteArray(200 * 1024))).build()
        validate(listOf(large))
        assertThrows(IllegalArgumentException::class.java) { validate(listOf(large.toBuilder().setTriggerEvent(ByteString.copyFrom(ByteArray(TelephonyTriggers.MAX_SMS_BYTES + 1))).build())) }
        for (provider in listOf(ScreenshotTriggers.ID, Providers.AUTHENTICATION)) {
            val owner = owner(provider)
            val old = event(owner).toBuilder().setTriggerEvent(ByteString.copyFrom(ByteArray(65537))).build()
            assertThrows(IllegalArgumentException::class.java) { validate(listOf(old), owner, phone.copy(user = 10)) }
        }
    }
    @Test fun receiverValidatesNativeIdentityScopeAndBodyBeforeQueueAdmission() {
        val owner = owner()
        fun decode(value: P.Event, normal: Boolean = true, blocked: Boolean = false) = PhoneSmsEvents.decode(phone, value, owner.id, 7, 10, normal, blocked)
        assertEquals(body(), decode(event()))
        assertThrows(IllegalArgumentException::class.java) { decode(event(body = body("PREFILTER"))) }
        assertEquals(body("PREFILTER"), decode(event(body = body("PREFILTER")), normal = false, blocked = true))
        listOf(body(user = 0), body().copy(truncated = true), body().copy(provider = ScreenshotTriggers.ID),
            body().copy(triggerIds = listOf("forged")), body().copy(values = body().values + ("eligibleSubscriptions" to JsonArray(emptyList())))).forEach {
            assertThrows(IllegalArgumentException::class.java) { decode(event(body = it)) }
        }
        assertThrows(IllegalArgumentException::class.java) { decode(event().toBuilder().setRevision(6).build()) }
    }
    @Test fun deeplyNestedOrMalformedJsonFailsWithoutParsingUnboundedDepth() {
        for (json in listOf("[".repeat(500) + "0" + "]".repeat(500), "{bad")) {
            assertThrows(Exception::class.java) {
                PhoneSmsEvents.decode(phone, event().toBuilder().setTriggerEvent(ByteString.copyFromUtf8(json)).build(), owner().id, 7, 10, true, true)
            }
        }
    }
}
