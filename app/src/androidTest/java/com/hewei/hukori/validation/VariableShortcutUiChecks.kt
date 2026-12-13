package com.hewei.hukori.validation

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.view.*
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.WindowInsetsCompat
import android.view.Choreographer
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextLayoutResult
import com.hewei.hukori.*
import com.hewei.hukori.data.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text

/** Isolated package, disabled fixtures, fake Binder endpoint. No system capability execution. */
object VariableShortcutUiChecks {
    const val PACKAGE = "com.hewei.hukori.variableshortcuts.editorcheck"
    @JvmStatic fun startup(runner: Instrumentation) {
        check(runner.targetContext.packageName == PACKAGE)
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            runCatching { File(runner.targetContext.cacheDir, "variable-shortcut-ui-uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
    }
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName == PACKAGE)
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val vm = HukoriViewModel(app)
        val dir = File(app.getExternalFilesDir(null), "variable-shortcut-ui-${System.currentTimeMillis()}").apply { mkdirs() }
        val results = JSONArray()
        val outcome = Bundle()
        var outcomeCode = Activity.RESULT_CANCELED
        var activity: MainActivity? = null
        var render: (() -> Unit)? = null
        val life = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(next: Activity) { if (next is MainActivity && next !== activity) { activity = next; render?.invoke() } }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        }
        var edit by mutableStateOf<NodeEditSession?>(null)
        var picker by mutableStateOf<String?>(null)
        var theme by mutableStateOf("LIGHT")
        var scale = 1f
        var drawTick by mutableIntStateOf(0)
        var afterDraw: (() -> Unit)? = null
        var parent: CommandEditSession? = null
        val rule = RuleDefinition(id = "owned-variable-shortcut-ui-${UUID.randomUUID()}", name = "变量及快捷方式界面验证",
            enabled = false, automatic = true, hook = null, triggers = emptyList(), actions = emptyList(), conditions = emptyList())
        val first = ShortcutTarget(packageName = PACKAGE, userId = 0, id = "owned-first", label = "测试快捷方式一")
        val second = first.copy(id = "owned-second", label = "测试快捷方式二")
        val choiceCount = AtomicInteger(2)
        val reads = AtomicInteger()
        val cancellations = AtomicInteger()
        val captureReceipt = AtomicReference<Pair<String, IHukoriPickResult>?>(null)
        val fake = object : EditorUiChecks.FakeRuntime(repo) {
            override fun queryShortcuts(packageName: String, userId: Int, pinnedOnly: Boolean): String {
                check(packageName == PACKAGE); reads.incrementAndGet()
                return Wire.json.encodeToString(ShortcutList(items = listOf(ShortcutChoice(first, pinned = true), ShortcutChoice(second, pinned = true)).take(choiceCount.get())))
            }
            override fun startCapabilityCapture(request: String, receiver: IHukoriPickResult): String {
                val decoded = Wire.json.decodeFromString<CapabilityCaptureRequest>(request)
                check(decoded.kind == "NFC" || decoded.kind == "PIN" && decoded.packageName == PACKAGE)
                val id = UUID.randomUUID().toString(); captureReceipt.set(id to receiver); return id
            }
            override fun cancelCapabilityCapture(requestId: String) { check(requestId == captureReceipt.get()?.first); cancellations.incrementAndGet() }
        }.apply { protocol = Protocol.RUNTIME_VERSION }
        fun ui(block: () -> Unit) { var error: Throwable? = null; runner.runOnMainSync { try { block() } catch(t: Throwable) { error = t } }; error?.let { throw it } }
        fun frames(count: Int = 48) {
            val done = CountDownLatch(1)
            ui { var remaining = count; val listener = object : Choreographer.FrameCallback {
                override fun doFrame(time: Long) { if (--remaining == 0) done.countDown() else Choreographer.getInstance().postFrameCallback(this) }
            }; Choreographer.getInstance().postFrameCallback(listener) }
            check(done.await(10, TimeUnit.SECONDS)); runner.waitForIdleSync()
        }
        data class Located(val root: View, val node: SemanticsNode)
        fun located(): List<Located> {
            fun owner(view: android.view.View): SemanticsOwner? {
                if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView") return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if (view is android.view.ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            return WindowInspector.getGlobalWindowViews().filter { it.isShown }.flatMap { root ->
                owner(root)?.getAllSemanticsNodes(false).orEmpty().filter { node ->
                    node.boundsInWindow.width > 0 && node.boundsInWindow.height > 0 &&
                        generateSequence(node.parent) { it.parent }.none { it.config.isClearingSemantics }
                }.map { Located(root, it) }
            }
        }
        fun nodes() = located().map { it.node }
        fun tag(name: String) = nodes().single { it.config.getOrElse(SemanticsProperties.TestTag) { "" } == name }
        fun clickTag(name: String) { ui { check(tag(name).config[SemanticsActions.OnClick].action!!.invoke()) }; frames() }
        fun clickText(text: String) {
            ui { var node = nodes().last { it.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { value -> value.text == text } }
                while (!node.config.contains(SemanticsActions.OnClick)) node = requireNotNull(node.parent)
                check(node.config[SemanticsActions.OnClick].action!!.invoke()) }; frames()
        }
        fun awaitFrames(message: String, condition: () -> Boolean) {
            val done = CountDownLatch(1)
            var error: Throwable? = null
            ui {
                val deadline = SystemClock.uptimeMillis() + 12000
                val frame = object : Choreographer.FrameCallback {
                    override fun doFrame(time: Long) {
                        try {
                            if (condition()) { done.countDown(); return }
                            check(SystemClock.uptimeMillis() < deadline) { message }
                            Choreographer.getInstance().postFrameCallback(this)
                        } catch (failure: Throwable) { error = failure; done.countDown() }
                    }
                }
                Choreographer.getInstance().postFrameCallback(frame)
            }
            check(done.await(15, TimeUnit.SECONDS)) { message }; error?.let { throw it }
        }
        fun item(name: String) = located().last { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == name }
        fun geometry(): JSONArray {
            val root = item("node_config_save").root
            fun kind(node: SemanticsNode): String? = when {
                node.config.getOrElse(PreferenceContourKey) { "" } == "row" -> "row"
                node.config.getOrElse(PreferenceContourKey) { "" } == "surface" -> "surface"
                node.config.getOrElse(FormGeometryKey) { "" } == "field" || node.config.getOrElse(FormContentKindKey) { "" } == "FIELD" -> "field"
                node.config.getOrElse(DescriptionBlock) { false } -> "section"
                else -> null
            }
            val controls = located().filter { it.root === root }.map { it.node }
                .filter { kind(it) != null && it.boundsInWindow.height >= it.size.height - 1 }
                .filter { node -> generateSequence(node.parent) { it.parent }.none { kind(it) != null } }
                .sortedBy { it.boundsInWindow.top }
            val density = root.resources.displayMetrics.density
            return JSONArray().apply {
                controls.zipWithNext().forEach { (a, b) ->
                    val gap = (b.boundsInWindow.top - a.boundsInWindow.bottom) / density
                    val expected = when {
                        kind(a) == "row" && kind(b) == "row" -> 0f
                        kind(a) == "section" || kind(b) == "section" -> 12f
                        kind(a) == "field" || kind(b) == "field" -> 6f
                        else -> 12f
                    }
                    check(abs(gap - expected) < .6f) { "${kind(a)} -> ${kind(b)} gap=$gap expected=$expected" }
                    put(JSONObject().put("from", kind(a)).put("to", kind(b)).put("gapDp", gap).put("expectedDp", expected))
                }
                for (name in listOf("node_config_cancel", "node_config_save")) {
                    val button = item(name)
                    check(button.node.boundsInWindow.height >= button.node.size.height - 1 &&
                        button.node.boundsInWindow.top >= 0 && button.node.boundsInWindow.bottom <= button.root.height + 1) { "Unreachable $name" }
                }
            }
        }
        fun pixels(item: Located, name: String): Bitmap {
            fun findWindow(view: View): Window? {
                if (view is DialogWindowProvider) return view.window
                if (view is android.view.ViewGroup) repeat(view.childCount) { findWindow(view.getChildAt(it))?.let { return it } }
                return null
            }
            var window: Window? = null; var bounds = android.graphics.Rect()
            ui {
                window = findWindow(item.root) ?: activity!!.window.also { check(it.decorView === item.root) }
                val b = item.node.boundsInWindow
                bounds = android.graphics.Rect(b.left.roundToInt(), b.top.roundToInt(), b.right.roundToInt(), b.bottom.roundToInt())
            }
            val bitmap = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
            val done = CountDownLatch(1); var result = -1
            PixelCopy.request(window!!, bounds, bitmap, { result = it; done.countDown() }, Handler(Looper.getMainLooper()))
            check(done.await(8, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS)
            File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            return bitmap
        }
        fun press(name: String, id: String) {
            var selected: Located? = null
            ui { selected = item(name); check(selected!!.root.hasWindowFocus()) }
            val row = requireNotNull(selected)
            val before = pixels(row, "$id-before")
            val old = edit!!.value; val readsBefore = reads.get(); val callbackBefore = captureReceipt.get()
            var point = 0f to 0f
            ui {
                val screen = IntArray(2); val window = IntArray(2)
                row.root.getLocationOnScreen(screen); row.root.getLocationInWindow(window)
                point = row.node.boundsInWindow.center.x + screen[0] - window[0] to row.node.boundsInWindow.center.y + screen[1] - window[1]
            }
            val down = SystemClock.uptimeMillis()
            fun pointer(action: Int) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.first, point.second, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try { runner.sendPointerSync(event) } finally { event.recycle() }
            }
            try {
                pointer(MotionEvent.ACTION_DOWN)
                // Scrollable Compose parents defer PressInteraction by the platform tap timeout.
                // Eight frames can elapse before that timeout on a high-refresh-rate display.
                val tapTimeout = ViewConfiguration.getTapTimeout().toLong()
                val sampled = CountDownLatch(1)
                val sampleHandler = Handler(Looper.getMainLooper())
                val sampleReady = Runnable { sampled.countDown() }
                try {
                    check(sampleHandler.postAtTime(sampleReady, down + tapTimeout + 200L))
                    check(sampled.await(2, TimeUnit.SECONDS)) { "Press sampling deadline was not delivered: $id" }
                    frames(2)
                } finally { sampleHandler.removeCallbacks(sampleReady) }
                File(dir, "$id-timing.json").writeText(JSONObject()
                    .put("tapTimeoutMs", tapTimeout).put("animationSettleMs", 200)
                    .put("holdMs", SystemClock.uptimeMillis() - down)
                    .put("refreshRateHz", row.root.display.refreshRate).toString(2))
                val pressed = pixels(row, "$id-pressed")
                try {
                    var changes = 0
                    for (y in 4 until before.height - 4 step 4) for (x in 4 until before.width - 4 step 4)
                        if (before.getPixel(x, y) != pressed.getPixel(x, y)) changes++
                    check(changes > 8) { "No visible press feedback: $id" }
                    for ((x, y) in listOf(1 to 1, before.width - 2 to 1, 1 to before.height - 2, before.width - 2 to before.height - 2))
                        check(before.getPixel(x, y) == pressed.getPixel(x, y)) { "Pressed outside round contour: $id" }
                    results.put(JSONObject().put("id", id).put("changedSamples", changes))
                } finally { pressed.recycle() }
            } finally { pointer(MotionEvent.ACTION_CANCEL); before.recycle() }
            frames(); pixels(row, "$id-cancelled").recycle()
            check(edit!!.value == old && reads.get() == readsBefore && captureReceipt.get() === callbackBefore && picker == null)
        }
        fun rotate(orientation: Int) {
            val before = activity; val session = edit; val value = session!!.value
            ui { activity!!.requestedOrientation = orientation }
            awaitFrames("Owned window did not recreate") { activity !== before && activity?.resources?.configuration?.orientation ==
                if (orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE) android.content.res.Configuration.ORIENTATION_LANDSCAPE else android.content.res.Configuration.ORIENTATION_PORTRAIT }
            frames(); check(edit === session && edit!!.value == value && !session.closed)
        }
        fun capture(id: String, sheet: Boolean = true) {
            check(activity!!.getSystemService(android.os.PowerManager::class.java).isInteractive)
            val bitmap = requireNotNull(runner.uiAutomation.takeScreenshot())
            try { File(dir, "$id.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } } finally { bitmap.recycle() }
            ui {
                val visible = nodes()
                val layouts = ArrayList<TextLayoutResult>()
                visible.forEach { it.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts) }
                check(layouts.isNotEmpty() && layouts.all { abs(it.layoutInput.density.fontScale - scale) < .01f }) { "Actual Window font scale differs: $id" }
                if (sheet) File(dir, "$id-geometry.json").writeText(geometry().toString(2))
                File(dir, "$id-semantics.txt").writeText(visible.joinToString("\n") { "${it.boundsInWindow} ${it.config}" })
            }
            results.put(JSONObject().put("id", id).put("theme", theme).put("fontScale", scale))
        }
        val definitions = listOf(VariableTriggers.definition, NfcTriggers.definition, TriggerTags.definition) + ShortcutCapabilities.definitions
        fun open(def: CapabilityDefinition, component: Boolean = false): NodeEditSession {
            val values = when (def.script?.provider) {
                TriggerTags.CONDITION -> mapOf("tag" to JsonPrimitive("owned"))
                in ShortcutCapabilities.providers -> ShortcutCapabilities.configuration(first)
                else -> emptyMap()
            }
            val fragment = if (def.kind == CapabilityKind.TRIGGER) NodeFragment(def.kind, trigger = if (component)
                TriggerInstance(component = CapabilityRef(def.id, def.version)) else TriggerInstance(spec = requireNotNull(def.trigger)))
            else NodeFragment(def.kind, node = if (component) ScriptNode(component = CapabilityRef(def.id, def.version, values))
                else requireNotNull(def.script).copy(configuration = values))
            val session = repo.edits.beginNode(rule.id, fragment, InsertionTarget(def.kind))
            ui { edit = session }; frames(); return session
        }
        fun startFont(font: Float) {
            if (activity != null) { ui { activity!!.finish() }; frames(); activity = null }
            scale = font
            runner.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("ownedVariableShortcutFontScale", font)); frames()
        }
        app.registerActivityLifecycleCallbacks(life)
        try {
            repo.save(rule); parent = repo.edits.open(rule.id, rule, true); runBlocking { parent!!.declineRecovery() }
            repo.runtime.value = fake
            render = {
                activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                activity!!.setShowWhenLocked(true); activity!!.setTurnScreenOn(true)
                activity!!.setContent { HukoriAppTheme(parseThemeModeOrDefault(theme)) {
                    CompositionLocalProvider(LocalOpenApplicationPicker provides { picker = it }) {
                        if (picker != null) ApplicationPickerPage(vm, picker!!, back = { picker = null })
                        else Scaffold { Text("变量及快捷方式界面验证") }
                        NodeConfigurationSheet(vm, edit, visible = picker == null, modifier = Modifier.drawWithContent {
                            drawTick; drawContent(); afterDraw?.invoke()
                        }) { edit = null }
                    }
                } }
            }
            for (font in listOf(1f, 1.6f)) {
                startFont(font)
                for (mode in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) {
                    ui { theme = mode }; frames()
                    for (def in definitions) for (component in listOf(false, true)) {
                        val before = parent!!.working.value
                        val session = open(def, component)
                        capture("${def.id}-$mode-$font-$component")
                        if (!component && def in ShortcutCapabilities.definitions) press("shortcut_select", "${def.id}-$mode-$font-press")
                        if (!component && def == NfcTriggers.definition) press("nfc_capture", "${def.id}-$mode-$font-press")
                        clickTag("node_config_cancel")
                        check(session.closed && parent!!.working.value == before) { "Node cancellation changed parent" }
                    }
                }
            }
            startFont(1f); ui { theme = "LIGHT" }; frames()
            for (def in definitions) {
                val before = parent!!.working.value
                val session = open(def)
                clickTag("node_config_save")
                check(session.closed && parent!!.working.value != before)
                check(repo.getRule(rule.id).triggerInstances().isEmpty() && repo.getRule(rule.id).conditions.isEmpty() && repo.getRule(rule.id).actions.isEmpty())
                ui { parent!!.transform { before } }
                results.put(JSONObject().put("id", "confirm-parent-only-${def.id}"))
            }
            for (def in ShortcutCapabilities.definitions) {
                val before = parent!!.working.value
                val session = open(def)
                val count = reads.get()
                clickTag("shortcut_select")
                capture("picker-${def.id}", sheet = false)
                clickText(second.label); clickTag("shortcut_save")
                check(session.shortcutTarget().id == second.id && !session.closed)
                check(parent!!.working.value == before && reads.get() == count + 1)
                clickTag("node_config_cancel")
                check(session.closed && parent!!.working.value == before)
                results.put(JSONObject().put("id", "nested-picker-confirm-then-parent-cancel-${def.id}"))
            }
            for (def in ShortcutCapabilities.definitions) {
                val parentBefore = parent!!.working.value
                val draft = open(def)
                val queryBefore = reads.get()
                clickTag("shortcut_select"); clickText("应用")
                capture("application-subpicker-${def.id}", sheet = false)
                var packageField: SemanticsNode? = null
                ui {
                    packageField = nodes().single { it.config.getOrElse(SemanticsProperties.EditableText) { AnnotatedString("") }.text == PACKAGE }
                    check(packageField!!.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("$PACKAGE.discarded")))
                }
                frames(); runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); frames()
                clickText("继续编辑")
                check(!draft.closed && parent!!.working.value == parentBefore)
                runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); frames(); clickText("放弃修改")
                ui { packageField!!.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("$PACKAGE.late")) }
                frames(); capture("application-subpicker-cancel-${def.id}", sheet = false)
                clickTag("shortcut_save")
                check(draft.shortcutTarget() == first && reads.get() == queryBefore + 1)
                check(parent!!.working.value == parentBefore)
                clickTag("node_config_cancel")
                check(draft.closed && parent!!.working.value == parentBefore)
                results.put(JSONObject().put("id", "application-subpicker-discard-late-input-${def.id}"))
            }
            for (def in ShortcutCapabilities.definitions) for (size in listOf(0, 1)) {
                choiceCount.set(size)
                val parentBefore = parent!!.working.value
                val draft = open(def)
                clickTag("shortcut_select")
                capture("picker-${def.id}-$size-items", sheet = false)
                runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); frames()
                check(picker == null && !draft.closed)
                clickTag("node_config_cancel"); check(parent!!.working.value == parentBefore)
            }
            choiceCount.set(2)
            run {
                val parentBefore = parent!!.working.value
                val draft = open(ShortcutCapabilities.definition(ShortcutCapabilities.PINNED)!!)
                clickTag("shortcut_select"); clickTag("shortcut_capture")
                awaitFrames("Owned pin capture not registered") { captureReceipt.get() != null }
                requireNotNull(captureReceipt.get()).let { (id, receiver) -> receiver.complete(id, Wire.json.encodeToString(CapabilityCaptureResult("CAPTURED", shortcut = second))) }
                frames(); capture("owned-pin-capture", sheet = false)
                clickTag("shortcut_save"); check(draft.shortcutTarget().id == second.id)
                clickTag("node_config_cancel"); check(parent!!.working.value == parentBefore)
                results.put(JSONObject().put("id", "owned-pin-capture-confirm-then-cancel-parent"))
                captureReceipt.set(null)
            }
            for (def in definitions) {
                val parentBefore = parent!!.working.value
                val draft = open(def)
                rotate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
                capture("${def.id}-landscape")
                if (def.script?.provider !in ShortcutCapabilities.providers) {
                    var input: Located? = null
                    ui { input = located().last { it.root.hasWindowFocus() && it.node.config.contains(SemanticsActions.SetText) } }
                    val field = requireNotNull(input)
                    ui {
                        check(field.node.config[SemanticsActions.RequestFocus].action!!.invoke())
                        (app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(field.root.findFocus(), InputMethodManager.SHOW_IMPLICIT)
                    }
                    var inset = 0
                    awaitFrames("IME did not compress the actual form window") {
                        inset = WindowInsetsCompat.toWindowInsetsCompat(field.root.rootWindowInsets, field.root).getInsets(WindowInsetsCompat.Type.ime()).bottom
                        inset > 100
                    }
                    frames()
                    ui {
                        val editable = located().last { it.root === field.root && it.node.config.contains(SemanticsActions.SetText) }.node
                        check(editable.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(if (def == NfcTriggers.definition) "04AABB00" else "owned-keyboard")))
                        editable.config[SemanticsActions.SetSelection].action?.invoke(0, 2, false)
                    }
                    frames()
                    ui {
                        val root = field.root // The save button may be below the short-window viewport before scrolling.
                        located().filter { it.root === root }.map { it.node }.filter { it.config.contains(SemanticsActions.ScrollBy) }
                            .forEach { it.config[SemanticsActions.ScrollBy].action?.invoke(0f, -100000f) }
                    }
                    frames()
                    ui {
                        val inputNode = located().last { it.root === field.root && it.node.config.contains(SemanticsActions.SetText) }.node
                        val density = field.root.resources.displayMetrics.density
                        check(inputNode.boundsInWindow.height >= 48 * density - 1) { "Keyboard left no readable 48dp input: ${def.id}" }
                        check(inputNode.boundsInWindow.height >= inputNode.size.height - 1) { "Keyboard clipped the input/label: ${def.id}" }
                    }
                    File(dir, "${def.id}-ime.png").outputStream().use { output ->
                        val image = requireNotNull(runner.uiAutomation.takeScreenshot()); try { image.compress(Bitmap.CompressFormat.PNG, 100, output) } finally { image.recycle() }
                    }
                    ui {
                        val root = field.root // The save button may be below the short-window viewport before scrolling.
                        // The shared host may make the entire extremely short dialog scrollable.
                        located().filter { it.root === root }.map { it.node }.filter { it.config.contains(SemanticsActions.ScrollBy) }
                            .forEach { it.config[SemanticsActions.ScrollBy].action?.invoke(0f, 100000f) }
                    }
                    frames(); ui { geometry() }
                    val lateEdit = field.node.config[SemanticsActions.SetText].action
                    clickTag("node_config_cancel")
                    ui { lateEdit?.invoke(AnnotatedString("late-owned-input")) }; frames()
                    check(draft.closed && parent!!.working.value == parentBefore)
                    results.put(JSONObject().put("id", "${def.id}-landscape-ime-cancel").put("imeInsetPx", inset))
                } else clickTag("node_config_cancel")
                ui { activity!!.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
                awaitFrames("Portrait restoration failed") { activity?.resources?.configuration?.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT }
                frames()
            }
            val before = parent!!.working.value
            val session = open(NfcTriggers.definition)
            fun transition(name: String, change: () -> Unit, during: (Double) -> Unit = {}): List<Double> {
                val rows = JSONArray(); val finished = CountDownLatch(1)
                var error: Throwable? = null
                var time = 0L; var sampled = 0L; var firstFrame = 0L
                var measured = 0.0
                lateinit var frame: Choreographer.FrameCallback
                frame = Choreographer.FrameCallback { now ->
                    try {
                        time = now
                        during(measured)
                        drawTick++
                    } catch (failure: Throwable) { error = failure; finished.countDown() }
                    if (finished.count > 0) Choreographer.getInstance().postFrameCallback(frame)
                }
                ui {
                    measured = tag("node_configuration_dialog").boundsInWindow.height.toDouble()
                    rows.put(JSONObject().put("frameTimeNanos", 0L).put("height", measured))
                    afterDraw = {
                        if (time != 0L && time != sampled && finished.count > 0) {
                            sampled = time
                            try {
                                measured = tag("node_configuration_dialog").boundsInWindow.height.toDouble()
                                rows.put(JSONObject().put("frameTimeNanos", time).put("height", measured))
                                if (firstFrame == 0L) firstFrame = time
                                if (time - firstFrame >= 1_200_000_000L) finished.countDown()
                            } catch (failure: Throwable) { error = failure; finished.countDown() }
                        }
                    }
                    Choreographer.getInstance().postFrameCallback(frame)
                    change()
                }
                try { check(finished.await(8, TimeUnit.SECONDS)) { "No post-draw frames: $name" }; error?.let { throw it } }
                finally { ui { afterDraw = null; Choreographer.getInstance().removeFrameCallback(frame) } }
                frames()
                File(dir, "$name-frames.json").writeText(JSONObject()
                    .put("sampling", "Compose dialog drawWithContent after children; Choreographer timestamp")
                    .put("frames", rows).toString(2))
                val heights = (0 until rows.length()).map { rows.getJSONObject(it).getDouble("height") }
                check(heights.size >= 3 && heights.max() - heights.min() > 4) { "No measured size transition: $name" }
                check(heights.any { it > heights.min() + 1 && it < heights.max() - 1 }) { "No intermediate height: $name" }
                results.put(JSONObject().put("id", name).put("frames", rows.length()).put("sampling", "Compose post-draw"))
                return heights
            }
            ui { session.capabilityCapture.state.value = EditorCapabilityCapture.State(error = "本任务的隔离错误提示，检查展开与收起。") }
            frames()
            val collapse = transition("nfc-error-collapse", { session.capabilityCapture.state.value = EditorCapabilityCapture.State() })
            val expand = transition("nfc-error-expand", { session.capabilityCapture.state.value = EditorCapabilityCapture.State(error = "本任务的隔离错误提示，检查展开与收起。") })
            transition("nfc-error-collapse-again", { session.capabilityCapture.state.value = EditorCapabilityCapture.State() })
            check(collapse.first() > collapse.last() + 4 && expand.last() > expand.first() + 4)
            val low = expand.first(); val high = expand.last(); val travel = high - low
            var reversal = 0
            val reversed = transition("nfc-error-rapid-reversal", {
                session.capabilityCapture.state.value = EditorCapabilityCapture.State(error = "本任务的隔离错误提示，检查展开与收起。")
            }, { height ->
                if (reversal == 0 && height > low + travel * .3) {
                    session.capabilityCapture.state.value = EditorCapabilityCapture.State(); reversal = 1
                } else if (reversal == 1 && height < low + travel * .18) {
                    session.capabilityCapture.state.value = EditorCapabilityCapture.State(error = "本任务的隔离错误提示，检查展开与收起。"); reversal = 2
                }
            })
            check(reversal == 2 && abs(reversed.last() - high) <= 1.0) { "Rapid reversal failed to reach the current target" }
            check(reversed.zipWithNext().any { (a,b) -> b < a - 1.0 }) { "No rendered reverse motion" }
            check(reversed.zipWithNext().all { (a,b) -> abs(b-a) < travel*.65 }) { "Rapid reversal jumped to an endpoint" }
            ui { session.capabilityCapture.state.value = EditorCapabilityCapture.State() }; frames()
            clickTag("nfc_capture")
            awaitFrames("Owned NFC callback was not registered") { captureReceipt.get() != null && session.capabilityCapture.state.value.running }
            rotate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
            check(session.capabilityCapture.state.value.running && cancellations.get() == 0)
            rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            val (id, late) = requireNotNull(captureReceipt.get())
            clickTag("node_config_cancel")
            runBlocking { session.capabilityCapture.awaitClosed() }
            check(session.closed && cancellations.get() == 1)
            late.complete(id, Wire.json.encodeToString(CapabilityCaptureResult("CAPTURED", uid = "04AABB00")))
            frames(); check(parent!!.working.value == before)
            results.put(JSONObject().put("id", "nfc-cancel-rejects-late-owned-callback"))
            File(dir, "result.json").writeText(JSONObject().put("passed", true).put("checks", results)
                .put("limitations", "UI-only fake backend. Covers measured static geometry, actual font scale, press/cancel, rotation and real IME/short-window. No real NFC/shortcut effect, comparative performance, or system-window acceptance. Application child navigation and error expansion/collapse/rapid reversal use actual owned UI; frame samples run after Compose child draw.").toString(2))
            outcomeCode = Activity.RESULT_OK
            outcome.putString("stream", "HUKORI_VARIABLE_SHORTCUT_UI passed=${results.length()} directory=$dir")
        } catch (error: Throwable) {
            File(dir, "failure.txt").writeText(error.stackTraceToString())
            runCatching {
                val image = requireNotNull(runner.uiAutomation.takeScreenshot())
                try { File(dir, "failure.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                finally { image.recycle() }
                ui { File(dir, "failure-semantics.txt").writeText(located().joinToString("\n") { "${it.node.boundsInWindow} ${it.node.config}" }) }
            }
            File(dir, "result.json").writeText(JSONObject().put("passed", false).put("checks", results)
                .put("failure", error.stackTraceToString()).toString(2))
            outcome.putString("stream", "HUKORI_VARIABLE_SHORTCUT_UI FAILED $dir\n${error.stackTraceToString()}")
        } finally {
            val cleanupErrors = ArrayList<Throwable>()
            fun cleanup(block: () -> Unit) { try { block() } catch (error: Throwable) { cleanupErrors += error } }
            cleanup { app.unregisterActivityLifecycleCallbacks(life) }
            cleanup { runBlocking { edit?.let { if (!it.closed) it.discard() }; parent?.discard() } }
            cleanup { ui { edit = null; picker = null; activity?.finish() } }
            cleanup { repo.runtime.value = null }
            cleanup { repo.deleteRules(setOf(rule.id)) }
            if (cleanupErrors.isNotEmpty()) {
                outcomeCode = Activity.RESULT_CANCELED
                val detail = cleanupErrors.joinToString("\n") { it.stackTraceToString() }
                File(dir, "cleanup-failure.txt").writeText(detail)
                File(dir, "result.json").writeText(JSONObject().put("passed", false).put("checks", results).put("cleanupFailure", detail).toString(2))
                outcome.putString("stream", "HUKORI_VARIABLE_SHORTCUT_UI FAILED cleanup $dir\n$detail")
            }
        }
        runner.finish(outcomeCode, outcome)
    }
}
