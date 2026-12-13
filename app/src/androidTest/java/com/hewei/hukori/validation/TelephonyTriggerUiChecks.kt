package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.Choreographer
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import com.hewei.hukori.*
import com.hewei.hukori.data.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Owned UI/store/Binder/AlarmManager only: no phone calls, SMS, system injection or rule activation. */
object TelephonyTriggerUiChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        val app = runner.targetContext.applicationContext as HukoriApplication
        check(app.packageName == "com.hewei.hukori.telephony.editorcheck")
        val dir = File(app.getExternalFilesDir(null), "telephony-${System.currentTimeMillis()}").apply { mkdirs() }
        val passed = JSONArray(); val renders = JSONArray(); val frames = JSONArray(); val sources = JSONObject()
        val geometry = JSONArray(); val touches = JSONArray(); val adaptive = JSONArray()
        val repo = app.repository
        var activity: MainActivity? = null
        var edit by mutableStateOf<NodeEditSession?>(null)
        var theme by mutableStateOf(HukoriThemeMode.LIGHT)
        var font by mutableFloatStateOf(1f)
        var parent: CommandEditSession? = null
        var render: (() -> Unit)? = null
        val life = object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, state: Bundle?) {
                if (a is MainActivity) {
                    a.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    a.setShowWhenLocked(true); a.setTurnScreenOn(true)
                }
            }
            override fun onActivityResumed(a: Activity) {
                if (a is MainActivity && a !== activity) { activity = a; render?.invoke() }
            }
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, state: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        }
        app.registerActivityLifecycleCallbacks(life)
        val rule = RuleDefinition(id = "telephony-owned-${UUID.randomUUID()}", name = "电话与短信配置验证", hook = null,
            enabled = false, automatic = true, triggers = emptyList(), actions = emptyList())
        fun ui(block: () -> Unit) { var failure: Throwable? = null; runner.runOnMainSync { try { block() } catch (t: Throwable) { failure = t } }; failure?.let { throw it } }
        fun nodes(): List<SemanticsNode> {
            fun owner(view: android.view.View): SemanticsOwner? {
                if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView")
                    return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if (view is android.view.ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            return android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown }
                .flatMap { owner(it)?.getAllSemanticsNodes(mergingEnabled = false).orEmpty() }
                .filter { n -> generateSequence(n.parent) { it.parent }.none { it.config.isClearingSemantics } }
        }
        fun node(tag: String) = nodes().firstOrNull { it.config.getOrElse(SemanticsProperties.TestTag) { "" } == tag }
        fun text(value: String) = nodes().firstOrNull { it.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { t -> t.text == value } }
        fun await(label: String, check: () -> Boolean) {
            val until = SystemClock.uptimeMillis() + 12000
            while (true) { var ready = false; ui { ready = check() }; if (ready) return
                check(SystemClock.uptimeMillis() < until) { "Missing $label" }; SystemClock.sleep(60) }
        }
        fun settleFrames(count: Int = 24) {
            val done = CountDownLatch(1)
            ui { var remaining = count; Choreographer.getInstance().postFrameCallback(object : Choreographer.FrameCallback {
                override fun doFrame(time: Long) {
                    if (--remaining <= 0) done.countDown() else Choreographer.getInstance().postFrameCallback(this)
                }
            }) }
            check(done.await(5, TimeUnit.SECONDS)) { "UI frames stalled" }
        }
        fun screenBounds(target: SemanticsNode): Rect {
            val root = android.view.inspector.WindowInspector.getGlobalWindowViews().last { it.isShown && it.hasWindowFocus() }
            val screen = IntArray(2); val window = IntArray(2)
            root.getLocationOnScreen(screen); root.getLocationInWindow(window)
            return target.boundsInWindow.translate((screen[0] - window[0]).toFloat(), (screen[1] - window[1]).toFloat())
        }
        fun pointer(action: Int, bounds: Rect, down: Long) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.center.x, bounds.center.y, 0)
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            try { runner.sendPointerSync(event) } finally { event.recycle() }
        }
        fun tap(find: () -> SemanticsNode) {
            var bounds = Rect.Zero
            // Popup semantics exist before their first placement and while their enter
            // animation is running. Wait for the actual touch target, then resolve it
            // again after the transition instead of tapping an unplaced semantics node.
            await("placed touch target") { runCatching {
                bounds = screenBounds(find()); bounds.width > 1 && bounds.height > 1
            }.getOrDefault(false) }
            settleFrames()
            ui { bounds = screenBounds(find()); check(bounds.width > 1 && bounds.height > 1) { "Touch target moved out of layout: $bounds" } }
            val down = SystemClock.uptimeMillis()
            pointer(MotionEvent.ACTION_DOWN, bounds, down); settleFrames(3)
            pointer(MotionEvent.ACTION_UP, bounds, down); settleFrames()
        }
        fun clickText(value: String) {
            await(value) { text(value) != null }
            tap { generateSequence(text(value)) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) } }
        }
        fun clickTag(tag: String) {
            await(tag) { node(tag) != null }; tap { requireNotNull(node(tag)) }
        }
        fun bitmap(name: String): Bitmap = requireNotNull(runner.uiAutomation.takeScreenshot()).also { image ->
            File(dir, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        fun capture(name: String) { bitmap(name).recycle() }
        fun imeInset(): Int = androidx.core.view.ViewCompat.getRootWindowInsets(activity!!.window.decorView)
            ?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom ?: 0
        fun hideKeyboard() {
            ui { val imm = app.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown }
                    .forEach { imm.hideSoftInputFromWindow(it.windowToken, 0) } }
            await("keyboard hidden") { imeInset() == 0 }; settleFrames()
        }
        fun row(label: String) = generateSequence(requireNotNull(text(label))) { it.parent }
            .first { it.config.contains(SemanticsActions.OnClick) }
        fun verifyGeometry(provider: String, state: String) {
            ui {
                val density = activity!!.resources.displayMetrics.density
                val all = nodes()
                val layouts = all.flatMap { n -> mutableListOf<TextLayoutResult>().also { n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(it) } }
                check(layouts.isNotEmpty() && layouts.all { kotlin.math.abs(it.layoutInput.density.fontScale - font) < .01f })
                val labels = buildList {
                    if (provider == TelephonyTriggers.SMS) add("接收范围")
                    if (provider in TelephonyTriggers.directed) add("电话方向")
                    if (provider == TelephonyTriggers.ENDED) add("结束范围")
                    if (provider == TelephonyTriggers.DURATION) add("时间单位")
                    add("SIM 卡"); if (state == "SLOT") add("卡槽")
                }
                val rows = labels.map { row(it).boundsInWindow }
                val gaps = rows.zipWithNext().map { (a, b) -> (b.top - a.bottom) / density }
                check(gaps.all { kotlin.math.abs(it) <= 1f }) { "$provider/$state row gaps $gaps" }
                val preference = all.first { it.config.getOrElse(FormGeometryKey) { "" } == "preferences" }.boundsInWindow
                val hint = all.first { it.config.getOrElse(DescriptionBlock) { false } }.boundsInWindow
                val groupGap = (hint.top - preference.bottom) / density
                check(kotlin.math.abs(groupGap - 12f) <= 1f) { "$provider/$state group gap $groupGap" }
                check(kotlin.math.abs(preference.left / density - 12f) <= 1f) { "page inset $preference / $density" }
                var fieldGap: Float? = null
                if (provider == TelephonyTriggers.DURATION) {
                    val field = all.first { it.config.getOrElse(FormGeometryKey) { "" } == "field" }.boundsInWindow
                    fieldGap = (preference.top - field.bottom) / density
                    check(kotlin.math.abs(fieldGap - 6f) <= 1f) { "duration field gap $fieldGap" }
                }
                val save = requireNotNull(node("node_config_save")).boundsInWindow
                check(save.height / density >= 47 && save.top >= 0 && save.bottom < activity!!.window.decorView.height)
                geometry.put(JSONObject().put("provider", provider).put("theme", theme.name).put("font", font).put("state", state)
                    .put("rowGapsDp", JSONArray(gaps)).put("groupGapDp", groupGap).put("fieldGapDp", fieldGap).put("textLayouts", layouts.size))
            }
        }
        fun recreate(scale: Float = font, orientation: Int? = null) {
            hideKeyboard()
            val previous = activity; val current = edit; val value = current?.value
            ui {
                font = scale; activity!!.intent.putExtra("ownedTelephonyFontScale", scale)
                if (orientation == null) activity!!.recreate() else activity!!.requestedOrientation = orientation
            }
            await("owned recreation") { activity !== previous && node("node_config_save") != null && kotlin.math.abs(activity!!.resources.configuration.fontScale - scale) < .01f }
            settleFrames(); check(edit === current && current?.value == value && current?.closed == false)
        }
        fun matchInput(field: String): SemanticsNode = nodes().first { n ->
            n.config.contains(SemanticsActions.SetText) && generateSequence(n) { it.parent }.any {
                it.config.getOrElse(SemanticsProperties.TestTag) { "" } == "match_$field"
            }
        }
        fun showMatch(field: String = "number") {
            ui { val list = nodes().first { it.config.contains(SemanticsActions.ScrollToIndex) }
                check(list.config[SemanticsActions.ScrollToIndex].action!!.invoke(if (field == "body") 4 else 2)) }
            settleFrames()
            await("visible matcher $field") { runCatching { matchInput(field).boundsInWindow.height > 0 }.getOrDefault(false) }
        }
        fun pixelDifference(a: Int, b: Int) = maxOf(
            kotlin.math.abs(android.graphics.Color.red(a) - android.graphics.Color.red(b)),
            kotlin.math.abs(android.graphics.Color.green(a) - android.graphics.Color.green(b)),
            kotlin.math.abs(android.graphics.Color.blue(a) - android.graphics.Color.blue(b)))
        fun pressCheck(current: NodeEditSession) {
            settleFrames()
            var bounds = Rect.Zero; var description = Rect.Zero
            ui {
                bounds = screenBounds(row("SIM 卡"))
                description = screenBounds(nodes().first { it.config.getOrElse(DescriptionBlock) { false } })
            }
            val density = activity!!.resources.displayMetrics.density
            val original = current.value
            val name = "sms-${theme.name}-press"
            val before = bitmap("$name-before")
            val down = SystemClock.uptimeMillis()
            try {
                pointer(MotionEvent.ACTION_DOWN, bounds, down); settleFrames(18)
                check(current.value == original)
                val held = bitmap("$name-held")
                try {
                    fun delta(x: Float, y: Float) = pixelDifference(
                        before.getPixel((bounds.left + x * density).toInt(), (bounds.top + y * density).toInt()),
                        held.getPixel((bounds.left + x * density).toInt(), (bounds.top + y * density).toInt()))
                    val inner = delta(14f, 10f)
                    val innerBoundary = delta(1f, 1f)
                    val outerCorner = pixelDifference(before.getPixel((bounds.left + density).toInt(), (bounds.bottom - density).toInt()),
                        held.getPixel((bounds.left + density).toInt(), (bounds.bottom - density).toInt()))
                    val hint = before.getPixel((description.left + 8 * density).toInt(), (description.top + 8 * density).toInt())
                    val backdrop = before.getPixel((description.left + 8 * density).toInt(), (description.top - 4 * density).toInt())
                    check(inner >= 3 && innerBoundary >= 3 && outerCorner <= 2) {
                        "Shared outline feedback ${theme.name}: inner=$inner internal=$innerBoundary outer=$outerCorner"
                    }
                    check(pixelDifference(hint, backdrop) >= 2) { "Description background ${theme.name}" }
                    touches.put(JSONObject().put("theme", theme.name).put("inner", inner).put("internalBoundary", innerBoundary)
                        .put("outerCorner", outerCorner).put("descriptionContrast", pixelDifference(hint, backdrop)))
                } finally { held.recycle() }
            } finally { pointer(MotionEvent.ACTION_CANCEL, bounds, down); before.recycle() }
            settleFrames(); check(current.value == original); capture("$name-cancelled")
        }
        fun open(definition: CapabilityDefinition, component: Boolean = false): NodeEditSession {
            val fragment = NodeFragment(CapabilityKind.TRIGGER, trigger = if (component)
                TriggerInstance(component = CapabilityRef(definition.id, definition.version))
                else TriggerInstance(spec = requireNotNull(definition.trigger)))
            return repo.edits.beginNode(rule.id, fragment, InsertionTarget(CapabilityKind.TRIGGER)).also { next -> ui { edit = next } }
        }
        fun discard() { val previous = edit; ui { edit = null }; runner.waitForIdleSync(); runBlocking { previous?.discard() } }
        try {
            binderChecks(passed)
            alarmChecks(app, passed)
            TelephonySourceDeviceChecks.run(app, passed, sources)
            repo.save(rule)
            parent = repo.edits.open(rule.id, rule, true)
            runBlocking { parent!!.declineRecovery() }
            val vm = HukoriViewModel(app)
            repo.runtime.value = EditorUiChecks.FakeRuntime(repo).apply { protocol = TelephonyTriggers.MIN_RUNTIME_VERSION }
            activity = runner.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            render = { activity!!.setContent {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, font)) {
                    HukoriAppTheme(themeMode = theme) {
                        edit?.let { current -> key(current.key) {
                            NodeConfigurationPage(vm, current, back = { edit = null }, saved = { edit = null }, open = {})
                        } } ?: PageList("电话与短信配置验证") {}
                    }
                }
            } }
            ui { render!!.invoke() }
            await("owned window focus") { activity!!.hasWindowFocus() }
            settleFrames()
            for (mode in listOf(HukoriThemeMode.LIGHT, HukoriThemeMode.DARK, HukoriThemeMode.MONET_LIGHT, HukoriThemeMode.MONET_DARK)) {
                for (scale in listOf(1f, 1.4f)) {
                    ui { theme = mode; font = scale }
                    for (definition in TelephonyTriggers.definitions) {
                        val current = open(definition)
                        await(definition.name) { text(definition.name) != null && text("SIM 卡") != null && node("node_config_save") != null }
                        settleFrames()
                        ui { val bounds = node("node_config_save")!!.boundsInWindow
                            check(bounds.top >= 0 && bounds.bottom <= activity!!.resources.displayMetrics.heightPixels) }
                        val image = "${definition.trigger!!.provider}-${mode.name}-$scale"
                        capture(image)
                        verifyGeometry(definition.trigger!!.provider, "ANY")
                        if (definition.trigger!!.provider == TelephonyTriggers.SMS && scale == 1f) pressCheck(current)
                        renders.put(JSONObject().put("provider", definition.trigger!!.provider).put("theme", mode.name).put("fontScale", scale).put("image", "$image.png"))
                        check(!current.modified); discard()
                        check(parent!!.working.value.triggerInstances().isEmpty())
                    }
                }
            }
            passed.put("seven_native_pages_four_themes_two_font_sizes_save_reachable_and_cancel_safe")
            passed.put("actual_touch_feedback_shared_outline_and_description_contrast_four_themes")
            ui { theme = HukoriThemeMode.LIGHT; font = 1f }
            val smsDefinition = TelephonyTriggers.definitions.first { it.trigger?.provider == TelephonyTriggers.SMS }
            val sms = open(smsDefinition)
            await("SMS") { text("接收范围") != null }
            clickText("接收范围"); clickText("包含被拦截")
            clickText("SIM 卡"); clickText("指定卡槽")
            await("slot") { text("卡槽") != null }
            clickText("卡槽"); clickText("SIM 2")
            check(TelephonyTriggers.text(sms.value.trigger!!.spec, "slot") == "1")
            check(parent!!.working.value.triggerInstances().isEmpty())
            capture("sms-configured")
            verifyGeometry(TelephonyTriggers.SMS, "SLOT")
            clickTag("node_config_save")
            await("saved child") { edit == null }
            check(parent!!.working.value.triggerInstances().single().spec.configuration["receptionScope"] == JsonPrimitive("INCLUDE_BLOCKED"))
            check(repo.getRule(rule.id) == rule)
            passed.put("sms_scope_sim_dropdown_save_only_updates_parent_draft")
            val callDefinition = TelephonyTriggers.definitions.first { it.trigger?.provider == TelephonyTriggers.CONNECTED }
            val call = open(callDefinition)
            await("call form") { text("电话方向") != null }
            clickText("电话方向"); clickText("去电")
            check(call.modified)
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            await("discard dialog") { node("node_discard_confirm") != null }
            clickText("继续编辑"); await("continue") { node("node_discard_confirm") == null }
            check(call.value.trigger!!.spec.configuration["direction"] == JsonPrimitive("OUTGOING"))
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            clickTag("node_discard_confirm"); await("discard") { edit == null }
            check(parent!!.working.value.triggerInstances().size == 1)
            passed.put("page_back_continue_and_discard_preserve_parent")
            for (definition in TelephonyTriggers.definitions) {
                val component = open(definition, component = true)
                await("component ${definition.name}") { text("SIM 卡") != null }
                clickText("SIM 卡"); clickText("指定卡槽")
                await("component slot") { text("卡槽") != null }
                check(component.value.component == null && component.value.trigger!!.spec.provider == definition.trigger!!.provider)
                discard(); check(parent!!.working.value.triggerInstances().size == 1)
            }
            passed.put("seven_pinned_builtin_references_materialize_only_inside_child_draft")
            val duration = open(TelephonyTriggers.definitions.first { it.trigger?.provider == TelephonyTriggers.DURATION })
            await("duration") { text("时间单位") != null }
            val done = CountDownLatch(1)
            ui {
                val start = SystemClock.uptimeMillis()
                Choreographer.getInstance().postFrameCallback(object : Choreographer.FrameCallback {
                    override fun doFrame(frameTimeNanos: Long) {
                        frames.put(JSONObject().put("elapsed", SystemClock.uptimeMillis() - start).put("height", node("telephony_slot_reveal")?.boundsInRoot?.height ?: 0f))
                        if (SystemClock.uptimeMillis() - start < 800) Choreographer.getInstance().postFrameCallback(this) else done.countDown()
                    }
                })
                duration.update(duration.value.copy(trigger = duration.value.trigger!!.copy(spec = duration.value.trigger!!.spec.copy(configuration = mapOf("sim" to JsonPrimitive("SLOT"))))))
            }
            check(done.await(5, TimeUnit.SECONDS))
            val heights = (0 until frames.length()).map { frames.getJSONObject(it).getDouble("height") }
            check(heights.maxOrNull()!! > 0 && heights.distinct().size > 2)
            passed.put("sim_dependent_field_has_multiple_measured_animation_frames")
            discard()
            // Real IME and text selection on every new matcher route; only owned drafts are changed.
            for (definition in TelephonyTriggers.definitions) {
                val current = open(definition)
                val provider = requireNotNull(definition.trigger).provider
                val field = if (provider == TelephonyTriggers.SMS) "sender" else "number"
                await("adaptive $provider") { node("node_config_save") != null && text("SIM 卡") != null }
                showMatch(field)
                tap { matchInput(field) }
                await("docked IME $provider") { imeInset() > 100 * activity!!.resources.displayMetrics.density }
                ui {
                    check(matchInput(field).config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("123\n测试")))
                }
                await("matcher text applied") { matchInput(field).config.getOrNull(SemanticsProperties.EditableText)?.text == "123\n测试" }
                ui {
                    check(matchInput(field).config[SemanticsActions.SetSelection].action!!.invoke(0, 3, false))
                }
                settleFrames()
                ui {
                    val save = node("node_config_save")!!.boundsInWindow
                    val input = matchInput(field).boundsInWindow
                    val available = activity!!.window.decorView.height - imeInset()
                    check(save.bottom < available && input.height > 20 && input.top < available)
                    adaptive.put(JSONObject().put("provider", provider).put("imeInset", imeInset()).put("availableHeight", available)
                        .put("inputHeight", input.height).put("saveBottom", save.bottom))
                }
                capture("$provider-ime")
                hideKeyboard()
                clickTag("input_tools_匹配内容（每行一条，留空不限）")
                await("input tools") { node("reference_tools_dialog") != null }
                runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                await("input tools closed") { node("reference_tools_dialog") == null }
                hideKeyboard()
                var late: ((AnnotatedString) -> Boolean)? = null
                ui { late = matchInput(field).config[SemanticsActions.SetText].action }
                val before = parent!!.working.value
                runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                await("discard with selection") { node("node_discard_confirm") != null }
                clickTag("node_discard_confirm"); await("selection draft closed") { edit == null }
                ui { late?.invoke(AnnotatedString("late")) }; settleFrames()
                check(current.closed && parent!!.working.value == before && repo.getRule(rule.id) == rule)
            }
            passed.put("seven_matcher_routes_real_ime_selection_tool_close_cancel_and_late_input_guard")
            val rotating = open(callDefinition)
            await("rotation form") { text("电话方向") != null }; clickText("电话方向"); clickText("去电")
            recreate(1.4f)
            recreate(orientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
            capture("connected-landscape-large")
            ui { val save = node("node_config_save")!!.boundsInWindow; check(save.top >= 0 && save.bottom <= activity!!.window.decorView.height) }
            check(rotating.value.trigger!!.spec.configuration["direction"] == JsonPrimitive("OUTGOING"))
            recreate(orientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            recreate(1f); discard()
            passed.put("rotation_and_large_font_recreation_preserve_unconfirmed_child_and_save_reachability")

            val reversing = open(smsDefinition)
            await("reverse form") { text("接收范围") != null }; settleFrames()
            val reverseFrames = JSONArray(); val reversed = CountDownLatch(1); var frameFailure: Throwable? = null
            ui {
                var count = 0
                Choreographer.getInstance().postFrameCallback(object : Choreographer.FrameCallback {
                    override fun doFrame(time: Long) {
                        try {
                            val h = node("telephony_slot_reveal")?.boundsInWindow?.height ?: 0f
                            reverseFrames.put(JSONObject().put("frame", count).put("height", h))
                            if (count in listOf(0, 3, 6, 35)) {
                                val value = if (count == 0 || count == 6) "SLOT" else "ANY"
                                val trigger = requireNotNull(reversing.value.trigger)
                                reversing.update(reversing.value.copy(trigger = trigger.copy(spec = trigger.spec.copy(configuration = trigger.spec.configuration + ("sim" to JsonPrimitive(value))))))
                            }
                            if (++count < 85) Choreographer.getInstance().postFrameCallback(this) else reversed.countDown()
                        } catch (t: Throwable) { frameFailure = t; reversed.countDown() }
                    }
                })
            }
            check(reversed.await(5, TimeUnit.SECONDS)); frameFailure?.let { throw it }
            val reverseHeights = (0 until reverseFrames.length()).map { reverseFrames.getJSONObject(it).getDouble("height") }
            check(reverseHeights.maxOrNull()!! > 0 && reverseHeights.last() == 0.0 && reverseHeights.distinct().size > 4)
            frames.put(JSONObject().put("rapidReversal", reverseFrames))
            verifyGeometry(TelephonyTriggers.SMS, "ANY")
            capture("sms-reversed-collapsed"); discard()
            passed.put("rapid_sim_reversal_retains_intermediate_frames_and_zero_height_spacing")
            File(dir, "result.json").writeText(JSONObject().put("passed", passed).put("renders", renders).put("frames", frames).put("sources", sources)
                .put("geometry", geometry).put("touches", touches).put("adaptive", adaptive).put("failed", 0).toString(2))
            runner.finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "HUKORI_TELEPHONY passed=${passed.length()} renders=${renders.length()} failed=0"); putString("artifacts", dir.path) })
        } catch (t: Throwable) {
            capture("failure")
            File(dir, "result.json").writeText(JSONObject().put("passed", passed).put("renders", renders).put("frames", frames).put("sources", sources)
                .put("geometry", geometry).put("touches", touches).put("adaptive", adaptive).put("failed", 1).put("error", t.stackTraceToString()).toString(2))
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stack", t.stackTraceToString()); putString("artifacts", dir.path) })
        } finally {
            discard(); repo.runtime.value = null; ui { app.unregisterActivityLifecycleCallbacks(life); activity?.finish() }; runBlocking { parent?.discard() }
            if (parent != null) repo.delete(rule.id)
        }
    }

    private fun binderChecks(passed: JSONArray) {
        val identity = HookPeerIdentity(Process.myUid(), Process.myPid(), 0, "com.android.phone", setOf("com.android.phone"))
        val sms = HookPlanOwner("sms", 3, HookSpec(packageName = identity.process, processName = identity.process,
            className = "owned.Fixture", methodName = "sms"), TelephonyTriggers.SMS, smsNormal = true, smsBlocked = true)
        val method = sms.copy(id = "method", provider = "", smsNormal = false, smsBlocked = false)
        val received = AtomicInteger()
        HookPeerHub({ identity }, { _, _ -> received.incrementAndGet() }).use { hub ->
            hub.publish(9, 10, listOf(sms, method))
            val request = P.Request.newBuilder().setVersion(1).setOperation("hook-plan:${TelephonyTriggers.MIN_RUNTIME_VERSION}").build().toByteArray()
            val page = P.HookPlan.parseFrom(hub.page(identity.copy(uid = 1001), request))
            check(page.ownersCount == 1 && page.getOwners(0).provider == TelephonyTriggers.SMS && page.getOwners(0).smsBlocked)
            val channel = hub.connect(Binder())
            check(P.HookPlan.parseFrom(channel.getPlan(request)).ownersCount == 0)
            channel.reportErrors(arrayOf(sms.id), arrayOf(""))
            check("phone:${TelephonyTriggers.SMS}" in hub.diagnostics())
            val forged = P.Event.newBuilder().setRuleId(sms.id).setRevision(3).setUserId(10).setPackageName(identity.process)
                .setProcessName(identity.process).setMethod(sms.spec.methodName).setTriggerEvent(com.google.protobuf.ByteString.copyFromUtf8("{}")).build()
            channel.submit(P.Events.newBuilder().addEvents(forged).build().toByteArray())
            check(received.get() == 0 && hub.rejected.get() == 1L)
            channel.close(); check(hub.activeSessions == 0)
        }
        passed.put("actual_local_binder_rejects_phone_name_without_phone_uid_and_cleans_session")
    }

    private fun alarmChecks(context: Context, passed: JSONArray) {
        val type = Class.forName("com.hewei.hukori.hook.ScreenDeadlineAlarm")
        val failures = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val fail: (Throwable) -> Unit = { failures += it }
        val alarm = type.getDeclaredConstructor(Context::class.java, String::class.java, Function1::class.java)
            .apply { isAccessible = true }.newInstance(context, "telephony-owned-test", fail)
        val replace = type.getDeclaredMethod("replace", java.lang.Long::class.java, kotlin.jvm.functions.Function0::class.java).apply { isAccessible = true }
        val old = AtomicInteger(); val fired = CountDownLatch(1)
        try {
            val at = SystemClock.elapsedRealtime() + 1200
            val first: () -> Unit = { old.incrementAndGet() }
            val latest: () -> Unit = { fired.countDown() }
            replace.invoke(alarm, at, first); replace.invoke(alarm, at, latest)
            check(fired.await(8, TimeUnit.SECONDS)); check(old.get() == 0)
            replace.invoke(alarm, SystemClock.elapsedRealtime() + 60000, first)
            replace.invoke(alarm, null, first)
        } finally { (alarm as AutoCloseable).close() }
        check(failures.isEmpty()) { failures.toString() }
        passed.put("actual_alarm_same_deadline_uses_latest_callback_cancel_and_worker_close")
    }
}
