package com.hewei.hukori.validation

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Bundle
import android.view.Choreographer
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.MainActivity
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text

/** Only this isolated package and its own library. The fixture cannot record or inject gestures. */
class GestureUiInstrumentation : Instrumentation() {
    companion object { const val PACKAGE = "com.hewei.hukori.gestureshewei.editorcheck" }
    private var fontScale = 1f
    private var storageOnly = false
    private var imeOnly = false
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        storageOnly = arguments?.getString("storageOnly") == "true"
        imeOnly = arguments?.getString("imeOnly") == "true"
        require(!(storageOnly && imeOnly))
        fontScale = arguments?.getString("fontScale")?.toFloat() ?: 1f
        require(fontScale in setOf(1f, 1.6f))
        start()
    }
    override fun callApplicationOnCreate(app: Application) {
        check(app.packageName == PACKAGE)
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            runCatching { File(app.getExternalFilesDir(null), "gesture-ui-uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
        super.callApplicationOnCreate(app)
    }
    override fun newActivity(loader: ClassLoader, name: String, intent: Intent): Activity =
        super.newActivity(loader, name, intent).also {
            check(targetContext.packageName == PACKAGE)
            it.applyOverrideConfiguration(Configuration().apply { this.fontScale = this@GestureUiInstrumentation.fontScale })
        }
    override fun onStart() {
        check(targetContext.packageName == PACKAGE)
        if (storageOnly) { GestureStorageDeviceChecks.run(this); return }
        val app = targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val vm = HukoriViewModel(app)
        val directory = File(app.getExternalFilesDir(null), "gesture-ui-${System.currentTimeMillis()}").apply { mkdirs() }
        val results = JSONArray()
        var activity: MainActivity? = null
        var installContent: (() -> Unit)? = null
        val lifecycle = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(value: Activity) {
                if (value is MainActivity && value !== activity) { activity = value; installContent?.invoke() }
            }
            override fun onActivityCreated(value: Activity, state: Bundle?) {}
            override fun onActivityStarted(value: Activity) {}
            override fun onActivityPaused(value: Activity) {}
            override fun onActivityStopped(value: Activity) {}
            override fun onActivitySaveInstanceState(value: Activity, state: Bundle) {}
            override fun onActivityDestroyed(value: Activity) {}
        }
        var edit by mutableStateOf<NodeEditSession?>(null)
        var theme by mutableStateOf("LIGHT")
        var library by mutableStateOf(false)
        var detail by mutableStateOf<String?>(null)
        val rule = RuleDefinition(id = "gesture-ui-${UUID.randomUUID()}", name = "手势界面验证", enabled = false,
            automatic = false, hook = null, actions = emptyList())
        var parent: CommandEditSession? = null
        val resources = mutableListOf<GestureResource>()
        fun ui(block: () -> Unit) {
            var failure: Throwable? = null
            runOnMainSync { try { block() } catch (t: Throwable) { failure = t } }
            failure?.let { throw it }
        }
        fun frames(count: Int = 48, atLeastMs: Long = 0) {
            val done = CountDownLatch(1)
            val started = android.os.SystemClock.uptimeMillis()
            var left = count
            val callback = object : Choreographer.FrameCallback {
                override fun doFrame(time: Long) {
                    if (--left <= 0 && android.os.SystemClock.uptimeMillis() - started >= atLeastMs) done.countDown()
                    else Choreographer.getInstance().postFrameCallback(this)
                }
            }
            ui { Choreographer.getInstance().postFrameCallback(callback) }
            try { check(done.await(10, TimeUnit.SECONDS)) { "Frame wait timed out" } }
            finally { ui { Choreographer.getInstance().removeFrameCallback(callback) } }
            waitForIdleSync()
        }
        fun nodes(includeClipped: Boolean = false): List<SemanticsNode> {
            fun owner(view: android.view.View): SemanticsOwner? {
                if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView")
                    return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if (view is android.view.ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { found -> return found } }
                return null
            }
            return WindowInspector.getGlobalWindowViews().filter { it.isShown }.flatMap {
                // Each modal has its own window; keep only these owned test windows awake.
                it.keepScreenOn = true
                owner(it)?.getAllSemanticsNodes(false).orEmpty()
            }.filter { includeClipped || (it.boundsInWindow.width > 0 && it.boundsInWindow.height > 0) }
                .filter { node -> generateSequence(node.parent) { it.parent }.none { it.config.isClearingSemantics } }
        }
        fun dumpFailureWindows() {
            runCatching {
                ui {
                    File(directory, "failure-display-state.json").writeText(JSONObject()
                        .put("interactive", app.getSystemService(android.os.PowerManager::class.java).isInteractive)
                        .put("keyguardLocked", app.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked)
                        .toString(2))
                    val lines = mutableListOf<String>()
                    fun visit(view: android.view.View, depth: Int) {
                        lines += "${"  ".repeat(depth)}${view.javaClass.name} shown=${view.isShown} visibility=${view.visibility} size=${view.width}x${view.height} focus=${view.hasWindowFocus()} alpha=${view.alpha}"
                        if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView") {
                            val owner = view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                            lines += owner.getAllSemanticsNodes(false).map { "raw ${it.id} ${it.boundsInWindow} ${it.config}" }
                        }
                        if (view is android.view.ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it), depth + 1) }
                    }
                    WindowInspector.getGlobalWindowViews().forEach { visit(it, 0) }
                    File(directory, "failure-windows.txt").writeText(lines.joinToString("\n"))
                }
            }.onFailure { File(directory, "failure-window-dump-error.txt").writeText(it.stackTraceToString()) }
            runCatching {
                File(directory, "failure-foreground.txt").writeText(uiAutomation.rootInActiveWindow?.packageName?.toString().orEmpty())
                val bitmap = requireNotNull(uiAutomation.takeScreenshot())
                try { File(directory, "failure-screen.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                finally { bitmap.recycle() }
            }.onFailure { File(directory, "failure-screenshot-error.txt").writeText(it.stackTraceToString()) }
        }
        fun matches(node: SemanticsNode, value: String) =
            node.config.getOrElse(SemanticsProperties.TestTag) { "" } == value ||
                node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == value } ||
                value in node.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }
        fun click(value: String) {
            ui {
                val target = nodes().filter { matches(it, value) }.asSequence().flatMap { generateSequence(it) { n -> n.parent } }
                    .firstOrNull { it.config.contains(SemanticsActions.OnClick) && !it.config.contains(SemanticsProperties.Disabled) }
                    ?: error("Missing enabled click: $value")
                check(target.config[SemanticsActions.OnClick].action!!.invoke())
            }
            frames()
        }
        fun setText(old: String, value: String) {
            ui {
                val field = nodes().first { it.config.getOrElse(SemanticsProperties.EditableText) { AnnotatedString("") }.text == old &&
                    it.config.contains(SemanticsActions.SetText) }
                check(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value)))
            }
            frames()
        }
        fun capture(id: String, requireSave: Boolean = false) {
            ui {
                check(app.getSystemService(android.os.PowerManager::class.java).isInteractive) { "Screen is off: $id" }
                check(!app.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) { "Screen is locked: $id" }
                check(WindowInspector.getGlobalWindowViews().any { it.isShown && it.hasWindowFocus() }) { "Owned UI has no focused window: $id" }
                val visible = nodes()
                check(visible.isNotEmpty())
                if (requireSave) check(visible.any { matches(it, "node_config_save") }) { "Missing save: $id" }
                val layouts = mutableListOf<TextLayoutResult>()
                visible.forEach { it.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts) }
                check(layouts.isNotEmpty() && layouts.all { kotlin.math.abs(it.layoutInput.density.fontScale - fontScale) < .01f }) {
                    "Wrong actual text font scale: ${layouts.map { it.layoutInput.density.fontScale }.toSet()} / $fontScale"
                }
                if (id.startsWith(GestureCapabilities.STOP + "-") || id.startsWith(GestureCapabilities.TOGGLE + "-")) {
                    val labels = layouts.filter { it.layoutInput.text.text == "会话 ID" }
                    fun layoutEvidence(values: List<TextLayoutResult>) = JSONArray(values.map { layout ->
                        JSONObject().put("text", layout.layoutInput.text.text)
                            .put("width", layout.size.width).put("height", layout.size.height)
                            .put("paragraphWidth", layout.multiParagraph.width).put("paragraphHeight", layout.multiParagraph.height)
                            .put("overflowWidth", layout.didOverflowWidth).put("overflowHeight", layout.didOverflowHeight)
                            .put("exceededMaxLines", layout.multiParagraph.didExceedMaxLines)
                            .put("lines", JSONArray((0 until layout.lineCount).map { line ->
                                JSONObject().put("end", layout.getLineEnd(line)).put("visibleEnd", layout.getLineEnd(line, true))
                                    .put("top", layout.getLineTop(line)).put("bottom", layout.getLineBottom(line))
                                    .put("left", layout.getLineLeft(line)).put("right", layout.getLineRight(line))
                                    .put("ellipsized", layout.isLineEllipsized(line))
                            }))
                    })
                    val descriptions = layouts.filter { "会话 ID 留空" in it.layoutInput.text.text }
                    File(directory, "$id-text-layout.json").writeText(JSONObject()
                        .put("fontScale", fontScale).put("labels", layoutEvidence(labels))
                        .put("descriptions", layoutEvidence(descriptions))
                        .put("allTexts", JSONArray(layouts.map { it.layoutInput.text.text })).toString(2))
                    fun readable(values: List<TextLayoutResult>): Boolean = values.isNotEmpty() && values.all { layout ->
                        // Plain String semantics rebuilds MultiParagraph at the parent's max width,
                        // while size remains the measured Text size (Compose foundation 1.12.1).
                        // Inspect glyph-line extents and actual clipping instead of paragraph width.
                        val text = layout.layoutInput.text.text
                        val textNodes = visible.filter { node ->
                            node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == text }
                        }
                        val lines = 0 until layout.lineCount
                        !layout.multiParagraph.didExceedMaxLines && layout.lineCount > 0 &&
                            layout.getLineEnd(layout.lineCount - 1) == text.length &&
                            lines.all { line ->
                                !layout.isLineEllipsized(line) && layout.getLineLeft(line) >= -1f &&
                                    layout.getLineRight(line) <= layout.size.width + 1f &&
                                    layout.getLineTop(line) >= -1f && layout.getLineBottom(line) <= layout.size.height + 1f
                            } && textNodes.isNotEmpty() && textNodes.all { node ->
                                node.boundsInWindow.width >= node.size.width - 1f &&
                                    node.boundsInWindow.height >= node.size.height - 1f &&
                                    node.size.width >= layout.size.width && node.size.height >= layout.size.height
                            }
                    }
                    check(readable(labels)) { "Session label is missing/clipped: $id" }
                    check(readable(descriptions)) { "Blank-session explanation is missing/clipped: $id" }
                    results.put(JSONObject().put("id", "$id-session-label").put("status", "passed")
                        .put("label", "会话 ID").put("blankMeaningReadable", true).put("fontScale", fontScale))
                }
                File(directory, "$id-semantics.txt").writeText(visible.joinToString("\n") { "${it.boundsInWindow} ${it.config}" })
                results.put(JSONObject().put("id", id).put("theme", theme).put("fontScale", fontScale)
                    .put("actualTextScales", JSONArray(layouts.map { it.layoutInput.density.fontScale }.distinct())))
            }
            val bitmap = requireNotNull(uiAutomation.takeScreenshot())
            try { File(directory, "$id.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
            finally { bitmap.recycle() }
        }
        fun clickBounds(value: String): android.graphics.Rect {
            fun find(node: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? {
                if (node == null) return null
                if (node.isVisibleToUser && (node.text?.toString() == value || node.contentDescription?.toString() == value)) return node
                repeat(node.childCount) { find(node.getChild(it))?.let { found -> return found } }
                return null
            }
            if (android.os.Build.VERSION.SDK_INT >= 34) uiAutomation.clearCache()
            else uiAutomation.serviceInfo = uiAutomation.serviceInfo
            val root = requireNotNull(uiAutomation.rootInActiveWindow)
            check(root.packageName?.toString() == PACKAGE) { "Touch target is outside the owned package" }
            var node = requireNotNull(find(root)) { "Missing physical touch target: $value" }
            while (!node.isClickable) node = requireNotNull(node.parent) { "No clickable ancestor: $value" }
            return android.graphics.Rect().also { node.getBoundsInScreen(it) }
        }
        fun pressTraceSwitch(session: NodeEditSession, checked: Boolean) {
            fun traceValue() = (session.value.node!!.configuration["showTrace"] as? JsonPrimitive)?.content == "true"
            check(traceValue() == checked)
            val rect = clickBounds("显示录制轨迹")
            var density = 1f
            ui { density = activity!!.resources.displayMetrics.density }
            check(rect.height() >= 48f * density - 1f) { "Switch hit target is shorter than 48dp: $rect" }
            val id = "trace-press-$theme-$checked"
            fun screenshot(stage: String): Bitmap {
                val bitmap = requireNotNull(uiAutomation.takeScreenshot())
                try {
                    check(rect.left >= 0 && rect.top >= 0 && rect.right <= bitmap.width && rect.bottom <= bitmap.height)
                    File(directory, "$id-$stage.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    return bitmap
                } catch (error: Throwable) { bitmap.recycle(); throw error }
            }
            var down = android.os.SystemClock.uptimeMillis()
            fun send(action: Int) {
                // Standard instrumentation input is confined to this visible owned dialog.
                val event = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action,
                    rect.left + rect.width() * .3f, rect.exactCenterY(), 0).apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                try { check(uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
            results.put(GesturePressSampler.observe(this, directory, id, rect) { send(it) })
            frames()
            check(traceValue() == checked) { "Feedback sampling changed the draft" }
            val before = screenshot("before")
            down = android.os.SystemClock.uptimeMillis()
            var pressed: Bitmap? = null
            try {
                try {
                    send(android.view.MotionEvent.ACTION_DOWN)
                    // Retain an early frame separately. Six frames alone depend on refresh rate
                    // and can precede a scroll container's tap delay / Miuix's .2s press spring.
                    frames(6)
                    val earlyAt = android.os.SystemClock.uptimeMillis() - down
                    screenshot("early").recycle()
                    frames(1, atLeastMs = android.view.ViewConfiguration.getTapTimeout().toLong() + 200)
                    val heldAt = android.os.SystemClock.uptimeMillis() - down
                    pressed = screenshot("down")
                    File(directory, "$id-target.json").writeText(JSONObject()
                        .put("boundsPx", rect.toShortString()).put("density", density)
                        .put("earlySampleMs", earlyAt).put("heldSampleMs", heldAt)
                        .put("tapTimeoutMs", android.view.ViewConfiguration.getTapTimeout()).toString(2))
                    check(traceValue() == checked) { "Press committed before release" }
                } finally { send(android.view.MotionEvent.ACTION_CANCEL) }
                frames()
                screenshot("cancel").recycle()
                check(traceValue() == checked) { "Cancelled press changed the draft" }
                fun changed(x: Int, y: Int): Boolean {
                    val a = before.getPixel(x, y); val b = pressed!!.getPixel(x, y)
                    return listOf(16, 8, 0).any { shift -> kotlin.math.abs((a shr shift and 255) - (b shr shift and 255)) > 8 }
                }
                var innerChanged = 0
                for (y in rect.top + rect.height() / 4 until rect.bottom - rect.height() / 4 step 3)
                    for (x in rect.left + rect.width() / 5 until rect.right - rect.width() / 5 step 3)
                        if (changed(x, y)) innerChanged++
                var cornerChanged = 0
                for (x in listOf(rect.left + 1, rect.right - 2))
                    for (y in listOf(rect.top + 1, rect.bottom - 2)) if (changed(x, y)) cornerChanged++
                check(innerChanged > 0) { "No visible press feedback inside the switch row" }
                check(cornerChanged == 0) { "Press painted outside rounded row corners" }
                results.put(JSONObject().put("id", id).put("boundsPx", rect.toShortString())
                    .put("heightDp", rect.height() / density).put("innerChangedPixels", innerChanged)
                    .put("cornerChangedPixels", cornerChanged).put("cancelPreservedDraft", true))
            } finally { before.recycle(); pressed?.recycle() }
            // A real down/up must toggle exactly once; cancellation above must not toggle.
            down = android.os.SystemClock.uptimeMillis()
            var released = false
            try {
                send(android.view.MotionEvent.ACTION_DOWN)
                frames(2)
                send(android.view.MotionEvent.ACTION_UP)
                released = true
            } finally { if (!released) send(android.view.MotionEvent.ACTION_CANCEL) }
            frames()
            check(traceValue() != checked) { "Released tap did not toggle the draft exactly once" }
            check(parent!!.working.value.actions.isEmpty() && repo.getRule(rule.id).actions.isEmpty())
        }
        fun pressLibraryIcon(label: String, dialog: Boolean = true) {
            val rect = clickBounds(label)
            val density = activity!!.resources.displayMetrics.density
            check(rect.width() >= 48f * density - 1 && rect.height() >= 48f * density - 1) {
                "Icon hit target is smaller than 48dp: $label / $rect"
            }
            val unchanged = repo.gestures()
            fun dialogCount(): Int {
                var count = 0
                ui {
                    val all = nodes()
                    val bodies = all.filter { it.config.contains(FormDialogContent) }
                    // ConfirmDialog uses the shared Overlay host, while rename/new use
                    // WindowDialog. Both expose the same actual form-content marker.
                    count = all.count { node ->
                        node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == label } &&
                            generateSequence(node) { it.parent }.any { ancestor ->
                                ancestor.config.contains(SemanticsProperties.IsDialog) || bodies.any { body ->
                                    generateSequence(body) { it.parent }.any { it.id == ancestor.id }
                                }
                            }
                    }
                    if (count > 0) check(all.any { node -> matches(node, "取消") &&
                        generateSequence(node) { it.parent }.any { it.config.contains(SemanticsActions.OnClick) } }) {
                        "Dialog has no reachable cancellation action: $label"
                    }
                }
                return count
            }
            check(dialogCount() == 0)
            val id = "icon-$label-$theme"
            fun screenshot(stage: String): Bitmap = requireNotNull(uiAutomation.takeScreenshot()).also { bitmap ->
                try { File(directory, "$id-$stage.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                catch (t: Throwable) { bitmap.recycle(); throw t }
            }
            var downTime = android.os.SystemClock.uptimeMillis()
            var contact = false
            fun send(action: Int, y: Float = rect.exactCenterY()) {
                check(uiAutomation.rootInActiveWindow?.packageName?.toString() == PACKAGE) { "Owned UI lost focus" }
                val event = android.view.MotionEvent.obtain(downTime, android.os.SystemClock.uptimeMillis(), action,
                    rect.exactCenterX(), y, 0).apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                try {
                    // Instrumentation enforces injection into this test's target application.
                    if (action == android.view.MotionEvent.ACTION_DOWN) contact = true
                    sendPointerSync(event)
                    contact = action != android.view.MotionEvent.ACTION_UP && action != android.view.MotionEvent.ACTION_CANCEL
                } finally { event.recycle() }
            }
            results.put(GesturePressSampler.observe(this, directory, id, rect) { send(it) })
            frames()
            check(dialogCount() == 0 && repo.gestures() == unchanged) { "Feedback sampling activated icon: $label" }
            val before = screenshot("before")
            downTime = android.os.SystemClock.uptimeMillis()
            var pressed: Bitmap? = null
            try {
                send(android.view.MotionEvent.ACTION_DOWN); frames(6)
                val earlyAt = android.os.SystemClock.uptimeMillis() - downTime
                screenshot("early").recycle()
                frames(1, atLeastMs = android.view.ViewConfiguration.getTapTimeout().toLong() + 200)
                val heldAt = android.os.SystemClock.uptimeMillis() - downTime
                val pressedBitmap = screenshot("down")
                File(directory, "$id-target.json").writeText(JSONObject()
                    .put("boundsPx", rect.toShortString()).put("density", density)
                    .put("earlySampleMs", earlyAt).put("heldSampleMs", heldAt)
                    .put("tapTimeoutMs", android.view.ViewConfiguration.getTapTimeout()).toString(2))
                pressed = pressedBitmap
                check(dialogCount() == 0) { "Icon activated on press: $label" }
                send(android.view.MotionEvent.ACTION_CANCEL); frames()
                screenshot("cancel").recycle()
                check(dialogCount() == 0 && repo.gestures() == unchanged) { "Icon cancel changed state: $label" }
                var changed = 0
                for (y in rect.top + rect.height() / 4 until rect.bottom - rect.height() / 4 step 2)
                    for (x in rect.left + rect.width() / 4 until rect.right - rect.width() / 4 step 2) {
                        val a = before.getPixel(x, y); val b = pressedBitmap.getPixel(x, y)
                        if (listOf(16, 8, 0).any { shift -> kotlin.math.abs((a shr shift and 255) - (b shr shift and 255)) > 8 }) changed++
                    }
                check(changed > 0) { "Icon has no visible press feedback: $label" }
                downTime = android.os.SystemClock.uptimeMillis()
                val outsideY = (rect.bottom + 48f * density).coerceAtMost(before.height - 2f)
                check(outsideY > rect.bottom + 16f * density) { "No owned drag-out area for icon" }
                send(android.view.MotionEvent.ACTION_DOWN)
                send(android.view.MotionEvent.ACTION_MOVE, outsideY); frames(6)
                send(android.view.MotionEvent.ACTION_UP, outsideY); frames()
                screenshot("drag-cancel").recycle()
                check(dialogCount() == 0 && repo.gestures() == unchanged) { "Dragging out activated icon: $label" }
                downTime = android.os.SystemClock.uptimeMillis()
                send(android.view.MotionEvent.ACTION_DOWN); frames(2)
                send(android.view.MotionEvent.ACTION_UP); frames()
                if (dialog) {
                    check(dialogCount() == 1) { "Expected one dialog after icon release: $label" }
                    capture("$id-open")
                    click("取消")
                    check(dialogCount() == 0)
                }
                check(repo.gestures() == unchanged) { "Icon fixture changed library data: $label" }
                results.put(JSONObject().put("id", id).put("boundsPx", rect.toShortString())
                    .put("widthDp", rect.width() / density).put("heightDp", rect.height() / density)
                    .put("pressChangedPixels", changed).put("cancelPreservedData", true)
                    .put("dragOutPreservedData", true).put("releaseOpenedOneDialog", dialog))
            } finally {
                try { if (contact) send(android.view.MotionEvent.ACTION_CANCEL) }
                finally { before.recycle(); pressed?.recycle() }
            }
        }
        fun playbackWarningFrames(session: NodeEditSession) {
            val warning = "坐标适配不能保证目标界面布局相同，可能点到其他位置。请只在确定安全的界面使用。"
            fun sample(): JSONObject {
                val all = nodes(includeClipped = true)
                val following = all.single { node -> node.config.getOrElse(SemanticsProperties.Text) { emptyList() }
                    .any { it.text.startsWith("默认引用上一步保存结果的手势 ID") } }
                val selector = generateSequence(all.first { matches(it, "屏幕适配") }) { it.parent }
                    .first { it.config.contains(SemanticsActions.OnClick) }
                // Compose 1.12.1 localToRoot may return RectManager's cached offset.
                // Walk the public layout coordinates instead; keep unclipped geometry
                // so large-font content beyond the viewport is still measurable.
                val followingBounds = following.layoutInfo.coordinates.boundsInWindow(clipBounds = false)
                val selectorBounds = selector.layoutInfo.coordinates.boundsInWindow(clipBounds = false)
                return JSONObject().put("atNs", android.os.SystemClock.elapsedRealtimeNanos())
                    .put("followingTop", followingBounds.top).put("selectorBottom", selectorBounds.bottom)
                    .put("cachedRootTop", following.positionInRoot.y)
                    .put("warningPresent", all.any { matches(it, warning) })
            }
            fun setFit(value: String) {
                val fragment = session.value
                session.update(fragment.copy(node = fragment.node!!.copy(configuration = fragment.node!!.configuration + ("fit" to JsonPrimitive(value)))))
            }
            fun record(name: String, reverseBefore: Double? = null, value: String): List<JSONObject> {
                val collected = mutableListOf<JSONObject>()
                lateinit var decor: android.view.View
                var failure: Throwable? = null
                var reversal: JSONObject? = null
                val listener = android.view.ViewTreeObserver.OnPreDrawListener {
                    try {
                        if (collected.size < 160) {
                            val frame = sample()
                            collected += frame
                            val top = frame.getDouble("followingTop")
                            val base = collected.first().getDouble("followingTop")
                            if (reverseBefore != null && reversal == null && top > base + 1 && top < reverseBefore - 1) {
                                // Change the target in an actual intermediate pre-draw.
                                // frames() finishes with waitForIdleSync(), so using it
                                // before this update would silently wait for full expansion.
                                reversal = JSONObject().put("atNs", frame.getLong("atNs"))
                                    .put("followingTop", top).put("closedTop", base).put("openTop", reverseBefore)
                                setFit("ORIGINAL")
                            }
                        }
                    } catch (error: Throwable) { if (failure == null) failure = error }
                    true
                }
                ui {
                    // WindowDialog renders in its own view root; the obscured Activity
                    // need not draw when only the dialog is animating.
                    decor = WindowInspector.getGlobalWindowViews().single { it.isShown && it.hasWindowFocus() }
                    collected += sample()
                    decor.viewTreeObserver.addOnPreDrawListener(listener)
                }
                try {
                    ui { setFit(value) }
                    frames(72)
                    ui { collected += sample() }
                } finally {
                    ui { if (decor.viewTreeObserver.isAlive) decor.viewTreeObserver.removeOnPreDrawListener(listener) }
                    File(directory, "playback-warning-$theme-$name-frames.json").writeText(JSONObject()
                        .put("fontScale", fontScale).put("mode", name).put("frames", JSONArray(collected))
                        .put("reversalCommand", reversal ?: JSONObject.NULL).toString(2))
                }
                failure?.let { throw it }
                if (reverseBefore != null) check(reversal != null) { "No actual intermediate frame was reversed" }
                check(collected.size >= 4) { "Insufficient actual pre-draw frames: $name" }
                return collected
            }
            val expanded = record("expand", value = "SCALE")
            val base = expanded.first().getDouble("followingTop")
            val open = expanded.last().getDouble("followingTop")
            check(!expanded.first().getBoolean("warningPresent") && expanded.last().getBoolean("warningPresent"))
            check(open - base > 12f * activity!!.resources.displayMetrics.density) { "Warning did not expand the form" }
            check(expanded.count { it.getDouble("followingTop") > base + 1 && it.getDouble("followingTop") < open - 1 } >= 2) { "Warning expansion jumped" }
            val collapsed = record("collapse", value = "ORIGINAL")
            check(kotlin.math.abs(collapsed.last().getDouble("followingTop") - base) <= 1) { "Warning left a layout gap" }
            check(!collapsed.last().getBoolean("warningPresent")) { "Closed warning retained semantics" }
            check(collapsed.count { it.getDouble("followingTop") > base + 1 && it.getDouble("followingTop") < open - 1 } >= 2) { "Warning collapse jumped" }
            val reversed = record("reverse", reverseBefore = open, value = "SCALE")
            check(reversed.maxOf { it.getDouble("followingTop") } > base + 1) { "Reverse never entered the transition" }
            check(kotlin.math.abs(reversed.last().getDouble("followingTop") - base) <= 1 && !reversed.last().getBoolean("warningPresent"))
            val all = expanded + collapsed + reversed
            check(all.maxOf { it.getDouble("selectorBottom") } - all.minOf { it.getDouble("selectorBottom") } <= 1) { "Warning moved its preceding control" }
            check(parent!!.working.value.actions.isEmpty() && repo.getRule(rule.id).actions.isEmpty())
            results.put(JSONObject().put("id", "playback-warning-frames-$theme").put("fontScale", fontScale)
                .put("drawnFrames", all.size).put("heightChangePx", open - base).put("returnedToZero", true)
                .put("rapidReverse", true).put("scope", "Actual form geometry driven through its existing node draft; no gesture execution"))
        }
        fun keyboardGeometry(id: String) {
            ui {
                val field = nodes().first { it.config.getOrElse(SemanticsProperties.EditableText) { AnnotatedString("") }.text == "旋转后仍保留" &&
                    it.config.contains(SemanticsActions.RequestFocus) }
                check(field.config[SemanticsActions.RequestFocus].action!!.invoke())
            }
            frames()
            ui {
                val manager = app.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                WindowInspector.getGlobalWindowViews().filter { it.hasWindowFocus() }.forEach { view ->
                    view.findFocus()?.let { manager.showSoftInput(it, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT) }
                }
            }
            frames()
            var imeBottom = 0
            var density = 1f
            ui {
                density = activity!!.resources.displayMetrics.density
                if (android.os.Build.VERSION.SDK_INT >= 30) imeBottom = WindowInspector.getGlobalWindowViews().filter { it.isShown }
                    .maxOfOrNull { it.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom ?: 0 } ?: 0
            }
            lateinit var screen: android.graphics.Rect
            ui {
                screen = if (android.os.Build.VERSION.SDK_INT >= 30)
                    activity!!.getSystemService(android.view.WindowManager::class.java).currentWindowMetrics.bounds
                else android.graphics.Rect(0, 0, activity!!.resources.displayMetrics.widthPixels, activity!!.resources.displayMetrics.heightPixels)
            }
            val keyboard = GestureImeGeometry.capture(uiAutomation, screen, imeBottom)
            val evidence = keyboard.evidence.put("id", id)
            File(directory, "$id-ime-window.json").writeText(evidence.toString(2))
            if (!keyboard.docked) {
                capture("$id-undocked")
                results.put(evidence.put("status", "not-run-no-docked-keyboard"))
                return
            }
            fun screenRect(bounds: androidx.compose.ui.geometry.Rect): android.graphics.Rect {
                val decor = WindowInspector.getGlobalWindowViews().single { it.isShown && it.hasWindowFocus() }
                val onScreen = IntArray(2).also(decor::getLocationOnScreen)
                val inWindow = IntArray(2).also(decor::getLocationInWindow)
                return android.graphics.Rect(kotlin.math.floor(bounds.left).toInt() + onScreen[0] - inWindow[0],
                    kotlin.math.floor(bounds.top).toInt() + onScreen[1] - inWindow[1],
                    kotlin.math.ceil(bounds.right).toInt() + onScreen[0] - inWindow[0],
                    kotlin.math.ceil(bounds.bottom).toInt() + onScreen[1] - inWindow[1])
            }
            ui {
                val field = nodes().first { it.config.getOrElse(SemanticsProperties.EditableText) { AnnotatedString("") }.text == "旋转后仍保留" }
                val frame = generateSequence(field) { it.parent }.firstOrNull { it.size.height >= 48f * density - 1f }
                    ?: error("Missing readable 48dp field: $id")
                check(frame.size.height <= 128f * density) { "Could not identify the input frame: $id" }
                check(frame.boundsInWindow.height >= frame.size.height - 1f) { "Input is clipped by the IME: $id" }
                val inputObscured = keyboard.obscures(screenRect(frame.layoutInfo.coordinates.boundsInWindow()))
                evidence.put("inputHeightDp", frame.size.height / density).put("inputBoundsPx", frame.boundsInWindow.toString())
                    .put("inputObscuredByIme", inputObscured)
                check(!inputObscured) { "IME covers the input: $id" }
            }
            capture("$id-input")
            var buttonsReachable = false
            val scrolls = JSONArray()
            evidence.put("scrolls", scrolls)
            // Inspect once, then scroll only the action row's ancestors to their measured end.
            // Four viewport-sized gestures left 92px unscrolled on Pixel 4 at fontScale 1.6.
            repeat(2) { attempt ->
                ui {
                    val visible = nodes()
                    val geometry = JSONArray()
                    val decor = WindowInspector.getGlobalWindowViews().single { it.isShown && it.hasWindowFocus() }
                    val screenOrigin = IntArray(2).also(decor::getLocationOnScreen)
                    val windowOrigin = IntArray(2).also(decor::getLocationInWindow)
                    val windowScreenOffsetY = screenOrigin[1] - windowOrigin[1]
                    // Record both controls even if the first one fails.
                    buttonsReachable = listOf("node_config_cancel", "node_config_save").map { tag ->
                        val button = visible.firstOrNull { matches(it, tag) }
                        if (button == null) false else {
                            // Miuix beta01's ButtonDefaults.MinHeight is 40dp; the Compose
                            // touch expansion is a separate 48dp contract, not its painted height.
                            val touch = button.touchBoundsInRoot
                            val bounds = button.layoutInfo.coordinates.boundsInWindow()
                            // positionOnScreen delegates to the same cached localToRoot
                            // path as positionInRoot. At large font its offset can lag a
                            // scroll by exactly scrollState.value. Use live geometry and
                            // the Android view root's window-to-screen translation instead.
                            val screenBottom = bounds.bottom + windowScreenOffsetY
                            val cachedScreenBottom = button.positionOnScreen.y + button.size.height
                            val obscuredByIme = keyboard.obscures(screenRect(bounds))
                            val imeTop = activity!!.getSystemService(android.view.WindowManager::class.java)
                                .currentWindowMetrics.bounds.bottom - imeBottom
                            geometry.put(JSONObject().put("tag", tag).put("visualHeightDp", bounds.height / density)
                                .put("unclippedHeightDp", button.size.height / density)
                                .put("touchHeightDp", touch.height / density).put("touchWidthDp", touch.width / density)
                                .put("boundsInWindow", bounds.toString()).put("screenBottomPx", screenBottom).put("imeTopPx", imeTop)
                                .put("cachedScreenBottomPx", cachedScreenBottom).put("windowScreenOffsetYPx", windowScreenOffsetY)
                                .put("obscuredByIme", obscuredByIme))
                            !button.config.contains(SemanticsProperties.Disabled) &&
                                bounds.height >= ButtonDefaults.MinHeight.value * density - 1f &&
                                bounds.height >= button.size.height - 1f && bounds.width >= button.size.width - 1f &&
                                touch.height >= 48f * density - 1f && touch.width >= 48f * density - 1f && screenBottom <= imeTop + 1f && !obscuredByIme
                        }
                    }.all { it }
                    evidence.put("buttons", geometry)
                    File(directory, "$id-geometry.json").writeText(evidence.toString(2))
                }
                if (!buttonsReachable && attempt == 0) {
                    // ScrollBy only starts a coroutine. ScrollByOffset suspends until the
                    // actual scroll finishes; keep its frame clock and cancellation bounded.
                    runBlocking(AndroidUiDispatcher.Main) {
                        withTimeout(10_000) {
                            val button = nodes(includeClipped = true).single { matches(it, "node_config_cancel") }
                            val ancestors = generateSequence(button.parent) { it.parent }.take(64).filter {
                                it.config.contains(SemanticsActions.ScrollByOffset) &&
                                    it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
                            }.toList()
                            check(ancestors.isNotEmpty() && ancestors.size <= 8) { "Missing/broad action scroll ancestry: $id" }
                            ancestors.forEach { node ->
                                val range = node.config[SemanticsProperties.VerticalScrollAxisRange]
                                val before = range.value()
                                val maximum = range.maxValue()
                                check(before.isFinite() && maximum.isFinite() && before >= 0 && maximum >= before) {
                                    "Unbounded action scroll range: $id"
                                }
                                val remaining = maximum - before
                                val requested = if (range.reverseScrolling) -remaining else remaining
                                val consumed = node.config[SemanticsActions.ScrollByOffset](Offset(0f, requested))
                                scrolls.put(JSONObject().put("node", node.id).put("beforePx", before)
                                    .put("maximumPx", maximum).put("requestedPx", requested)
                                    .put("consumedPx", consumed.y).put("afterPx", range.value()))
                            }
                        }
                    }
                    frames(count = 2)
                }
            }
            check(buttonsReachable) { "Cancel/save cannot be reached above the docked IME: $id" }
            capture("$id-buttons", requireSave = true)
            results.put(evidence.put("status", "passed").put("buttonsReachable", true))
        }
        fun hideKeyboard() {
            ui {
                val manager = app.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                WindowInspector.getGlobalWindowViews().filter { it.isShown }.forEach { manager.hideSoftInputFromWindow(it.windowToken, 0) }
            }
            frames()
        }
        fun open(provider: String, component: Boolean = false): NodeEditSession {
            val definition = GestureCapabilities.definitions.single { it.script!!.provider == provider }
            val fragment = NodeFragment(definition.kind, node = if (component) ScriptNode(component = CapabilityRef(definition.id, definition.version))
                else definition.script!!.copy(id = UUID.randomUUID().toString()))
            val session = repo.edits.beginNode(rule.id, fragment, InsertionTarget(definition.kind))
            ui { edit = session; library = false; detail = null }
            frames()
            return session
        }
        fun discard(session: NodeEditSession) {
            runBlocking { if (!session.closed) session.discard() }
            ui { edit = null }
            frames()
        }
        fun fixture(name: String): GestureResource {
            val file = File.createTempFile("gesture-ui-", ".hkg", app.cacheDir)
            val geometry = GestureGeometry(1080, 1920, 0)
            val pointer = listOf(GesturePointer(0, 1))
            GestureCodec.Writer(file.outputStream()).use { writer ->
                writer.append(GesturePacket.Geometry(geometry))
                writer.append(GesturePacket.Motion(GestureMotion(0, 0, pointer, listOf(GestureSample(0, listOf(GestureCoords(100f, 100f)))))))
                writer.append(GesturePacket.Motion(GestureMotion(1, 0, pointer, listOf(GestureSample(10, listOf(GestureCoords(200f, 200f)))))))
                writer.append(GesturePacket.End("STOPPED", false))
            }
            val summary = file.inputStream().use(GestureCodec::validate)
            val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
            return GestureResource(GestureMetadata("gesture-ui-${UUID.randomUUID()}", name, hash, file.length(), summary.durationMs,
                summary.samples, summary.events, summary.segments, geometry, System.currentTimeMillis()), file).also { resources += it }
        }
        fun rotate(orientation: Int) {
            val monitor = addMonitor(MainActivity::class.java.name, null, false)
            try {
                ui { activity!!.requestedOrientation = orientation }
                check(waitForMonitorWithTimeout(monitor, 10000) != null) { "Owned activity did not recreate" }
                frames()
            } finally { removeMonitor(monitor) }
        }
        app.registerActivityLifecycleCallbacks(lifecycle)
        var statusCode = Activity.RESULT_OK
        var statusMessage = ""
        val originalAutomationFlags = uiAutomation.serviceInfo.flags
        try {
            uiAutomation.serviceInfo = uiAutomation.serviceInfo.apply {
                flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            repo.save(rule)
            parent = repo.edits.open(rule.id, rule, true)
            runBlocking { parent!!.declineRecovery() }
            repo.runtime.value = EditorUiChecks.FakeRuntime(repo).apply { protocol = com.hewei.hukori.ipc.Protocol.RUNTIME_VERSION }
            installContent = {
                activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                activity!!.setContent {
                    HukoriAppTheme(parseThemeModeOrDefault(theme)) {
                        val current = edit
                        if (detail != null) GestureDetailPage(vm, detail!!) { detail = null }
                        else if (library) GestureLibraryPage(vm, { library = false }, { route -> if (route is Route.GestureDetail) detail = route.id })
                        else if (current != null && nodePresentation(current.value, current.value.component?.let(repo::cachedCapability)) == NodePresentation.PAGE)
                            NodeConfigurationPage(vm, current, back = { edit = null }, saved = { edit = null }, open = {})
                        else Scaffold { Text("手势界面验证") }
                        NodeConfigurationSheet(vm, current?.takeIf { nodePresentation(it.value, it.value.component?.let(repo::cachedCapability)) == NodePresentation.SHEET }) { edit = null }
                    }
                }
            }
            startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            frames()
            run {
                for (mode in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) {
                    ui { theme = mode }; frames()
                    for (provider in if (imeOnly) listOf(GestureCapabilities.STOP, GestureCapabilities.TOGGLE) else GestureCapabilities.providers) {
                        val before = parent!!.working.value
                        val session = open(provider)
                        capture("$provider-$mode", requireSave = true)
                        if (provider == GestureCapabilities.START) {
                            pressTraceSwitch(session, checked = false)
                            pressTraceSwitch(session, checked = true)
                        }
                        if (provider != GestureCapabilities.PLAY) { click("node_config_cancel"); check(session.closed) }
                        else { playbackWarningFrames(session); discard(session) }
                        check(parent!!.working.value == before) { "Cancel changed parent: $provider" }
                    }
                }
            }
            ui { theme = "MONET_DARK" }; frames()
            val rotated = open(GestureCapabilities.START)
            setText("手势", "旋转后仍保留")
            keyboardGeometry("portrait-ime-compression")
            hideKeyboard()
            rotate(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
            check(rotated.value.node!!.configuration["name"] == JsonPrimitive("旋转后仍保留") && !rotated.closed)
            capture("landscape-draft", requireSave = true)
            keyboardGeometry("landscape-ime-compression")
            check(rotated.value.node!!.configuration["name"] == JsonPrimitive("旋转后仍保留") && !rotated.closed)
            hideKeyboard()
            rotate(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            capture("portrait-draft", requireSave = true)
            click("node_config_cancel")
            check(rotated.closed && parent!!.working.value.actions.isEmpty())
            results.put(JSONObject().put("id", "rotation-preserves-draft-cancel-unpublished"))
            if (!imeOnly) {
                for (provider in GestureCapabilities.providers) {
                    val session = open(provider, component = true)
                    capture("component-$provider", requireSave = true)
                    discard(session)
                }
                ui { library = true }; frames()
                capture("empty-library")
                click("新录制"); capture("new-recording-dialog"); click("取消")
                check(repo.gestures().isEmpty()) { "Cancelling recording form created a library entry" }
                val first = fixture("自有手势甲")
                repo.importRules(emptyList(), gestures = listOf(first)); frames()
                capture("one-library-entry")
                val second = fixture("自有手势乙")
                repo.importRules(emptyList(), gestures = listOf(second)); frames()
                capture("two-library-entries")
                for (mode in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) {
                    ui { theme = mode; detail = null; library = true }; frames()
                    pressLibraryIcon("刷新手势库", dialog = false)
                    pressLibraryIcon("新录制")
                    click(first.metadata.name)
                    pressLibraryIcon("重命名手势")
                    pressLibraryIcon("删除手势")
                }
                capture("trajectory-preview")
                click("重命名手势"); setText(first.metadata.name, "取消的名称"); click("取消")
                check(repo.gestureMetadata(first.metadata.id)!!.name == first.metadata.name)
                click("重命名手势"); setText(first.metadata.name, "自有手势已重命名"); click("确定")
                check(repo.gestureMetadata(first.metadata.id)!!.name == "自有手势已重命名")
                capture("renamed-preview")
                val chosen = open(GestureCapabilities.PLAY)
                click("从手势库选择"); capture("gesture-picker")
                click("自有手势已重命名")
                check(chosen.value.node!!.configuration["gestureId"] == JsonPrimitive(first.metadata.id))
                check(parent!!.working.value.actions.isEmpty())
                discard(chosen)
                check(parent!!.working.value.actions.isEmpty() && repo.getRule(rule.id).actions.isEmpty())
                results.put(JSONObject().put("id", "picker-confirm-parent-discard-unpublished"))
                val saved = open(GestureCapabilities.START)
                click("node_config_save")
                check(saved.closed && parent!!.working.value.actions.size == 1)
                check(repo.getRule(rule.id).actions.isEmpty())
                results.put(JSONObject().put("id", "node-confirm-once-parent-unpublished"))
            }
            File(directory, "result.json").writeText(JSONObject().put("passed", true).put("checks", results).put("mode", if (imeOnly) "ime-only" else "full")
                .put("limitations", "Isolated app UI and local library only. No system recording/replay, overlay or performance acceptance. Physical press/cancel/drag-out checks cover library icons; trace switch checks cover both checked states across four themes. Portrait/landscape IME checks require a touchable IME region contained below the resize boundary and unobscured controls; nonzero insets alone are insufficient. The ime-only mode covers only IME/rotation. Not-run entries remain pending. Full transition-frame geometry still requires separate review.").toString(2))
            statusMessage = "HUKORI_GESTURE_UI passed=${results.length()} directory=$directory"
        } catch (t: Throwable) {
            File(directory, "failure.txt").writeText(t.stackTraceToString())
            dumpFailureWindows()
            runCatching { capture("failure") }.onFailure {
                File(directory, "failure-capture-error.txt").writeText(it.stackTraceToString())
            }
            File(directory, "result.json").writeText(JSONObject().put("passed", false).put("checks", results).put("error", t.stackTraceToString()).toString(2))
            statusCode = Activity.RESULT_CANCELED
            statusMessage = "HUKORI_GESTURE_UI FAILED directory=$directory\n${t.stackTraceToString()}"
        } finally {
            val cleanup = JSONArray()
            val failures = mutableListOf<String>()
            fun release(name: String, block: () -> Unit) {
                try { block(); cleanup.put(JSONObject().put("resource", name).put("released", true)) }
                catch (error: Throwable) {
                    failures += "$name: ${error.stackTraceToString()}"
                    cleanup.put(JSONObject().put("resource", name).put("released", false).put("error", error.stackTraceToString()))
                }
            }
            release("automation-window-flags") { uiAutomation.serviceInfo = uiAutomation.serviceInfo.apply { flags = originalAutomationFlags } }
            release("activity-callback") { app.unregisterActivityLifecycleCallbacks(lifecycle) }
            release("node-draft") { runBlocking { edit?.let { if (!it.closed) it.discard() } } }
            release("parent-draft") { runBlocking { parent?.discard() } }
            release("owned-window") { ui { edit = null; activity?.finish() } }
            release("fake-runtime") { repo.runtime.value = null }
            release("owned-command") { repo.deleteRules(setOf(rule.id)) }
            resources.forEach { resource ->
                release("library-${resource.metadata.id}") { repo.deleteGesture(resource.metadata.id) }
                release("file-${resource.metadata.id}") { check(!resource.file.exists() || resource.file.delete()) }
            }
            File(directory, "cleanup.json").writeText(cleanup.toString(2))
            if (failures.isNotEmpty()) {
                statusCode = Activity.RESULT_CANCELED
                statusMessage = "HUKORI_GESTURE_UI FAILED cleanup directory=$directory\n${failures.joinToString("\n")}"
                val result = JSONObject(File(directory, "result.json").readText())
                result.put("passed", false).put("cleanupFailures", JSONArray(failures))
                File(directory, "result.json").writeText(result.toString(2))
            }
        }
        // Finishing may terminate the process, so publish only after owned-resource cleanup.
        finish(statusCode, Bundle().apply { putString("stream", statusMessage) })
    }
}
