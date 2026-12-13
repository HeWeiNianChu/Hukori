package com.hewei.hukori.ipc

import com.google.protobuf.ByteString
import com.hewei.hukori.model.*
import com.hewei.hukori.store.RuleCodec
import com.hewei.hukori.store.proto.StoreProto as P
import org.junit.Assert.*
import org.junit.Test

class AuthenticationPeerPolicyTest {
    @Test fun countingSourceRequiresUpdatedSystemUiWhileLegacyOwnerStillWorks() {
        val peer = HookPeerIdentity(10001, 42, 0, "com.android.systemui", setOf("com.android.systemui"))
        fun validate(method: String, version: Int) {
            val owner = P.Owner.newBuilder().setId("auth").setRevision(7).setProvider(Providers.AUTHENTICATION)
                .setSpec(RuleCodec.hook(HookSpec(packageName = peer.process, processName = peer.process,
                    className = "owned.Authentication", methodName = method))).build()
            val event = P.Event.newBuilder().setRuleId(owner.id).setRevision(7).setNativePlanRevision(7).setUserId(0)
                .setPackageName(peer.process).setProcessName(peer.process).setMethod(method).setPhase(owner.spec.phase)
                .setTriggerEvent(ByteString.copyFromUtf8("{}")).build()
            HookPeerEventPolicy.validate(peer, 0, mapOf(owner.id to owner), version, P.Events.newBuilder().addEvents(event).build().toByteArray())
        }
        validate("lockscreenAuthentication", 70)
        validate(AuthenticationSpec.COUNT_SOURCE_METHOD, AuthenticationSpec.COUNT_RUNTIME_VERSION)
        assertThrows(IllegalArgumentException::class.java) { validate(AuthenticationSpec.COUNT_SOURCE_METHOD, 70) }
    }
}
