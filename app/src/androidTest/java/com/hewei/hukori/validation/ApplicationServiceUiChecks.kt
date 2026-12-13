package com.hewei.hukori.validation

import android.app.Application
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.Choreographer
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.semantics.*
import com.hewei.hukori.*
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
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
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text

/** Isolated app-action editor; the runtime is fake and no application/system action executes. */
object ApplicationServiceUiChecks {
    const val PACKAGE = "com.hewei.hukori.appservices.editorcheck"
    @JvmStatic fun startup(runner: Instrumentation) {
        check(runner.targetContext.packageName == PACKAGE)
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            runCatching { File(runner.targetContext.cacheDir, "app-services-ui-uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
    }
    @JvmStatic @JvmOverloads fun run(runner: Instrumentation, phase: String = "all") {
        require(phase in setOf("all", "interactions", "press"))
        check(runner.targetContext.packageName == PACKAGE)
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository; val vm = HukoriViewModel(app)
        val dir = File(app.getExternalFilesDir(null), "app-services-ui-${System.currentTimeMillis()}").apply { mkdirs() }
        val results = JSONArray()
        var activity: MainActivity? = null
        var installContent: (() -> Unit)? = null
        var recreation: CountDownLatch? = null
        val life = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(value: Activity) {
                if(value is MainActivity && value !== activity) { activity = value; installContent?.invoke(); recreation?.countDown() }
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
        var appearance by mutableStateOf(UiAppearance.GLASS)
        var failure: Throwable? = null
        val cleanup = JSONArray()
        var scale = 1f
        var picker by mutableStateOf<String?>(null)
        val collections = mutableStateListOf<Route.NodeCollection>()
        val rule = RuleDefinition(id = "app-services-ui-${UUID.randomUUID()}", name = "应用与服务界面验证", enabled = false, automatic = false, hook = null, actions = emptyList())
        var parent: CommandEditSession? = null
        fun ui(block: () -> Unit) { var error: Throwable? = null; runner.runOnMainSync { try { block() } catch(t: Throwable) { error = t } }; error?.let { throw it } }
        fun frames(count: Int = 48, minimumMillis: Long = 0, sample: (() -> Unit)? = null) {
            val latch = CountDownLatch(1)
            var failure: Throwable? = null
            lateinit var callback: Choreographer.FrameCallback
            ui {
                var remaining = count
                val started = android.os.SystemClock.uptimeMillis()
                callback = object : Choreographer.FrameCallback { override fun doFrame(time: Long) {
                    try { sample?.invoke() } catch(t: Throwable) { failure = t; latch.countDown(); return }
                    if(--remaining <= 0 && android.os.SystemClock.uptimeMillis() - started >= minimumMillis) latch.countDown()
                    else Choreographer.getInstance().postFrameCallback(this)
                } }
                Choreographer.getInstance().postFrameCallback(callback)
            }
            try { check(latch.await(10, TimeUnit.SECONDS)) { "Owned UI frames timed out" } }
            finally { ui { Choreographer.getInstance().removeFrameCallback(callback) } }
            failure?.let { throw it }; runner.waitForIdleSync()
        }
        fun locatedNodes(): List<Pair<android.view.View, SemanticsNode>> {
            fun owner(view: android.view.View): SemanticsOwner? {
                if(view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView") return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is android.view.ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            return WindowInspector.getGlobalWindowViews().filter { it.isShown }.flatMap { root ->
                root.keepScreenOn = true
                owner(root)?.getAllSemanticsNodes(false).orEmpty().filter { node ->
                    generateSequence(node.parent) { it.parent }.none { it.config.isClearingSemantics }
                }.map { root to it }
            }
        }
        fun nodes() = locatedNodes().map { it.second }.filter { it.boundsInWindow.width > 0 && it.boundsInWindow.height > 0 }
        fun field(label: String): Pair<android.view.View, SemanticsNode> {
            val entries = locatedNodes()
            val area = entries.last { it.second.config.getOrElse(SemanticsProperties.TestTag) { "" } == "reference_input_$label" }
            return entries.last { (root, node) -> root === area.first && SemanticsActions.SetText in node.config &&
                generateSequence(node) { it.parent }.any { it.id == area.second.id } }
        }
        fun configureFont(font: Float) {
            if(kotlin.math.abs(activity!!.resources.configuration.fontScale - font) > .01f) {
                val resumed = CountDownLatch(1)
                ui { recreation = resumed; activity!!.intent.putExtra("ownedApplicationServicesFontScale", font); activity!!.recreate() }
                try { check(resumed.await(10, TimeUnit.SECONDS)) { "Font configuration recreation missing" } }
                finally { ui { recreation = null } }
            }
            ui { check(kotlin.math.abs(activity!!.resources.configuration.fontScale - font) < .01f) }
            scale = font; frames()
        }
        fun orient(landscape: Boolean) {
            val expected = if(landscape) android.content.res.Configuration.ORIENTATION_LANDSCAPE else android.content.res.Configuration.ORIENTATION_PORTRAIT
            if(activity!!.resources.configuration.orientation == expected) return
            val resumed = CountDownLatch(1)
            ui { recreation = resumed; activity!!.requestedOrientation = if(landscape) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            try { check(resumed.await(10, TimeUnit.SECONDS)) { "Owned Activity rotation missing" } }
            finally { ui { recreation = null } }
            frames(); ui { check(activity!!.resources.configuration.orientation == expected) }
        }
        fun screenBounds(item: Pair<android.view.View, SemanticsNode>): android.graphics.RectF {
            val (root, node) = item
            val screen = IntArray(2).also(root::getLocationOnScreen)
            val window = IntArray(2).also(root::getLocationInWindow)
            val b = node.boundsInWindow
            return android.graphics.RectF(b.left + screen[0] - window[0], b.top + screen[1] - window[1],
                b.right + screen[0] - window[0], b.bottom + screen[1] - window[1])
        }
        fun sendTouch(action: Int, down: Long, x: Float, y: Float) {
            if(action == android.view.MotionEvent.ACTION_DOWN) ui {
                check(WindowInspector.getGlobalWindowViews().any { it.isShown && it.hasWindowFocus() }) { "Owned UI lost input focus" }
            }
            val event = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            try { check(runner.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        fun reveal(find: () -> Pair<android.view.View, SemanticsNode>): Boolean {
            var anyMoved = false
            // Bounded layout corrections after an explicit user gesture; no background state loop.
            repeat(3) {
                var moved = false
                ui {
                    val target = find().second
                    val scroller = generateSequence(target.parent) { it.parent }.firstOrNull { SemanticsActions.ScrollBy in it.config }
                    if(scroller != null) {
                        val b = target.layoutInfo.coordinates.boundsInWindow(clipBounds = false); val viewport = scroller.boundsInWindow
                        val delta = when { b.bottom > viewport.bottom -> b.bottom - viewport.bottom
                            b.top < viewport.top -> b.top - viewport.top; else -> 0f }
                        if(kotlin.math.abs(delta) > 1f) { check(scroller.config[SemanticsActions.ScrollBy].action!!.invoke(0f, delta)); moved = true }
                    }
                }
                if(!moved) return anyMoved
                anyMoved = true
                frames()
            }
            return anyMoved
        }
        fun clickTag(tag: String) {
            File(dir, "steps.txt").appendText("click:$tag\n")
            reveal { locatedNodes().lastOrNull { it.second.config.getOrElse(SemanticsProperties.TestTag) { "" } == tag }
                ?: error("Click target missing: $tag; visible tags=" + locatedNodes().mapNotNull { it.second.config.getOrNull(SemanticsProperties.TestTag) }) }
            ui {
                val entries = locatedNodes()
                val (root, target) = entries.last { it.second.config.getOrElse(SemanticsProperties.TestTag) { "" } == tag }
                // Miuix Card exposes the tag on its container and the click on a child.
                // Choose the unique closest click within that exact tagged subtree, so a
                // nested manage icon or another window cannot silently replace the target.
                val candidates = entries.mapNotNull { (owner, node) ->
                    if(owner !== root || SemanticsActions.OnClick !in node.config) return@mapNotNull null
                    val ancestors = generateSequence(node) { it.parent }.toList()
                    val depth = ancestors.indexOfFirst { it.id == target.id }
                    if(depth < 0) null else depth to node
                }
                val depth = candidates.minOfOrNull { it.first } ?: error("No click action within tag: $tag")
                val action = candidates.filter { it.first == depth }.single().second
                check(action.config[SemanticsActions.OnClick].action!!.invoke())
            }; frames()
        }
        fun capture(id: String) {
            val screenshot = requireNotNull(runner.uiAutomation.takeScreenshot())
            try { File(dir, "$id.png").outputStream().use { screenshot.compress(Bitmap.CompressFormat.PNG, 100, it) } } finally { screenshot.recycle() }
        }
        fun open(def: CapabilityDefinition, component: Boolean = false, values: Map<String, JsonPrimitive> = emptyMap()): NodeEditSession {
            val fragment = NodeFragment(def.kind, node = if(component) ScriptNode(component = CapabilityRef(def.id, def.version, values))
                else def.script!!.copy(id = UUID.randomUUID().toString(), configuration = values))
            val session = repo.edits.beginNode(rule.id, fragment, InsertionTarget(def.kind))
            ui { edit = session }; frames()
            return session
        }
        fun inspect(id: String) {
            val geometry = JSONArray()
            ui {
                val located = locatedNodes()
                val visible = located.map { it.second }
                val saveRoot = located.last { it.second.config.getOrElse(SemanticsProperties.TestTag) { "" } == "node_config_save" ||
                    it.second.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }.contains("保存节点") }.first
                val layouts = mutableListOf<TextLayoutResult>()
                located.filter { it.first === saveRoot }.forEach { it.second.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts) }
                check(layouts.isNotEmpty() && layouts.all { kotlin.math.abs(it.layoutInput.density.fontScale - scale) < .01f }) {
                    "Actual window fontScale differs: $id / ${layouts.map { it.layoutInput.density.fontScale }}"
                }
                File(dir, "$id-semantics.txt").writeText(visible.joinToString("\n") { "${it.boundsInWindow} ${it.config}" })
                check(visible.any { it.config.getOrElse(SemanticsProperties.TestTag) { "" } == "node_config_save" || it.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }.contains("保存节点") }) { "Save control missing: $id" }
                val rows = visible.filter { it.config.getOrElse(PreferenceContourKey) { "" } == "row" }.sortedBy { it.boundsInWindow.top }
                if(id.startsWith(ApplicationServices.FOCUS + "-")) {
                    check(rows.size >= 2) { "Focus form preference contours missing: $id" }
                    check(kotlin.math.abs(rows[1].boundsInWindow.top - rows[0].boundsInWindow.bottom) <= 1.1f) {
                        "Adjacent focus choices must have 0dp gap: $id"
                    }
                }
                fun kind(node: SemanticsNode): String? = when {
                    node.config.getOrElse(PreferenceContourKey) { "" } == "row" -> "row"
                    node.config.getOrElse(PreferenceContourKey) { "" } == "surface" -> "surface"
                    node.config.getOrElse(FormGeometryKey) { "" } == "field" ||
                        node.config.getOrElse(FormContentKindKey) { "" } == FormContentKind.FIELD.name -> "field"
                    node.config.getOrElse(DescriptionBlock) { false } -> "section"
                    else -> null
                }
                val ownWindow = located.filter { it.first === saveRoot }.map { it.second }
                val controls = ownWindow.filter { node ->
                    kind(node) != null && node.boundsInWindow.width > 0 && node.boundsInWindow.height > 0 &&
                        node.boundsInWindow.height >= node.size.height - 1f &&
                        generateSequence(node.parent) { it.parent }.none { kind(it) in setOf("row", "surface", "field", "section") }
                }
                val density = saveRoot.resources.displayMetrics.density
                for (before in controls) {
                    val bounds = before.boundsInWindow
                    val after = controls.filter { candidate -> candidate.id != before.id &&
                        candidate.boundsInWindow.top >= bounds.bottom - 1f &&
                        kotlin.math.abs(candidate.boundsInWindow.left - bounds.left) < 2 * density &&
                        kotlin.math.abs(candidate.boundsInWindow.right - bounds.right) < 2 * density
                    }.minByOrNull { it.boundsInWindow.top } ?: continue
                    // A visible heading/action between controls creates a real section boundary.
                    if (ownWindow.any { node ->
                        val area = node.boundsInWindow
                        (SemanticsProperties.Text in node.config || SemanticsActions.OnClick in node.config) &&
                            area.height > 0 && area.left < bounds.right && area.right > bounds.left &&
                            area.top >= bounds.bottom + 1 && area.bottom <= after.boundsInWindow.top - 1
                    }) continue
                    val expected = when {
                        kind(before) == "row" && kind(after) == "row" -> 0f
                        kind(before) == "section" || kind(after) == "section" -> 12f
                        kind(before) == "field" || kind(after) == "field" -> 6f
                        else -> 12f
                    }
                    val gap = (after.boundsInWindow.top - bounds.bottom) / density
                    geometry.put(JSONObject().put("from", kind(before)).put("to", kind(after))
                        .put("gapDp", gap).put("expectedDp", expected))
                    check(kotlin.math.abs(gap - expected) < .75f) {
                        "Form spacing differs in $id: ${kind(before)} -> ${kind(after)}, $gap dp expected $expected dp"
                    }
                }
                for(row in rows) {
                    val b = row.boundsInWindow
                    geometry.put(JSONObject().put("left", b.left).put("top", b.top).put("right", b.right).put("bottom", b.bottom))
                }
            }
            capture(id); results.put(JSONObject().put("id", id).put("theme", theme).put("fontScale", scale).put("appearance", appearance.name).put("rows", geometry))
        }
        // Read every declared input in the real form, moving only its owning scroller.
        fun inspectForm(id: String, definition: CapabilityDefinition) {
            inspect("$id-top")
            val reached = JSONArray()
            var segment = 0
            fun locate(label: String, tag: String? = null): Pair<android.view.View, SemanticsNode> {
                val entries = locatedNodes()
                val found = entries.last { (_, node) ->
                    if(tag != null) node.config.getOrElse(SemanticsProperties.TestTag) { "" } == tag
                    else node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == label }
                }
                if(tag != null) return found
                val clickArea = generateSequence(found.second) { it.parent }.firstOrNull { SemanticsActions.OnClick in it.config }
                    ?: error("Choice has no clickable owner: $id / $label")
                return found.first to clickArea
            }
            for(parameter in definition.parameters.filter { it.key != "spec" && it.key != ApplicationPackageTargets.SET_IDS }) {
                val label = parameter.label + if(parameter.required) " *" else ""
                val tag = if(parameter.type in setOf(ParameterType.TEXT, ParameterType.INTEGER, ParameterType.DECIMAL)) "reference_input_$label" else null
                if(reveal { locate(label, tag) }) inspect("$id-segment-${++segment}")
                ui {
                    val (root, node) = locate(label, tag)
                    check(node.boundsInWindow.height > 0 && node.boundsInWindow.height >= node.size.height - 1f) {
                        "Declared field is not fully readable: $id / $label"
                    }
                    reached.put(JSONObject().put("key", parameter.key).put("label", label)
                        .put("bounds", node.boundsInWindow.toString()).put("fontScale", root.resources.configuration.fontScale))
                }
            }
            if(definition.script?.provider in ApplicationServices.intentActions) {
                if(reveal { locate("Extras", "collection_link_extras") }) inspect("$id-segment-${++segment}")
                ui {
                    val node = locate("Extras", "collection_link_extras").second
                    check(node.boundsInWindow.height >= node.size.height - 1f && node.boundsInWindow.height > 0)
                }
            }
            results.put(JSONObject().put("id", "$id-all-fields").put("fields", reached)
                .put("scrollSegments", segment).put("expectedFields", definition.parameters.count { it.key != "spec" && it.key != ApplicationPackageTargets.SET_IDS }))
        }
        // OnDraw runs before Compose may perform its final measure. Post to the owning
        // UI queue and read after that traversal; do not use pre-draw geometry as evidence.
        fun samplePanelDraws(id: String, action: () -> Unit, afterSample: ((Float) -> Unit)? = null): List<Pair<Long, Float>> {
            val samples = mutableListOf<Pair<Long, Float>>()
            val done = CountDownLatch(1)
            val pending = mutableSetOf<Runnable>()
            var alive = true
            var error: Throwable? = null
            lateinit var root: android.view.View
            lateinit var observer: android.view.ViewTreeObserver
            lateinit var listener: android.view.ViewTreeObserver.OnDrawListener
            var registered = false
            var initialized = false
            val finish = Runnable { alive = false; done.countDown() }
            fun height(): Float = locatedNodes().last { (view, node) -> view === root &&
                node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "reference_panel_content"
            }.second.boundsInWindow.height
            try {
                ui {
                    root = locatedNodes().last { it.second.config.getOrElse(SemanticsProperties.TestTag) { "" } == "reference_panel_content" }.first
                    initialized = true
                    observer = root.viewTreeObserver
                    samples += System.nanoTime() to height()
                    listener = android.view.ViewTreeObserver.OnDrawListener {
                        if(alive) try {
                            val drawTime = System.nanoTime()
                            lateinit var read: Runnable
                            read = Runnable {
                                pending.remove(read)
                                if(alive) try {
                                    check(samples.size < 512) { "Draw evidence budget exceeded: $id" }
                                    val value = height()
                                    check(value.isFinite() && value > 0f) { "Input panel disappeared during transition: $id" }
                                    samples += drawTime to value
                                    afterSample?.invoke(value)
                                } catch(t: Throwable) { error = t; alive = false; done.countDown() }
                            }
                            pending += read
                            check(root.post(read))
                        } catch(t: Throwable) { error = t; alive = false; done.countDown() }
                    }
                    observer.addOnDrawListener(listener)
                    registered = true
                    check(root.postDelayed(finish, 1500))
                }
                action(); check(done.await(5, TimeUnit.SECONDS)) { "Draw measurement did not finish: $id" }
            }
            finally { ui {
                alive = false
                try { if(registered && observer.isAlive) observer.removeOnDrawListener(listener) }
                finally {
                    if(initialized) {
                        root.removeCallbacks(finish)
                        pending.forEach { root.removeCallbacks(it) }
                    }
                    pending.clear()
                }
            } }
            error?.let { throw it }
            frames(2)
            ui { samples += System.nanoTime() to height() }
            val first = samples.first().first
            File(dir, "$id-frames.json").writeText(JSONArray(samples.map { (time, value) ->
                JSONObject().put("elapsedNs", time - first).put("heightPx", value)
            }).toString(2))
            return samples
        }
        fun panelTransition(id: String, opening: Boolean, samples: List<Pair<Long, Float>>) {
            val start = samples.first().second; val end = samples.last().second
            check(if(opening) end > start + 10f else start > end + 10f) { "Panel target size did not change: $id" }
            val distance = end - start
            val middle = samples.filter { (_, height) -> ((height - start) / distance) in .1f.. .9f }
            check(middle.map { it.second }.distinct().size >= 2) { "No distinct drawn intermediate sizes: $id" }
            val middleMs = (middle.last().first - middle.first().first) / 1_000_000.0
            check(middleMs > 0) { "Intermediate sizes were not from separate draws: $id" }
            results.put(JSONObject().put("id", id).put("frameEvidence", "$id-frames.json")
                .put("opening", opening).put("startHeight", start).put("endHeight", end)
                .put("middleFrames", middle.size).put("middleMs", middleMs)
                .put("measurement", "geometry read after real draw traversal; not GPU/presentation timing"))
        }
        fun dismiss(session: NodeEditSession) {
            runBlocking { if(!session.closed) session.discard() }; ui { edit = null; picker = null }; frames()
        }
        app.registerActivityLifecycleCallbacks(life)
        try {
            repo.save(rule); parent = repo.edits.open(rule.id, rule, true); runBlocking { parent!!.declineRecovery() }
            repo.runtime.value = EditorUiChecks.FakeRuntime(repo).apply { protocol = com.hewei.hukori.ipc.Protocol.RUNTIME_VERSION }
            installContent = {
                activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                activity!!.setShowWhenLocked(true); activity!!.setTurnScreenOn(true)
                activity!!.setContent {
                    HukoriAppTheme(parseThemeModeOrDefault(theme), appearance = AppearancePreferences(uiAppearance = appearance)) {
                        CompositionLocalProvider(LocalOpenApplicationPicker provides { picker = it }) {
                            val current = edit
                            fun navigate(route: Route) { check(route is Route.NodeCollection); collections.add(route) }
                            if(collections.isNotEmpty()) {
                                val route = collections.last()
                                // Production NavDisplay gives each route its own composition identity.
                                // The isolated host must not reuse a manager's remembered state for its child.
                                key(route) { NodeCollectionPage(vm, route, back={
                                    check(collections.lastOrNull() == route) { "Stale collection back callback" }
                                    collections.removeAt(collections.lastIndex)
                                }, open=::navigate) }
                            }
                            else if(picker != null) ApplicationPickerPage(vm, picker!!, back = { picker = null })
                            else if(current != null && nodePresentation(current.value, current.value.component?.let(repo::cachedCapability)) == NodePresentation.PAGE)
                                NodeConfigurationPage(vm, current, back = { edit = null }, saved = { edit = null }, open = ::navigate)
                            else Scaffold { Text("应用与服务界面验证", Modifier.fillMaxSize()) }
                            NodeConfigurationSheet(vm, current?.takeIf { nodePresentation(it.value, it.value.component?.let(repo::cachedCapability)) == NodePresentation.SHEET }, visible = picker == null && collections.isEmpty()) { edit = null }
                        }
                    }
                }
            }
            runner.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            frames()
            if(phase != "press") {
            val definitions = ApplicationServices.definitions
            if(phase == "all") for(style in UiAppearance.entries) for(font in listOf(1f, 1.6f)) for(mode in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) {
                configureFont(font); ui { theme = mode; appearance = style }; frames()
                for(def in definitions) {
                    val before = parent!!.working.value
                    val session = open(def)
                    inspectForm("${def.script!!.provider}-$style-$mode-$font", def)
                    if(nodePresentation(session.value, def) == NodePresentation.SHEET) {
                        clickTag("node_config_cancel"); check(session.closed)
                    } else dismiss(session)
                    check(parent!!.working.value == before) { "Cancelling published a node: ${def.id}" }
                }
            }
            configureFont(1f); ui { theme = "LIGHT"; appearance = UiAppearance.GLASS }
            val variants = listOf(
                ApplicationServices.FOCUS to mapOf("lifetime" to JsonPrimitive("PERSISTENT"), "focusId" to JsonPrimitive("fixture")),
                ApplicationServices.START_SERVICE to mapOf("mode" to JsonPrimitive("FOREGROUND"), "component" to JsonPrimitive("$PACKAGE/.Fixture")),
                ApplicationServices.SIM to mapOf("selector" to JsonPrimitive("SUBSCRIPTION"), "target" to JsonPrimitive("8"), "operation" to JsonPrimitive("ENABLE")),
                ApplicationServices.MEMORY to mapOf("compare" to JsonPrimitive("EQ"), "value" to JsonPrimitive("1.5"), "unit" to JsonPrimitive("GIB")))
            variants.forEachIndexed { index, (provider, values) ->
                val def = requireNotNull(SystemControls.definition(provider)); val session = open(def, values = values)
                inspect("variant-$index"); dismiss(session)
            }
            val targetDef = requireNotNull(SystemControls.definition(ApplicationServices.SUSPEND))
            val backNode = open(targetDef, values = mapOf("packages" to JsonPrimitive(PACKAGE)))
            fun ownedBack() {
                ui { check(activity?.hasWindowFocus() == true) { "Owned editor lost focus" } }
                runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK); frames()
            }
            ui { picker = backNode.key }; frames(); ownedBack()
            ui { check(picker == null) { "Unchanged selection did not close on back" } }
            check(!backNode.closed && backNode.value.node!!.configuration["packages"] == JsonPrimitive(PACKAGE))
            ui { picker = backNode.key }; frames()
            ui {
                val field = nodes().first { it.config.getOrElse(SemanticsProperties.EditableText) { androidx.compose.ui.text.AnnotatedString("") }.text == PACKAGE }
                check(field.config[SemanticsActions.SetText].action!!.invoke(androidx.compose.ui.text.AnnotatedString(PACKAGE + "\napp.discarded")))
            }
            frames()
            var lateInput: ((androidx.compose.ui.text.AnnotatedString) -> Boolean)? = null
            ui {
                val field = nodes().first { it.config.getOrElse(SemanticsProperties.EditableText) { androidx.compose.ui.text.AnnotatedString("") }.text == PACKAGE + "\napp.discarded" }
                lateInput = field.config[SemanticsActions.SetText].action
                check(field.config[SemanticsActions.SetSelection].action!!.invoke(0, PACKAGE.length, false))
            }
            clickTag("input_tools_应用包名 / 每行一个")
            clickTag("reference_tools_close")
            ui { activity!!.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                .hideSoftInputFromWindow(activity!!.window.decorView.windowToken, 0) }
            frames()
            // Selection handles/action mode can consume Android BACK before page navigation.
            // Use the actual page back button while selection is still present; unchanged BACK
            // remains covered above and the IME/selection case is exercised below.
            ui {
                val icon = nodes().last { it.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }.contains("返回") }
                val action = generateSequence(icon) { it.parent }.first { SemanticsActions.OnClick in it.config }
                check(action.config[SemanticsActions.OnClick].action!!.invoke())
            }
            frames(); clickTag("node_discard_confirm")
            ui { lateInput!!.invoke(androidx.compose.ui.text.AnnotatedString("app.late")) }
            frames()
            ui { check(picker == null) }
            check(backNode.value.node!!.configuration["packages"] == JsonPrimitive(PACKAGE))
            dismiss(backNode); check(parent!!.working.value.actions.isEmpty())
            results.put(JSONObject().put("id", "child-system-back-unchanged-and-changed-discard"))
            val pickerNode = open(targetDef, values = mapOf("packages" to JsonPrimitive(PACKAGE)))
            ui { picker = pickerNode.key }; frames()
            ui {
                val field = nodes().first { it.config.getOrElse(SemanticsProperties.EditableText) { androidx.compose.ui.text.AnnotatedString("") }.text == PACKAGE }
                check(field.config[SemanticsActions.SetText].action!!.invoke(androidx.compose.ui.text.AnnotatedString(PACKAGE + "\napp.second")))
            }
            frames(); capture("picker-multiple")
            val resumed = CountDownLatch(1)
            ui { recreation = resumed; activity!!.recreate() }
            check(resumed.await(10, TimeUnit.SECONDS)) { "Owned picker activity did not recreate" }
            frames()
            ui {
                recreation = null
                check(nodes().any { it.config.getOrElse(SemanticsProperties.EditableText) { androidx.compose.ui.text.AnnotatedString("") }.text == PACKAGE + "\napp.second" }) { "Picker draft lost on recreation" }
            }
            capture("picker-recreated")
            results.put(JSONObject().put("id", "picker-recreation-retains-unconfirmed-selection"))
            clickTag("application_action_picker_save")
            check(pickerNode.value.node!!.configuration["packages"] == JsonPrimitive(PACKAGE + "\napp.second"))
            check(parent!!.working.value.actions.isEmpty())
            dismiss(pickerNode); check(parent!!.working.value.actions.isEmpty())
            check(repo.getRule(rule.id).actions.isEmpty())
            results.put(JSONObject().put("id", "child-confirm-parent-discard"))
            ApplicationServices.definitions.forEach { def ->
                val before = parent!!.working.value; val session = open(def, component = true)
                inspectForm("component-${def.script!!.provider}", def); dismiss(session); check(parent!!.working.value == before)
            }
            configureFont(1f); ui { theme = "LIGHT" }; frames()
            fun fillReference(label: String, value: String) {
                ui {
                    val area = nodes().single { it.config.getOrElse(SemanticsProperties.TestTag) { "" } == "reference_input_$label" }.boundsInWindow
                    val field = nodes().first { SemanticsActions.SetText in it.config && area.contains(it.boundsInWindow.center) }
                    check(field.config[SemanticsActions.SetText].action!!.invoke(androidx.compose.ui.text.AnnotatedString(value)))
                }; frames()
            }
            for(component in listOf(false, true)) {
                val intentDef = requireNotNull(SystemControls.definition(ApplicationServices.START_ACTIVITY))
                val intentNode = open(intentDef, component, mapOf("component" to JsonPrimitive("$PACKAGE/.Fixture")))
                ui { val scroller = nodes().first { SemanticsActions.ScrollBy in it.config }
                    check(scroller.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 10000f)) }; frames()
                clickTag("collection_link_extras"); check(collections.size == 1)
                clickTag("collection_add"); check(collections.size == 2)
                fillReference("Extra 键", "discarded")
                val discardedChild = requireNotNull(repo.edits.nodeEdit(collections.last().editKey))
                check(discardedChild.modified) { "New Extra child must be dirty before Android BACK" }
                File(dir, "steps.txt").appendText("extra-child-before-back:${collections.last()} dirty=${discardedChild.modified} closed=${discardedChild.closed}\n")
                ownedBack()
                File(dir, "steps.txt").appendText("extra-child-after-back:routes=${collections.size} ask=${discardedChild.confirmExit.value} closed=${discardedChild.closed}\n")
                clickTag("node_discard_confirm"); check(collections.size == 1)
                val manager = requireNotNull(repo.edits.nodeEdit(collections.last().editKey))
                check(ApplicationServices.extras(manager.value.node!!).extras.isEmpty())
                clickTag("collection_add"); check(collections.size == 2)
                fillReference("Extra 键", "count"); fillReference("值 / 数组 JSON", "42")
                clickTag("collection_item_save"); check(collections.size == 1)
                val first = ApplicationServices.extras(manager.value.node!!).extras.single()
                check(first.key == "count" && first.value == "42")
                check(ApplicationServices.extras(intentNode.value.node!!).extras.isEmpty())
                clickTag("collection_copy_${first.id}")
                val copied = ApplicationServices.extras(manager.value.node!!).extras
                check(copied.size == 2 && copied.map { it.id }.toSet().size == 2 && copied.map { it.key }.toSet().size == 2)
                clickTag("collection_save"); check(collections.isEmpty())
                check(ApplicationServices.extras(intentNode.value.node!!).extras == copied)
                check(parent!!.working.value.actions.isEmpty()); check(repo.getRule(rule.id).actions.isEmpty())
                dismiss(intentNode); check(parent!!.working.value.actions.isEmpty())
                results.put(JSONObject().put("id", "intent-extras-child-cancel-copy-confirm-parent-discard").put("component", component))
            }
            // The override is restricted to this independent package and inherited by its dialogs.
            for(font in listOf(1f, 1.6f)) for(landscape in listOf(false, true)) {
                configureFont(font); orient(landscape)
                val imeNode = open(requireNotNull(SystemControls.definition(ApplicationServices.MEMORY)), values = mapOf("value" to JsonPrimitive("1.5")))
                val label = "内存"
                reveal { field(label) }
                val ready = CountDownLatch(1)
                lateinit var root: android.view.View
                lateinit var listener: android.view.ViewTreeObserver.OnGlobalLayoutListener
                var imeBottom = 0
                ui {
                    root = field(label).first
                    listener = android.view.ViewTreeObserver.OnGlobalLayoutListener {
                        val insets = ViewCompat.getRootWindowInsets(root)
                        val bottom = insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
                        if(insets?.isVisible(WindowInsetsCompat.Type.ime()) == true && bottom >= 100 * root.resources.displayMetrics.density) {
                            imeBottom = bottom; ready.countDown()
                        }
                    }
                    root.viewTreeObserver.addOnGlobalLayoutListener(listener)
                }
                try {
                    var bounds = android.graphics.RectF()
                    ui { bounds = screenBounds(field(label)) }
                    val down = android.os.SystemClock.uptimeMillis()
                    sendTouch(android.view.MotionEvent.ACTION_DOWN, down, bounds.centerX(), bounds.centerY())
                    sendTouch(android.view.MotionEvent.ACTION_UP, down, bounds.centerX(), bounds.centerY())
                    ui { listener.onGlobalLayout() }
                    check(ready.await(10, TimeUnit.SECONDS)) { "Docked IME did not compress the owned form" }
                } finally { ui { root.viewTreeObserver.removeOnGlobalLayoutListener(listener) } }
                frames(); reveal { field(label) }
                ui {
                    val input = field(label).second
                    File(dir, "ime-$font-$landscape-input-geometry.json").writeText(JSONObject()
                        .put("visibleBounds", input.boundsInWindow.toString())
                        .put("fullSize", input.size.toString())
                        .put("dockedImePx", imeBottom).toString(2))
                    check(input.boundsInWindow.height >= input.size.height - 1) { "IME clipped the memory input" }
                    check(input.config[SemanticsActions.SetSelection].action!!.invoke(0, 2, false))
                }
                capture("ime-$font-$landscape-input")
                reveal { locatedNodes().last { it.second.config.getOrElse(SemanticsProperties.TestTag) { "" } == "node_config_cancel" } }
                ui {
                    val cancel = nodes().last { it.config.getOrElse(SemanticsProperties.TestTag) { "" } == "node_config_cancel" }
                    check(cancel.boundsInWindow.height >= cancel.size.height - 1) { "IME makes cancellation unreachable" }
                }
                capture("ime-$font-$landscape-buttons"); clickTag("node_config_cancel")
                check(imeNode.closed && parent!!.working.value.conditions.isEmpty())
                results.put(JSONObject().put("id", "ime-selection-cancel").put("fontScale", font).put("landscape", landscape).put("dockedImePx", imeBottom))
            }
            orient(false)
            if(phase == "all") for(style in UiAppearance.entries) for(font in listOf(1f, 1.6f)) for(mode in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) {
                configureFont(font); ui { theme = mode; appearance = style }; frames()
                val session = open(targetDef, values = mapOf("packages" to JsonPrimitive(PACKAGE)))
                val id = "input-panel-$style-$mode-$font"
                clickTag("input_tools_应用包名（每行一个）")
                fun rawClick(tag: String) { ui {
                    check(nodes().last { it.config.getOrElse(SemanticsProperties.TestTag) { "" } == tag }
                        .config[SemanticsActions.OnClick].action!!.invoke())
                } }
                val opening = samplePanelDraws("$id-open", { rawClick("input_parameters") })
                panelTransition("$id-open", true, opening)
                val expanded = opening.last().second
                val collapsed = opening.first().second
                var reversed = false
                val reversal = samplePanelDraws("$id-reverse", { rawClick("reference_tools_back") }) { height ->
                    if(!reversed && height < expanded - (expanded - collapsed) * .3f) {
                        val button = nodes().lastOrNull { it.config.getOrElse(SemanticsProperties.TestTag) { "" } == "input_parameters" }
                        if(button != null) { reversed = true; check(button.config[SemanticsActions.OnClick].action!!.invoke()) }
                    }
                }
                check(reversed) { "Panel reversal never occurred during the collapse: $id" }
                check(reversal.minOf { it.second } > collapsed + 1f) { "Panel collapsed fully before reversal: $id" }
                check(kotlin.math.abs(reversal.last().second - expanded) < 2f) { "Reversed panel did not restore its target: $id" }
                check(reversal.zipWithNext().any { (a, b) -> b.second > a.second + 1f }) { "Reversal has no growing drawn frames: $id" }
                results.put(JSONObject().put("id", "$id-reverse").put("frameEvidence", "$id-reverse-frames.json")
                    .put("minimumHeight", reversal.minOf { it.second }).put("finalHeight", reversal.last().second))
                val closing = samplePanelDraws("$id-close", { rawClick("reference_tools_back") })
                panelTransition("$id-close", false, closing)
                clickTag("reference_tools_close")
                dismiss(session)
                check(parent!!.working.value.actions.isEmpty())
            }
            }
            configureFont(1f); ui { theme = "LIGHT"; appearance = UiAppearance.GLASS }; frames()
            val pressNode = open(requireNotNull(SystemControls.definition(ApplicationServices.FOCUS)))
            var pressBounds = android.graphics.RectF()
            ui {
                val target = locatedNodes().filter { it.second.config.getOrElse(PreferenceContourKey) { "" } == "row" }.minBy { it.second.boundsInWindow.top }
                pressBounds = screenBounds(target)
                val root = target.first
                File(dir, "focus-row-press-coordinates.json").writeText(JSONObject()
                    .put("boundsInWindow", target.second.boundsInWindow.toString())
                    .put("screenBounds", pressBounds.toString())
                    .put("rootClass", root.javaClass.name)
                    .put("rootScreen", JSONArray(IntArray(2).also(root::getLocationOnScreen).toList()))
                    .put("rootWindow", JSONArray(IntArray(2).also(root::getLocationInWindow).toList()))
                    .put("rootSize", JSONArray(listOf(root.width, root.height)))
                    .put("rootFocused", root.hasWindowFocus())
                    .put("windows", JSONArray(WindowInspector.getGlobalWindowViews().map { view -> JSONObject()
                        .put("class", view.javaClass.name).put("shown", view.isShown)
                        .put("focused", view.hasWindowFocus())
                        .put("screen", JSONArray(IntArray(2).also(view::getLocationOnScreen).toList()))
                        .put("window", JSONArray(IntArray(2).also(view::getLocationInWindow).toList()))
                        .put("size", JSONArray(listOf(view.width, view.height))) }))
                    .toString(2))
                check(root.hasWindowFocus()) { "Press target window is not focused" }
            }
            val pressImages = ArrayList<Bitmap>()
            fun pressImage() = requireNotNull(runner.uiAutomation.takeScreenshot()).also { pressImages += it }
            try {
            val beforePress = pressImage()
            val down = android.os.SystemClock.uptimeMillis()
            var pressed: Bitmap? = null
            try {
                sendTouch(android.view.MotionEvent.ACTION_DOWN, down, pressBounds.centerX(), pressBounds.centerY())
                // Scrollable parents delay PressInteraction by TapIndicationDelay. A fixed
                // frame count can finish before that delay on a higher-refresh display.
                val pressDelay = android.view.ViewConfiguration.getTapTimeout().toLong()
                frames(12, minimumMillis = pressDelay + 200)
                pressed = pressImage()
                File(dir, "focus-row-press-timing.json").writeText(JSONObject()
                    .put("tapTimeoutMs", pressDelay)
                    .put("minimumAnimationMs", 200)
                    .put("elapsedSinceDownMs", android.os.SystemClock.uptimeMillis() - down)
                    .toString(2))
            } finally { sendTouch(android.view.MotionEvent.ACTION_CANCEL, down, pressBounds.centerX(), pressBounds.centerY()); frames() }
            val afterPress = pressImage()
                val during = requireNotNull(pressed)
                listOf("before" to beforePress, "down" to during, "cancel" to afterPress).forEach { (phase, bitmap) ->
                    File(dir, "focus-row-press-$phase.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
                fun different(a: Int, b: Int): Boolean = listOf(0,8,16).any { shift -> kotlin.math.abs(((a ushr shift) and 255) - ((b ushr shift) and 255)) > 8 }
                var changed = 0; var lingering = 0
                val left = (pressBounds.left + pressBounds.width() * .2f).toInt(); val right = (pressBounds.right - pressBounds.width() * .2f).toInt()
                val top = (pressBounds.top + pressBounds.height() * .2f).toInt(); val bottom = (pressBounds.bottom - pressBounds.height() * .2f).toInt()
                for(y in top until bottom) for(x in left until right) {
                    if(different(beforePress.getPixel(x,y), during.getPixel(x,y))) changed++
                    if(different(beforePress.getPixel(x,y), afterPress.getPixel(x,y))) lingering++
                }
                check(changed > 0) { "Preference has no visible press feedback" }
                check(lingering < (right-left)*(bottom-top)/50 + 1) { "Cancelled press did not settle" }
                val corners = listOf(pressBounds.left+1 to pressBounds.top+1, pressBounds.right-2 to pressBounds.top+1,
                    pressBounds.left+1 to pressBounds.bottom-2, pressBounds.right-2 to pressBounds.bottom-2)
                check(corners.none { (x,y) -> different(beforePress.getPixel(x.toInt(),y.toInt()), during.getPixel(x.toInt(),y.toInt())) }) { "Transparent row corners were tinted" }
                check(pressNode.value.node!!.configuration.isEmpty()) { "Cancelled touch submitted an option" }
                results.put(JSONObject().put("id", "focus-row-press-cancel-pixels").put("changedPixels", changed).put("remainingPixels", lingering).put("bounds", pressBounds.toString()))
            } finally { pressImages.forEach(Bitmap::recycle) }
            dismiss(pressNode)
            val def = requireNotNull(SystemControls.definition(ApplicationServices.FOCUS)); val saved = open(def)
            clickTag("node_config_save"); check(saved.closed && parent!!.working.value.actions.size == 1)
            check(repo.getRule(rule.id).actions.isEmpty()) { "Node confirmation crossed parent publication boundary" }
            results.put(JSONObject().put("id", "confirmation-applies-once-parent-unpublished"))
        } catch(t: Throwable) {
            failure = t
            runCatching {
                ui { File(dir, "failure-semantics.txt").writeText(locatedNodes().joinToString("\n") { "${it.second.boundsInWindow} ${it.second.config}" }) }
                capture("failure-state")
            }.exceptionOrNull()?.let(t::addSuppressed)
        } finally {
            fun clean(name: String, work: () -> Unit) {
                try { work(); cleanup.put(JSONObject().put("step", name).put("passed", true)) }
                catch(t: Throwable) {
                    cleanup.put(JSONObject().put("step", name).put("passed", false).put("error", t.stackTraceToString()))
                    if(failure == null) failure = t else if(failure !== t) failure!!.addSuppressed(t)
                }
            }
            clean("activity-lifecycle-listener") { app.unregisterActivityLifecycleCallbacks(life) }
            val children = collections.asReversed().mapNotNull { repo.edits.nodeEdit(it.editKey) }.distinctBy { it.key }
            children.forEach { child -> clean("child-draft-${child.key}") { runBlocking { if(!child.closed) child.discard() } } }
            clean("node-draft") { runBlocking { edit?.let { if(!it.closed) it.discard() } } }
            clean("parent-draft") { runBlocking { parent?.discard() } }
            clean("owned-activity") { ui { edit = null; activity?.setContent { }; activity?.finish() } }
            clean("fake-runtime") { repo.runtime.value = null }
            clean("owned-rule") { repo.deleteRules(setOf(rule.id)) }
        }
        val error = failure
        File(dir, "result.json").writeText(JSONObject().put("passed", error == null).put("phase", phase).put("checks", results).put("cleanup", cleanup)
            .put("limitations", "No actual system effects or GPU/presentation timing assertions. Checks include every declared field, top-to-bottom form traversal, actual-draw input-panel size transitions/reversal, ordinary/Glass appearance, four themes, actual window font, IME/orientation, geometry and press/cancel pixels. Per-device executed results define coverage.").toString(2))
        if(error == null) runner.finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "HUKORI_APPLICATION_SERVICE_UI passed=${results.length()} directory=$dir") })
        else {
            File(dir, "failure.txt").writeText(error.stackTraceToString())
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "HUKORI_APPLICATION_SERVICE_UI FAILED $dir\n${error.stackTraceToString()}") })
        }
    }
}
