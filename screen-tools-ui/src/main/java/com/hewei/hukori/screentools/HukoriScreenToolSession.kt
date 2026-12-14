package com.hewei.hukori.screentools

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.constraintlayout.widget.ConstraintLayout
import com.hewei.hukori.ipc.HukoriWindowLease
import com.hewei.hukori.ipc.IHukoriScreenToolPlatform
import com.hewei.hukori.model.*
import com.hewei.hukori.screentools.inspire.*
import com.hewei.hukori.screentools.inspire.imageeditor.*
import com.hewei.hukori.screentools.inspire.imageeditor.model.HukoriEditorScene
import com.hewei.hukori.screentools.inspire.ui.InspireOverlayToast
import com.hewei.hukori.screentools.pin.*
import com.hewei.hukori.screentools.search.config.*
import com.hewei.hukori.screentools.ui.*
import com.hewei.hukori.screentools.workerclient.*
import kotlinx.coroutines.*
import kotlinx.coroutines.android.asCoroutineDispatcher
import org.json.JSONObject
import java.util.concurrent.Executor

/** One user/display/window identity. Native algorithms and persistence stay in the app worker. */
class HukoriScreenToolSession(
    val request: ScreenToolRequest,
    private val lease: HukoriWindowLease,
    private val ui: Handler,
    private val io: Executor,
    platform: IHukoriScreenToolPlatform,
    workerUid: Int,
    workerComponent: ComponentName,
    bindWorker: (ServiceConnection) -> Boolean,
    unbindWorker: (ServiceConnection) -> Unit,
    private val event: (String, JSONObject) -> Unit,
    private val onRetired: () -> Unit,
    val appearance: AppearancePreferences = AppearancePreferences(),
) : HukoriSelectionHost, HukoriCopyHost, HukoriEditorHost, HukoriPinHost, AutoCloseable {
    override val glassBlurEnabled: Boolean get() = appearance.usesGlass && appearance.glassEffectsEnabled
    private var started = false
    private var closing = false
    private var retired = false
    private var shown = false
    private var resultSent = false
    private var draining = false
    private var windowsValue: HukoriToolWindows? = null
    private var bareLeaseClosed = false
    private val job = SupervisorJob()
    override val scope = CoroutineScope(job + ui.asCoroutineDispatcher("Hukori screen tool") +
        CoroutineExceptionHandler { _, error -> fail(error) })
    override val windows: HukoriToolWindows get() = requireNotNull(windowsValue)
    override val context: Context get() = windows.context
    override var preferences = JSONObject()
        private set
    override var data = HukoriCopyData(null, "")
        private set
    var sourcePackage: String = ""
        private set
    private val observers = LinkedHashMap<String, LinkedHashSet<() -> Unit>>()
    private val client = HukoriToolWorkerClient(request.id, request.userId, request.spec.displayId.toInt(),
        workerUid, workerComponent, bindWorker, unbindWorker, io, ui, { topic, _ -> workerChanged(topic) },
        ::report, ::scheduleAdvance)
    override val worker = HukoriToolGateway(client, io.asCoroutineDispatcher(), ::report)
    private val access = HukoriToolPlatformClient(platform, worker, io, ui, ::scheduleAdvance, ::report)
    private var overlayValue: HukoriToolOverlays? = null
    override val overlays: HukoriToolOverlays get() = requireNotNull(overlayValue)
    private lateinit var root: FrameLayout
    private lateinit var overlayRoot: FrameLayout
    private lateinit var noticeRoot: ConstraintLayout
    private var primary: View? = null
    private var noticeVisible = false
    private var toast: InspireOverlayToast? = null
    private val noticeEnd = Runnable { clearNotice() }
    private var selector: HukoriCopySelector? = null
    private var content: HukoriCopyContent? = null
    private var editor: HukoriImageEditor? = null
    private var pool: HukoriPinPool? = null
    private val pins = LinkedHashSet<HukoriPicturePin>()
    private data class Component(val owner: AutoCloseable, val done: () -> Boolean)
    private val components = ArrayList<Component>()
    private val releasing = LinkedHashSet<AutoCloseable>()
    private var selection: Rect? = null
    private var settingsPanel: HukoriToolSettings? = null
    private var radar: HukoriToolLinkRadar? = null
    private var drag: HukoriToolDrag? = null
    private var freezeDialog: AutoCloseable? = null
    private var freezeDialogGeneration = 0L
    private var primaryDragging = false
    private var preferenceRead: Job? = null
    private var preferenceAgain = false
    private val timeout = Runnable { finish(JSONObject().put("status", "timedOut").put("operation", "timeout")) }

    /** Call only after retaining this session, including failures during window initialization. */
    fun start() {
        checkUi(); check(!started && !closing); started = true
        windowsValue = HukoriToolWindows(lease, request.spec.windowType, request.id, ui, io, ::fail, ::scheduleAdvance, appearance)
        root = object : FrameLayout(context) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    val activeEditor = editor
                    if (activeEditor != null) activeEditor.requestClose() else cancel()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
            override fun onConfigurationChanged(config: Configuration) {
                super.onConfigurationChanged(config)
                if (!closing) safely {
                    windows.displayChanged(); selector?.displayChanged(); radar?.stop()
                    pins.forEach { it.onOrientationChanged() }
                }
            }
        }
        overlayRoot = FrameLayout(context)
        noticeRoot = ConstraintLayout(context)
        overlayValue = HukoriToolOverlays(overlayRoot, ::overlayChanged)
        drag = HukoriToolDrag(context, request.spec.host, client, ui, io, ::scheduleAdvance, ::report)
        radar = HukoriToolLinkRadar(this, access)
        job.invokeOnCompletion { scheduleAdvance() }
        val deadline = request.spec.timeoutMs.toLong()
        if (deadline > 0) check(ui.postDelayed(timeout, deadline))
        scope.launch {
            try {
                worker.ready()
                preferences = worker.preferences()
                if (request.kind == ScreenToolKind.COPY) sourcePackage = access.focusedApplication()
                ensureActive(); check(!closing)
                when (request.kind) {
                    ScreenToolKind.COPY -> showSelector()
                    ScreenToolKind.DRAWBOARD -> showEditor(null, request.spec.canvas == ScreenToolCanvas.LIVE)
                }
            } catch (cancelled: CancellationException) {
                if (!closing) fail(cancelled)
            } catch (error: Throwable) { fail(error) }
        }
    }
    private fun checkUi() = check(Looper.myLooper() === ui.looper)
    private fun scheduleAdvance() { if (!ui.post(::advance)) report(IllegalStateException("屏幕工具 UI 已退出，资源仍由会话持有")) }
    private fun report(error: Throwable) { android.util.Log.e("HukoriScreenTools", "${request.id}: ${error.message}", error) }
    private inline fun safely(block: () -> Unit) { try { block() } catch (error: Throwable) { fail(error) } }
    private fun emit(phase: String, payload: JSONObject) {
        try { event(phase, payload.put("sessionId", request.id).put("displayId", request.spec.displayId.toInt())) }
        catch (error: Throwable) { report(error); close() }
    }
    private fun displayed() {
        if (closing || shown) return
        shown = true
        emit("SHOWN", JSONObject().put("status", "shown"))
    }
    private fun params(title: String, passive: Boolean = false) = WindowManager.LayoutParams().also {
        windows.configure(it, WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            (if (passive) WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0),
            -1, -1, title = "Hukori/$title/${request.id}")
    }
    /** Window mutations wait for capture/external-launch completion, never a timer. */
    private fun reconcileWindows() {
        val owned = windowsValue ?: return
        if (closing || !owned.canChangeWindows || !::root.isInitialized) return
        if (primary != null) {
            if (!owned.owns(root)) owned.add(root, params("tool"), ::displayed)
            root.visibility = if (primaryDragging) View.INVISIBLE else View.VISIBLE
        } else if (owned.owns(root)) owned.remove(root)
        if (overlayValue?.isEmpty == false) {
            if (!owned.owns(overlayRoot)) owned.add(overlayRoot, params("panel"))
        } else if (owned.owns(overlayRoot)) owned.remove(overlayRoot)
        if (noticeVisible) {
            if (!owned.owns(noticeRoot)) owned.add(noticeRoot, params("notice", passive = true))
        } else if (owned.owns(noticeRoot)) owned.remove(noticeRoot)
        owned.refreshBlur()
    }
    private fun show(view: View) {
        checkUi(); check(!closing)
        root.childrenSnapshot().forEach { it.visibility = View.GONE }
        if (view.parent == null) root.addView(view, FrameLayout.LayoutParams(-1, -1))
        view.visibility = View.VISIBLE
        primary = view
        reconcileWindows()
    }
    private fun own(owner: AutoCloseable, done: () -> Boolean, completed: ((() -> Unit) -> Unit)) {
        components.add(Component(owner, done))
        completed(::scheduleAdvance)
    }
    private fun release(owner: AutoCloseable?) {
        if (owner == null) return
        try { owner.close(); releasing.remove(owner) }
        catch (error: Throwable) { releasing.add(owner); report(error) }
    }
    private fun detach(view: View?) {
        if (view?.parent === root) root.removeView(view)
        if (primary === view) primary = null
    }
    private fun clearPrimary() {
        selector?.let { release(it); detach(it.view) }; selector = null
        content?.let { release(it); detach(it.view) }; content = null
        editor?.let { release(it); detach(it.view) }; editor = null
        radar?.stop()
        scheduleAdvance()
    }
    private fun showSelector() {
        clearPrimary()
        val value = HukoriCopySelector(this, selection)
        selector = value; own(value, { value.isRetired }, value::whenJobsFinished)
        show(value.view)
        radar?.start(root)
    }
    override fun content(image: ManagedBitmap?, data: HukoriCopyData, selection: Rect) {
        checkUi(); check(!closing)
        this.selection = Rect(selection)
        clearPrimary(); this.data = data
        val value = HukoriCopyContent(this, image)
        content = value; own(value, { value.isRetired }, value::whenJobsFinished)
        show(value.view); value.start()
    }
    override fun reselect() { if (!closing) safely { showSelector() } }
    override fun editImage(image: ManagedBitmap) { if (!closing) safely { showEditor(image, false) } }
    private fun showEditor(image: ManagedBitmap?, live: Boolean) {
        checkUi(); check(!closing)
        selector?.let { release(it); detach(it.view) }; selector = null; radar?.stop()
        editor?.let { release(it); detach(it.view) }
        val value = HukoriImageEditor(this)
        editor = value; own(value, { value.isRetired }, value::whenJobsFinished)
        if (image != null) { value.startFrozen(image); show(value.view) }
        else if (live) { value.startLive(windows.width, windows.height); show(value.view) }
        else scope.launch {
            try {
                windows.excluded { access.capture(windows.width, windows.height) }.use { captured ->
                    ensureActive(); check(!closing && editor === value)
                    value.startFrozen(captured); show(value.view)
                }
            } catch (cancelled: CancellationException) { if (!closing) fail(cancelled) }
            catch (error: Throwable) { fail(error) }
        }
    }
    override fun dismissEditor() {
        checkUi()
        editor?.let { release(it); detach(it.view) }; editor = null
        content?.let { show(it.view) } ?: cancel()
    }
    override fun confirmFreeze(confirmed: () -> Unit) {
        checkUi(); if (closing) return
        val generation = ++freezeDialogGeneration
        val previous = freezeDialog
        freezeDialog = null
        release(previous)
        var dismissed = false
        val dialog = HukoriToolDialog.confirm(context, overlays, "冻结截图", "冻结当前屏幕后继续编辑，已有笔画会保留。", "冻结", "取消",
            dismissed = {
                dismissed = true
                if (freezeDialogGeneration == generation) freezeDialog = null
            }) {
            if (!closing && freezeDialogGeneration == generation) confirmed()
        }
        if (!dismissed && !closing && freezeDialogGeneration == generation) freezeDialog = dialog
        else release(dialog)
    }
    override suspend fun capture(view: View): ManagedBitmap {
        checkUi(); check(!closing && view.isAttachedToWindow)
        val location = IntArray(2); view.getLocationOnScreen(location)
        val width = view.width; val height = view.height
        return windows.excluded {
            access.capture(windows.width, windows.height).use { screen ->
                var cropped: ManagedBitmap? = null
                try {
                    withContext(worker.io) {
                        cropped = ManagedBitmap.from(requireNotNull(screen.requireBitmap().cropByRect(
                            Rect(location[0], location[1], location[0] + width, location[1] + height))))
                    }
                    check(!closing && view.width == width && view.height == height) { "画布尺寸已变化" }
                    requireNotNull(cropped).also { cropped = null }
                } finally { cropped?.close() }
            }
        }
    }
    override suspend fun freeze(canvas: View) = capture(canvas)
    override suspend fun nodes(): ScreenSnapshot {
        // Surface-only hiding does not remove accessibility occlusion. Keep the
        // real windows invisible until the event-backed snapshot has been copied.
        val snapshot = windows.external { access.nodes() }
        if (!closing) access.windowsRestored()
        return snapshot
    }
    override suspend fun preferences(): JSONObject = worker.preferences()
    override fun savePreferences(values: Map<String, Any>) {
        if (closing) return
        scope.launch { values.forEach { (key, value) -> worker.call("setPreference", JSONObject().put("key", key).put("value", value)) } }
    }
    private fun workerChanged(topic: String) {
        if (closing) return
        if (topic == "preferences") {
            if (preferenceRead?.isActive == true) { preferenceAgain = true; return }
            preferenceRead = scope.launch {
                try {
                    preferences = worker.preferences()
                    if (!closing) { content?.refreshPreferences(); pins.forEach { it.refreshTheme() }; notifyObservers(topic) }
                } finally {
                    preferenceRead = null
                    if (preferenceAgain && !closing) { preferenceAgain = false; workerChanged(topic) }
                }
            }
        } else notifyObservers(topic)
    }
    private fun notifyObservers(topic: String) { observers[topic]?.toList()?.forEach { safely(it) } }
    override fun observeTools(topic: String, changed: () -> Unit): AutoCloseable {
        checkUi(); check(!closing && topic in setOf("pins", "preferences"))
        val set = observers.getOrPut(topic) { LinkedHashSet() }
        check(set.size < 32); set.add(changed)
        return AutoCloseable { checkUi(); set.remove(changed) }
    }
    override suspend fun export(operation: String, image: ManagedBitmap, scene: HukoriEditorScene, deleteAfterMinutes: Int): JSONObject =
        worker.sendImage(operation, image, JSONObject().put("deleteAfterMinutes", deleteAfterMinutes), scene).put("operation", operation)
    override suspend fun share(image: JSONObject, forceChooser: Boolean) = launch("shareImage", image = image, forceChooser = forceChooser)
    override suspend fun launchImage(image: JSONObject, forceChooser: Boolean) = share(image, forceChooser)
    override suspend fun launch(kind: String, text: String, image: JSONObject?, forceChooser: Boolean, engine: SearchEngine?): Boolean =
        HukoriToolLaunch(this, access).launch(kind, text, image, forceChooser, engine)
    override suspend fun previewLink(url: String): Drawable? = HukoriToolLaunch(this, access).preview(url)
    override fun settings(section: String) {
        if (closing) return
        safely {
            release(settingsPanel)
            lateinit var panel: HukoriToolSettings
            panel = HukoriToolSettings(this, section) {
                if (settingsPanel === panel) settingsPanel = null
                scheduleAdvance()
            }
            settingsPanel = panel
            components.add(Component(panel) { panel.isRetired })
            panel.start()
        }
    }
    override suspend fun pin(pin: JSONObject, onScreen: Boolean): JSONObject {
        checkUi(); check(!closing)
        val item = if (pin.has("type")) pin else worker.call("addImagePin", JSONObject().put("imageId", pin.getString("imageId")))
        if (!onScreen) { openPool(); return item }
        require(pins.size < 8) { "钉图数量超过会话预算" }
        val value = HukoriPicturePin(this)
        pins.add(value); own(value, { value.isRetired }, value::whenJobsFinished)
        try {
            if (item.getString("type") == "IMAGE") worker.image("loadImage", JSONObject().put("imageId", item.getString("imageId"))).use { value.image(it) }
            else value.text(item.getString("text"))
            currentCoroutineContext().ensureActive(); check(!closing)
            value.show()
        } catch (error: Throwable) { release(value); pins.remove(value); throw error }
        return item
    }
    override fun pinClosed(pin: HukoriPicturePin) { pins.remove(pin); scheduleAdvance() }
    override fun openPool(side: String?) {
        if (closing || pool != null) return
        safely {
            val value = HukoriPinPool(this, side)
            pool = value; own(value, { value.isRetired }, value::whenJobsFinished)
            show(value.view); value.start()
        }
    }
    override fun poolClosed(pool: HukoriPinPool) {
        if (this.pool !== pool) return
        this.pool = null
        // A drag retains this view until its real end callback even after logical close.
        scheduleAdvance()
    }
    override fun tokenize(text: String?, image: ManagedBitmap?) {
        if (!closing) safely { content(image, HukoriCopyData(text, ""), selection ?: Rect()) }
    }
    override suspend fun sharePin(pin: JSONObject, target: ComponentName?): Boolean = windows.external { worker.launch(context,
        JSONObject().put("kind", if (pin.getString("type") == "IMAGE") "shareImage" else "shareText")
            .put("text", pin.optString("text")).apply {
                if (pin.has("imageId")) put("imageId", pin.getString("imageId"))
                target?.let { put("package", it.packageName); put("activity", it.className) }
            }) }
    override suspend fun shareTargets(pin: JSONObject): HukoriPinShareTargets = HukoriToolLaunch(this, access).shareTargets(pin)
    override suspend fun pastePin(pin: JSONObject, packageName: String): Boolean {
        check(pin.getString("type") == "TEXT") { "当前目标仅支持粘贴文字" }
        return windows.external { access.input(JSONObject().put("package", packageName).put("text", pin.getString("text"))).getBoolean("accepted") }
    }
    override suspend fun canNotify(): Boolean = worker.call("notificationState").getBoolean("enabled")
    override suspend fun notifyImage(image: ManagedBitmap): Boolean = worker.sendImage("notifyImage", image).getBoolean("posted")
    override suspend fun dragClip(text: String?, image: ManagedBitmap?): ClipData = if (image == null) ClipData.newPlainText("应弦", text.orEmpty())
        else worker.sendImage("exportImage", image).let { ClipData("应弦图片", arrayOf("image/png"), ClipData.Item(android.net.Uri.parse(it.getString("uri")))) }
    override suspend fun startDrag(source: View, clip: ClipData, ended: (Boolean) -> Unit): Boolean = requireNotNull(drag).start(source, clip, ended)
    override fun cancelDrag() { drag?.cancel() }
    override fun panelDragging(dragging: Boolean) {
        primaryDragging = dragging
        if (::root.isInitialized) root.visibility = if (dragging) View.INVISIBLE else View.VISIBLE
        scheduleAdvance()
    }
    override fun linkPress(x: Float, y: Float) = radar?.press(x, y) == true
    override fun linkRelease(x: Float, y: Float) = radar?.release(x, y) == true
    override fun linkCancelPress() { radar?.cancelPress() }
    override fun stopLinks() { radar?.stop() }
    override fun notice(message: String) = error(message)
    override fun error(message: String) {
        if (closing || !::noticeRoot.isInitialized) return
        try {
            noticeVisible = true
            reconcileWindows()
            val value = toast ?: InspireOverlayToast(noticeRoot).also { toast = it }
            value.show(message.take(2048))
            ui.removeCallbacks(noticeEnd); check(ui.postDelayed(noticeEnd, 2600))
        } catch (error: Throwable) { report(error) }
    }
    private fun clearNotice() {
        ui.removeCallbacks(noticeEnd); toast?.hide(true)
        noticeVisible = false
        safely { reconcileWindows() }
    }
    private fun overlayChanged() {
        if (closing) { scheduleAdvance(); return }
        safely { reconcileWindows() }
    }
    override fun finished(result: JSONObject) = finish(result.put("status", "success"))
    override fun cancel() = finish(JSONObject().put("status", "cancelled").put("operation", "cancel"))
    private fun finish(result: JSONObject) {
        checkUi(); if (closing) return
        if (!resultSent) { resultSent = true; emit("FINISHED", result) }
        clearPrimary()
        if (pool != null) pool?.let { show(it.view) }
        advance()
    }
    fun peerDied() { access.peerDied(); close() }
    fun fail(error: Throwable) {
        if (Looper.myLooper() !== ui.looper) { if (!ui.post { fail(error) }) report(error); return }
        report(error)
        if (!closing) emit("FAILED", JSONObject().put("status", "failed").put("message", error.message.orEmpty().take(2048)))
        close()
    }
    val isRetired: Boolean get() = retired
    override fun close() {
        if (Looper.myLooper() !== ui.looper) { if (!ui.post { close() }) report(IllegalStateException("无法退出工具窗口线程")); return }
        if (retired) return
        closing = true; ui.removeCallbacks(timeout); ui.removeCallbacks(noticeEnd)
        val cleanup = com.hewei.hukori.screentools.lifecycle.HukoriCleanup()
        cleanup.attempt { job.cancel() }
        cleanup.attempt { access.close() }
        cleanup.attempt { client.close() }
        cleanup.attempt { worker.retryReleases() }
        release(settingsPanel)
        freezeDialogGeneration++
        release(freezeDialog); freezeDialog = null
        release(radar); release(drag)
        components.toList().forEach { release(it.owner) }
        releasing.toList().forEach(::release)
        release(overlayValue)
        cleanup.attempt { toast?.hide(true) }
        try { cleanup.finish() } catch (error: Throwable) { report(error) }
        advance()
    }
    private fun advance() {
        checkUi(); if (retired || draining) return
        draining = true
        try {
            // Transient removal failures while a real operation held a surface can
            // settle on that operation's completion event. No self-retry is scheduled.
            if (windowsValue?.canChangeWindows == true) releasing.toList().forEach(::release)
            var restorePrimary = false
            components.removeAll { value ->
                if (value.done() && value.owner !in releasing) {
                    when (val item = value.owner) {
                        is HukoriPinPool -> {
                            if (primary === item.view) restorePrimary = true
                            detach(item.view)
                        }
                    }
                    true
                } else false
            }
            if (!closing && restorePrimary && primary == null) {
                (pool?.view ?: editor?.view ?: content?.view ?: selector?.view)?.let(::show)
            }
            if (!closing) safely { reconcileWindows() }
            if (!closing && started && resultSent && pins.isEmpty() && pool == null && editor == null && content == null && selector == null &&
                settingsPanel == null && components.isEmpty() && !primaryDragging) {
                draining = false; close(); return
            }
            if (!closing) return
            // The drag source and surfaces must outlive real platform completion.
            if (drag?.isRetired != false && access.isRetired && components.isEmpty() && releasing.isEmpty() && job.isCompleted) {
                if (windowsValue != null) release(windowsValue)
                else if (!bareLeaseClosed) try { lease.close(); bareLeaseClosed = true } catch (error: Throwable) { report(error) }
            }
            if ((windowsValue?.isRetired ?: bareLeaseClosed) && client.isRetired && access.isRetired &&
                drag?.isRetired != false && job.isCompleted && components.isEmpty() && releasing.isEmpty() && !worker.hasFailedReleases) {
                observers.clear(); pins.clear(); primary = null
                selector = null; content = null; editor = null; pool = null; settingsPanel = null
                radar = null; drag = null; toast = null
                retired = true
                emit("RETIRED", JSONObject().put("status", "retired")); onRetired()
            }
        } finally { draining = false }
    }
    private fun FrameLayout.childrenSnapshot() = List(childCount) { getChildAt(it) }
}
