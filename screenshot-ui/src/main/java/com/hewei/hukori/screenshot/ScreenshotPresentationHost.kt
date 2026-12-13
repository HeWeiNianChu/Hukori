package com.hewei.hukori.screenshot

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Handler
import com.hewei.hukori.ipc.HukoriSurfaceCommit
import com.hewei.hukori.ipc.HukoriWindowFactory
import com.hewei.hukori.ipc.HukoriWindowLease
import com.hewei.hukori.model.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Display-only owner. Capturing, encoding and full-size bitmaps never enter this host. */
class ScreenshotPresentationHost(context: Context, private val ui: Handler, private val io: Executor,
    private val factory: HukoriWindowFactory, private val user: () -> Int) : AutoCloseable {
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val selections = ConcurrentHashMap<String, Selection>()
    private data class Feedback(val window: ScreenshotFeedbackWindow, val lease: HukoriWindowLease, val bytes: Int)
    private val feedback = ConcurrentHashMap<Int, Feedback>()
    private val latest = LinkedHashMap<Int, String>()
    private val queued = AtomicInteger()
    private val closed = AtomicBoolean()
    private val closedSignal = java.util.concurrent.CompletableFuture<Unit>()
    @Volatile private var listening = false
    private var previewBytes = 0
    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {
            selections.values.filter { it.request.spec.displayId.toInt() == id }.forEach { it.cancel("显示屏已移除") }
            feedback[id]?.window?.hideAndClose {}
            latest.remove(id)
        }
        override fun onDisplayChanged(id: Int) {
            // Old source coordinates must never animate across a new display orientation/layout.
            feedback[id]?.window?.hideAndClose {}
            selections.values.filter { it.request.spec.displayId.toInt() == id }.forEach { selection ->
                val size = runCatching { dimensions(id) }.getOrNull()
                if (size == null) selection.cancel("显示屏不可用")
                else if (size != selection.size) { selection.size = size; selection.window?.displayChanged() }
            }
        }
    }
    private fun dimensions(id: Int): Triple<Int, Int, Int> {
        val display = displays.getDisplay(id) ?: error("目标显示屏不存在")
        val point = Point(); display.getRealSize(point)
        return Triple(point.x, point.y, display.rotation)
    }
    private fun post(block: () -> Unit) {
        queued.incrementAndGet()
        if (!ui.post { try { block() } finally { queued.decrementAndGet(); notifyIdle() } }) {
            queued.decrementAndGet(); error("截图窗口线程不可用")
        }
    }
    private fun listen() { if (!listening) { displays.registerDisplayListener(listener, ui); listening = true } }
    private fun unlistenIfIdle() {
        if (listening && selections.isEmpty() && feedback.isEmpty()) {
            runCatching { displays.unregisterDisplayListener(listener); listening = false }
                .onFailure { android.util.Log.e("HukoriScreenshot", "Display listener cleanup failed; owner retained", it) }
        }
    }
    /** Invalidates delayed thumbnails before waiting for actual removal of prior feedback. */
    fun begin(id: String, display: Int, complete: (Result<Unit>) -> Unit) = post {
        try {
            check(!closed.get()); latest.remove(display); latest[display] = id
            // At most 32 captures are in flight; this also bounds IDs of retired virtual displays.
            while(latest.size > 64) latest.remove(latest.keys.first())
            val previous = feedback[display]
            if (previous == null) complete(Result.success(Unit))
            else previous.window.hideAndClose(complete)
        } catch (t: Throwable) { complete(Result.failure(t)) }
    }
    fun select(request: ScreenshotRequest, complete: (ScreenshotReply) -> Unit, retired: () -> Unit) {
        val owned = Selection(request, complete, retired)
        synchronized(selections) {
            check(!closed.get() && selections.size < 32)
            check(selections.putIfAbsent(request.id, owned) == null)
        }
        try { post { owned.start() } } catch (t: Throwable) { selections.remove(request.id, owned); throw t }
    }
    fun cancel(id: String) {
        selections[id]?.cancelled?.set(true)
        post { selections[id]?.cancel("请求已取消") }
    }
    private inner class Selection(val request: ScreenshotRequest, val complete: (ScreenshotReply) -> Unit, val retired: () -> Unit) {
        val cancelled = AtomicBoolean()
        var window: SelectionWindow? = null
        var size: Triple<Int, Int, Int>? = null
        private var lease: HukoriWindowLease? = null
        private var replied = false
        private var exited = false
        fun start() {
            try {
                check(!cancelled.get() && !closed.get() && request.userId == user()) { "截图选区请求已失效" }
                val display = request.spec.displayId.toInt()
                listen(); size = dimensions(display)
                val acquired = factory.acquire(request.userId, display, request.spec.windowType); lease = acquired
                val selection = SelectionWindow(acquired.context, acquired.resources, request.spec, io,
                    { rect -> reply(ScreenshotReply("selected", rectangle = rect)) },
                    { cancel("用户取消截图") }, { error -> cancel(error.message ?: "框选失败") }, request.id, ::exit)
                window = selection; selection.show()
            } catch (t: Throwable) { cancel(t.message ?: "无法创建框选窗口") }
        }
        private fun reply(value: ScreenshotReply) { if (!replied) { replied = true; complete(value) } }
        private fun exit() {
            if (exited) return
            lease?.close(); lease = null; window = null
            selections.remove(request.id, this); exited = true
            unlistenIfIdle(); retired(); notifyIdle()
        }
        fun cancel(reason: String) {
            cancelled.set(true)
            reply(ScreenshotReply("cancelled", error = reason))
            try {
                val owned = window
                if (owned == null) exit() else { owned.close(); if (owned.isRetired) exit() }
            } catch (t: Throwable) { android.util.Log.e("HukoriScreenshot", "Local selection cleanup failed; owner retained", t) }
        }
    }
    /** Consumes the thumbnail owner even when an old reply arrives after a later capture. */
    fun present(request: ScreenshotRequest, thumbnail: ManagedBitmap?, allocation: AutoCloseable? = null, result:ScreenshotResult?=null) {
        try { post {
            var lease: HukoriWindowLease? = null
            var transferred = false
            try {
                val display = request.spec.displayId.toInt()
                if (closed.get() || request.userId != user() || latest[display] != request.id) return@post
                val options = request.spec.feedback.effective().copy(sound = false, vibration = false)
                if (!options.preview && !options.flash && !options.saveNotice) return@post
                check(feedback[display] == null) { "上一截图反馈尚未退出" }
                check(feedback.size < 32) { "截图反馈窗口已达到数量预算" }
                factory.requireType(request.spec.windowType, RuntimeWindowQuery(RuntimeWindowPurpose.SCREENSHOT_FEEDBACK, display))
                val bytes = thumbnail?.bitmapOrNull?.let { it.width * it.height * 4 } ?: 0
                val geometry=result?.let { it.displayWidth>0 && dimensions(display)==Triple(it.displayWidth,it.displayHeight,it.rotation) }==true
                val usePreview = options.preview && geometry && bytes <= 8 * 1024 * 1024 - previewBytes
                val acquired = factory.acquire(request.userId, display, request.spec.windowType); lease = acquired
                listen()
                lateinit var owned: Feedback
                val window = ScreenshotFeedbackWindow(acquired.context, acquired.resources, request.spec.windowType, io) {
                    acquired.close()
                    if (feedback.remove(display, owned)) { previewBytes -= owned.bytes; allocation?.close() }
                    unlistenIfIdle(); notifyIdle()
                }
                owned = Feedback(window, acquired, if (usePreview) bytes else 0)
                feedback[display] = owned; previewBytes += owned.bytes; lease = null; transferred = true
                try { window.show(options.copy(preview = usePreview), if (usePreview) thumbnail else null, request.spec.storage == ScreenshotStorage.GALLERY,result) }
                catch (t: Throwable) { window.hideAndClose {}; throw t }
            } catch (t: Throwable) { android.util.Log.e("HukoriScreenshot", "Saved image feedback unavailable", t) }
            finally {
                thumbnail?.close()
                if (!transferred) allocation?.close()
                runCatching { lease?.close() }.onFailure { android.util.Log.e("HukoriScreenshot", "Feedback context release failed", it) }
                unlistenIfIdle()
            }
        } } catch (t: Throwable) { thumbnail?.close(); allocation?.close(); throw t }
    }
    private fun windowsIdle() = selections.isEmpty() && feedback.isEmpty() && !listening && queued.get() == 0
    fun isIdle() = windowsIdle() && !HukoriSurfaceCommit.hasUnreleased
    private fun notifyIdle() { if (closed.get() && windowsIdle()) closedSignal.complete(Unit) }
    fun whenClosed(complete: () -> Unit) { closedSignal.thenRun { HukoriSurfaceCommit.whenReleased(complete) } }
    fun reset() = post {
        runCatching { HukoriSurfaceCommit.retryFailedCloses() }
            .onFailure { android.util.Log.e("HukoriScreenshot", "Surface cleanup failed; owner retained", it) }
        latest.clear()
        selections.values.toList().forEach { it.cancel("用户或模块已切换") }
        feedback.values.toList().forEach { it.window.hideAndClose {} }
        unlistenIfIdle()
    }
    override fun close() {
        synchronized(selections) { closed.set(true) }
        // No window/listener/queued owner work exists in this case, even if the Looper stopped.
        if (isIdle()) notifyIdle() else reset()
    }
}
