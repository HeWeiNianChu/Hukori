package com.hewei.hukori.ipc

import com.google.protobuf.ByteString
import com.hewei.hukori.model.*
import com.hewei.hukori.store.RuleCodec
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ScreenshotPeerPolicyTest {
    private val peer=HookPeerIdentity(10123,42,0,ScreenshotNativeEvents.OPLUS,setOf(ScreenshotNativeEvents.OPLUS))
    private fun owner(host:String=peer.process)=P.Owner.newBuilder().setId("owner:$host").setRevision(7).setProvider(ScreenshotTriggers.ID)
        .setScreenshotSaved(true).setSpec(RuleCodec.hook(HookSpec(packageName=host.substringBefore(':'),processName=host,className="owned.Source",methodName="screenshot"))).build()
    private fun payload(stage:String="SAVED",provider:String=ScreenshotTriggers.ID,user:Int=0)=TriggerEvent(provider=provider,userId=user,values=mapOf(
        "stage" to JsonPrimitive(stage),"screenshotType" to JsonPrimitive("FULL"),"screenshotUri" to if(stage=="SAVED")JsonPrimitive("content://media/external/images/media/42") else JsonNull))
    private fun event(owner:P.Owner=owner(),payload:TriggerEvent=payload())=P.Event.newBuilder().setRuleId(owner.id).setRevision(owner.revision)
        .setUserId(0).setPackageName(owner.spec.packageName).setProcessName(owner.spec.processName).setMethod(owner.spec.methodName).setPhase(owner.spec.phase)
        .setTriggerEvent(ByteString.copyFromUtf8(Wire.json.encodeToString(payload))).build()
    private fun validate(event:P.Event,owner:P.Owner=owner(),identity:HookPeerIdentity=peer,version:Int=ScreenshotTriggers.MIN_RUNTIME_VERSION)=
        HookPeerEventPolicy.validate(identity,0,mapOf(owner.id to owner),version,P.Events.newBuilder().addEvents(event).build().toByteArray())
    @Test fun screenshotOnlyOwnerCannotSubmitAuthenticationRequestsOrOtherUserData() {
        validate(event())
        for(body in listOf(payload("REQUESTED"),payload(provider=Providers.AUTHENTICATION),payload(user=10),payload().copy(triggerIds=listOf("forged"))))
            assertThrows(IllegalArgumentException::class.java) { validate(event(payload=body)) }
        assertThrows(IllegalArgumentException::class.java) { validate(event(),version=ScreenshotTriggers.MIN_RUNTIME_VERSION-1) }
    }
    @Test fun sourceProcessOwnerAndRevisionRemainIndependent() {
        val activity=owner(peer.process+":activity")
        validate(event(activity),activity,peer.copy(process=activity.spec.processName))
        assertThrows(IllegalArgumentException::class.java) { validate(event(activity),activity) }
        assertThrows(IllegalArgumentException::class.java) { validate(event().toBuilder().setRevision(6).build()) }
        assertThrows(IllegalArgumentException::class.java) { validate(event(),identity=peer.copy(packages=setOf("other"))) }
        assertFalse(HookPeerEventPolicy.owns(peer,10,owner(),true))
    }
    @Test fun ordinaryMethodOwnerKeepsItsSeparatePermission() {
        val method=owner().toBuilder().setProvider("").build()
        val invocation=event(method).toBuilder().clearTriggerEvent().build()
        validate(invocation,method)
        assertThrows(IllegalArgumentException::class.java) { validate(event().toBuilder().clearTriggerEvent().build()) }
    }
    @Test fun systemUiScreenshotChildUsesOnlyItsExactNativeOwnerAcrossUsers() {
        for (host in listOf(ScreenshotNativeEvents.SYSTEM_UI, ScreenshotNativeEvents.SYSTEM_UI_SCREENSHOT, "com.android.systemui:capture_worker")) {
            val child=peer.copy(process=host, packages=setOf(ScreenshotNativeEvents.SYSTEM_UI))
            val shot=owner(host)
            val saved=event(shot,payload(user=10)).toBuilder().setUserId(10).build()
            fun checkEvent(identity:HookPeerIdentity=child, value:P.Event=saved) = HookPeerEventPolicy.validate(identity,10,
                mapOf(shot.id to shot),ScreenshotTriggers.MIN_RUNTIME_VERSION,P.Events.newBuilder().addEvents(value).build().toByteArray())
            checkEvent()
            assertThrows(IllegalArgumentException::class.java) { checkEvent(child.copy(packages=setOf("foreign"))) }
            assertThrows(IllegalArgumentException::class.java) { checkEvent(child.copy(process="com.android.systemui:foreign")) }
            assertThrows(IllegalArgumentException::class.java) { checkEvent(value=saved.toBuilder().setUserId(0).build()) }
            assertThrows(IllegalArgumentException::class.java) { checkEvent(value=saved.toBuilder().setRevision(6).build()) }
            if(host!=ScreenshotNativeEvents.SYSTEM_UI) {
                assertFalse(HookPeerEventPolicy.owns(child,10,shot,false))
                assertFalse(HookPeerEventPolicy.owns(child,10,shot.toBuilder().setProvider(Providers.AUTHENTICATION).build(),true))
                assertFalse(HookPeerEventPolicy.owns(child,10,shot.toBuilder().clearProvider().build(),false))
                assertFalse(HookPeerEventPolicy.owns(child,10,owner(ScreenshotNativeEvents.SYSTEM_UI),true))
            }
        }
    }

    @Test fun modernNativeEventsRetainCaptureRevisionSeparatelyFromTheAuthenticatedSourceOwner() {
        val original=event().toBuilder().setNativePlanRevision(4).build()
        val decoded=P.Event.parseFrom(original.toByteArray())
        validate(decoded,version=ControlCapabilities.MIN_RUNTIME_VERSION)
        assertEquals(7L,decoded.revision);assertEquals(4L,decoded.nativePlanRevision)
        assertThrows(IllegalArgumentException::class.java) {
            validate(decoded.toBuilder().clearNativePlanRevision().build(),version=ControlCapabilities.MIN_RUNTIME_VERSION)
        }
        // Ordinary legacy peers remain supported; waiting requires the newer source contract.
        validate(event(),version=ScreenshotTriggers.MIN_RUNTIME_VERSION)
        assertThrows(IllegalArgumentException::class.java) {
            validate(decoded.toBuilder().setRevision(6).build(),version=ControlCapabilities.MIN_RUNTIME_VERSION)
        }
    }

}
