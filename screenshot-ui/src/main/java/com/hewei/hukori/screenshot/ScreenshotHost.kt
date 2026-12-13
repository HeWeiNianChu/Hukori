package com.hewei.hukori.screenshot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.*
import android.provider.Settings
import android.view.Display
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import java.util.ArrayDeque
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

/** SystemUI is a headless capture backend; the application variant only selects a rectangle. */
class ScreenshotHost(private val context: Context, private val moduleContext: Context,
    private val privileged: Boolean, private val enforceCaller: () -> Unit) : IHukoriScreenshotHost.Stub(), AutoCloseable {
    private val main=Handler(Looper.getMainLooper())
    private val workers=ThreadPoolExecutor(2,2,30,TimeUnit.SECONDS,ArrayBlockingQueue(32), { task ->
        Thread(task,"hukori-screenshot-io").apply { isDaemon=true;uncaughtExceptionHandler=Thread.UncaughtExceptionHandler { _,error -> android.util.Log.e("HukoriScreenshot","Owned worker failure",error) } }
    }).apply { allowCoreThreadTimeOut(true) }
    init {
        if(!privileged && Build.VERSION.SDK_INT>=28) org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions(
            "Landroid/view/View;", "Landroid/view/ViewRootImpl;", "Landroid/view/SurfaceControl\$Transaction;")
    }
    private val preparation=if(privileged) runCatching { CaptureBackend.prepare(context.classLoader,workers) } else Result.failure(IllegalStateException("普通宿主只负责框选"))
    private val mediaIndexer=ScreenshotMediaIndexer(main)
    private val sessions=ConcurrentHashMap<String,Session>()
    private class Artifact(val output: ScreenshotWriter.Output, val death: AutoCloseable) {
        val cleaning=AtomicBoolean()
        private var deathClosed=false
        private var outputClosed=false
        fun close() {
            var failure:Throwable?=null
            if(!deathClosed)try { death.close();deathClosed=true } catch(t:Throwable) { failure=t }
            if(!outputClosed)try { output.release?.close();outputClosed=true } catch(t:Throwable) {
                if(failure==null)failure=t else if(failure!==t)failure.addSuppressed(t)
            }
            failure?.let { throw it }
        }
    }
    private val artifacts=ConcurrentHashMap<String,Artifact>()
    private val failedCleanup=ConcurrentHashMap<String,Artifact>()
    private val artifactReservations=HashSet<String>()
    private data class RejectedTarget(val target: ScreenshotCaptureTarget, val retired: () -> Unit)
    private val rejectedTargets=ConcurrentHashMap.newKeySet<RejectedTarget>()
    private fun retireRejected(target: ScreenshotCaptureTarget, retired: () -> Unit) {
        RejectedTarget(target,retired).also { rejectedTargets.add(it);cleanupRejected(it) }
    }
    private fun cleanupRejected(owned: RejectedTarget) {
        try { owned.target.close();rejectedTargets.remove(owned);runCatching(owned.retired) }
        catch(t:Throwable) { android.util.Log.e("HukoriScreenshot","Rejected target cleanup failed; owner retained",t) }
    }
    private val queues=HashMap<Int,ArrayDeque<Session>>()
    private val sounds=ConcurrentHashMap<String,SoundFeedback>()
    private inner class SoundFeedback(val id: String) : AutoCloseable {
        val sound=android.media.MediaActionSound()
        val timeout=Runnable { runCatching { close() }.onFailure {
            android.util.Log.e("HukoriScreenshot","Sound cleanup failed; owner retained",it)
        } }
        override fun close() {
            main.removeCallbacks(timeout)
            sound.release()
            sounds.remove(id,this)
        }
    }
    private val reservedBytes=java.util.concurrent.atomic.AtomicLong()
    private val memoryBudget=minOf(128L*1024*1024,Runtime.getRuntime().maxMemory()/2)
    private val closed=AtomicBoolean()
    @Volatile private var closeOnMain = CountDownLatch(1)
    private val closeQueued = AtomicBoolean()
    private var generation=Long.MIN_VALUE
    private val displays=context.getSystemService(DisplayManager::class.java)
    @Volatile private var listening=false
    private val displayListener=object: DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) { sessions.values.filter { it.displayId==id }.forEach { it.cancel("显示屏已移除") } }
        override fun onDisplayChanged(id: Int) {
            sessions.values.filter { it.displayId==id && it.window!=null }.forEach { session ->
                // Selection View clears its unconfirmed rectangle when the window is laid out again.
                val current=runCatching { dimensions(id) }.getOrElse {
                    session.cancel("显示屏状态不可用：${it.message}");return@forEach
                }
                if(current!=session.lastSize) { session.lastSize=current;session.window?.displayChanged() }
            }
        }
    }
    override fun getState(): String {
        enforceCaller()
        val permission=privileged || Settings.canDrawOverlays(context)
        return Wire.json.encodeToString(ScreenshotHostState(connected=!closed.get(),captureAvailable=preparation.isSuccess,
            backend=preparation.getOrNull()?.name.orEmpty(),error=if(privileged)preparation.exceptionOrNull()?.message.orEmpty() else if(!permission)"请授予应弦悬浮窗权限" else "",
            headlessVersion=if(privileged)ScreenshotAction.MIN_BACKEND_VERSION else 0,capabilities=preparation.getOrNull()?.capabilities ?: ScreenshotCapabilities(),
            levels=if(privileged)emptyList() else ScreenshotAction.windowTypes.map { (type,name) -> DialogWindowLevel(type,name,-1,permission && type==2038,
                if(!permission)"没有悬浮窗权限" else if(type!=2038)"普通应用身份无此系统窗口权限" else "") }))
    }
    private interface Sink {
        fun asBinder(): IBinder
        fun complete(id: String, reply: ScreenshotReply, preview: ScreenshotPreviewTransport.Preview? = null)
        fun retired(id: String)
    }
    private fun closePreview(preview: ScreenshotPreviewTransport.Preview?) { preview?.close() }
    override fun capture(requestId: String, payload: String, displayToken: IBinder?, callback: IHukoriScreenshotResult) {
        enforceCaller()
        if(privileged) {
            callback.complete(requestId,Wire.json.encodeToString(ScreenshotReply("failed",error="SystemUI 已改为无界面取图后端，请加载新版系统模块")))
            callback.retired(requestId);return
        }
        receive(requestId,payload,ScreenshotCaptureTarget(displayToken),object:Sink {
            override fun asBinder()=callback.asBinder()
            override fun complete(id:String,reply:ScreenshotReply,preview:ScreenshotPreviewTransport.Preview?)=callback.complete(id,Wire.json.encodeToString(reply))
            override fun retired(id:String)=callback.retired(id)
        })
    }
    override fun captureHeadless(requestId:String,payload:String,displayToken:IBinder?,callback:IHukoriScreenshotCaptureResult) {
        enforceCaller();check(privileged) { "应用宿主只负责框选" }
        receive(requestId,payload,ScreenshotCaptureTarget(displayToken),object:Sink {
            override fun asBinder()=callback.asBinder()
            override fun complete(id:String,reply:ScreenshotReply,preview:ScreenshotPreviewTransport.Preview?)=
                callback.complete(id,Wire.json.encodeToString(reply),preview?.memory,preview?.width ?: 0,preview?.height ?: 0)
            override fun retired(id:String)=callback.retired(id)
        })
    }
    override fun captureConfigured(requestId:String,payload:String,target:Bundle,callback:IHukoriScreenshotCaptureResult) {
        enforceCaller();check(privileged) { "应用宿主只负责框选" }
        val owned=try { ScreenshotCaptureTarget.from(target,context.classLoader) } catch(t:Throwable) {
            runCatching { callback.complete(requestId,Wire.json.encodeToString(ScreenshotReply("failed",error=t.message ?: "截图句柄无效")),null,0,0) }
            if(t is ScreenshotCaptureTarget.AcquisitionException)retireRejected(t.owned) { callback.retired(requestId) }
            else runCatching { callback.retired(requestId) }
            return
        }
        receive(requestId,payload,owned,object:Sink {
            override fun asBinder()=callback.asBinder()
            override fun complete(id:String,reply:ScreenshotReply,preview:ScreenshotPreviewTransport.Preview?)=
                callback.complete(id,Wire.json.encodeToString(reply),preview?.memory,preview?.width ?: 0,preview?.height ?: 0)
            override fun retired(id:String)=callback.retired(id)
        })
    }
    private fun receive(requestId:String,payload:String,target:ScreenshotCaptureTarget,callback:Sink) {
        val session: Session
        val request: ScreenshotRequest
        try {
        require(payload.toByteArray().size<=ScreenshotAction.MAX_PAYLOAD_BYTES && requestId.matches(Regex("[a-zA-Z0-9-]{1,100}")))
        check(!closed.get())
        DictionaryValues.checkJsonDepth(payload,10)
        request=Wire.json.decodeFromString<ScreenshotRequest>(payload)
        require(request.id==requestId)
        if(request.selectOnly)ScreenshotAction.validateSelection(request.spec) else ScreenshotAction.validate(request.spec)
        require(privileged || request.selectOnly) { "普通应用宿主不能执行特权捕获" }
        require(!privileged || (!request.selectOnly && request.spec.mode!=ScreenshotMode.SELECT)) { "无界面取图请求不能创建框选窗口" }
        session=Session(request,target,callback)
        synchronized(sessions) { check(sessions.size<32);check(!artifacts.containsKey(requestId));check(sessions.putIfAbsent(requestId,session)==null) }
        } catch(t:Throwable) {
            runCatching { callback.complete(requestId,ScreenshotReply("failed",error=t.message ?: "截图请求无效")) }
            retireRejected(target) { callback.retired(requestId) }
            return
        }
        if(!main.post {
            try {
                check(!closed.get() && request.generation>=generation) { "过期截图请求" }
                if(request.generation>generation) {
                    sessions.values.filter { it!==session && it.request.generation<request.generation }.forEach { it.cancel("截图后端已切换") }
                    artifacts.keys.toTypedArray().forEach(::releaseOwned)
                    generation=request.generation
                }
                check(request.userId>=0)
                if(!privileged)check(request.userId==Process.myUid()/100000) { "截图用户身份不匹配" }
                callback.asBinder().linkToDeath(session.death,0)
                if(!listening) { displays.registerDisplayListener(displayListener,main);listening=true }
                val queue=queues.getOrPut(session.displayId) { ArrayDeque() }
                queue.addLast(session)
                if(queue.first===session)session.start()
            } catch(t: Throwable) { session.finish(ScreenshotReply("failed",error=t.message ?: "截图宿主不可用")) }
        }) {
            sessions.remove(requestId,session)
            runCatching { callback.complete(requestId,ScreenshotReply("failed",error="截图宿主线程不可用")) }
            retireRejected(target) { callback.retired(requestId) }
        }
    }
    override fun cancel(requestId: String) { enforceCaller();sessions[requestId]?.cancelled?.set(true);main.post { sessions[requestId]?.cancel("请求已取消") } }
    override fun release(requestId: String) { enforceCaller();releaseOwned(requestId) }
    override fun open(requestId: String): ParcelFileDescriptor {
        enforceCaller()
        val output=artifacts[requestId]?.output ?: error("临时截图已释放或不存在")
        return output.open()
    }
    private fun releaseOwned(id: String) {
        val owned=synchronized(artifacts) {
            (artifacts.remove(id) ?: failedCleanup[id])?.also { failedCleanup[id]=it }
        } ?: return
        if(!owned.cleaning.compareAndSet(false,true))return
        val cleanup=Runnable {
            try { owned.close();synchronized(artifacts) { failedCleanup.remove(id,owned) } }
            catch(t:Throwable) { android.util.Log.e("HukoriScreenshot","Artifact cleanup failed; owner retained: $id",t) }
            finally { owned.cleaning.set(false) }
        }
        try { workers.execute(cleanup) } catch(_: RejectedExecutionException) { cleanup.run() }
    }
    private fun dimensions(id: Int): Triple<Int,Int,Int> {
        val display=displays.getDisplay(id) ?: error("目标显示屏不存在")
        val p=Point();display.getRealSize(p)
        return Triple(p.x,p.y,display.rotation)
    }
    private inner class Session(val request: ScreenshotRequest, val target: ScreenshotCaptureTarget, val callback: Sink) {
        val displayId=request.spec.displayId.toInt()
        val cancelled=AtomicBoolean()
        var window: SelectionWindow?=null
        @Volatile var lastSize: Triple<Int,Int,Int>?=null
        private var finished=false
        private var retired=false
        private var capturing=false
        private var indexing:AutoCloseable?=null
        private var responsePreview:ScreenshotPreviewTransport.Preview?=null
        private val bytes=java.util.concurrent.atomic.AtomicLong()
        private val deadline=Runnable { cancel("截图超时，结果未知；没有重新捕获") }
        val death=IBinder.DeathRecipient { cancelled.set(true);main.post { cancel("请求方已断开");releaseOwned(request.id) } }
        fun start() {
            if(cancelled.get() || closed.get()) { cancel("请求已取消");return }
            try {
                val spec=request.spec
                val display=displays.getDisplay(displayId) ?: error("目标显示屏不存在")
                val selectedContext = if(privileged) {
                    val user=UserHandle.getUserHandleForUid(request.userId*100000)
                    val current=Context::class.java.getMethod("getUserId").invoke(context) as Int
                    if(current==request.userId)context else {
                        val method=runCatching { Context::class.java.getMethod("createContextAsUser",UserHandle::class.java,Int::class.javaPrimitiveType) }.getOrNull()
                        val scoped=if(method!=null)method.invoke(context,user,0) as Context else
                            Context::class.java.getMethod("createPackageContextAsUser",String::class.java,Int::class.javaPrimitiveType,UserHandle::class.java)
                                .invoke(context,context.packageName,0,user) as Context
                        check(Context::class.java.getMethod("getUserId").invoke(scoped)==request.userId && scoped.packageName==context.packageName) { "截图用户上下文身份不一致" }
                        scoped
                    }
                } else context
                val host=selectedContext.createDisplayContext(display)
                lastSize=dimensions(displayId)
                if(target.sourceWidth>0)check(lastSize==Triple(target.sourceWidth,target.sourceHeight,target.rotation)) { "屏幕方向或尺寸已经改变" }
                if(spec.mode==ScreenshotMode.SELECT || request.selectOnly) {
                    if(!privileged) { check(spec.windowType==2038) { "普通应用仅支持应用悬浮窗（2038）" };check(Settings.canDrawOverlays(context)) { "请授予应弦悬浮窗权限" } }
                    window=SelectionWindow(host,moduleContext.createDisplayContext(display),spec,workers,{ rect ->
                        window=null
                        if(request.selectOnly)finish(ScreenshotReply("selected",rectangle=rect)) else capture(host,rect)
                    },{ cancel("用户取消截图") },{ error -> finish(ScreenshotReply("failed",error=error.message ?: "框选失败")) },request.id,{
                        window=null
                        if(finished)finish(ScreenshotReply("cancelled"))
                    })
                    window?.show()
                } else {
                    val size=requireNotNull(lastSize)
                    capture(host,ScreenshotAction.rectangle(spec,size.first,size.second))
                }
            } catch(t: Throwable) { finish(ScreenshotReply("failed",error=t.message ?: "截图启动失败")) }
        }
        private fun capture(host: Context, rect: ScreenshotRect) {
            if(cancelled.get() || finished)return
            capturing=true
            main.postDelayed(deadline,10000)
            try { workers.execute {
                try {
                    checkActive()
                    val size=dimensions(displayId)
                    check(size==lastSize) { "屏幕已旋转或改变尺寸，请重新框选" }
                    rect.validate(size.first,size.second)
                    require(rect.width.toLong()*rect.height<=16_777_216L) { "截图超过单次 1600 万像素预算" }
                    val output=ScreenshotAction.outputSize(request.spec,rect)
                    val cost=output.first.toLong()*output.second*8
                    synchronized(reservedBytes) {
                        check(reservedBytes.get()+cost<=memoryBudget) { "截图内存预算不足，请缩小区域或等待当前捕获完成" }
                        reservedBytes.addAndGet(cost);bytes.set(cost)
                    }
                    var capturedAt=0L
                    val backend=preparation.getOrThrow()
                    backend.capture(target,rect,request.spec,{
                        checkActive();capturedAt=System.currentTimeMillis()
                    }) { result ->
                        result.fold({ bitmap ->
                            if(cancelled.get() || closed.get()) { bitmap.recycle();main.post { captureEnded(ScreenshotReply("cancelled",error="请求已取消")) };return@fold }
                            try { workers.execute { save(host,bitmap,rect,capturedAt) } }
                            catch(t: Throwable) { bitmap.recycle();main.post { captureEnded(ScreenshotReply("failed",error="截图保存队列已满")) } }
                        }, { t ->
                            if(t is CaptureSubmissionUnknown) {
                                cancelled.set(true)
                                main.post { finish(ScreenshotReply("failed",error=t.message ?: "截图提交结果未知")) }
                            } else main.post { captureEnded(ScreenshotReply("failed",error=t.message ?: "系统捕获失败")) }
                        })
                    }
                } catch(t: Throwable) { main.post { captureEnded(ScreenshotReply("failed",error=t.message ?: "截图失败")) } }
            } } catch(t: Throwable) { captureEnded(ScreenshotReply("failed",error="截图队列已满")) }
        }
        private fun save(host: Context, bitmap: Bitmap, rect: ScreenshotRect, capturedAt: Long) {
            var preview: ScreenshotPreviewTransport.Preview?=null
            var publication: ScreenshotMediaIndexer.Publication?=null
            var published: AutoCloseable?=null
            try {
                checkActive()
                // Reserve before the writer commits a durable file. Capacity exhaustion must not
                // report a failed capture after an image was already saved.
                synchronized(artifacts) {
                    check(artifacts.size+failedCleanup.size+artifactReservations.size<128) { "临时截图数量已达上限" }
                    check(artifactReservations.add(request.id))
                }
                if(ScreenshotWriter.usesMediaStore(request.spec))publication=mediaIndexer.reservePublication()
                val output=ScreenshotWriter(host,moduleContext.packageName+".screenshots").write(bitmap,request,rect,capturedAt,::checkActive)
                if(output.release!=null) {
                    synchronized(artifacts) {
                        artifacts[request.id]=Artifact(output,AutoCloseable { callback.asBinder().unlinkToDeath(death,0) })
                        artifactReservations.remove(request.id)
                    }
                    if(cancelled.get() || closed.get())releaseOwned(request.id)
                }
                val indexedPublication=publication?.let { reserved ->
                    CompletableFuture<ScreenshotWriter.Output>().also { result ->
                        published=reserved.publish(host,output,request.userId) { result.complete(it) }
                    }
                }
                if(request.spec.feedback.effective().preview)preview=runCatching {
                    ScreenshotFeedbackWindow.thumbnail(bitmap).use { ScreenshotPreviewTransport.pack(it.requireBitmap()) { host.cacheDir } }
                }.getOrNull()
                val thumbnail=preview;preview=null
                val publishing=published
                bitmap.recycle()
                if(!main.post {
                    responsePreview=thumbnail
                    if(cancelled.get() || closed.get()) { publishing?.close();releaseOwned(request.id);captureEnded(ScreenshotReply("cancelled",error="请求已取消")) }
                    else {
                        // Encoding is committed. Indexing has its own callback/deadline; its failure
                        // cannot delete the file, fail this capture or trigger another capture.
                        main.removeCallbacks(deadline)
                        val indexed:(ScreenshotWriter.Output)->Unit={ indexed ->
                            if(!main.post {
                                indexing=null
                                if(cancelled.get() || closed.get()) { releaseOwned(request.id);captureEnded(ScreenshotReply("cancelled",error="请求已取消")) }
                                else {
                                    val size=requireNotNull(lastSize)
                                    if(indexed.result.uriLifetime==ScreenshotUriLifetime.PERSISTENT)releaseOwned(request.id)
                                    captureEnded(ScreenshotReply("success",result=indexed.result.copy(displayWidth=size.first,displayHeight=size.second,rotation=size.third)))
                                    playFeedback(request,host)
                                }
                            }) { closePreview(thumbnail);releaseOwned(request.id) }
                        }
                        if(publishing!=null) {
                            indexing=publishing
                            requireNotNull(indexedPublication).thenAccept(indexed)
                        } else indexing=mediaIndexer.index(host,output,request.userId,indexed)
                    }
                }) { publishing?.close();closePreview(thumbnail);releaseOwned(request.id) }
            } catch(t: Throwable) { published?.close();closePreview(preview);releaseOwned(request.id);main.post { captureEnded(ScreenshotReply("failed",error=t.message ?: "图片保存失败")) } }
            finally { publication?.close();synchronized(artifacts) { artifactReservations.remove(request.id) };bitmap.recycle() }
        }
        private fun checkActive() {
            if(cancelled.get() || closed.get())throw CancellationException("截图已取消")
            check(dimensions(displayId)==lastSize) { "屏幕方向或尺寸已改变，请重新截图" }
        }
        fun cancel(reason: String) { cancelled.set(true);indexing?.close();indexing=null;finish(ScreenshotReply("cancelled",error=reason)) }
        private fun captureEnded(reply: ScreenshotReply) { reservedBytes.addAndGet(-bytes.getAndSet(0));capturing=false;finish(reply) }
        fun finish(reply: ScreenshotReply) {
            val ownedWindow=window
            val removal=runCatching { ownedWindow?.close() }
            if(removal.isSuccess && ownedWindow?.isRetired!=false)window=null
            removal.exceptionOrNull()?.let { android.util.Log.e("HukoriScreenshot","Selection window removal failed",it) }
            if(!finished) {
                finished=true;main.removeCallbacks(deadline)
                runCatching { callback.complete(request.id,reply,if(reply.status=="success")responsePreview else null) }.onFailure { releaseOwned(request.id) }
            }
            closePreview(responsePreview);responsePreview=null
            if(capturing || window!=null || retired)return
            try { target.close() } catch(t:Throwable) {
                android.util.Log.e("HukoriScreenshot","Capture target cleanup failed; owner retained",t);return
            }
            retired=true
            sessions.remove(request.id,this)
            if(!artifacts.containsKey(request.id) && !failedCleanup.containsKey(request.id))runCatching { callback.asBinder().unlinkToDeath(death,0) }
            queues[displayId]?.let { queue ->
                val wasFirst=queue.peekFirst()===this;queue.remove(this)
                if(queue.isEmpty())queues.remove(displayId) else if(wasFirst)main.post { queue.peekFirst()?.start() }
            }
            if(sessions.isEmpty() && listening)runCatching { displays.unregisterDisplayListener(displayListener);listening=false }
                .onFailure { android.util.Log.e("HukoriScreenshot","Display listener cleanup failed",it) }
            runCatching { callback.retired(request.id) }
            if(closed.get() && sessions.isEmpty())workers.shutdown()
        }

    }
    private fun playFeedback(request: ScreenshotRequest, host: Context) {
        if(closed.get())return
        val options=request.spec.feedback.effective()
        if(options.vibration)runCatching { host.getSystemService(android.os.Vibrator::class.java)?.vibrate(VibrationEffect.createOneShot(35,VibrationEffect.DEFAULT_AMPLITUDE)) }
        if(options.sound)runCatching {
            val feedback=SoundFeedback(request.id);sounds[request.id]=feedback
            try { feedback.sound.play(android.media.MediaActionSound.SHUTTER_CLICK) }
            finally { if(!main.postDelayed(feedback.timeout,3000))feedback.close() }
        }
    }
    fun isIdle() = sessions.isEmpty() && rejectedTargets.isEmpty() && !listening && sounds.isEmpty() && reservedBytes.get()==0L && artifacts.isEmpty() && failedCleanup.isEmpty() && workers.activeCount==0 && workers.queue.isEmpty() && mediaIndexer.isIdle() && !HukoriSurfaceCommit.hasUnreleased
    override fun close() {
        if(closed.get() && closeOnMain.count==0L && !closeQueued.get() && workers.isTerminated && isIdle())return
        closed.set(true)
        if(!closeQueued.compareAndSet(false,true))return
        val completion=CountDownLatch(1)
        closeOnMain=completion
        sessions.values.forEach { it.cancelled.set(true) }
        val cleanup = Runnable {
            try {
                runCatching { HukoriSurfaceCommit.retryFailedCloses() }
                    .onFailure { android.util.Log.e("HukoriScreenshot","Surface cleanup failed; owner retained",it) }
                sessions.values.toTypedArray().forEach { session -> runCatching { session.cancel("截图宿主已关闭") }
                    .onFailure { android.util.Log.e("HukoriScreenshot","Session cleanup failed",it) } }
                sounds.values.toTypedArray().forEach { sound -> runCatching { sound.close() }.onFailure {
                    android.util.Log.e("HukoriScreenshot","Sound cleanup failed; owner retained",it)
                } }
                if(listening)runCatching { displays.unregisterDisplayListener(displayListener);listening=false }
                    .onFailure { android.util.Log.e("HukoriScreenshot","Display listener cleanup failed",it) }
                (artifacts.keys.toTypedArray()+failedCleanup.keys.toTypedArray()).forEach(::releaseOwned)
                rejectedTargets.toTypedArray().forEach(::cleanupRejected)
                mediaIndexer.close()
            } finally { if(sessions.isEmpty())workers.shutdown();closeQueued.set(false);completion.countDown() }
        }
        if (Looper.myLooper() === main.looper) cleanup.run()
        else if(!main.post(cleanup)) { closeQueued.set(false);error("screenshot_main_unavailable") }
    }
    /** Retirement is separate from requesting cancellation. Never block the main callback thread. */
    fun awaitClosed(timeoutMillis: Long): Boolean {
        if (!closed.get()) return false
        if (Looper.myLooper() === main.looper) return closeOnMain.count == 0L && workers.isTerminated && mediaIndexer.awaitClosed(0) && !closeQueued.get() && isIdle()
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceAtLeast(0))
        if (!closeOnMain.await(timeoutMillis.coerceAtLeast(0), TimeUnit.MILLISECONDS)) return false
        return workers.awaitTermination((end-System.nanoTime()).coerceAtLeast(0),TimeUnit.NANOSECONDS) &&
            mediaIndexer.awaitClosed(TimeUnit.NANOSECONDS.toMillis((end-System.nanoTime()).coerceAtLeast(0))) && !closeQueued.get() && isIdle()
    }
}
