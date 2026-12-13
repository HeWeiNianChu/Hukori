package com.hewei.hukori.screentools.inspire

import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import com.hewei.hukori.model.ScreenSnapshot
import com.hewei.hukori.model.ScreenRect
import com.hewei.hukori.screentools.R
import com.hewei.hukori.screentools.inspire.ui.InspireView
import com.hewei.hukori.screentools.inspire.ui.InspireViewCallBack
import com.hewei.hukori.screentools.lifecycle.HukoriCleanup
import com.hewei.hukori.screentools.workerclient.HukoriToolGateway
import kotlinx.coroutines.*
import org.json.JSONObject

/** The original selector's effects are owned by the authenticated window session. */
interface HukoriSelectionHost {
    val context: Context
    val scope: CoroutineScope
    val worker: HukoriToolGateway
    val preferences: JSONObject
    /** Hide the session's surfaces with a real commit barrier, capture once, then restore them. */
    suspend fun capture(view: View): ManagedBitmap
    /** Full detached hierarchy is needed before region clipping and parent-summary deduplication. */
    suspend fun nodes(): ScreenSnapshot
    fun content(image: ManagedBitmap?, data: HukoriCopyData, selection: Rect)
    fun editImage(image: ManagedBitmap)
    fun cancel()
    fun finished(result: JSONObject)
    fun error(message: String)
    suspend fun launchImage(image: JSONObject, forceChooser: Boolean): Boolean
    suspend fun pin(pin: JSONObject, onScreen: Boolean): JSONObject
    fun linkPress(x: Float, y: Float): Boolean
    fun linkRelease(x: Float, y: Float): Boolean
    fun linkCancelPress()
    fun stopLinks()
}

/** Derived from GestureEVO InspireFloating; preserves its View, gestures and all selection actions. */
class HukoriCopySelector(private val host: HukoriSelectionHost, selection: Rect? = null) : AutoCloseable {
    val view = InspireView(host.context)
    private val job = SupervisorJob(host.scope.coroutineContext[Job])
    private val scope = CoroutineScope(host.scope.coroutineContext + job)
    private var closed = false
    private var cleaned = false
    private var revision = 0L
    private var task: Job? = null
    private var captureJob: Deferred<Unit>? = null
    private var detectionJob: Job? = null
    private var screenshot: ManagedBitmap? = null
    private var boxes: List<Rect>? = null
    private var previewRect: Rect? = null
    private var previewEnabled = false
    private var previewPosted = false
    private var lastLongPress = 0L
    private val previewUpdate = Runnable {
        previewPosted = false
        if (!closed) updatePreview()
    }
    val isRetired: Boolean get() = closed && cleaned && job.isCompleted
    fun whenJobsFinished(block: () -> Unit) { job.invokeOnCompletion { block() } }

    init {
        view.needDoubleCheck = host.preferences.optBoolean("key_inspire_double_check", false)
        view.edgeBackEnabled = host.preferences.optBoolean("key_inspire_edge_back", true)
        view.isHapticFeedbackEnabled = host.preferences.optBoolean("key_inspire_selection_vibrate", true)
        view.inspireViewCallBack = object : InspireViewCallBack {
            override fun onLinkTouchDown(x: Float, y: Float) = host.linkPress(x,y)
            override fun onLinkTouchUp(x: Float, y: Float) = host.linkRelease(x,y)
            override fun onLinkTouchCancel() = host.linkCancelPress()
            override fun onLinkSelectionStarted() = host.stopLinks()
            override fun onSessionCaptureRequested(onCaptured: () -> Unit) {
                if (closed) return
                val stamp = revision
                scope.launch {
                    try { ensureScreenshot(); if (!closed && stamp == revision) onCaptured() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Throwable) { if (!closed) host.error(failure.message ?: "截图失败") }
                }
            }
            override fun onSelectionStarted() { previewEnabled = true; previewRect = null; detectBoxes() }
            override fun onDragMove(dragSelectRect: Rect) {
                previewEnabled = true; previewRect = Rect(dragSelectRect)
                schedulePreview(); detectBoxes()
            }
            override fun onDragUp(dragSelectRect: Rect) {
                if (SystemClock.uptimeMillis() - lastLongPress >= 500L) processContent(Rect(dragSelectRect))
            }
            override fun onDragCancel() { if (!closed) host.cancel() }
            override fun onCopyImage(dragSelectRect: Rect) {
                lastLongPress = SystemClock.uptimeMillis()
                imageAction(dragSelectRect) { image ->
                    val result = host.worker.sendImage("copyImage", image)
                    autoPin(image)
                    host.finished(result.put("operation", "copyImage"))
                }
            }
            override fun onPinImage(dragSelectRect: Rect) = pinImage(dragSelectRect, true)
            override fun onPinImageLongPress(dragSelectRect: Rect) {
                lastLongPress = SystemClock.uptimeMillis(); pinImage(dragSelectRect, false)
            }
            override fun onEditImage(dragSelectRect: Rect) = imageAction(dragSelectRect, host::editImage)
            override fun onTextBoxClick(textBox: Rect) = copyTextBox(Rect(textBox))
            override fun onSaveImage(dragSelectRect: Rect, isPress: Boolean) {
                if (isPress) lastLongPress = SystemClock.uptimeMillis()
                imageAction(dragSelectRect) { image ->
                    val result = host.worker.sendImage("saveImage", image,
                        JSONObject().put("deleteAfterMinutes", if (isPress || host.preferences.optBoolean("key_inspire_delay_remove_image", false)) 5 else 0))
                    autoPin(image); host.finished(result.put("operation", "saveImage"))
                }
            }
            override fun onSharImage(dragSelectRect: Rect, isPress: Boolean) {
                if (isPress) lastLongPress = SystemClock.uptimeMillis()
                imageAction(dragSelectRect) { image ->
                    val result = host.worker.sendImage("exportImage", image)
                    if (host.launchImage(result, isPress)) host.finished(result.put("operation", "shareImage").put("launchAccepted", true))
                }
            }
        }
        if (selection != null) { view.dragSelectRect.set(selection); view.reSelect() }
        else view.showScreenShotFab(View.VISIBLE)
        if (view.isHapticFeedbackEnabled) view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
    }

