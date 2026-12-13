package com.hewei.hukori.ipc

import com.google.protobuf.ByteString
import com.hewei.hukori.model.*
import com.hewei.hukori.store.RuleCodec
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class FileMediaPeerPolicyTest {
    private val peer=HookPeerIdentity(10123,42,0,"com.android.providers.media.module",setOf("com.android.providers.media.module"))
    private fun owner(provider:String=FileMediaTriggers.MEDIA_DELETED,host:String=peer.process)=P.Owner.newBuilder().setId("file-media:$provider")
        .setRevision(9).setProvider(provider).setSpec(RuleCodec.hook(HookSpec(packageName=host.substringBefore(':'),processName=host,className="owned.Source",methodName="event"))).build()
    private fun payload()=TriggerEvent(provider=FileMediaTriggers.MEDIA_DELETED,userId=0,values=mapOf(
        "uri" to JsonPrimitive("content://media/external_primary/images/media/42"),"volume" to JsonPrimitive("external_primary"),
        "mediaId" to JsonPrimitive(42),"mediaType" to JsonPrimitive("IMAGE"),"deletion" to JsonPrimitive("PERMANENT"),"path" to JsonNull))
    private fun event(owner:P.Owner,payload:TriggerEvent)=P.Event.newBuilder().setRuleId(owner.id).setRevision(owner.revision).setUserId(payload.userId)
        .setPackageName(owner.spec.packageName).setProcessName(owner.spec.processName).setMethod(owner.spec.methodName).setPhase(owner.spec.phase)
        .setTriggerEvent(ByteString.copyFromUtf8(Wire.json.encodeToString(payload))).build()
    private fun check(owner:P.Owner,body:P.Event,identity:HookPeerIdentity=peer,user:Int=0,version:Int=FileMediaTriggers.MIN_RUNTIME_VERSION)=
        HookPeerEventPolicy.validate(identity,user,mapOf(owner.id to owner),version,P.Events.newBuilder().addEvents(body).build().toByteArray())
    @Test fun providerProcessRevisionProtocolAndUserAreAllRequired() {
        val o=owner();val e=event(o,payload());check(o,e)
        for(bad in listOf(e.toBuilder().setRevision(8).build(),event(o,payload().copy(userId=10)),
            event(o,payload().copy(provider=FileMediaTriggers.MEDIA_ADDED)),e.toBuilder().clearTriggerEvent().build()))
            assertThrows(IllegalArgumentException::class.java){check(o,bad)}
        assertThrows(IllegalArgumentException::class.java){check(o,e,version=FileMediaTriggers.MIN_RUNTIME_VERSION-1)}
        assertThrows(IllegalArgumentException::class.java){check(o,e,identity=peer.copy(process=peer.process+":other"))}
        assertThrows(IllegalArgumentException::class.java){check(o,e,identity=peer.copy(packages=setOf("unrelated.app")))}
        assertThrows(IllegalArgumentException::class.java){check(o,event(o,payload().copy(userId=10)),user=10)}
    }
    @Test fun currentTransportRequiresCaptureRevisionWithoutWeakeningOwnerOrPayloadChecks() {
        val o=owner();val old=event(o,payload())
        val current=old.toBuilder().setNativePlanRevision(4).build()
        check(o,current,version=ControlCapabilities.MIN_RUNTIME_VERSION)
        assertThrows(IllegalArgumentException::class.java){check(o,old,version=ControlCapabilities.MIN_RUNTIME_VERSION)}
        assertThrows(IllegalArgumentException::class.java){check(o,current.toBuilder().setRevision(8).build(),version=ControlCapabilities.MIN_RUNTIME_VERSION)}
        // Historical peers still use their original ordinary-event transport.
        check(o,old,version=FileMediaTriggers.MIN_RUNTIME_VERSION)
    }
    @Test fun onlySelectedSystemRecorderCanProjectToCurrentUser() {
        val o=owner(FileMediaTriggers.SCREEN_RECORD,"com.android.systemui:screenrecord")
        val body=TriggerEvent(provider=FileMediaTriggers.SCREEN_RECORD,userId=10,values=mapOf("uri" to JsonPrimitive("content://media/external_primary/video/media/8")))
        val systemUi=peer.copy(process=o.spec.processName,packages=setOf("com.android.systemui"))
        check(o,event(o,body),systemUi,user=10)
        val vendor=owner(FileMediaTriggers.SCREEN_RECORD,"com.oplus.screenrecorder")
        assertThrows(IllegalArgumentException::class.java){check(vendor,event(vendor,body),peer.copy(process=vendor.spec.processName,packages=setOf(vendor.spec.packageName)),user=10)}
    }
    @Test fun authenticatedPeerCannotSmuggleNonScalarOrOversizedMediaFields() {
        val o=owner()
        for(value in listOf(JsonArray(listOf(JsonPrimitive(1))),JsonPrimitive("x".repeat(4097))))
            assertThrows(IllegalArgumentException::class.java){check(o,event(o,payload().copy(values=payload().values+("path" to value))))}
    }
}
