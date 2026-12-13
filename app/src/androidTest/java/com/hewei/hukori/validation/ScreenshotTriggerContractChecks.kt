package com.hewei.hukori.validation

import android.content.Context
import android.os.Binder
import android.os.Process
import com.google.protobuf.ByteString
import com.hewei.hukori.discovery.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.SystemUiNativeEvents
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Real native DEX query and Binder stub contracts in an isolated app, without loading SystemUI. */
object ScreenshotTriggerContractChecks {
    fun run(context:Context,dir:File,passed:JSONArray) {
        val identity=HookPeerIdentity(Process.myUid(),Process.myPid(),0,"com.android.systemui",setOf("com.android.systemui"))
        val received=ArrayList<P.Events>()
        val key="com.android.systemui:${ScreenshotTriggers.ID}"
        HookPeerHub({identity},{_,bytes->received+=P.Events.parseFrom(bytes)}).use { hub ->
            fun owner(id:String,provider:String,revision:Long)=HookPlanOwner(id,revision,HookSpec(packageName=identity.process,processName=identity.process,className="owned.Test",methodName="event",returnType="void"),provider)
            val shot=owner("builtin:screenshot:1",ScreenshotTriggers.ID,1)
            val auth=owner("builtin:lockscreen-authentication",Providers.AUTHENTICATION,1)
            val method=owner("owned-method","",1)
            hub.publish(1,0,listOf(shot,auth,method))
            val peer=hub.connect(Binder())
            val request=P.Request.newBuilder().setVersion(1)
            check(P.HookPlan.parseFrom(peer.getPlan(request.build().toByteArray())).ownersCount==3)
            peer.reportErrors(arrayOf(shot.id),arrayOf(""));check(key in hub.diagnostics())
            peer.getPlan(request.setOperation("hook-plan:${ScreenshotTriggers.MIN_RUNTIME_VERSION}").build().toByteArray())
            peer.reportErrors(arrayOf(shot.id),arrayOf(""));check(key !in hub.diagnostics())
            fun send(owner:HookPlanOwner,body:TriggerEvent?=null,revision:Long=owner.revision) {
                val event=P.Event.newBuilder().setRuleId(owner.id).setRevision(revision).setUserId(0).setPackageName(identity.process).setProcessName(identity.process).setMethod(owner.spec.methodName).setPhase(owner.spec.phase.ordinal)
                body?.let{check(SystemUiNativeEvents.validPayload(it));event.triggerEvent=ByteString.copyFromUtf8(Wire.json.encodeToString(TriggerEvent.serializer(),it))}
                peer.submit(P.Events.newBuilder().addEvents(event).build().toByteArray())
            }
            send(shot,TriggerEvent(provider=ScreenshotTriggers.ID,userId=0,values=mapOf("stage" to JsonPrimitive("SAVED"),"screenshotType" to JsonPrimitive("LONG"),"screenshotUri" to JsonPrimitive("content://owned/1"))))
            send(auth,TriggerEvent(provider=Providers.AUTHENTICATION,userId=0,values=mapOf("method" to JsonPrimitive("PIN"), "result" to JsonPrimitive("FAILURE"))))
            send(method);check(received.size==3)
            send(shot,revision=0);check(received.size==3 && hub.rejected.get()==1L)
            peer.reportErrors(arrayOf(shot.id,auth.id),arrayOf("owned screenshot failure","owned auth failure"))
            check(hub.diagnostics().size==2)
            val newer=owner("builtin:screenshot:2",ScreenshotTriggers.ID,2)
            hub.publish(2,0,listOf(newer,auth.copy(revision=2),method.copy(revision=2)))
            peer.reportErrors(arrayOf(shot.id),arrayOf(""));check(key in hub.diagnostics())
            peer.reportErrors(arrayOf(newer.id),arrayOf(""));check(key !in hub.diagnostics())
            peer.close();check(hub.activeSessions==0 && key in hub.diagnostics())
        }
        passed.put("native_peer_protocol_revision_readiness_authentication_method_and_retirement")
        val apk=File(context.getExternalFilesDir(null),"SystemUI.apk")
        check(apk.isFile){"Pinned SystemUI sample missing"}
        val digest=MessageDigest.getInstance("SHA-256")
        apk.inputStream().use{input->val bytes=ByteArray(65536);while(true){val n=input.read(bytes);if(n<0)break;digest.update(bytes,0,n)}}
        check(digest.digest().joinToString(""){"%02x".format(it)}=="133f5322896d3092022ad3605fb8f86cb980ca3583cf5d77a4cd93de7fbb5e7f")
        val prefix="com.android.systemui.screenshot."
        val queries=listOf(
            SystemMethodQuery("screenshot.message.optimized",prefix+"TakeScreenshotService","handleMessage","boolean",listOf(listOf("android.os.Message")),listOf("Skipping screenshot because storage is locked!"),nestedClass=true),
            SystemMethodQuery("screenshot.long.request.optimized",prefix+"scroll.ScrollCaptureController","attachCompleter","java.lang.Object",listOf(listOf("androidx.concurrent.futures.CallbackToFutureAdapter\$Completer")),listOf("<batch scroll capture>"),nestedClass=true),
            SystemMethodQuery("screenshot.export.constructor",prefix+"ImageExporter\$Task","<init>","void",listOf(listOf("android.content.ContentResolver","java.util.UUID","android.graphics.Bitmap","java.time.ZonedDateTime","android.graphics.Bitmap\$CompressFormat","int","android.os.UserHandle","java.lang.String"))),
            SystemMethodQuery("screenshot.export.complete",prefix+"ImageExporter\$Task","execute",prefix+"ImageExporter\$Result",listOf(emptyList()),listOf("ImageExporter_execute")),
        )
        val cache=File(context.cacheDir,"screenshot-dex-${dir.name}")
        val resolver=SystemDexResolver(cache)
        val measurements=JSONArray()
        try {
            queries.forEach { query ->
                val start=System.nanoTime();val found=resolver.locate(query,listOf(apk),"owned-gm1910-pinned-sample")
                val cold=System.nanoTime()-start
                val hotStart=System.nanoTime();val cached=resolver.locate(query,listOf(apk),"owned-gm1910-pinned-sample")
                val hot=System.nanoTime()-hotStart
                check(found==cached)
                measurements.put(JSONObject().put("query",query.id).put("descriptor",found.descriptor.toString()).put("cold_ms",TimeUnit.NANOSECONDS.toMillis(cold)).put("cached_ms",TimeUnit.NANOSECONDS.toMillis(hot)))
            }
            File(dir,"dexkit.json").writeText(JSONObject().put("scope","isolated native query; no SystemUI class loading or hooks").put("measurements",measurements).toString(2))
            passed.put("four_native_dexkit_queries_unique_and_cache_consistent")
        } finally {cache.deleteRecursively()}
    }
}