    fun fullscreen() { if (!closed) view.captureFullScreen() }

    /** An interaction starts one capture. Failure is shown, never retried on a timer. */
    private suspend fun ensureScreenshot() {
        if (screenshot != null) return
        val pending = captureJob ?: scope.async(start = CoroutineStart.LAZY) {
            val stamp = revision
            var captured: ManagedBitmap? = null
            try {
                captured = host.capture(view)
                ensureActive()
                if (!closed && stamp == revision) {
                    screenshot = captured; captured = null
                    detectBoxes()
                }
            } finally { captured?.close() }
        }.also { captureJob = it; it.start() }
        try { pending.await() }
        finally { if (pending.isCompleted && captureJob === pending) captureJob = null }
        check(!closed && screenshot != null) { "本次截图已失效" }
    }

    private fun action(block: suspend () -> Unit) {
        if (closed || task?.isActive == true) return
        val stamp = revision
        view.setInteractionEnabled(false, keepControlsVisible = true)
        task = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Throwable) { if (!closed) host.error(failure.message ?: "屏幕工具操作失败") }
            finally { if (!closed && stamp == revision) view.setInteractionEnabled(true) }
        }
    }

    private suspend fun crop(source: ManagedBitmap, rect: Rect): ManagedBitmap {
        var result: ManagedBitmap? = null
        val held = requireNotNull(source.acquire())
        try {
            withContext(host.worker.io) {
                result = ManagedBitmap.from(requireNotNull(held.requireBitmap().cropByRect(rect)) { "选区已超出截图，请重新框选" })
            }
            return requireNotNull(result).also { result = null }
        } finally { result?.close(); held.close() }
    }
    private fun localRect(rect: Rect, allowPoint: Boolean = false): Rect {
        val chosen = Rect(minOf(rect.left,rect.right),minOf(rect.top,rect.bottom),maxOf(rect.left,rect.right),maxOf(rect.top,rect.bottom))
        require((allowPoint || !chosen.isEmpty) && chosen.left >= 0 && chosen.top >= 0 && chosen.right <= view.width && chosen.bottom <= view.height) { "请选择有效区域" }
        return chosen
    }
    private fun screenRect(rect: Rect): Rect = Rect(rect).apply {
        val origin = IntArray(2); view.getLocationOnScreen(origin); offset(origin[0],origin[1])
    }
    private fun processContent(raw: Rect) = action {
        var rect = localRect(raw, allowPoint = true)
        val stamp = revision
        // Reading nodes is independent of pixel capture; one unavailable source never impersonates the other.
        var nodes: ScreenSnapshot? = null
        try { nodes = host.nodes() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Throwable) { if (!closed) host.error(failure.message ?: "节点取文不可用") }
        currentCoroutineContext().ensureActive()
        if (closed || stamp != revision) return@action
        val selection = nodes?.let(::HukoriNodeSelection)
        val absolute = screenRect(rect)
        val selected = selection?.resolve(ScreenRect(absolute.left, absolute.top, absolute.right, absolute.bottom),
            20f * view.resources.displayMetrics.density)
        if (selected != null) {
            val origin = IntArray(2); view.getLocationOnScreen(origin)
            rect = Rect(selected.left - origin[0], selected.top - origin[1], selected.right - origin[0], selected.bottom - origin[1])
            check(rect.intersect(0, 0, view.width, view.height)) { "节点已离开显示区域" }
        }
        require(!rect.isEmpty) { "此位置没有可选择的节点，请拖动框选" }
        val textRect = screenRect(rect)
        // Password protection also applies to the capture branch, before retaining any pixels.
        val nodeText = selection?.text(ScreenRect(textRect.left, textRect.top, textRect.right, textRect.bottom))
        var image: ManagedBitmap? = null
        try {
            try { image = freshCrop(rect) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Throwable) { if (!closed) host.error(failure.message ?: "截图不可用") }
            currentCoroutineContext().ensureActive()
            if (closed || stamp != revision) return@action
            check(nodes != null || image != null) { "节点与截图均不可用" }
            val source = nodes?.windows?.filter { it.focused || it.active }?.maxByOrNull { it.layer }?.packageName.orEmpty()
            val data = HukoriCopyData(nodeText, source)
            if (nodes?.complete == false) host.error("节点内容不完整：" + nodes.issues.joinToString(" / ") { it.message })
            image?.let { autoPin(it) }
            host.content(image, data, rect)
        } finally { image?.close() }
    }
    private fun imageAction(raw: Rect, effect: suspend (ManagedBitmap) -> Unit) = action {
        val rect = localRect(raw)
        freshCrop(rect).use { image -> currentCoroutineContext().ensureActive(); effect(image) }
    }
    /** Confirmation/image actions capture the current background; OCR box taps keep the preview frame. */
    private suspend fun freshCrop(rect: Rect): ManagedBitmap {
        captureJob?.cancelAndJoin()
        val stamp = revision
        return host.capture(view).use { image ->
            currentCoroutineContext().ensureActive()
            check(!closed && stamp == revision) { "显示区域已变化，请重新框选" }
            crop(image, rect)
        }
    }
    private suspend fun autoPin(image: ManagedBitmap) {
        if (host.preferences.optBoolean("key_pin_pool_save_screen_content_images", false))
            host.worker.sendImage("addImagePin", image, JSONObject().put("category", "screen_content"))
    }
    private fun pinImage(rect: Rect, onScreen: Boolean) = imageAction(rect) { image ->
        val pin = host.worker.sendImage("addImagePin", image)
        host.finished(host.pin(pin,onScreen).put("operation",if (onScreen) "pinImage" else "pinPool"))
    }
    private fun copyTextBox(rect: Rect) = action {
        ensureScreenshot()
        crop(requireNotNull(screenshot), rect).use { image ->
            val value = host.worker.sendImage("ocrLine", image).getString("text")
            if (value.isBlank()) view.showToast(host.context.getString(R.string.hukori_tools_inspire_content_accessibility_empty))
            else {
                host.worker.call("copyText", JSONObject().put("text", value))
                view.showToast(host.context.getString(R.string.hukori_tools_inspire_quick_copy_copied,value))
            }
        }
    }
    private fun detectBoxes() {
        if (closed || !previewEnabled || boxes != null || detectionJob?.isActive == true) return
        val held = screenshot?.acquire() ?: return
        val stamp = revision
        detectionJob = scope.launch(start=CoroutineStart.UNDISPATCHED) {
            try {
                val response = host.worker.sendImage("ocrBoxes", held).getJSONArray("regions")
                require(response.length() <= 4096) { "识别区域数量超过预算" }
                val found = List(response.length()) { i ->
                    val corners = response.getJSONObject(i).getJSONArray("corners")
                    require(corners.length() == 8)
                    val x = (0..3).map { corners.getDouble(it*2).toFloat() }
                    val y = (0..3).map { corners.getDouble(it*2+1).toFloat() }
                    Rect(x.min().toInt(),y.min().toInt(),x.max().toInt(),y.max().toInt())
                }
                if (!closed && revision == stamp) { boxes = found; schedulePreview() }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Throwable) { if (!closed && revision == stamp) host.error(failure.message ?: "文字框识别失败") }
            finally { held.close() }
        }
    }
    private fun schedulePreview() {
        if (closed || previewPosted) return
        previewPosted = true; view.postOnAnimation(previewUpdate)
    }
    private fun updatePreview() {
        val rect = previewRect
        view.setDetectedTextBoxes(if (rect == null || rect.isEmpty) emptyList() else boxes.orEmpty().mapNotNull { box ->
            if (box.top < rect.top || box.bottom > rect.bottom) null
            else Rect(box).takeIf { it.intersect(rect) && !it.isEmpty }
        })
    }
    fun displayChanged() {
        if (closed) return
        revision++; task?.cancel(); detectionJob?.cancel(); captureJob?.cancel(); captureJob = null
        screenshot?.close(); screenshot = null; boxes = null; previewRect = null; previewEnabled = false
        host.stopLinks(); view.clear(); view.needDoubleCheck=host.preferences.optBoolean("key_inspire_double_check",false)
        view.setInteractionEnabled(true); view.showScreenShotFab(View.VISIBLE)
    }
    override fun close() {
        closed = true; revision++; job.cancel()
        val cleanup=HukoriCleanup()
        cleanup.attempt { host.stopLinks() }
        cleanup.attempt { view.setInteractionEnabled(false); view.inspireViewCallBack=object : InspireViewCallBack {} }
        cleanup.attempt { view.removeCallbacks(previewUpdate); previewPosted=false; view.stopTransitionAnimation(); view.clear() }
        cleanup.attempt { screenshot?.close(); screenshot=null }
        boxes=null; previewRect=null
        cleanup.finish()
        cleaned = true
    }
}
