package com.hewei.hukori.validation

import android.app.Instrumentation
import android.os.*
import android.view.InputDevice
import android.view.MotionEvent
import com.hewei.hukori.dialog.HukoriPickerSession
import com.hewei.hukori.dialog.SystemDialogHost
import com.hewei.hukori.ipc.HukoriWindowFactory
import com.hewei.hukori.model.*
import com.hewei.hukori.screenshot.ScreenshotPresentationHost
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Owned application/overlay windows and synthetic node snapshots. No capture or input backend. */
internal object RuntimeWindowDeviceChecks {
    fun run(runner: Instrumentation, host: SystemDialogHost, ui: Handler, surfaceIo: Executor,
        factory: HukoriWindowFactory, leases: AtomicInteger, click: (String) -> Unit,
        awaitLabel: (String) -> Unit, report: JSONObject, lockedFixture: Boolean = false) {
        val context=runner.targetContext
        check(context.packageName=="com.hewei.hukori.runtimeui.editorcheck")
        check(android.provider.Settings.canDrawOverlays(context)) { "Owned picker fixture requires its own overlay permission" }
        org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions(
            "Landroid/view/View;","Landroid/view/ViewRootImpl;","Landroid/view/SurfaceControl\$Transaction;")
        val bounds=android.graphics.Point().also { context.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(0).getRealSize(it) }
        val x=bounds.x/4;val y=bounds.y/4;val right=bounds.x/2;val bottom=bounds.y/3
        fun gesture(drag: Boolean, upMayRetire: Boolean = false) {
            val down=SystemClock.uptimeMillis()
            val events=if(drag) listOf(Triple(MotionEvent.ACTION_DOWN,x,y),Triple(MotionEvent.ACTION_MOVE,right,bottom),Triple(MotionEvent.ACTION_UP,right,bottom))
                else listOf(Triple(MotionEvent.ACTION_DOWN,x,y),Triple(MotionEvent.ACTION_UP,x,y))
            events.forEach { (action,a,b) ->
                val event=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,a.toFloat(),b.toFloat(),0).apply { source=InputDevice.SOURCE_TOUCHSCREEN }
                try {
                    val acknowledged=runner.uiAutomation.injectInputEvent(event,true)
                    // Selection can remove its own input channel before ACTION_UP is acknowledged.
                    // The exact rectangle and actual retirement below remain mandatory.
                    check(acknowledged || (upMayRetire && action==MotionEvent.ACTION_UP))
                } finally { event.recycle() }
            }
            runner.uiAutomation.waitForIdle(100,3000)
        }
        fun drain() { val done=CompletableFuture<Unit>();check(ui.post { done.complete(Unit) });done.get(3,TimeUnit.SECONDS) }
        val snapshot=ScreenSnapshot(capturedAt=1,capturedNanos=1,durationNanos=1,userId=-1,displayId=0,generation=1,
            windows=listOf(ScreenWindow(1,0,1,context.packageName,bounds=ScreenRect(0,0,bounds.x,bounds.y))),
            nodes=listOf(ScreenNode("owned",1,1,packageName=context.packageName,viewId="${context.packageName}:id/picker_target",
                className="android.widget.TextView",text="Owned picker target",boundsInScreen=ScreenRect(0,0,bounds.x,bounds.y))))
        val captures=LinkedBlockingQueue<Pair<String,(Result<ScreenSnapshot>)->Unit>>()
        val replies=LinkedBlockingQueue<Pair<String,InputPickReply>>()
        val exits=LinkedBlockingQueue<String>()
        val session=object:HukoriPickerSession {
            override fun capture(id:String,complete:(Result<ScreenSnapshot>)->Unit) { captures.offer(id to complete) }
            override fun complete(id:String,reply:InputPickReply) { replies.offer(id to reply) }
            override fun retired(id:String) { exits.offer(id) }
        }
        fun awaitPicker(label:String) {
            if(lockedFixture && context.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) {
                val adjusted=CompletableFuture<Unit>()
                check(ui.post {
                    try {
                        val picker=host.javaClass.getDeclaredField("picker").apply { isAccessible=true }.get(host)
                        val requests=picker.javaClass.getDeclaredField("requests").apply { isAccessible=true }.get(picker) as Map<*,*>
                        requests.values.forEach { value ->
                            val owner=requireNotNull(value)
                            val dialog=owner.javaClass.getDeclaredField("dialog").apply { isAccessible=true }.get(owner) as? android.app.Dialog
                            // Only this fixture's ordinary overlay is adjusted. The device remains
                            // locked; production flags and system-process behavior are not changed.
                            dialog?.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
                        }
                        adjusted.complete(Unit)
                    } catch(t:Throwable) { adjusted.completeExceptionally(t) }
                })
                adjusted.get(3,TimeUnit.SECONDS)
                report.put("ownedOverlayShowWhenLockedOverride",true)
            }
            try { awaitLabel(label) } catch(t:Throwable) {
                report.put("pickerFailureReplies",replies.toString()).put("pickerFailureLeases",leases.get())
                val details=CompletableFuture<String>()
                ui.post {
                    details.complete(runCatching {
                        val picker=host.javaClass.getDeclaredField("picker").apply { isAccessible=true }.get(host)
                        val owned=picker.javaClass.getDeclaredField("requests").apply { isAccessible=true }.get(picker) as Map<*,*>
                        owned.values.joinToString { value ->
                            val owner=requireNotNull(value)
                            val view=owner.javaClass.getDeclaredField("view").apply { isAccessible=true }.get(owner) as? android.view.View
                            val dialog=owner.javaClass.getDeclaredField("dialog").apply { isAccessible=true }.get(owner) as? android.app.Dialog
                            val decor=dialog?.window?.decorView
                            val drawing=runCatching {
                                requireNotNull(decor);check(decor.width.toLong()*decor.height in 1..2_000_000)
                                val bitmap=android.graphics.Bitmap.createBitmap(decor.width,decor.height,android.graphics.Bitmap.Config.ARGB_8888)
                                try {
                                    decor.draw(android.graphics.Canvas(bitmap))
                                    java.io.File(context.getExternalFilesDir(null),"dialog-check/picker-owned-drawing.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
                                } finally { bitmap.recycle() }
                            }.exceptionOrNull()
                            "showing=${dialog?.isShowing}, attached=${view?.isAttachedToWindow}, shown=${view?.isShown}, alpha=${view?.alpha}, size=${view?.width}x${view?.height}, drawingError=$drawing, layout=${dialog?.window?.attributes}"
                        }
                    }.getOrElse { it.stackTraceToString() })
                }
                report.put("pickerFailureWindows",details.get(3,TimeUnit.SECONDS))
                throw t
            }
        }
        for(mode in InputPickMode.entries) {
            val id=UUID.randomUUID().toString()
            var pendingSnapshot: ((Result<ScreenSnapshot>)->Unit)?=null
            try {
                host.pick(id,InputPickRequest(mode),session)
                awaitPicker("切换到目标界面后，开始拾取");click("开始拾取")
                val capture=requireNotNull(captures.poll(5,TimeUnit.SECONDS))
                pendingSnapshot=capture.second
                check(capture.first==id && leases.get()==0) { "Snapshot started before the old window retired" }
                pendingSnapshot=null
                capture.second(Result.success(snapshot))
                awaitPicker(when(mode) { InputPickMode.POINT->"轻触目标位置";InputPickMode.NODE->"轻触控件，可切换同位置的候选节点";InputPickMode.REGION->"拖动选择目标区域";InputPickMode.SWIPE->"拖动选择滑动起点和终点" })
                gesture(mode in setOf(InputPickMode.REGION,InputPickMode.SWIPE));click("确定")
                val reply=requireNotNull(replies.poll(5,TimeUnit.SECONDS))
                check(reply.first==id && !reply.second.cancelled && reply.second.error.isEmpty()) { reply.toString() }
                fun value(key:String)=reply.second.values[key]?.jsonPrimitive?.content
                when(mode) {
                    InputPickMode.NODE->check(value("viewId")=="${context.packageName}:id/picker_target" && value("targetRef")=="")
                    InputPickMode.POINT->check(value("x")?.toDouble()==x.toDouble() && value("y")?.toDouble()==y.toDouble())
                    InputPickMode.REGION->check(value("region")=="$x,$y,$right,$bottom")
                    InputPickMode.SWIPE->check(value("startX")?.toDouble()==x.toDouble() && value("endY")?.toDouble()==bottom.toDouble())
                }
                check(exits.poll(5,TimeUnit.SECONDS)==id && leases.get()==0)
                report.put("local_picker_${mode.name.lowercase()}",true)
            } finally {
                host.dismissPick(id)
                pendingSnapshot?.invoke(Result.failure(CancellationException("Owned picker fixture ended")))
                drain()
            }
        }
        val delayed=UUID.randomUUID().toString()
        host.pick(delayed,InputPickRequest(InputPickMode.NODE),session)
        awaitPicker("切换到目标界面后，开始拾取");click("开始拾取")
        val capture=requireNotNull(captures.poll(5,TimeUnit.SECONDS))
        var snapshotDelivered=false
        try {
            host.dismissPick(delayed)
            check(replies.poll(5,TimeUnit.SECONDS)?.second?.cancelled==true)
            drain();check(!host.isIdle() && exits.isEmpty() && leases.get()==0)
            snapshotDelivered=true
            capture.second(Result.success(snapshot))
            check(exits.poll(5,TimeUnit.SECONDS)==delayed);drain()
            check(host.isIdle() && replies.isEmpty() && leases.get()==0)
        } finally {
            host.dismissPick(delayed)
            if(!snapshotDelivered)capture.second(Result.failure(CancellationException("Owned late snapshot fixture ended")))
            drain()
        }
        report.put("picker_cancel_waits_for_late_snapshot_without_reopening",true)

        val presentation=ScreenshotPresentationHost(context,ui,surfaceIo,factory,{-1})
        val selected=LinkedBlockingQueue<ScreenshotReply>()
        val retired=LinkedBlockingQueue<String>()
        val closed=CountDownLatch(1);presentation.whenClosed { closed.countDown() }
        try {
            for(cancel in listOf(false,true)) {
                val id=UUID.randomUUID().toString()
                val spec=ScreenshotSpec(mode=ScreenshotMode.SELECT,windowType=2,confirmSelection=false,feedback=ScreenshotFeedback(silent=true))
                runner.uiAutomation.executeAndWaitForEvent({
                    presentation.select(ScreenshotRequest(id,-1,1,spec,true),{selected.offer(it)},{retired.offer(id)})
                },{it.eventType==android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && it.contentDescription?.toString()=="选择截图区域"},5000).recycle()
                if(cancel) {
                    val entered=CountDownLatch(2);val release=CountDownLatch(1)
                    try {
                        repeat(2) { surfaceIo.execute { entered.countDown();release.await(10,TimeUnit.SECONDS) } }
                        check(entered.await(3,TimeUnit.SECONDS));presentation.cancel(id)
                        check(selected.poll(3,TimeUnit.SECONDS)?.status=="cancelled")
                        drain();check(!presentation.isIdle() && retired.isEmpty() && leases.get()==1)
                    } finally { release.countDown() }
                } else {
                    gesture(true,upMayRetire=true)
                    val result=requireNotNull(selected.poll(5,TimeUnit.SECONDS))
                    check(result.status=="selected" && result.rectangle==ScreenshotRect(x,y,right,bottom)) { result.toString() }
                }
                check(retired.poll(5,TimeUnit.SECONDS)==id);drain();check(leases.get()==0)
            }
            report.put("local_screenshot_selection_and_surface_retirement",true)
        } finally { presentation.close();check(closed.await(5,TimeUnit.SECONDS)) }
    }
}
