package com.hewei.hukori.ipc

import com.google.protobuf.ByteString
import com.hewei.hukori.model.*
import com.hewei.hukori.store.RuleCodec
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class NfcPeerPolicyTest {
    private val nfc=HookPeerIdentity(1027,42,0,NfcTriggers.PACKAGE,setOf(NfcTriggers.PACKAGE))
    private val owner=P.Owner.newBuilder().setId("nfc").setRevision(7).setProvider(NfcTriggers.ID)
        .setSpec(RuleCodec.hook(HookSpec(packageName=NfcTriggers.PACKAGE,processName=NfcTriggers.PACKAGE,className="owned.Fixture",methodName="tag"))).build()
    private val payload=TriggerEvent(id="owned-tag",provider=NfcTriggers.ID,userId=10,capturedNanos=100,values=mapOf("uid" to JsonPrimitive("04AABB00")))
    private fun event(body:String=Wire.json.encodeToString(payload))=P.Event.newBuilder().setRuleId(owner.id).setRevision(7).setNativePlanRevision(7).setUserId(10)
        .setPackageName(nfc.process).setProcessName(nfc.process).setMethod(owner.spec.methodName).setPhase(owner.spec.phase)
        .setTriggerEvent(ByteString.copyFromUtf8(body)).build()
    private fun validate(value:P.Event=event(),peer:HookPeerIdentity=nfc,version:Int=NfcNativeEvents.MIN_RUNTIME_VERSION)=
        HookPeerEventPolicy.validate(peer,10,mapOf(owner.id to owner),version,P.Events.newBuilder().addEvents(value).build().toByteArray())
    @Test fun onlyAuthenticatedNfcNativeEventsMayProjectToTheActiveUser() {
        validate()
        assertThrows(IllegalArgumentException::class.java){validate(event().toBuilder().clearNativePlanRevision().build())}
        assertThrows(IllegalArgumentException::class.java){validate(event().toBuilder().setNativePlanRevision(6).build())}
        assertTrue(HookPeerEventPolicy.owns(nfc,10,owner,true));assertFalse(HookPeerEventPolicy.owns(nfc,10,owner,false))
        for(peer in listOf(nfc.copy(uid=10001),nfc.copy(process="com.android.nfc:other"),nfc.copy(packages=setOf("other.example"))))
            assertThrows(IllegalArgumentException::class.java){validate(peer=peer)}
        assertThrows(IllegalArgumentException::class.java){validate(version=NfcNativeEvents.MIN_RUNTIME_VERSION-1)}
        assertThrows(IllegalArgumentException::class.java){validate(event().toBuilder().setRevision(6).build())}
        assertThrows(IllegalArgumentException::class.java){validate(event().toBuilder().setUserId(0).build())}
    }
    @Test fun peerCannotInjectTagsOtherFieldsOrDeepJson() {
        val invalid=listOf(payload.copy(triggerIds=listOf("spoof")),payload.copy(triggerTags=listOf("spoof")),payload.copy(userId=0),
            payload.copy(truncated=true),payload.copy(values=mapOf("uid" to JsonPrimitive("aa"))),
            payload.copy(values=payload.values+("extra" to JsonPrimitive(1))))
        invalid.forEach{assertThrows(IllegalArgumentException::class.java){validate(event(Wire.json.encodeToString(it)))}}
        assertThrows(IllegalArgumentException::class.java){validate(event("[".repeat(100)+"0"+"]".repeat(100)))}
        assertThrows(IllegalArgumentException::class.java){validate(event(" ".repeat(2049)))}
    }
    @Test fun shortcutTransactionsAppendAfterNetworkPeers() {
        listOf("queryShortcuts","startCapabilityCapture","cancelCapabilityCapture").forEachIndexed { index,name ->
            val field=IHukoriRuntime.Stub::class.java.getDeclaredField("TRANSACTION_$name").apply { isAccessible=true }
            assertEquals(57+index,field.getInt(null))
        }
        assertEquals(60,NfcNativeEvents.MIN_RUNTIME_VERSION)
        assertEquals(60,ShortcutCapabilities.MIN_RUNTIME_VERSION)
        assertTrue(Protocol.RUNTIME_VERSION>=60)
    }

}
