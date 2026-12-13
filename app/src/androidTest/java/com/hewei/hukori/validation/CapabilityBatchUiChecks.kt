package com.hewei.hukori.validation

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsetsController
import android.view.inputmethod.InputMethodManager
import android.view.Choreographer
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Modifier
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.hewei.hukori.*
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.rememberNavBackStack

/** Independent editor package and owned drafts only; never dispatches a real system capability. */
object CapabilityBatchUiChecks {
    private data class Located(val root: View, val node: SemanticsNode)
    const val PACKAGE = "com.hewei.hukori.capabilitybatchhewei.editorcheck"
    @Composable private fun HostBackground() {
        Scaffold { padding ->
            Text("能力配置验证", Modifier.padding(padding).consumeWindowInsets(padding)
                .testTag("capability_batch_host_label"))
        }
    }
    @JvmStatic fun startup(runner: Instrumentation) {
        check(runner.targetContext.packageName == PACKAGE)
        val handler = Thread.UncaughtExceptionHandler { _, error ->
            runCatching { File(runner.targetContext.cacheDir,"capability-batch-ui-uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
        Thread.setDefaultUncaughtExceptionHandler(handler)
        Thread.currentThread().uncaughtExceptionHandler = handler
    }
    @JvmStatic fun run(runner: Instrumentation, stage: String) {
        // Application initialization may replace the process default after onCreate.
        // Bind this owned instrumentation thread too, including UiAutomation.finish failures.
        startup(runner)
        require(stage in setOf("full", "confirm", "ime", "motion")) { "Unknown capability UI stage" }
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository; val vm = HukoriViewModel(app)
        val dir = File(app.getExternalFilesDir(null),"capability-batch-ui-${System.currentTimeMillis()}").apply { mkdirs() }
        val results = JSONArray()
        val pressFailures = JSONArray()
        val rotationSync = JSONArray()
        // Resolve only this test API in the owned instrumentation process. Do not
        // widen process exemptions or change device-wide hidden API policy.
        val rotationSyncMethod by lazy {
            org.lsposed.hiddenapibypass.HiddenApiBypass.getDeclaredMethod(
                android.app.UiAutomation::class.java, "syncInputTransactions"
            ).apply {
                check(declaringClass == android.app.UiAutomation::class.java &&
                    parameterCount == 0 && returnType == Void.TYPE)
                isAccessible = true
            }
        }
        var activity: MainActivity? = null
        var render: (() -> Unit)? = null
        var resumed = CountDownLatch(1)
        val life = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(value: Activity) {
                if(value is MainActivity && value !== activity) { activity=value; render?.invoke(); resumed.countDown() }
            }
            override fun onActivityCreated(value: Activity,state: Bundle?) {}
            override fun onActivityStarted(value: Activity) {}
            override fun onActivityPaused(value: Activity) {}
            override fun onActivityStopped(value: Activity) {}
            override fun onActivitySaveInstanceState(value: Activity,state: Bundle) {}
            override fun onActivityDestroyed(value: Activity) {}
        }
        var edit by mutableStateOf<NodeEditSession?>(null)
        var outputTarget by mutableStateOf<Pair<CapabilityKind, String>?>(null)
        var saveObservation: Pair<NodeEditSession, CountDownLatch>? = null
        var afterMotionDraw:(()->Unit)?=null
        var motionDrawTick by mutableIntStateOf(0)
        var theme by mutableStateOf("LIGHT")
        var hostThemeDark: Boolean? = null
        var scale = 1f
        // This matrix inserts top-level actions and conditions. Its disabled automatic
        // parent supports both; keep a separate manual command for the stop picker.
        val rule = Samples.command().copy(id="capability-batch-ui-${UUID.randomUUID()}",name="能力配置验证",enabled=false,automatic=true,actions=emptyList(),conditions=emptyList())
        val manual=rule.copy(id=rule.id+"-manual",automatic=false)
        check(!rule.isCommand && manual.isCommand)
        var parent: CommandEditSession? = null
        var publishedBefore: RuleDefinition? = null
        fun ui(block: () -> Unit) {
            var error: Throwable? = null
            runner.runOnMainSync { try { block() } catch(t: Throwable) { error=t } }
            error?.let { throw it }
        }
        fun frames(count: Int = 36) {
            val done=CountDownLatch(1)
            var callback:Choreographer.FrameCallback?=null
            var frameFailure:Throwable?=null
            try {
                ui {
                    var left=count
                    callback=object : Choreographer.FrameCallback {
                        override fun doFrame(time: Long) {
                            try {
                                if(--left<=0)done.countDown()
                                else if(done.count>0)Choreographer.getInstance().postFrameCallback(this)
                            } catch(error:Throwable) { frameFailure=error;done.countDown() }
                        }
                    }
                    Choreographer.getInstance().postFrameCallback(requireNotNull(callback))
                }
                check(done.await(8,TimeUnit.SECONDS)) { "Owned UI frame wait timed out" }
                frameFailure?.let { throw it }
                runner.waitForIdleSync()
            } catch(error:Throwable) {
                if(frameFailure==null)frameFailure=error else if(frameFailure!==error)frameFailure!!.addSuppressed(error)
            } finally {
                try { ui { done.countDown();callback?.let { Choreographer.getInstance().removeFrameCallback(it) } } }
                catch(error:Throwable) { if(frameFailure==null)frameFailure=error else if(frameFailure!==error)frameFailure!!.addSuppressed(error) }
            }
            frameFailure?.let { throw it }
        }
        fun locatedNodes(): List<Located> {
            fun owner(view: android.view.View): SemanticsOwner? {
                if(view.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView") return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is android.view.ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            return WindowInspector.getGlobalWindowViews().filter { it.isShown }.flatMap { root ->
                owner(root)?.getAllSemanticsNodes(false).orEmpty().map { Located(root, it) }
            }
        }
        fun nodes(): List<SemanticsNode> = locatedNodes().map { it.node }.filter { it.boundsInWindow.width>0 && it.boundsInWindow.height>0 }
        fun tag(value: String): Located = locatedNodes().single { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == value }
        // Called only on the main thread after the relevant content has settled.
        // Inspect each actual window according to its explicit or inherited appearance contract.
        @Suppress("DEPRECATION")
        fun hostWindowContract(): JSONObject {
            val host = requireNotNull(activity)
            val decor = host.window.decorView
            val dark = requireNotNull(hostThemeDark) { "Fixture theme was not applied to its Activity" }
            val appearance = if (Build.VERSION.SDK_INT >= 30)
                requireNotNull(host.window.insetsController).systemBarsAppearance else decor.systemUiVisibility
            val statusMask = if (Build.VERSION.SDK_INT >= 30) WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            val navigationMask = if (Build.VERSION.SDK_INT >= 30) WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                else View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            val statusLight = appearance and statusMask != 0
            val navigationLight = appearance and navigationMask != 0
            check(statusLight == !dark && navigationLight == !dark) {
                "Fixture system bars differ from resolved theme: theme=$theme dark=$dark appearance=$appearance"
            }
            val safe = requireNotNull(ViewCompat.getRootWindowInsets(decor))
                .getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val labels = locatedNodes().filter { it.root === decor &&
                it.node.config.getOrNull(SemanticsProperties.TestTag) == "capability_batch_host_label" &&
                it.node.boundsInWindow.width > 0 && it.node.boundsInWindow.height > 0 }
            val current = edit
            val backgroundExpected = outputTarget == null && (current == null ||
                nodePresentation(current.value, current.value.component?.let(repo::cachedCapability)) == NodePresentation.SHEET)
            check(!backgroundExpected || labels.size == 1) { "Fixture background label missing or duplicated" }
            val measuredLabels = JSONArray()
            labels.forEach { located ->
                val bounds = located.node.boundsInWindow
                check(bounds.top >= safe.top - 1 && bounds.left >= safe.left - 1 &&
                    bounds.right <= decor.width - safe.right + 1 && bounds.bottom <= decor.height - safe.bottom + 1) {
                    "Fixture label overlaps system bars/cutout: bounds=$bounds safe=$safe"
                }
                measuredLabels.put(JSONObject().put("left",bounds.left).put("top",bounds.top)
                    .put("right",bounds.right).put("bottom",bounds.bottom))
            }
            fun dialogWindow(view: View): android.view.Window? {
                if (view is DialogWindowProvider) return view.window
                if (view is android.view.ViewGroup) repeat(view.childCount) { index ->
                    dialogWindow(view.getChildAt(index))?.let { return it }
                }
                return null
            }
            val dialogs = WindowInspector.getGlobalWindowViews().filter { it.isShown }
                .mapNotNull { root -> dialogWindow(root)?.let { root to it } }.distinctBy { it.second }
            check(!backgroundExpected || current == null || dialogs.isNotEmpty()) {
                "Sheet inspection has no actual Dialog window"
            }
            val dialogAppearances = JSONArray()
            val located = locatedNodes()
            dialogs.forEach { (root, window) ->
                // API30+ getters expose requested appearance only. PhoneWindow's inherited
                // theme flags remain the actual source for Miuix nested menu windows.
                // Classify by the production host marker, never by the returned bit value.
                val explicit = located.any { it.root === root && it.node.config.getOrElse(FormDialogContent) { false } }
                val requested = if (Build.VERSION.SDK_INT >= 30)
                    requireNotNull(window.insetsController).systemBarsAppearance else null
                val flags = window.decorView.systemUiVisibility
                val platform = Build.VERSION.SDK_INT >= 30 && explicit
                val actual = if (platform) requireNotNull(requested) else flags
                val status = actual and (if (platform) WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR) != 0
                val navigation = actual and (if (platform) WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS else View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR) != 0
                dialogAppearances.put(JSONObject().put("statusBarLight",status)
                    .put("navigationBarLight",navigation).put("focused",window.decorView.hasWindowFocus())
                    .put("appearanceSource",if (platform) "platform-explicit" else "theme-flags")
                    .put("requestedAppearance",requested ?: JSONObject.NULL).put("themeFlags",flags)
                    .put("formHost",explicit))
                File(dir,"window-bars-last.json").writeText(dialogAppearances.toString(2))
                check(status == !dark && navigation == !dark) {
                    "Dialog system bars differ from resolved theme: theme=$theme dark=$dark windows=$dialogAppearances"
                }
            }
            return JSONObject().put("theme",theme).put("resolvedThemeDark",dark)
                .put("statusBarLight",statusLight).put("navigationBarLight",navigationLight)
                .put("appearanceSource",if (Build.VERSION.SDK_INT >= 30) "platform" else "legacy")
                .put("windowFocused",decor.hasWindowFocus()).put("backgroundExpected",backgroundExpected)
                .put("windowWidth",decor.width).put("windowHeight",decor.height)
                .put("safeInsets",JSONObject().put("left",safe.left).put("top",safe.top)
                    .put("right",safe.right).put("bottom",safe.bottom))
                .put("labels",measuredLabels).put("dialogWindows",dialogAppearances).put("passed",true)
        }
        fun reveal(find: () -> Located) {
            // Bounded scroll actions reveal the actual target; no periodic state polling.
            repeat(3) {
                var moved = false
                ui {
                    val node = find().node
                    val scroll = generateSequence(node.parent) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.ScrollBy) }
                    if (scroll != null) {
                        val viewport = scroll.boundsInWindow
                        val top = node.positionInWindow.y; val bottom = top + node.size.height
                        val delta = if (bottom > viewport.bottom) bottom - viewport.bottom else if (top < viewport.top) top - viewport.top else 0f
                        if (kotlin.math.abs(delta) > 1f) {
                            check(scroll.config[SemanticsActions.ScrollBy].action!!.invoke(0f, delta)); moved = true
                        }
                    }
                }
                if (!moved) return
                frames(12)
            }
        }
        fun touch(find: () -> Located) {
            reveal(find)
            var x=0f; var y=0f
            ui {
                val target = find(); val bounds = target.node.boundsInWindow
                check(bounds.width > 8 && bounds.height > 8) { "Touch target is clipped" }
                val screen = IntArray(2).also { target.root.getLocationOnScreen(it) }
                val window = IntArray(2).also { target.root.getLocationInWindow(it) }
                x = bounds.center.x + screen[0] - window[0]; y = bounds.center.y + screen[1] - window[1]
            }
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply { source=InputDevice.SOURCE_TOUCHSCREEN }
                try { check(runner.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).injectInputEvent(event, true)) } finally { event.recycle() }
                frames(4)
            }
            frames()
        }
        fun awaitVisibleText(value: String) {
            val done = CountDownLatch(1)
            var roots = emptyList<View>()
            fun present(): Boolean {
                val selected = locatedNodes().singleOrNull {
                    it.node.config.getOrNull(SemanticsProperties.TestTag) == "command_control_selected"
                } ?: return false
                return locatedNodes().any { item ->
                    item.root === selected.root && item.node.boundsInWindow.height > 0 &&
                        generateSequence(item.node) { it.parent }.any { it.id == selected.node.id } &&
                        item.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == value }
                }
            }
            // Metadata arrives asynchronously. Observe real draw events instead of relying
            // on a fixed delay or querying the repository from the assertion.
            var observationFailure: Throwable? = null
            val observer = android.view.ViewTreeObserver.OnPreDrawListener {
                try { if (present()) done.countDown() }
                catch (error: Throwable) { observationFailure=error; done.countDown() }
                true
            }
            try {
                ui {
                    roots = WindowInspector.getGlobalWindowViews().filter { it.isShown }
                    roots.forEach { it.viewTreeObserver.addOnPreDrawListener(observer) }
                    if (present()) done.countDown()
                }
                check(done.await(8, TimeUnit.SECONDS)) { "Selected command name was not displayed: $value" }
                observationFailure?.let { throw it }
            } finally { ui { roots.forEach { if (it.viewTreeObserver.isAlive) it.viewTreeObserver.removeOnPreDrawListener(observer) } } }
        }
        fun clickTag(value: String) = touch { tag(value) }
        fun clickText(value: String) = touch {
            val located = locatedNodes().last { it.node.boundsInWindow.height > 0 && it.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { t -> t.text==value } }
            located.copy(node=generateSequence(located.node) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) })
        }
        fun rotate(orientation: Int) {
            val expected = if(orientation==ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
            val recreated = activity!!.resources.configuration.orientation != expected
            if (recreated) {
                resumed=CountDownLatch(1)
                ui { activity!!.requestedOrientation=orientation }
                check(resumed.await(8,TimeUnit.SECONDS)) { "Rotation did not recreate the owned Activity" }
                frames()
            }
            // Activity recreation and app frames do not wait for the WindowManager/Shell
            // rotation surface. Use the framework's test synchronization before screenshots.
            // No animation-scale changes, injected dummy input, or elapsed-time guess.
            val started = SystemClock.elapsedRealtime()
            val evidence = JSONObject().put("orientation", expected).put("recreated", recreated)
                .put("method", "UiAutomation.syncInputTransactions()")
                .put("access", "HiddenApiBypass.getDeclaredMethod / exact zero-argument method")
            try {
                val automation = runner.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                rotationSyncMethod.invoke(automation)
                frames(2)
                check(activity!!.resources.configuration.orientation == expected)
                evidence.put("returned", true)
            } catch (error: Throwable) {
                evidence.put("returned", false).put("error", error.toString())
                throw error
            } finally {
                evidence.put("elapsedMs", SystemClock.elapsedRealtime() - started)
                rotationSync.put(evidence)
                File(dir, "rotation-sync.json").writeText(rotationSync.toString(2))
            }
        }
        fun values(provider: String): Map<String,JsonElement> = when(provider) {
            ShareContent.ID -> mapOf("text" to JsonPrimitive("中文 A😀"),"attachments" to JsonPrimitive("/owned/example.txt"),"mimeType" to JsonPrimitive("text/plain"),"title" to JsonPrimitive("选择接收应用"))
            InputActions.EDIT_NODE -> mapOf("viewId" to JsonPrimitive("$PACKAGE:id/editor"),"editAction" to JsonPrimitive("SELECT_ALL_PASTE"))
            CommandControls.ENABLED -> mapOf("ruleId" to JsonPrimitive(rule.id))
            CommandControls.STOP_RULE -> mapOf("ruleId" to JsonPrimitive(manual.id))
            QuickSettingsTiles.CLICK, QuickSettingsTiles.STATE -> mapOf("tileSpec" to JsonPrimitive("wifi"))
            TextCapabilities.PROCESS -> mapOf("text" to JsonPrimitive("  中文 A😀  "),"trimSpace" to JsonPrimitive(true),"toPinyin" to JsonPrimitive(true))
            TextCapabilities.REGEX_MATCH, TextCapabilities.REGEX_CONDITION -> mapOf("text" to JsonPrimitive("中文 abc"),"pattern" to JsonPrimitive("(?<word>\\p{L}+)"))
            TextCapabilities.REGEX_REPLACE -> mapOf("text" to JsonPrimitive("中文 abc"),"pattern" to JsonPrimitive("(?<word>\\p{L}+)"),"replacement" to JsonPrimitive("\${word}"))
            else -> emptyMap()
        }
        val definitions = listOf(ShareContent.definition) + InputActions.definitions.filter { it.script!!.provider in InputActions.editors } +
            CommandControls.definitions + QuickSettingsTiles.definitions + ScreenTimeControls.definitions + TextCapabilities.definitions
        check(definitions.size==14 && definitions.count { it.kind==CapabilityKind.ACTION }==11)
        fun open(def: CapabilityDefinition, component: Boolean): NodeEditSession {
            val config=values(def.script!!.provider)
            val node=if(component)ScriptNode(component=CapabilityRef(def.id,def.version,config)) else def.script!!.copy(id=UUID.randomUUID().toString(),configuration=config)
            val session=repo.edits.beginNode(rule.id,NodeFragment(def.kind,node=node),InsertionTarget(def.kind))
            ui { edit=session };frames();return session
        }
        fun motionChecks() {
            val definition=definitions.single { it.script!!.provider==InputActions.EDIT_NODE }
            for(font in listOf(1f,1.6f)) {
                if(font!=scale) {
                    scale=font;resumed=CountDownLatch(1)
                    ui { activity!!.intent.putExtra("ownedCapabilityBatchFontScale",font);activity!!.recreate() }
                    check(resumed.await(8,TimeUnit.SECONDS));frames()
                }
                for(mode in listOf("LIGHT","DARK","MONET_LIGHT","MONET_DARK")) {
                    ui { theme=mode };frames()
                    for(component in listOf(false,true)) {
                    val before=parent!!.working.value
                    val session=open(definition,component)
                    fun section(title:String):SemanticsNode {
                        val heading=tag("form_section_$title").node
                        return generateSequence(heading.parent){it.parent}.first { it.config.getOrElse(FormContentKindKey){""}==FormContentKind.SECTION.name }
                    }
                    fun height(title:String)=section(title).size.height.toDouble()
                    fun expanded(title:String)=tag("form_section_$title").node.config[SemanticsProperties.StateDescription]=="已展开"
                    fun toggle(title:String) {
                        check(tag("form_section_$title").node.config[SemanticsActions.OnClick].action!!.invoke())
                    }
                    fun capture(title:String,id:String,expectedHeight:Double,expectedExpanded:Boolean,
                        mutate:()->Unit,atFrame:(()->Unit)?=null):List<JSONObject> {
                        val samples=mutableListOf<JSONObject>()
                        val done=CountDownLatch(1)
                        var failure:Throwable?=null
                        var frameTime=0L;var sampled=-1L;var firstFrame=0L;var stableDrawnFrames=0
                        var callback:Choreographer.FrameCallback?=null
                        fun probe()=JSONObject().put("frameTimeNanos",frameTime).put("height",height(title))
                            .put("headingTop",tag("form_section_$title").node.positionInWindow.y)
                            .put("expanded",expanded(title))
                        try { ui {
                            samples+=probe()
                            callback=Choreographer.FrameCallback { time ->
                                try {
                                    frameTime=time
                                    if(firstFrame==0L)firstFrame=time
                                    atFrame?.invoke();motionDrawTick++
                                    activity!!.window.decorView.invalidate()
                                    if(done.count>0)Choreographer.getInstance().postFrameCallback(requireNotNull(callback))
                                } catch(error:Throwable) { failure=error;done.countDown() }
                            }
                            afterMotionDraw={
                                if(frameTime!=0L && frameTime!=sampled && done.count>0) {
                                    sampled=frameTime
                                    try {
                                        val sample=probe();samples+=sample
                                        // A quiet tail alone is insufficient: the endpoint is fixed before
                                        // mutation from the expanded baseline or the actual heading height.
                                        stableDrawnFrames=if(kotlin.math.abs(sample.getDouble("height")-expectedHeight)<=1 &&
                                            sample.getBoolean("expanded")==expectedExpanded)stableDrawnFrames+1 else 0
                                        if(samples.size>=42 && frameTime-firstFrame>=1_000_000_000L && stableDrawnFrames>=4)done.countDown()
                                    } catch(error:Throwable) { failure=error;done.countDown() }
                                }
                            }
                            Choreographer.getInstance().postFrameCallback(requireNotNull(callback))
                            mutate()
                        }
                            check(done.await(15,TimeUnit.SECONDS)) {
                                "Draw samples did not reach $expectedHeight px / expanded=$expectedExpanded with four stable frames for $id"
                            }
                        } catch(error:Throwable) {
                            if(failure==null)failure=error else if(failure!==error)failure!!.addSuppressed(error)
                        } finally {
                            try { ui { done.countDown();afterMotionDraw=null;callback?.let { Choreographer.getInstance().removeFrameCallback(it) } } }
                            catch(error:Throwable) { if(failure==null)failure=error else if(failure!==error)failure!!.addSuppressed(error) }
                        }
                        var hostWindow: JSONObject? = null
                        try { ui { hostWindow = hostWindowContract() } }
                        catch(error:Throwable) { if(failure==null)failure=error else if(failure!==error)failure!!.addSuppressed(error) }
                        File(dir,"$id-frames.json").writeText(JSONObject().put("sampling","Choreographer timestamps / page drawWithContent after drawContent")
                            .put("expectedHeight",expectedHeight).put("expectedExpanded",expectedExpanded)
                            .put("firstScheduledFrameNanos",firstFrame).put("stableDrawnFrames",stableDrawnFrames)
                            .put("minimumSamples",42).put("minimumDurationNanos",1_000_000_000L).put("requiredStableFrames",4)
                            .put("hostWindow",hostWindow).put("frames",JSONArray(samples)).put("failure",failure?.toString()).toString(2))
                        failure?.let { throw it }
                        return samples
                    }
                    fun verify(title:String,id:String,opening:Boolean,samples:List<JSONObject>) {
                        val start=samples.first().getDouble("height");val end=samples.last().getDouble("height")
                        val span=kotlin.math.abs(end-start);val density=activity!!.resources.displayMetrics.density
                        check(span>100*density) { "$id did not exercise a long form: $span" }
                        check(if(opening)end>start else end<start)
                        val drawn=samples.drop(1)
                        val middle=drawn.filter { (it.getDouble("height")-start)/(end-start) in .1.. .9 }
                        check(middle.size>=7) { "$id has fewer than seven actual middle frames" }
                        val middleMs=(middle.last().getLong("frameTimeNanos")-middle.first().getLong("frameTimeNanos"))/1_000_000.0
                        check(middleMs>=140.0) { "$id visible middle is too short: $middleMs ms" }
                        check(drawn.zipWithNext().all { (a,b) ->
                            if(opening)b.getDouble("height")+1>=a.getDouble("height") else b.getDouble("height")<=a.getDouble("height")+1
                        }) { "$id height is not monotonic" }
                        check(drawn.takeLast(4).all { kotlin.math.abs(it.getDouble("height")-end)<=1 }) { "$id did not settle" }
                        if(!opening)ui {
                            check(kotlin.math.abs(end-tag("form_section_$title").node.size.height)<=1) { "$id retained body height after close" }
                        }
                        val first=drawn.indexOfFirst { kotlin.math.abs(it.getDouble("height")-start)>1 }
                        check(first>=0)
                        results.put(JSONObject().put("id",id).put("theme",mode).put("fontScale",font).put("framesFile","$id-frames.json")
                            .put("component",component).put("opening",opening).put("middleFrames",middle.size).put("middleMillis",middleMs)
                            .put("firstChangedFrame",first).put("initialHeight",start).put("finalHeight",end).put("passed",true))
                    }
                    for(title in listOf("目标","定位范围")) {
                        // Ensure the parent remains open before measuring its nested group.
                        ui { if(title=="定位范围" && !expanded("目标"))toggle("目标") };frames(60)
                        reveal { tag("form_section_$title") }
                        ui { if(!expanded(title))toggle(title) };frames(60)
                        val baseline=session.value
                        val stem="motion-${if(title=="目标")"target" else "region"}-$component-$mode-$font"
                        var expandedHeight=0.0;var collapsedHeight=0.0
                        ui {
                            check(expanded(title))
                            expandedHeight=height(title)
                            collapsedHeight=tag("form_section_$title").node.size.height.toDouble()
                        }
                        val close=capture(title,"$stem-close",collapsedHeight,false,{toggle(title)})
                        verify(title,"$stem-close",false,close)
                        val open=capture(title,"$stem-open",expandedHeight,true,{toggle(title)})
                        verify(title,"$stem-open",true,open)
                        val low=open.first().getDouble("height");val high=open.last().getDouble("height")
                        var reversed=false;var reversalHeight=0.0
                        val reverse=capture(title,"$stem-reverse",expandedHeight,true,{toggle(title)},{
                            val current=height(title)
                            if(!reversed && (current-low)/(high-low) in .25.. .75) {
                                reversalHeight=current;toggle(title);reversed=true
                            }
                        })
                        check(reversed && reversalHeight in (low+1)..(high-1)) { "$stem did not reverse during motion" }
                        check(kotlin.math.abs(reverse.last().getDouble("height")-high)<=2)
                        ui { check(expanded(title)) }
                        check(reverse.minOf { it.getDouble("height") }> low+1) { "$stem restarted from a closed endpoint" }
                        check(!session.modified && session.value==baseline && parent!!.working.value==before)
                        results.put(JSONObject().put("id","$stem-reverse").put("theme",mode).put("fontScale",font)
                            .put("component",component).put("framesFile","$stem-reverse-frames.json").put("reversalHeight",reversalHeight).put("draftUnchanged",true).put("passed",true))
                    }
                    ui { activity!!.onBackPressedDispatcher.onBackPressed() };frames()
                    check(session.closed && parent!!.working.value==before && repo.getRule(rule.id)==publishedBefore)
                    }
                }
            }
        }

        fun geometry(id: String): JSONArray {
            val gaps = JSONArray()
            ui {
                locatedNodes().groupBy { it.root }.forEach { (root, located) ->
                    val all = located.map { it.node }
                    // Pick tools are a real grid between preferences and fields. Its shared
                    // semantic ancestor is a section boundary, not blank vertical spacing.
                    val picks = all.filter { it.config.getOrElse(SemanticsProperties.TestTag) { "" }.startsWith("input_pick_") }
                    val toolRoot = picks.firstOrNull()?.let { first ->
                        generateSequence(first.parent) { it.parent }.firstOrNull { ancestor ->
                            picks.all { pick -> generateSequence(pick.parent) { it.parent }.any { it.id == ancestor.id } }
                        }
                    }
                    fun kind(node: SemanticsNode): String? = when {
                        node.id == toolRoot?.id -> "section"
                        node.config.getOrElse(PreferenceContourKey) { "" } == "row" -> "row"
                        node.config.getOrElse(PreferenceContourKey) { "" } == "surface" -> "surface"
                        node.config.getOrElse(FormGeometryKey) { "" } == "field" || node.config.getOrElse(FormContentKindKey) { "" } == "FIELD" -> "field"
                        node.config.contains(SemanticsProperties.Heading) && node.config.getOrElse(SemanticsProperties.TestTag) { "" }.startsWith("form_section_") -> "heading"
                        node.config.getOrElse(DescriptionBlock) { false } || node.config.getOrElse(FormContentKindKey) { "" } == "SECTION" -> "section"
                        else -> null
                    }
                    val controls = all.filter { kind(it) != null }
                    // Check each nested section independently. Flattening the whole page
                    // counts its 48dp heading and 4dp body gap as a 64dp sibling gap.
                    val groups = controls.groupBy { node ->
                        generateSequence(node.parent) { it.parent }.firstOrNull { kind(it) != null }?.id
                    }
                    val density = root.resources.displayMetrics.density
                    groups.forEach { (scope, siblings) ->
                        siblings.sortedBy { it.positionInWindow.y }.zipWithNext().filter { (a, b) ->
                            a.boundsInWindow.height > 0 && b.boundsInWindow.height > 0 &&
                                kotlin.math.abs(a.boundsInWindow.bottom - (a.positionInWindow.y + a.size.height)) < 1 &&
                                kotlin.math.abs(b.boundsInWindow.top - b.positionInWindow.y) < 1
                        }.forEach { (a, b) ->
                            val gap = (b.boundsInWindow.top - a.boundsInWindow.bottom) / density
                            val expected = when {
                                kind(a) == "heading" -> 4f
                                kind(a) == "row" && kind(b) == "row" -> 0f
                                kind(a) == "section" || kind(b) == "section" -> 12f
                                kind(a) == "field" || kind(b) == "field" -> 6f
                                else -> 12f
                            }
                            check(kotlin.math.abs(gap - expected) < .6f) { "$id scope=$scope ${kind(a)} -> ${kind(b)}: $gap dp; expected $expected" }
                            gaps.put(JSONObject().put("scope", scope ?: "window").put("from", kind(a)).put("to", kind(b))
                                .put("gapDp", gap).put("expectedDp", expected))
                        }
                    }
                }
            }
            return gaps
        }
        fun inspect(id: String) {
            var hostWindow: JSONObject? = null
            ui {
                hostWindow = hostWindowContract()
                val visible=nodes();val layouts=mutableListOf<TextLayoutResult>()
                visible.forEach { it.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts) }
                File(dir,"$id-semantics.txt").writeText(visible.joinToString("\n") { "${it.boundsInWindow} ${it.config}" })
                val measured = JSONArray(layouts.map { it.layoutInput.density.fontScale })
                val windows = WindowInspector.getGlobalWindowViews()
                val windowScales = JSONArray(windows.map {
                    JSONObject().put("view",it.javaClass.name).put("focused",it.hasWindowFocus())
                        .put("shown",it.isShown).put("attached",it.isAttachedToWindow)
                        .put("visibility",it.visibility).put("windowVisibility",it.windowVisibility)
                        .put("fontScale",it.resources.configuration.fontScale)
                })
                File(dir,"$id-font-scale.json").writeText(JSONObject().put("expected",scale)
                    .put("activity",activity!!.resources.configuration.fontScale).put("textLayouts",measured)
                    .put("windows",windowScales).toString(2))
                check(windows.any { it.isShown } && visible.isNotEmpty()) {
                    "Owned UI has no visible semantic content: $id; windows=$windowScales"
                }
                check(layouts.isNotEmpty() && layouts.all { kotlin.math.abs(it.layoutInput.density.fontScale-scale)<.01f }) {
                    "Window/page font scale mismatch: $id; activity=${activity!!.resources.configuration.fontScale}; layouts=$measured; windows=$windowScales"
                }
                check(visible.any { it.config.getOrElse(SemanticsProperties.TestTag) { "" }=="node_config_save" }) { "Save action missing: $id" }
            }
            val image=requireNotNull(runner.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).takeScreenshot())
            try { File(dir,"$id.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG,100,it) } } finally { image.recycle() }
            results.put(JSONObject().put("id",id).put("theme",theme).put("fontScale",scale).put("visibleControlGaps",geometry(id)).put("hostWindow",hostWindow))
        }
        fun nestedEditorMenuBars(id: String) {
            val session = requireNotNull(edit)
            val draft = session.value
            val parentBefore = parent!!.working.value
            fun capture(suffix: String): JSONObject {
                var host: JSONObject? = null
                val image = requireNotNull(runner.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).takeScreenshot())
                try { File(dir,"$id-$suffix.png").outputStream().use {
                    check(image.compress(Bitmap.CompressFormat.PNG,100,it))
                } } finally { image.recycle() }
                ui { host = hostWindowContract() }
                return requireNotNull(host)
            }
            val before = capture("before")
            check(before.getJSONArray("dialogWindows").length() == 1)
            clickText("编辑操作")
            val nested = capture("nested")
            check(nested.getJSONArray("dialogWindows").length() == 2) {
                "The editing-operation menu must expose its own actual Dialog window"
            }
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK); frames()
            val after = capture("after")
            check(after.getJSONArray("dialogWindows").length() == 1)
            check(edit === session && !session.closed && session.value == draft && parent!!.working.value == parentBefore) {
                "Dismissing only the nested menu changed the editor draft"
            }
            results.put(JSONObject().put("id",id).put("theme",theme).put("fontScale",scale)
                .put("hostWindow",nested).put("beforeWindow",before).put("afterWindow",after)
                .put("nestedMenuDismissOnly",true).put("draftUnchanged",true).put("passed",true))
        }
        fun pressCheck(id: String) {
            var row: Located? = null
            ui { row = locatedNodes().firstOrNull {
                it.root.hasWindowFocus() && it.node.config.getOrElse(PreferenceContourKey) { "" } == "row" &&
                    it.node.boundsInWindow.height >= it.node.size.height - 1 && it.node.boundsInWindow.height > 8
            } }
            val target = row ?: return
            val draft = edit!!.value
            var left = 0; var top = 0; var width = 0; var height = 0
            ui {
                val screen = IntArray(2).also { target.root.getLocationOnScreen(it) }
                val window = IntArray(2).also { target.root.getLocationInWindow(it) }
                val bounds = target.node.boundsInWindow
                left = kotlin.math.ceil(bounds.left + screen[0] - window[0]).toInt()
                top = kotlin.math.ceil(bounds.top + screen[1] - window[1]).toInt()
                width = kotlin.math.floor(bounds.right + screen[0] - window[0]).toInt() - left
                height = kotlin.math.floor(bounds.bottom + screen[1] - window[1]).toInt() - top
            }
            fun capture(): Bitmap {
                val full = requireNotNull(runner.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).takeScreenshot())
                return try { Bitmap.createBitmap(full, left, top, width, height) } finally { full.recycle() }
            }
            fun save(image: Bitmap, suffix: String) {
                File(dir, "$id-$suffix.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            val before = capture()
            var down = 0L
            fun pointer(action: Int) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, left + width / 2f, top + height / 2f, 0)
                    .apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try { check(runner.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).injectInputEvent(event, true)) } finally { event.recycle() }
            }
            fun distance(a: Int, b: Int): Int = maxOf(kotlin.math.abs(android.graphics.Color.red(a)-android.graphics.Color.red(b)),
                kotlin.math.abs(android.graphics.Color.green(a)-android.graphics.Color.green(b)), kotlin.math.abs(android.graphics.Color.blue(a)-android.graphics.Color.blue(b)))
            val samples = JSONArray()
            var initialChanged = 0
            var paintedCorner = false
            try {
                save(before, "before-press")
                // Run the original 12-frame check first. Each diagnostic gets a new gesture,
                // so screenshot capture/encoding never extends another sample's press duration.
                val sampleFrames = if (id.startsWith("press-regression-")) listOf(12, 4, 24, 36) else listOf(12)
                for (frame in sampleFrames) {
                    var pressed: Bitmap? = null
                    var captureStarted = 0L
                    var captureFinished = 0L
                    down = SystemClock.uptimeMillis()
                    try {
                        try {
                            pointer(MotionEvent.ACTION_DOWN)
                            frames(frame)
                            captureStarted = SystemClock.uptimeMillis()
                            pressed = capture()
                            captureFinished = SystemClock.uptimeMillis()
                        } finally { pointer(MotionEvent.ACTION_CANCEL) }
                        val image = requireNotNull(pressed)
                        var changed = 0
                        var maxDelta = 0
                        for (y in 4 until height - 4 step 4) for (x in 4 until width - 4 step 4) {
                            val delta = distance(before.getPixel(x,y), image.getPixel(x,y))
                            maxDelta = maxOf(maxDelta, delta)
                            if (delta > 3) changed++
                        }
                        val cornerDelta = listOf(1 to 1, width-2 to 1, 1 to height-2, width-2 to height-2)
                            .maxOf { (x,y) -> distance(before.getPixel(x,y), image.getPixel(x,y)) }
                        paintedCorner = paintedCorner || cornerDelta > 3
                        if (frame == 12) initialChanged = changed
                        samples.put(JSONObject().put("frame",frame).put("independentGesture",true)
                            .put("captureStartedMs",captureStarted-down).put("captureFinishedMs",captureFinished-down)
                            .put("captureDurationMs",captureFinished-captureStarted)
                            .put("changedPixelSamples",changed).put("maxChannelDelta",maxDelta).put("cornerDelta",cornerDelta))
                        save(image, if (frame == 12) "pressed" else "pressed-frame-$frame")
                        File(dir,"$id-press-timeline.json").writeText(samples.toString(2))
                    } finally { pressed?.recycle() }
                    frames()
                    check(edit!!.value == draft) { "Cancelled pointer changed configuration" }
                }
                val cancelled = capture()
                try { save(cancelled, "press-cancelled") } finally { cancelled.recycle() }
                // Pixel assertions can be reported without preventing independent editor
                // checks. Input, screenshot, cleanup or draft failures still abort immediately.
                val feedback = runCatching {
                    check(initialChanged > 8) { "No real press feedback at 12 frames: $id; samples=$samples" }
                    check(!paintedCorner) { "Transparent row press paints corners: $id; samples=$samples" }
                }
                val report = JSONObject().put("id", "$id-press").put("passed",feedback.isSuccess)
                    .put("changedPixelSamples", initialChanged).put("timeline",samples)
                feedback.exceptionOrNull()?.let { error ->
                    report.put("failure",error.toString())
                    pressFailures.put(report)
                    File(dir,"press-failures.json").writeText(pressFailures.toString(2))
                }
                results.put(report)
            } finally { before.recycle() }
        }
        fun fieldCandidates() = locatedNodes().filter { it.node.config.contains(SemanticsActions.SetText) }
        fun keyboardSelectionChecks(def: CapabilityDefinition, component: Boolean) {
            val before = parent!!.working.value
            val session = open(def, component)
            var selectedId = -1
            ui { selectedId = fieldCandidates().firstOrNull()?.node?.id ?: -1 }
            if (selectedId < 0) {
                if (nodePresentation(session.value, def) == NodePresentation.SHEET) clickTag("node_config_cancel")
                else { ui { activity!!.onBackPressedDispatcher.onBackPressed() }; frames() }
                check(session.closed && parent!!.working.value == before)
                results.put(JSONObject().put("id", "ime-${def.script!!.provider}-$component").put("applicable", false).put("reason", "No editable text field"))
                return
            }
            fun field() = fieldCandidates().single { it.node.id == selectedId }
            touch(::field)
            ui {
                val target = field()
                val focus = requireNotNull(target.root.findFocus())
                target.root.context.getSystemService(InputMethodManager::class.java).showSoftInput(focus, InputMethodManager.SHOW_IMPLICIT)
            }
            frames(90)
            // An empty note/output field has no selectable text. Compose correctly returns
            // false for a SetSelection request that leaves (0, 0) unchanged. Seed only this
            // owned draft through its real edit callback before testing a nonempty selection.
            var seededEmptyField = false
            ui {
                val target = field()
                if (target.node.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty().isEmpty()) {
                    check(requireNotNull(target.node.config[SemanticsActions.SetText].action).invoke(AnnotatedString("hukoriOwnedSelection")))
                    seededEmptyField = true
                }
            }
            if (seededEmptyField) frames()
            var bottomInset = 0
            var lateEdit: ((AnnotatedString) -> Boolean)? = null
            var toolTag: String? = null
            var selectionLength = 0
            ui {
                val target = field()
                val insets = requireNotNull(ViewCompat.getRootWindowInsets(target.root))
                bottomInset = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                check(insets.isVisible(WindowInsetsCompat.Type.ime()) && bottomInset > 0) { "Docked IME did not compress ${def.id}" }
                check(target.node.boundsInWindow.height >= 48 * target.root.resources.displayMetrics.density - 1) { "IME left no readable input" }
                val text = target.node.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
                selectionLength = text.length
                check(selectionLength > 0) { "Owned selection fixture stayed empty: ${def.id}" }
                val prior = target.node.config.getOrNull(SemanticsProperties.TextSelectionRange)
                File(dir, "ime-selection-setup-${def.script!!.provider}-$component.json").writeText(
                    JSONObject().put("provider", def.script!!.provider).put("component", component)
                        .put("seededEmptyField", seededEmptyField).put("textLength", selectionLength)
                        .put("priorSelection", prior?.toString()).put("imeBottomPixels", bottomInset).toString(2))
                if (prior?.start != 0 || prior.end != text.length) {
                    val selection = requireNotNull(target.node.config.getOrNull(SemanticsActions.SetSelection)?.action)
                    check(selection.invoke(0, text.length, false)) { "Selection request rejected: ${def.id}" }
                }
                lateEdit = target.node.config[SemanticsActions.SetText].action
                toolTag = locatedNodes().firstOrNull {
                    it.root === target.root && it.node.config.getOrElse(SemanticsProperties.TestTag) { "" }.startsWith("input_tools_")
                }?.node?.config?.getOrNull(SemanticsProperties.TestTag)
            }
            frames()
            ui {
                val selected = requireNotNull(field().node.config.getOrNull(SemanticsProperties.TextSelectionRange))
                check(selected.start == 0 && selected.end == selectionLength && !selected.collapsed) {
                    "Selection did not cover the owned input: ${def.id} / $selected"
                }
            }
            val draft = session.value
            toolTag?.let { key ->
                clickTag(key)
                ui { check(tag("reference_tools_dialog").node.boundsInWindow.height > 0) }
                clickTag("reference_tools_close")
                check(!session.closed && session.value == draft) { "Closing selection tools mutated the draft" }
            }
            // Tool windows may legitimately dismiss the keyboard. Reopen it before the
            // compressed-window reachability check; the earlier inset cannot prove this phase.
            reveal(::field)
            touch(::field)
            ui {
                val target = field()
                val focus = requireNotNull(target.root.findFocus())
                target.root.context.getSystemService(InputMethodManager::class.java)
                    .showSoftInput(focus, InputMethodManager.SHOW_IMPLICIT)
            }
            frames(90)
            ui {
                val target = field()
                val selected = target.node.config.getOrNull(SemanticsProperties.TextSelectionRange)
                if (selected?.start != 0 || selected.end != selectionLength) {
                    check(requireNotNull(target.node.config.getOrNull(SemanticsActions.SetSelection)?.action)
                        .invoke(0, selectionLength, false)) { "Selection after tools was rejected" }
                }
            }
            frames()
            reveal { tag("node_config_save") }
            var saveBottomInset = 0
            ui {
                val save = tag("node_config_save")
                val insets = requireNotNull(ViewCompat.getRootWindowInsets(save.root))
                saveBottomInset = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                check(insets.isVisible(WindowInsetsCompat.Type.ime()) && saveBottomInset > 0) {
                    "Docked IME disappeared before save reachability: ${def.id}"
                }
                check(save.node.boundsInWindow.height >= save.node.size.height - 1) { "Save action clipped with IME" }
            }
            inspect("ime-${def.script!!.provider}-$component")
            if (nodePresentation(session.value, def) == NodePresentation.SHEET) clickTag("node_config_cancel")
            else {
                ui { activity!!.onBackPressedDispatcher.onBackPressed() }; frames()
                if (!session.closed && session.modified) clickText("放弃修改")
            }
            check(session.closed && parent!!.working.value == before)
            // Replay a captured input callback after the editor has exited. This is a
            // controlled late-callback check, distinct from the real touches above.
            ui { lateEdit?.invoke(AnnotatedString("已结束草稿不得接收此值")) }
            frames()
            check(parent!!.working.value == before && repo.getRule(rule.id) == publishedBefore)
            results.put(JSONObject().put("id", "ime-selection-cancel-${def.script!!.provider}-$component")
                .put("imeBottomPixels", bottomInset).put("imeAtSaveBottomPixels", saveBottomInset)
                .put("selectionLength", selectionLength)
                .put("seededEmptyField", seededEmptyField).put("toolsClosed", toolTag != null)
                .put("lateCallback", "captured Semantics SetText invoked after exit; parent and persisted rule unchanged"))
        }
        var failure: Throwable? = null
        val previousRuntime = repo.runtime.value
        app.registerActivityLifecycleCallbacks(life)
        try {
            // Exercise the production parameter contract before any UI interactions.
            // Unknown fields are fixture errors; never hide them by filtering the input.
            val fixtureChecks = JSONArray()
            for (definition in definitions) {
                val provider = requireNotNull(definition.script).provider
                val supplied = values(provider)
                val observation = JSONObject().put("provider", provider)
                    .put("kind", definition.kind.name).put("suppliedKeys", JSONArray(supplied.keys.toList()))
                try {
                    val resolved = CapabilityRules.arguments(definition, supplied)
                    observation.put("passed", true).put("resolvedKeys", JSONArray(resolved.keys.toList()))
                } catch (error: Throwable) {
                    observation.put("passed", false).put("failure", error.stackTraceToString())
                    throw IllegalArgumentException("Invalid UI fixture: $provider", error)
                } finally {
                    fixtureChecks.put(observation)
                    File(dir, "fixture-parameters.json").writeText(fixtureChecks.toString(2))
                }
            }
            repo.save(rule);repo.save(manual);publishedBefore=repo.getRule(rule.id);parent=repo.edits.open(rule.id,rule,true);runBlocking { parent!!.declineRecovery() }
            repo.runtime.value=EditorUiChecks.FakeRuntime(repo).apply { protocol=com.hewei.hukori.ipc.Protocol.RUNTIME_VERSION }
            render={
                val host = requireNotNull(activity)
                host.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                host.setContent { HukoriAppTheme(parseThemeModeOrDefault(theme)) {
                    val dark = MiuixTheme.colorScheme.background.luminance() < .5f
                    SideEffect { host.setSystemBarDarkMode(dark); hostThemeDark = dark }
                    val current=edit
                    val output=outputTarget
                    if(output!=null) {
                        val draft=rememberDraft(vm,rule.id) { rule }
                        val fragment=requireNotNull(draft.rule.fragment(output.first,output.second))
                        Scaffold { padding -> Column(Modifier.padding(padding).consumeWindowInsets(padding)) {
                            CommandNodeRow(vm,draft,fragment,Modifier,open={ error("Output test unexpectedly opened a different editor") })
                        } }
                    } else if(current!=null && nodePresentation(current.value,current.value.component?.let(repo::cachedCapability))==NodePresentation.PAGE) key(current.key) {
                        // Unmodified pages delegate system back to NavDisplay. The owned harness
                        // must supply that owner, just as HukoriApp does, before testing back.
                        val route=remember(current.key) { Route.CapabilityInstance(current.key,current.id,current.kind) }
                        val stack=rememberNavBackStack<Route>(Route.Home,route)
                        val navigationScope=rememberCoroutineScope()
                        fun leave() {
                            if(stack.lastOrNull()==route) stack.removeLastOrNull()
                            if(edit===current) edit=null
                        }
                        NavigationInteractionHost(stack.lastOrNull()) {
                            NavDisplay(stack,onBack={
                                if(stack.lastOrNull()==route) {
                                    if(current.modified) current.confirmExit.value=true
                                    else navigationScope.launch { current.discard();leave() }
                                }
                            }) {
                                visibleEntry<Route.Home> { HostBackground() }
                                visibleEntry<Route.CapabilityInstance> {
                                    Box(Modifier.fillMaxSize().drawWithContent { motionDrawTick;drawContent();afterMotionDraw?.invoke() },propagateMinConstraints=true) {
                                    NodeConfigurationPage(vm,current,back=::leave,saved={
                                        leave()
                                        saveObservation?.takeIf { it.first === current }?.second?.countDown()
                                    },open={})
                                    }
                                }
                            }
                        }
                    } else HostBackground()
                    NodeConfigurationSheet(vm,current?.takeIf { nodePresentation(it.value,it.value.component?.let(repo::cachedCapability))==NodePresentation.SHEET }) { saved ->
                        edit=null
                        if(saved) saveObservation?.takeIf { it.first === current }?.second?.countDown()
                    }
                } }
            }
            runner.startActivitySync(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("ownedCapabilityBatchFontScale",scale))
            check(resumed.await(8,TimeUnit.SECONDS));frames()
            rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            if(stage == "motion") { motionChecks() } else {
            scale=1.6f; resumed=CountDownLatch(1)
            ui { activity!!.intent.putExtra("ownedCapabilityBatchFontScale",scale); activity!!.recreate() }
            check(resumed.await(8,TimeUnit.SECONDS));frames()
            if(stage == "full") {
                ui { theme="MONET_LIGHT" };frames()
                val pressDefinition=definitions.single { it.script!!.provider==CommandControls.ENABLED }
                val pressSession=open(pressDefinition,false)
                awaitVisibleText(rule.name)
                inspect("press-regression-command-MONET_LIGHT-1.6")
                pressCheck("press-regression-command-MONET_LIGHT-1.6")
                clickTag("node_config_cancel")
                check(pressSession.closed)
                for(font in listOf(1f,1.6f)) {
                    if(font!=scale) {
                        scale=font;resumed=CountDownLatch(1)
                        ui { activity!!.intent.putExtra("ownedCapabilityBatchFontScale",font);activity!!.recreate() }
                        check(resumed.await(8,TimeUnit.SECONDS));frames()
                    }
                    for(mode in listOf("LIGHT","DARK","MONET_LIGHT","MONET_DARK")) {
                        ui { theme=mode };frames()
                        for(def in definitions) for(component in listOf(false,true)) {
                            val before=parent!!.working.value;val session=open(def,component)
                            if (def.script!!.provider in setOf(CommandControls.ENABLED, CommandControls.STOP_RULE)) {
                                awaitVisibleText(if (def.script!!.provider == CommandControls.STOP_RULE) "${manual.name} / ${manual.id}" else rule.name)
                                check(!session.modified && session.value == session.original) { "Resolving the selected name changed the draft" }
                            }
                            inspect("${def.script!!.provider}-$component-$mode-$font")
                            pressCheck("${def.script!!.provider}-$component-$mode-$font")
                            if (def.script!!.provider == InputActions.EDIT_FOCUSED)
                                nestedEditorMenuBars("nested-editor-menu-$component-$mode-$font")
                            if(nodePresentation(session.value,def)==NodePresentation.SHEET) clickTag("node_config_cancel")
                            else { ui { activity!!.onBackPressedDispatcher.onBackPressed() };frames() }
                            check(session.closed) { "Cancel/back did not close ${def.id}" }
                            check(parent!!.working.value==before) { "Cancel changed parent: ${def.id}" }
                        }
                    }
                }
                // Recreate actual portrait/landscape windows with every native/component form open.
                // The same editor session remains owned by this harness, matching a configuration change.
                for(def in definitions) for(component in listOf(false,true)) {
                    val before=parent!!.working.value; val session=open(def,component); val draft=session.value
                    rotate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
                    check(edit===session && !session.closed && session.value==draft)
                    reveal { tag("node_config_save") }
                    inspect("rotation-${def.script!!.provider}-$component-landscape")
                    rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
                    check(edit===session && !session.closed && session.value==draft)
                    if(nodePresentation(session.value,def)==NodePresentation.SHEET) clickTag("node_config_cancel")
                    else { ui { activity!!.onBackPressedDispatcher.onBackPressed() };frames() }
                    check(session.closed && parent!!.working.value==before)
                }
            } else { ui { theme="MONET_DARK" }; frames() }
            fun outputNameChecks(def: CapabilityDefinition, component: Boolean, id: String) {
                val original=parent!!.working.value
                val fragment=requireNotNull(original.fragment(def.kind,id))
                val field=NodeContextRegistry.fields(fragment,def).single()
                val renamed="hukoriOwnedOutput"
                fun input(value: String) {
                    ui {
                        val target=fieldCandidates().single { it.root.hasWindowFocus() }
                        check(target.node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value)))
                    }
                    frames()
                }
                fun capture(suffix: String) {
                    val image=requireNotNull(runner.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).takeScreenshot())
                    try { File(dir,"output-${def.script!!.provider}-$component-$suffix.png").outputStream().use {
                        check(image.compress(Bitmap.CompressFormat.PNG,100,it))
                    } } finally { image.recycle() }
                }
                ui { outputTarget=def.kind to id };frames()
                clickTag("node_context_$id")
                ui {
                    check(tag("context_${field.key}").node.boundsInWindow.height>0)
                    check(nodes().any { it.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { text -> text.text==field.type } })
                }
                capture("before")
                clickTag("edit_context_${field.key}");input(renamed);clickText("取消")
                check(parent!!.working.value==original) { "Output name cancellation changed the parent draft" }
                clickTag("edit_context_${field.key}");input(renamed);clickText("确定")
                val changed=requireNotNull(parent!!.working.value.fragment(def.kind,id))
                check(changed==fragment.copy(node=fragment.node!!.copy(outputKey=renamed))) { "Output rename changed unrelated node fields" }
                check(NodeContextRegistry.fields(changed,def).single().let { it.key==renamed && it.type==field.type })
                check(repo.getRule(rule.id)==publishedBefore) { "Output name confirmation published the command" }
                ui { check(tag("context_$renamed").node.boundsInWindow.height>0) }
                capture("renamed");clickText("关闭")
                // Parent draft survives rotation; the reopened context panel uses its new key.
                rotate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
                rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
                clickTag("node_context_$id");clickTag("edit_context_$renamed");input("");clickText("确定")
                check(parent!!.working.value==original) { "Clearing an output name did not restore the default" }
                check(repo.getRule(rule.id)==publishedBefore)
                capture("default-restored");clickText("关闭")
                ui { outputTarget=null };frames()
                results.put(JSONObject().put("id","output-name-${def.script!!.provider}-$component")
                    .put("type",field.type).put("entry","production CommandNodeRow / NodeContextSheet")
                    .put("cancel",true).put("confirmOnlyParentDraft",true).put("rotationReopen",true).put("blankRestoresDefault",true))
            }
            // Focused stages diagnose independently; full still executes every stage.
            // Confirm both native and component nodes using the real controls. Publication stays at the parent.
            if(stage != "ime") for(def in definitions) for(component in listOf(false,true)) {
                val before=parent!!.working.value;val session=open(def,component)
                val saved = CountDownLatch(1)
                val saveId = "confirm-${def.script!!.provider}-$component"
                val saveEvidence = JSONObject().put("provider",def.script!!.provider).put("component",component)
                    .put("parentAutomatic",!parent!!.working.value.isCommand)
                    .put("fragment",Wire.json.encodeToString(NodeFragment.serializer(),session.value))
                ui {
                    saveObservation = session to saved
                    val target = tag("node_config_save")
                    saveEvidence.put("beforeBounds",target.node.boundsInWindow.toString())
                        .put("beforeSemantics",target.node.config.toString())
                }
                val started = SystemClock.elapsedRealtime()
                try {
                    clickTag("node_config_save")
                    // confirm() validates and closes the child draft on Dispatchers.IO.
                    // App frames cannot establish that the repository operation completed.
                    // Observe the production success callback; never confirm from the harness.
                    check(saved.await(8,TimeUnit.SECONDS)) { "Save callback missing: $saveId" }
                    check(session.closed) { "Save callback preceded draft closure: $saveId" }
                    saveEvidence.put("saved",true)
                } catch(error: Throwable) {
                    saveEvidence.put("failure",error.stackTraceToString())
                    try {
                        ui {
                            saveEvidence.put("closed",session.closed)
                                .put("parentClosed",parent!!.closed)
                                .put("childRecovery",session.child.recovery.value != null)
                                .put("parentRecovery",parent!!.recovery.value != null)
                            File(dir,"$saveId-semantics.txt").writeText(nodes().joinToString("\n") { "${it.boundsInWindow} ${it.config}" })
                        }
                        saveEvidence.put("validationFailure",runCatching { session.validate() }.exceptionOrNull()?.stackTraceToString())
                        val image=requireNotNull(runner.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).takeScreenshot())
                        try { File(dir,"$saveId.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG,100,it) } }
                        finally { image.recycle() }
                    } catch(diagnostic: Throwable) { if(diagnostic !== error) error.addSuppressed(diagnostic) }
                    throw error
                } finally {
                    ui { saveObservation = null }
                    saveEvidence.put("elapsedMs",SystemClock.elapsedRealtime()-started)
                    File(dir,"$saveId.json").writeText(saveEvidence.toString(2))
                }
                val after=parent!!.working.value
                check(after.actions.size+after.conditions.size==before.actions.size+before.conditions.size+1)
                // insertNode creates a fresh instance. Follow the actual parent delta, never
                // the closed child draft's ID, while proving that existing nodes are untouched.
                val previousIds=(before.actions+before.conditions).map { it.id }.toSet()
                val inserted=(after.actions+after.conditions).filterNot { it.id in previousIds }.single()
                val withoutInserted=when(def.kind) {
                    CapabilityKind.ACTION -> after.copy(actions=after.actions.filterNot { it.id==inserted.id })
                    CapabilityKind.CONDITION -> after.copy(conditions=after.conditions.filterNot { it.id==inserted.id })
                    else -> error("This batch contains only action and condition nodes")
                }
                check(withoutInserted==before) { "Node confirmation changed existing parent content: $saveId" }
                val confirmed=requireNotNull(session.value.node)
                check(inserted.id!=confirmed.id && inserted==confirmed.copy(id=inserted.id)) {
                    "Inserted node does not match the confirmed child: $saveId"
                }
                check(repo.getRule(rule.id)==publishedBefore) { "Node confirmation published the parent" }
                check(Wire.json.decodeFromString<RuleDefinition>(Wire.json.encodeToString(RuleDefinition.serializer(),after))==after)
                results.put(JSONObject().put("id",saveId).put("closed",true)
                    .put("draftId",confirmed.id).put("insertedId",inserted.id).put("existingParentUnchanged",true)
                    .put("insertedExactlyOnce",true).put("parentUnpublished",true).put("wireRoundTrip",true))
                if(def.script!!.provider in setOf(TextCapabilities.PROCESS,TextCapabilities.REGEX_MATCH,TextCapabilities.REGEX_REPLACE,ScreenTimeControls.READ)) {
                    outputNameChecks(def,component,inserted.id)
                }
            }
            // Real IME insets and selection/tool teardown for every form with editable fields.
            if(stage != "confirm") for (def in definitions) for (component in listOf(false, true)) keyboardSelectionChecks(def, component)
            // Modified page exit must ask, then discard; entering a reference tool must not publish.
            val sample=definitions.single { it.script!!.provider==TextCapabilities.REGEX_MATCH }
            val before=parent!!.working.value;val modified=open(sample,false)
            ui { modified.update(modified.value.copy(node=modified.value.node!!.copy(configuration=values(TextCapabilities.REGEX_MATCH)+("text" to JsonPrimitive("changed"))))) }
            ui { activity!!.onBackPressedDispatcher.onBackPressed() };frames();clickText("继续编辑");check(!modified.closed)
            ui { activity!!.onBackPressedDispatcher.onBackPressed() };frames();clickText("放弃修改")
            check(modified.closed && parent!!.working.value==before)
            check(pressFailures.length() == 0) { "${pressFailures.length()} press assertions failed; see press-failures.json" }
            }
            File(dir,"result.json").writeText(JSONObject().put("passed",true).put("checks",results).put("stage",stage).put("completeUiSuite",stage == "full")
                .put("limitations","Stage=$stage; focused confirm/ime runs do not complete the full UI matrix. No real system effects. The motion stage covers actual native/component selected-node target/region folding and reversal only; other stages have no per-frame transition assertions. Spacing covers fully visible adjacent controls; press covers visible transparent rows; IME coverage requires a real positive bottom inset; rotation covers the retained editor session, not process-death recovery. Screenshots require review.").toString(2))
        } catch(error: Throwable) { failure=error }
        finally {
            fun cleanup(block: () -> Unit) { try { block() } catch(error: Throwable) {
                if(failure==null) failure=error else if(failure!==error) failure!!.addSuppressed(error)
            } }
            app.unregisterActivityLifecycleCallbacks(life)
            cleanup { runBlocking { edit?.let { if(!it.closed)it.discard() };parent?.discard() } }
            cleanup { ui { edit=null;activity?.finish() } }
            repo.runtime.value=previousRuntime
            cleanup { repo.deleteRules(setOf(rule.id,manual.id)) }
        }
        val error=failure
        if(error==null) {
            runner.finish(Activity.RESULT_OK,Bundle().apply { putString("stream","HUKORI_CAPABILITY_BATCH_UI passed=${results.length()} directory=$dir") })
        } else {
            File(dir,"failure.txt").writeText(error.stackTraceToString())
            File(dir,"result.json").writeText(JSONObject().put("passed",false).put("checks",results).put("stage",stage).put("completeUiSuite",false).put("failure",error.toString()).toString(2))
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply { putString("stream","HUKORI_CAPABILITY_BATCH_UI FAILED $dir\n${error.stackTraceToString()}") })
        }
    }
}
