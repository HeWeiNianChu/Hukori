package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.MotionEvent
import android.view.PixelCopy
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import com.hewei.hukori.*
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Actual editor routes in this task's independent UI package. Never executes network actions. */
object NetworkEditorChecks {
    // Install the same composition before the recreated window is attached and consumes saved state.
    // This hook is called only by the explicit, package-gated instrumentation branch.
    private var created: ((Activity) -> Unit)? = null
    @JvmStatic fun onActivityCreated(activity: Activity) { created?.invoke(activity) }
    @JvmStatic fun run(runner: Instrumentation, part: String) {
        require(part in setOf("base", "adaptive", "collections", "manager", "motion"))
        check(NetworkReleaseChecks.ownedPackage(runner.targetContext.packageName))
        check(android.os.Build.VERSION.SDK_INT >= 29)
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val oldAppearance = repo.appearance.value
        val oldRuntime = repo.runtime.value
        val directory = File(app.getExternalFilesDir(null), "network-editor-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val cases = JSONArray(); val geometry = JSONArray()
        val result = JSONObject().put("part", part).put("cases", cases).put("geometry", geometry).put("scope", "owned UI package; no action execution")
        var activity: MainActivity? = null
        var render: (() -> Unit)? = null
        var scale by mutableFloatStateOf(1f)
        val owned = mutableListOf<String>()
        val ownedNodes = java.util.concurrent.ConcurrentHashMap<String, NodeEditSession>()
        val asyncError = AtomicReference<Throwable?>()
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            asyncError.compareAndSet(null, error)
            runCatching { File(directory, "uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
        fun ui(block: () -> Unit) {
            var error: Throwable? = null
            runner.runOnMainSync { try { block() } catch (caught: Throwable) { error = caught } }
            error?.let { throw it }; asyncError.get()?.let { throw it }
        }
        // Bounded observation of actual UI frames. No timer/sleep loop or product polling.
        fun await(reason: String, condition: () -> Boolean) {
            val done = CountDownLatch(1)
            val error = AtomicReference<Throwable?>()
            val deadline = SystemClock.uptimeMillis() + 15_000
            lateinit var callback: Choreographer.FrameCallback
            callback = Choreographer.FrameCallback {
                try {
                    asyncError.get()?.let { throw it }
                    if (condition()) done.countDown()
                    else if (SystemClock.uptimeMillis() >= deadline) kotlin.error("UI deadline: $reason")
                    else Choreographer.getInstance().postFrameCallback(callback)
                } catch (caught: Throwable) { error.set(caught); done.countDown() }
            }
            ui { Choreographer.getInstance().postFrameCallback(callback) }
            try { check(done.await(17, TimeUnit.SECONDS)) { reason }; error.get()?.let { throw it } }
            finally { ui { Choreographer.getInstance().removeFrameCallback(callback) } }
        }
        fun frames(count: Int = 3) { var remaining = count; await("frame delivery") { --remaining <= 0 } }
        val nodeWindows = mutableMapOf<Int, android.view.View>()
        fun nodes(): List<SemanticsNode> {
            nodeWindows.clear()
            fun owner(view: android.view.View): SemanticsOwner? {
                if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView")
                    return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if (view is android.view.ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            return android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown }
                .flatMap { window -> owner(window)?.getAllSemanticsNodes(mergingEnabled = false).orEmpty()
                    .onEach { nodeWindows[it.id] = window } }
                .filter { n -> generateSequence(n) { it.parent }.none { it.config.isClearingSemantics } }
                .also { found -> found.mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
                    .filter { it.startsWith("node_editor_") }
                    .mapNotNull { repo.edits.nodeEdit(it.removePrefix("node_editor_")) }
                    .forEach { ownedNodes.putIfAbsent(it.key, it) } }
        }
        fun tag(value: String) = nodes().lastOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == value }
        fun label(value: String) = nodes().lastOrNull { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == value } == true }
        fun stable(find: () -> SemanticsNode?): Rect {
            var previous = Rect.Zero; var same = 0
            await("stable geometry") {
                val next = find()?.boundsInWindow ?: Rect.Zero
                if (next.width > 0 && next.height > 0 && next == previous) same++ else same = 0
                previous = next; same >= 5
            }
            return previous
        }
        fun tap(value: String, find: () -> SemanticsNode? = { tag(value) }) {
            result.put("lastInteraction", value)
            val bounds = stable(find)
            val point = IntArray(2)
            ui {
                val node = requireNotNull(find()) { "Missing click target: $value" }
                check(generateSequence(node) { it.parent }.none { it.config.contains(SemanticsProperties.Disabled) }) {
                    "Disabled click target: $value"
                }
                val window = requireNotNull(nodeWindows[node.id]) { "No owned window for $value" }
                check(window.isAttachedToWindow && window.isShown)
                val origin = IntArray(2); val inWindow = IntArray(2)
                window.getLocationOnScreen(origin); window.getLocationInWindow(inWindow)
                check(bounds.width > 0 && bounds.height > 0 && bounds.center.x >= inWindow[0] &&
                    bounds.center.x < inWindow[0] + window.width && bounds.center.y >= inWindow[1] &&
                    bounds.center.y < inWindow[1] + window.height) { "Click target outside visible window: $value / $bounds" }
                point[0] = origin[0] - inWindow[0] + bounds.center.x.toInt()
                point[1] = origin[1] - inWindow[1] + bounds.center.y.toInt()
                result.put("lastTap", JSONObject().put("target", value).put("node", node.id)
                    .put("bounds", bounds.toString()).put("screenX", point[0]).put("screenY", point[1])
                    .put("windowScreen", origin.toList().toString()).put("windowInWindow", inWindow.toList().toString())
                    .put("windowSize", "${window.width}x${window.height}")
                    .put("clickable", node.config.contains(SemanticsActions.OnClick)))
            }
            val started = SystemClock.uptimeMillis()
            fun pointer(action: Int) = MotionEvent.obtain(started, SystemClock.uptimeMillis(), action,
                point[0].toFloat(), point[1].toFloat(), 0).let { event ->
                try { runner.sendPointerSync(event) } finally { event.recycle() }
            }
            pointer(MotionEvent.ACTION_DOWN)
            try { frames(2); pointer(MotionEvent.ACTION_UP) }
            catch (error: Throwable) { pointer(MotionEvent.ACTION_CANCEL); throw error }
            runner.waitForIdleSync(); frames()
        }
        fun text(value: String) = tap(value) { label(value) }
        fun editor(parentKey: String? = null): NodeEditSession = nodes()
            .mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
            .filter { it.startsWith("node_editor_") }.distinct()
            .mapNotNull { repo.edits.nodeEdit(it.removePrefix("node_editor_")) }
            .filter { !it.closed && (parentKey == null || it.request.parentKey == parentKey) }
            .single()
        fun field(title: String): SemanticsNode? {
            val all = nodes()
            return all.firstOrNull { n -> n.config.contains(SemanticsActions.SetText) &&
                (title in n.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() } ||
                    all.any { child -> child.config.getOrNull(SemanticsProperties.Text)?.any { it.text == title } == true &&
                        generateSequence(child) { it.parent }.any { it.id == n.id } }) }
        }
        fun enter(title: String, value: String) {
            await("missing input $title") { field(title) != null }
            ui { check(requireNotNull(field(title)).config[SemanticsActions.SetText].action?.invoke(AnnotatedString(value)) == true) }
            frames()
        }
        fun image(): Bitmap {
            val done = CountDownLatch(1); var status = -1; var bitmap: Bitmap? = null
            ui {
                val window = requireNotNull(activity).window
                bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
                PixelCopy.request(window, requireNotNull(bitmap), { status = it; done.countDown() }, Handler(Looper.getMainLooper()))
            }
            if (!done.await(4, TimeUnit.SECONDS) || status != PixelCopy.SUCCESS) { bitmap?.recycle(); error("Window capture failed: $status") }
            return requireNotNull(bitmap)
        }
        fun Bitmap.save(name: String) { File(directory, "$name.png").outputStream().use { compress(Bitmap.CompressFormat.PNG, 100, it) } }
        fun capture(name: String) = image().let { try { it.save(name) } finally { it.recycle() } }
        fun collectionRow(id: String, index: Int) {
            // Navigation may retain other pages; scope scrolling to the owning editor of this save control.
            // A global single LazyColumn is not a page-ownership contract.
            fun list(): SemanticsNode? {
                val save = tag("collection_save") ?: return null
                val owner = generateSequence(save) { it.parent }.firstOrNull {
                    it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("node_editor_") == true
                } ?: return null
                val candidates = nodes().filter { node -> node.config.contains(SemanticsActions.ScrollToIndex) &&
                    generateSequence(node) { it.parent }.any { it.id == owner.id } }
                result.put("collectionScrollOwner", owner.config.getOrNull(SemanticsProperties.TestTag))
                    .put("collectionScrollCandidates", candidates.size)
                return candidates.singleOrNull()
            }
            stable { tag("collection_save") }
            await("collection navigation settled") { list() != null }
            ui { check(requireNotNull(list()).config[SemanticsActions.ScrollToIndex].action?.invoke(index + 1) == true) }
            stable { tag("collection_row_$id") }
        }
        fun pressCancel(tagName: String, name: String, find: () -> SemanticsNode? = { tag(tagName) }) {
            val bounds = stable(find); val before = image()
            val location = IntArray(2)
            val evidence = JSONObject().put("name", name).put("cachedBoundsInWindow", bounds.toString())
                .put("tapTimeoutMs", android.view.ViewConfiguration.getTapTimeout())
            ui {
                activity!!.window.decorView.getLocationOnScreen(location)
                evidence.put("liveBoundsInWindow", requireNotNull(find()).layoutInfo.coordinates.boundsInWindow().toString())
            }
            var started = 0L
            var contact = false
            fun pointer(action: Int) = MotionEvent.obtain(started, SystemClock.uptimeMillis(), action,
                location[0] + bounds.center.x, location[1] + bounds.center.y, 0).let { event ->
                try { runner.sendPointerSync(event) } finally { event.recycle() }
            }
            try {
                before.save("$name-before")
                started = SystemClock.uptimeMillis()
                contact = true
                pointer(MotionEvent.ACTION_DOWN); frames(8)
                evidence.put("earlySampleMs", SystemClock.uptimeMillis() - started)
                image().let { early -> try { early.save("$name-early") } finally { early.recycle() } }
                // Scroll containers may delay PressInteraction until the platform tap timeout.
                // beta01 MiuixIndication then uses a 0.2s press-entry spring. Keep the early
                // sample, and measure the held state independently of the display refresh rate.
                await("held icon feedback sample") {
                    SystemClock.uptimeMillis() - started >= android.view.ViewConfiguration.getTapTimeout() + 200L
                }
                evidence.put("heldSampleMs", SystemClock.uptimeMillis() - started)
                val down = image()
                try {
                    down.save("$name-pressed")
                    var changed = 0
                    val y = bounds.center.y.toInt()
                    for (x in bounds.left.toInt() + 4 until bounds.right.toInt() - 4)
                        if (before.getPixel(x, y) != down.getPixel(x, y)) changed++
                    evidence.put("pressedChangedPixels", changed)
                    check(changed > 0) { "No transient icon feedback: $name" }
                    geometry.put(evidence)
                } finally { down.recycle() }
            } finally {
                try { if (contact) pointer(MotionEvent.ACTION_CANCEL) } finally {
                    before.recycle()
                    File(directory, "$name-press.json").writeText(evidence.toString(2))
                }
            }
            frames(12); capture("$name-cancelled")
        }
        fun record(name: String) { asyncError.get()?.let { throw it }; cases.put(name) }
        created = { next ->
            if (next is MainActivity && NetworkReleaseChecks.ownedPackage(next.packageName)) {
                try { activity = next; render?.invoke() }
                catch (error: Throwable) {
                    asyncError.compareAndSet(null, error)
                    runCatching { File(directory, "recreation-failure.txt").writeText(error.stackTraceToString()) }
                }
            }
        }
        var failure: Throwable? = null
        try {
            repo.runtime.value = EditorUiChecks.FakeRuntime(repo).apply { protocol = HukoriNetworkActions.MIN_RUNTIME_VERSION }
            val vm = HukoriViewModel(app)
            activity = runner.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            if (part == "motion") {
                var theme by mutableStateOf("LIGHT")
                var provider by mutableStateOf(HukoriNetworkActions.HTTP)
                var page by mutableIntStateOf(0)
                var frameStamp by mutableLongStateOf(0L)
                var formHeight = 0
                lateinit var motionScroll: androidx.compose.foundation.ScrollState
                var drawn: ((Long, Int) -> Unit)? = null
                val request = HukoriHttpRequestSpec(url = "https://example.invalid/owned-motion")
                render = {
                    activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    activity!!.setTurnScreenOn(true); activity!!.setShowWhenLocked(true)
                    activity!!.setContent {
                        val density = LocalDensity.current
                        CompositionLocalProvider(LocalDensity provides Density(density.density, scale)) {
                            com.hewei.hukori.ui.design.HukoriAppTheme(com.hewei.hukori.ui.design.parseThemeModeOrDefault(theme)) {
                                Box(Modifier.fillMaxSize().drawWithContent {
                                    val stamp = frameStamp
                                    drawContent()
                                    drawn?.invoke(stamp, formHeight)
                                }) {
                                    key(page) {
                                        val scroll = rememberScrollState()
                                        motionScroll = scroll
                                        Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 48.dp)
                                            .verticalScroll(scroll)) {
                                            FormBlocks(Modifier.onSizeChanged { formHeight = it.height }) {
                                                NetworkRequestFields(vm, "owned-motion", "request", request,
                                                    download = provider == HukoriNetworkActions.DOWNLOAD) {
                                                    error("Motion observation must not change request data")
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                ui { render!!.invoke() }
                val section = "form_section_TLS 与证书"
                fun sample(name: String, reverseDelta: Int? = null): List<Pair<Long, Int>> {
                    val trace = mutableListOf<Pair<Long, Int>>()
                    val ended = CountDownLatch(1)
                    val problem = AtomicReference<Throwable?>()
                    val deadline = SystemClock.uptimeMillis() + 6000
                    var baseline = 0; var previous = -1; var settled = 0; var changed = false; var reversed = false
                    lateinit var callback: Choreographer.FrameCallback
                    callback = Choreographer.FrameCallback { stamp ->
                        if (ended.count > 0) try {
                            check(SystemClock.uptimeMillis() < deadline) { "Motion deadline: $name" }
                            frameStamp = stamp
                            Choreographer.getInstance().postFrameCallback(callback)
                        } catch (error: Throwable) { problem.set(error); ended.countDown() }
                    }
                    ui {
                        baseline = formHeight
                        drawn = observer@{ stamp, height ->
                            if (stamp == 0L || ended.count == 0L || trace.lastOrNull()?.first == stamp) return@observer
                            try {
                                trace += stamp to height
                                changed = changed || kotlin.math.abs(height - baseline) > 2
                                if (reverseDelta != null && !reversed && height - baseline >= reverseDelta * .35) {
                                    reversed = true
                                    Handler(Looper.getMainLooper()).post {
                                        if (ended.count > 0) try {
                                            check(requireNotNull(tag(section)).config[SemanticsActions.OnClick].action!!.invoke())
                                        } catch (error: Throwable) { problem.set(error); ended.countDown() }
                                    }
                                }
                                // One pixel per frame is still motion, especially at 90/120Hz.
                                // A reverse must actually reach its baseline before settling.
                                settled = if (changed && previous == height &&
                                    (reverseDelta == null || (reversed && kotlin.math.abs(height - baseline) <= 1))) settled + 1 else 0
                                previous = height
                                if (settled >= 8) ended.countDown()
                            } catch (error: Throwable) { problem.set(error); ended.countDown() }
                        }
                        Choreographer.getInstance().postFrameCallback(callback)
                    }
                    try {
                        // The initiating transition uses a real DOWN/UP; rapid reverse uses the same heading's action.
                        tap(section)
                        check(ended.await(8, TimeUnit.SECONDS)) { name }
                        problem.get()?.let { throw it }
                    } finally {
                        ui { Choreographer.getInstance().removeFrameCallback(callback); drawn = null }
                        val raw = JSONArray(); trace.forEach { (time, height) -> raw.put(JSONObject().put("frameNs", time).put("heightPx", height)) }
                        File(directory, "$name-frames.json").writeText(JSONObject().put("baselinePx", baseline).put("frames", raw).toString(2))
                    }
                    check(changed && trace.size >= 8) { "No measured animation: $name" }
                    if (reverseDelta == null) {
                        val start = trace.first().second; val finish = trace.last().second; val delta = finish - start
                        check(kotlin.math.abs(delta) >= 200 * activity!!.resources.displayMetrics.density) { "TLS is not a measured long section: $delta" }
                        trace.zipWithNext().forEach { (left, right) ->
                            check((right.second - left.second) * (if (delta > 0) 1 else -1) >= -1) { "Non-monotonic section: $name" }
                        }
                        val middle = trace.filter { (_, height) -> ((height - start).toDouble() / delta) in 0.1..0.9 }
                        check(middle.size >= 7) { "Only ${middle.size} main-height frames: $name" }
                        val duration = (middle.last().first - middle.first().first) / 1_000_000.0
                        check(duration >= 140) { "Main-height interval ${duration}ms: $name" }
                        geometry.put(JSONObject().put("name", name).put("deltaPx", delta).put("mainFrames", middle.size).put("mainMs", duration))
                    } else {
                        check(reversed && kotlin.math.abs(trace.last().second - baseline) <= 1) { "Reverse did not return to baseline: $name" }
                        val peak = trace.maxOf { it.second } - baseline
                        check(peak > reverseDelta * .3 && peak < reverseDelta) { "Reverse did not interrupt expansion: $peak/$reverseDelta" }
                        geometry.put(JSONObject().put("name", name).put("peakPx", peak).put("finalPx", trace.last().second))
                    }
                    return trace
                }
                try {
                    for (type in listOf(HukoriNetworkActions.HTTP, HukoriNetworkActions.DOWNLOAD))
                        for (mode in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) for (font in listOf(1f, 1.4f)) {
                            ui { provider = type; theme = mode; scale = font; page++ }
                            frames(4)
                            ui { motionScroll.dispatchRawDelta(motionScroll.maxValue.toFloat()) }
                            stable { tag(section) }
                            ui { check(requireNotNull(tag(section)).config.getOrNull(SemanticsProperties.StateDescription) == "已折叠") }
                            val prefix = "${type.substringAfter('.')}-${mode}-${font}"
                            val expanded = sample("$prefix-expand")
                            capture("$prefix-expanded"); record("$type/$mode/$font/long_section_expand")
                            val delta = expanded.last().second - expanded.first().second
                            sample("$prefix-collapse")
                            ui { check(requireNotNull(tag(section)).config.getOrNull(SemanticsProperties.StateDescription) == "已折叠") }
                            await("TLS content released") { field("受信任 CA / PEM，留空使用系统信任") == null }
                            capture("$prefix-collapsed"); record("$type/$mode/$font/long_section_collapse")
                            sample("$prefix-reverse", delta); record("$type/$mode/$font/long_section_reverse")
                        }
                } finally { ui { drawn = null; activity!!.setContent {} } }
            } else if (part == "manager") {
                // This owner never reaches STARTED: the real page renders synthetic records,
                // while its repeatOnLifecycle subscription cannot bind a network backend.
                lateinit var heldLifecycle: androidx.lifecycle.LifecycleRegistry
                val owner = object : androidx.lifecycle.LifecycleOwner {
                    override val lifecycle: androidx.lifecycle.Lifecycle get() = heldLifecycle
                }
                ui { heldLifecycle = androidx.lifecycle.LifecycleRegistry(owner).apply {
                    currentState = androidx.lifecycle.Lifecycle.State.CREATED
                } }
                var managerTheme by mutableStateOf("LIGHT")
                var taskId by mutableStateOf("")
                var page by mutableIntStateOf(0)
                fun assertUnbound() {
                    val type = vm.downloads.javaClass
                    fun read(name: String) = type.getDeclaredField(name).apply { isAccessible = true }.get(vm.downloads)
                    check(read("owners") == 0 && read("current") == null && (read("retiring") as Set<*>).isEmpty()) {
                        "UI fixture acquired a download backend"
                    }
                }
                fun control(name: String): SemanticsNode? = nodes().lastOrNull {
                    name in it.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }
                }?.let { generateSequence(it) { node -> node.parent }.firstOrNull { node ->
                    node.config.contains(SemanticsActions.OnClick) || node.config.contains(SemanticsProperties.Disabled) } }
                fun disabled(node: SemanticsNode) = generateSequence(node) { it.parent }.any { it.config.contains(SemanticsProperties.Disabled) }
                fun show(listing: com.hewei.hukori.data.HukoriDownloadListing, id: String = "") {
                    result.put("managerTask", id).put("managerConnected", listing.connected).put("managerPending", listing.pending.toString())
                    ui { vm.downloads.state.value = listing; taskId = id; page++ }
                    frames(30); assertUnbound()
                }
                fun revealControl(name: String): SemanticsNode {
                    val density = activity!!.resources.displayMetrics.density
                    repeat(8) {
                        var visible: SemanticsNode? = null
                        ui { visible = control(name)?.takeIf { node -> node.boundsInWindow.height >= 47 * density } }
                        if (visible != null) return requireNotNull(visible)
                        ui {
                            val scroll = nodes().single { it.config.contains(SemanticsActions.ScrollBy) }
                            check(scroll.config[SemanticsActions.ScrollBy].action?.invoke(0f, activity!!.window.decorView.height * .22f) == true)
                        }
                        frames(20)
                    }
                    error("Download action is not reachable: $name")
                }
                fun revealReadout(name: String) {
                    repeat(8) {
                        var visible = false
                        ui { visible = label(name)?.boundsInWindow?.height?.let { it > 0f } == true }
                        if (visible) return
                        ui {
                            val scroll = nodes().single { it.config.contains(SemanticsActions.ScrollBy) }
                            check(scroll.config[SemanticsActions.ScrollBy].action?.invoke(0f, activity!!.window.decorView.height * .18f) == true)
                        }
                        frames(20)
                    }
                    error("Download result is not reachable: $name")
                }
                render = {
                    activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    activity!!.setTurnScreenOn(true); activity!!.setShowWhenLocked(true)
                    activity!!.setContent {
                        val density = LocalDensity.current
                        CompositionLocalProvider(LocalDensity provides Density(density.density, scale),
                            androidx.lifecycle.compose.LocalLifecycleOwner provides owner) {
                            com.hewei.hukori.ui.design.HukoriAppTheme(com.hewei.hukori.ui.design.parseThemeModeOrDefault(managerTheme)) {
                                key(page) { DownloadManagerPage(vm, back = { taskId = "" }, open = { route ->
                                    taskId = (route as Route.DownloadTask).taskId
                                }, taskId = taskId) }
                            }
                        }
                    }
                }
                ui { render!!.invoke() }
                try {
                    for (theme in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) for (font in listOf(1f, 1.4f)) {
                        ui { managerTheme = theme; scale = font }
                        val prefix = "manager/$theme/$font"
                        show(com.hewei.hukori.data.HukoriDownloadListing(loading = true))
                        // beta01 InfiniteProgressIndicator is a Canvas without range semantics.
                        // Observe its real animation inside the loading row, excluding the top bar.
                        val viewport = stable { nodes().singleOrNull { it.config.contains(SemanticsActions.ScrollBy) } }
                        val loadingBefore = image(); frames(11); val loadingAfter = image()
                        try {
                            loadingBefore.save("manager-$theme-$font-loading-before")
                            loadingAfter.save("manager-$theme-$font-loading-after")
                            val density = activity!!.resources.displayMetrics.density
                            var changed = 0
                            for (y in (viewport.top + 8 * density).toInt() until minOf(loadingBefore.height, (viewport.top + 80 * density).toInt()))
                                for (x in maxOf(0, (viewport.center.x - 20 * density).toInt()) until minOf(loadingBefore.width, (viewport.center.x + 20 * density).toInt()))
                                    if (loadingBefore.getPixel(x, y) != loadingAfter.getPixel(x, y)) changed++
                            check(changed > 0) { "Download loading indicator has no visible animation" }
                            geometry.put(JSONObject().put("name", "$prefix/loading").put("changedPixels", changed))
                        } finally { loadingBefore.recycle(); loadingAfter.recycle() }
                        ui { check(label("没有下载任务") == null) }
                        record("$prefix/loading")
                        show(com.hewei.hukori.data.HukoriDownloadListing(loading = false, connected = true))
                        await("empty download list") { label("没有下载任务") != null }
                        ui {
                            val layouts = mutableListOf<TextLayoutResult>()
                            requireNotNull(label("没有下载任务")).config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
                            check(layouts.isNotEmpty() && kotlin.math.abs(layouts.first().layoutInput.density.fontScale - font) < .01f)
                        }
                        capture("manager-$theme-$font-empty"); record("$prefix/empty")
                        show(com.hewei.hukori.data.HukoriDownloadListing(loading = false, error = "自有 UI 连接错误样本"))
                        await("download error") { label("自有 UI 连接错误样本") != null }
                        capture("manager-$theme-$font-error"); record("$prefix/error")
                        show(com.hewei.hukori.data.HukoriDownloadListing(loading = false), "owned-missing-${UUID.randomUUID()}")
                        await("missing download") { label("当前用户没有此下载任务") != null }
                        capture("manager-$theme-$font-missing"); record("$prefix/missing")
                        for (state in HukoriDownloadState.entries) {
                            val sample = HukoriDownloadTaskSnapshot(id = "owned-ui-${UUID.randomUUID()}", name = "自有下载状态 ${state.name}",
                                state = state, downloadedBytes = 8192, totalBytes = if (state == HukoriDownloadState.RUNNING) -1 else 16384,
                                networkIdentity = HukoriNetworkIdentity.APPLICATION, savingIdentity = HukoriNetworkIdentity.SYSTEM_UI,
                                uri = "content://com.hewei.hukori.network.editorcheck.owned/result", path = "/owned-ui/download-result.bin", sha256 = "ab".repeat(32))
                            val listing = com.hewei.hukori.data.HukoriDownloadListing(tasks = listOf(sample), loading = false, connected = true)
                            show(listing)
                            text(sample.name)
                            await("download detail ${state.name}") { label(state.label) != null && label("网络身份") != null }
                            ui {
                                check(label(HukoriNetworkIdentity.APPLICATION.label) != null && label(HukoriNetworkIdentity.SYSTEM_UI.label) != null)
                                if (state == HukoriDownloadState.RUNNING) check(label("8.0 KiB / 未知") != null)
                            }
                            val expected = when (state) {
                                HukoriDownloadState.QUEUED, HukoriDownloadState.RUNNING, HukoriDownloadState.VERIFYING, HukoriDownloadState.PUBLISHING -> setOf("暂停下载", "取消下载")
                                HukoriDownloadState.COMPLETED, HukoriDownloadState.CANCELLED -> setOf("移除结束记录")
                                HukoriDownloadState.FAILED, HukoriDownloadState.STOPPED -> setOf("移除结束记录", "恢复下载", "取消下载")
                                else -> setOf("恢复下载", "取消下载")
                            }
                            revealControl("复制任务 ID")
                            ui {
                                for (name in listOf("暂停下载", "恢复下载", "取消下载", "移除结束记录")) {
                                    val node = control(name)
                                    check((node != null) == (name in expected)) { "$state / $name action visibility" }
                                    node?.let { check(!disabled(it)) }
                                }
                            }
                            capture("manager-$theme-$font-${state.name}")
                            if (state == HukoriDownloadState.COMPLETED) {
                                // These labels refer to synthetic values, not a real saved file.
                                for ((name, value) in listOf("复制文件 URI" to sample.uri, "复制真实路径" to sample.path, "复制 SHA-256" to sample.sha256)) {
                                    revealReadout(name)
                                    ui { check(label(requireNotNull(value)) != null) }
                                    capture("manager-$theme-$font-${name.replace(' ', '-')}")
                                }
                                // Reset the same record so the confirmation controls start at the top.
                                show(listing, sample.id)
                            }
                            record("$prefix/${state.name}/detail_controls")
                            if (state == HukoriDownloadState.RUNNING || state == HukoriDownloadState.COMPLETED) {
                                val label = if (state == HukoriDownloadState.RUNNING) "取消下载" else "移除结束记录"
                                revealControl(label)
                                pressCancel(label, "manager-$theme-$font-${state.name}-action") { control(label) }
                                check(vm.downloads.state.value == listing); assertUnbound()
                                tap(label) { control(label) }
                                await("confirmation") { nodes().any { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "确认" } == true } }
                                capture("manager-$theme-$font-${state.name}-confirm")
                                text("取消"); frames(20)
                                check(vm.downloads.state.value == listing); assertUnbound()
                                record("$prefix/${state.name}/dismiss_preserves_record")
                                for (boundary in listOf("disconnected", "pending")) {
                                    show(if (boundary == "disconnected") listing.copy(connected = false) else listing.copy(pending = setOf(sample.id)), sample.id)
                                    revealControl("复制任务 ID")
                                    ui {
                                        check(!disabled(requireNotNull(control("复制任务 ID"))))
                                        expected.forEach { name -> check(disabled(requireNotNull(control(name)) { "Missing disabled control: $name" })) { "Enabled control across $boundary: $name" } }
                                    }
                                    capture("manager-$theme-$font-${state.name}-$boundary")
                                    record("$prefix/${state.name}/$boundary")
                                }
                            }
                        }
                    }
                    assertUnbound()
                } catch (error: Throwable) {
                    try { capture("manager-failure") } catch (captureError: Throwable) { error.addSuppressed(captureError) }
                    throw error
                } finally {
                    ui { activity!!.setContent {}; heldLifecycle.currentState = androidx.lifecycle.Lifecycle.State.DESTROYED }
                    assertUnbound()
                }
            } else
            for (provider in listOf(HukoriNetworkActions.HTTP, HukoriNetworkActions.DOWNLOAD)) {
                val node = ScriptNode(provider = provider).let { n ->
                    val config = if (provider == HukoriNetworkActions.HTTP) HukoriNetworkActions.configuration(HukoriNetworkActions.http(n).let { spec ->
                        spec.copy(requests = spec.requests.map { it.copy(url = "https://example.invalid/owned-ui") })
                    }) else HukoriNetworkActions.configuration(HukoriNetworkActions.download(n).let { spec ->
                        spec.copy(request = spec.request.copy(url = "https://example.invalid/owned-ui"),
                            destination = spec.destination.copy(directory = File(directory, "download").absolutePath))
                    })
                    HukoriNetworkActions.withConfiguration(n, config)
                }
                val fixture = newCommandDefinition(true).copy(name = "网络编辑验收 $provider", enabled = false, actions = listOf(node))
                owned.add(fixture.id); repo.save(fixture)
                render = {
                    activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    activity!!.setTurnScreenOn(true); activity!!.setShowWhenLocked(true)
                    activity!!.setContent {
                        val density = LocalDensity.current
                        CompositionLocalProvider(LocalDensity provides Density(density.density, scale)) {
                            key(fixture.id) { HukoriApp(vm, initialRoute = Route.Editor(fixture.id, true)) }
                        }
                    }
                }
                ui { render!!.invoke() }; tap("node_row_${node.id}")
                var parent: NodeEditSession? = null
                await("network node") { runCatching { parent = editor() }.isSuccess }
                val capabilityTitle = HukoriNetworkActions.builtins.single { it.script?.provider == provider }.name
                await("network capability heading: $capabilityTitle") { label(capabilityTitle) != null }
                if (part == "base") {
                for (theme in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) for (font in listOf(1f, 1.4f)) {
                    repo.previewAppearance { it.copy(themeMode = theme, scalePercent = 100) }; ui { scale = font }
                    val bounds = stable { tag("node_config_save") }
                    ui {
                        val density = activity!!.resources.displayMetrics.density
                        check(bounds.width >= 47 * density && bounds.height >= 47 * density)
                        check(bounds.left >= 0 && bounds.top >= 0 && bounds.right <= activity!!.window.decorView.width && bounds.bottom <= activity!!.window.decorView.height)
                        val heading = if (provider == HukoriNetworkActions.HTTP) "执行方式" else "操作"
                        val layouts = mutableListOf<TextLayoutResult>()
                        requireNotNull(label(heading)).config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
                        check(layouts.isNotEmpty() && kotlin.math.abs(layouts.first().layoutInput.density.fontScale - font) < .01f)
                    }
                    capture("${provider.substringAfter('.')}-${theme}-${font}")
                    pressCancel("node_config_save", "${provider.substringAfter('.')}-${theme}-${font}-save")
                    check(!parent!!.closed && repo.getRule(fixture.id).actions.single() == node)
                    record("$provider/$theme/$font/render_geometry_press_cancel")
                }
                repo.previewAppearance { it.copy(themeMode = "LIGHT") }; ui { scale = 1f }
                if (provider == HukoriNetworkActions.HTTP) {
                    text("执行方式"); text(HukoriHttpBatchMode.PARALLEL.label)
                    await("parallel input") { field("并行请求数 / 1–16") != null }
                    enter("并行请求数 / 1–16", "6")
                    text("执行方式"); text(HukoriHttpBatchMode.SEQUENTIAL.label)
                    await("parallel input hidden") { field("并行请求数 / 1–16") == null }
                    check(HukoriNetworkActions.http(parent!!.value.node!!).concurrency == 6)
                    tap("collection_link_requests")
                    tap("collection_add")
                    enter("URL / HTTP 或 HTTPS", "https://example.invalid/second-owned-ui")
                    tap("collection_item_save")
                    var collection: NodeEditSession? = null
                    await("request collection") { tag("collection_save") != null && runCatching { collection = editor(parent!!.key) }.isSuccess }
                    val spec = HukoriNetworkActions.http(collection!!.value.node!!)
                    check(spec.requests.size == 2)
                    val second = spec.requests.last().id
                    collectionRow(second, 1)
                    tap("collection_copy_$second")
                    await("copied request") { HukoriNetworkActions.http(collection!!.value.node!!).requests.size == 3 }
                    val copied = HukoriNetworkActions.http(collection!!.value.node!!).requests.last()
                    check(copied.id != second && copied.outputs.map { it.id }.intersect(spec.requests.last().outputs.map { it.id }.toSet()).isEmpty())
                    collectionRow(copied.id, 2)
                    ui {
                        val row = requireNotNull(tag("collection_row_${copied.id}"))
                        val actions = nodes().first { it.config.contains(SemanticsActions.CustomActions) && generateSequence(it) { n -> n.parent }.any { n -> n.id == row.id } }
                            .config[SemanticsActions.CustomActions]
                        check(actions.single { it.label == "上移" }.action.invoke())
                    }
                    frames(); check(HukoriNetworkActions.http(collection!!.value.node!!).requests[1].id == copied.id)
                    collectionRow(copied.id, 1)
                    tap("collection_delete_${copied.id}"); tap("collection_save")
                    await("nested confirmation") { tag("node_config_save") != null }
                    check(HukoriNetworkActions.http(parent!!.value.node!!).requests.size == 2)
                    check(repo.getRule(fixture.id).actions.single() == node)
                    record("http/collection_add_copy_reorder_delete_confirm_parent_unpublished")
                } else {
                    text("操作"); text(HukoriDownloadOperation.QUERY.label)
                    enter("下载任务 ID", "owned-network-query")
                    await("query draft") { HukoriNetworkActions.download(parent!!.value.node!!).operation == HukoriDownloadOperation.QUERY }
                    record("download/operation_switch_and_task_id")
                }
                val beforeRecreate = parent!!.value
                val previousActivity = activity
                ui { activity!!.recreate() }
                await("activity recreation") { activity !== previousActivity && tag("node_config_save") != null &&
                    runCatching { editor().key == parent!!.key }.getOrDefault(false) }
                check(parent!!.value == beforeRecreate && !parent!!.closed)
                record("$provider/activity_recreation_retains_node_draft")
                // Use the actual page back/confirmation route; no direct model discard for this assertion.
                runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                await("discard prompt") { tag("node_discard_confirm") != null }
                text("继续编辑")
                await("continue edit") { tag("node_discard_confirm") == null }
                check(parent!!.value == beforeRecreate)
                runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                tap("node_discard_confirm")
                await("discard returns to command") { parent!!.closed && tag("command_save") != null }
                check(repo.edits.find(fixture.id)!!.working.value.actions.single() == node && repo.getRule(fixture.id).actions.single() == node)
                record("$provider/nested_parent_discard_keeps_original")
                tap("node_row_${node.id}")
                var confirmed: NodeEditSession? = null
                await("reopen network") { runCatching { confirmed = editor() }.isSuccess }
                tap("node_config_save")
                await("confirm closes once") { confirmed!!.closed && tag("command_save") != null }
                check(repo.edits.find(fixture.id)!!.working.value.actions.size == 1)
                check(runCatching { runBlocking { confirmed!!.confirm() } }.isFailure)
                check(repo.getRule(fixture.id).actions.single() == node)
                record("$provider/confirm_once_parent_unpublished")
                } else if (part == "collections") {
                    fun collectionClickTarget(address: String): SemanticsNode? {
                        val row = tag("collection_link_$address") ?: return null
                        // beta01 Card puts combinedClickable on its inner Column. The tagged
                        // outer Box is only a traversal group; choose the actual full-row target,
                        // keeping the separate management icon out of this row-tap assertion.
                        return nodes().filter { candidate ->
                            candidate.config.contains(SemanticsActions.OnClick) &&
                                generateSequence(candidate) { it.parent }.any { it.id == row.id }
                        }.maxByOrNull { it.boundsInWindow.width * it.boundsInWindow.height }
                    }
                    fun revealCollection(address: String, owner: NodeEditSession) {
                        val link = "collection_link_$address"
                        fun scroll(): SemanticsNode? {
                            val page = tag("node_editor_${owner.key}") ?: return null
                            fun vertical(n: SemanticsNode) = n.config.contains(SemanticsActions.ScrollBy) &&
                                n.config.contains(SemanticsProperties.VerticalScrollAxisRange)
                            // Inputs can expose their own scrolling semantics. The page owns
                            // the outer vertical list; a child input is never its scroll target.
                            return nodes().filter { n -> vertical(n) &&
                                generateSequence(n) { it.parent }.any { it.id == page.id } &&
                                generateSequence(n.parent) { it.parent }.takeWhile { it.id != page.id }.none(::vertical)
                            }.singleOrNull()
                        }
                        await("collection link scroll owner") { scroll() != null }
                        // Each iteration performs a bounded user scroll; frame callbacks only wait
                        // for that real layout. Long forms do not guarantee every link is on screen.
                        repeat(16) {
                            var visible = false
                            ui {
                                val bounds = tag(link)?.boundsInWindow
                                val viewport = requireNotNull(scroll()).boundsInWindow
                                visible = bounds != null && bounds.width > 0 &&
                                    bounds.height >= 47 * activity!!.resources.displayMetrics.density &&
                                    bounds.top >= viewport.top && bounds.bottom <= viewport.bottom
                            }
                            if (visible) {
                                // A rounded/clipped outer rectangle can look stable while a
                                // semantic ScrollBy is still settling. Wait on the owning scroll
                                // value and the real input target before sending a single tap.
                                var previousOffset: Float? = null
                                var previousBounds = Rect.Zero
                                var settled = 0
                                await("collection scroll and click target settled: $address") {
                                    val list = scroll()
                                    val target = collectionClickTarget(address)
                                    val offset = list?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.value?.invoke()
                                    val bounds = target?.boundsInWindow ?: Rect.Zero
                                    if (offset != null && offset == previousOffset && bounds == previousBounds &&
                                        bounds.width > 0 && bounds.height >= 47 * activity!!.resources.displayMetrics.density) settled++
                                    else settled = 0
                                    previousOffset = offset; previousBounds = bounds
                                    settled >= 8
                                }
                                return
                            }
                            ui {
                                val list = requireNotNull(scroll())
                                check(list.config[SemanticsActions.ScrollBy].action?.invoke(0f, list.boundsInWindow.height * .45f) == true)
                            }
                            frames(8)
                        }
                        error("Collection link not reachable in its owning form: $address")
                    }
                    fun responseOptionRow(value: String) = generateSequence(label(value)) { it.parent }
                        .firstOrNull { it.config.contains(SemanticsActions.OnClick) }
                    fun revealResponseOption(value: String) {
                        var scrollId = -1
                        await("response dropdown scroll owner") {
                            val anchor = label(HukoriHttpOutputField.STATUS.label)
                            scrollId = generateSequence(anchor) { it.parent }
                                .firstOrNull { it.config.contains(SemanticsActions.ScrollBy) }?.id ?: -1
                            scrollId >= 0
                        }
                        fun scroll() = nodes().singleOrNull { it.id == scrollId }
                        repeat(16) {
                            var visible = false
                            ui {
                                val item = label(value)
                                val bounds = item?.boundsInWindow
                                val layouts = mutableListOf<TextLayoutResult>()
                                item?.config?.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
                                val textHeight = layouts.singleOrNull()?.size?.height ?: 0
                                val viewport = requireNotNull(scroll()).boundsInWindow
                                visible = item != null && generateSequence(item) { it.parent }.any { it.id == scrollId } &&
                                    bounds != null && bounds.width > 0 && textHeight > 0 && bounds.height >= textHeight - 1 &&
                                    bounds.top >= viewport.top && bounds.bottom <= viewport.bottom
                            }
                            if (visible) { stable { responseOptionRow(value) }; return }
                            ui {
                                val menu = requireNotNull(scroll())
                                check(menu.config[SemanticsActions.ScrollBy].action?.invoke(0f, menu.boundsInWindow.height * .55f) == true)
                            }
                            frames(8)
                        }
                        error("Response option not reachable in its own dropdown: $value")
                    }
                    fun collection(address: String, owner: NodeEditSession, output: Boolean) {
                        val ownerBefore = owner.value
                        revealCollection(address, owner)
                        capture("${provider.substringAfter('.')}-${if (output) "outputs" else "headers"}-before-open")
                        tap("collection_link_$address") { collectionClickTarget(address) }
                        var list: NodeEditSession? = null
                        await("nested collection $address") { runCatching { list = editor(owner.key) }.isSuccess }
                        val original = EditorCollections.entries(list!!.value.node!!, address)
                        tap("collection_add")
                        enter(if (output) "输出变量名" else "字段名称", if (output) "ownedNetworkValue" else "X-Owned-Network")
                        if (!output) enter("字段值", "owned-value")
                        if (output && provider == HukoriNetworkActions.HTTP) {
                            text("响应字段"); revealResponseOption(HukoriHttpOutputField.JSON_POINTER.label)
                            capture("http-json-pointer-before-selection")
                            tap(HukoriHttpOutputField.JSON_POINTER.label) { responseOptionRow(HukoriHttpOutputField.JSON_POINTER.label) }
                            enter("JSON Pointer / 例如 /data/items/0/id", "/data/id")
                        }
                        tap("collection_item_save")
                        await("child applied to collection") { tag("collection_save") != null }
                        val saved = list!!.value
                        check(EditorCollections.entries(saved.node!!, address).size == original.size + 1)
                        check(owner.value == ownerBefore)
                        tap("collection_add")
                        enter(if (output) "输出变量名" else "字段名称", "discardedOwnedValue")
                        runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                        tap("node_discard_confirm")
                        await("new entry discarded") { tag("collection_save") != null }
                        check(list!!.value == saved && owner.value == ownerBefore)
                        tap("collection_save")
                        await("collection confirmed") { list!!.closed }
                        check(EditorCollections.entries(owner.value.node!!, address).size == original.size + 1)
                        check(repo.getRule(fixture.id).actions.single() == node)
                        capture("${provider.substringAfter('.')}-${if (output) "outputs" else "headers"}-confirmed")
                        record("$provider/${if (output) "outputs" else "headers"}_child_confirm_cancel_parent_unpublished")
                    }
                    if (provider == HukoriNetworkActions.HTTP) {
                        tap("collection_link_requests")
                        var requests: NodeEditSession? = null
                        await("request list") { runCatching { requests = editor(parent!!.key) }.isSuccess }
                        val requestId = HukoriNetworkActions.http(requests!!.value.node!!).requests.first().id
                        collectionRow(requestId, 0); tap("collection_edit_$requestId")
                        var request: NodeEditSession? = null
                        await("request item") { runCatching { request = editor(requests!!.key) }.isSuccess }
                        collection("requests/$requestId/headers", request!!, false)
                        collection("requests/$requestId/outputs", request!!, true)
                        tap("collection_item_save"); await("request saved") { request!!.closed }
                        tap("collection_save"); await("requests saved") { requests!!.closed }
                        check(HukoriNetworkActions.http(parent!!.value.node!!).requests.first().headers.single().name == "X-Owned-Network")
                    } else collection("outputs", parent!!, true)
                } else {
                    // Real orientation requests affect only this independent Activity, not system rotation settings.
                    val input: String
                    var editing = parent!!
                    if (provider == HukoriNetworkActions.HTTP) {
                        tap("collection_link_requests")
                        var requests: NodeEditSession? = null
                        await("adaptive request list") { runCatching { requests = editor(parent!!.key) }.isSuccess }
                        val id = HukoriNetworkActions.http(requests!!.value.node!!).requests.first().id
                        collectionRow(id, 0); tap("collection_edit_$id")
                        await("adaptive request item") { runCatching { editing = editor(requests!!.key) }.isSuccess }
                        input = "URL / HTTP 或 HTTPS"
                    } else {
                        text("操作"); text(HukoriDownloadOperation.QUERY.label)
                        input = "下载任务 ID"
                    }
                    val saveTag = if (provider == HukoriNetworkActions.HTTP) "collection_item_save" else "node_config_save"
                    fun imeInset() = androidx.core.view.ViewCompat.getRootWindowInsets(activity!!.window.decorView)
                        ?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom ?: 0
                    fun hideKeyboard() {
                        ui {
                            val imm = app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                            android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown }
                                .forEach { imm.hideSoftInputFromWindow(it.windowToken, 0) }
                        }
                        await("IME hidden") { imeInset() == 0 }; frames()
                    }
                    fun rotate(orientation: Int, expected: Int) {
                        val value = editing.value; val key = editing.key
                        ui { activity!!.requestedOrientation = orientation }
                        await("actual requested orientation") {
                            activity!!.resources.configuration.orientation == expected && tag(saveTag) != null &&
                                runCatching { editor(editing.request.parentKey).key == key }.getOrDefault(false)
                        }
                        stable { tag(saveTag) }
                        check(editing.value == value && !editing.closed)
                    }
                    fun keyboard(name: String) {
                        await("adaptive input") { field(input) != null }
                        // Exercise the real pointer path, including reopening an already-focused
                        // field after hide/rotation. A semantic click alone does not prove IME input.
                        tap("adaptive_keyboard_$name") { field(input) }
                        await("docked IME") { imeInset() > 100 * activity!!.resources.displayMetrics.density }
                        enter(input, if (provider == HukoriNetworkActions.HTTP) "https://example.invalid/adaptive-owned" else "owned-adaptive-task")
                        ui { check(requireNotNull(field(input)).config[SemanticsActions.SetSelection].action?.invoke(0, 5, false) == true) }
                        val save = stable { tag(saveTag) }
                        ui {
                            val density = activity!!.resources.displayMetrics.density
                            val n = requireNotNull(field(input))
                            val inputBox = generateSequence(n) { it.parent }
                                .firstOrNull { it.config.getOrNull(FormGeometryKey) == "field" } ?: n
                            val rect = inputBox.boundsInWindow
                            val available = activity!!.window.decorView.height - imeInset()
                            check(rect.height >= 47 * density && rect.top >= 0 && rect.bottom <= available + density) { "Clipped field $rect / available=$available" }
                            check(n.boundsInWindow.height > 0 && n.boundsInWindow.bottom <= available + density)
                            check(save.height >= 47 * density && save.top >= 0 && save.bottom <= available + density)
                            geometry.put(JSONObject().put("name", "$provider/$name").put("imeInset", imeInset())
                                .put("availableHeight", available).put("inputHeight", rect.height).put("saveBottom", save.bottom))
                        }
                        capture("${provider.substringAfter('.')}-${name}")
                        record("$provider/$name")
                    }
                    rotate(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, android.content.res.Configuration.ORIENTATION_PORTRAIT)
                    keyboard("portrait_docked_ime_selection"); hideKeyboard()
                    rotate(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, android.content.res.Configuration.ORIENTATION_LANDSCAPE)
                    keyboard("landscape_rotation_docked_ime_draft"); hideKeyboard()
                    rotate(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, android.content.res.Configuration.ORIENTATION_PORTRAIT)
                    record("$provider/portrait_rotation_retains_draft")
                    var late: ((AnnotatedString) -> Boolean)? = null
                    ui { late = requireNotNull(field(input)).config[SemanticsActions.SetText].action }
                    val parentKey = editing.request.parentKey
                    val parentBefore = repo.edits.nodeEdit(parentKey)?.value
                    runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK); tap("node_discard_confirm")
                    await("adaptive edit discarded") { editing.closed }
                    ui { late?.invoke(AnnotatedString("late-owned-value")) }; frames()
                    check(repo.edits.nodeEdit(parentKey)?.value == parentBefore && repo.getRule(fixture.id).actions.single() == node)
                    record("$provider/selection_discard_rejects_late_input")
                }
                ui { activity!!.setContent {} }
                runBlocking { repo.edits.find(fixture.id)?.discard() }
            }
        } catch (error: Throwable) {
            failure = error; result.put("error", error.stackTraceToString())
            runCatching { capture("failure") }.onFailure { result.put("failureCaptureError", it.stackTraceToString()) }
        } finally {
            created = null; render = null
            val cleanup = JSONArray(); result.put("cleanup", cleanup)
            fun clean(name: String, block: () -> Unit) {
                val row = JSONObject().put("step", name)
                try { block(); row.put("passed", true) }
                catch (error: Throwable) {
                    row.put("passed", false).put("error", error.stackTraceToString())
                    val first = failure
                    if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
                } finally { cleanup.put(row) }
            }
            clean("composition") { ui { activity?.setContent {} } }
            // Child sessions are exclusively from this fixture's own editor windows.
            // Close descendants first; one failed cleanup does not skip independent owners.
            ownedNodes.values.sortedByDescending { node ->
                generateSequence(node) { ownedNodes[it.request.parentKey] }.take(64).count()
            }.forEach { node -> clean("node:${node.key}") {
                runBlocking { node.discard() }; check(node.closed && repo.edits.nodeEdit(node.key) == null)
            } }
            for (id in owned) {
                clean("draft:$id") {
                    runBlocking { repo.edits.find(id)?.discard() }; repo.edits.retireClosed(id)
                    check(repo.edits.find(id) == null)
                }
                clean("fixture:$id") { repo.delete(id) }
            }
            clean("appearance") { repo.previewAppearance { oldAppearance }; check(repo.appearance.value == oldAppearance) }
            clean("runtime") { repo.runtime.value = oldRuntime; check(repo.runtime.value === oldRuntime) }
            clean("activity") { ui { activity?.finish(); check(activity == null || activity!!.isFinishing) } }
            clean("async-errors") { asyncError.get()?.let { throw it } }
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
            failure?.let { result.put("error", it.stackTraceToString()) }
            result.put("passed", failure == null).put("count", cases.length())
            File(directory, "result.json").writeText(result.toString(2))
            runner.finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
                putString("stream", "HUKORI_NETWORK_EDITOR passed=${failure == null} cases=${cases.length()} part=$part")
                putString("artifacts", directory.absolutePath)
            })
        }
    }
}
