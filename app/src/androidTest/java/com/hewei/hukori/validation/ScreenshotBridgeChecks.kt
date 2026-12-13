package com.hewei.hukori.validation

import android.os.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import java.util.concurrent.*

/** Calls the production broker with exclusively owned local Binder endpoints and no platform access. */
internal object ScreenshotBridgeChecks {
    private data class Pending(val id:String,val callback:IHukoriScreenshotResult)
    fun run(context:android.content.Context) {
        thumbnailTransport(context)
        val type=Class.forName("com.hewei.hukori.hook.SystemScreenshotBridge")
        val currentUser:()->Int={-1}
        val uiType=Class.forName("com.hewei.hukori.hook.HukoriRuntimeUi")
        val ui=uiType.getDeclaredConstructor().apply { isAccessible=true }.newInstance()
        val factory=HukoriWindowFactory { _,_,_ -> error("Window creation forbidden in broker fixture") }
        val token:(Int)->IBinder={Binder()}
        val bridge=type.declaredConstructors.first { it.parameterCount==5 }.apply { isAccessible=true }.newInstance(currentUser,token,context,factory,ui)
        val accepted=LinkedBlockingQueue<Pending>();val cancelled=LinkedBlockingQueue<String>()
        val returnGate=java.util.concurrent.atomic.AtomicReference<CountDownLatch?>()
        val earlyCallback=CountDownLatch(1)
        val host=object:IHukoriScreenshotHost.Stub() {
            override fun getState()=Wire.json.encodeToString(ScreenshotHostState(connected=true,levels=listOf(DialogWindowLevel(2038,"owned",1,true))))
            override fun capture(requestId:String,payload:String,token:IBinder?,callback:IHukoriScreenshotResult) {
                check(token==null)
                // Snapshot this submission's gate before publishing acceptance. Otherwise the
                // test can set the next request's gate while this call is still returning.
                val submissionGate=returnGate.get()
                accepted.offer(Pending(requestId,callback))
                submissionGate?.let { gate ->
                    callback.complete(requestId,Wire.json.encodeToString(ScreenshotReply("selected",rectangle=ScreenshotRect(1,2,11,12))))
                    callback.retired(requestId);earlyCallback.countDown()
                    check(gate.await(5,TimeUnit.SECONDS))
                }
            }
            override fun captureHeadless(requestId:String,payload:String,token:IBinder?,callback:IHukoriScreenshotCaptureResult) { error("App selection endpoint cannot capture") }
            override fun captureConfigured(requestId:String,payload:String,target:Bundle,callback:IHukoriScreenshotCaptureResult) { error("App selection endpoint cannot capture") }
            override fun cancel(requestId:String) { cancelled.offer(requestId) }
            override fun release(requestId:String) {}
            override fun open(requestId:String):ParcelFileDescriptor=error("No image in selection-only fixture")
        }
        fun invoke(name:String,vararg args:Any?)=type.declaredMethods.single { it.name==name && it.parameterCount==args.size }.apply { isAccessible=true }.invoke(bridge,*args)
        try {
            invoke("attach",host,Process.myUid(),true)
            // Coordinate picking is allowed while the surrounding screenshot draft is unfinished.
            val spec=ScreenshotSpec(mode=ScreenshotMode.RECTANGLE,uiHost=ScreenshotUiHost.APPLICATION,windowType=2038,
                right="",bottom="",scaleX="",scaleY="{later}",uidMode=ScreenshotUidMode.UID,uid="",directory="")
            val complete=LinkedBlockingQueue<Result<ScreenshotReply>>()
            val callback:(Result<ScreenshotReply>)->Unit={complete.offer(it)}
            val first=invoke("select",spec,callback) as Pair<*,*>
            val pending=requireNotNull(accepted.poll(3,TimeUnit.SECONDS))
            val second=invoke("select",spec,callback) as Pair<*,*>
            (first.second as AutoCloseable).close()
            check(cancelled.poll(3,TimeUnit.SECONDS)==first.first)
            check(requireNotNull(complete.poll(3,TimeUnit.SECONDS)).isFailure)
            pending.callback.complete(pending.id,Wire.json.encodeToString(ScreenshotReply("cancelled")))
            check(accepted.poll(200,TimeUnit.MILLISECONDS)==null) { "logical cancellation prematurely released the display queue" }
            pending.callback.retired(pending.id)
            val next=requireNotNull(accepted.poll(3,TimeUnit.SECONDS));check(next.id==second.first)
            // Retirement can race ahead of decoding the selected reply.
            next.callback.retired(next.id)
            next.callback.complete(next.id,Wire.json.encodeToString(ScreenshotReply("selected",rectangle=ScreenshotRect(1,2,11,12))))
            check(requireNotNull(complete.poll(3,TimeUnit.SECONDS)).getOrThrow().rectangle==ScreenshotRect(1,2,11,12))
            check(accepted.isEmpty())
            val gate=CountDownLatch(1);returnGate.set(gate)
            try {
                val third=invoke("select",spec,callback) as Pair<*,*>
                val busy=requireNotNull(accepted.poll(3,TimeUnit.SECONDS));check(busy.id==third.first)
                check(earlyCallback.await(3,TimeUnit.SECONDS))
                check(requireNotNull(complete.poll(3,TimeUnit.SECONDS)).getOrThrow().status=="selected")
                val fourth=invoke("select",spec,callback) as Pair<*,*>
                check(accepted.poll(150,TimeUnit.MILLISECONDS)==null) { "Early retired callback released an executing submission" }
                returnGate.set(null);gate.countDown()
                val after=requireNotNull(accepted.poll(3,TimeUnit.SECONDS));check(after.id==fourth.first)
                after.callback.complete(after.id,Wire.json.encodeToString(ScreenshotReply("cancelled")))
                after.callback.retired(after.id)
                check(requireNotNull(complete.poll(3,TimeUnit.SECONDS)).getOrThrow().status=="cancelled")
            } finally { returnGate.set(null);gate.countDown() }
            val headless=LinkedBlockingQueue<Pair<String,IHukoriScreenshotCaptureResult>>()
            val releases=java.util.concurrent.atomic.AtomicInteger()
            val rejectRelease=java.util.concurrent.atomic.AtomicBoolean(true)
            val backend=object:IHukoriScreenshotHost.Stub() {
                override fun getState()=Wire.json.encodeToString(ScreenshotHostState(connected=true,captureAvailable=true,headlessVersion=ScreenshotAction.MIN_BACKEND_VERSION,
                    capabilities=ScreenshotCapabilities(features=setOf(ScreenshotFeature.SECURE_CAPTURE))))
                override fun captureConfigured(id:String,payload:String,target:Bundle,callback:IHukoriScreenshotCaptureResult) =
                    captureHeadless(id,payload,target.getBinder("token"),callback)
                override fun capture(id:String,payload:String,token:IBinder?,callback:IHukoriScreenshotResult) { error("Legacy renderer path used") }
                override fun captureHeadless(id:String,payload:String,token:IBinder?,callback:IHukoriScreenshotCaptureResult) {
                    check(token!=null)
                    val request=Wire.json.decodeFromString<ScreenshotRequest>(payload)
                    check(!request.selectOnly && request.spec.mode!=ScreenshotMode.SELECT)
                    headless.offer(id to callback)
                }
                override fun cancel(id:String) {}
                override fun release(id:String) { releases.incrementAndGet();check(!rejectRelease.get()) { "Owned release submission failure" } }
                override fun open(id:String):ParcelFileDescriptor=ParcelFileDescriptor.createPipe().let { it[1].close();it[0] }
            }
            invoke("attach",backend,Process.myUid(),false)
            val saved=LinkedBlockingQueue<Result<ScreenshotResult>>()
            (bridge as com.hewei.hukori.runtime.ScreenshotPort).capture(
                ScreenshotSpec(storage=ScreenshotStorage.TEMPORARY,feedback=ScreenshotFeedback(preview=false,flash=false,saveNotice=true)),
                com.hewei.hukori.runtime.RunToken()) { saved.offer(it) }
            val capture=requireNotNull(headless.poll(3,TimeUnit.SECONDS))
            // Only the owned, still-empty UI Looper is stopped. No system process or window exists.
            // The already accepted backend success must survive a rejected presentation post.
            (ui as AutoCloseable).close()
            check(uiType.getMethod("awaitClosed",Long::class.javaPrimitiveType).invoke(ui,3000L)==true)
            capture.second.complete(capture.first,Wire.json.encodeToString(ScreenshotReply("success",result=ScreenshotResult(
                "content://hukori.owned.fixture/image",width=10,height=10,displayId=0,capturedAt=1,
                rectangle=ScreenshotRect(0,0,10,10),mimeType="image/png",temporary=true))),null,0,0)
            capture.second.retired(capture.first)
            check(requireNotNull(saved.poll(3,TimeUnit.SECONDS)).getOrThrow().temporary)
            // Both workers reaching a queued barrier proves the result task has also attempted
            // optional feedback. Receiving the logical result alone can precede that branch.
            val workers=type.getDeclaredField("io").apply { isAccessible=true }.get(bridge) as Executor
            val entered=CountDownLatch(2);val release=CountDownLatch(1)
            try {
                repeat(2) { workers.execute { entered.countDown();check(release.await(5,TimeUnit.SECONDS)) } }
                check(entered.await(3,TimeUnit.SECONDS))
                (invoke("open",capture.first) as ParcelFileDescriptor).close()
                check(releases.get()==0) { "Failed feedback revoked a successful artifact" }
            } finally { release.countDown() }
            (bridge as AutoCloseable).close()
            check(invoke("awaitClosed",100L)==false) { "Failed release lost its artifact owner" }
            rejectRelease.set(false)
            (bridge as AutoCloseable).close()
            check(invoke("awaitClosed",3000L)==true)
            check(releases.get()==2)
        } finally {
            runCatching { (bridge as AutoCloseable).close();invoke("awaitClosed",3000L) }
            (ui as AutoCloseable).close()
        }
    }
    private fun thumbnailTransport(context:android.content.Context) {
        val bitmap=android.graphics.Bitmap.createBitmap(intArrayOf(0xff00ff00.toInt(),0xffaa4400.toInt()),2,1,android.graphics.Bitmap.Config.ARGB_8888)
        try {
            val preview=com.hewei.hukori.screenshot.ScreenshotPreviewTransport.pack(bitmap) { context.cacheDir }
            if (Build.VERSION.SDK_INT >= 27) check(runCatching { (preview.memory.owner as SharedMemory).mapReadWrite() }.isFailure) { "Preview must be read-only" }
            com.hewei.hukori.screenshot.ScreenshotPreviewTransport.unpack(preview.memory,2,1).use { decoded ->
                check(decoded.requireBitmap().getPixel(0,0)==bitmap.getPixel(0,0))
                check(decoded.requireBitmap().getPixel(1,0)==bitmap.getPixel(1,0))
            }
            if (Build.VERSION.SDK_INT >= 27) check(runCatching { (preview.memory.owner as SharedMemory).mapReadOnly() }.isFailure) { "Received memory owner leaked" }
            preview.close()
            if (Build.VERSION.SDK_INT < 27) return
            val wrong=SharedMemory.create("hukori-invalid-preview",16)
            check(runCatching { com.hewei.hukori.screenshot.ScreenshotPreviewTransport.unpack(HukoriScreenshotThumbnail.take(wrong),1,1) }.isFailure)
            check(runCatching { wrong.mapReadOnly() }.isFailure) { "Rejected preview memory owner leaked" }
        } finally { bitmap.recycle() }
    }
}
