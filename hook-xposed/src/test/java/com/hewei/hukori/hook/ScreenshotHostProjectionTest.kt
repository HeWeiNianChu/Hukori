package com.hewei.hukori.hook

import android.os.Binder
import com.google.protobuf.ByteString
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28,35],manifest=Config.NONE)
class ScreenshotHostProjectionTest {
    private val main=ScreenshotNativeEvents.SYSTEM_UI
    private val child=ScreenshotNativeEvents.SYSTEM_UI_SCREENSHOT
    private fun identity(process:String)=HookPeerIdentity(Binder.getCallingUid(),Binder.getCallingPid(),0,process,setOf(main))
    private fun owner(process:String,provider:String=ScreenshotTriggers.ID,revision:Long=7)=HookPlanOwner("$provider:$process",revision,
        HookSpec(packageName=main,processName=process,className="owned.Source",methodName="event"),provider,screenshotSaved=true)
    private val query get()=P.Request.newBuilder().setVersion(1).setOperation("hook-plan:${Protocol.RUNTIME_VERSION}").build().toByteArray()

    @Test fun onlyDeclaredChildGetsScreenshotOwnerAndCanAcknowledgeReadiness() {
        var caller=identity(main)
        HookPeerHub({caller},{_,_->}).use { hub ->
            val shot=owner(child)
            hub.publish(7,0,listOf(shot))
            val mainChannel=hub.connect(Binder())
            assertEquals(0,P.HookPlan.parseFrom(mainChannel.getPlan(query)).ownersCount)
            mainChannel.reportErrors(arrayOf(shot.id),arrayOf(""))
            val key="$child:${ScreenshotTriggers.ID}"
            assertTrue(key in hub.diagnostics())
            caller=identity(child)
            val channel=hub.connect(Binder())
            assertEquals(listOf(shot.id),P.HookPlan.parseFrom(channel.getPlan(query)).ownersList.map{it.id})
            channel.reportErrors(arrayOf(shot.id),arrayOf(""))
            assertFalse(key in hub.diagnostics())
            channel.reportErrors(arrayOf(shot.id),arrayOf("save preparation failed"))
            assertEquals("save preparation failed",hub.diagnostics()[key])
            channel.reportErrors(arrayOf(shot.id),arrayOf(""))
            hub.publish(8,0,listOf(owner(child,revision=8)))
            assertTrue(key in hub.diagnostics())
            channel.close()
            assertTrue(key in hub.diagnostics())
        }
    }
    @Test fun activeUserProjectionIsLimitedToScreenshotOwnersAndRejectsStalePayloads() {
        val peer=identity(child)
        val received=mutableListOf<P.Events>()
        HookPeerHub({peer},{_,bytes->received+=P.Events.parseFrom(bytes)}).use { hub ->
            val shot=owner(child)
            val ordinary=owner(child,"")
            val auth=owner(main,Providers.AUTHENTICATION)
            hub.publish(7,10,listOf(shot,ordinary,auth))
            assertEquals(listOf(shot.id),P.HookPlan.parseFrom(hub.page(peer,query)).ownersList.map{it.id})
            assertEquals(0,P.HookPlan.parseFrom(hub.page(identity("$main:foreign"),query)).ownersCount)
            val channel=hub.connect(Binder());channel.getPlan(query)
            fun event(user:Int=10,revision:Long=7)=P.Events.newBuilder().addEvents(P.Event.newBuilder()
                .setRuleId(shot.id).setRevision(revision).setNativePlanRevision(7).setUserId(user).setPackageName(main).setProcessName(child)
                .setMethod(shot.spec.methodName).setPhase(shot.spec.phase.ordinal)
                .setTriggerEvent(ByteString.copyFromUtf8(Wire.json.encodeToString(TriggerEvent(provider=ScreenshotTriggers.ID,userId=user,
                    values=mapOf("stage" to JsonPrimitive("SAVED"),"screenshotType" to JsonPrimitive("FULL"),"screenshotUri" to JsonPrimitive("content://owned/1")))))))
                .build().toByteArray()
            channel.submit(event());assertEquals(1,received.size)
            channel.submit(event(user=0));channel.submit(event(revision=6));assertEquals(1,received.size)
            assertEquals(2L,hub.rejected.get())
            hub.publish(8,10,emptyList());channel.submit(event());assertEquals(1,received.size)
        }
    }
}
