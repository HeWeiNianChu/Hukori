package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.Choreographer
import androidx.activity.compose.setContent
import androidx.core.graphics.ColorUtils
import androidx.compose.ui.platform.ComposeView
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.foundation.background
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.sp
import com.hewei.hukori.*
import com.hewei.hukori.data.*
import com.hewei.hukori.dialog.DialogContent
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.*
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import io.github.rosemoe.sora.widget.CodeEditor
import kotlinx.serialization.json.*
import kotlinx.serialization.encodeToString
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.nav.core.*

/** Owned UI only. Screens may display system capabilities but no capability is executed. */
object UiCompletionChecks {
    private val PACKAGE = BuildConfig.APPLICATION_ID
    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @JvmStatic fun run(runner: Instrumentation, part: String = "all") {
        check(runner.targetContext.packageName == PACKAGE && PACKAGE in setOf("com.hewei.hukori.miuixperfcurrenthewei.editorcheck","com.hewei.hukori.applicationsetshewei.editorcheck","com.hewei.hukori.completion.editorcheck","com.hewei.hukori.deviceappcontrols.editorcheck","com.hewei.hukori.unification.editorcheck","com.hewei.hukori.uicorrection.editorcheck","com.hewei.hukori.disclosure.editorcheck","com.hewei.hukori.scenemotion.editorcheck","com.hewei.hukori.miuix.editorcheck","com.hewei.hukori.miuixbeta03.editorcheck","com.hewei.hukori.miuixoverhaul.editorcheck","com.hewei.hukori.miuixoverhaulhewei.editorcheck"))
        if (part == "report-storage") {
            UiCompletionReportCheck.run(runner)
            return
        }
        val requested=part.substringBefore('@').split(',').toSet()
        require("foldzero" !in requested || requested == setOf("foldzero")) { "Run foldzero separately from animated fixtures" }
        val zeroMotion = requested == setOf("foldzero")
        val variants=part.substringAfter('@',"").split(',').filter{it.isNotBlank()}.toSet()
        fun includes(vararg names:String)="all" in requested || names.any{it in requested}
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val vm = HukoriViewModel(app)
        val savedAppearance = repo.appearance.value
        val dir = File(app.getExternalFilesDir(null), "ui-completion-$part-${System.currentTimeMillis()}").apply { mkdirs() }
        // Publish the owned evidence location before any rendering/native failure.
        runner.sendStatus(0, Bundle().apply { putString("directory", dir.absolutePath) })
        val report = UiCompletionReport(dir)
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e ->
            File(dir,"uncaught.txt").writeText(e.stackTraceToString())
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "HUKORI_UI_COMPLETION uncaught dir=$dir\n") })
            Runtime.getRuntime().halt(2)
        }
        var activity: MainActivity? = null
        var lastDrawnActivity: MainActivity? = null
        var compositionDisposed: CountDownLatch? = null
        val ownedRecomposers = mutableListOf<Recomposer>()
        var render: (() -> Unit)? = null
        // The real MainActivity composes before the fixture replaces its content.
        // A separate, stable View ID keeps its SavedState registry from consuming
        // this fixture's rememberSaveable values when the Activity is recreated.
        val fixtureViewId = View.generateViewId()
        fun recordOwnedWindow(a:Activity, phase:String) {
            val flags=a.window.attributes.flags
            File(dir,"owned-windows.jsonl").appendText(JSONObject().put("phase",phase)
                .put("uptimeMillis",SystemClock.uptimeMillis()).put("activityIdentity",System.identityHashCode(a))
                .put("keepScreenOn",flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
                .put("interactive",(app.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager).isInteractive)
                .put("keyguardLocked",(app.getSystemService(android.content.Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked)
                .put("shown",a.window.decorView.isShown).put("windowFocus",a.window.decorView.hasWindowFocus())
                .put("finishing",a.isFinishing).put("destroyed",a.isDestroyed).toString()+"\n")
        }
        val life=object:android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a:Activity) { if(a is MainActivity){
                recordOwnedWindow(a,"resumed")
                if(a!==activity){activity=a;render?.invoke()}
            } }
            override fun onActivityCreated(a:Activity,b:Bundle?) { if(a is MainActivity) {
                // Recreation owns a new Window: configure every fixture Activity before resume.
                // These flags do not dismiss keyguard or change the phone's timeout/settings.
                a.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if(android.os.Build.VERSION.SDK_INT>=27) {
                    a.setShowWhenLocked(true);a.setTurnScreenOn(true)
                } else a.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
                recordOwnedWindow(a,"created")
            } }
            override fun onActivityStarted(a:Activity){};override fun onActivityPaused(a:Activity){}
            override fun onActivityStopped(a:Activity){};override fun onActivitySaveInstanceState(a:Activity,b:Bundle){};override fun onActivityDestroyed(a:Activity){}
        }
        app.registerActivityLifecycleCallbacks(life)
        var sample by mutableStateOf("")
        var content by mutableStateOf<@Composable () -> Unit>({})
        var density = 1f
        var fontScale = 1f
        var theme = "LIGHT"
        var serial = 0
        var afterDraw:(()->Unit)?=null
        var drawTick by mutableIntStateOf(0)
        // Explicit diagnostic only: keep the original sampler available for comparison.
        val directDrawProbe = "drawnodeprobe" in requested
        require(!directDrawProbe || requested == setOf("foldforms", "drawnodeprobe")) {
            "The draw-node diagnostic belongs only to the foldforms comparison"
        }
        var drawProbeNode: HukoriFrameProbeNode? = null
        fun note(text: String) = File(dir,"progress.txt").appendText("$text\n")
        fun ui(block: () -> Unit) {
            var error: Throwable? = null
            runner.runOnMainSync { try { block() } catch (e: Throwable) {
                // Retain the primary failure before propagating across threads; ART may abort while unwinding.
                runCatching { File(dir,"ui-failure.txt").appendText("$sample: ${e.javaClass.name}: ${e.message}\n") }
                error = e
            } }
            error?.let { throw it }
        }
        fun closeOwnedActivity() {
            var closing: MainActivity? = null
            var disposed: CountDownLatch? = null
            ui {
                closing=activity;disposed=compositionDisposed
                render=null;content={};closing?.finish()
            }
            check(disposed?.await(10,TimeUnit.SECONDS)!=false) { "Owned fixture composition did not dispose" }
            val closingRecomposers = ownedRecomposers.toList()
            runBlocking {
                withTimeout(5_000) { closingRecomposers.forEach { it.join() } }
            }
            ownedRecomposers.removeAll(closingRecomposers.toSet())
            ui { if(activity===closing) {activity=null;lastDrawnActivity=null;compositionDisposed=null} }
        }
        data class Located(val root: View, val node: SemanticsNode)
        fun isPlaced(node:SemanticsNode):Boolean =
            generateSequence(node.layoutInfo) { it.parentInfo }.all { it.isAttached && it.isPlaced }
        fun nodes(includeUnplaced:Boolean=false, mergingEnabled:Boolean=false): List<Located> {
            // Some settled-state assertions run on the instrumentation thread.
            // Enumerating windows also updates their owned keep-screen-on flag,
            // so obtain the semantics snapshot on the View's main thread.
            if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
                var snapshot = emptyList<Located>()
                ui { snapshot = nodes(includeUnplaced, mergingEnabled) }
                return snapshot
            }
            fun owner(v: View): SemanticsOwner? {
                if (v.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView")
                    return v.javaClass.getMethod("getSemanticsOwner").invoke(v) as SemanticsOwner
                if(v is android.view.ViewGroup) repeat(v.childCount) { owner(v.getChildAt(it))?.let { return it } }
                return null
            }
            val roots = if(android.os.Build.VERSION.SDK_INT >= 29) android.view.inspector.WindowInspector.getGlobalWindowViews() else listOf(activity!!.window.decorView)
            return roots.filter { it.isShown }.flatMap { root ->
                // Modal windows have their own screen-on ownership. Keep only these
                // isolated fixture windows awake; disposal releases the request.
                root.keepScreenOn = true
                owner(root)?.getAllSemanticsNodes(mergingEnabled=mergingEnabled).orEmpty()
                .filter { n -> generateSequence(n.parent) { it.parent }.none { it.config.isClearingSemantics } }
                .filter { n -> includeUnplaced || isPlaced(n) }
                .map { Located(root,it) } }
        }
        // Compose may reconstruct the semantics paragraph at the parent width even
        // when the actual text box is smaller. Use its measured box and resolved font.
        fun measuredTextLayout(raw: TextLayoutResult) = TextLayoutResult(raw.layoutInput,
            androidx.compose.ui.text.MultiParagraph(raw.multiParagraph.intrinsics,
                androidx.compose.ui.unit.Constraints(maxWidth = raw.size.width),
                maxLines = raw.layoutInput.maxLines, overflow = raw.layoutInput.overflow), raw.size)
        fun fullyDrawnText(node: SemanticsNode, raw: TextLayoutResult, singleLine: Boolean): Boolean {
            val measured = measuredTextLayout(raw)
            val full = node.layoutInfo.coordinates.boundsInWindow(clipBounds = false)
            val visible = node.boundsInWindow
            return (!singleLine || measured.lineCount == 1) && !measured.hasVisualOverflow &&
                visible.width >= full.width - 1f && visible.height >= full.height - 1f &&
                (0 until measured.lineCount).none(measured::isLineEllipsized) &&
                measured.layoutInput.text.indices.all { offset ->
                    val glyph = measured.getBoundingBox(offset)
                    glyph.left >= -1f && glyph.right <= measured.size.width + 1f &&
                        glyph.top >= -1f && glyph.bottom <= measured.size.height + 1f
                }
        }
        fun find(tag: String) = nodes().lastOrNull { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == tag }?.node
        fun await(message: String, predicate: () -> Boolean) {
            val end = SystemClock.uptimeMillis()+(if(message.startsWith("Owned page"))600000 else if(message=="Long import missing")60000 else 15000)
            while(true) {
                var ok=false; ui { ok=predicate() }; if(ok)return
                if (SystemClock.uptimeMillis()>=end) {
                    // Preserve the failed gate before unwinding a large fixture on ART.
                    File(dir,"await-failure.txt").writeText("$sample: $message\n")
                    ui {activity?.let {recordOwnedWindow(it,"await-failed:$sample")}}
                    error(message)
                }
                SystemClock.sleep(40)
            }
        }
        fun texts() = nodes().flatMap { it.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.map { s -> s.text } }
        fun clickableLabel(label:String):Located = nodes().asReversed().firstNotNullOf { located ->
            if(located.node.config.getOrElse(SemanticsProperties.Text){emptyList()}.none{it.text==label}) null
            else generateSequence(located.node){it.parent}.firstOrNull{it.config.contains(SemanticsActions.OnClick)}?.let{Located(located.root,it)}
        }
        // Native OnClick reads CompositionLocals for click sound before the app
        // callback. Like a semantics owner, dispatch only while the original node
        // is attached. Same-frame cancellation still exercises the app guard.
        fun retainedClick(node: SemanticsNode): () -> Boolean {
            val action = requireNotNull(node.config[SemanticsActions.OnClick].action)
            val coordinates = node.layoutInfo.coordinates
            return {
                val attached = coordinates.isAttached
                report.put(JSONObject().put("id", "retained-click-dispatch").put("sample", sample)
                    .put("theme", theme).put("fontScale", fontScale).put("node", node.id)
                    .put("dispatch", if (attached) "attached-action" else "detached-node-unavailable"))
                if (attached) action() else false
            }
        }
        // Capture the app handler supplied to a native Miuix Button. Compose's
        // semantics wrapper resolves its modifier node's *current* onClick after
        // recomposition, so retaining that wrapper cannot test an old presentation.
        // The public layout inspector exposes the supplied lambda without invoking
        // detached framework nodes or adding hooks to production components.
        @Suppress("UNCHECKED_CAST")
        fun retainedButtonClick(node: SemanticsNode): () -> Boolean {
            val handlers = node.layoutInfo.getModifierInfo().mapNotNull { info ->
                val inspector = info.modifier as? androidx.compose.ui.platform.InspectableValue
                if (inspector?.nameFallback != "clickable") null
                else inspector.inspectableElements.firstOrNull { it.name == "onClick" }?.value as? (() -> Unit)
            }
            check(handlers.size == 1) { "Expected one native button handler for node ${node.id}, got ${handlers.size}" }
            val handler = handlers.single()
            return {
                report.put(JSONObject().put("id", "retained-native-button-handler").put("sample", sample)
                    .put("theme", theme).put("fontScale", fontScale).put("node", node.id))
                handler()
                true
            }
        }
        fun fieldLabel(label:String):SemanticsNode = nodes().asReversed().firstNotNullOf { located ->
            if(located.node.config.getOrElse(SemanticsProperties.Text){emptyList()}.none{it.text==label}) null
            else generateSequence(located.node){it.parent}.firstOrNull{it.config.getOrElse(FormGeometryKey){""}=="field"}
        }
        fun measuredGap(id:String,first:()->SemanticsNode,last:()->SemanticsNode,expected:Float) {
            // Endpoint checks follow the spring's final pixels. Intermediate
            // frames are asserted separately in the transitions fixture.
            SystemClock.sleep(600)
            ui {
                val a=first().boundsInWindow;val b=last().boundsInWindow
                val gap=(b.top-a.bottom)/density
                check(abs(gap-expected)<.6f){"$id: expected $expected dp, actual $gap dp ($a -> $b)"}
                report.put(JSONObject().put("id",id).put("theme",theme).put("fontScale",fontScale)
                    .put("expectedGapDp",expected).put("gapDp",gap).put("status","actual control boundaries passed"))
            }
        }
        fun click(tag: String) {
            // Lazy pages compose the add/organize row only once it enters their viewport.
            var found=false
            repeat(35) {
                ui { found=find(tag)!=null }
                if(!found) { ui { nodes().map{it.node}.firstOrNull{it.config.contains(SemanticsActions.ScrollBy)}?.config?.get(SemanticsActions.ScrollBy)?.action?.invoke(0f,500f) };SystemClock.sleep(80) }
            }
            fun target():SemanticsNode? {
                fun descendants(n:SemanticsNode):List<SemanticsNode> = listOf(n)+n.children.flatMap(::descendants)
                val root=find(tag) ?: return null
                return descendants(root).firstOrNull {it.config.contains(SemanticsActions.OnClick)}
                    ?: generateSequence(root.parent){it.parent}.firstOrNull {it.config.contains(SemanticsActions.OnClick)}
            }
            await("Missing $tag") { target()!=null }
            ui { check(target()!!.config[SemanticsActions.OnClick].action?.invoke()==true) };SystemClock.sleep(350)
        }
        fun longClick(tag:String) {
            // A lazy grid can expose precomposed/offscreen semantics. The popup needs
            // the actual visible tile bounds as its anchor, just like a real long press.
            var visible=false
            repeat(80) {
                if(!visible) {
                    ui {
                        val item=find(tag)
                        visible=item!=null && item.boundsInWindow.width>0 && item.boundsInWindow.height>=item.size.height-1 && item.boundsInWindow.height>20*density
                        if(!visible)nodes().map{it.node}.firstOrNull{it.config.contains(SemanticsActions.ScrollBy)}?.config?.get(SemanticsActions.ScrollBy)?.action?.invoke(0f,350f)
                    }
                    SystemClock.sleep(150)
                }
            }
            check(visible) {"Long-press tile not visible $tag"}
            fun target():SemanticsNode? {
                fun descend(n:SemanticsNode):List<SemanticsNode> = listOf(n)+n.children.flatMap(::descend)
                val row=find(tag) ?: return null
                return descend(row).firstOrNull {it.config.contains(SemanticsActions.OnLongClick)}
                    ?: generateSequence(row.parent){it.parent}.firstOrNull {it.config.contains(SemanticsActions.OnLongClick)}
            }
            await("Missing long press $tag") {target()!=null}
            ui {check(target()!!.config[SemanticsActions.OnLongClick].action?.invoke()==true)};SystemClock.sleep(350)
        }
        fun clickText(text: String, role: Role? = null) {
            var target: SemanticsNode?=null
            await("Missing action $text") { target=nodes().asReversed().asSequence().map { it.node }
                .filter { n -> n.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text==text } }
                .mapNotNull { n -> generateSequence(n) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) } }
                .firstOrNull { role == null || it.config.contains(SemanticsProperties.Role) && it.config[SemanticsProperties.Role] == role }; target!=null }
            ui { check(target!!.config[SemanticsActions.OnClick].action?.invoke()==true) };SystemClock.sleep(400)
        }
        fun editText(label: String, value: String) {
            var target: SemanticsNode?=null
            await("Missing input $label") {
                val labelNode=nodes().map { it.node }.lastOrNull { n -> n.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any{it.text==label} }
                fun descendants(n:SemanticsNode):List<SemanticsNode> = listOf(n)+n.children.flatMap(::descendants)
                target=labelNode?.let { generateSequence(it){it.parent}.mapNotNull { parent->descendants(parent).firstOrNull { n->n.config.contains(SemanticsActions.SetText) } }.firstOrNull() }
                target!=null
            }
            ui { check(target!!.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(value))==true) };SystemClock.sleep(250)
        }
        fun clickDescription(value:String, firstVisible:Boolean=false) {
            var target:SemanticsNode?=null
            await("Missing description $value") {
                val matches=nodes().map{it.node}.filter {it.config.getOrElse(SemanticsProperties.ContentDescription){emptyList()}.contains(value)}
                target=if(firstVisible)matches.firstOrNull {it.boundsInRoot.width>0 && it.boundsInRoot.height>0}else matches.lastOrNull()
                target!=null
            }
            ui { check(generateSequence(target!!){it.parent}.first{it.config.contains(SemanticsActions.OnClick)}.config[SemanticsActions.OnClick].action?.invoke()==true) };SystemClock.sleep(350)
        }
        fun top() {
            // A newly inserted row may still own a bring-into-view animation. Settle it first,
            // then prove the scroll offset is at the beginning before claiming full-page coverage.
            SystemClock.sleep(500)
            repeat(5) {
                ui { nodes().map { it.node }.filter { it.config.contains(SemanticsActions.ScrollBy) && it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
                    .forEach { it.config[SemanticsActions.ScrollBy].action?.invoke(0f,-1000000f) } }
                SystemClock.sleep(300)
                var atStart=false
                ui {atStart=nodes().map{it.node}.filter{it.config.contains(SemanticsProperties.VerticalScrollAxisRange)}
                    .all{it.config[SemanticsProperties.VerticalScrollAxisRange].value()<.5f}}
                if(atStart)return
            }
            error("Could not restore beginning of $sample")
        }
        var captureFailureCleanup: (() -> Unit)? = null
        var ownedFixtureEvidence: () -> JSONObject = { JSONObject() }
        fun failCapture(label: String, reason: String): Nothing {
            // A dead UiAutomation connection is a terminal fixture failure. Persist it
            // before leaving this frame: exception unwinding in the large fixture has
            // itself aborted ART on the test phone. Never retry or fabricate an image.
            val failure=JSONObject().put("label",label).put("sample",sample)
                .put("theme",theme).put("fontScale",fontScale).put("reason",reason)
                .put("injected",requested==setOf("capture-failure"))
            File(dir,"capture-failure.json").writeText(failure.toString(2))
            File(dir,"failure.txt").appendText("Screenshot collection failed: $reason\n")
            fun persist() = report.writeResult(JSONObject()
                .put("complete",false).put("cleanupCompleted",false)
                .put("captureFailure",failure).put("fixture",ownedFixtureEvidence()))
            persist()
            // Finish only owned drafts/activity; scenario completion remains false.
            runCatching { captureFailureCleanup?.invoke() }.onFailure {
                File(dir,"capture-cleanup-failure.txt").writeText(it.stackTraceToString())
            }
            persist()
            // Android 13 finish() disconnects UiAutomation and may itself throw
            // when its Binder is already dead. The local receipt is authoritative.
            try {
                runner.finish(Activity.RESULT_CANCELED,Bundle().apply {
                    putString("stream","HUKORI_UI_COMPLETION FAIL screenshot collection dir=$dir\n")
                })
            } catch(error:Throwable) {
                File(dir,"capture-finish-failure.txt").writeText(error.stackTraceToString())
            } finally { Runtime.getRuntime().halt(2) }
            throw AssertionError("Owned test process halt returned")
        }
        fun capture(label: String): String {
            if(label!="failure") await("Owned page covered during capture: $sample") { find("sample_$sample")!=null }
            val name="${serial++}-${label.replace(Regex("[^a-zA-Z0-9._-]"),"_")}-$theme-${fontScale}.png"
            val bitmap=if(requested==setOf("capture-failure")) null else runner.uiAutomation.takeScreenshot()
            if(bitmap==null) failCapture(label,"UiAutomation.takeScreenshot returned null; connection/capture unavailable")
            val written=try {
                File(dir,name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
            } finally { bitmap.recycle() }
            if(!written) failCapture(label,"Bitmap PNG encoding returned false")
            return name
        }
        fun present(id: String, body: @Composable () -> Unit) {
            ui {
                val host=checkNotNull(activity)
                recordOwnedWindow(host,"present:$id")
                check(host.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0) {
                    "Owned recreated Activity lost KEEP_SCREEN_ON: $id"
                }
                sample=id;content=body
            }
            await("Wrong screen $id") { find("sample_$id")!=null }
            SystemClock.sleep(250)
        }
        // Sample after Compose measure/placement/draw, instead of assuming
        // that a 16ms sleep corresponds to a rendered frame. The callback is bounded
        // and belongs only to this isolated activity.
        fun drawFrames(id:String, mutate:()->Unit, probe:()->JSONObject,
            atFrame:(Int)->Unit = {}, count:Int = 42):List<JSONObject> {
            val samples=mutableListOf<JSONObject>()
            val done=CountDownLatch(1)
            var failure:Throwable?=null
            var time=0L
            var sampled=-1L
            var callbackCount=0
            var windowDrawCount=0
            val windowDrawObserver = android.view.ViewTreeObserver.OnDrawListener { windowDrawCount++ }
            lateinit var frame:Choreographer.FrameCallback
            lateinit var frameHost:MainActivity
            lateinit var view:View
            lateinit var windowObserver: android.view.ViewTreeObserver
            ui {
                frameHost=checkNotNull(activity)
                view=frameHost.window.decorView
                windowObserver = view.viewTreeObserver
                samples+=probe().put("frameTimeNanos",0L)
                frame=Choreographer.FrameCallback { next ->
                    try {
                        callbackCount++;time=next;atFrame(samples.size)
                        if (directDrawProbe) {
                            checkNotNull(drawProbeNode) { "Draw probe detached during $id" }.invalidateDraw()
                        } else {
                            drawTick++
                        }
                        view.invalidate()
                    }
                    catch(e:Throwable){failure=e;done.countDown()}
                    if(done.count>0)Choreographer.getInstance().postFrameCallback(frame)
                }
                afterDraw={
                    if(time!=sampled && time!=0L && done.count>0) {
                        sampled=time
                        try { samples+=probe().put("frameTimeNanos",time)
                            .put("observedAtNanos",System.nanoTime()).put("windowDrawCount",windowDrawCount) }
                        catch(e:Throwable){failure=e;done.countDown()}
                        // Count alone shortens coverage on high-refresh displays. Include
                        // the complete section settle and disposal after the visible fold.
                        if(failure==null) {
                            val elapsed=time-samples[1].getLong("frameTimeNanos")
                            if(samples.size>=count && elapsed>=900_000_000L)done.countDown()
                        }
                    }
                }
            }
            try {
                ui {
                    windowObserver.addOnDrawListener(windowDrawObserver)
                    Choreographer.getInstance().postFrameCallback(frame)
                    mutate()
                }
                check(done.await(15,TimeUnit.SECONDS)){"No draw frames for $id"}
            }
            catch(error:Throwable) { if(failure==null)failure=error else failure!!.addSuppressed(error) }
            finally {ui{
                Choreographer.getInstance().removeFrameCallback(frame)
                if (windowObserver.isAlive) windowObserver.removeOnDrawListener(windowDrawObserver)
                afterDraw=null
            }}
            val owner=JSONObject()
            ui {
                owner.put("activityIdentity",System.identityHashCode(frameHost))
                    .put("currentActivityIdentity",activity?.let(System::identityHashCode))
                    .put("lastDrawnActivityIdentity",lastDrawnActivity?.let(System::identityHashCode))
                    .put("callbackCount",callbackCount).put("windowDrawCount",windowDrawCount).put("sampleCount",samples.size)
                    .put("attached",view.isAttachedToWindow).put("shown",view.isShown)
                    .put("windowFocus",view.hasWindowFocus()).put("finishing",frameHost.isFinishing)
                    .put("destroyed",frameHost.isDestroyed)
                if(failure!=null)recordOwnedWindow(frameHost,"draw-failed:$id")
            }
            report.put(JSONObject().put("id",id).put("theme",theme).put("fontScale",fontScale).put("frameOwner",owner)
                .put("sampling",if(directDrawProbe)
                    "Choreographer timestamp / explicit DrawModifierNode invalidation / after child drawing; View OnDraw is count-only"
                    else "Choreographer timestamp / Compose root drawWithContent after child measure, placement and drawing")
                .put("frames",JSONArray(samples)).put("status",if(failure==null)"draw frames captured; assertions follow" else "failed"))
            report.writeResult()
            failure?.let {throw it}
            return samples
        }
        // Resolve only the exact fields on this process's own ViewRoot. AOSP 11
        // can replace LayoutParams and clear APPEARANCE_CONTROLLED; window kind
        // and a zero getter therefore do not identify the active appearance source.
        data class WindowBarAccess(val getRoot:java.lang.reflect.Method,val attributes:java.lang.reflect.Field,
            val privateFlags:java.lang.reflect.Field,val controlled:Int?,val subtree:java.lang.reflect.Field,
            val appearanceMask:java.lang.reflect.Method?)
        val windowBarAccess by lazy {
            val rootClass=Class.forName("android.view.ViewRootImpl",false,View::class.java.classLoader)
            val paramsClass=android.view.WindowManager.LayoutParams::class.java
            val getRoot=org.lsposed.hiddenapibypass.HiddenApiBypass.getDeclaredMethod(View::class.java,"getViewRootImpl")
                .apply { isAccessible=true }
            val attributes=org.lsposed.hiddenapibypass.HiddenApiBypass.getInstanceFields(rootClass)
                .single { it.name=="mWindowAttributes" && it.type==paramsClass }.apply { isAccessible=true }
            val privateFlags=org.lsposed.hiddenapibypass.HiddenApiBypass.getInstanceFields(paramsClass)
                .single { it.name=="privateFlags" && it.type==Int::class.javaPrimitiveType }.apply { isAccessible=true }
            val controlled=org.lsposed.hiddenapibypass.HiddenApiBypass.getStaticFields(paramsClass)
                .singleOrNull { it.name=="PRIVATE_FLAG_APPEARANCE_CONTROLLED" && it.type==Int::class.javaPrimitiveType }
                ?.apply { isAccessible=true }?.getInt(null)
            check(controlled == null || controlled != 0 && Integer.bitCount(controlled) == 1)
            // Newer InsetsController combines explicitly requested and resource
            // appearance itself. Its mask accessor identifies that contract; a
            // missing legacy flag alone is not proof that the getter is effective.
            val appearanceMask = if (controlled == null) {
                val controller = Class.forName("android.view.InsetsController", false, View::class.java.classLoader)
                org.lsposed.hiddenapibypass.HiddenApiBypass.getDeclaredMethod(controller, "getAppearanceControlled")
                    .apply { check(returnType == Int::class.javaPrimitiveType); isAccessible = true }
            } else null
            val subtree=org.lsposed.hiddenapibypass.HiddenApiBypass.getInstanceFields(paramsClass)
                .single { it.name=="subtreeSystemUiVisibility" && it.type==Int::class.javaPrimitiveType }.apply { isAccessible=true }
            WindowBarAccess(getRoot,attributes,privateFlags,controlled,subtree,appearanceMask)
        }
        fun windowBarEvidence(id: String, minWindows: Int = 1): JSONArray {
            val rows=JSONArray()
            ui {
                val roots=nodes().map { it.root }.distinct()
                check(roots.size>=minWindows) { "$id: expected $minWindows owned windows, got ${roots.size}" }
                val light=theme in setOf("LIGHT","MONET_LIGHT")
                roots.forEachIndexed { index,root ->
                    var params=root.layoutParams as android.view.WindowManager.LayoutParams
                    @Suppress("DEPRECATION") var legacy=root.systemUiVisibility
                    var appearance:Int?=null
                    var controlFlags:Int?=null
                    var controlled=false
                    var appearanceMask:Int?=null
                    var resourceAppearance=false
                    if(android.os.Build.VERSION.SDK_INT>=30) {
                        val access=windowBarAccess
                        val viewRoot=requireNotNull(access.getRoot.invoke(root)) { "$id: owned root detached" }
                        params=access.attributes.get(viewRoot) as android.view.WindowManager.LayoutParams
                        controlFlags=access.privateFlags.getInt(params)
                        val controller=requireNotNull(root.windowInsetsController)
                        val legacyFlag=access.controlled
                        if (legacyFlag != null) controlled=controlFlags and legacyFlag!=0
                        else {
                            appearanceMask=requireNotNull(access.appearanceMask).invoke(controller) as Int
                            controlled=appearanceMask!=0
                            resourceAppearance=true
                        }
                        // Use the actual ViewRoot attributes, as AOSP's compatibility
                        // calculation does, rather than just the DecorView flags.
                        @Suppress("DEPRECATION")
                        val visibility=params.systemUiVisibility or access.subtree.getInt(params)
                        legacy=visibility
                        appearance=requireNotNull(root.windowInsetsController).systemBarsAppearance
                    }
                    @Suppress("DEPRECATION")
                    val status=if(resourceAppearance || controlled) requireNotNull(appearance) and android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS!=0
                        else legacy and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR!=0
                    @Suppress("DEPRECATION")
                    val navigation=if(resourceAppearance || controlled) requireNotNull(appearance) and android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS!=0
                        else legacy and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR!=0
                    // AOSP11 DisplayPolicy defers attached, non-dimming panels to
                    // the parent. Compose selection handles are non-focusable
                    // TYPE_APPLICATION_SUB_PANEL windows with an actual parent token.
                    // Keep their raw source bits; never paint them to satisfy this test.
                    val attachedPanel=params.type==android.view.WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL &&
                        params.flags and android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE!=0 &&
                        params.flags and (android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND or
                            android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)==0
                    val parents=if(attachedPanel)roots.withIndex().filter { (_,candidate) ->
                        candidate!==root && params.token!=null && candidate.windowToken==params.token
                    } else emptyList()
                    rows.put(JSONObject().put("activity",root===activity!!.window.decorView)
                        .put("windowIndex",index).put("windowType",params.type).put("windowFlags",params.flags)
                        .put("rootClass",root.javaClass.name).put("windowFocused",root.hasWindowFocus())
                        .put("controlsAppBars",!attachedPanel)
                        .put("parentWindowIndex",parents.singleOrNull()?.index?:JSONObject.NULL)
                        .put("parentTokenMatches",parents.size==1)
                        .put("barControlScope","owned app window requests; external IME/compositor not inferred")
                        .put("lightStatus",status).put("lightNavigation",navigation).put("expectedLight",light)
                        .put("appearanceSource",if(resourceAppearance) "platform-request-and-resource" else if(controlled) "platform-explicit" else "theme-flags")
                        .put("appearanceControlMask",appearanceMask?:JSONObject.NULL)
                        .put("requestedAppearance",appearance?:JSONObject.NULL).put("legacyVisibility",legacy)
                        .put("viewRootPrivateFlags",controlFlags?:JSONObject.NULL).put("appearanceControlled",controlled))
                }
                // Retain all owned windows even when the first one fails.
                File(dir,"window-bars-last.json").writeText(rows.toString(2))
                check((0 until rows.length()).all { i ->
                    val row=rows.getJSONObject(i)
                    val owner=if(row.getBoolean("controlsAppBars"))row else {
                        check(row.getBoolean("parentTokenMatches") && !row.getBoolean("windowFocused")) {
                            "$id: attached panel lacks one unfocused, token-bound parent: $rows"
                        }
                        val parent=rows.getJSONObject(row.getInt("parentWindowIndex"))
                        check(parent.getBoolean("controlsAppBars") && parent.getBoolean("windowFocused")) {
                            "$id: attached panel parent is not the active independent app window: $rows"
                        }
                        parent
                    }
                    owner.getBoolean("lightStatus")==light && owner.getBoolean("lightNavigation")==light
                }) { "$id: system bars mismatch $theme: $rows" }
            }
            return rows
        }
        fun record(id: String, scroll: Boolean = true) {
            if(scroll) top()
            if (id.endsWith("builtin.system.wallpaper.set")) ui {
                val label = nodes().single { located ->
                    located.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }
                        .any { it.text == "选择本地图片" }
                }.node
                val layouts = mutableListOf<TextLayoutResult>()
                check(label.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
                check(layouts.size == 1 && fullyDrawnText(label, layouts.single(), singleLine = false)) {
                    "Wallpaper image picker label is cropped at $theme / $fontScale"
                }
            }
            val screenshots=JSONArray()
            val systemBars=JSONArray()
            val geometry=JSONArray()
            val seen=linkedSetOf<String>()
            var count=0
            do {
                await("Owned page covered: $sample") { find("sample_$sample")!=null }
                ui {
                    check(find("sample_$sample")!=null) { "Owned page became covered: $sample" }
                    seen+=texts()
                    // Inspect actual row/field/surface bounds across wrapper boundaries.
                    // Transparent containers never substitute for their clickable rows.
                    for((_,located) in nodes().groupBy{it.root}) {
                        fun kind(n:SemanticsNode):String? = when {
                            n.config.getOrElse(PreferenceContourKey){""}=="row" -> "row"
                            n.config.getOrElse(PreferenceContourKey){""}=="surface" -> "surface"
                            n.config.getOrElse(FormGeometryKey){""}=="field" || n.config.getOrElse(FormContentKindKey){""}=="FIELD" -> "field"
                            n.config.getOrElse(DescriptionBlock){false} -> "section"
                            else -> null
                        }
                        val controls=located.map{it.node}.filter{n->kind(n)!=null && n.boundsInWindow.width>0 && n.boundsInWindow.height>=n.size.height-1f && n.boundsInWindow.height>0}
                            .filter{n->generateSequence(n.parent){it.parent}.none{kind(it) in setOf("surface","row")}}
                        // Miuix 0.9.4 BasicCard exposes IsTraversalGroup on its
                        // painted surface. Preserve that boundary for inset row
                        // clicks in log/collection cards, including cards with no
                        // intervening text or action bar. Plain wrappers add none.
                        fun section(n:SemanticsNode)=generateSequence(n.parent){it.parent}.firstOrNull {
                            it.config.getOrElse(FormContentKindKey){""}=="SECTION" ||
                                it.config.getOrElse(SemanticsProperties.IsTraversalGroup){false}
                        }?.id
                        for(a in controls) {
                            val box=a.boundsInWindow
                            val b=controls.filter{n->n!=a && n.boundsInWindow.top>=box.bottom-1f && abs(n.boundsInWindow.left-box.left)<2*density && abs(n.boundsInWindow.right-box.right)<2*density}.minByOrNull{it.boundsInWindow.top} ?: continue
                            if(section(a)!=section(b))continue
                            // SectionTitle owns its padding, so its semantic box can
                            // exactly touch both neighbouring rows. Require a rendered
                            // section label; an empty wrapper still cannot split a run.
                            val sectionLabel = located.firstOrNull { (_, node) ->
                                val bounds = node.boundsInWindow
                                node.config.getOrElse(FormContentKindKey) { "" } == "SECTION" &&
                                    node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text.isNotBlank() } &&
                                    bounds.height > 0 && bounds.right > box.left && bounds.left < box.right &&
                                    bounds.top >= box.bottom - 1 && bounds.bottom <= b.boundsInWindow.top + 1
                            }
                            if (sectionLabel != null) {
                                geometry.put(JSONObject().put("kind", "section-boundary")
                                    .put("label", sectionLabel.node.config[SemanticsProperties.Text].joinToString { it.text })
                                    .put("bounds", sectionLabel.node.boundsInWindow.toString()))
                                continue
                            }
                            // Titles, help and independent action bars interrupt a run.
                            // Inset title clicks in separate collection cards have an
                            // icon toolbar between them; they are not adjacent options.
                            if(located.any { (_,n)->
                                val r=n.boundsInWindow
                                (n.config.contains(SemanticsProperties.Text) || n.config.contains(SemanticsActions.OnClick)) &&
                                    r.height>0 && r.right>box.left && r.left<box.right &&
                                    r.top>=box.bottom+1 && r.bottom<=b.boundsInWindow.top-1
                            })continue
                            val gap=(b.boundsInWindow.top-box.bottom)/density
                            if(kind(a)=="row" && kind(b)=="row")check(abs(gap)<.6f){"Separated transparent options in $id: $gap dp, ${a.config} -> ${b.config}"}
                            else check(gap>=5.5f){"Missing field/section gap in $id: $gap dp, ${a.config} -> ${b.config}"}
                            geometry.put(JSONObject().put("from",kind(a)).put("to",kind(b)).put("gapDp",gap))
                        }
                    }
                    // Transparent stacks must touch, and every clickable row
                    // must still have its own contour. A semantic group alone is insufficient.
                    for(located in nodes().filter{it.node.config.getOrElse(PreferenceContourKey){""}=="transparent"}) {
                        fun descend(n:SemanticsNode):List<SemanticsNode> = n.children.flatMap{listOf(it)+descend(it)}
                        descend(located.node).filter{it.config.contains(SemanticsActions.OnClick)}.forEach { row ->
                            check(generateSequence(row){it.parent}.takeWhile{it!=located.node}.any {
                                it.config.getOrElse(PreferenceContourKey){""} in setOf("row","surface")
                            }) { "Transparent preference has square click feedback in $id: ${row.config}" }
                        }
                    }
                    check(texts().none { it == "展开" || it == "收起" || it == "收藏" })
                    val layouts=nodes().mapNotNull { located ->
                        val n=located.node
                        if(!n.config.contains(SemanticsActions.GetTextLayoutResult)) null else {
                            val results=mutableListOf<TextLayoutResult>()
                            n.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
                            results.firstOrNull()
                        }
                    }
                    if(id in setOf("action-picker","condition-picker")) {
                        layouts.filter { it.layoutInput.text.text=="JavaScript" }.forEach {
                            check(it.lineCount==1) { "Short capability label wrapped: ${it.layoutInput.constraints}" }
                        }
                    }
                    if("-invalid-" in id) {
                        val errors=texts().filter {it.endsWith("：正则表达式无效")}
                        check(errors.size<=1) { "Field error repeated under unrelated fields: $errors" }
                    }
                    check(layouts.isNotEmpty()) { "No text for $id" }
                    check(layouts.all { abs(it.layoutInput.density.fontScale-fontScale)<.01f }) { "Font scale not applied to $id" }
                }
                if(includes("application-sets","window-bars")) {
                    try { systemBars.put(windowBarEvidence(id)) }
                    catch(error:Throwable) { runCatching {capture("$id-window-bars-failure")};throw error }
                }
                screenshots.put(capture(id+"-$count"))
                var moved=false
                var sampleEnd=false
                if(scroll) ui {
                    val candidates=nodes().map { it.node }
                    val hasPopup=candidates.any { it.config.getOrElse(FormDialogContent){false} }
                    val scroller=candidates.firstOrNull { n ->
                        (!hasPopup || generateSequence(n){it.parent}.any {it.config.getOrElse(FormDialogContent){false}}) &&
                        n.config.contains(SemanticsActions.ScrollBy) && n.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                            n.config[SemanticsProperties.VerticalScrollAxisRange].value()<n.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
                    }
                    if(id in setOf("icon-picker","component-icon","application-picker") && scroller!=null) {
                        // Lazy-grid scroll semantics expose an estimated range, not item count.
                        // Sample the start, next viewport and end without inventing an index.
                        moved=when(count) {
                            0 -> scroller.config[SemanticsActions.ScrollBy].action?.invoke(0f,scroller.boundsInRoot.height*.7f)==true
                            1 -> { sampleEnd=true; true }
                            else -> false
                        }
                    } else moved=scroller?.config?.get(SemanticsActions.ScrollBy)?.action?.invoke(0f,(scroller.boundsInRoot.height*.65f).coerceAtLeast(1f))==true
                }
                if(sampleEnd) {
                    var end=false
                    repeat(800) {
                        if(!end) {
                            ui {
                                val scroller=nodes().map{it.node}.firstOrNull{it.config.contains(SemanticsActions.ScrollBy) && it.config.contains(SemanticsProperties.VerticalScrollAxisRange)}
                                val range=scroller?.config?.get(SemanticsProperties.VerticalScrollAxisRange)
                                end=range==null || range.value()>=range.maxValue()
                                if(!end)check(scroller!!.config[SemanticsActions.ScrollBy].action?.invoke(0f,scroller.boundsInRoot.height*.85f)==true)
                            }
                            if(!end)SystemClock.sleep(100)
                        }
                    }
                    check(end){"Catalog never reached its end: $id"}
                }
                if(moved)SystemClock.sleep(if(id in setOf("icon-picker","component-icon","application-picker")) 900 else 200)
                count++
                check(count<400) { "Unbounded scroll for $id" }
            } while(moved)
            report.put(JSONObject().put("id",id).put("theme",theme).put("fontScale",fontScale)
                .put("coverage",if(id in setOf("icon-picker","component-icon","application-picker"))"repeated catalog cells: start/next viewport/end" else "contiguous top-to-bottom").put("geometry",geometry).put("systemBars",systemBars).put("screenshots",screenshots).put("visibleText",JSONArray(seen.toList())).put("status","rendered; measured font/geometry; manual visual review pending"))
            report.writeResult();note("recorded $id $theme $fontScale pages=$count")
        }
        fun expandSections() {
            top()
            repeat(180) {
                var tag:String?=null;var moved=false
                ui {
                    tag=nodes().map{it.node}.firstOrNull{n->n.config.getOrElse(SemanticsProperties.TestTag){""}.startsWith("form_section_") && n.config.getOrElse(SemanticsProperties.StateDescription){""}=="已折叠" && n.boundsInWindow.height>0f}?.config?.get(SemanticsProperties.TestTag)
                    if(tag==null) {
                        val scroller=nodes().map{it.node}.firstOrNull{it.config.contains(SemanticsActions.ScrollBy) && it.config.contains(SemanticsProperties.VerticalScrollAxisRange) && it.config[SemanticsProperties.VerticalScrollAxisRange].value()<it.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()}
                        moved=scroller?.config?.get(SemanticsActions.ScrollBy)?.action?.invoke(0f,scroller.boundsInRoot.height*.6f)==true
                    }
                }
                if(tag!=null)click(tag!!) else if(!moved)return else SystemClock.sleep(180)
            }
            error("Could not expand all sections in $sample")
        }
        val ruleId="ui-completion-${UUID.randomUUID()}"
        val base=RuleDefinition(id=ruleId,name="界面核查",hook=null,automatic=true,enabled=false,actions=emptyList())
        var current: NodeEditSession?=null
        var completionFailure: Throwable?=null
        var cleanupCompleted=true
        var activeApplicationSetManager: String?=null
        var directoryFixture: ApplicationDirectoryFixture?=null
        var ruleIdentityChecked=false
        var ruleSaveAttempted=false
        var ruleSaved=false
        var ruleDeleteAttempted=false
        var ruleDeleteReturned=false
        var ruleAbsentAfterCleanup: Boolean?=null
        ownedFixtureEvidence = {
            JSONObject().put("ruleId",ruleId).put("packageName",app.packageName)
                .put("parts",JSONArray(requested.sorted())).put("variants",JSONArray(variants.sorted()))
                .put("identityCheckedAbsent",ruleIdentityChecked).put("saveAttempted",ruleSaveAttempted)
                .put("saved",ruleSaved).put("deleteAttempted",ruleDeleteAttempted)
                .put("deleteReturned",ruleDeleteReturned)
                .put("absentAfterCleanup",ruleAbsentAfterCleanup ?: JSONObject.NULL)
        }
        fun persistOwnedFixture() {
            File(dir,"owned-fixture.json").writeText(ownedFixtureEvidence().toString(2))
        }
        fun cleanupOwnedFixture() {
            fun cleanup(block:()->Unit) {runCatching(block).onFailure {error->
                cleanupCompleted=false
                if(completionFailure==null)completionFailure=error else completionFailure!!.addSuppressed(error)
            }}
            cleanup {current?.let {runBlocking {it.discard()}};current=null}
            cleanup {activeApplicationSetManager?.let {runBlocking {repo.discardApplicationSetManagementDraft(it)}}}
            cleanup {repo.edits.find(ruleId)?.let {runBlocking {it.discard()}}}
            cleanup {closeOwnedActivity()}
            cleanup {directoryFixture?.close()}
            cleanup {
                // A failed save may already have persisted this exact owned ID. Never
                // remove a prefix or infer absence from a getRule exception.
                if(ruleSaveAttempted) {
                    check(ruleIdentityChecked)
                    if(repo.allCards().any {it.id==ruleId}) {
                        ruleDeleteAttempted=true
                        persistOwnedFixture()
                        repo.delete(ruleId)
                        ruleDeleteReturned=true
                    }
                    ruleAbsentAfterCleanup=repo.allCards().none {it.id==ruleId}
                    check(ruleAbsentAfterCleanup==true) {"Owned fixture rule remains: $ruleId"}
                }
            }
            cleanup {repo.previewAppearance {savedAppearance}}
            cleanup {app.unregisterActivityLifecycleCallbacks(life)}
            cleanup {Thread.setDefaultUncaughtExceptionHandler(previousHandler)}
            cleanup {persistOwnedFixture()}
            cleanup {
                File(dir,"capture-cleanup.json").writeText(JSONObject().put("ownedCleanupCompleted",cleanupCompleted)
                    .put("ruleId",ruleId).put("fixture",ownedFixtureEvidence()).toString(2))
            }
        }
        captureFailureCleanup={
            cleanupOwnedFixture()
            File(dir,"capture-cleanup.json").writeText(JSONObject().put("ownedCleanupCompleted",cleanupCompleted)
                .put("scenarioCompleted",false).put("ruleId",ruleId).put("fixture",ownedFixtureEvidence()).toString(2))
        }
        try {
            // These are owned UI checks; the system directory has its own acceptance.
            // Reuse the bounded local transport and retain its explicit provenance.
            if (PACKAGE in ApplicationDirectoryFixture.PACKAGES && includes(
                    "pages", "applications", "catalogs", "remainingroutes", "selectoropening",
                    "applicationactions", "mainadditions", "extendedstates", "application-sets",
                    "application-set-search", "application-set-search-close")) {
                directoryFixture = ApplicationDirectoryFixture.install(app, repo)
            }
            File(dir,"registry.json").writeText(JSONArray(BuiltinCapabilities.definitions.map { d -> JSONObject().put("id",d.id).put("name",d.name).put("kind",d.kind.name).put("provider",d.trigger?.provider ?: d.script?.provider.orEmpty()) }).toString(2))
            persistOwnedFixture()
            check(repo.allCards().none {it.id==ruleId}) {"Fixture ID already exists: $ruleId"}
            ruleIdentityChecked=true
            ruleSaveAttempted=true
            persistOwnedFixture()
            repo.save(base)
            ruleSaved=true
            persistOwnedFixture()
            val parent=repo.edits.open(ruleId,base,true);runBlocking { parent.declineRecovery() }
            for(t in listOf("LIGHT","DARK","MONET_LIGHT","MONET_DARK")) for(scale in listOf(1f,1.4f)) {
                if(variants.isNotEmpty() && "$t-$scale" !in variants)continue
                theme=t;fontScale=scale
                repo.previewAppearance { it.copy(themeMode=t) }
                val intent=Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("ownedCompletionFontScale",scale)
                activity=runner.startActivitySync(intent) as MainActivity
                ui {
                    activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
                    if (android.os.Build.VERSION.SDK_INT >= 27) {
                        activity!!.setShowWhenLocked(true)
                        activity!!.setTurnScreenOn(true)
                    }
                    activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                SystemClock.sleep(300)
                ui { render={
                    // Each composition owns its actual Window, including recreation and exit.
                    // The mutable fixture pointer may already refer to another Activity or be null.
                    val host=checkNotNull(activity)
                    val disposed=CountDownLatch(1)
                    compositionDisposed=disposed
                    val fixtureView = ComposeView(host).apply { id = fixtureViewId }
                    if (zeroMotion) {
                        // The replacement ComposeView is attached after Activity startup.
                        // Give this view its own context before composition; a temporary
                        // startup factory cannot override the later replacement's parent.
                        val disabled = object : MotionDurationScale { override val scaleFactor = 0f }
                        val recomposer = fixtureView.createLifecycleAwareWindowRecomposer(disabled, host.lifecycle)
                        ownedRecomposers += recomposer
                        fixtureView.setParentCompositionContext(recomposer)
                    }
                    fixtureView.setContent {
                        DisposableEffect(disposed) { onDispose {disposed.countDown()} }
                        density=LocalDensity.current.density
                        val currentAppearance by repo.appearance.collectAsState()
                        HukoriAppTheme(parseThemeModeOrDefault(t), appearance = currentAppearance) {
                            // Match the real HukoriApp root when this fixture substitutes its content.
                            val dark=MiuixTheme.colorScheme.background.luminance()<.5f
                            SideEffect { if(!host.isFinishing && !host.isDestroyed) host.setSystemBarDarkMode(dark) }
                            val stack=rememberNavBackStack<Route>(Route.Home)
                            NavDisplay(stack,onBack={}) { entry<Route.Home> { HukoriPopupScaffold {
                                key(sample) {
                                    val recordDraw = {
                                        if (host === activity) {
                                            lastDrawnActivity = host
                                            afterDraw?.invoke()
                                        }
                                    }
                                    val drawProbe = if (directDrawProbe) {
                                        Modifier.then(HukoriFrameProbeElement(
                                            attached = { drawProbeNode = it },
                                            detached = { if (drawProbeNode === it) drawProbeNode = null },
                                            afterDraw = recordDraw,
                                        ))
                                    } else {
                                        Modifier.drawWithContent { drawTick; drawContent(); recordDraw() }
                                    }
                                    Box(Modifier.fillMaxSize().testTag("sample_$sample").then(drawProbe)) { content() }
                                }
                            } } }
                        }
                    }
                    host.setContentView(fixtureView)
                };render!!.invoke() }
                if(requested==setOf("capture-failure")) {
                    present("capture-failure") { Text("Owned screenshot failure-path check") }
                    capture("injected-null")
                    error("Injected null screenshot must terminate as failed")
                }
                fun openNode(id: String, fragment: NodeFragment) {
                    current?.let { runBlocking { it.discard() } }
                    val edit=repo.edits.beginNode(ruleId,fragment,InsertionTarget(fragment.kind));current=edit
                    present(id) {
                        if(nodePresentation(edit.value,edit.value.component?.let(repo::cachedCapability))==NodePresentation.PAGE)
                            NodeConfigurationPage(vm,edit,{}, {}, {})
                        else NodeConfigurationSheet(vm,edit,closed={})
                    }
                    await("Node missing $id") { find("node_config_save")!=null }
                }
                fun verifyWindowBarsFixture() {
                    check(android.os.Build.VERSION.SDK_INT>=29) { "All-window inspection needs API29+; keep API26-28 unverified" }
                    var showing by mutableStateOf(true)
                    var selected by mutableStateOf("first")
                    present("window-bars") {
                        FormDialog(show=showing,title="系统栏窗口核查",onDismissRequest={showing=false}) {
                            CapabilityChoice("窗口选项",selected,listOf("first","second"),
                                valueLabel={if(it=="first")"第一项" else "第二项"}) {selected=it}
                            TextButton("关闭窗口",{showing=false})
                        }
                    }
                    await("Outer dialog ready") {"窗口选项" in texts()}
                    windowBarEvidence("window-bars-dialog",2)
                    record("window-bars-dialog",false)
                    clickText("窗口选项")
                    await("Nested window ready") {"第二项" in texts() && nodes().map{it.root}.distinct().size>=3}
                    windowBarEvidence("window-bars-menu",3)
                    record("window-bars-menu",false)
                    clickText("第二项")
                    await("Nested window closed") {selected=="second" && nodes().map{it.root}.distinct().size==2}
                    windowBarEvidence("window-bars-return",2)
                    record("window-bars-return",false)
                    clickText("关闭窗口")
                    await("Outer window closed") {nodes().map{it.root}.distinct().size==1}
                    windowBarEvidence("window-bars-activity")
                    val reopening=drawFrames("window-bars-reopen-settle",mutate={showing=true},probe={
                        val form=nodes().lastOrNull {it.node.config.getOrElse(FormDialogContent){false}}?.node
                        JSONObject().put("windows",nodes().map{it.root}.distinct().size)
                            .put("height",form?.boundsInWindow?.height ?: 0f)
                            .put("top",form?.boundsInWindow?.top ?: 0f)
                    })
                    val settled=reopening.takeLast(5)
                    check(settled.size==5 && settled.all {it.getInt("windows")==2 && it.getDouble("height")>0})
                    for(key in listOf("height","top"))check(settled.maxOf{it.getDouble(key)}-settled.minOf{it.getDouble(key)}<.5)
                    await("Reopened dialog ready") {"窗口选项" in texts()}
                    windowBarEvidence("window-bars-reopen",2)
                    record("window-bars-reopen",false)
                    ui {showing=false}
                    await("Reopened dialog closed") {nodes().map{it.root}.distinct().size==1}
                    var selectionText by mutableStateOf("Hukori owned selection")
                    present("window-bars-selection") {
                        HukoriTextField(selectionText,{selectionText=it},Modifier.testTag("window_bar_selection"))
                    }
                    await("Selection field ready") {find("window_bar_selection")!=null}
                    var selectionRoot:View?=null
                    ui {
                        val field=nodes().single { it.node.config.contains(SemanticsActions.SetSelection) &&
                            generateSequence(it.node){node->node.parent}.any { node ->
                                node.config.getOrElse(SemanticsProperties.TestTag){""}=="window_bar_selection" } }
                        selectionRoot=field.root
                        check(field.node.config[SemanticsActions.OnClick].action?.invoke()==true)
                        check(field.node.config[SemanticsActions.SetSelection].action?.invoke(0,selectionText.length,false)==true)
                        (app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                            .showSoftInput(field.root.findFocus(),android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                    }
                    await("Owned selection handles and docked IME") {
                        val insets=androidx.core.view.ViewCompat.getRootWindowInsets(checkNotNull(selectionRoot))
                        nodes().map{it.root}.distinct().size>=3 &&
                            insets?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())==true &&
                            insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom>=100*density
                    }
                    val selectionBars=windowBarEvidence("window-bars-selection",3)
                    check((0 until selectionBars.length()).count{!selectionBars.getJSONObject(it).getBoolean("controlsAppBars")}>=2) {
                        "Selection regression requires actual token-bound attached handles: $selectionBars"
                    }
                    record("window-bars-selection",false)
                    ui {
                        (app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                            .hideSoftInputFromWindow(checkNotNull(selectionRoot).windowToken,0)
                        selectionRoot?.findFocus()?.clearFocus()
                    }
                    await("Selection IME hidden") {androidx.core.view.ViewCompat.getRootWindowInsets(checkNotNull(selectionRoot))
                        ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())!=true}
                }
                if(includes("window-bars"))verifyWindowBarsFixture()
                // Explicit proposal fixture only: does not change product input geometry or
                // run as part of "all". Compare the public native margin against the current wrapper.
                if ("inputlabelproposal" in requested) {
                    fun checkInputLabelProposal() {
                        val labels = listOf("输出变量名（留空为 inputResult）", "等待目标超时（毫秒，0 表示不等待）", "标题", "会话 ID（留空表示当前会话）")
                        for ((index, label) in labels.withIndex()) for (recipe in listOf("current", "native", "compact")) {
                            val proposal = recipe == "native"
                            val detail = if (recipe == "compact") when (index) {
                                0 -> "留空时使用默认变量名 inputResult。"
                                1 -> "单位为毫秒。0 表示不等待。"
                                3 -> "会话 ID 留空时结束当前会话。"
                                else -> null
                            } else null
                            val visibleLabel = if (detail == null) label else label.substringBefore('（')
                            val state = androidx.compose.foundation.text.input.TextFieldState()
                            val tag = if (recipe == "compact") "label-proposal-$index-compact" else "label-proposal-$index-$proposal"
                            present(tag) {
                                Column(Modifier.fillMaxSize().statusBarsPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text(when (recipe) { "compact" -> "紧凑输入框与说明（预览）"; "native" -> "原生内边距方案（预览）"; else -> "当前输入框（对照）" })
                                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                                        val style = hcInputTextStyle()
                                        val measurer = androidx.compose.ui.text.rememberTextMeasurer()
                                        val localDensity = LocalDensity.current
                                        val labelLayout = measurer.measure(visibleLabel,
                                            style = top.yukonga.miuix.kmp.theme.MiuixTheme.textStyles.main.copy(
                                                // Pinned native label geometry: 17sp with a 10/17 floating scale.
                                                fontSize = 17.sp,
                                                fontWeight = androidx.compose.ui.text.font.FontWeight.Medium),
                                            constraints = androidx.compose.ui.unit.Constraints(maxWidth = with(localDensity) { (maxWidth - 76.dp).roundToPx().coerceAtLeast(1) }))
                                        val lineHeight = measurer.measure("国Ag", style, softWrap = false, maxLines = 1).size.height
                                        val labelRatio = 10f / 17f
                                        val marginPx = with(localDensity) {
                                            if (labelLayout.lineCount <= 1) 16.dp.roundToPx()
                                            else maxOf(16.dp.roundToPx(), kotlin.math.ceil(labelLayout.size.height * labelRatio).toInt() + 4.dp.roundToPx())
                                        }
                                        val height = with(localDensity) { (maxOf(lineHeight, labelLayout.size.height) + marginPx * 2).toDp() }
                                        val tail: @Composable () -> Unit = {
                                            Box(Modifier.size(60.dp, 48.dp), contentAlignment = androidx.compose.ui.Alignment.Center) { Text("Aa") }
                                        }
                                        if (proposal) TextField(state = state, label = visibleLabel,
                                            modifier = Modifier.fillMaxWidth().height(height).testTag(tag),
                                            insideMargin = androidx.compose.ui.unit.DpSize(16.dp, with(localDensity) { marginPx.toDp() }),
                                            textStyle = style, lineLimits = androidx.compose.foundation.text.input.TextFieldLineLimits.SingleLine,
                                            trailingIcon = tail)
                                        else HukoriTextField(state = state, label = visibleLabel,
                                            modifier = Modifier.fillMaxWidth().testTag(tag), trailingIcon = tail)
                                    }
                                    if (detail != null) HintText(detail)
                                }
                            }
                            val sizes = mutableListOf<Float>()
                            for ((textIndex, value) in listOf("", "English", "中文English", "").withIndex()) {
                                ui { state.edit { replace(0, length, value) } }
                                SystemClock.sleep(450)
                                ui {
                                    sizes += find(tag)!!.boundsInWindow.height / density
                                    val labelNode = nodes().map { it.node }.last { n -> n.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == visibleLabel } }
                                    val layouts = mutableListOf<TextLayoutResult>()
                                    labelNode.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
                                    val layout = layouts.single()
                                    if (detail != null) {
                                        check(fullyDrawnText(labelNode, layout, true)) { "Compact label clipped: $visibleLabel, ${layout.size}, ${labelNode.boundsInWindow}" }
                                        val hint = nodes().map { it.node }.single { node -> node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == detail } && node.config.contains(SemanticsActions.GetTextLayoutResult) }
                                        val hints = mutableListOf<TextLayoutResult>()
                                        check(hint.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(hints) && fullyDrawnText(hint, hints.single(), false)) { "Compact explanation clipped: $detail" }
                                        check(hint.boundsInWindow.top >= find(tag)!!.boundsInWindow.bottom)
                                    }
                                    val inputNode = nodes().map { it.node }.last { it.config.contains(SemanticsProperties.EditableText) }
                                    val gap = (inputNode.boundsInWindow.top - labelNode.boundsInWindow.bottom) / density
                                    report.put(JSONObject().put("id", tag).put("theme", theme).put("fontScale", fontScale)
                                        .put("recipe", recipe).put("label", visibleLabel).put("explanation", detail.orEmpty())
                                        .put("value", value).put("heightDp", sizes.last()).put("labelLines", layout.lineCount)
                                        .put("labelOverflow", layout.hasVisualOverflow).put("measuredOverflow", measuredTextLayout(layout).hasVisualOverflow)
                                        .put("labelInputGapDp", gap)
                                        .put("layoutSize", layout.size.toString()).put("layoutConstraints", layout.layoutInput.constraints.toString())
                                        .put("paragraphHeight", layout.multiParagraph.height).put("paragraphWidth", layout.multiParagraph.width)
                                        .put("labelBounds", labelNode.boundsInWindow.toString()).put("inputBounds", inputNode.boundsInWindow.toString())
                                        .put("scope", "proposal only; no product behavior changed"))
                                    // This is an unadopted proposal, not an acceptance selector.
                                    // Preserve every measurement and image, including rejected layouts,
                                    // so the visual/space tradeoff can be reviewed before product edits.
                                    report.writeResult()
                                }
                                record("$tag-$textIndex", false)
                            }
                            check(sizes.max() - sizes.min() < .6f) { "Input height changed with script: $sizes" }
                        }
                    }
                    checkInputLabelProposal()
                }
                if (includes("longlabels")) {
                    fun checkLongLabels() {
                        data class FieldCase(val label: String, val reference: Boolean, val multiline: Boolean, val widthDp: Int)
                        val cases = listOf(
                            FieldCase("标题", false, false, 320),
                            FieldCase("输出变量名（留空为 inputResult）", false, false, 240),
                            FieldCase("等待目标超时（毫秒，0 表示不等待）", true, false, 240),
                            FieldCase("绑定参数（JSON 数组，可使用上下文引用）", true, true, 320),
                            FieldCase("批量参数（JSON 二维数组，每项执行一次）", false, true, 240),
                            FieldCase("行号或 行:列", false, false, 180),
                        )
                        for ((index, fieldCase) in cases.withIndex()) {
                            val tag = "long-label-$index"
                            var value by mutableStateOf("")
                            var accepting by mutableStateOf(true)
                            var writes = 0
                            var inputColor = 0
                            var labelColor = 0
                            present(tag) {
                                inputColor = top.yukonga.miuix.kmp.theme.LocalContentColor.current.toArgb()
                                labelColor = TextFieldDefaults.textFieldColors().labelColor.toArgb()
                                CompositionLocalProvider(LocalHukoriContentActive provides accepting) {
                                    Column(Modifier.fillMaxSize().statusBarsPadding().padding(12.dp)) {
                                        Box(Modifier.width(fieldCase.widthDp.dp).testTag("${tag}_host")) {
                                            if (fieldCase.reference) ReferenceInput(fieldCase.label, value,
                                                fieldCase.multiline, tag, change = { value = it; writes++ })
                                            else EditorField(fieldCase.label, value, multiline = fieldCase.multiline) {
                                                value = it; writes++
                                            }
                                        }
                                    }
                                }
                            }
                            fun editable() = nodes().map { it.node }.single { it.config.contains(SemanticsProperties.EditableText) }
                            val heights = mutableListOf<Float>()
                            for ((step, next) in listOf("", "English", "中文English", "").withIndex()) {
                                ui { check(editable().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(next))) }
                                await("Long label value did not reach its form owner") { value == next && editable().config[SemanticsProperties.EditableText].text == next }
                                SystemClock.sleep(450)
                                var fieldBounds = androidx.compose.ui.geometry.Rect.Zero
                                var labelBounds = androidx.compose.ui.geometry.Rect.Zero
                                var labelLines = 0
                                ui {
                                    fieldBounds = editable().boundsInWindow
                                    heights += fieldBounds.height
                                    val labelNode = nodes().map { it.node }.single { node ->
                                        node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == fieldCase.label }
                                    }
                                    val layouts = mutableListOf<TextLayoutResult>()
                                    check(labelNode.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
                                    check(fullyDrawnText(labelNode, layouts.single(), false)) { "Full floating label clipped: $fieldCase / $theme / $fontScale" }
                                    labelLines = measuredTextLayout(layouts.single()).lineCount
                                    labelBounds = labelNode.layoutInfo.coordinates.boundsInWindow(clipBounds = false)
                                    check(labelBounds.top >= fieldBounds.top - 1f && labelBounds.bottom <= fieldBounds.bottom + 1f) { "Label escaped the field: $fieldCase" }
                                    check(labelBounds.left >= fieldBounds.left - 1f && labelBounds.right <= fieldBounds.right + 1f)
                                    if (fieldCase.reference) {
                                        val tools = checkNotNull(find("input_tools_${fieldCase.label}"))
                                        check(tools.boundsInWindow.width >= 48f * density - 1f)
                                        check(labelBounds.right <= tools.boundsInWindow.left + 1f) { "Label collided with its input tools" }
                                    }
                                }
                                val image = capture("$tag-$step")
                                var inkTop = -1
                                var inkBottom = -1
                                if (next.isNotEmpty()) {
                                    val bitmap = checkNotNull(android.graphics.BitmapFactory.decodeFile(File(dir, image).path))
                                    try {
                                        fun distance(a: Int, b: Int): Int = maxOf(
                                            abs(android.graphics.Color.red(a) - android.graphics.Color.red(b)),
                                            abs(android.graphics.Color.green(a) - android.graphics.Color.green(b)),
                                            abs(android.graphics.Color.blue(a) - android.graphics.Color.blue(b)))
                                        check(distance(inputColor, labelColor) > 24) { "Fixture cannot distinguish input from label ink" }
                                        val left = (fieldBounds.left + 16f * density).toInt().coerceAtLeast(0)
                                        val right = (fieldBounds.right - (if (fieldCase.reference) 60f else 16f) * density).toInt().coerceAtMost(bitmap.width - 1)
                                        val top = (fieldBounds.top + 3f * density).toInt().coerceAtLeast(0)
                                        val bottom = (fieldBounds.bottom - 3f * density).toInt().coerceAtMost(bitmap.height - 1)
                                        for (y in top..bottom) {
                                            var pixels = 0
                                            for (x in left..right) if (distance(bitmap.getPixel(x, y), inputColor) <= 12) pixels++
                                            if (pixels >= 3) { if (inkTop < 0) inkTop = y; inkBottom = y }
                                        }
                                        check(inkTop >= 0 && inkBottom > inkTop) { "Input text has no visible ink: $fieldCase" }
                                        check(inkTop >= labelBounds.bottom - 1f) { "Input overlaps floating label: $fieldCase / $inkTop / $labelBounds" }
                                        check(inkBottom < fieldBounds.bottom - 3f * density) { "Input is clipped at the bottom: $fieldCase" }
                                    } finally { bitmap.recycle() }
                                }
                                check(heights.max() - heights.min() < 1f) { "Typing or clearing moved the field: $fieldCase / $heights" }
                                report.put(JSONObject().put("id", "$tag-$step").put("theme", theme).put("fontScale", fontScale)
                                    .put("label", fieldCase.label).put("reference", fieldCase.reference).put("multiline", fieldCase.multiline)
                                    .put("widthDp", fieldCase.widthDp).put("value", next).put("labelLines", labelLines)
                                    .put("fieldBounds", fieldBounds.toString()).put("labelBounds", labelBounds.toString())
                                    .put("inputInkTop", inkTop).put("inputInkBottom", inkBottom).put("screenshot", image)
                                    .put("scope", "real shared form input; complete label glyphs, separate input ink and stable height"))
                                report.writeResult()
                            }
                            var staleEdit: ((AnnotatedString) -> Boolean)? = null
                            ui { staleEdit = editable().config[SemanticsActions.SetText].action; accepting = false }
                            SystemClock.sleep(150)
                            val beforeLateEdit = writes
                            ui { staleEdit!!.invoke(AnnotatedString("late")) }
                            SystemClock.sleep(150)
                            check(value.isEmpty() && writes == beforeLateEdit) { "Inactive long-label field published a late edit" }
                        }
                    }
                    checkLongLabels()
                }
                if (includes("glasstopbar")) {
                    // Port the upstream tall-bottomContent regression to the owned Android
                    // window, then check resize and effects-off using the same content tree.
                    check(android.os.Build.VERSION.SDK_INT >= 33) { "Progressive Glass pixels require an API33+ device" }
                    var bottomHeight by mutableStateOf(220.dp)
                    var effects by mutableStateOf(true)
                    var available = false
                    var actions = 0
                    var stripeEdgePx by mutableFloatStateOf(0f)
                    val barState = TopAppBarState(-1000f, 0f, 0f)
                    present("native-progressive-topbar") {
                        val source = com.hewei.hukori.ui.design.glass.rememberHukoriBackdrop()
                        val backdrop = glassBackdrop(source)
                        SideEffect { available = backdrop != null }
                        Box(Modifier.fillMaxSize().statusBarsPadding().padding(12.dp)) {
                            Box(Modifier.width(360.dp).height(450.dp).testTag("topbar_source")) {
                                androidx.compose.foundation.Canvas(
                                    Modifier.matchParentSize().then(source?.captureModifier ?: Modifier),
                                ) {
                                    // Align the stripe edge to the measured content edge. Android's
                                    // 52dp header puts the desktop test's 281dp near the overhang end.
                                    val stripe = 20.dp.toPx()
                                    val phase = stripeEdgePx % (2f * stripe)
                                    for (index in -2..24) {
                                        drawRect(
                                            color = if (index % 2 == 0) Color.Red else Color.Blue,
                                            topLeft = androidx.compose.ui.geometry.Offset(0f, phase + index * stripe),
                                            size = androidx.compose.ui.geometry.Size(size.width, stripe),
                                        )
                                    }
                                }
                                top.yukonga.miuix.kmp.glass.GlassTopAppBar(
                                    title = "", isContentScrolled = true,
                                    modifier = Modifier.testTag("progressive_topbar"),
                                    backdrop = if (effects) backdrop else null,
                                    progressiveBlur = effects,
                                    scrollBehavior = MiuixScrollBehavior(barState),
                                    defaultWindowInsetsPadding = false,
                                    actions = {
                                        top.yukonga.miuix.kmp.glass.GlassIconButton(
                                            onClick = { actions++ }, modifier = Modifier.testTag("topbar_action")) { Text("+") }
                                    },
                                    bottomContent = { Box(Modifier.fillMaxWidth().height(bottomHeight)) },
                                )
                            }
                        }
                    }
                    await("Progressive backdrop is unavailable") { available }
                    var tallHeight = 0f
                    for ((step, height) in listOf(220.dp, 0.dp, 220.dp).withIndex()) {
                        ui { bottomHeight = height }
                        SystemClock.sleep(300)
                        ui { barState.contentOffset = -1000f; barState.heightOffset = barState.heightOffsetLimit }
                        SystemClock.sleep(700)
                        lateinit var sourceBounds: androidx.compose.ui.geometry.Rect
                        var measuredHeight = 0f
                        ui {
                            sourceBounds = requireNotNull(find("topbar_source")).boundsInWindow
                            measuredHeight = requireNotNull(find("progressive_topbar")).boundsInWindow.height
                        }
                        if (step == 0) tallHeight = measuredHeight
                        else check(abs(measuredHeight - (tallHeight - (220.dp - height).value * density)) < density) {
                            "Top bar bottomContent changed layout unexpectedly: $tallHeight -> $measuredHeight"
                        }
                        ui { stripeEdgePx = measuredHeight }
                        SystemClock.sleep(350)
                        val edgeDp = measuredHeight / density
                        val image = capture("progressive-topbar-$step")
                        val bitmap = android.graphics.BitmapFactory.decodeFile(File(dir, image).path)
                        fun pixel(y: Float) = bitmap.getPixel((sourceBounds.left + 20f * density).toInt(), (sourceBounds.top + y * density).toInt())
                        try {
                            val below = pixel(edgeDp + 70f)
                            check(android.graphics.Color.blue(below) >= 250 && android.graphics.Color.red(below) <= 5 && android.graphics.Color.green(below) <= 5) {
                                "Progressive band blurred content below its overhang: $below"
                            }
                            if (height > 0.dp) for (offset in listOf(-18f, 1f)) {
                                val y = edgeDp + offset
                                val color = pixel(y)
                                val red = android.graphics.Color.red(color) / 255f
                                val green = android.graphics.Color.green(color) / 255f
                                val blue = android.graphics.Color.blue(color) / 255f
                                check(red > .15f && blue > .15f && green < if (offset < 0f) .20f else .15f) {
                                    "Progressive band failed to cover tall bottomContent at $y: $red/$green/$blue"
                                }
                            }
                        } finally { bitmap.recycle() }
                        report.put(JSONObject().put("id", "progressive-topbar-bottom-content")
                            .put("theme", theme).put("fontScale", fontScale).put("step", step)
                            .put("bottomHeightDp", height.value).put("barHeightPx", measuredHeight)
                            .put("stripeEdgeDp", edgeDp).put("sampleOffsetsDp", JSONArray(listOf(-18f, 1f, 70f)))
                            .put("screenshot", image))
                    }
                    ui { effects = false }; SystemClock.sleep(600)
                    ui { check(abs(requireNotNull(find("progressive_topbar")).boundsInWindow.height - tallHeight) < density) }
                    click("topbar_action"); check(actions == 1)
                    capture("progressive-topbar-effects-off")
                    ui { effects = true }; SystemClock.sleep(600)
                    ui { check(abs(requireNotNull(find("progressive_topbar")).boundsInWindow.height - tallHeight) < density) }
                    click("topbar_action"); check(actions == 2)
                    capture("progressive-topbar-effects-restored")
                    report.put(JSONObject().put("id", "progressive-topbar-effects-lifecycle")
                        .put("theme", theme).put("fontScale", fontScale).put("callbacks", actions)
                        .put("status", "effect toggle preserves geometry and one action per click"))
                }
                if ("glassfabdiagnostic" in requested || includes("glassfab")) {
                    // Explicit diagnostic: native public components, opaque sibling capture,
                    // and geometry/cache variations. No product renderer is replaced here.
                    fun checkGlassFabDiagnostic() {
                        for (geometry in listOf("resize", "offset", "nested")) for (isolatedCache in listOf(false, true)) {
                            var width by mutableStateOf(360.dp)
                            var foreground = Color.Unspecified
                            var background = Color.Unspecified
                            var sourceAvailable = false
                            present("native-fab-$geometry-$isolatedCache") {
                                val source = com.hewei.hukori.ui.design.glass.rememberHukoriBackdrop()
                                val nativeBackdrop = glassBackdrop(source)
                                val parentSource = com.hewei.hukori.ui.design.glass.rememberHukoriBackdrop()
                                val cache = remember { top.yukonga.miuix.kmp.material.DefaultRuntimeShaderCache() }
                                val colors = top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
                                SideEffect {
                                    foreground = colors.onPrimary
                                    background = colors.primary
                                    sourceAvailable = nativeBackdrop != null
                                }
                                Box(Modifier.fillMaxSize().statusBarsPadding().padding(12.dp)) {
                                    val parentCapture = if (geometry == "nested") parentSource?.captureModifier ?: Modifier else Modifier
                                    val geometryModifier = if (geometry == "resize") Modifier.width(width) else Modifier.width(360.dp).layout { measurable, constraints ->
                                        // Like the live rail: the source moves and shrinks while the
                                        // right-aligned consumer stays at the same window coordinates.
                                        val inset = (360.dp - width).roundToPx()
                                        val child = measurable.measure(constraints.offset(horizontal = -inset))
                                        layout(constraints.maxWidth, child.height) { child.placeRelative(inset, 0) }
                                    }
                                    Box(geometryModifier.height(320.dp).then(parentCapture)) {
                                        Box(Modifier.matchParentSize().then(source?.captureModifier ?: Modifier)
                                            .background(top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.background))
                                        val fab: @Composable () -> Unit = {
                                            top.yukonga.miuix.kmp.glass.GlassFloatingActionButton(onClick = {},
                                                backdrop = nativeBackdrop, modifier = Modifier.align(androidx.compose.ui.Alignment.BottomEnd).testTag("native_fab")) {
                                                Text("+", color = top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.onPrimary)
                                            }
                                        }
                                        if (isolatedCache) CompositionLocalProvider(
                                            top.yukonga.miuix.kmp.material.LocalRuntimeShaderCache provides cache) { fab() }
                                        else fab()
                                        top.yukonga.miuix.kmp.glass.GlassIconButton(onClick = {}, backdrop = nativeBackdrop,
                                            modifier = Modifier.align(androidx.compose.ui.Alignment.TopStart)) { Text("A") }
                                    }
                                    if (geometry == "nested") top.yukonga.miuix.kmp.glass.GlassIconButton(onClick = {},
                                        backdrop = glassBackdrop(parentSource), modifier = Modifier.align(androidx.compose.ui.Alignment.TopEnd)) { Text("B") }
                                }
                            }
                            var initialPixel: Int? = null
                            for ((step, target) in listOf(360.dp, 260.dp, 360.dp).withIndex()) {
                                ui { width = target }; SystemClock.sleep(900)
                                val image = capture("native-fab-$geometry-$isolatedCache-$step")
                                val bitmap = android.graphics.BitmapFactory.decodeFile(File(dir, image).absolutePath)
                                lateinit var bounds: androidx.compose.ui.geometry.Rect
                                ui { bounds = checkNotNull(find("native_fab")).boundsInWindow }
                                val x = (bounds.center.x - 12f * density).toInt()
                                val y = (bounds.center.y - 8f * density).toInt()
                                val pixel = bitmap.getPixel(x, y); bitmap.recycle()
                                fun channels(color: Color) = JSONArray(listOf(color.red, color.green, color.blue))
                                report.put(JSONObject().put("id", "native-fab-$geometry-$isolatedCache-$step")
                                    .put("theme", theme).put("fontScale", fontScale).put("backdrop", sourceAvailable)
                                    .put("geometry", geometry).put("isolatedCache", isolatedCache).put("widthDp", target.value)
                                    .put("primary", channels(background)).put("onPrimary", channels(foreground))
                                    .put("pixel", JSONArray(listOf(android.graphics.Color.red(pixel), android.graphics.Color.green(pixel), android.graphics.Color.blue(pixel))))
                                    .put("bounds", bounds.toString()).put("screenshot", image)
                                    .put("status", "diagnostic collected; visual/material judgment pending"))
                                report.writeResult()
                                if (includes("glassfab")) {
                                    val baseline = initialPixel
                                    if (baseline != null) {
                                        val delta = maxOf(
                                            abs(android.graphics.Color.red(pixel) - android.graphics.Color.red(baseline)),
                                            abs(android.graphics.Color.green(pixel) - android.graphics.Color.green(baseline)),
                                            abs(android.graphics.Color.blue(pixel) - android.graphics.Color.blue(baseline)),
                                        )
                                        check(delta <= 8) { "Glass FAB material changed with source geometry: $geometry/$isolatedCache/$step delta=$delta" }
                                    }
                                    initialPixel = initialPixel ?: pixel
                                }
                            }
                        }
                    }
                    checkGlassFabDiagnostic()
                }
                if(includes("windowbars")) {
                    fun checkWindowBars() {
                        val expectedLight = theme !in setOf("DARK", "MONET_DARK")
                        fun bars(id: String, root: View) {
                            ui {
                                val controller = checkNotNull(androidx.core.view.ViewCompat.getWindowInsetsController(root))
                                val statusLight = controller.isAppearanceLightStatusBars
                                val navigationLight = controller.isAppearanceLightNavigationBars
                                fun provider(view: View): androidx.compose.ui.window.DialogWindowProvider? {
                                    if (view is androidx.compose.ui.window.DialogWindowProvider) return view
                                    if (view is android.view.ViewGroup) repeat(view.childCount) { provider(view.getChildAt(it))?.let { return it } }
                                    return null
                                }
                                val window = provider(root)?.window ?: activity!!.window.takeIf { it.decorView === root }
                                val details = JSONObject().put("id", id).put("theme", theme).put("fontScale", fontScale)
                                    .put("lightStatusBar", statusLight).put("lightNavigationBar", navigationLight)
                                    .put("legacyFlags", root.systemUiVisibility).put("nativeAppearance", root.windowInsetsController?.systemBarsAppearance)
                                    .put("windowFound", window != null).put("rootClass", root.javaClass.name)
                                if (window != null && (statusLight != expectedLight || navigationLight != expectedLight)) {
                                    // Diagnostic re-application is recorded but never promotes the failed original state.
                                    window.applyHukoriSystemBarAppearance(!expectedLight)
                                    details.put("afterReapplyAppearance", root.windowInsetsController?.systemBarsAppearance)
                                        .put("afterReapplyLegacyFlags", root.systemUiVisibility)
                                }
                                report.put(details)
                                report.writeResult()
                                check(statusLight == expectedLight) { "$id status bar does not match $theme" }
                                check(navigationLight == expectedLight) { "$id navigation bar does not match $theme" }
                                if (android.os.Build.VERSION.SDK_INT == 30) {
                                    val legacyStatus = root.systemUiVisibility and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR != 0
                                    val legacyNavigation = root.systemUiVisibility and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR != 0
                                    check(legacyStatus == expectedLight && legacyNavigation == expectedLight) {
                                        "$id native and legacy appearance disagree: ${root.systemUiVisibility}"
                                    }
                                }
                            }
                        }
                        fun recordBars(id: String) {
                            record(id, false)
                            val name = report.getJSONObject(report.length() - 1).getJSONArray("screenshots").getString(0)
                            var topInset = 0
                            ui { topInset = androidx.core.view.ViewCompat.getRootWindowInsets(activity!!.window.decorView)
                                ?.getInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars())?.top ?: 0 }
                            check(topInset > 0) { "Status bar is not visible for $id" }
                            var fixtureTop = 0f
                            ui { fixtureTop = checkNotNull(find("window_bars_fixture_label")).boundsInWindow.top }
                            check(fixtureTop >= topInset) { "Fixture text overlaps the status bar sample for $id: $fixtureTop < $topInset" }
                            val bitmap = checkNotNull(android.graphics.BitmapFactory.decodeFile(File(dir, name).path))
                            var contrasting = 0
                            try {
                                // The left third contains the clock on both authorized fixture phones;
                                // exclude the battery/privacy colours and preserve the sampled image.
                                for (y in 0 until topInset.coerceAtMost(bitmap.height)) for (x in (8*density).toInt() until bitmap.width / 3) {
                                    val pixel = bitmap.getPixel(x, y)
                                    val r = android.graphics.Color.red(pixel); val g = android.graphics.Color.green(pixel); val b = android.graphics.Color.blue(pixel)
                                    if (if(expectedLight) maxOf(r,g,b) < 80 else minOf(r,g,b) > 160) contrasting++
                                }
                                report.put(JSONObject().put("id", "$id-status-pixels").put("theme", theme).put("fontScale", fontScale)
                                    .put("screenshot", name).put("topInsetPx", topInset).put("fixtureLabelTopPx", fixtureTop).put("contrastPixels", contrasting)
                                    .put("minimumPixels", (8*density*density).toInt()))
                                report.writeResult()
                                check(contrasting >= (8*density*density).toInt()) { "Actual status bar clock is unreadable for $id: $contrasting pixels" }
                            } finally { bitmap.recycle() }
                        }
                        for (menuStyle in listOf(AppearanceOverride.ORDINARY, AppearanceOverride.GLASS)) {
                            repo.previewAppearance { it.copy(menuAppearance = menuStyle) }
                            var shown by mutableStateOf(false)
                            var selected by mutableIntStateOf(0)
                            present("window-bars-$menuStyle") {
                                Text("自有窗口外观核查", modifier = Modifier.statusBarsPadding().padding(12.dp).testTag("window_bars_fixture_label"))
                                FormDialog(shown, title = "自有窗口外观", onDismissRequest = { shown = false }) {
                                    HukoriDropdownPreference("自有窗口菜单", listOf("自有选项甲", "自有选项乙"), selected,
                                        { selected = it }, window = true)
                                    Button(onClick = { shown = false }, modifier = Modifier.testTag("window_bars_close")) { Text("关闭") }
                                }
                            }
                            SystemClock.sleep(500)
                            bars("window-bars-activity-initial-$menuStyle", activity!!.window.decorView)
                            recordBars("window-bars-activity-initial-$menuStyle")
                            repeat(2) { opening ->
                                ui { shown = true }
                                await("Window bar dialog missing") { find("window_bars_close") != null }
                                SystemClock.sleep(500)
                                lateinit var dialogRoot: View
                                ui { dialogRoot = nodes().last { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "window_bars_close" }.root }
                                bars("window-bars-dialog-$menuStyle-$opening", dialogRoot)
                                recordBars("window-bars-dialog-$menuStyle-$opening")
                                clickText("自有窗口菜单")
                                await("Window bar menu missing") { texts().contains("自有选项乙") }
                                SystemClock.sleep(500)
                                lateinit var menuRoot: View
                                ui { menuRoot = clickableLabel("自有选项乙").root; check(menuRoot !== dialogRoot) }
                                bars("window-bars-menu-$menuStyle-$opening", menuRoot)
                                recordBars("window-bars-menu-$menuStyle-$opening")
                                clickText("自有选项乙")
                                await("Window bar menu not removed") { !menuRoot.isAttachedToWindow }
                                check(selected == 1)
                                bars("window-bars-menu-return-$menuStyle-$opening", dialogRoot)
                                click("window_bars_close")
                                await("Window bar dialog not removed") { !dialogRoot.isAttachedToWindow }
                                SystemClock.sleep(500)
                                bars("window-bars-activity-return-$menuStyle-$opening", activity!!.window.decorView)
                                recordBars("window-bars-activity-return-$menuStyle-$opening")
                            }
                        }
                    }
                    checkWindowBars()
                }
                fun contour(label:String,expected:String):Located {
                    val located=clickableLabel(label)
                    val owner=generateSequence(located.node){it.parent}.firstOrNull{it.config.contains(PreferenceContourKey)}
                    check(owner?.config?.get(PreferenceContourKey)==expected){"$label must use $expected contour: ${owner?.config}"}
                    return located
                }
                fun press(label:String,expected:String,id:String,innerCorner:Boolean=false) {
                    // A just-dismissed dropdown retains its pressed color during the
                    // closing transition. Measure after that animation has settled.
                    SystemClock.sleep(1000)
                    lateinit var located:Located
                    ui{located=if(expected=="runtime-row")clickableLabel(label)else contour(label,expected)}
                    val bounds=located.node.boundsInWindow
                    check(bounds.height>32*density && bounds.width>80*density){"Cannot press clipped row $label: $bounds"}
                    val position=IntArray(2)
                    val windowPosition=IntArray(2)
                    ui {
                        located.root.getLocationOnScreen(position)
                        located.root.getLocationInWindow(windowPosition)
                    }
                    var downTime=0L
                    // UiAutomation forwards the source unchanged; the short obtain()
                    // overload supplies SOURCE_UNKNOWN, which is not a touch pointer.
                    fun event(action:Int)=android.view.MotionEvent.obtain(downTime,SystemClock.uptimeMillis(),action,bounds.center.x+position[0],bounds.center.y+position[1],0)
                        .apply {source=android.view.InputDevice.SOURCE_TOUCHSCREEN}
                    File(dir, "press-targets.jsonl").appendText(JSONObject().put("id", id).put("theme", theme)
                        .put("fontScale", fontScale).put("boundsInWindow", bounds.toString())
                        .put("rootX", position[0]).put("rootY", position[1])
                        .put("source", android.view.InputDevice.SOURCE_TOUCHSCREEN).toString() + "\n")
                    val target=android.graphics.Rect(
                        (bounds.left+position[0]).toInt(), (bounds.top+position[1]).toInt(),
                        kotlin.math.ceil(bounds.right+position[0]).toInt(), kotlin.math.ceil(bounds.bottom+position[1]).toInt())
                    PressWindowGuard(runner,File(dir,"press-windows.jsonl"),"$id-$theme-$fontScale").use { windows ->
                        val windowGeneration=windows.awaitClear(located.root,target)
                        var beforeBitmap:Bitmap?=null
                        var pressedBitmap:Bitmap?=null
                        var downAttempted=false
                        try {
                            val before=checkNotNull(runner.uiAutomation.takeScreenshot()).also {beforeBitmap=it}
                            val beforeFile="${serial++}-before-press-$id-$theme-$fontScale.png"
                            File(dir,beforeFile).outputStream().use{before.compress(Bitmap.CompressFormat.PNG,100,it)}
                            File(dir,"press-inputs.jsonl").appendText(JSONObject().put("id",id).put("theme",theme).put("fontScale",fontScale)
                                .put("boundsInWindow",bounds.toString()).put("rootOnScreen",JSONArray(position.toList()))
                                .put("rootInWindow",JSONArray(windowPosition.toList())).put("imageWidth",before.width).put("imageHeight",before.height)
                                .put("source",android.view.InputDevice.SOURCE_TOUCHSCREEN).toString()+"\n")
                            windows.requireStable(located.root,target,windowGeneration,"before-down")
                            downTime=SystemClock.uptimeMillis()
                            downAttempted=true
                            val down=event(android.view.MotionEvent.ACTION_DOWN)
                            try{check(runner.uiAutomation.injectInputEvent(down,true))}finally{down.recycle()}
                            SystemClock.sleep(220)
                            val pressed=checkNotNull(runner.uiAutomation.takeScreenshot()).also {pressedBitmap=it}
                            windows.requireStable(located.root,target,windowGeneration,"after-screenshot")
                            val file="${serial++}-press-$id-$theme-$fontScale.png"
                            File(dir,file).outputStream().use{pressed.compress(Bitmap.CompressFormat.PNG,100,it)}
                            val sx=(bounds.left+position[0]).toInt();val sy=(bounds.top+position[1]).toInt()
                            fun difference(dx:Float,dy:Float):Int {
                                val x=(sx+dx*density).toInt().coerceIn(0,before.width-1)
                                val y=(sy+dy*density).toInt().coerceIn(0,before.height-1)
                                val a=before.getPixel(x,y);val b=pressed.getPixel(x,y)
                                return maxOf(abs(android.graphics.Color.red(a)-android.graphics.Color.red(b)),abs(android.graphics.Color.green(a)-android.graphics.Color.green(b)),abs(android.graphics.Color.blue(a)-android.graphics.Color.blue(b)))
                            }
                            // Keep the sample away from the leading Checkbox/RadioButton.
                            // The mirrored point is still 14dp inside the row background.
                            val inner=maxOf(difference(14f,14f),difference(bounds.width/density-14f,14f))
                            val corner=difference(1f,1f)
                            // The active row's inner area changes while a 16dp corner stays
                            // on the underlying surface; verify pixels, not just metadata.
                            check(inner>=3){"No observable press feedback: $label inner=$inner"}
                            if(expected!="surface" || !innerCorner) {
                                check(corner<=2){"Square press corner: $label corner=$corner inner=$inner"}
                            } else check(corner>=3){"An inner row of a visible card was rounded separately: $label"}
                            report.put(JSONObject().put("id","press-$id").put("theme",theme).put("fontScale",fontScale).put("contour",expected)
                                .put("innerDelta",inner).put("cornerDelta",corner).put("before",beforeFile).put("screenshot",file).put("status","press geometry and pixels passed"))
                        } finally {
                            try {
                                if (downAttempted) {
                                    val cancel=event(android.view.MotionEvent.ACTION_CANCEL)
                                    try{check(runner.uiAutomation.injectInputEvent(cancel,true))}finally{cancel.recycle()}
                                }
                            } finally {
                                pressedBitmap?.recycle()
                                beforeBitmap?.recycle()
                            }
                        }
                    }
                    SystemClock.sleep(260)
                }
                if(includes("contours")) {
                    fun checkContours() {
                    val lock=SystemControls.definition(SystemControls.LOCK_MATCH)!!
                    openNode("contour-lock",NodeFragment(lock.kind,node=lock.script))
                    ui {
                        val a=contour("锁定含义","row").node.boundsInWindow
                        val b=contour("状态","row").node.boundsInWindow
                        check(abs(b.top-a.bottom)<=1f){"Transparent adjacent rows should retain zero gap: ${b.top-a.bottom}"}
                    }
                    press("锁定含义","row","lock-kind");press("状态","row","lock-state");record("contour-lock",false)
                    val awake=SystemControls.definition(SystemControls.AWAKE)!!
                    openNode("contour-awake",NodeFragment(awake.kind,node=awake.script))
                    fun awakeGap(a:String,b:String,id:String)=measuredGap(id,{clickableLabel(a).node},{clickableLabel(b).node},0f)
                    awakeGap("操作","持续方式","awake-operation-duration");awakeGap("持续方式","息屏后","awake-duration-after-sleep")
                    for(label in listOf("操作","持续方式","息屏后"))press(label,"row","awake-$label")
                    record("contour-awake-indefinite",false)
                    clickText("持续方式");clickText(SystemControls.label("duration","TIMED"))
                    measuredGap("awake-duration-field",{clickableLabel("持续方式").node},{fieldLabel("持续秒数")},6f)
                    measuredGap("awake-field-after-sleep",{fieldLabel("持续秒数")},{clickableLabel("息屏后").node},6f)
                    record("contour-awake-timed",false)
                    clickText("持续方式");clickText(SystemControls.label("duration","INDEFINITE"))
                    awakeGap("持续方式","息屏后","awake-hidden-field-closes-gap")
                    clickText("操作");clickText(SystemControls.label("operation","DISABLE"))
                    ui{check("持续方式" !in texts() && "息屏后" !in texts())}
                    clickText("操作");clickText(SystemControls.label("operation","ENABLE"))
                    awakeGap("操作","持续方式","awake-reopened-operation");awakeGap("持续方式","息屏后","awake-reopened-after-sleep")
                    for(existing in listOf(false,true)) {
                        var saved=0;var dismissed=0
                        present("contour-variable-$existing"){VariableDialog(if(existing)"自有变量" else "",VariableValue(type=VariableType.STRING,scalar="自有内容"),{dismissed++}){_,_->saved++}}
                        measuredGap("variable-name-type-$existing",{fieldLabel("名称")},{clickableLabel("类型").node},6f)
                        measuredGap("variable-type-assigned-$existing",{clickableLabel("类型").node},{clickableLabel("已赋值").node},0f)
                        press("类型","row","variable-type-$existing");press("已赋值","row","variable-assigned-$existing")
                        check(saved==0 && dismissed==0){"Cancelled press saved or closed the variable"}
                        clickText("已赋值")
                        measuredGap("variable-hidden-value-$existing",{clickableLabel("类型").node},{clickableLabel("已赋值").node},0f)
                        record("contour-variable-empty-$existing",false)
                        clickText("已赋值")
                        measuredGap("variable-value-field-$existing",{clickableLabel("已赋值").node},{fieldLabel("内容")},6f)
                        clickText("类型");clickText(VariableKind.OBJECT.label)
                        ui{check("已赋值" !in texts())}
                        clickText("类型");clickText(VariableKind.STRING.label)
                        measuredGap("variable-type-restored-$existing",{clickableLabel("类型").node},{clickableLabel("已赋值").node},0f)
                        record("contour-variable-restored-$existing",false)
                        clickText("取消");check(saved==0 && dismissed==1)
                    }
                    openNode("contour-screen",NodeFragment(CapabilityKind.CONDITION,node=ScriptNode(provider=ScreenContent.MATCH)))
                    press("文本匹配","surface","screen-text");press("多项匹配","surface","screen-multiple",innerCorner=true);record("contour-screen")
                    val time=TimeTriggers.definitions.first{it.trigger!!.provider==TimeTriggers.AT}
                    openNode("contour-time",NodeFragment(time.kind,trigger=TriggerInstance(spec=time.trigger!!)))
                    click("time_open_time");await("Nested time choice missing"){"设置方式" in texts()}
                    press("设置方式","row","time-mode");record("contour-time-wheel",false)
                    clickText("设置方式");clickText("输入");press("设置方式","row","time-input");record("contour-time-input",false)
                    click("time_cancel_time")
                    for(kind in listOf(DialogFieldKind.SINGLE,DialogFieldKind.MULTIPLE)) {
                        val field=DialogField("option",label="选项",kind=kind,options=List(2){DialogItem("item$it",title="选项 ${it+1}",value=JsonPrimitive(it))})
                        present("contour-runtime-$kind"){DialogContent(DialogSpec(kind=DialogKind.INPUT,title="输入选项",fields=listOf(field)),AppearancePreferences(themeMode=t),finish={})}
                        press("选项 1","runtime-row","runtime-$kind-first");press("选项 2","runtime-row","runtime-$kind-second")
                        record("contour-runtime-$kind",false)
                        click("dialog_option_option_item0")
                        record("contour-runtime-$kind-selected",false)
                    }
                    current?.let {runBlocking{it.discard()}};current=null
                    }
                    checkContours()
                }
                if(includes("runtime")) {
                    fun checkRuntime() {
                    val spec=DialogSpec(kind=DialogKind.CHOICE,title="选择项目",multiple=true,batchSelection=true,
                        items=List(3){DialogItem("item$it",title="选项 ${it+1}",value=JsonPrimitive(it))})
                    present("runtime-selection-icons"){DialogContent(spec,AppearancePreferences(themeMode=t),finish={})}
                    clickDescription("全选");check(texts().any{it.startsWith("已选 3 项")})
                    clickDescription("反选");check(texts().any{it.startsWith("已选 0 项")})
                    clickDescription("全选");clickDescription("清空");check(texts().any{it.startsWith("已选 0 项")})
                    record("runtime-selection-icons")
                    for(mode in InputPickMode.entries) {
                        val snapshot=ScreenSnapshot(capturedAt=1,capturedNanos=1,durationNanos=1,userId=0,displayId=0,generation=1,
                            windows=listOf(ScreenWindow(1,0,1,bounds=ScreenRect(0,0,1000,2000))),
                            nodes=listOf(ScreenNode("owned",1,1,text="测试控件",clickable=true,boundsInScreen=ScreenRect(0,0,1000,2000))))
                        var refreshed=0
                        present("picker-$mode"){com.hewei.hukori.dialog.PickerSurface(InputPickRequest(mode),snapshot,again={refreshed++},finish={})}
                        clickDescription("重选界面");check(refreshed==1){"Picker refresh callback count: $refreshed"}
                        record("picker-$mode-bottom")
                        clickDescription("面板移到顶部");record("picker-$mode-top")
                    }
                    var selection:com.hewei.hukori.screenshot.selection.HukoriSelectionView?=null
                    present("screenshot-selection-view") {
                        androidx.compose.ui.viewinterop.AndroidView(factory={ctx->
                            val config=android.content.res.Configuration(ctx.resources.configuration).apply{
                                uiMode=(uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or
                                    if(t.endsWith("DARK"))android.content.res.Configuration.UI_MODE_NIGHT_YES else android.content.res.Configuration.UI_MODE_NIGHT_NO
                            }
                            com.hewei.hukori.screenshot.selection.HukoriSelectionView(android.view.ContextThemeWrapper(ctx.createConfigurationContext(config),com.hewei.hukori.screenshot.R.style.HukoriScreenshotTheme))
                                .also{selection=it;it.haptics=false;it.needDoubleCheck=true;it.edgeBackEnabled=false}
                        },modifier=Modifier.fillMaxSize())
                    }
                    ui {
                        val view=selection!!;val now=SystemClock.uptimeMillis()
                        for((i,action) in listOf(android.view.MotionEvent.ACTION_DOWN,android.view.MotionEvent.ACTION_MOVE,android.view.MotionEvent.ACTION_UP).withIndex()) {
                            val e=android.view.MotionEvent.obtain(now,now+i*100L,action,view.width*(if(i==0).25f else .75f),view.height*(if(i==0).25f else .60f),0)
                            .apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                            view.dispatchTouchEvent(e);e.recycle()
                        }
                    }
                    SystemClock.sleep(400)
                    val selectionActions = listOf(
                        com.hewei.hukori.screenshot.R.id.cancelSelect,
                        com.hewei.hukori.screenshot.R.id.checkSelect,
                    )
                    ui {
                        val toolbar = checkNotNull(selection!!.findViewById<android.view.ViewGroup>(com.hewei.hukori.screenshot.R.id.functionLL))
                        val controls = selectionActions.map { checkNotNull(toolbar.findViewById<View>(it)) }
                        val actionRow = controls.first().parent as android.view.ViewGroup
                        check(controls.all { it.parent === actionRow } && actionRow.childCount == controls.size) {
                            "Selection toolbar actions changed. Review touch and press coverage."
                        }
                        for (button in controls) {
                            check(button.isShown && button.width/density>=47.5f && button.height/density>=47.5f){"Undersized selection action: ${button.width} x ${button.height}"}
                            check(!button.contentDescription.isNullOrBlank())
                        }
                    }
                    for(id in selectionActions) {
                        val position=IntArray(2)
                        lateinit var button:View
                        ui {
                            button=selection!!.findViewById(id)
                            val outline=android.graphics.Outline()
                            button.outlineProvider.getOutline(button,outline)
                            check(button.clipToOutline && abs(outline.radius/density-16f)<.5f){"Screenshot action has no 16dp press clip"}
                            button.getLocationOnScreen(position)
                        }
                        val before=checkNotNull(runner.uiAutomation.takeScreenshot())
                        val beforeFile="${serial++}-screenshot-button-$id-before-$theme-$fontScale.png"
                        File(dir,beforeFile).outputStream().use{before.compress(Bitmap.CompressFormat.PNG,100,it)}
                        val now=SystemClock.uptimeMillis()
                        fun event(action:Int)=android.view.MotionEvent.obtain(now,SystemClock.uptimeMillis(),action,position[0]+button.width/2f,position[1]+button.height/2f,0)
                            .apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                        try {
                            val down=event(android.view.MotionEvent.ACTION_DOWN)
                            try{check(runner.uiAutomation.injectInputEvent(down,true))}finally{down.recycle()}
                            SystemClock.sleep(350)
                            val pressed=checkNotNull(runner.uiAutomation.takeScreenshot())
                            fun delta(x:Float,y:Float):Int {
                                val sx=position[0]+(x*density).toInt();val sy=position[1]+(y*density).toInt()
                                val a=before.getPixel(sx,sy);val b=pressed.getPixel(sx,sy)
                                return maxOf(abs(android.graphics.Color.red(a)-android.graphics.Color.red(b)),abs(android.graphics.Color.green(a)-android.graphics.Color.green(b)),abs(android.graphics.Color.blue(a)-android.graphics.Color.blue(b)))
                            }
                            val corner=delta(1f,1f);val inner=delta(4f,24f)
                            // Native API33 ripple feathers its edge. A single 4dp edge
                            // sample cannot stand for the whole pressed interior; sample
                            // the area and keep the original edge diagnostic unchanged.
                            val samples = listOf(.2f, .35f, .5f, .65f, .8f).flatMap { x ->
                                listOf(.2f, .35f, .5f, .65f, .8f).map { y ->
                                    delta(button.width / density * x, button.height / density * y)
                                }
                            }
                            val changed = samples.count { it >= 3 }
                            ui {
                                check(button.isPressed) { "Screenshot action did not receive native down" }
                                File(dir, "screenshot-buttons.jsonl").appendText(JSONObject().put("id", id)
                                    .put("pressed", button.isPressed).put("foreground", button.foreground?.javaClass?.name)
                                    .put("cornerDelta", corner).put("innerDelta", inner)
                                    .put("interiorSamples", JSONArray(samples)).put("changedSamples", changed).toString() + "\n")
                            }
                            val file="${serial++}-screenshot-button-$id-pressed-$theme-$fontScale.png"
                            File(dir,file).outputStream().use{pressed.compress(Bitmap.CompressFormat.PNG,100,it)};pressed.recycle()
                            check(corner<=2 && changed>=12){"Screenshot action press shape $id: corner=$corner edge=$inner changed=$changed/25"}
                            report.put(JSONObject().put("id","screenshot-button-$id").put("theme",theme).put("fontScale",fontScale)
                                .put("before",beforeFile).put("screenshot",file).put("cornerDelta",corner).put("innerDelta",inner)
                                .put("changedSamples", changed).put("interiorSamples", JSONArray(samples)).put("status","native 16dp outline and actual press pixels passed"))
                        } finally {
                            val cancel=event(android.view.MotionEvent.ACTION_CANCEL)
                            try{runner.uiAutomation.injectInputEvent(cancel,true)}finally{cancel.recycle();before.recycle()}
                            SystemClock.sleep(350)
                        }
                    }
                    val image=capture("screenshot-selection-view")
                    report.put(JSONObject().put("id","screenshot-selection-view").put("theme",theme).put("fontScale",fontScale).put("screenshots",JSONArray(listOf(image))).put("status","owned Android View; selection gesture; labelled 48dp actions"))
                    report.writeResult()
                    ui{selection!!.clear()}
                    note("runtime selection icons, picker placement and screenshot toolbar passed $theme $fontScale")
                    }
                    checkRuntime()
                }
                if(includes("sessions")) {
                    fun checkSessions() {
                    val fixture=ScriptNode(provider=DialogCapabilities.provider(DialogKind.INPUT),configuration=DialogCapabilities.config(
                        DialogSpec(kind=DialogKind.INPUT,fields=listOf(DialogField("answer",editorId="field",kind=DialogFieldKind.SINGLE,
                            options=listOf(DialogItem("first",title="选项 A",editorId="option")))))))
                    fun checkOpeningRetirement() = runBlocking {
                        val parentBefore = repo.edits.obtain(ruleId).working.value
                        val acquired = CompletableDeferred<Unit>()
                        val release = CompletableDeferred<Unit>()
                        lateinit var pending: NodeEditSession
                        var presented = false
                        val opening = launch {
                            openEditorDraft(acquire = {
                                repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=fixture),InsertionTarget(CapabilityKind.ACTION)).also {
                                    pending = it
                                    acquired.complete(Unit)
                                    release.await()
                                }
                            }, discard = { it.discard() }) { presented = true; true }
                        }
                        acquired.await()
                        opening.cancel()
                        release.complete(Unit)
                        opening.join()
                        check(!presented && pending.closed && repo.edits.nodeEdit(pending.key) == null && repo.edits.find(pending.key) == null)
                        check(repo.edits.obtain(ruleId).working.value == parentBefore)
                        val problem = IllegalStateException("owned UI fixture: preparation failed")
                        val result = runCatching {
                            openEditorDraft(acquire = {
                                repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=fixture),InsertionTarget(CapabilityKind.ACTION)).also { pending = it }
                            }, discard = { it.discard() }) { throw problem }
                        }
                        check(result.exceptionOrNull() === problem && pending.closed && repo.edits.nodeEdit(pending.key) == null)
                        check(repo.edits.obtain(ruleId).working.value == parentBefore)
                        report.put(JSONObject().put("id","editor-draft-opening").put("theme",theme).put("fontScale",fontScale)
                            .put("status","cancelled acquisition and failed preparation retire real owned child sessions; parent unchanged; no capability executed"))
                        report.writeResult()
                    }
                    checkOpeningRetirement()
                    // A changing top route must update interaction ownership without forcing
                    // unrelated retained content through composition on every push and pop.
                    var navigationTop by mutableStateOf<Route>(Route.Home)
                    val retainedCompositions = IntArray(1)
                    val retainedEntryCompositions = IntArray(1)
                    var homeActive: Boolean? = null
                    present("navigation-local-invalidation") {
                        NavigationInteractionHost(navigationTop) {
                            Column {
                                RetainedNavigationProbe(retainedCompositions)
                                EntryInteraction(Route.Home) {
                                    RetainedNavigationProbe(retainedEntryCompositions)
                                    val active = LocalEntryActive.current
                                    SideEffect { homeActive = active }
                                    Text("Owned route", Modifier.testTag("navigation_owned_route"))
                                }
                            }
                        }
                    }
                    await("Initial navigation ownership missing") { homeActive == true }
                    val compositionsBefore = retainedCompositions[0]
                    val entryCompositionsBefore = retainedEntryCompositions[0]
                    ui { navigationTop = Route.Theme }
                    await("Covered route retained interaction ownership") { homeActive == false }
                    check(retainedCompositions[0] == compositionsBefore) {
                        "Top route invalidated unrelated retained content"
                    }
                    check(retainedEntryCompositions[0] == entryCompositionsBefore) {
                        "Covering an entry invalidated content that does not read its activity"
                    }
                    ui { navigationTop = Route.Home }
                    await("Revealed route did not regain interaction ownership") { homeActive == true }
                    check(retainedCompositions[0] == compositionsBefore) {
                        "Returning route invalidated unrelated retained content"
                    }
                    check(retainedEntryCompositions[0] == entryCompositionsBefore) {
                        "Revealing an entry invalidated content that does not read its activity"
                    }
                    report.put(JSONObject().put("id", "navigation-local-invalidation").put("theme", theme)
                        .put("fontScale", fontScale).put("retainedCompositions", compositionsBefore)
                        .put("retainedEntryCompositions", entryCompositionsBefore)
                        .put("status", "push/pop updates route and entry ownership without recomposing unrelated retained subtrees"))
                    report.writeResult()
                    val edit=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=fixture),InsertionTarget(CapabilityKind.ACTION));current=edit
                    var currentRoute:Route?=null
                    present("nested-options") {
                        val stack=rememberNavBackStack<Route>(Route.CapabilityInstance(edit.key,edit.id,edit.kind))
                        SideEffect{currentRoute=stack.lastOrNull() as? Route}
                        NavigationInteractionHost(stack.lastOrNull()) {
                            NavDisplay(stack,onBack={stack.removeLastOrNull()}) {
                                visibleEntry<Route.CapabilityInstance>{NodeConfigurationPage(vm,edit,{}, {},{stack.add(it)})}
                                visibleEntry<Route.NodeCollection>{r->NodeCollectionPage(vm,r,{stack.removeLastOrNull()},{stack.add(it)})}
                            }
                        }
                    }
                    click("collection_link_fields");await("Fields manager missing"){find("collection_save")!=null}
                    val fields=repo.edits.obtainNode((currentRoute as Route.NodeCollection).editKey)!!
                    val fieldsBaseline=fields.value
                    click("collection_edit_field");await("Field item missing"){find("collection_item_save")!=null}
                    click("collection_link_fields/field/options");await("Options manager missing"){find("collection_save")!=null}
                    click("collection_copy_option")
                    clickDescription("重命名分组");editText("名称","登录选项");clickText("确定")
                    record("nested-options-managed")
                    click("collection_save");await("Options save did not return"){find("collection_item_save")!=null}
                    check(fields.value==fieldsBaseline){"Nested option escaped field confirmation"}
                    ui{activity!!.onBackPressedDispatcher.onBackPressed()};click("node_discard_confirm")
                    await("Field cancel did not return"){find("collection_save")!=null}
                    check(fields.value==fieldsBaseline){"Field cancel retained nested options or name"}
                    ui{activity!!.onBackPressedDispatcher.onBackPressed()}
                    await("Clean manager did not close"){find("collection_link_fields")!=null}
                    check(edit.value==edit.original)
                    runBlocking{edit.discard()};current=null

                    val expression=HookExpression("1 + 2","answer",editorId="expression")
                    val hookParent=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(spec=TriggerSpec(hook=HookSpec(expressions=listOf(expression))))),InsertionTarget(CapabilityKind.TRIGGER));current=hookParent
                    val hookManager=repo.edits.beginNode(hookParent.key,hookParent.value,collectionAddress="hookExpressions")
                    var hookClosed by mutableStateOf(false)
                    present("expressions-manager") {
                        val stack=rememberNavBackStack<Route>(Route.NodeCollection(hookManager.key,"hookExpressions"))
                        NavigationInteractionHost(stack.lastOrNull()) {NavDisplay(stack,onBack={}) {
                            visibleEntry<Route.NodeCollection>{r->NodeCollectionPage(vm,r,{if(stack.size>1)stack.removeLastOrNull()else hookClosed=true},{stack.add(it)})}
                        }}
                    }
                    click("collection_copy_expression")
                    val expressionCopy=hookManager.value.trigger!!.spec.hook!!.expressions.last()
                    click("collection_edit_${expressionCopy.editorId}");await("Expression item missing"){find("collection_item_save")!=null}
                    editText("编辑名称","计算结果")
                    click("collection_item_save");await("Expression manager missing"){find("collection_save")!=null}
                    check(hookParent.value==hookParent.original)
                    click("collection_save");await("Expression confirm missing"){hookClosed}
                    val changed=hookParent.value.trigger!!.spec.hook!!.expressions
                    check(changed.size==2 && changed.last().editor.name=="计算结果" && changed.last().contextKey=="answer" && changed.last().expressionMVEL=="1 + 2")
                    runBlocking{hookParent.discard()};current=null

                    val parameter=ParameterField("answer","运行时名称",defaultValue=JsonPrimitive("原内容"),editorId="parameter")
                    val component=CapabilityDefinition(id="owned-parameter-$t-$scale",name="参数测试",parameters=listOf(parameter))
                    var saved:CapabilityDefinition?=null
                    present("parameter-manager") {ParameterManagementPage(vm,component,{}, {baseline,next->saved=next.applyTo(component,baseline)})}
                    click("collection_add");await("Parameter item missing"){find("parameter_item_save")!=null}
                    editText("编辑名称","放弃的新参数")
                    ui{activity!!.onBackPressedDispatcher.onBackPressed()};click("node_discard_confirm")
                    await("Parameter cancel did not return"){find("collection_save")!=null}
                    click("collection_copy_parameter")
                    val parameterBeforeRotation=activity
                    ui{activity!!.recreate()};await("Parameter rotation missing"){activity!==parameterBeforeRotation && find("collection_save")!=null}
                    record("parameter-copy-rotation")
                    click("collection_save")
                    await("Parameter save missing"){saved!=null}
                    check(saved!!.parameters.size==2 && saved!!.parameters.first()==parameter)
                    check(saved!!.parameters.last().label==parameter.label && saved!!.parameters.last().defaultValue==parameter.defaultValue)

                    val actionRule=base.copy(id="$ruleId-actions-$t-$scale",actions=listOf(ScriptNode(id="a",source="1"),ScriptNode(id="b",source="2")))
                    val actions=repo.edits.open(actionRule.id,actionRule,false)
                    var showing by mutableStateOf(true)
                    present("action-manager") {if(showing)ActionOrderPage(vm,actions.key,{showing=false})else Text("已返回父指令")}
                    click("collection_copy_a")
                    check(actions.working.value.actions==actionRule.actions){"Action copy published early"}
                    val beforeRotation=activity
                    ui{activity!!.recreate()};await("Manager rotation missing"){activity!==beforeRotation && find("collection_save")!=null}
                    record("action-manager-rotation")
                    click("collection_save");await("Manager save did not leave"){!showing}
                    check(actions.working.value.actions.size==3){"Action draft lost across rotation"}
                    ui{showing=true};await("Action manager reopening failed"){find("collection_delete_a")!=null}
                    click("collection_delete_a")
                    ui{activity!!.onBackPressedDispatcher.onBackPressed()};click("node_discard_confirm")
                    await("Manager cancel did not leave"){!showing}
                    check(actions.working.value.actions.size==3 && actions.working.value.actions.first().id=="a")
                    runBlocking{actions.discard()}
                    note("nested-options, expressions, parameters and action-manager save/cancel/rotation passed $theme $fontScale")
                    }
                    checkSessions()
                }
                if(includes("themecancel")) {
                    fun checkThemecancel() {
                    var value by mutableIntStateOf(50);var saves=0
                    present("theme-number-cancel") {IntegerSliderPreference(title="主题数字取消",value=value,range=0..100,unit="%",
                        tag="cancel_theme",preview={},save={value=it;saves++})}
                    click("cancel_theme_setting")
                    ui {check(find("cancel_theme_input")!!.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("75")))}
                    SystemClock.sleep(200)
                    var stale:(()->Boolean)?=null
                    ui {
                        stale=retainedButtonClick(find("cancel_theme_confirm")!!)
                        find("cancel_theme_cancel")!!.config[SemanticsActions.OnClick].action!!.invoke()
                        stale!!.invoke()
                    }
                    check(value==50 && saves==0){"Same-frame theme cancellation accepted a late confirmation"}
                    SystemClock.sleep(500);click("cancel_theme_setting");ui {stale!!.invoke()};check(saves==0)
                    click("cancel_theme_confirm");check(saves==1 && value==50)
                    report.put(JSONObject().put("id","theme-number-cancel").put("theme",theme).put("fontScale",fontScale)
                        .put("status","same-frame cancellation and reopened stale confirmation rejected"))
                    }
                    checkThemecancel()
                }
                if(includes("popupcancel")) {
                    fun checkPopupcancel() {
                    var shown by mutableStateOf(true);var saves=0;var discards=0;var closes=0
                    present("unsaved-cancel-owner") {UnsavedEditDialog(shown,{shown=false;closes++},{saves++},{discards++})}
                    var oldSave:(()->Boolean)?=null;var oldDiscard:(()->Boolean)?=null
                    ui {
                        oldSave=retainedButtonClick(clickableLabel("保存").node)
                        oldDiscard=retainedButtonClick(clickableLabel("放弃").node)
                        clickableLabel("继续编辑").node.config[SemanticsActions.OnClick].action!!.invoke()
                        oldSave!!.invoke();oldDiscard!!.invoke()
                    }
                    check(saves==0 && discards==0 && closes==1){"Continue editing accepted a stale save/discard"}
                    SystemClock.sleep(500);ui {shown=true};SystemClock.sleep(500)
                    ui {oldSave!!.invoke();oldDiscard!!.invoke()};check(saves==0 && discards==0)
                    clickText("保存");check(saves==1 && discards==0 && closes==2)
                    report.put(JSONObject().put("id","unsaved-cancel-owner").put("theme",theme).put("fontScale",fontScale)
                        .put("status","same-frame cancellation and reopened callbacks rejected; new save once"))
                    }
                    checkPopupcancel()
                }
                if(includes("specialinputexit")) {
                    fun checkSpecialinputexit() {
                    val edit=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.TRIGGER,
                        trigger=TriggerInstance(spec=TriggerSpec(hook=HookSpec(className="before")))),InsertionTarget(CapabilityKind.TRIGGER))
                    var accepting=true
                    present("hook-input-owner") {HookEditorPage(vm,edit.key,{},triggerId=edit.id,acceptsInput={accepting},open={})}
                    var oldInput:((AnnotatedString)->Boolean)?=null
                    ui {
                        fun descend(n:SemanticsNode):List<SemanticsNode> = listOf(n)+n.children.flatMap(::descend)
                        oldInput=descend(fieldLabel("类名")).first{it.config.contains(SemanticsActions.SetText)}.config[SemanticsActions.SetText].action
                        val before=edit.child.working.value
                        accepting=false;oldInput!!.invoke(AnnotatedString("late"))
                        check(edit.child.working.value==before){"Hook form ignored the synchronous editor owner"}
                        val guarded=RuleDraft(edit.child,mutableStateOf(before)){accepting}
                        guarded.update(before.copy(name="late flow edit"))
                        check(edit.child.working.value==before){"Flow node row bypassed the editor owner"}
                        accepting=true;oldInput!!.invoke(AnnotatedString("accepted"))
                        check(edit.value.trigger!!.spec.hook!!.className=="accepted")
                    }
                    present("hook-input-disposed"){Text("编辑器已退出")}
                    ui {oldInput!!.invoke(AnnotatedString("disposed"));check(edit.value.trigger!!.spec.hook!!.className=="accepted")}
                    runBlocking{edit.discard()}
                    report.put(JSONObject().put("id","special-input-owner").put("theme",theme).put("fontScale",fontScale)
                        .put("status","Hook editor and flow rule draft reject finishing/disposed callbacks; no Hook execution"))
                    }
                    checkSpecialinputexit()
                }
                if(includes("nodeinputexit")) {
                    fun checkNodeinputexit() {
                    val before=parent.working.value
                    for(save in listOf(false,true)) {
                        val node=ScriptNode(provider=DeviceInteractions.WRITE,configuration=mapOf("text" to JsonPrimitive("before")))
                        val edit=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=node),InsertionTarget(CapabilityKind.ACTION))
                        var finished=0
                        present("node-input-exit-$save") {NodeConfigurationSheet(vm,edit){finished++}}
                        var oldInput:((AnnotatedString)->Boolean)?=null
                        ui {
                            fun descend(n:SemanticsNode):List<SemanticsNode> = listOf(n)+n.children.flatMap(::descend)
                            val input=descend(fieldLabel("文字")).first{it.config.contains(SemanticsActions.SetText)}
                            oldInput=input.config[SemanticsActions.SetText].action
                            val snapshot=edit.child.working.value
                            find(if(save)"node_config_save" else "node_config_cancel")!!.config[SemanticsActions.OnClick].action!!.invoke()
                            oldInput!!.invoke(AnnotatedString("late"))
                            check(edit.child.working.value==snapshot){"Finishing node accepted same-frame late input"}
                        }
                        await("Input exit did not finish"){edit.closed && finished==1}
                        if(save)check(parent.working.value.actions.last().configuration["text"]==JsonPrimitive("before"))
                        else check(parent.working.value==before)
                        present("node-input-disposed-$save"){Text("编辑已结束")}
                        ui {oldInput!!.invoke(AnnotatedString("disposed"));parent.update(before)}
                    }
                    report.put(JSONObject().put("id","node-input-exit").put("theme",theme).put("fontScale",fontScale)
                        .put("status","late input after confirm/cancel/disposal rejected; only original draft applied"))
                    }
                    checkNodeinputexit()
                }
                if(includes("menuselection")) {
                    fun checkMenuselection() {
                    val tile=base.copy(id="$ruleId-menu-$t-$scale",name="菜单切换核查",automatic=false,pinned=false,group="")
                    val previousLayout=repo.directLayout.value
                    repo.save(tile)
                    try {
                        ui {repo.directLayout.value=previousLayout.copy(group="全部")}
                        var navigations=0
                        present("menu-selection-owner") {CommandGrid(vm,true,{navigations++})}
                        longClick("command_tile_${tile.id}")
                        var staleEdit:(()->Boolean)?=null
                        var selectAction:(()->Boolean)?=null
                        ui {staleEdit=retainedClick(clickableLabel("编辑").node)
                            selectAction=clickableLabel("选择").node.config[SemanticsActions.OnClick].action}
                        // Outgoing rows must leave the interaction tree immediately.
                        // Track the native visual host separately from cleared row semantics.
                        val hostTag = if (find("command_glass_popup") != null) "command_glass_popup" else "command_ordinary_popup"
                        capture("menu-selection-open")
                        val frames=drawFrames("menu-selection-exit",mutate={selectAction!!.invoke();selectAction!!.invoke()},
                            probe={JSONObject().put("host",find(hostTag)!=null).put("interactiveRows",find("command_popup")!=null)})
                        check(frames.drop(1).any {it.getBoolean("host")} && !frames.last().getBoolean("host")) {
                            "Changing selection mode cut off or retained the native menu host"
                        }
                        check(frames.drop(1).none {it.getBoolean("interactiveRows")}) {
                            "Closing menu retained interactive row semantics"
                        }
                        capture("menu-selection-closed")
                        ui {staleEdit!!.invoke()};check(navigations==0)
                        longClick("command_tile_${tile.id}");record("menu-in-selection",false)
                        ui {val action=clickableLabel("编辑").node.config[SemanticsActions.OnClick].action!!;action();action()}
                        await("Selected card edit did not navigate once"){navigations==1}
                        report.put(JSONObject().put("id","menu-selection-owner").put("theme",theme).put("fontScale",fontScale)
                            .put("frames",JSONArray(frames)).put("status","selection change preserves exit; obsolete/duplicate callbacks rejected; reopen in selection"))
                    } finally {repo.deleteRules(setOf(tile.id));ui {repo.directLayout.value=previousLayout}}
                    }
                    checkMenuselection()
                }
                if(includes("addmenu")) {
                    fun checkAddmenu() {
                    var created=0
                    present("add-menu-exit") {CommandGrid(vm,true,{created++})}
                    clickDescription("添加指令")
                    var stale:(()->Boolean)?=null
                    ui {stale=retainedClick(clickableLabel("新建").node)}
                    ui {
                        val close = nodes().map { it.node }.last { it.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }.contains("关闭新增菜单") }
                        generateSequence(close) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                            .config[SemanticsActions.OnClick].action!!.invoke()
                        stale!!.invoke()
                        check(created==0) { "Same-frame add-menu cancellation navigated" }
                    }
                    await("Closed add menu retained an interactive create action") {
                        nodes().none { it.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { text -> text.text=="新建" } }
                    }
                    SystemClock.sleep(350);ui {stale!!.invoke()};check(created==0){"Closed add menu navigated"}
                    clickDescription("添加指令");ui {stale!!.invoke()};check(created==0){"Old add menu callback navigated after reopen"}
                    ui {val current=clickableLabel("新建").node.config[SemanticsActions.OnClick].action!!;current();current()}
                    check(created==1){"Add menu navigation must happen once"}
                    report.put(JSONObject().put("id","add-menu-exit").put("theme",theme).put("fontScale",fontScale)
                        .put("status","same-frame cancellation rejects old action; detached action unavailable; reopen/current selection navigates once"))
                    }
                    checkAddmenu()
                }
                if(includes("asyncdialogs")) {
                    fun checkAsyncdialogs() {
                    var showing by mutableStateOf(true)
                    var writes=0
                    var closes=0
                    present("variable-async-lifecycle") {VariableDialog("自有变量",VariableValue("原始"),{showing=false;closes++},showing){_,_->writes++}}
                    var stale:(()->Boolean)?=null
                    ui {stale=retainedClick(clickableLabel("保存").node)}
                    clickText("取消");ui {stale!!.invoke()};SystemClock.sleep(200)
                    check(writes==0 && closes==1){"Cancelled variable accepted old save"}
                    ui {showing=true};await("Variable did not reopen"){texts().any{it=="编辑变量"}}
                    ui {stale!!.invoke()};check(writes==0)
                    ui {val save=clickableLabel("保存").node.config[SemanticsActions.OnClick].action!!;save();save()}
                    await("Variable save did not finish"){writes==1 && closes==2}
                    var dictionaryWrites=0
                    val seed=VariableValue(type=VariableType.DICTIONARY,dictionary=DictionaryValues.encode(mapOf("自有条目" to "原始")))
                    present("dictionary-async-lifecycle") {DictionaryManagerPage(vm,ruleId,"自有字典",false,seed,{dictionaryWrites++},{})}
                    clickText("自有条目");ui {stale=retainedClick(clickableLabel("保存").node)}
                    clickText("取消");ui {stale!!.invoke()};SystemClock.sleep(200);check(dictionaryWrites==0)
                    clickText("自有条目");ui {stale!!.invoke()};check(dictionaryWrites==0)
                    ui {val save=clickableLabel("保存").node.config[SemanticsActions.OnClick].action!!;save();save()}
                    await("Dictionary save did not finish"){dictionaryWrites==1}
                    clickDescription("删除自有条目");ui {stale=retainedClick(clickableLabel("删除").node)}
                    clickText("取消");ui {stale!!.invoke()};SystemClock.sleep(200);check(dictionaryWrites==1)
                    report.put(JSONObject().put("id","async-dialog-cancel-and-duplicate").put("theme",theme).put("fontScale",fontScale)
                        .put("status","variable/dictionary cancelled and obsolete callbacks rejected; active save once; delete cancellation preserved"))
                    }
                    checkAsyncdialogs()
                }
                if(includes("remainingroutes")) {
                    fun checkRemainingroutes() {
                    fun awaitStableContent(id: String) {
                        var previous: List<Triple<Int, androidx.compose.ui.geometry.Rect, String>>? = null
                        var stableSince = SystemClock.uptimeMillis()
                        await("Route content did not settle $id") {
                            val current = nodes().map { it.node }.map {
                                Triple(it.id, it.boundsInWindow,
                                    it.config.getOrElse(SemanticsProperties.Text) { emptyList() }.joinToString { text -> text.text })
                            }
                            val now = SystemClock.uptimeMillis()
                            if (current != previous) { previous = current; stableSince = now }
                            now - stableSince >= 600
                        }
                    }
                    val pickerProviders=listOf(ScreenshotAction.PROVIDER,DeviceInteractions.MEDIA,StateConditions.APP,SensorCapabilities.control(SensorCapabilities.Sensor.APP)) + SystemStateCapabilities.applications
                    val pickerCases=mutableListOf<Triple<String,NodeFragment,String>>()
                    for(provider in pickerProviders) {
                        val definition=BuiltinCapabilities.definitions.first { it.script?.provider==provider }
                        val values=if(provider==ScreenshotAction.PROVIDER) ScreenshotAction.configuration(ScreenshotSpec(application="com.hewei.hukori.target"))
                            else mapOf("packageName" to JsonPrimitive("com.hewei.hukori.target"))
                        val tag=if(provider==ScreenshotAction.PROVIDER)"screenshot_application_save" else "sensor_application_save"
                        pickerCases+=Triple("$provider-native",NodeFragment(definition.kind,node=ScriptNode(provider=provider,configuration=values)),tag)
                        pickerCases+=Triple("$provider-component",NodeFragment(definition.kind,node=ScriptNode(component=CapabilityRef(definition.id,definition.version,values))),tag)
                    }
                    pickerCases+=Triple("application-trigger",NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(spec=TriggerSpec(provider=ApplicationTriggers.ACTIVITY))),"application_picker_save")
                    for((label,fragment,tag) in pickerCases) {
                        val picker=repo.edits.beginNode(ruleId,fragment,InsertionTarget(fragment.kind))
                        var backs=0
                        try {
                            present("picker-$label") {ApplicationPickerPage(vm,picker.key,{backs++})}
                            await("Picker missing $label"){find(tag)!=null}
                            await("Application list did not load $label") {
                                if (label == "application-trigger") find("application_list_ready") != null
                                else nodes().any { (_, node) ->
                                    node.config.contains(SemanticsProperties.Role) &&
                                        node.config[SemanticsProperties.Role] == androidx.compose.ui.semantics.Role.RadioButton
                                } || texts().any { it == "没有匹配的应用" || it.contains("应用列表不可用") }
                            }
                            awaitStableContent("picker-$label")
                            record("picker-$label",false)
                            var stale:(()->Boolean)?=null
                            ui {
                                stale = retainedClick(find(tag)!!)
                                check(stale!!.invoke())
                                check(stale!!.invoke())
                            }
                            // The trigger picker retires its durable child draft before navigating back.
                            // Keep both clicks in one main-thread turn, then await that async completion.
                            await("Picker confirmation did not finish: $label") { backs > 0 }
                            ui { check(backs == 1) { "Picker must confirm/back exactly once: $label/$backs" } }
                            present("picker-ended-$label") {Text("选择器已退出")}
                            ui {
                                stale!!.invoke()
                                check(backs == 1) { "Disposed picker callback ran: $label/$backs" }
                            }
                            report.put(JSONObject().put("id", "picker-confirm-lifecycle-$label")
                                .put("theme", theme).put("fontScale", fontScale)
                                .put("sameFrameSaveCalls", 2).put("backCallbacks", backs)
                                .put("status", "async close completed once; disposed callback rejected"))
                        } finally {runBlocking {picker.discard()}}
                    }
                    val notification=NotificationSpecs.withSpec(ScriptNode(provider=SystemControls.POST),NotificationSpec(buttons=listOf(NotificationButton(id="owned-button"))))
                    val iconEdit=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=notification),InsertionTarget(CapabilityKind.ACTION))
                    try {
                        for(field in listOf("smallIcon","largeIcon","image","button:owned-button")) {
                            present("notification-icon-$field") {NotificationIconPage(vm,Route.NotificationIcon(iconEdit.key,notification.id,field),{})}
                            await("Notification icon list missing $field") {
                                find("icon_filters") != null && nodes().any { (_, node) ->
                                    node.config.getOrElse(SemanticsProperties.TestTag) { "" }.startsWith("icon_tile_")
                                }
                            }
                            awaitStableContent("notification-icon-$field")
                            record("notification-icon-$field",false)
                        }
                        check(iconEdit.value.node==notification){"Viewing notification icons changed the node"}
                    } finally {runBlocking {iconEdit.discard()}}
                    present("window-reference-ended") {WindowReferenceContent(null,{},ended=true)}
                    await("Ended reference missing"){"编辑会话已结束。" in texts()};record("window-reference-ended")
                    present("window-reference-empty") {WindowReferenceContent(RuntimeWindowState(levels=emptyList()),{})}
                    record("window-reference-empty")
                    present("window-reference-missing-session") {NodeReferencePage(vm,Route.NodeReference("owned-missing-${UUID.randomUUID()}",NodeReferenceTopic.WINDOW_TYPES),{})}
                    await("Missing reference session not reported"){texts().any {it.contains("结束") || it.contains("不存在") || it.contains("无法")}}
                    record("window-reference-missing-session")
                    }
                    checkRemainingroutes()
                }
                if(includes("filemedia")) {
                    fun checkFileMedia() {
                        val providers = listOf("system.file.changed", "system.file.write_completed", "system.media.added",
                            "system.media.deleted", "system.download.completed", "system.screenrecord.saved")
                        for (provider in providers) {
                            val definition = BuiltinCapabilities.definitions.first { it.trigger?.provider == provider }
                            val variants = when (provider) {
                                "system.file.changed" -> listOf(
                                    "directory-all" to mapOf("watchPath" to JsonPrimitive("/owned-ui-directory"), "watchKind" to JsonPrimitive("DIRECTORY"), "recursive" to JsonPrimitive(true)),
                                    "directory-flat" to mapOf("watchPath" to JsonPrimitive("/owned-ui-directory"), "watchKind" to JsonPrimitive("DIRECTORY"), "recursive" to JsonPrimitive(false)),
                                    "file-single" to mapOf("watchPath" to JsonPrimitive("/owned-ui-file"), "watchKind" to JsonPrimitive("FILE"), "changes" to JsonArray(listOf(JsonPrimitive("MODIFIED")))),
                                    "directory-empty" to mapOf("watchPath" to JsonPrimitive("/owned-ui-directory"), "watchKind" to JsonPrimitive("DIRECTORY"), "changes" to JsonArray(emptyList())))
                                "system.file.write_completed" -> listOf("FILE", "DIRECTORY").flatMap { kind ->
                                    listOf("STRICT", "MOVED_IN").map { mode ->
                                        "$kind-$mode" to mapOf("watchPath" to JsonPrimitive("/owned-ui-path"), "watchKind" to JsonPrimitive(kind),
                                            "recursive" to JsonPrimitive(kind == "DIRECTORY"), "completion" to JsonPrimitive(mode)) } }
                                "system.media.added" -> listOf("PUBLISHED", "INSERTED").flatMap { stage ->
                                    listOf(listOf("IMAGE","VIDEO","AUDIO"),listOf("AUDIO"),emptyList()).mapIndexed { i, types ->
                                        "$stage-$i" to mapOf("addition" to JsonPrimitive(stage), "types" to JsonArray(types.map(::JsonPrimitive))) } }
                                "system.media.deleted" -> listOf("PERMANENT", "TRASHED", "BOTH").flatMap { mode ->
                                    listOf(listOf("IMAGE","VIDEO","AUDIO"),listOf("VIDEO"),emptyList()).mapIndexed { i, types ->
                                        "$mode-$i" to mapOf("deletion" to JsonPrimitive(mode), "types" to JsonArray(types.map(::JsonPrimitive))) } }
                                "system.download.completed" -> listOf("SUCCESS", "FAILURE", "BOTH").map { result ->
                                    result to mapOf("result" to JsonPrimitive(result)) }
                                else -> listOf("saved" to emptyMap())
                            }
                            for ((state, values) in variants) {
                                val spec = requireNotNull(definition.trigger).copy(configuration = values)
                                val trigger = TriggerInstance(spec = spec)
                                val before = parent.working.value
                                openNode("filemedia-$provider-$state-native", NodeFragment(CapabilityKind.TRIGGER, trigger = trigger))
                                val edit = checkNotNull(current)
                                expandSections()
                                record("filemedia-$provider-$state-native")
                                if (provider.startsWith("system.file.")) {
                                    top()
                                    val recursiveVisible = "包含子目录" in texts()
                                    check(recursiveVisible == (values["watchKind"] == JsonPrimitive("DIRECTORY"))) { "Directory-only field visibility differs from selected watch kind" }
                                }
                                check(edit.value == edit.original) { "Rendering file/media state altered its draft" }
                                runBlocking { edit.discard() }; current = null
                                check(parent.working.value == before) { "Cancel published file/media fixture" }
                            }
                            // Built-in references have no parameters: arbitrary ref.arguments do not
                            // configure them. Drive the real control to materialize a private native draft.
                            val before = parent.working.value
                            val reference = TriggerInstance(component = CapabilityRef(definition.id, definition.version))
                            openNode("filemedia-$provider-reference", NodeFragment(CapabilityKind.TRIGGER, trigger = reference))
                            val child = checkNotNull(current)
                            expandSections()
                            record("filemedia-$provider-reference")
                            check(child.value == child.original)
                            when (provider) {
                                "system.file.changed", "system.file.write_completed" -> {
                                    top()
                                    editText("监听路径", "/owned-ui-reference")
                                    clickText("监听对象"); clickText("文件")
                                    await("File reference still displays recursive control") { "包含子目录" !in texts() }
                                    check(child.value.trigger?.spec?.configuration?.get("watchKind") == JsonPrimitive("FILE"))
                                }
                                "system.media.added" -> {
                                    clickText("触发时机"); clickText("记录插入")
                                    check(child.value.trigger?.spec?.configuration?.get("addition") == JsonPrimitive("INSERTED"))
                                }
                                "system.media.deleted" -> {
                                    clickText("删除方式"); clickText("两者")
                                    check(child.value.trigger?.spec?.configuration?.get("deletion") == JsonPrimitive("BOTH"))
                                }
                                "system.download.completed" -> {
                                    clickText("任务结果"); clickText("失败")
                                    check(child.value.trigger?.spec?.configuration?.get("result") == JsonPrimitive("FAILURE"))
                                }
                            }
                            if (provider != "system.screenrecord.saved") {
                                check(child.value.component == null) { "Edited built-in reference did not become a private native spec" }
                                record("filemedia-$provider-reference-edited")
                            }
                            runBlocking { child.discard() }; current = null
                            check(parent.working.value == before) { "Cancelled reference edits escaped into parent" }
                        }
                    }
                    checkFileMedia()
                }
                if(includes("selectoropening")) {
                    fun checkSelectorOpening() {
                        val parentBefore=parent.working.value
                        val definitions=listOf(
                            requireNotNull(SystemStateCapabilities.definition(SystemStateCapabilities.CONNECT)),
                            requireNotNull(SystemStateCapabilities.definition(SystemStateCapabilities.FOCUS))) + ApplicationTriggers.definitions
                        for(definition in definitions) for(component in listOf(false,true)) {
                            val provider=definition.script?.provider ?: requireNotNull(definition.trigger).provider
                            val mode=if(component)"component" else "native"
                            val fragment=if(definition.kind==CapabilityKind.TRIGGER)
                                NodeFragment(definition.kind,trigger=if(component)TriggerInstance(component=CapabilityRef(definition.id,definition.version)) else TriggerInstance(spec=requireNotNull(definition.trigger)))
                                else NodeFragment(definition.kind,node=if(component)ScriptNode(component=CapabilityRef(definition.id,definition.version)) else requireNotNull(definition.script))
                            val edit=repo.edits.beginNode(ruleId,fragment,InsertionTarget(fragment.kind));val before=edit.value
                            var entryActive by mutableStateOf(true);var contentActive by mutableStateOf(true)
                            var accepts by mutableStateOf(true);var displayed by mutableStateOf(true)
                            var observed by mutableStateOf("")
                            val stack=mutableListOf<NavKey>(Route.Home,Route.CapabilityInstance(edit.key,edit.id,definition.kind))
                            val sheetKey=edit.key.takeIf {nodePresentation(fragment,if(component)definition else null)==NodePresentation.SHEET}
                            var opens=0
                            val navigationAttempts=JSONArray()
                            try {
                                present("selector-opening-$provider-$mode") {
                                    CompositionLocalProvider(LocalEntryActive provides entryActive,LocalHukoriContentActive provides contentActive,
                                        LocalOpenApplicationPicker provides {key->
                                            val allowed=canOpenNodeApplicationPicker(key,sheetKey,stack)
                                            navigationAttempts.put(JSONObject().put("key",key).put("allowed",allowed)
                                                .put("stackBefore",stack.toString()).put("sheetKey",sheetKey))
                                            if(allowed) {stack.add(Route.ApplicationPicker(key));opens++}
                                        }) {
                                        if(displayed) {
                                            // Read the gate in composition; SideEffect alone does not
                                            // subscribe this fixture to a state read inside the effect.
                                            val compositionGate = "$entryActive/$contentActive/$accepts"
                                            SideEffect {observed=compositionGate}
                                            Box(Modifier.verticalScroll(rememberScrollState())) {NodeConfigurationContent(vm,edit,acceptsInput={accepts})}
                                        } else Text("选择入口已退出")
                                    }
                                }
                                val label=if(provider==SystemStateCapabilities.CONNECT)"已保存的 WiFi" else if(definition.kind==CapabilityKind.TRIGGER)"监听应用" else "选择应用"
                                await("Selector entry missing $provider/$mode"){label in texts()}
                                record("selector-opening-$provider-$mode",false)
                                var stale:(()->Boolean)?=null
                                ui {stale=retainedClick(clickableLabel(label).node);accepts=false}
                                await("Selector busy composition missing"){observed=="true/true/false"}
                                ui {stale!!.invoke()};check(opens==0){"Busy editor opened selector"}
                                ui {accepts=true;entryActive=false}
                                await("Selector covered composition missing"){observed=="false/true/true"}
                                ui {stale!!.invoke()};check(opens==0){"Covered editor opened selector"}
                                ui {entryActive=true;contentActive=false}
                                await("Selector exiting composition missing"){observed=="true/false/true"}
                                ui {stale!!.invoke()};check(opens==0){"Exiting content opened selector"}
                                ui {contentActive=true}
                                await("Selector active composition missing"){observed=="true/true/true"}
                                var firstVisit: Route.ApplicationPicker?=null
                                ui {
                                    stale!!.invoke()
                                    firstVisit=stack.lastOrNull() as? Route.ApplicationPicker
                                    stale!!.invoke()
                                }
                                report.put(JSONObject().put("id","selector-opening-navigation").put("provider",provider)
                                    .put("mode",mode).put("theme",theme).put("fontScale",fontScale).put("opens",opens)
                                    .put("observed",observed).put("editClosed",edit.closed).put("editKey",edit.key)
                                    .put("stack",stack.toString()).put("attempts",navigationAttempts))
                                // Each constructed route has a fresh visit ID. Check the actual
                                // owning route and its identity across the duplicate click.
                                check(opens==1 && firstVisit?.editKey==edit.key && stack.size==3 && stack.last()===firstVisit) {
                                    "Selector duplicate navigation: opens=$opens, gate=$observed, closed=${edit.closed}, attempts=$navigationAttempts, stack=$stack"
                                }
                                ui {stack.removeAt(stack.lastIndex);stale!!.invoke()}
                                val reopened=stack.lastOrNull() as? Route.ApplicationPicker
                                check(opens==2 && reopened?.editKey==edit.key && stack.size==3 && reopened.visitId!=firstVisit?.visitId) {
                                    "Selector could not reopen with a fresh visit after return"
                                }
                                ui {stack.removeAt(stack.lastIndex);displayed=false}
                                await("Selector disposal missing"){"选择入口已退出" in texts()}
                                ui {stale!!.invoke()};check(opens==2){"Disposed selector entry navigated"}
                                check(edit.value==before && parent.working.value==parentBefore){"Opening selector changed a draft"}
                            } finally {runBlocking{edit.discard()}}
                        }
                        // Every parameterless application template must also preserve
                        // its reference on a no-op child visit and materialize only a
                        // changed child confirmation. Never publish the parent here.
                        for(definition in ApplicationTriggers.definitions) {
                            val provider=requireNotNull(definition.trigger).provider
                            val fragment=NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(
                                id="owned-app-reference",enabled=false,component=CapabilityRef(definition.id,definition.version)))
                            val edit=repo.edits.beginNode(ruleId,fragment,InsertionTarget(fragment.kind))
                            try {
                                var backs=0
                                present("reference-picker-noop-$provider") {ApplicationPickerPage(vm,edit.key,{backs++})}
                                await("Reference picker missing $provider"){find("application_picker_save")!=null}
                                click("application_picker_save")
                                check(backs==1 && edit.value==fragment){"No-op picker changed reference $provider"}
                                present("reference-picker-closed-$provider") {Text("选择器已退出")}
                                present("reference-picker-cancel-$provider") {ApplicationPickerPage(vm,edit.key,{backs++})}
                                await("Reference picker cancel entry missing $provider"){find("application_picker_save")!=null}
                                editText("手动填写包名 / 每行一个","com.hewei.hukori.owned.discarded")
                                clickDescription("添加包名")
                                check(edit.value==fragment){"Pending child edit changed reference $provider"}
                                ui {activity!!.onBackPressedDispatcher.onBackPressed()}
                                await("Reference picker discard missing $provider"){find("node_discard_confirm")!=null}
                                clickText("继续编辑")
                                check(backs==1 && edit.value==fragment){"Continue editing changed reference $provider"}
                                ui {activity!!.onBackPressedDispatcher.onBackPressed()}
                                await("Reference picker discard did not reopen $provider"){find("node_discard_confirm")!=null}
                                click("node_discard_confirm")
                                await("Reference picker cancellation did not finish $provider"){backs==2}
                                check(edit.value==fragment && parent.working.value==parentBefore){"Cancelled child modified reference or parent $provider"}
                                record("reference-picker-cancelled-$provider",false)
                                present("reference-picker-cancelled-closed-$provider") {Text("选择器已退出")}
                                present("reference-picker-edit-$provider") {ApplicationPickerPage(vm,edit.key,{backs++})}
                                await("Reference picker did not reopen $provider"){find("application_picker_save")!=null}
                                editText("手动填写包名 / 每行一个","com.hewei.hukori.owned.uifixture")
                                clickDescription("添加包名")
                                check(edit.value==fragment){"Unconfirmed selector changed node $provider"}
                                click("application_picker_save")
                                val changed=requireNotNull(edit.value.trigger)
                                check(backs==3 && changed.component==null && changed.id==fragment.trigger!!.id && !changed.enabled)
                                check(changed.spec.provider==provider && ApplicationTriggers.strings(changed.spec,"apps")==setOf("com.hewei.hukori.owned.uifixture"))
                                check(parent.working.value==parentBefore){"Child picker published parent $provider"}
                                record("reference-picker-confirmed-$provider",false)
                            } finally {runBlocking{edit.discard()}}
                            check(parent.working.value==parentBefore){"Cancelled node published its child $provider"}
                        }
                        report.put(JSONObject().put("id","selector-opening-lifecycle").put("theme",theme).put("fontScale",fontScale)
                            .put("status","actual WiFi/application/trigger arrows native and component; busy/covered/exiting/disposed callbacks rejected; duplicate once; return permits reopening; all application references preserve no-op, continue/cancel, confirm and parent-discard boundaries"))
                    }
                    checkSelectorOpening()
                }
                if(includes("systemstates")) {
                    fun checkSystemStates() {
                        val parentBefore=parent.working.value
                        for(definition in SystemStateCapabilities.definitions) {
                            val provider=definition.script!!.provider
                            val baseline=definition.parameters.associate {it.key to it.defaultValue}.toMutableMap()
                            if(provider in SystemStateCapabilities.applications)baseline["packageName"]=JsonPrimitive("com.hewei.hukori.target")
                            if(provider==SystemStateCapabilities.CONNECT) {baseline["networkId"]=JsonPrimitive("7");baseline["ssid"]=JsonPrimitive("Owned WiFi")}
                            val choices=definition.parameters.filter{it.type==ParameterType.CHOICE}.flatMap{field->field.choices.map{option->Triple(field.key,option,baseline+(field.key to JsonPrimitive(option)))}}
                            val states=choices.ifEmpty{listOf(Triple("default","default",baseline.toMap()))}
                            for((key,value,configuration) in states) for(component in listOf(false,true)) {
                                val id="systemstate-$provider-$key-$value-${if(component) "component" else "native"}"
                                val node=if(component)ScriptNode(component=CapabilityRef(definition.id,definition.version,configuration))
                                    else ScriptNode(provider=provider,configuration=configuration)
                                openNode(id,NodeFragment(definition.kind,node=node))
                                record(id)
                            }
                        }
                        current?.let{runBlocking{it.discard()}};current=null
                        val definition=requireNotNull(SystemStateCapabilities.definition(SystemStateCapabilities.CONNECT))
                        val initial=mapOf("networkId" to JsonPrimitive("7"),"ssid" to JsonPrimitive("Owned WiFi"))
                        val networks=listOf(SavedWifiNetwork(7,"Owned WiFi"),SavedWifiNetwork(8,"Owned 第二个 WiFi"))
                        for(component in listOf(false,true))for(save in listOf(false,true)) {
                            val node=if(component)ScriptNode(component=CapabilityRef(definition.id,definition.version,initial)) else ScriptNode(provider=SystemStateCapabilities.CONNECT,configuration=initial)
                            val edit=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=node),InsertionTarget(CapabilityKind.ACTION))
                            val before=edit.value;var backs=0;var displayed by mutableStateOf(true);var entryActive by mutableStateOf(true)
                            try {
                                present("wifi-picker-$component-$save") {
                                    if(displayed)CompositionLocalProvider(LocalEntryActive provides entryActive) {
                                        SavedWifiPickerPage(vm,edit,{backs++},if(component)definition.script else null,loadNetworks={networks})
                                    }
                                    else Text("WiFi 选择已退出")
                                }
                                await("Owned WiFi list missing"){find("saved_wifi_network_8")!=null}
                                record("wifi-picker-$component-$save",false)
                                click("saved_wifi_network_8");check(edit.value==before){"WiFi selection escaped confirmation"}
                                var coveredConfirm:(()->Boolean)?=null
                                ui {coveredConfirm=retainedClick(find("saved_wifi_confirm")!!);entryActive=false}
                                SystemClock.sleep(400)
                                ui {coveredConfirm!!.invoke()}
                                check(backs==0 && edit.value==before){"Covered WiFi page accepted confirmation"}
                                ui {entryActive=true};SystemClock.sleep(400)
                                record("wifi-picker-selected-$component-$save",false)
                                if(save) {
                                    var stale:(()->Boolean)?=null
                                    ui {stale=retainedClick(find("saved_wifi_confirm")!!);stale!!.invoke();stale!!.invoke()}
                                    check(backs==1){"WiFi confirm navigated repeatedly"}
                                    val values=if(component)requireNotNull(edit.value.component).arguments else requireNotNull(edit.value.node).configuration
                                    check(values["networkId"]==JsonPrimitive("8") && values["ssid"]==JsonPrimitive("Owned 第二个 WiFi"))
                                    ui {displayed=false};await("WiFi disposal missing"){"WiFi 选择已退出" in texts()}
                                    ui {stale!!.invoke()};check(backs==1){"Disposed WiFi confirm ran"}
                                } else {
                                    ui {activity!!.onBackPressedDispatcher.onBackPressed()}
                                    await("WiFi discard dialog missing"){find("node_discard_confirm")!=null}
                                    record("wifi-picker-discard-$component",false)
                                    var stale:(()->Boolean)?=null
                                    ui {stale=retainedClick(find("node_discard_confirm")!!);stale!!.invoke();stale!!.invoke()}
                                    check(backs==1 && edit.value==before){"WiFi discard changed child or navigated twice"}
                                }
                                check(parent.working.value==parentBefore){"WiFi child modified parent"}
                            } finally {runBlocking {edit.discard()}}
                        }
                        for(component in listOf(false,true)) {
                            val node=if(component)ScriptNode(component=CapabilityRef(definition.id,definition.version,initial)) else ScriptNode(provider=SystemStateCapabilities.CONNECT,configuration=initial)
                            val edit=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=node),InsertionTarget(CapabilityKind.ACTION))
                            val before=edit.value;var backs=0;var displayed by mutableStateOf(true)
                            try {
                                present("wifi-picker-disposed-$component") {
                                    if(displayed)SavedWifiPickerPage(vm,edit,{backs++},if(component)definition.script else null,loadNetworks={networks})
                                    else Text("WiFi 未确认已退出")
                                }
                                await("Owned disposable WiFi list missing"){find("saved_wifi_network_8")!=null}
                                click("saved_wifi_network_8");record("wifi-picker-disposed-$component",false)
                                var stale:(()->Boolean)?=null
                                ui {stale=retainedClick(find("saved_wifi_confirm")!!);displayed=false}
                                await("WiFi unconfirmed disposal missing"){"WiFi 未确认已退出" in texts()}
                                ui {stale!!.invoke()}
                                check(backs==0 && edit.value==before && parent.working.value==parentBefore){"Disposed unconfirmed WiFi page changed a draft"}
                            } finally {runBlocking{edit.discard()}}
                        }
                        for(failure in listOf(false,true)) {
                            val edit=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=SystemStateCapabilities.CONNECT,configuration=initial)),InsertionTarget(CapabilityKind.ACTION))
                            try {
                                present("wifi-picker-unavailable-$failure") {SavedWifiPickerPage(vm,edit,{},null,loadNetworks={if(failure)error("Owned list unavailable") else emptyList()})}
                                await("WiFi empty/error state missing"){(if(failure)"Owned list unavailable" else "没有匹配的已保存 WiFi") in texts()}
                                record("wifi-picker-unavailable-$failure",false)
                            } finally {runBlocking {edit.discard()}}
                        }
                        check(parent.working.value==parentBefore)
                        report.put(JSONObject().put("id","system-state-ui-only").put("theme",theme).put("fontScale",fontScale)
                            .put("status","13 configuration forms and enum states; owned WiFi fixtures with confirm/discard/duplicate/disposed guards; no system operation or real network query"))
                    }
                    checkSystemStates()
                }
                if(includes("pickerlife")) {
                    fun checkPickerLifecycle() {
                        val parentBefore=parent.working.value
                        for(kind in listOf(CapabilityKind.ACTION,CapabilityKind.CONDITION)) {
                            val collapsedBefore=repo.pickerCollapsed(kind)
                            repo.setPickerCollapsed(kind,emptySet())
                            try {
                                for((category,title) in listOf("global" to "全局变量","command" to "指令参数")) {
                                    var entryActive by mutableStateOf(true)
                                    var displayed by mutableStateOf(true)
                                    val navigated=mutableListOf<Route>()
                                    val route=Route.Capabilities(kind,ruleId,InsertionTarget(kind))
                                    present("picker-life-$kind-$category") {
                                        CompositionLocalProvider(LocalEntryActive provides entryActive) {
                                            if(displayed) CapabilityPickerPage(vm,route,{},navigated::add)
                                            else Text("能力目录已退出")
                                        }
                                    }
                                    await("Category filter missing $kind/$category") {find("picker_filter_category:$title")!=null}
                                    click("picker_filter_category:$title")
                                    val op = if (kind == CapabilityKind.CONDITION) "compare" else "names"
                                    val tag = "picker_select_builtin.variable.$category.$op"
                                    await("Variable capability missing $kind/$category") {find(tag)?.config?.contains(SemanticsActions.OnClick)==true}
                                    var stale:(()->Boolean)?=null
                                    ui {stale=retainedClick(find(tag)!!);entryActive=false}
                                    runner.waitForIdleSync();SystemClock.sleep(150)
                                    ui {stale!!.invoke()};check(navigated.isEmpty()) {"Covered catalog navigated"}
                                    ui {entryActive=true};runner.waitForIdleSync();SystemClock.sleep(150)
                                    ui {stale!!.invoke();stale!!.invoke()}
                                    await("Variable capability navigation missing $kind/$category") { navigated.size == 1 }
                                    runner.waitForIdleSync();SystemClock.sleep(150)
                                    check(navigated.size == 1 && (navigated.single() as? Route.CapabilityInstance)?.kind == kind) {"Capability navigation repeated: $navigated"}
                                    record("picker-life-$kind-$category",false)
                                    ui {entryActive=false};runner.waitForIdleSync();SystemClock.sleep(150)
                                    ui {entryActive=true};runner.waitForIdleSync();SystemClock.sleep(150)
                                    ui {stale!!.invoke();stale!!.invoke()}
                                    await("Returning to catalog did not reopen $kind/$category") { navigated.size == 2 }
                                    runner.waitForIdleSync();SystemClock.sleep(150)
                                    check(navigated.size == 2 && navigated.all { (it as? Route.CapabilityInstance)?.kind == kind }) {"Returning to category did not reopen exactly once"}
                                    ui {displayed=false};await("Picker disposal missing") {"能力目录已退出" in texts()}
                                    ui {stale!!.invoke()};SystemClock.sleep(150);check(navigated.size==2) {"Disposed category navigated"}
                                }
                                // Exercise disposal before any successful selection as well.
                                var displayed by mutableStateOf(true)
                                val navigated=mutableListOf<Route>()
                                present("picker-life-disposed-$kind") {
                                    if(displayed) CapabilityPickerPage(vm,Route.Capabilities(kind,ruleId,InsertionTarget(kind)),{},navigated::add)
                                    else Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                                        Text("未选择即退出", Modifier.testTag("picker_disposed_marker"))
                                    }
                                }
                                await("Global filter missing") {find("picker_filter_category:全局变量")!=null}
                                click("picker_filter_category:全局变量")
                                val disposedOp = if (kind == CapabilityKind.CONDITION) "compare" else "names"
                                val disposedTag = "picker_select_builtin.variable.global.$disposedOp"
                                await("Global capability missing") {find(disposedTag)!=null}
                                var stale:(()->Boolean)?=null
                                ui {stale=retainedClick(find(disposedTag)!!)}
                                val disposalFrames = drawFrames("picker-life-disposal-$kind", mutate = {
                                    displayed = false
                                }, probe = {
                                    JSONObject()
                                        .put("exitDrawn", find("picker_disposed_marker") != null)
                                        .put("pickerPresent", find("picker_filter_category:全局变量") != null)
                                })
                                check(disposalFrames.takeLast(4).all {
                                    it.getBoolean("exitDrawn") && !it.getBoolean("pickerPresent")
                                }) {"Unselected picker disposal did not settle in drawn frames"}
                                ui {stale!!.invoke()};check(navigated.isEmpty()) {"Disposed unselected catalog navigated"}
                                record("picker-life-disposed-$kind",false)
                            } finally {repo.setPickerCollapsed(kind,collapsedBefore)}
                        }
                        check(parent.working.value==parentBefore) {"Category navigation changed the parent draft"}
                        report.put(JSONObject().put("id","picker-lifecycle").put("theme",theme).put("fontScale",fontScale)
                            .put("status","covered, duplicate and disposed category callbacks rejected; active navigation once; parent unchanged"))
                    }
                    checkPickerLifecycle()
                }
                if(includes("retiredroutes")) {
                    fun checkRetiredRoutes() {
                        val baseline = parent.working.value
                        for ((name, route) in listOf(
                            "node-run" to Route.NodeRunSettings("owned-retired-draft", "owned-retired-node", false),
                            "screen-instances" to Route.ScreenInstances
                        )) {
                            present("retired-$name") { HukoriApp(vm, initialRoute = route) }
                            await("Retired route did not recover Home: $name") { find("main_pager") != null }
                            record("retired-$name-home", false)
                            check(parent.working.value == baseline) { "Retired route changed the command draft" }
                        }
                    }
                    checkRetiredRoutes()
                }
                if(includes("legacyroutes")) {
                    fun checkLegacyRoutes() {
                        data class LegacyFixture(val id:String,val node:ScriptNode,val collection:String,val address:String,val notification:Boolean)
                        val dialog=ScriptNode(provider=DialogCapabilities.provider(DialogKind.INPUT),configuration=DialogCapabilities.config(DialogSpec(kind=DialogKind.INPUT,fields=listOf(DialogField("input1",editorId="owned-field")))))
                        val notification=NotificationSpecs.withSpec(ScriptNode(provider=SystemControls.POST),NotificationSpec(
                            buttons=listOf(NotificationButton(id="owned-button")),messages=listOf(NotificationMessage(text="内容",id="owned-message")),
                            bodyActions=listOf(DialogActionStep(node=ScriptNode(source="1"),editorId="owned-step"))))
                        val fixtures=listOf(
                            LegacyFixture("dialog-fields",dialog,"fields/0/options","fields",false),
                            LegacyFixture("notification-buttons",notification,"buttons","buttons",true),
                            LegacyFixture("notification-messages",notification,"messages","messages",true),
                            LegacyFixture("notification-body",notification,"body","bodyActions",true),
                            LegacyFixture("notification-old-nested",notification,"buttons/0/actions","buttons",true))
                        for(fixture in fixtures) {
                            val owner=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=fixture.node),InsertionTarget(CapabilityKind.ACTION))
                            var opened:Route?=null
                            try {
                                present("legacy-${fixture.id}") {
                                    if(fixture.notification)NotificationOrderPage(vm,Route.NotificationOrder(owner.key,fixture.node.id,fixture.collection,"集合"),{},{opened=it})
                                    else DialogOrderPage(vm,Route.DialogOrder(owner.key,fixture.node.id,fixture.collection,"集合"),{},{opened=it})
                                }
                                await("Legacy collection missing ${fixture.id}"){find("collection_link_${fixture.address}")!=null}
                                record("legacy-${fixture.id}")
                                click("collection_link_${fixture.address}")
                                await("Legacy route did not open child ${fixture.id}"){opened is Route.NodeCollection}
                                val route=opened as Route.NodeCollection
                                check(route.address==fixture.address){"Legacy collection address changed: $route"}
                                val child=checkNotNull(repo.edits.obtainNode(route.editKey))
                                try {
                                    check(child.key!=owner.key){"Legacy collection reused parent draft"}
                                    present("legacy-child-${fixture.id}"){NodeCollectionPage(vm,route,{},{})}
                                    await("Legacy child missing ${fixture.id}"){find("collection_save")!=null}
                                    record("legacy-child-${fixture.id}")
                                } finally {runBlocking{child.discard()}}
                                check(owner.value==owner.original){"Legacy navigation published a node"}
                            } finally {runBlocking{owner.discard()}}
                        }
                        for(notificationRoute in listOf(false,true)) {
                            present("legacy-ended-$notificationRoute") {
                                if(notificationRoute)NotificationOrderPage(vm,Route.NotificationOrder("owned-missing","missing","buttons","集合"),{},{})
                                else DialogOrderPage(vm,Route.DialogOrder("owned-missing","missing","fields","集合"),{},{})
                            }
                            await("Legacy ended state missing"){texts().any{it.contains("这次编辑已结束")}}
                            record("legacy-ended-$notificationRoute")
                        }
                    }
                    checkLegacyRoutes()
                }
                if(includes("applicationactions")) {
                    fun checkApplicationActions() {
                        val parentBefore = parent.working.value
                        var searchAnchorsVerified = false
                        fun verifySearchAnchors(id: String) {
                            fun list() = nodes().asReversed().map { it.node }.first { node ->
                                node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "application_list_ready" &&
                                    node.config.contains(SemanticsActions.ScrollToIndex) && node.boundsInWindow.height > 0
                            }
                            fun position() = list().config[SemanticsProperties.VerticalScrollAxisRange].value()
                            fun scroll(index: Int) {
                                ui { check(list().config[SemanticsActions.ScrollToIndex].action!!.invoke(index)) }
                                await("Picker did not reach requested index $index") { position() >= index - .1f }
                            }
                            fun captureScrolled(label: String) {
                                var expected = 0f
                                ui { expected = position() }
                                val frames = drawFrames("$label-drawn", mutate = {}, probe = {
                                    JSONObject().put("scroll", position())
                                }, count = 12)
                                check(frames.takeLast(4).all { abs(it.getDouble("scroll") - expected) < .1 }) {
                                    "Picker scroll changed before its settled screenshot"
                                }
                                capture(label)
                            }
                            fun query(value: String) {
                                ui { check(find("home_search_query")!!.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))) }
                                await("Picker query did not update") {
                                    find("home_search_query")!!.config[SemanticsProperties.EditableText].text == value
                                }
                            }
                            ui { check(find("home_search_query")!!.config[SemanticsActions.RequestFocus].action!!.invoke()) }
                            await("Picker search list missing") { find("home_search_query") != null &&
                                nodes().any { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "application_list_ready" } }
                            ui { (app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                                .hideSoftInputFromWindow(activity!!.window.decorView.windowToken, 0) }
                            scroll(10)
                            var fullAnchor = 0f
                            ui { fullAnchor = position() }
                            query("com.")
                            await("First filtered query must start at the top") { position() < .1f }
                            scroll(15)
                            captureScrolled("$id-filter-scrolled")
                            query("")
                            await("Clearing must restore the full-list anchor") { abs(position() - fullAnchor) < .1f }
                            query("com.")
                            await("Retyping a cleared query must reset its filtered anchor") { position() < .1f }
                            scroll(13)
                            var filteredAnchor = 0f
                            val previousActivity = activity
                            ui { filteredAnchor = position(); activity!!.recreate() }
                            await("Recreated picker did not draw its search") {
                                val host = activity
                                host != null && host !== previousActivity && lastDrawnActivity === host &&
                                    host.window.decorView.hasWindowFocus() && find("home_search_query") != null
                            }
                            await("Recreation must preserve the current query and filtered anchor") {
                                find("home_search_query")!!.config[SemanticsProperties.EditableText].text == "com." &&
                                    abs(position() - filteredAnchor) < .1f
                            }
                            captureScrolled("$id-filter-restored")
                            query("android")
                            await("Changing a scrolled query must reset to the top") { position() < .1f }
                            query("")
                            await("Recreation must preserve the separate full-list anchor") { abs(position() - fullAnchor) < .1f }
                            click("home_search_cancel")
                            await("Search cancel must clear the stationary field without applying its child draft") {
                                find("home_search_query")?.config?.getOrNull(SemanticsProperties.EditableText)?.text == "" &&
                                    find("home_search_cancel") == null
                            }
                            report.put(JSONObject().put("id", "application-action-search-anchors").put("theme", theme)
                                .put("fontScale", fontScale).put("fullAnchorRestored", true).put("clearRetypeResets", true)
                                .put("changedQueryResets", true).put("recreationKeepsBothAnchors", true)
                                .put("source", "real picker / owned local directory / no action executed"))
                        }
                        val providers = ApplicationActions.targeted + setOf(ApplicationActions.FINISH_ACTIVITY, ApplicationActions.CLEAR_BACKGROUND)
                        for(provider in providers) for(component in listOf(false,true)) for(save in listOf(false,true)) {
                            val definition = ApplicationActions.definitions.first { it.script?.provider == provider }
                            val isActivity = provider == ApplicationActions.FINISH_ACTIVITY
                            val key = if(isActivity) "packageName" else if(provider == ApplicationActions.CLEAR_BACKGROUND) "excludedPackages" else "packages"
                            val initial = mapOf(key to JsonPrimitive(PACKAGE)) + if(isActivity) mapOf("activityClass" to JsonPrimitive(".MainActivity")) else emptyMap()
                            val node = if(component) ScriptNode(component=CapabilityRef(definition.id,definition.version,initial))
                                else ScriptNode(provider=provider,configuration=initial)
                            val edit = repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=node),InsertionTarget(CapabilityKind.ACTION))
                            var backs=0
                            val id="application-action-$provider-$component-$save"
                            try {
                                present(id) {ApplicationPickerPage(vm,edit.key,{backs++})}
                                await("Application action child missing $id") {find("application_action_picker_save")!=null}
                                if (!searchAnchorsVerified && !isActivity) {
                                    verifySearchAnchors(id)
                                    searchAnchorsVerified = true
                                }
                                editText(if(isActivity) "应用包名" else "应用包名 / 每行一个", "com.hewei.hukori.target")
                                var expectedPackage = "com.hewei.hukori.target"
                                var expectedClass = ".TargetActivity"
                                if(isActivity) {
                                    editText("Activity 类名", expectedClass)
                                    ui { check(find("home_search_query")!!.config[SemanticsActions.RequestFocus].action!!.invoke()) }
                                    await("Activity radio search missing") { find("home_search_query") != null }
                                    ui { check(find("home_search_query")!!.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(PACKAGE))) }
                                    await("Own application radio row missing") { nodes().any { located ->
                                        located.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == PACKAGE } &&
                                            located.node.boundsInWindow.height > 0 } }
                                    ui { (app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                                        .hideSoftInputFromWindow(activity!!.window.decorView.windowToken, 0) }
                                    press(PACKAGE, "row", "$id-radio-unselected")
                                    lateinit var radio: Located
                                    val rootOffset = IntArray(2)
                                    ui { radio = clickableLabel(PACKAGE); radio.root.getLocationOnScreen(rootOffset) }
                                    val bounds = radio.node.boundsInRoot
                                    check(bounds.width > 80*density && bounds.height > 32*density)
                                    val downTime = SystemClock.uptimeMillis()
                                    fun radioTouch(action: Int) {
                                        val event = android.view.MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                                            bounds.center.x+rootOffset[0], bounds.center.y+rootOffset[1], 0)
                                            .apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                                        try { check(runner.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
                                    }
                                    var touchReleased = false
                                    try {
                                        radioTouch(android.view.MotionEvent.ACTION_DOWN)
                                        radioTouch(android.view.MotionEvent.ACTION_UP)
                                        touchReleased = true
                                    } finally {
                                        if (!touchReleased) runCatching { radioTouch(android.view.MotionEvent.ACTION_CANCEL) }
                                    }
                                    expectedPackage = checkNotNull(directoryFixture).profileKey.qualify(PACKAGE)
                                    expectedClass = ""
                                    await("Radio tap must select the package and clear the old activity class") {
                                        find("reference_input_应用包名")?.config?.getOrNull(SemanticsProperties.EditableText)?.text == expectedPackage &&
                                            nodes().any { it.node.config.getOrElse(SemanticsProperties.Selected) { false } }
                                    }
                                    press(PACKAGE, "row", "$id-radio-selected")
                                    capture("$id-radio-selected")
                                    click("home_search_cancel")
                                    await("Activity stationary search did not clear") {
                                        find("home_search_query")?.config?.getOrNull(SemanticsProperties.EditableText)?.text == "" &&
                                            find("home_search_cancel") == null
                                    }
                                    fun editableClass(node: SemanticsNode): String? =
                                        node.config.getOrNull(SemanticsProperties.EditableText)?.text
                                            ?: node.children.firstNotNullOfOrNull(::editableClass)
                                    await("Radio selection must clear the old Activity class") {
                                        // Search can detach before the browse fields reappear.
                                        val field = nodes().asReversed().firstNotNullOfOrNull { located ->
                                            if (located.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }
                                                    .none { it.text == "Activity 类名" }) null
                                            else generateSequence(located.node) { it.parent }.firstOrNull {
                                                it.config.getOrElse(FormGeometryKey) { "" } == "field"
                                            }
                                        }
                                        field != null && editableClass(field) == ""
                                    }
                                    if (save) {
                                        val beforeInvalidSave = edit.value
                                        fun rejectBlankClass(sample: String) {
                                            click("application_action_picker_save")
                                            await("A blank Activity class must keep the child editor open with a visible error") {
                                                val errorNode = nodes().map { it.node }.firstOrNull { node ->
                                                    node.config.getOrElse(SemanticsProperties.Text) { emptyList() }
                                                        .any { it.text == "请选择或填写 Activity" }
                                                }
                                                val layouts = mutableListOf<TextLayoutResult>()
                                                errorNode != null && find("application_action_picker_save") != null &&
                                                    errorNode.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts) == true &&
                                                    layouts.isNotEmpty() && layouts.all { fullyDrawnText(errorNode, it, false) }
                                            }
                                            check(backs == 0 && edit.value == beforeInvalidSave && parent.working.value == parentBefore) {
                                                "Rejected blank Activity class changed a draft or navigated"
                                            }
                                            capture("$id-$sample-blank-class")
                                        }
                                        rejectBlankClass("top")
                                        fun activityList() = nodes().asReversed().map { it.node }.first { node ->
                                            node.config.contains(SemanticsActions.ScrollToIndex) && node.boundsInWindow.height > 0
                                        }
                                        ui { check(activityList().config[SemanticsActions.ScrollToIndex].action!!.invoke(20)) }
                                        await("Activity directory did not scroll away from its validation error") {
                                            activityList().config[SemanticsProperties.VerticalScrollAxisRange].value() >= 19.9f
                                        }
                                        rejectBlankClass("scrolled-repeat")
                                        expectedClass = ".MainActivity"
                                        editText("Activity 类名", expectedClass)
                                    }
                                    report.put(JSONObject().put("id", "$id-radio-class-reset").put("theme", theme)
                                        .put("fontScale", fontScale).put("classCleared", true)
                                        .put("blankClassRejected", if (save) true else JSONObject.NULL)
                                        .put("validClassEnteredForConfirmation", save)
                                        .put("blankClassErrorFullyVisible", if (save) true else JSONObject.NULL)
                                        .put("repeatedRejectedSaveRevealsError", if (save) true else JSONObject.NULL)
                                        .put("status", "physical radio resets old class; confirm retains required-class validation; no action executed"))
                                }
                                // Application/Activity rows animate placement after async metadata.
                                // Observe stable endpoints before applying final 0dp adjacency rules.
                                var previousRows: List<Pair<Int, androidx.compose.ui.geometry.Rect>>? = null
                                var stableSince = SystemClock.uptimeMillis()
                                await("Application picker rows did not settle $id") {
                                    val rows = nodes().map { it.node }.filter { it.config.getOrElse(PreferenceContourKey) { "" } == "row" }
                                        .map { it.id to it.boundsInWindow }
                                    val now = SystemClock.uptimeMillis()
                                    if (rows != previousRows) { previousRows = rows; stableSince = now }
                                    now - stableSince >= 400
                                }
                                record(id,false)
                                var oldSave:(()->Boolean)?=null
                                ui {oldSave=retainedClick(find("application_action_picker_save")!!)}
                                if(save) {
                                    ui {oldSave!!.invoke();oldSave!!.invoke()}
                                    await("Application picker confirmation did not finish $id") {backs==1}
                                    val values=if(component)edit.value.node!!.component!!.arguments else edit.value.node!!.configuration
                                    check(values[key]==JsonPrimitive(expectedPackage))
                                    if(isActivity)check(values["activityClass"]==JsonPrimitive(expectedClass))
                                } else {
                                    ui {activity!!.onBackPressedDispatcher.onBackPressed()}
                                    await("Application picker discard missing $id") {find("node_discard_confirm")!=null}
                                    click("node_discard_confirm")
                                    await("Application picker cancellation did not finish $id") {backs==1}
                                    check(edit.value.node==node) {"Child cancel changed application action configuration"}
                                }
                                val ended=edit.value
                                present("$id-ended") {Text("应用选择已结束")}
                                ui {oldSave!!.invoke()}
                                check(backs==1 && edit.value==ended) {"Disposed application picker accepted a callback"}
                            } finally {runBlocking {edit.discard()}}
                        }
                        check(parent.working.value==parentBefore) {"Application picker inspection published a node"}
                        report.put(JSONObject().put("id","application-actions-child-lifecycle").put("theme",theme).put("fontScale",fontScale)
                            .put("status","native/component child drafts, search anchors, physical radio selection, manual input, save once, cancel, disposal and parent rollback passed; no action executed"))
                    }
                    checkApplicationActions()
                }
                if(includes("newpages")) {
                    fun checkNewpages() {
                    val initial = repo.contextMenus.value
                    val root = vm.contextMenuDrafts.load("context-menu:${UUID.randomUUID()}")
                    root.update(ContextMenuSettings(entries = listOf(ContextMenuEntry("owned-menu", "自有菜单")),
                        applicationOrders = mapOf("com.hewei.hukori.target" to listOf(ContextMenuSettings.customKey("owned-menu")))))
                    try {
                        for(section in listOf("", "entries", "entry", "order", "apps", "app-order")) {
                            val child = if(section.isBlank()) root else runBlocking { root.child() }
                            try {
                                val route = Route.ContextMenus(child.key, if(section=="app-order") "order" else section,
                                    itemId=if(section=="entry") "owned-menu" else "",
                                    packageName=if(section=="app-order") "com.hewei.hukori.target" else "")
                                present("context-menu-$section") { ContextMenuPage(vm,route,{}, {}) }
                                await("Context menu page missing $section") { texts().any { it in setOf("上下文菜单","自定义菜单","菜单项目","全局默认顺序","按应用排序","com.hewei.hukori.target") } }
                                record("context-menu-$section")
                                if(section=="apps") {
                                    clickDescription("添加应用");record("context-menu-add-app");clickText("取消")
                                    check(child.current==child.baseline)
                                }
                            } finally { if(child!==root) runBlocking { child.discard() } }
                        }
                    } finally { runBlocking { root.discard() } }
                    check(repo.contextMenus.value==initial) { "UI inspection published context menus" }
                    val originalRuntime=repo.runtime.value
                    var listing = emptyList<NotificationHideRule>()
                    var failure = false
                    var restores = 0
                    val fixture = object : EditorUiChecks.FakeRuntime(repo) {
                        init { protocol=NotificationHiding.MIN_RUNTIME_VERSION }
                        override fun getNotificationHideRules():String {
                            check(!failure) { "自有读取失败" }
                            return Wire.json.encodeToString(NotificationHideListing(listing,true))
                        }
                        override fun restoreNotificationHideRules(hideId:String,all:Boolean):String { restores++;return "{}" }
                    }
                    try {
                        ui { repo.runtime.value=null }
                        present("notification-management-unavailable") { NotificationHidingPage(vm,{}) }
                        await("Missing disconnected state") { "系统运行时未连接" in texts() };record("notification-management-unavailable")
                        ui { repo.runtime.value=fixture }
                        present("notification-management-empty") { NotificationHidingPage(vm,{}) }
                        await("Missing empty rules") { "没有隐藏规则" in texts() };record("notification-management-empty")
                        listing=listOf(NotificationHideRule("owned-rule",0,"node",true,"owned-boot",mapOf("packageName" to "com.hewei.hukori.target"),commandId=ruleId))
                        present("notification-management-rules") { NotificationHidingPage(vm,{}) }
                        await("Missing owned rule") { "owned-rule" in texts() };record("notification-management-rules")
                        clickDescription("恢复此规则的通知");record("notification-restore-one",false);clickText("取消")
                        clickDescription("恢复全部通知");record("notification-restore-all",false);clickText("取消")
                        check(restores==0) { "Cancel restored fixture notifications" }
                        failure=true
                        present("notification-management-failure") { NotificationHidingPage(vm,{}) }
                        await("Missing fixture failure") { "自有读取失败" in texts() };record("notification-management-failure")
                    } finally { ui { repo.runtime.value=originalRuntime } }
                    var externalActions = 0
                    for(state in listOf("loading","empty","failure","complete","browsers")) {
                        val receipt=when(state) {
                            "loading" -> null
                            "failure" -> ExternalReceipt("owned",complete=true,error="自有接收失败")
                            "complete" -> ExternalReceipt("owned",listOf(ExternalExecution("owned-execution",ruleId,emptyList(),RunStatus.SUCCESS)),complete=true)
                            else -> ExternalReceipt("owned",complete=true)
                        }
                        present("external-entry-$state") { ExternalEntryPage(receipt,if(state=="empty") "" else "https://example.invalid/owned",
                            if(state=="browsers")listOf("owned/Browser" to "自有浏览器")else emptyList(),{externalActions++},{externalActions++},{}) }
                        record("external-entry-$state")
                    }
                    check(externalActions==0) { "Display-only external entry navigated externally" }
                    }
                    checkNewpages()
                }
                if(includes("popupreturn")) {
                    fun checkPopupreturn() {
                    var show by mutableStateOf(true)
                    var writes=0
                    present("confirmation-lifecycle") { ConfirmDialog(show,"自有确认","确认只改变测试计数",{show=false}) { writes++;show=false } }
                    var old: (() -> Boolean)?=null
                    ui { old=retainedButtonClick(clickableLabel("确认").node) }
                    clickText("取消");ui { old!!.invoke() };check(writes==0)
                    ui { show=true };SystemClock.sleep(600);ui { old!!.invoke() };check(writes==0)
                    ui { val confirm=clickableLabel("确认").node.config[SemanticsActions.OnClick].action!!;confirm();confirm() }
                    SystemClock.sleep(600);check(writes==1)
                    ui { old!!.invoke() };check(writes==1)
                    var title by mutableStateOf("自有集合")
                    writes=0
                    present("collection-rename-lifecycle") { CollectionListPage(title,"原集合",emptyList(),{}, {}, {},false,
                        {title=it;writes++},{},{},{},{}) }
                    clickDescription("重命名分组");editText("名称","取消名称")
                    ui { old=retainedButtonClick(clickableLabel("确定").node) }
                    clickText("取消");ui { old!!.invoke() };check(writes==0 && title=="自有集合")
                    clickDescription("重命名分组");ui { old!!.invoke() };check(writes==0)
                    editText("名称","新集合");ui { val confirm=clickableLabel("确定").node.config[SemanticsActions.OnClick].action!!;confirm();confirm() }
                    SystemClock.sleep(600);check(writes==1 && title=="新集合")
                    report.put(JSONObject().put("id","popup-return-lifecycle").put("theme",theme).put("fontScale",fontScale)
                        .put("status","confirm and collection rename reject closed/previous callbacks; explicit confirmation commits once"))
                    }
                    checkPopupreturn()
                }
                if(includes("contextlife")) {
                    fun checkContextlife() {
                    var visible by mutableStateOf(true)
                    var value by mutableStateOf(NodeFragment(CapabilityKind.ACTION,node=ScriptNode(language=Language.SHELL)))
                    var updates = 0
                    present("context-lifecycle") { NodeContextSheet(vm,value,null,visible,{ value=it;updates++ },{visible=false}) }
                    click("edit_context_shellOut"); editText("名称","cancelledName")
                    var stale: (() -> Boolean)? = null
                    ui { stale=retainedClick(clickableLabel("确定").node); visible=false }
                    SystemClock.sleep(700)
                    ui { stale!!.invoke() }; check(updates==0) { "Closed parent accepted a retained rename callback" }
                    ui { visible=true }; SystemClock.sleep(700)
                    ui { check("变量名称" !in texts()) { "Reopening the context sheet resurrected its cancelled child" } }
                    click("edit_context_shellOut")
                    ui { check(nodes().none { it.node.config.getOrElse(SemanticsProperties.EditableText) { AnnotatedString("") }.text == "cancelledName" }) }
                    ui { stale!!.invoke() }; check(updates==0) { "Old child callback modified a new presentation" }
                    editText("名称","ownedResult")
                    ui {
                        val confirm=clickableLabel("确定").node.config[SemanticsActions.OnClick].action!!
                        confirm();confirm()
                    }
                    SystemClock.sleep(700);check(updates==1) { "Context rename did not commit once: $updates" }
                    capture("context-renamed")
                    report.put(JSONObject().put("id","context-lifecycle").put("theme",theme).put("fontScale",fontScale)
                        .put("status","parent close drops child; obsolete callbacks rejected; explicit confirmation commits once"))
                    ui { visible=false }; SystemClock.sleep(500)
                    var number by mutableIntStateOf(50)
                    var commits=0
                    present("theme-input-lifecycle") { IntegerSliderPreference("数值",number,0..100,"%","owned_integer",save={number=it;commits++}) }
                    click("owned_integer_setting");ui {
                        val field=nodes().map{it.node}.first{n->n.config.contains(SemanticsActions.SetText) && generateSequence(n){it.parent}.any{it.config.getOrElse(SemanticsProperties.TestTag){""}=="owned_integer_input"}}
                        field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("61"))
                    };SystemClock.sleep(150)
                    ui { stale=retainedClick(clickableLabel("确定").node) }
                    clickText("取消");ui { stale!!.invoke() };check(commits==0 && number==50)
                    click("owned_integer_setting");ui { stale!!.invoke() };check(commits==0 && number==50)
                    ui {
                        val field=nodes().map{it.node}.first{n->n.config.contains(SemanticsActions.SetText) && generateSequence(n){it.parent}.any{it.config.getOrElse(SemanticsProperties.TestTag){""}=="owned_integer_input"}}
                        field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("62"))
                    };SystemClock.sleep(150);click("owned_integer_confirm")
                    check(commits==1 && number==62)
                    report.put(JSONObject().put("id","theme-input-lifecycle").put("theme",theme).put("fontScale",fontScale)
                        .put("status","cancel/reopen rejects old confirmation; fresh confirmation saves once"))
                    }
                    checkContextlife()
                }
                if(includes("mainpagereads")) {
                    for(command in listOf(true,false)) {
                        val memory=CommandGridMemory()
                        var pageActive by mutableStateOf(false)
                        var entryActive by mutableStateOf(true)
                        val originalCollections=repo.collections.value
                        val originalGeneration=repo.generation.value
                        val sentinel=mapOf("owned-unread" to -1L)
                        memory.counts.value=sentinel
                        val scene="main-page-reads-$command"
                        var observer: android.os.FileObserver?=null
                        val opens=java.util.concurrent.atomic.AtomicInteger()
                        try {
                            present(scene) {
                                CompositionLocalProvider(LocalPageActive provides pageActive,
                                    LocalEntryActive provides entryActive,
                                    LocalHukoriContentActive provides (pageActive && entryActive)) {
                                    CommandGrid(vm,command,{},memory)
                                }
                            }
                            drawFrames("$scene-initial-hidden",{}, {
                                JSONObject().put("loaded",memory.loadedIdentity!=null)
                                    .put("countsUnchanged",memory.counts.value==sentinel)
                            }).forEach { frame ->
                                check(!frame.getBoolean("loaded") && frame.getBoolean("countsUnchanged"))
                            }
                            ui {pageActive=true}
                            await("Active command page did not load $command") {memory.loadedIdentity!=null && memory.counts.value!=sentinel}
                            check(app.packageName != "com.hewei.hukori" && repo.runtime.value == null) {
                                "Main-page cache observation requires the isolated review repository"
                            }
                            val query=checkNotNull(memory.loadedQuery.value)
                            val name=java.security.MessageDigest.getInstance("SHA-256").digest(query.toByteArray())
                                .joinToString("") { "%02x".format(it) }
                            val cache=File(app.cacheDir,"store-pages").apply {mkdirs()}
                            // Review packages use an owned local StoreEndpoint. A connected
                            // query opens AtomicFile's .new file; a cached query opens the base.
                            // Observe both without modifying the connection or cache contents.
                            observer=object:android.os.FileObserver(cache.absolutePath,android.os.FileObserver.OPEN) {
                                override fun onEvent(event:Int,path:String?) {
                                    if(event and android.os.FileObserver.OPEN!=0 && (path==name || path=="$name.new")) {
                                        opens.incrementAndGet()
                                    }
                                }
                            }.also {it.startWatching()}
                            runBlocking(Dispatchers.IO) {repo.query(query)}
                            await("Owned cache observer positive control missing") {opens.get()>0}
                            val identity=memory.loadedIdentity
                            val observed=opens.get()
                            val beforeCounts=memory.counts.value
                            val group=CommandCollection(name="owned-hidden-$command-${UUID.randomUUID()}",command=command)
                            drawFrames("$scene-hidden-generation",{
                                pageActive=false
                                repo.collections.value=originalCollections+group
                                repo.generation.value++
                            }, {
                                JSONObject().put("cacheOpens",opens.get()).put("identityUnchanged",memory.loadedIdentity==identity)
                                    .put("countsUnchanged",memory.counts.value==beforeCounts)
                            }).forEach { frame ->
                                check(frame.getInt("cacheOpens")==observed && frame.getBoolean("identityUnchanged") && frame.getBoolean("countsUnchanged")) {
                                    "Inactive command page read or published new data: $frame"
                                }
                            }
                            ui {pageActive=true}
                            await("Returned command page did not refresh") {
                                memory.loadedIdentity?.second==repo.generation.value && memory.counts.value.containsKey(group.name)
                            }
                            await("Returned command page did not access its query cache") {opens.get()>observed}
                            val returned=opens.get()
                            val refreshedIdentity=memory.loadedIdentity
                            drawFrames("$scene-covered-entry",{
                                entryActive=false
                                repo.generation.value++
                            }, {
                                JSONObject().put("cacheOpens",opens.get()).put("identityUnchanged",memory.loadedIdentity==refreshedIdentity)
                            }).forEach { frame ->
                                check(frame.getInt("cacheOpens")==returned && frame.getBoolean("identityUnchanged")) {
                                    "Covered command page read or published data: $frame"
                                }
                            }
                            ui {entryActive=true}
                            await("Uncovered command page did not refresh") {memory.loadedIdentity?.second==repo.generation.value}
                            record("$scene-returned",false)
                            report.put(JSONObject().put("id",scene).put("theme",theme).put("fontScale",fontScale)
                                .put("positiveControlOpens",observed).put("returnOpens",returned)
                                .put("repository","owned-local-store").put("observedCacheFiles",JSONArray(listOf(name,"$name.new")))
                                .put("status","actual CommandGrid: inactive initial load/counts absent; hidden/covered generation causes no observed query-cache base/AtomicFile OPEN or publication; return refreshes"))
                        } finally {
                            try {present("$scene-closed") {Text("主页面已退出")}}
                            finally {
                                observer?.stopWatching()
                                ui {
                                    repo.collections.value=originalCollections
                                    // Synthetic invalidations must not become the CAS version
                                    // used to delete this fixture's rule during outer cleanup.
                                    repo.generation.value=originalGeneration
                                }
                            }
                        }
                    }
                }
                if(includes("searchstate")) {
                    var query by mutableStateOf("恢复search")
                    var expanded by mutableStateOf(false)
                    var accepting by mutableStateOf(true)
                    var redraw by mutableIntStateOf(0)
                    var writes = 0
                    var cancels = 0
                    val searchLabel = "搜索名称、说明或关键词，长提示保持单行"
                    present("stationary-search-state") {
                        // Like production PageComponents, the host owns system insets.
                        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                            Text("$redraw")
                            HukoriInputSearchBar(query, { query=it; writes++ }, expanded, { expanded=it }, searchLabel,
                                onSearch={}, onCancel={cancels++}, enabled=accepting)
                        }
                    }
                    fun searchField() = nodes().map { it.node }.single { it.config.contains(SemanticsActions.SetText) }
                    fun selection() = searchField().config[SemanticsProperties.TextSelectionRange]
                    var initialHeight = 0f
                    ui {
                        check(selection() == androidx.compose.ui.text.TextRange(query.length)) { "Restored search cursor is not at the end" }
                        initialHeight=searchField().boundsInWindow.height
                        val safeTop = androidx.core.view.ViewCompat.getRootWindowInsets(activity!!.window.decorView)!!
                            .getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars()).top
                        check(searchField().boundsInWindow.top >= safeTop) { "Stationary search overlaps system bars" }
                        searchField().config[SemanticsActions.SetSelection].action!!.invoke(1, 3, false)
                        redraw++
                    }
                    SystemClock.sleep(150)
                    ui { check(selection() == androidx.compose.ui.text.TextRange(1, 3)) { "Model echo reset the search selection" }; query="external 国Ag" }
                    await("External query did not move the search cursor to the end") {
                        searchField().config[SemanticsProperties.EditableText].text == query && selection() == androidx.compose.ui.text.TextRange(query.length)
                    }
                    check(writes == 0) { "External query echo published an edit" }
                    ui { searchField().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("中文Ag")) }
                    await("Search edit was not published exactly once") { query=="中文Ag" && writes==1 }
                    ui { check(abs(searchField().boundsInWindow.height-initialHeight)<1f) { "Mixed-font search text changed its height" } }
                    capture("search-state-mixed-font")
                    clickDescription("清除搜索")
                    await("Native search clear did not publish once") { query.isEmpty() && writes==2 }
                    SystemClock.sleep(250)
                    ui {
                        check(abs(searchField().boundsInWindow.height-initialHeight)<1f) { "Clearing the search changed its height" }
                        val placeholder = nodes().map { it.node }.single { node ->
                            node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == searchLabel } &&
                                node.config.contains(SemanticsActions.GetTextLayoutResult)
                        }
                        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                        check(placeholder.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
                        check(layouts.single().lineCount == 1) { "Long search placeholder wrapped" }
                        check(layouts.single().isLineEllipsized(0)) { "Long search placeholder did not use its bounded single line" }
                        check(placeholder.boundsInWindow.top >= searchField().boundsInWindow.top &&
                            placeholder.boundsInWindow.bottom <= searchField().boundsInWindow.bottom) { "Placeholder escaped its search field" }
                    }
                    capture("search-state-long-placeholder")
                    ui {
                        accepting=false
                    }
                    SystemClock.sleep(150)
                    ui { check(nodes().none { it.node.config.contains(SemanticsActions.SetText) }) { "Inactive search retained an input target" }; accepting=true }
                    SystemClock.sleep(150)
                    clickText("取消")
                    check(cancels==1 && !expanded && query.isEmpty()) { "Search cancel did not close exactly once" }
                    capture("search-state-cancelled")
                    report.put(JSONObject().put("id","stationary-search-state").put("theme",theme).put("fontScale",fontScale)
                        .put("status","restore/replacement cursors at end; selection survives echo; mixed-font/clear height stable; long placeholder one bounded line; native clear once; inactive/cancel boundary preserved"))

                    var floatingExpanded by mutableStateOf(false)
                    var floatingQuery by mutableStateOf("恢复search")
                    var floatingActive by mutableStateOf(true)
                    var floatingWrites = 0
                    val floatingList = androidx.compose.foundation.lazy.LazyListState()
                    present("floating-search-state") {
                        CompositionLocalProvider(LocalPageActive provides floatingActive, LocalHukoriContentActive provides floatingActive) {
                            HukoriOrdinarySearchOverlay(
                                expanded = floatingExpanded,
                                onDismissRequest = {
                                    if (floatingActive) {
                                        floatingExpanded = false
                                        floatingQuery = ""
                                    }
                                },
                                query = floatingQuery,
                                onQueryChange = { value ->
                                    if (floatingActive && floatingExpanded && value != floatingQuery) {
                                        floatingWrites++
                                        floatingQuery = value
                                    }
                                },
                                label = "搜索",
                            ) { padding ->
                                androidx.compose.foundation.lazy.LazyColumn(
                                    state = floatingList,
                                    modifier = Modifier.fillMaxSize().testTag("floating_search_results"),
                                    contentPadding = searchResultPadding(padding),
                                    overscrollEffect = null,
                                ) {
                                    items(60) { index -> Text("搜索结果 $index", Modifier.fillMaxWidth().height(52.dp)) }
                                }
                            }
                        }
                    }
                    ui {
                        check(nodes().none { it.node.config.contains(SemanticsActions.SetText) }) { "Collapsed search exposed an input before its first open" }
                        floatingExpanded = true
                    }
                    await("Floating search first expansion did not settle") {
                        floatingExpanded && nodes().count { it.node.config.contains(SemanticsActions.SetText) } == 1
                    }
                    var floatingBounds = androidx.compose.ui.geometry.Rect.Zero
                    ui {
                        val field = searchField()
                        floatingBounds = field.boundsInWindow
                        field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("中文Ag"))
                    }
                    await("Floating query did not publish once") { floatingQuery == "中文Ag" && floatingWrites == 1 }
                    ui {
                        val field = searchField()
                        check(abs(field.boundsInWindow.height - floatingBounds.height) < 1f) { "Floating mixed-font height changed" }
                        check(requireNotNull(find("floating_search_results")).config[SemanticsActions.ScrollToIndex].action!!.invoke(20))
                    }
                    await("Floating result scroll missing") { floatingList.firstVisibleItemIndex >= 20 }
                    SystemClock.sleep(500)
                    ui {
                        check(abs(searchField().boundsInWindow.top - floatingBounds.top) < 1f) {
                            "Scrolling results moved the floating search field"
                        }
                    }
                    capture("floating-search-scrolled")
                    clickDescription("清除搜索")
                    await("Floating native clear did not publish once") { floatingQuery.isEmpty() && floatingWrites == 2 }
                    clickText("取消")
                    await("Floating search exit did not release input") { !floatingExpanded && nodes().none { it.node.config.contains(SemanticsActions.SetText) } }
                    report.put(JSONObject().put("id", "floating-search-state").put("theme", theme).put("fontScale", fontScale)
                        .put("status", "official Miuix search overlay open/close, mixed-font height stability, native clear, and header scroll isolation verified"))
                }
                if(includes("slidertouch")) {
                    for (direction in androidx.compose.ui.unit.LayoutDirection.entries) {
                        var number by mutableIntStateOf(50)
                        var previews = 0
                        var commits = 0
                        var thumbColor = 0
                        present("slider-touch-$direction") {
                            thumbColor = MiuixTheme.colorScheme.onPrimary.toArgb()
                            CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides direction) {
                                Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                                    IntegerSliderPreference("数值", number, 0..100, "%", "owned_slider",
                                        preview = { previews++ }, save = { number = it; commits++ })
                                }
                            }
                        }
                        var area = androidx.compose.ui.geometry.Rect.Zero
                        var offset = androidx.compose.ui.geometry.Offset.Zero
                        ui {
                            val target = nodes().last { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "owned_slider" }
                            area = target.node.boundsInWindow
                            val screen = IntArray(2); val window = IntArray(2)
                            target.root.getLocationOnScreen(screen); target.root.getLocationInWindow(window)
                            offset = androidx.compose.ui.geometry.Offset((screen[0] - window[0]).toFloat(), (screen[1] - window[1]).toFloat())
                        }
                        fun captureSettledSlider(label: String, expectedFraction: Float) {
                            await("Slider semantics did not reach its committed value") {
                                val progress = find("owned_slider")?.config?.getOrNull(SemanticsProperties.ProgressBarRangeInfo)
                                progress != null && abs(progress.current / 100f - expectedFraction) <= .01f &&
                                    "${number}%" in texts()
                            }
                            // Native Slider animates its draw fraction after onValueChangeFinished.
                            // Verify actual pixels on successive frames, then save that same bitmap.
                            val deadline = SystemClock.uptimeMillis() + 15000
                            val fractions = JSONArray()
                            var matchingFrames = 0
                            while (SystemClock.uptimeMillis() < deadline) {
                                val nextFrame = CountDownLatch(1)
                                val callback = Choreographer.FrameCallback { nextFrame.countDown() }
                                ui { Choreographer.getInstance().postFrameCallback(callback) }
                                try { check(nextFrame.await(2, TimeUnit.SECONDS)) { "Slider frame deadline expired" } }
                                finally { ui { Choreographer.getInstance().removeFrameCallback(callback) } }
                                val bitmap = runner.uiAutomation.takeScreenshot()
                                    ?: failCapture(label, "Slider draw verification could not capture its owned window")
                                try {
                                    val radius = area.height / 2f
                                    val left = area.left + radius + offset.x
                                    val right = area.right - radius + offset.x
                                    val y = (area.center.y + offset.y).toInt()
                                    val thumbPixels = (left.toInt()..right.toInt()).filter { x ->
                                        val pixel = bitmap.getPixel(x, y)
                                        listOf(16, 8, 0).all { shift ->
                                            abs(((pixel ushr shift) and 255) - ((thumbColor ushr shift) and 255)) <= 12
                                        }
                                    }
                                    val center = thumbPixels.takeIf { it.isNotEmpty() }
                                        ?.let { (it.first() + it.last()) / 2f }
                                    val physicalFraction = center?.let { (it - left) / (right - left) }
                                    val fraction = physicalFraction?.let {
                                        if (direction == androidx.compose.ui.unit.LayoutDirection.Rtl) 1f - it else it
                                    }
                                    fractions.put(fraction ?: JSONObject.NULL)
                                    matchingFrames = if (fraction != null && abs(fraction - expectedFraction) <= .01f)
                                        matchingFrames + 1 else 0
                                    if (matchingFrames >= 2) {
                                        val name = "${serial++}-$label-$theme-$fontScale.png"
                                        File(dir, name).outputStream().use {
                                            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                                        }
                                        report.put(JSONObject().put("id", "slider-settled-draw").put("phase", label)
                                            .put("theme", theme).put("fontScale", fontScale).put("direction", direction.name)
                                            .put("expectedFraction", expectedFraction).put("drawnFraction", fraction)
                                            .put("sampledFractions", fractions).put("screenshot", name)
                                            .put("sampling", "two consecutive captured frames within 1 percent; native spring unchanged"))
                                        return
                                    }
                                } finally { bitmap.recycle() }
                            }
                            error("Slider rendered thumb did not reach $expectedFraction: $fractions")
                        }
                        var down = 0L
                        fun touch(action: Int, valueFraction: Float) {
                            val now = SystemClock.uptimeMillis()
                            if (action == android.view.MotionEvent.ACTION_DOWN) down = now
                            val fraction = if (direction == androidx.compose.ui.unit.LayoutDirection.Rtl) 1f - valueFraction else valueFraction
                            val radius = area.height / 2f
                            val x = area.left + radius + (area.width - 2f * radius) * fraction + offset.x
                            val event = android.view.MotionEvent.obtain(down, now, action, x, area.center.y + offset.y, 0)
                                .apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                            try { check(runner.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
                        }
                        // A cancelled track press cannot preview/save or open the numeric editor.
                        touch(android.view.MotionEvent.ACTION_DOWN, .8f)
                        SystemClock.sleep(80)
                        touch(android.view.MotionEvent.ACTION_CANCEL, .8f)
                        runner.waitForIdleSync()
                        check(number == 50 && previews == 0 && commits == 0) { "Cancelled slider track press changed its value" }
                        // Tap-to-seek is committed once after release by the native slider.
                        touch(android.view.MotionEvent.ACTION_DOWN, .8f)
                        SystemClock.sleep(80)
                        check(number == 50 && commits == 0) { "Slider committed a track tap before release" }
                        touch(android.view.MotionEvent.ACTION_UP, .8f)
                        await("Slider tap did not commit once") { number in 79..81 && commits == 1 }
                        check(find("owned_slider_input") == null) { "Slider tap also opened its numeric editor" }
                        captureSettledSlider("slider-tap-$direction", .8f)
                        // Drag starts at the thumb and retains ownership over the containing preference.
                        touch(android.view.MotionEvent.ACTION_DOWN, .8f)
                        for (step in 1..8) {
                            touch(android.view.MotionEvent.ACTION_MOVE, .8f - step * .075f)
                            SystemClock.sleep(35)
                        }
                        touch(android.view.MotionEvent.ACTION_UP, .2f)
                        await("Slider drag did not commit once") { number in 19..21 && commits == 2 }
                        check(find("owned_slider_input") == null) { "Slider drag also opened its numeric editor" }
                        captureSettledSlider("slider-drag-$direction", .2f)
                        report.put(JSONObject().put("id", "slider-real-touch").put("theme", theme)
                            .put("fontScale", fontScale).put("direction", direction.name).put("value", number)
                            .put("commits", commits).put("previews", previews)
                            .put("status", "cancel retains value; native tap and drag each save once; numeric editor stays closed"))
                    }
                }
                if(includes("scrollbar")) {
                    fun checkScrollbar(menuStyle: com.hewei.hukori.model.AppearanceOverride, effectsEnabled: Boolean = true) {
                    var presentation by mutableStateOf(menuStyle)
                    var shown by mutableStateOf(true)
                    var selectedItem = -1
                    var callbacks = 0
                    present("menu-scrollbar-${menuStyle.name}-$effectsEnabled") {
                        val appearance = LocalAppearance.current.copy(menuAppearance = presentation, glassEffectsEnabled = effectsEnabled)
                        androidx.compose.runtime.CompositionLocalProvider(LocalAppearance provides appearance) {
                        Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) {
                            Column {
                                Text("长菜单滚动验证")
                                CommandPopup(shown, { shown = false }, listOf(DropdownEntry(
                                    List(40) { index -> DropdownItem("菜单条目 $index", selected = index == 0, enabled = index != 1, onClick = {
                                        selectedItem = index; callbacks++
                                    }) })))
                            }
                        }
                    }
                    }
                    await("Menu scroll viewport missing") { find("command_popup")?.boundsInWindow?.height?.let { it > 0f } == true }
                    SystemClock.sleep(600)
                    val glass = menuStyle == com.hewei.hukori.model.AppearanceOverride.GLASS
                    val originalTag = if (glass) "command_glass_popup" else "command_ordinary_popup"
                    var panel = androidx.compose.ui.geometry.Rect.Zero
                    var firstRows = emptyList<androidx.compose.ui.geometry.Rect>()
                    var pixelOffset = androidx.compose.ui.geometry.Offset.Zero
                    ui {
                        val surface = checkNotNull(find(originalTag))
                        // GlassPopup's placement modifier exposes the full host to
                        // semantics; the inner layout coordinates measure its panel.
                        panel = if (glass) surface.layoutInfo.coordinates.boundsInWindow() else surface.boundsInWindow
                        check(panel.width > 0f && panel.height > 0f) { "Menu panel is not visible" }
                        val root = nodes().last { it.node.id == find("command_popup")!!.id }.root
                        val screen = IntArray(2); val window = IntArray(2)
                        root.getLocationOnScreen(screen); root.getLocationInWindow(window)
                        pixelOffset = androidx.compose.ui.geometry.Offset((screen[0] - window[0]).toFloat(), (screen[1] - window[1]).toFloat())
                        firstRows = (0..2).map { clickableLabel("菜单条目 $it").node.boundsInWindow }
                        if (glass) firstRows.forEach { row ->
                            check(abs(row.left - panel.left) <= 1f && abs(row.right - panel.right) <= 1f) {
                                "Glass menu row does not fill its measured host: $row inside $panel"
                            }
                        }
                    }
                    val rowsImage = capture("menu-rows-${menuStyle.name}-$effectsEnabled")
                    var fallbackDelta: Int? = null
                    if (glass && !effectsEnabled) {
                        val bitmap = android.graphics.BitmapFactory.decodeFile(File(dir, rowsImage).absolutePath)
                        try {
                            val reference = bitmap.getPixel((panel.center.x + pixelOffset.x).toInt(),
                                (panel.top + 4f * density + pixelOffset.y).toInt())
                            fun distance(pixel: Int): Int = maxOf(
                                abs(android.graphics.Color.red(reference) - android.graphics.Color.red(pixel)),
                                abs(android.graphics.Color.green(reference) - android.graphics.Color.green(pixel)),
                                abs(android.graphics.Color.blue(reference) - android.graphics.Color.blue(pixel)))
                            val delta = firstRows.maxOf { row ->
                                distance(bitmap.getPixel((row.right - 10f * density + pixelOffset.x).toInt(),
                                    (row.center.y + pixelOffset.y).toInt()))
                            }
                            fallbackDelta = delta
                            check(delta <= 6) { "Native row painted over Glass fallback material: delta=$delta" }
                        } finally { bitmap.recycle() }
                    }
                    ui {
                        presentation = if (glass) com.hewei.hukori.model.AppearanceOverride.ORDINARY else com.hewei.hukori.model.AppearanceOverride.GLASS
                    }
                    SystemClock.sleep(100)
                    ui { check(find(originalTag) != null) { "Appearance change replaced an open command menu" } }
                    var area = androidx.compose.ui.geometry.Rect.Zero
                    var offset = androidx.compose.ui.geometry.Offset.Zero
                    ui {
                        area = find("command_popup")!!.boundsInWindow
                        val root = nodes().last { it.node.id == find("command_popup")!!.id }.root
                        val screen = IntArray(2); val window = IntArray(2)
                        root.getLocationOnScreen(screen); root.getLocationInWindow(window)
                        offset = androidx.compose.ui.geometry.Offset((screen[0]-window[0]).toFloat(), (screen[1]-window[1]).toFloat())
                    }
                    fun injectFinger(downTime: Long, eventTime: Long, action: Int, x: Float, y: Float) {
                        // The short obtain overload leaves TOOL_TYPE_UNKNOWN even
                        // when its source is TOUCHSCREEN. Native ScrollBar treats
                        // that as track input, which must not stand in for a finger.
                        val pointer = android.view.MotionEvent.PointerProperties().apply {
                            id = 0
                            toolType = android.view.MotionEvent.TOOL_TYPE_FINGER
                        }
                        val coordinates = android.view.MotionEvent.PointerCoords().apply {
                            this.x = x
                            this.y = y
                            pressure = if (action == android.view.MotionEvent.ACTION_UP) 0f else 1f
                            size = 1f
                        }
                        val event = android.view.MotionEvent.obtain(
                            downTime, eventTime, action, 1, arrayOf(pointer), arrayOf(coordinates),
                            0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                        try {
                            check(event.getToolType(0) == android.view.MotionEvent.TOOL_TYPE_FINGER)
                            check(runner.uiAutomation.injectInputEvent(event, true))
                        } finally {
                            event.recycle()
                        }
                    }
                    var down = 0L
                    fun touch(action: Int, fraction: Float, edge: Boolean = true) {
                        val now = SystemClock.uptimeMillis()
                        if (action == android.view.MotionEvent.ACTION_DOWN) down = now
                        injectFinger(down, now, action,
                            (if (edge) area.right - 4f * density else area.center.x) + offset.x,
                            area.top + area.height * fraction + offset.y)
                    }
                    // Native fading scrollbars are not touch targets before their
                    // first scroll. Expose the thumb through real content dragging.
                    touch(android.view.MotionEvent.ACTION_DOWN,.8f,false)
                    for(step in 1..8) { touch(android.view.MotionEvent.ACTION_MOVE,.8f-.025f*step,false); SystemClock.sleep(25) }
                    touch(android.view.MotionEvent.ACTION_UP,.6f,false)
                    await("Content swipe did not expose the scrollbar") {
                        find("command_popup")?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.value()?.let { it>0f }==true
                    }
                    SystemClock.sleep(250)
                    var scrollBefore=0f
                    var thumbCenter=0f
                    ui {
                        val range=find("command_popup")!!.config[SemanticsProperties.VerticalScrollAxisRange]
                        scrollBefore=range.value()
                        val maximum=range.maxValue()
                        val thumb=maxOf(24f*density,area.height*area.height/(area.height+maximum))
                        thumbCenter=((scrollBefore/maximum)*(area.height-thumb)+thumb/2f)/area.height
                    }
                    touch(android.view.MotionEvent.ACTION_DOWN,thumbCenter)
                    for(step in 1..8) { touch(android.view.MotionEvent.ACTION_MOVE,thumbCenter+(.83f-thumbCenter)*step/8); SystemClock.sleep(35) }
                    touch(android.view.MotionEvent.ACTION_UP,.83f)
                    await("Scrollbar did not move the menu beyond its pre-drag offset") {
                        find("command_popup")?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.value()?.let { it>scrollBefore+100f*density }==true
                    }
                    check(shown && callbacks == 0 && selectedItem == -1) { "Scrollbar drag selected or dismissed a row" }
                    capture("scrollbar-dragged")
                    ui { find("command_popup")!!.config[SemanticsActions.ScrollBy].action!!.invoke(0f,100000f) }
                    SystemClock.sleep(600)
                    var chosenIndex = -1
                    var chosenRow = androidx.compose.ui.geometry.Rect.Zero
                    val tapX = area.right - 10f * density
                    ui {
                        val range = find("command_popup")!!.config[SemanticsProperties.VerticalScrollAxisRange]
                        val maximum = range.maxValue()
                        check(maximum > 0f && abs(range.value() - maximum) <= 1f) {
                            "Menu must reach its final scroll offset before right-edge acceptance"
                        }
                        val thumbLength = maxOf(24f * density, area.height * area.height / (area.height + maximum))
                        val thumbTop = area.top + (range.value() / maximum) * (area.height - thumbLength)
                        val thumbBottom = thumbTop + thumbLength
                        // A tall viewport can put several final rows under the thumb.
                        // Choose a fully visible row above it using this window's geometry.
                        val availableCenter = (area.top + thumbTop) / 2f
                        val candidate = (2 until 40).mapNotNull { index ->
                            val node = clickableLabel("菜单条目 $index").node
                            val bounds = node.boundsInWindow
                            val fullHeight = node.layoutInfo.coordinates.size.height
                            if (fullHeight > 0 && bounds.height >= fullHeight - 1f &&
                                bounds.top >= area.top && bounds.bottom <= thumbTop - 2f * density &&
                                tapX > bounds.left && tapX < bounds.right) index to bounds else null
                        }.minByOrNull { (_, bounds) -> abs(bounds.center.y - availableCenter) }
                        checkNotNull(candidate) { "No fully visible menu row outside the native scrollbar thumb" }
                        chosenIndex = candidate.first
                        chosenRow = candidate.second
                        check(chosenRow.center.y < thumbTop && tapX >= area.right - 24f * density) {
                            "Row acceptance must stay in the right-edge strip, outside the native scrollbar thumb"
                        }
                        report.put(JSONObject().put("id", "menu-right-edge-target")
                            .put("theme", theme).put("fontScale", fontScale).put("appearance", menuStyle.name)
                            .put("glassEffectsEnabled", effectsEnabled).put("selectedIndex", chosenIndex)
                            .put("viewportBounds", area.toString()).put("rowBounds", chosenRow.toString())
                            .put("thumbTop", thumbTop.toDouble()).put("thumbBottom", thumbBottom.toDouble())
                            .put("tapX", tapX.toDouble()).put("tapY", chosenRow.center.y.toDouble()))
                    }
                    // Touch the formerly inert right-hand strip, outside the text.
                    val downTime = SystemClock.uptimeMillis()
                    for (eventAction in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                        injectFinger(downTime, SystemClock.uptimeMillis(), eventAction,
                            tapX + offset.x, chosenRow.center.y + offset.y)
                    }
                    await("Right-edge menu tap did not commit") { callbacks == 1 && selectedItem == chosenIndex && !shown }
                    await("Command menu host did not finish native exit") { find(originalTag) == null }
                    ui { shown = true }
                    val replacementTag = if (glass) "command_ordinary_popup" else "command_glass_popup"
                    await("Reopened command menu did not apply updated appearance") { find(replacementTag) != null }
                    ui { shown = false }
                    await("Reopened command menu host remained mounted") { find(replacementTag) == null }
                    report.put(JSONObject().put("id","menu-scrollbar").put("theme",theme).put("fontScale",fontScale)
                        .put("appearance",menuStyle.name).put("latchedUntilExit",true)
                        .put("glassEffectsEnabled",effectsEnabled).put("rowsScreenshot",rowsImage)
                        .put("fallbackMaterialDelta",fallbackDelta ?: JSONObject.NULL).put("rightEdgeTap",true)
                        .put("pointerToolType", android.view.MotionEvent.TOOL_TYPE_FINGER)
                        .put("status","host-width rows; Glass material preserved; real scrollbar drag did not select; right-edge tap selected once; native exit released host"))
                    }
                    checkScrollbar(com.hewei.hukori.model.AppearanceOverride.GLASS)
                    checkScrollbar(com.hewei.hukori.model.AppearanceOverride.GLASS, effectsEnabled = false)
                    checkScrollbar(com.hewei.hukori.model.AppearanceOverride.ORDINARY)
                }
                if(includes("dropdownscroll")) {
                    for (menuStyle in listOf(AppearanceOverride.ORDINARY, AppearanceOverride.GLASS)) {
                        for (windowHost in listOf(false, true)) {
                            var selected by mutableIntStateOf(0)
                            var callbacks = 0
                            val id = "dropdown-indicator-${menuStyle.name}-$windowHost"
                            val choices = List(40) { "原生长选项 $it" }
                            present(id) {
                                CompositionLocalProvider(LocalAppearance provides LocalAppearance.current.copy(menuAppearance = menuStyle)) {
                                    val row: @Composable () -> Unit = {
                                        HukoriDropdownPreference("长选项", choices, selected,
                                            { selected = it; callbacks++ }, modifier = Modifier.testTag("native_long_dropdown"),
                                            window = windowHost)
                                    }
                                    if (windowHost) FormDialog(true, title = "窗口内选项", onDismissRequest = {}) { row() }
                                    else Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) { row() }
                                }
                            }
                            click("native_long_dropdown")
                            fun viewport(): Located? = nodes().lastOrNull { (_, node) ->
                                node.boundsInWindow.height > 0f && node.config.contains(SemanticsActions.ScrollBy) &&
                                    (node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.maxValue() ?: 0f) > 0f
                            }
                            await("Native dropdown scroll viewport missing") { viewport() != null }
                            SystemClock.sleep(600)
                            capture("dropdown-indicator-start")
                            var area = androidx.compose.ui.geometry.Rect.Zero
                            var offset = androidx.compose.ui.geometry.Offset.Zero
                            ui {
                                val located = requireNotNull(viewport())
                                area = located.node.boundsInWindow
                                val screen = IntArray(2); val window = IntArray(2)
                                located.root.getLocationOnScreen(screen); located.root.getLocationInWindow(window)
                                offset = androidx.compose.ui.geometry.Offset((screen[0] - window[0]).toFloat(), (screen[1] - window[1]).toFloat())
                            }
                            var down = 0L
                            fun touch(action: Int, fraction: Float, edge: Boolean) {
                                val now = SystemClock.uptimeMillis()
                                if (action == android.view.MotionEvent.ACTION_DOWN) down = now
                                val event = android.view.MotionEvent.obtain(down, now, action,
                                    (if (edge) area.right - 5f * density else area.center.x) + offset.x,
                                    area.top + area.height * fraction + offset.y, 0)
                                    .apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                                try { check(runner.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
                            }
                            // A cancelled edge press must not activate the row underneath the indicator.
                            touch(android.view.MotionEvent.ACTION_DOWN, .5f, true)
                            SystemClock.sleep(80)
                            touch(android.view.MotionEvent.ACTION_CANCEL, .5f, true)
                            check(callbacks == 0 && selected == 0)
                            // Content dragging remains the native list's gesture, including the edge corridor.
                            touch(android.view.MotionEvent.ACTION_DOWN, .8f, false)
                            for (step in 1..10) {
                                touch(android.view.MotionEvent.ACTION_MOVE, .8f - step * .05f, false)
                                SystemClock.sleep(30)
                            }
                            SystemClock.sleep(120)
                            touch(android.view.MotionEvent.ACTION_UP, .3f, false)
                            await("Native dropdown content did not scroll") {
                                viewport()?.node?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.value()?.let { it > 40f * density } == true
                            }
                            // Place the thumb in the middle without relying on its private dimensions.
                            ui {
                                val node = requireNotNull(viewport()).node
                                val range = node.config[SemanticsProperties.VerticalScrollAxisRange]
                                check(node.config[SemanticsActions.ScrollBy].action!!.invoke(0f, range.maxValue() / 2f - range.value()))
                            }
                            SystemClock.sleep(600)
                            var before = 0f
                            ui {
                                val range = requireNotNull(viewport()).node.config[SemanticsProperties.VerticalScrollAxisRange]
                                check(abs(range.value() - range.maxValue() / 2f) < density)
                                before = range.value()
                            }
                            capture("dropdown-indicator-middle")
                            touch(android.view.MotionEvent.ACTION_DOWN, .5f, true)
                            for (step in 1..10) {
                                touch(android.view.MotionEvent.ACTION_MOVE, .5f + step * .02f, true)
                                SystemClock.sleep(30)
                            }
                            SystemClock.sleep(120)
                            touch(android.view.MotionEvent.ACTION_UP, .7f, true)
                            SystemClock.sleep(350)
                            var after = 0f
                            ui { after = requireNotNull(viewport()).node.config[SemanticsProperties.VerticalScrollAxisRange].value() }
                            check(after < before - 20f * density && before - after < area.height * .35f) {
                                "Passive indicator intercepted a content drag: $before -> $after, viewport=$area"
                            }
                            check(callbacks == 0 && selected == 0) { "Dropdown drag selected an option" }
                            capture("dropdown-indicator-edge-drag")
                            ui { requireNotNull(viewport()).node.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 100000f) }
                            SystemClock.sleep(600)
                            clickText(choices.last())
                            await("Native dropdown did not finish dismissal") { viewport() == null }
                            check(selected == 39 && callbacks == 1) { "Native dropdown selection was not committed exactly once" }
                            report.put(JSONObject().put("id", "dropdown-passive-indicator").put("theme", theme)
                                .put("fontScale", fontScale).put("appearance", menuStyle.name).put("windowHost", windowHost)
                                .put("scrollBefore", before).put("scrollAfter", after).put("callbacks", callbacks)
                                .put("status", "cancel keeps selection; content and indicator-edge drag scroll normally; last row commits once"))
                        }
                    }
                }
                if(includes("nodeexit")) {
                    fun checkNodeexit() {
                    fun backAction():()->Boolean = nodes().asReversed().firstNotNullOf { located ->
                        if("返回" !in located.node.config.getOrElse(SemanticsProperties.ContentDescription){emptyList()})null
                        else generateSequence(located.node){it.parent}.firstOrNull{it.config.contains(SemanticsActions.OnClick)}?.let(::retainedClick)
                    }
                    val before=parent.working.value
                    for(save in listOf(false,true)) {
                        val edit=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider="system.screen.control")),InsertionTarget(CapabilityKind.ACTION))
                        var backs=0;var saved=0
                        present("node-exit-$save") {NodeConfigurationPage(vm,edit,{backs++},{saved++},{})}
                        var action:(()->Boolean)?=null
                        ui {action=if(save)retainedClick(find("node_config_save")!!) else backAction();action!!.invoke();action!!.invoke()}
                        await("Node exit did not finish"){edit.closed && backs+saved==1}
                        check(backs==if(save)0 else 1);check(saved==if(save)1 else 0)
                        present("node-exit-disposed-$save"){Text("编辑器已退出")}
                        ui {action!!.invoke()};check(backs+saved==1)
                        check(parent.working.value.actions.size==before.actions.size + (if(save)1 else 0))
                        ui {parent.update(before)}
                    }
                    var visible by mutableStateOf(true);var finishes=0
                    val sheet=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider="system.screen.control")),InsertionTarget(CapabilityKind.ACTION))
                    var oldCancel:(()->Unit)?=null;var oldSave:(()->Unit)?=null
                    present("node-sheet-hidden") {NodeConfigurationSheet(vm,sheet,visible=visible,
                        callbackObserver={cancel,confirm->if(oldSave==null){oldCancel=cancel;oldSave=confirm}}){finishes++}}
                    ui {check(oldSave!=null && oldCancel!=null);visible=false}
                    SystemClock.sleep(400);ui {oldSave!!.invoke();oldCancel!!.invoke()};check(!sheet.closed && finishes==0 && parent.working.value==before)
                    present("node-sheet-disposed"){Text("弹窗已退出")};ui {oldSave!!.invoke();oldCancel!!.invoke()};check(!sheet.closed && finishes==0 && parent.working.value==before)
                    runBlocking{sheet.discard()}
                    report.put(JSONObject().put("id","node-exit-owner").put("theme",theme).put("fontScale",fontScale)
                        .put("status","page save/back once; hidden and disposed sheet callbacks rejected; parent draft only"))
                    }
                    checkNodeexit()
                }
                if(includes("keycollections")) {
                    fun checkKeycollections() {
                    var button by mutableStateOf(KeyButton());var choices=0
                    present("key-picker-lifecycle") {KeyButtonField(button){button=it;choices++}}
                    clickText("按键");var old:(()->Boolean)?=null
                    ui {old=retainedClick(find("key_choice_24")!!)}
                    click("key_picker_cancel");ui {old!!.invoke()};check(choices==0)
                    clickText("按键");ui {old!!.invoke()};check(choices==0)
                    ui {val choose=find("key_choice_24")!!.config[SemanticsActions.OnClick].action!!;choose();choose()}
                    await("Key choice did not finish"){choices==1 && button.code==24}
                    clickText("按键");clickText("输入 Android KeyCode")
                    editText("KeyCode（1–65535）","65535");record("key-picker-manual",false);click("key_picker_confirm")
                    check(choices==2 && button.code==65535)
                    val config=KeyTriggerConfiguration(steps=listOf(
                        KeyChord(id="owned-step",members=listOf(KeyMember(id="owned-member",button=KeyButton(code=24)))),
                        KeyChord(id="owned-step-2",members=listOf(KeyMember(id="owned-member-2",button=KeyButton(code=25))))))
                    for((provider,address) in listOf(KeyTriggers.CHORD to "steps/owned-step/members",KeyTriggers.SEQUENCE to "steps",KeyTriggers.SEQUENCE to "steps/owned-step/members")) {
                        val value=if(provider==KeyTriggers.CHORD)config.copy(steps=config.steps.take(1))else config
                        val trigger=KeyTriggers.write(TriggerInstance(spec=TriggerSpec(provider=provider)),value)
                        val root=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.TRIGGER,trigger=trigger),InsertionTarget(CapabilityKind.TRIGGER))
                        val manager=repo.edits.beginNode(root.key,root.value,collectionAddress=address)
                        try {
                            var route:Route=Route.NodeCollection(manager.key,address)
                            var backs=0
                            present("key-manager-$provider-$address") {NodeCollectionPage(vm,Route.NodeCollection(manager.key,address),{backs++},{route=it})}
                            await("Key manager missing"){find("collection_save")!=null};record("key-manager-$provider-$address")
                            val row=EditorCollections.entries(manager.value.trigger!!,address).first()
                            click("collection_edit_${row.id}")
                            await("Key item route missing"){(route as? Route.NodeCollection)?.itemId==row.id}
                            val itemRoute=route as Route.NodeCollection
                            val item=repo.edits.obtainNode(itemRoute.editKey)!!
                            present("key-item-$provider-$address") {NodeCollectionPage(vm,itemRoute,{backs++},{})}
                            await("Key item missing"){find("collection_item_save")!=null};record("key-item-$provider-$address")
                            editText("编辑名称","自有按键名称")
                            ui {val save=find("collection_item_save")!!.config[SemanticsActions.OnClick].action!!;save();save()}
                            await("Key item did not confirm"){item.closed && backs==1}
                            check(EditorCollections.entries(manager.value.trigger!!,address).first().name=="自有按键名称")
                            check(root.value==root.original)
                            runBlocking{manager.discard()};check(root.value==root.original)
                        } finally {runBlocking{if(!manager.closed)manager.discard();root.discard()}}
                    }
                    report.put(JSONObject().put("id","key-picker-and-collections").put("theme",theme).put("fontScale",fontScale)
                        .put("status","picker stale/duplicate actions; manual input; chord/sequence/nested member managers and items; parent cancel rollback"))
                    }
                    checkKeycollections()
                }
                if(includes("recentstates")) {
                    fun checkRecentstates() {
                    // Enumerate the actual newly registered UI branches; no capability is run.
                    val branchKeys=mapOf(
                        DeviceInteractions.WRITE to setOf("type"), DeviceInteractions.KEY to setOf("key","press"),
                        DeviceInteractions.VIBRATE to setOf("mode"), DeviceInteractions.MEDIA to setOf("target"),
                        StateConditions.CALENDAR to setOf("mode"))
                    val definitions=DeviceInteractions.definitions+SensorCapabilities.definitions+StateConditions.definitions
                    for(definition in definitions) {
                        val provider=definition.script!!.provider
                        val fields=definition.parameters.filter {it.key in branchKeys[provider].orEmpty() || (provider in SensorCapabilities.providers && it.key=="user")}
                        for(field in fields)for(choice in field.choices) {
                            if(field.key=="key" && choice!="CUSTOM")continue
                            val values=definition.parameters.associate {it.key to it.defaultValue}.toMutableMap()
                            values[field.key]=JsonPrimitive(choice)
                            if("packageName" in values)values["packageName"]=JsonPrimitive("com.hewei.hukori.target")
                            for((key,value) in mapOf("date" to "2026-11-20","startDate" to "2026-11-19","endDate" to "2026-11-21"))if(key in values)values[key]=JsonPrimitive(value)
                            for(component in listOf(false,true)) {
                                val node=if(component)ScriptNode(component=CapabilityRef(definition.id,definition.version,values))else definition.script!!.copy(configuration=values)
                                val id="recent-$provider-${field.key}-$choice-$component"
                                openNode(id,NodeFragment(definition.kind,node=node));expandSections();record(id)
                            }
                        }
                    }
                    val textDefinition=DeviceInteractions.definitions.single {it.script?.provider==DeviceInteractions.CLIP_TEXT}
                    openNode("recent-clipboard-multiple",NodeFragment(textDefinition.kind,node=textDefinition.script!!.copy(configuration=mapOf("text" to JsonPrimitive("第一行\n第二行")))))
                    record("recent-clipboard-multiple")
                    for(gesture in KeyGesture.entries) {
                        val config=KeyTriggerConfiguration(gesture=gesture,intercept=true,deviceMode=KeyDeviceMode.KEYBOARD_MOUSE,
                            steps=listOf(KeyChord(mode=KeyChordMode.HELD_PREFIX,members=listOf(KeyMember(button=KeyButton(code=24)),KeyMember(button=KeyButton(code=25))))))
                        val trigger=KeyTriggers.write(TriggerInstance(spec=TriggerSpec(provider=KeyTriggers.CHORD)),config)
                        openNode("recent-key-$gesture",NodeFragment(CapabilityKind.TRIGGER,trigger=trigger));expandSections();record("recent-key-$gesture")
                    }
                    for(scope in DisplayScope.entries) {
                        val spec=TriggerSpec(provider=TouchIdleTriggers.ID,configuration=mapOf("scope" to JsonPrimitive(scope.name),"displayIds" to JsonPrimitive("999")))
                        openNode("recent-touch-$scope",NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(spec=spec)));record("recent-touch-$scope")
                    }
                    for(enabled in listOf(false,true)) {
                        val spec=TriggerSpec(provider=ExternalTriggers.BROWSER,configuration=mapOf("openAfter" to JsonPrimitive(enabled.toString()),"browserPackage" to JsonPrimitive("com.hewei.hukori.target")))
                        openNode("recent-browser-$enabled",NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(spec=spec)));record("recent-browser-$enabled")
                    }
                    current?.let{runBlocking{it.discard()}};current=null
                    }
                    checkRecentstates()
                }
                if(includes("mainadditions")) {
                    val definitions = listOf(VariableTriggers.definition, NfcTriggers.definition, TriggerTags.definition) + ShortcutCapabilities.definitions
                    check(definitions.size == 5 && definitions.map { it.id }.distinct().size == 5)
                    val parentBefore = repo.edits.obtain(ruleId).working.value
                    for (definition in definitions) for (component in listOf(false, true)) {
                        val reference = CapabilityRef(definition.id, definition.version)
                        val fragment = if (definition.kind == CapabilityKind.TRIGGER)
                            NodeFragment(definition.kind, trigger = if (component) TriggerInstance(component = reference) else TriggerInstance(spec = requireNotNull(definition.trigger)))
                        else NodeFragment(definition.kind, node = if (component) ScriptNode(component = reference) else requireNotNull(definition.script))
                        val id = "main-addition-${definition.id}-$component"
                        openNode(id, fragment)
                        check(current!!.value == fragment && !current!!.modified) { "Opening changed $id" }
                        record(id)
                        val field = when (definition.id) {
                            VariableTriggers.definition.id -> "变量名称（留空为任意变量）" to "核查变量 English"
                            NfcTriggers.definition.id -> "UID（留空为任意标签）" to "01:23:45:67:89:AB"
                            TriggerTags.definition.id -> "触发器标签 *" to "核查标签 English"
                            else -> null
                        }
                        if (field != null) {
                            editText(field.first, field.second)
                            check(current!!.modified) { "UI edit did not update the owned child draft: $id" }
                            record("$id-filled")
                        }
                        // Do not tap NFC capture or execute either shortcut. This matrix
                        // verifies only the newly merged form and child-draft cancellation.
                        click("node_config_cancel")
                        await("Cancelled node draft remained live: $id") { current!!.closed }
                        check(repo.edits.obtain(ruleId).working.value == parentBefore) { "Cancelling $id changed the parent" }
                        report.put(JSONObject().put("id", "main-addition-cancel").put("capability", definition.id)
                            .put("component", component).put("theme", theme).put("fontScale", fontScale)
                            .put("status", "default and edited form; child cancel preserved parent; no capability executed"))
                    }
                    current = null
                }
                fun verifyDeviceDrafts() {
                    val original = parent.working.value
                    val template = requireNotNull(SystemControls.definition(DeviceAppControls.UNFREEZE))
                    for (component in listOf(false, true)) {
                        val node = if (component) ScriptNode(component = CapabilityRef(template.id, template.version))
                            else requireNotNull(template.script)
                        val edit = repo.edits.beginNode(ruleId, NodeFragment(template.kind, node = node), InsertionTarget(template.kind))
                        current = edit
                        var picker by mutableStateOf(false)
                        var closed by mutableStateOf(false)
                        var lateConfirm: (() -> Unit)? = null
                        present("device-app-draft-$component") {
                            if (picker) ApplicationPickerPage(vm, edit.key, { picker = false })
                            else if (!closed) CompositionLocalProvider(LocalOpenApplicationPicker provides { key ->
                                check(key == edit.key)
                                picker = true
                            }) {
                                NodeConfigurationSheet(vm, edit, callbackObserver = { _, confirm -> lateConfirm = confirm },
                                    closed = { closed = true })
                            }
                        }
                        clickText("选择应用")
                        val field = "reference_input_目标（每行一个）"
                        await("Child package input missing") { find(field) != null }
                        val expected = "$PACKAGE\ncom.hewei.hukori.fixture"
                        ui { check(find(field)!!.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(expected))) }
                        val orientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        if (!component) {
                            ui { activity!!.requestedOrientation = orientation }
                            await("Package draft lost on rotation") {
                                activity!!.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE &&
                                    find(field)?.config?.getOrElse(SemanticsProperties.EditableText) { AnnotatedString("") }?.text == expected
                            }
                            ui { activity!!.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
                            await("Package draft lost on portrait return") {
                                activity!!.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT &&
                                    find(field)?.config?.getOrElse(SemanticsProperties.EditableText) { AnnotatedString("") }?.text == expected
                            }
                        }
                        click("application_service_picker_save")
                        try {
                            await("Child confirmation did not return to the node") { !picker && find("node_config_cancel") != null }
                        } catch (failure: IllegalStateException) {
                            ui {
                                val input = find(field)?.config?.getOrNull(SemanticsProperties.EditableText)?.text
                                val saved = edit.value.node?.let { (it.component?.arguments ?: it.configuration)["packages"] }
                                val errors = texts().filter { it.contains("草稿") || it.contains("修改") || it.contains("包名") || it.contains("请选择") }
                                note("child confirmation component=$component picker=$picker closed=$closed " +
                                    "entered=${input == expected} applied=${saved == JsonPrimitive(expected)} messages=${errors.take(10)}")
                            }
                            throw failure
                        }
                        val updated = requireNotNull(edit.value.node)
                        check((updated.component?.arguments ?: updated.configuration)["packages"] == JsonPrimitive(expected))
                        check(parent.working.value == original)
                        var lateField: ((AnnotatedString) -> Boolean)? = null
                        val packageField = template.parameters.single { it.key == "packages" }
                        val packageLabel = packageField.label + if (packageField.required) " *" else ""
                        await("Parent package input missing after child confirmation") {
                            val input = find("reference_input_$packageLabel")
                            lateField = input?.config?.getOrNull(SemanticsActions.SetText)?.action
                            lateField != null && lateConfirm != null
                        }
                        click("node_config_cancel")
                        await("Parent cancel did not close its draft") { closed && edit.closed }
                        ui { lateConfirm?.invoke(); lateField?.invoke(AnnotatedString("fixture.late")) }
                        check(parent.working.value == original && repo.getRule(ruleId).actions == base.actions)
                        report.put(JSONObject().put("id", "child-confirm-parent-cancel-$component").put("theme", theme)
                            .put("fontScale", fontScale).put("rotated", !component).put("lateTextCallback", lateField != null)
                            .put("status", "passed"))
                    }
                    current = null
                }
                fun verifyDeviceKeyboard() {
                    check(PACKAGE == "com.hewei.hukori.deviceappcontrols.editorcheck")
                    ui { activity!!.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                    await("Landscape editor window missing") {
                        activity!!.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                    }
                    val providers = listOf(DeviceAppControls.WIFI, DeviceAppControls.FROZEN, DeviceAppControls.UNFREEZE)
                    for (provider in providers) for (component in listOf(false, true)) {
                        val definition = requireNotNull(SystemControls.definition(provider))
                        val wifi = provider == DeviceAppControls.WIFI
                        val key = if (wifi) "dbm" else requireNotNull(DeviceAppControls.targetField(provider, false))
                        val label = definition.parameters.single { it.key == key }.label
                        val value = if (wifi) "-68" else "com.hewei.hukori.fixture"
                        val conf = if (wifi) mapOf("unit" to JsonPrimitive("DBM")) else mapOf(key to JsonPrimitive(PACKAGE))
                        val node = if (component) ScriptNode(component = CapabilityRef(definition.id, definition.version, conf))
                            else requireNotNull(definition.script).copy(configuration = conf)
                        val id = "keyboard-$provider-${if (component) "component" else "native"}"
                        val before = parent.working.value
                        val edit = repo.edits.beginNode(ruleId, NodeFragment(definition.kind, node = node), InsertionTarget(definition.kind))
                        current = edit
                        var closed by mutableStateOf(false)
                        present(id) { if (!closed) NodeConfigurationSheet(vm, edit, closed = { closed = true }) }
                        fun located(tag: String) = nodes(true).last { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == tag }
                        // Keep geometry when a nested scroll owner or IME transition prevents visibility.
                        fun recordKeyboardGeometry(stage: String, tag: String) {
                            ui {
                                val found = located(tag)
                                val chain = JSONArray()
                                generateSequence(found.node) { it.parent }.forEach { n ->
                                    val vertical = n.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
                                    val horizontal = n.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange)
                                    chain.put(JSONObject().put("id", n.id)
                                        .put("tag", n.config.getOrElse(SemanticsProperties.TestTag) { "" })
                                        .put("size", n.size.toString()).put("position", n.positionInWindow.toString())
                                        .put("bounds", n.boundsInWindow.toString()).put("placed", isPlaced(n))
                                        .put("scrollBy", n.config.contains(SemanticsActions.ScrollBy))
                                        .put("scrollByOffset", n.config.contains(SemanticsActions.ScrollByOffset))
                                        .put("unclipped", n.layoutInfo.coordinates.boundsInWindow(clipBounds = false).toString())
                                        .put("vertical", vertical?.let { "${it.value()}/${it.maxValue()}" })
                                        .put("horizontal", horizontal?.let { "${it.value()}/${it.maxValue()}" }))
                                }
                                val inset = androidx.core.view.ViewCompat.getRootWindowInsets(found.root)
                                    ?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom ?: 0
                                val row = JSONObject().put("case", id).put("stage", stage).put("tag", tag)
                                    .put("uptimeMillis", SystemClock.uptimeMillis()).put("fontScale", scale).put("density", density).put("imeBottom", inset).put("ancestors", chain)
                                File(dir, "keyboard-geometry.jsonl").appendText(row.toString() + "\n")
                            }
                        }
                        fun verticalScrollOwner(node: SemanticsNode): SemanticsNode? =
                            generateSequence(node.parent) { it.parent }.firstOrNull {
                                it.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                                    it.config.contains(SemanticsActions.ScrollByOffset)
                            }
                        // Match the existing NodeConfigurationUiChecks viewport contract.
                        // Horizontal text scrolling is not the form's vertical viewport.
                        fun scrollViewport(scroll: SemanticsNode): Rect {
                            val coordinates = scroll.layoutInfo.coordinates
                            val parentPosition = coordinates.parentLayoutCoordinates?.positionInWindow() ?: Offset.Zero
                            return coordinates.boundsInParent().translate(parentPosition)
                                .intersect(coordinates.boundsInWindow())
                        }
                        fun keyboardSignature(tag: String): List<Any?> {
                            val target = located(tag)
                            val node = target.node
                            val scroll = verticalScrollOwner(node)
                            val axis = scroll?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
                            val imeBottom = androidx.core.view.ViewCompat.getRootWindowInsets(target.root)
                                ?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom ?: 0
                            return listOf(node.id, node.size, node.boundsInWindow,
                                node.layoutInfo.coordinates.boundsInWindow(clipBounds = false),
                                scroll?.id, scroll?.let(::scrollViewport), axis?.value(), axis?.maxValue(),
                                imeBottom, target.root.width, target.root.height)
                        }
                        // Sample actual window draws, after layout, with a bounded owned observer.
                        // Completion of ScrollByOffset alone does not prove the final layout drew.
                        fun awaitKeyboardDraws(tag: String) {
                            val done = CountDownLatch(1)
                            var failure: Throwable? = null
                            var signature: List<Any?>? = null
                            var stableSince = 0L
                            var stableDraws = 0
                            val samples = JSONArray()
                            lateinit var root: View
                            lateinit var observer: android.view.ViewTreeObserver
                            lateinit var frame: Choreographer.FrameCallback
                            val listener = android.view.ViewTreeObserver.OnDrawListener {
                                if (done.count > 0) try {
                                    check(located(tag).root === root) { "Keyboard window replaced while settling $id $tag" }
                                    val next = keyboardSignature(tag)
                                    val now = SystemClock.uptimeMillis()
                                    if (next != signature) {
                                        signature = next
                                        stableSince = now
                                        stableDraws = 0
                                    }
                                    stableDraws++
                                    samples.put(JSONObject().put("uptimeMillis", now).put("signature", next.toString()))
                                    if (stableDraws >= 3 && now - stableSince >= 200L) done.countDown()
                                } catch (error: Throwable) { failure = error; done.countDown() }
                            }
                            ui {
                                root = located(tag).root
                                observer = root.viewTreeObserver
                                frame = Choreographer.FrameCallback {
                                    if (done.count > 0) {
                                        root.invalidate()
                                        Choreographer.getInstance().postFrameCallback(frame)
                                    }
                                }
                                observer.addOnDrawListener(listener)
                                Choreographer.getInstance().postFrameCallback(frame)
                            }
                            try {
                                check(done.await(15, TimeUnit.SECONDS)) { "Keyboard draw geometry did not settle $id $tag" }
                                failure?.let { throw it }
                            } finally {
                                ui {
                                    Choreographer.getInstance().removeFrameCallback(frame)
                                    if (observer.isAlive) observer.removeOnDrawListener(listener)
                                }
                                File(dir, "keyboard-draws.jsonl").appendText(JSONObject().put("case", id)
                                    .put("tag", tag).put("samples", samples).put("stableDraws", stableDraws)
                                    .put("completed", done.count == 0L && failure == null).toString() + "\n")
                            }
                        }
                        fun reveal(tag: String, wholeControl: Boolean = false): Boolean {
                            awaitKeyboardDraws(tag)
                            recordKeyboardGeometry("before-reveal", tag)
                            var moved = false
                            try {
                                repeat(4) { pass ->
                                    var visible = false
                                    var delta = 0f
                                    var action: (suspend (Offset) -> Offset)? = null
                                    val record = JSONObject().put("case", id).put("tag", tag).put("pass", pass)
                                    ui {
                                        val node = located(tag).node
                                        val scroll = verticalScrollOwner(node)
                                        val viewport = scroll?.let(::scrollViewport)
                                        val unclipped = node.layoutInfo.coordinates.boundsInWindow(clipBounds = false)
                                        val clipped = node.boundsInWindow
                                        check(abs(unclipped.height - node.size.height) <= 1f &&
                                            abs(unclipped.width - node.size.width) <= 1f) {
                                            "Keyboard layout and semantics geometry differ $id $tag"
                                        }
                                        // A field that fits must be wholly visible. Oversized fields
                                        // still need the available viewport and at least 48dp.
                                        val required = if (wholeControl || viewport == null) node.size.height.toFloat()
                                            else minOf(node.size.height.toFloat(), viewport.height)
                                        check(required >= minOf(node.size.height.toFloat(), 48f * density) - 1f)
                                        visible = node.size.height > 0 && clipped.height >= required - 1f &&
                                            clipped.width >= node.size.width - 1f
                                        record.put("requiredHeightPx", required.toDouble()).put("visible", visible)
                                            .put("bounds", clipped.toString()).put("unclipped", unclipped.toString())
                                            .put("viewport", viewport?.toString()).put("scrollOwner", scroll?.id)
                                        if (!visible && scroll != null && viewport != null) {
                                            delta = when {
                                                unclipped.bottom > viewport.bottom -> unclipped.bottom - viewport.bottom
                                                unclipped.top < viewport.top -> unclipped.top - viewport.top
                                                clipped.height > 0 && clipped.top > unclipped.top + 1f -> unclipped.top - clipped.top
                                                clipped.height > 0 && clipped.bottom < unclipped.bottom - 1f -> unclipped.bottom - clipped.bottom
                                                else -> 0f
                                            }
                                            val axis = scroll.config[SemanticsProperties.VerticalScrollAxisRange]
                                            if (axis.reverseScrolling) delta = -delta
                                            action = scroll.config[SemanticsActions.ScrollByOffset]
                                            record.put("beforeScroll", axis.value().toDouble())
                                                .put("maxScroll", axis.maxValue().toDouble())
                                        }
                                        record.put("requestedY", delta.toDouble())
                                    }
                                    if (visible) {
                                        File(dir, "keyboard-scroll.jsonl").appendText(record.toString() + "\n")
                                        return moved
                                    }
                                    try {
                                        val scroll = checkNotNull(action) { "No vertical form scroll for $id $tag" }
                                        check(abs(delta) > 1f) { "No scroll progress can reveal $id $tag" }
                                        val consumed = runBlocking(androidx.compose.ui.platform.AndroidUiDispatcher.Main) {
                                            withTimeout(12_000) { scroll(Offset(0f, delta)) }
                                        }
                                        record.put("consumedY", consumed.y.toDouble())
                                        moved = moved || abs(consumed.y) > 0f
                                    } catch (timeout: TimeoutCancellationException) {
                                        throw IllegalStateException("Keyboard form scroll completion timed out $id $tag", timeout)
                                    } catch (cancelled: CancellationException) {
                                        // A concurrent IME bring-into-view can interrupt the owned
                                        // scroll. Re-resolve its owner on the next bounded pass.
                                        record.put("interrupted", cancelled.javaClass.simpleName)
                                    } finally {
                                        File(dir, "keyboard-scroll.jsonl").appendText(record.toString() + "\n")
                                    }
                                    awaitKeyboardDraws(tag)
                                }
                                error("Keyboard control remains clipped after completed scrolling $id $tag")
                            } finally { recordKeyboardGeometry("after-reveal", tag) }
                        }
                        fun captureKeyboard(tag: String, label: String): String {
                            lateinit var before: List<Any?>
                            ui { before = keyboardSignature(tag) }
                            recordKeyboardGeometry("before-screenshot", tag)
                            val screenshot = capture(label)
                            ui { check(keyboardSignature(tag) == before) { "Keyboard geometry changed during screenshot $id $tag" } }
                            recordKeyboardGeometry("after-screenshot", tag)
                            return screenshot
                        }
                        val field = "reference_input_$label"
                        await("Missing $field") { nodes(true).any { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == field } }
                        val minimumFieldHeight: (SemanticsNode) -> Float = { minOf(it.size.height.toFloat(), 48f * density) }
                        reveal(field)
                        lateinit var root: View
                        ui {
                            val input = located(field)
                            root = input.root
                            check(input.node.config[SemanticsActions.OnClick].action!!.invoke())
                        }
                        val ime = androidx.core.view.WindowInsetsCompat.Type.ime()
                        fun bottom() = androidx.core.view.ViewCompat.getRootWindowInsets(root)?.getInsets(ime)?.bottom ?: 0
                        ui { (app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                            .showSoftInput(root.findFocus(), android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT) }
                        await("Docked keyboard missing $id") { bottom() >= 100 * density }
                        ui { check(located(field).node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))) }
                        // Insets arrive before Miuix finishes resizing the dialog. The form can
                        // also switch scroll owners during that resize, so wait for the final
                        // keyboard-safe viewport before computing a single scroll distance.
                        var viewportSignature: List<Any?>? = null
                        var viewportStableSince = 0L
                        await("Docked keyboard viewport did not settle $id") {
                            val n = located(field).node
                            val scroll = verticalScrollOwner(n)
                            val viewport = scroll?.let(::scrollViewport)
                            val signature = listOf(scroll?.id ?: -1, viewport?.top, viewport?.bottom,
                                scroll?.size, bottom(), root.height)
                            val now = SystemClock.uptimeMillis()
                            if (signature != viewportSignature) {
                                viewportSignature = signature
                                viewportStableSince = now
                            }
                            bottom() >= 100 * density && viewport != null &&
                                viewport.height >= minimumFieldHeight(n) - 1f &&
                                viewport.bottom <= root.height - bottom() + 1f &&
                                now - viewportStableSince >= 200L
                        }
                        recordKeyboardGeometry("settled-ime-viewport", field)
                        val fieldScrolled = reveal(field)
                        ui {
                            val n = located(field).node
                            val layouts = mutableListOf<TextLayoutResult>()
                            check(n.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
                            check(layouts.isNotEmpty() && layouts.all { abs(it.layoutInput.density.fontScale - scale) < .01f })
                            check(n.config[SemanticsProperties.EditableText].text == value && bottom() >= 100 * density)
                        }
                        val fieldShot = captureKeyboard(field, "$id-field")
                        val actionsScrolled = reveal("node_config_cancel", wholeControl = true)
                        val geometry = JSONObject()
                        ui {
                            for (tag in listOf("node_config_cancel", "node_config_save")) {
                                val b = located(tag)
                                val frame = android.graphics.Rect().also { b.root.getWindowVisibleDisplayFrame(it) }
                                val screen = IntArray(2).also { b.root.getLocationOnScreen(it) }
                                val window = IntArray(2).also { b.root.getLocationInWindow(it) }
                                val box = b.node.boundsInWindow
                                check(box.height >= b.node.size.height - 1 && box.height >= 48 * density - 1 && box.width > 0f)
                                check(box.bottom + screen[1] - window[1] <= frame.bottom + 1)
                                geometry.put(tag, box.toString())
                            }
                            check(bottom() >= 100 * density)
                            geometry.put("imeBottomPx", bottom())
                        }
                        val actionShot = captureKeyboard("node_config_cancel", "$id-actions")
                        click("node_config_cancel")
                        await("Short-window cancel did not close $id") { closed && edit.closed }
                        check(parent.working.value == before && repo.getRule(ruleId).actions == base.actions)
                        current = null
                        report.put(JSONObject().put("id", id).put("theme", t).put("fontScale", scale).put("geometry", geometry)
                            .put("fieldScrolled", fieldScrolled).put("actionsScrolled", actionsScrolled)
                            .put("fieldScreenshot", fieldShot).put("actionsScreenshot", actionShot).put("status", "passed"))
                    }
                }
                if ("device-controls-keyboard" in requested) verifyDeviceKeyboard()
                fun verifyDeviceControlPress() {
                    if ("device-controls-press" !in requested) return
                    val parentBefore = parent.working.value
                    check(DeviceAppControls.definitions.size == 14)
                    fun revealPreference(label: String) {
                        repeat(20) {
                            var visible = false
                            ui {
                                val located = clickableLabel(label)
                                val bounds = located.node.boundsInWindow
                                visible = bounds.height >= located.node.size.height - 1f &&
                                    bounds.height >= 48f * density && bounds.width > 80f * density
                                if (!visible) {
                                    val scroller = generateSequence(located.node.parent) { it.parent }
                                        .firstOrNull { it.config.contains(SemanticsActions.ScrollBy) }
                                    checkNotNull(scroller) { "No scroll owner for clipped preference: $label" }
                                    check(scroller.config[SemanticsActions.ScrollBy].action?.invoke(0f, 180f * density) == true)
                                }
                            }
                            if (visible) return
                            SystemClock.sleep(150)
                        }
                        error("Preference remained clipped: $label")
                    }
                    for (definition in DeviceAppControls.definitions) {
                        val node = requireNotNull(definition.script)
                        val target = DeviceAppControls.targetField(node.provider, false)
                        val values = target?.let { mapOf(it to JsonPrimitive(PACKAGE)) }.orEmpty()
                        for (component in listOf(false, true)) {
                            val origin = if (component) "component" else "native"
                            val id = "device-controls-press-${node.provider}-$origin"
                            val body = if (component) ScriptNode(component = CapabilityRef(definition.id, definition.version, values))
                                else node.copy(configuration = values)
                            openNode(id, NodeFragment(definition.kind, node = body))
                            top()
                            val labels = when (node.provider) {
                                DeviceAppControls.NFC -> listOf("操作")
                                DeviceAppControls.POWER_MENU -> emptyList()
                                DeviceAppControls.REMOVE_TASKS -> listOf("移除范围", "选择应用")
                                DeviceAppControls.WIRED -> listOf("耳机类型", "状态是否满足")
                                DeviceAppControls.WIFI -> listOf("信号单位", "比较")
                                in DeviceAppControls.packageChanges -> listOf("选择应用")
                                in DeviceAppControls.packageConditions -> listOf("选择应用", "状态是否满足")
                                else -> listOf("状态是否满足")
                            }
                            val contour = if (node.provider == DeviceAppControls.REMOVE_TASKS) "surface" else "row"
                            fun verifyRows(rows: List<String>, suffix: String) {
                                for ((index, label) in rows.withIndex()) {
                                    revealPreference(label)
                                    val draftBefore = checkNotNull(current).value
                                    var rootsBefore = 0
                                    ui { rootsBefore = nodes().map { it.root }.distinct().size }
                                    press(label, contour, "$id-$suffix-$index")
                                    ui {
                                        check(checkNotNull(current).value == draftBefore) { "Cancelled press changed $label" }
                                        check(nodes().map { it.root }.distinct().size == rootsBefore) { "Cancelled press opened a child: $label" }
                                    }
                                    report.put(JSONObject().put("id", "$id-cancel-$suffix-$index")
                                        .put("provider", node.provider).put("origin", origin).put("label", label)
                                        .put("theme", theme).put("fontScale", fontScale)
                                        .put("screenshot", capture("cancel-$id-$suffix-$index"))
                                        .put("status", "real down/cancel preserved node draft and window ownership"))
                                }
                            }
                            verifyRows(labels, "default")
                            if (node.provider == DeviceAppControls.WIRED || node.provider == DeviceAppControls.WIFI) {
                                top()
                                measuredGap("$id-adjacent", { clickableLabel(labels[0]).node },
                                    { clickableLabel(labels[1]).node }, 0f)
                            }
                            if (node.provider == DeviceAppControls.REMOVE_TASKS) {
                                top()
                                clickText("移除范围")
                                clickText("全部任务")
                                verifyRows(listOf("移除范围", "选择排除应用", "保留可见前台应用"), "all-tasks")
                            }
                            if (node.provider == DeviceAppControls.POWER_MENU) {
                                report.put(JSONObject().put("id", "$id-preferences-not-applicable")
                                    .put("theme", theme).put("fontScale", fontScale)
                                    .put("reason", "This capability has no configuration preference; no power menu was executed"))
                            }
                            record(id)
                            check(parent.working.value == parentBefore) { "Press checks changed the parent command" }
                        }
                    }
                    current?.let { runBlocking { it.discard() } }
                    current = null
                    check(parent.working.value == parentBefore)
                }
                verifyDeviceControlPress()
                if ("device-controls-motion" in requested) {
                    val motionReport = DeviceControlsMotionChecks(
                        runner, repo, parent, ruleId, dir, theme, fontScale,
                        activity = { checkNotNull(activity) },
                        openNode = { id, fragment -> openNode(id, fragment); checkNotNull(current) },
                        clickText = { clickText(it) },
                        closeNode = { id ->
                            present("$id-closed") { }
                            current?.let { runBlocking { it.discard() } }
                            current = null
                        },
                    ).run()
                    for (index in 0 until motionReport.length()) report.put(motionReport.getJSONObject(index))
                }
                fun verifyCatalogForms() {
                    if ("device-app-controls" in requested || "all" in requested && PACKAGE == "com.hewei.hukori.deviceappcontrols.editorcheck") {
                        val before = parent.working.value
                        for (definition in DeviceAppControls.definitions) {
                            val node = requireNotNull(definition.script)
                            val target = DeviceAppControls.targetField(node.provider, false)
                            val values = target?.let { mapOf(it to JsonPrimitive(PACKAGE)) }.orEmpty()
                            for (component in listOf(false, true)) {
                                val id = "device-app-controls-${node.provider}-${if (component) "component" else "native"}"
                                val body = if (component) ScriptNode(component = CapabilityRef(definition.id, definition.version, values))
                                    else node.copy(configuration = values)
                                openNode(id, NodeFragment(definition.kind, node = body))
                                record(id)
                                if (node.provider == DeviceAppControls.WIFI || node.provider == DeviceAppControls.REMOVE_TASKS) {
                                    top()
                                    val wifi = node.provider == DeviceAppControls.WIFI
                                    clickText(if (wifi) "信号单位" else "移除范围")
                                    clickText(if (wifi) "dBm" else "全部任务")
                                    record("$id-alternate")
                                    val visible = report.getJSONObject(report.length() - 1).getJSONArray("visibleText")
                                    val texts = (0 until visible.length()).map(visible::getString)
                                    check((if (wifi) "信号强度（dBm）" else "选择排除应用") in texts)
                                    check((if (wifi) "等级（0–4）" else "选择应用") !in texts)
                                }
                            }
                        }
                        current?.let { runBlocking { it.discard() } }
                        current = null
                        check(parent.working.value == before) { "浏览或关闭设备与应用配置改动了父指令" }
                        if (t == "LIGHT" && scale == 1f) verifyDeviceDrafts()
                    }
                    if(includes("forms","sheets")) {
                        fun checkForms() {
                        for(d in BuiltinCapabilities.definitions.filter { it.script?.provider?.isNotEmpty()!=false }) {
                            val f=if(d.kind==CapabilityKind.TRIGGER) NodeFragment(d.kind,trigger=TriggerInstance(spec=d.trigger!!)) else NodeFragment(d.kind,node=d.script!!)
                            if(includes("sheets") && !includes("forms") && nodePresentation(f,null)!=NodePresentation.SHEET)continue
                            openNode(d.id,f);record(d.id)
                        }
                        current?.let { runBlocking { it.discard() } };current=null
                        }
                        checkForms()
                    }
                    if(includes("components", "controldefaults", "descriptiongroups")) {
                        fun checkComponents() {
                        val groupedHelpPrefixes = mapOf(
                            GestureCapabilities.START to "开始动作完成后录制继续存在",
                            GestureCapabilities.STOP to "会话 ID 留空时结束当前会话",
                            GestureCapabilities.TOGGLE to "结束时，会话 ID 留空表示结束当前会话",
                            GestureCapabilities.PLAY to "默认引用上一步保存结果的手势 ID",
                            GestureCapabilities.RECORDING to "匹配当前用户是否正在采集手势",
                            HukoriNetworkActions.HTTP to "每个请求都可独立编辑多个响应变量",
                            HukoriNetworkActions.DOWNLOAD to "后台模式返回已持久化的任务 ID",
                            VariableTriggers.ID to "新增、值或类型改变、删除时触发；",
                            NfcTriggers.ID to "系统发现标签时按 UID 匹配",
                            ScreenContent.MATCH to "省电模式合并密集变化",
                            "variable.global.names" to "获取全局变量 的全部名称",
                            "variable.command.names" to "获取当前指令参数 的全部名称",
                        )
                        val definitions = if (includes("components")) BuiltinCapabilities.definitions
                            else if (includes("descriptiongroups")) BuiltinCapabilities.definitions.filter {
                                (it.trigger?.provider ?: it.script?.provider) in groupedHelpPrefixes
                            }.also { check(it.size == groupedHelpPrefixes.size) }
                            else ControlCapabilities.definitions + WallpaperAction.definitions
                        for(d in definitions) {
                            val ref=CapabilityRef(d.id,d.version)
                            val fragment=if(d.kind==CapabilityKind.TRIGGER)NodeFragment(d.kind,trigger=TriggerInstance(component=ref))
                                else NodeFragment(d.kind,node=ScriptNode(component=ref))
                            val id="component-${d.id}"
                            openNode(id,fragment)
                            if (d.script?.provider in ControlCapabilities.providers + WallpaperAction.PROVIDER) {
                                ui {
                                    check(nodes().none { it.node.config.getOrElse(SemanticsProperties.EditableText) { AnnotatedString("") }.text == "null" }) {
                                        "Unset component default rendered as literal null: ${d.id}"
                                    }
                                    check(current!!.value == fragment && !current!!.modified) { "Opening changed component draft: ${d.id}" }
                                }
                            }
                            record(id)
                            val helpPrefix = groupedHelpPrefixes[d.trigger?.provider ?: d.script?.provider]
                            if (helpPrefix != null) {
                                ui {
                                    fun surfaceForText(matches: (String) -> Boolean): Pair<View, Int> {
                                        val text = nodes(includeUnplaced = true).single { located ->
                                            located.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }
                                                .any { matches(it.text) }
                                        }
                                        val surface = generateSequence(text.node) { it.parent }
                                            .firstOrNull { it.config.getOrElse(DescriptionBlock) { false } }
                                        check(surface != null) { "Description surface missing: ${d.id}" }
                                        return text.root to surface.id
                                    }
                                    // Preserve both full texts, but give adjacent help one surface.
                                    val summary = surfaceForText { it == d.description }
                                    val detail = surfaceForText { it.startsWith(helpPrefix) && it != d.description }
                                    check(summary == detail) { "Adjacent description surfaces remain separate: ${d.id}" }
                                    check(current!!.value == fragment && !current!!.modified) {
                                        "Description presentation changed the child draft: ${d.id}"
                                    }
                                }
                                report.put(JSONObject().put("id", "description-group").put("capability", d.id)
                                    .put("theme", theme).put("fontScale", fontScale)
                                    .put("status", "Both texts share one description surface; draft unchanged"))
                            }
                            if ("controldefaults" in requested && d.script?.provider in setOf(ControlCapabilities.RULE_ENABLED, WallpaperAction.PROVIDER)) {
                                val label = if (d.script!!.provider == ControlCapabilities.RULE_ENABLED) "自动指令 ID / 引用" else "图片地址 / 引用"
                                val key = if (d.script!!.provider == ControlCapabilities.RULE_ENABLED) "ruleId" else "image"
                                top();editText(label,"null")
                                ui { check(current!!.value.component!!.arguments[key] == kotlinx.serialization.json.JsonPrimitive("null")) }
                                record("$id-explicit-null-text")
                            }
                        }
                        current?.let{runBlocking{it.discard()}};current=null
                        }
                        checkComponents()
                    }
                }
                verifyCatalogForms()
                if(includes("themebranches")) {
                    fun checkThemebranches() {
                    for(style in BottomBarStyle.entries)for(blur in listOf(false,true)) {
                        val settings=AppearancePreferences(themeMode=t,blurEnabled=blur,bottomBar=BottomBarPreferences(style=style))
                        present("theme-$style-blur-$blur"){ThemeSettingsScreen(settings,{}, {})};record("theme-$style-blur-$blur")
                    }
                    }
                    checkThemebranches()
                }
                if(includes("transitions")) {
                    fun checkTransitions() {
                    fun frames(tag:String,mutate:()->Unit,requireSizeChange:Boolean=true):List<Float> {
                        val heights=mutableListOf<Float>()
                        ui {heights+=find(tag)?.boundsInRoot?.height ?: 0f;mutate()}
                        repeat(36){SystemClock.sleep(16);ui{heights+=find(tag)?.boundsInRoot?.height ?: 0f}}
                        val first=heights.first();val last=heights.last()
                        if(requireSizeChange) {
                            check(abs(last-first)>density){"No actual size change: $tag $heights"}
                            check(heights.any{it>minOf(first,last)+1f && it<maxOf(first,last)-1f}){"Abrupt size change: $tag $heights"}
                        }
                        check(heights.takeLast(5).all{abs(it-last)<=1f}){"Animation did not settle: $tag $heights"}
                        report.put(JSONObject().put("id",tag).put("theme",theme).put("fontScale",fontScale).put("frames",JSONArray(heights)).put("status","frame assertions passed"))
                        return heights
                    }
                    // The actual preference wrappers cross Box, FormFields,
                    // ParameterInputs and a disappearing slot. Measure every frame.
                    var between by mutableStateOf(true)
                    var help by mutableStateOf(false)
                    var assigned by mutableStateOf(false)
                    present("adjacency-motion") {
                        CompositionLocalProvider(LocalDialogDescription provides true) {
                            FormBlocks(Modifier.padding(12.dp)) {
                                Box { ParameterInputs(listOf(ParameterField("a","前项",type=ParameterType.CHOICE,choices=listOf("A"),defaultValue=JsonPrimitive("A"))),emptyMap()){} }
                                HukoriReveal(between, scene = HukoriDisclosureScene.DependentField,Modifier.testTag("adjacency_reveal")) {
                                    FormBlocks { if(help)HintText("用于打断连续选项的说明")else FormFields{EditorField("中间输入","内容") {}} }
                                }
                                Box { FormFields { FormSwitchPreference("后项",assigned,{assigned=it}) } }
                                FormPreferences(outlined=false) { MultiChoice(mapOf("one" to "一","two" to "二"),setOf("one"),"第三项"){} }
                            }
                        }
                    }
                    fun adjacentFrames(visible:Boolean,explanation:Boolean=false) {
                        val samples=JSONArray();val offsets=mutableListOf<Float>()
                        ui {help=explanation;between=visible}
                        repeat(40) {
                            SystemClock.sleep(16)
                            ui {
                                val a=clickableLabel("前项").node.boundsInWindow
                                val b=clickableLabel("后项").node.boundsInWindow
                                val h=find("adjacency_reveal")?.boundsInWindow?.height ?: 0f
                                val offset=(b.top-a.bottom)/density;offsets+=offset
                                val limit=if(explanation)12f else 6f
                                check(offset>=-.5f && offset<=h/density+2*limit+.6f){"Gap outlived shrinking content: height=$h offset=$offset"}
                                if(h==0f)check(abs(offset)<.6f){"Disposed reveal left a gap: $offset"}
                                samples.put(JSONObject().put("heightDp",h/density).put("distanceDp",offset))
                            }
                        }
                        check(offsets.takeLast(5).all{abs(it-offsets.last())<.6f}){"Adjacency animation failed to settle: $offsets"}
                        if(!visible)check(abs(offsets.last())<.6f)
                        report.put(JSONObject().put("id","adjacency-frames-$visible-$explanation").put("theme",theme).put("fontScale",fontScale).put("frames",samples).put("status","visible edges and final disposed frame passed"))
                    }
                    measuredGap("nested-field-before",{clickableLabel("前项").node},{fieldLabel("中间输入")},6f)
                    measuredGap("nested-field-after",{fieldLabel("中间输入")},{clickableLabel("后项").node},6f)
                    measuredGap("switch-multi-choice",{clickableLabel("后项").node},{clickableLabel("第三项").node},0f)
                    adjacentFrames(false);adjacentFrames(true);adjacentFrames(false)
                    adjacentFrames(true,true)
                    ui {
                        val description=nodes().map{it.node}.first{it.config.getOrElse(DescriptionBlock){false}}.boundsInWindow
                        check(abs((description.top-clickableLabel("前项").node.boundsInWindow.bottom)/density-12f)<.6f)
                        check(abs((clickableLabel("后项").node.boundsInWindow.top-description.bottom)/density-12f)<.6f)
                    }
                    adjacentFrames(false,true)
                    repeat(8){ui{between=!between};SystemClock.sleep(35)}
                    adjacentFrames(false,true)
                    record("adjacency-motion-settled",false)
                    var mode by mutableStateOf(false)
                    var text by mutableStateOf("保留输入")
                    present("form-motion") { FormBlocks(Modifier.padding(12.dp)) {
                        HukoriFormSwap(mode,Modifier.testTag("mode_height")) { shown ->
                            FormFields { EditorField(if(shown)"新模式" else "旧模式",text){text=it};Box(Modifier.height(if(shown)160.dp else 32.dp)) }
                        }
                    } }
                    var stale:((AnnotatedString)->Boolean)?=null
                    ui {stale=nodes().map{it.node}.first{it.config.contains(SemanticsActions.SetText)}.config[SemanticsActions.SetText].action}
                    frames("mode_height",{mode=true})
                    ui {stale?.invoke(AnnotatedString("迟到的输入"));check(text=="保留输入")}
                    val typing=frames("mode_height",{text="中文 ABC 123"},false)
                    check(typing.max()-typing.min()<density){"Typing animated field height"}
                    record("form-motion-final")
                    var rawVisible by mutableStateOf(true)
                    var rawText by mutableStateOf("原始内容")
                    present("raw-field-close") { HukoriReveal(rawVisible, scene = HukoriDisclosureScene.DependentField) {
                        HukoriTextField(rawText,{rawText=it},Modifier.testTag("raw_field"))
                    } }
                    ui {stale=nodes().map{it.node}.first{it.config.contains(SemanticsActions.SetText)}.config[SemanticsActions.SetText].action;rawVisible=false}
                    SystemClock.sleep(40)
                    ui {stale?.invoke(AnnotatedString("关闭后输入"));check(rawText=="原始内容"){"Closing raw field accepted input"}}
                    note("raw field rejected late input $theme $fontScale")
                    var screenshot by mutableStateOf(TriggerSpec(provider=ScreenshotTriggers.ID,configuration=mapOf("stage" to JsonPrimitive("SAVED"))))
                    present("screenshot-stage-motion") { Box(Modifier.width(280.dp).padding(12.dp)){FormBlocks{ScreenshotTriggerFields(screenshot){screenshot=it}}} }
                    frames("screenshot_stage_help",{screenshot=screenshot.copy(configuration=mapOf("stage" to JsonPrimitive("REQUESTED")))},false)
                    record("screenshot-stage-requested")
                    var middle by mutableStateOf(true)
                    present("reveal-motion") {FormBlocks(Modifier.padding(12.dp)) {
                        Box(Modifier.height(32.dp).testTag("reveal_before"))
                        HukoriReveal(middle, scene = HukoriDisclosureScene.DependentField,Modifier.testTag("reveal_height")){Box(Modifier.fillMaxWidth().height(120.dp))}
                        Box(Modifier.height(32.dp).testTag("reveal_after"))
                    }}
                    frames("reveal_height",{middle=false})
                    ui {check(abs((find("reveal_after")!!.boundsInRoot.top-find("reveal_before")!!.boundsInRoot.bottom)/density-12f)<1f)}
                    frames("reveal_height",{middle=true})
                    present("weekday-anchor") {FormPreferences {var selected by remember{mutableStateOf(TimeTriggers.weekdays.keys.toSet())};MultiChoice(TimeTriggers.weekdays,selected,"星期"){selected=it}}}
                    var anchor=0f
                    ui {anchor=nodes().map{it.node}.first{it.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{it.text=="星期"}}.boundsInWindow.top}
                    clickText("星期")
                    for(day in TimeTriggers.weekdays.values) {
                        clickText(day)
                        ui {val currentAnchor=nodes().map{it.node}.first{it.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{it.text=="星期"}}.boundsInWindow.top;check(abs(currentAnchor-anchor)<1f){"Weekday anchor moved"}}
                    }
                    record("weekday-empty-popup",false)
                    ui{activity!!.onBackPressedDispatcher.onBackPressed()}
                    present("time-mode-motion"){TimeMinuteField("时间","09:00","motion",{})}
                    click("time_open_motion");clickText("设置方式")
                    val sizes=frames("time_mode_content_motion",{
                        val textNode=nodes().map{it.node}.last{it.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{it.text=="输入"}}
                        check(generateSequence(textNode){it.parent}.first{it.config.contains(SemanticsActions.OnClick)}.config[SemanticsActions.OnClick].action!!.invoke())
                    })
                    record("time-mode-input")
                    editText("小时（0–23）","25");clickText("设置方式");clickText("滚轮")
                    check(find("time_hour_input_motion")!=null){"Invalid input was lost on wheel switch"}
                    click("time_cancel_motion")
                    }
                    checkTransitions()
                }
                if(zeroMotion) {
                    fun checkZeroMotion() {
                    var open by mutableStateOf(false)
                    var branch by mutableStateOf("A")
                    var height=0;var swapHeight=0
                    lateinit var state:HukoriDisclosureState
                    var actualScale=-1f
                    present("fold-zero-scale") {
                        actualScale=rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: -1f
                        state=rememberHukoriDisclosureState(open, HukoriDisclosureScene.FormSection)
                        Column {
                            HukoriReveal(state,Modifier.onSizeChanged{height=it.height}) {Box(Modifier.height(180.dp))}
                            HukoriFormSwap(branch,Modifier.onSizeChanged{swapHeight=it.height}){if(it=="A")Box(Modifier.height(100.dp))}
                        }
                    }
                    check(actualScale==0f){"Owned zero-scale context was not installed: $actualScale"}
                    val expansion=drawFrames("fold-zero-expand",{open=true},{JSONObject().put("height",height).put("progress",state.progress)},count=10)
                    check(expansion.drop(2).all{it.getDouble("progress")==1.0 && it.getInt("height")==height} && height>0)
                    val collapse=drawFrames("fold-zero-collapse-and-replace",{open=false;branch="EMPTY"},
                        {JSONObject().put("height",height).put("swapHeight",swapHeight).put("progress",state.progress)},count=10)
                    check(collapse.drop(2).all{it.getInt("height")==0 && it.getInt("swapHeight")==0 && it.getDouble("progress")==0.0})
                    for(scene in HukoriDisclosureScene.entries) {
                        var visible by mutableStateOf(false)
                        var live = 0; var size = 0
                        lateinit var sceneState: HukoriDisclosureState
                        present("fold-zero-${scene.name}") {
                            sceneState = rememberHukoriDisclosureState(visible, scene)
                            HukoriReveal(sceneState, Modifier.onSizeChanged { size = it.height }) {
                                DisposableEffect(Unit) { live++; onDispose { live-- } }
                                Box(Modifier.size(80.dp))
                            }
                        }
                        val entered = drawFrames("fold-zero-${scene.name}-enter", { visible = true },
                            { JSONObject().put("height", size).put("progress", sceneState.progress).put("live", live) })
                        check(entered.drop(2).all { it.getDouble("progress") == 1.0 && it.getInt("height") > 0 && it.getInt("live") == 1 })
                        val exited = drawFrames("fold-zero-${scene.name}-exit", { visible = false },
                            { JSONObject().put("height", size).put("progress", sceneState.progress).put("live", live) })
                        // Native visibility owns opacity. These are geometry/lifetime checks;
                        // a synthetic alpha value would not observe the rendered transition.
                        check(exited.drop(2).all { it.getInt("height") == 0 && it.getDouble("progress") == 0.0 && it.getInt("live") == 0 })
                    }
                    report.put(JSONObject().put("id", "fold-zero-native-opacity").put("theme", theme).put("fontScale", fontScale)
                        .put("status", "not-run: native opacity needs composited pixel evidence; geometry and lifetime are separate"))
                    note("zero MotionDurationScale snapped owned disclosure and replacement without changing phone settings")
                    }
                    checkZeroMotion()
                }
                if(includes("foldscenes")) {
                    fun checkFoldscenes() {
                    val scenes = DisclosureSceneChecks.run(density, ::present,
                        { id, mutate, probe, atFrame -> drawFrames(id, mutate, probe, atFrame) }, ::capture,
                        { id, area, offset, width, change -> DisclosurePixelChecks.compareHelp(activity!!, dir,
                            "$id-$theme-$fontScale", area, offset, width) { target -> ui { change(target) } } })
                    for (index in 0 until scenes.length()) report.put(scenes.getJSONObject(index)
                        .put("theme", theme).put("fontScale", fontScale))
                    note("foldscenes native Yimo recipe / semantic scenes / real help surface passed $theme $fontScale")
                    }
                    checkFoldscenes()
                }
                if(includes("foldhelp")) {
                    fun checkFoldhelp() {
                    // Exercise the migrated production helpers through their real callers.
                    fun helpVisible(prefix: String) = texts().any { it.startsWith(prefix) }
                    present("help-variable-declaration") { VariableDialog("", VariableValue(), {}, true, {}) { _, _ -> } }
                    clickText("类型"); clickText(VariableKind.OBJECT.label)
                    await("Object declaration help missing") { helpVisible("对象实例由脚本或动作写入") }
                    record("help-object-declaration", false)
                    clickText("类型"); clickText(VariableKind.STRING.label)
                    await("Object declaration help retained") { !helpVisible("对象实例由脚本或动作写入") }
                    clickText("取消")

                    var variableValues by mutableStateOf(mapOf<String, JsonElement>("name" to JsonPrimitive("对象")))
                    val variableRule = RuleDefinition(id=ruleId, name="场景测试", locals=mapOf("对象" to VariableKind.OBJECT.empty(), "文字" to VariableValue()))
                    present("help-variable-reference") {
                        FormBlocks(Modifier.padding(12.dp)) {
                            VariableCapabilityFields(vm, variableRule, "variable.local.set", emptyList(), variableValues) { variableValues=it }
                        }
                    }
                    await("Object reference help missing") { helpVisible("对象内容须引用上下文") }
                    record("help-object-reference", false)
                    editText("名称", "文字")
                    await("Object reference help retained") { !helpVisible("对象内容须引用上下文") }

                    val flowNode = FlowCapabilities.withSpec(ScriptNode(provider=FlowCapabilities.IF), FlowSpec(fallback=FlowBlock()))
                    val flowEdit=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=flowNode),InsertionTarget(CapabilityKind.ACTION))
                    try {
                        present("help-flow-parallel") {
                            NodeConfigurationPage(vm, flowEdit, {}, {}, {}, branchId="default")
                        }
                        click("flow_execution_options"); clickText("并发执行")
                        await("Parallel flow help missing") { helpVisible("动作读取同一入口快照") }
                        record("help-flow-parallel", false)
                        click("flow_execution_options"); clickText("顺序执行")
                        await("Parallel flow help retained") { !helpVisible("动作读取同一入口快照") }
                    } finally { runBlocking { flowEdit.discard() } }

                    val choice = DialogCapabilities.default(DialogKind.CHOICE)
                    var choiceNode by mutableStateOf(ScriptNode(provider=DialogCapabilities.provider(choice.kind), configuration=DialogCapabilities.config(choice)))
                    present("help-dialog-confirm") {
                        FormBlocks(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) { DialogActionFields(vm, choiceNode, { choiceNode=it }) }
                    }
                    clickText("显示底部确认按钮")
                    await("Top confirmation help missing") { helpVisible("确认入口显示在顶部") }
                    record("help-dialog-confirm", false)
                    clickText("显示底部确认按钮")
                    await("Top confirmation help retained") { !helpVisible("确认入口显示在顶部") }

                    var continuation by mutableStateOf(false)
                    present("help-description-continuation") {
                        FormBlocks(Modifier.padding(12.dp)) { HintText("原有说明", continuation=if(continuation)"条件性补充说明，背景保持全不透明。" else null) }
                    }
                    drawFrames("help-continuation-open", { continuation=true }, { JSONObject().put("visible", helpVisible("条件性补充说明")) })
                    record("help-description-continuation", false)
                    drawFrames("help-continuation-close", { continuation=false }, { JSONObject().put("visible", helpVisible("条件性补充说明")) })
                    check(!helpVisible("条件性补充说明") && "原有说明" in texts())
                    note("foldhelp real declaration / reference / parallel / confirmation / continuation callers passed $theme $fontScale")
                    }
                    checkFoldhelp()
                }
                if(includes("foldmotion")) {
                    fun checkFoldmotion() {
                    var open by mutableStateOf(false)
                    var shortOpen by mutableStateOf(false)
                    lateinit var shortMotion:HukoriDisclosureState
                    lateinit var longMotion:HukoriDisclosureState
                    var shortHeight=0;var longHeight=0
                    var naturalLong=0;var liveBodies=0
                    present("fold-shared-clock") {
                        HukoriMotionGroup {
                            shortMotion=rememberHukoriDisclosureState(shortOpen, HukoriDisclosureScene.DependentField)
                            longMotion=rememberHukoriDisclosureState(open, HukoriDisclosureScene.FormSection)
                            Column(Modifier.padding(12.dp)) {
                                Row(Modifier.fillMaxWidth().height(48.dp),horizontalArrangement=Arrangement.SpaceBetween) {
                                    Text("说明与分组 / 连续折叠")
                                    ExpansionChevron(longMotion)
                                }
                                HukoriReveal(shortMotion,Modifier.onSizeChanged{shortHeight=it.height}.testTag("fold_short")) {
                                    Box(Modifier.fillMaxWidth().height(48.dp).background(Color(0xFF738A9C)))
                                }
                                HukoriReveal(longMotion,Modifier.onSizeChanged{longHeight=it.height}.testTag("fold_long")) {
                                    DisposableEffect(Unit){liveBodies++;onDispose{liveBodies--}}
                                    Column(Modifier.fillMaxWidth().height(160.dp).background(Color(0xFF8C9EAF)).onSizeChanged{naturalLong=it.height}) {
                                        Text("文字保持原始字号，顶部保持原位。\n下边缘连续移动。",Modifier.testTag("fold_natural_text"))
                                    }
                                }
                                Text("后续内容",Modifier.testTag("fold_following"))
                            }
                        }
                    }
                    fun foldProbe()=JSONObject().put("shortHeight",shortHeight).put("longHeight",longHeight)
                        .put("naturalLong",naturalLong).put("shortProgress",shortMotion.progress).put("longProgress",longMotion.progress)
                        .put("opacitySource", "native-transition / not sampled by this geometry probe").put("liveBodies",liveBodies)
                    val expand=drawFrames("fold-shared-expand",{open=true;shortOpen=true},::foldProbe)
                    val full=expand.last().getDouble("longHeight")
                    check(full>100*density && expand.last().getInt("liveBodies")==1)
                    check(expand.any{it.getDouble("longHeight") in 1.0..(full-1)}){"Expansion skipped intermediate frames"}
                    // Native size and chevron transitions use different spring specs.
                    // Verify the public arrow endpoint and motion independently of height.
                    check(expand.last().getDouble("longProgress") == 1.0)
                    check(expand.any { it.getDouble("longProgress") in .01.. .99 }) {
                        "Chevron skipped intermediate frames"
                    }
                    val stableText=find("fold_natural_text")!!.boundsInRoot.height
                    val collapse=drawFrames("fold-shared-collapse",{open=false;shortOpen=false},::foldProbe)
                    check(collapse.zipWithNext().all{(a,b)->b.getInt("longHeight")<=a.getInt("longHeight")+1}){"Collapse was not monotonic"}
                    check(collapse.last().getInt("longHeight")==0 && collapse.last().getInt("liveBodies")==0){"Zero endpoint retained content or height"}
                    check(collapse.filter { it.getDouble("longHeight") < full }.all { it.getInt("liveBodies") == 0 }) {
                        "Captured exit retained a live editable body while shrinking"
                    }
                    val independent=drawFrames("fold-independent-retarget",{open=true;shortOpen=true},::foldProbe,
                        atFrame={index->if(index in listOf(4,7,10,13))shortOpen=!shortOpen},count=55)
                    check(independent.zipWithNext().all{(a,b)->b.getInt("longHeight")>=a.getInt("longHeight")}){"Another region reversed the long fold"}
                    check(independent.windowed(3).filter { it[1].getDouble("longProgress") in .05.. .95 }
                        .all { it.last().getInt("longHeight") > it.first().getInt("longHeight") }) {
                        "Retargeting the other region paused the long native transition"
                    }
                    drawFrames("fold-independent-reset",{open=false;shortOpen=false},::foldProbe)
                    var reversed=false
                    val reverse=drawFrames("fold-rapid-reversal",{open=true},::foldProbe,atFrame={
                        if(!reversed && longMotion.progress>.2f){open=false;reversed=true}
                        else if(reversed && !open && longMotion.progress<.14f)open=true
                    },count=55)
                    check(reversed && reverse.last().getDouble("longProgress")==1.0)
                    check(reverse.zipWithNext().all{(a,b)->abs(b.getInt("longHeight")-a.getInt("longHeight"))<full*.65}){"Reversal restarted at an endpoint"}
                    check(abs(find("fold_natural_text")!!.boundsInRoot.height-stableText)<1f){"Fold scaled text metrics"}
                    report.put(JSONObject().put("id","fold-shared-clock-contract").put("theme",theme).put("fontScale",fontScale)
                        .put("status","native height and chevron endpoints, disposal and reversal passed; opacity unverified").put("screenshot",capture("fold-shared-expanded")))

                    report.put(JSONObject().put("id", "fold-shared-native-opacity").put("theme", theme).put("fontScale", fontScale)
                        .put("status", "not-run: line-height fade cannot be inferred from the chevron progress"))

                    // A parent's exit freezes child replacements. Reopening must restore the
                    // newest branch without multiplying the parent's height by another animation.
                    var parentOpen by mutableStateOf(true)
                    var nestedMode by mutableStateOf("A")
                    lateinit var parentMotion:HukoriDisclosureState
                    var parentHeight=0
                    present("fold-nested") {
                        parentMotion=rememberHukoriDisclosureState(parentOpen, HukoriDisclosureScene.FormSection)
                        Column(Modifier.padding(12.dp)) {
                            Text("嵌套说明")
                            HukoriReveal(parentMotion,Modifier.onSizeChanged{parentHeight=it.height}) {
                                Column {
                                    HukoriReveal(true, scene = HukoriDisclosureScene.DependentField){Text("父区域负责这一次折叠")}
                                    HukoriFormSwap(nestedMode,Modifier.testTag("fold_nested_mode")){shown->
                                        Box(Modifier.fillMaxWidth().height(if(shown=="A")80.dp else 180.dp).background(Color(0xFF8293A4))) {Text(shown)}
                                    }
                                }
                            }
                        }
                    }
                    val parentFull=parentHeight
                    var reopened=false
                    val nested=drawFrames("fold-parent-child-reversal",{parentOpen=false;nestedMode="B"},
                        {JSONObject().put("height",parentHeight).put("progress",parentMotion.progress).put("open",parentOpen)},atFrame={
                            if(!reopened && parentMotion.progress<.55f){parentOpen=true;reopened=true}
                        },count=55)
                    check(reopened && nested.last().getDouble("progress")==1.0 && parentHeight>parentFull+80*density)
                    check(nested.zipWithNext().all{(a,b)->abs(b.getInt("height")-a.getInt("height"))<parentHeight*.7}){"Nested replacement jumped on reopen"}
                    check(find("fold_nested_mode")!=null && texts().contains("B"))

                    var branch by mutableStateOf("A")
                    var swapHeight=0
                    var liveLayers=0
                    var swapText by mutableStateOf("保持原始输入")
                    present("fold-replacement") {
                        FormBlocks(Modifier.padding(12.dp)) {
                            HukoriFormSwap(branch,Modifier.testTag("fold_swap").onSizeChanged{swapHeight=it.height}) {shown->
                                DisposableEffect(shown){liveLayers++;onDispose{liveLayers--}}
                                if(shown!="EMPTY") FormFields {
                                    HukoriTextField(swapText,{swapText=it},label="分支 $shown",modifier=Modifier.testTag("fold_swap_field_$shown"))
                                    Box(Modifier.fillMaxWidth().height(when(shown){"A","SAME"->48.dp;"B"->200.dp;else->104.dp}))
                                }
                            }
                        }
                    }
                    var staleSwap:((AnnotatedString)->Boolean)?=null
                    ui{staleSwap=find("fold_swap_field_A")!!.config[SemanticsActions.SetText].action}
                    var bSeen=false;var cSent=false
                    val swaps=drawFrames("fold-A-B-C",{branch="B"},
                        {JSONObject().put("height",swapHeight).put("layers",liveLayers).put("branch",branch)},atFrame={index->
                            if(index>=4 && !cSent){bSeen=liveLayers==2;branch="C";cSent=true}
                        },count=55)
                    check(bSeen && cSent && swaps.maxOf{it.getInt("layers")}<=2 && liveLayers==1){"Replacement accumulated layers: $swaps"}
                    ui{staleSwap?.invoke(AnnotatedString("迟到写入"));check(swapText=="保持原始输入")}
                    check(find("fold_swap_field_C")!=null && find("fold_swap_field_A")==null && find("fold_swap_field_B")==null)
                    val leaving=drawFrames("fold-content-to-empty",{branch="EMPTY"},{JSONObject().put("height",swapHeight)})
                    check(leaving.last().getInt("height")==0 && leaving.any{it.getInt("height") in 1 until leaving.first().getInt("height")})
                    val arriving=drawFrames("fold-empty-to-content",{branch="A"},{JSONObject().put("height",swapHeight)})
                    check(arriving.first().getInt("height")==0 && arriving.any{it.getInt("height") in 1 until swapHeight})
                    val equal=drawFrames("fold-equal-height",{branch="SAME"},{JSONObject().put("height",swapHeight).put("layers",liveLayers)})
                    check(equal.map{it.getInt("height")}.distinct().size<=2 && equal.any{it.getInt("layers")==2}){"Equal-height content moved its boundary"}

                    var panelKey by mutableStateOf("short")
                    var backwards by mutableStateOf(false)
                    var panelHeight=0
                    present("fold-helper-panel") {
                        HukoriPanelSwap(panelKey,backwards,Modifier.fillMaxWidth().padding(12.dp).onSizeChanged{panelHeight=it.height},contentKey={it}){shown->
                            Box(Modifier.fillMaxWidth().height(if(shown=="short")72.dp else 220.dp).background(Color(0xFF849BAC))){Text(shown)}
                        }
                    }
                    val panelForward=drawFrames("fold-panel-forward",{panelKey="long"},{JSONObject().put("height",panelHeight)})
                    check(panelForward.any{it.getInt("height") in (panelForward.first().getInt("height")+1) until panelHeight})
                    val panelBack=drawFrames("fold-panel-back",{backwards=true;panelKey="short"},{JSONObject().put("height",panelHeight)})
                    check(panelBack.last().getInt("height")==panelForward.first().getInt("height"))

                    var heightKey by mutableStateOf(0)
                    var naturalHeight by mutableStateOf(72.dp)
                    var width by mutableStateOf(280.dp)
                    var keyedHeight=0
                    // Outer observer reads the viewport, not the child's natural height.
                    present("fold-keyed-height") {
                        Box(Modifier.width(width).onSizeChanged{keyedHeight=it.height}.hukoriAnimatedHeight(heightKey)) {
                            Box(Modifier.fillMaxWidth().height(naturalHeight).background(Color(0xFF8DA4B5)))
                        }
                    }
                    val keyed=drawFrames("fold-keyed-resize",{heightKey++;naturalHeight=210.dp},{JSONObject().put("height",keyedHeight)})
                    check(keyed.any{it.getInt("height") in (keyed.first().getInt("height")+1) until keyedHeight})
                    val typing=drawFrames("fold-unkeyed-content-change",{naturalHeight=250.dp},{JSONObject().put("height",keyedHeight)})
                    check(typing.drop(1).map{it.getInt("height")}.distinct().size==1){"Unkeyed typing animated height"}
                    val constrained=drawFrames("fold-host-constraint-change",{width=240.dp;naturalHeight=160.dp},{JSONObject().put("height",keyedHeight)})
                    check(constrained.drop(1).map{it.getInt("height")}.distinct().size==1){"Host constraints animated height"}

                    // Real field focus plus a captured old InputConnection callback.
                    var fieldOpen by mutableStateOf(true)
                    var input by mutableStateOf("原始内容")
                    val focus=FocusRequester()
                    var fieldHeight=0
                    present("fold-focus-exit") {
                        HukoriReveal(fieldOpen, scene = HukoriDisclosureScene.DependentField,Modifier.onSizeChanged{fieldHeight=it.height}) {
                            HukoriTextField(input,{input=it},Modifier.focusRequester(focus).testTag("fold_focus_field"))
                        }
                    }
                    var staleInput:((AnnotatedString)->Boolean)?=null
                    ui{staleInput=find("fold_focus_field")!!.config[SemanticsActions.SetText].action;focus.requestFocus()}
                    await("Field did not receive focus"){find("fold_focus_field")?.config?.getOrElse(SemanticsProperties.Focused){false}==true}
                    val exit=drawFrames("fold-focus-and-late-input-exit",{fieldOpen=false},
                        {JSONObject().put("height",fieldHeight).put("visibleInput",find("fold_focus_field")!=null).put("text",input)},atFrame={index->
                            if(index>=3)staleInput?.invoke(AnnotatedString("关闭后的输入"))
                        })
                    check(exit.drop(3).none{it.getBoolean("visibleInput")} && input=="原始内容" && fieldHeight==0)
                    report.put(JSONObject().put("id","fold-input-lifecycle").put("theme",theme).put("fontScale",fontScale)
                        .put("status","focus and semantics retired; old field callback rejected during and after disposal"))
                    note("foldmotion shared/nested/reversal/swap/panel/keyed/focus passed $theme $fontScale")
                    }
                    checkFoldmotion()
                }
                if(includes("foldpages")) {
                    fun checkFoldpages() {
                    for(command in listOf(true,false)) {
                        val id="$ruleId-fold-command-$command-$t-$scale"
                        val rule=newCommandDefinition(command).copy(id=id,name="折叠体验验证",
                            description=(1..8).joinToString("\n"){"第 $it 行说明 / 保持原字号与圆角"})
                        val edit=repo.edits.open(id,rule,false);runBlocking{edit.declineRecovery()}
                        present("fold-command-$command"){CommandEditor(vm,Route.Editor(id,command),{}, {})}
                        await("Description field missing"){find("command_description")!=null}
                        capture("fold-command-$command-expanded")
                        fun toggle(){check(find("command_description_toggle")!!.config[SemanticsActions.OnClick].action!!.invoke())}
                        fun probe():JSONObject {
                            val body=find("command_description")
                            return JSONObject().put("descriptionHeight",body?.boundsInRoot?.height ?: 0f)
                                .put("followingTop",find("section_title_ACTION")?.boundsInRoot?.top ?: 0f)
                        }
                        val close=drawFrames("fold-command-$command-close",::toggle,::probe)
                        check(close.last().getDouble("descriptionHeight")==0.0 && !edit.modified)
                        drawFrames("fold-command-$command-open",::toggle,::probe)
                        check(find("command_description")!=null && !edit.modified)
                        runBlocking{edit.discard()}
                    }
                    var searchOpen by mutableStateOf(true)
                    var searching=false
                    var searchHeight=0
                    var native by mutableStateOf<CodeEditor?>(null)
                    present("fold-real-editor-search") {
                        Column(Modifier.fillMaxSize()) {
                            HukoriReveal(searchOpen, scene = HukoriDisclosureScene.FormSection,Modifier.onSizeChanged{searchHeight=it.height}) {
                                EditorSearch(native,true,{searching=it}){searchOpen=false}
                            }
                            androidx.compose.ui.viewinterop.AndroidView(factory={context->
                                CodeEditor(context).also{it.setText("sample sample sample");native=it}
                            },modifier=Modifier.weight(1f).fillMaxWidth())
                        }
                    }
                    await("Owned native editor missing"){native!=null && find("editor_search_query")!=null}
                    ui{check(find("editor_search_query")!!.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("sample")))}
                    await("Search results missing"){searching && native!!.searcher.hasQuery() && native!!.searcher.matchedPositionCount==3}
                    fun replaceToggle(){check(find("editor_replace_toggle")!!.config[SemanticsActions.OnClick].action!!.invoke())}
                    val replacing=drawFrames("fold-real-editor-replace-open",::replaceToggle,{JSONObject().put("height",searchHeight)})
                    check(replacing.last().getInt("height")>replacing.first().getInt("height")+20*density)
                    await("Replacement focus missing"){find("editor_replace_query")?.config?.getOrElse(SemanticsProperties.Focused){false}==true}
                    var stale:((AnnotatedString)->Boolean)?=null
                    ui{stale=find("editor_replace_query")!!.config[SemanticsActions.SetText].action}
                    drawFrames("fold-real-editor-replace-close",::replaceToggle,{JSONObject().put("height",searchHeight)},atFrame={index->
                        if(index>=3)stale?.invoke(AnnotatedString("迟到替换"))
                    })
                    check(find("editor_replace_query")==null)
                    drawFrames("fold-real-editor-replace-reopen",::replaceToggle,{JSONObject().put("height",searchHeight)})
                    check(find("editor_replace_query")!!.config.getOrElse(SemanticsProperties.EditableText){AnnotatedString("")}.text.isEmpty())
                    ui{stale=find("editor_search_query")!!.config[SemanticsActions.SetText].action}
                    drawFrames("fold-real-editor-search-exit",{searchOpen=false},{JSONObject().put("height",searchHeight).put("searching",searching)},atFrame={index->
                        if(index>=3)stale?.invoke(AnnotatedString("late"))
                    })
                    check(!searching && searchHeight==0 && !native!!.searcher.hasQuery())
                    ui{stale?.invoke(AnnotatedString("after disposal"));check(!searching && !native!!.searcher.hasQuery())}
                    ui{native!!.release()}
                    report.put(JSONObject().put("id","fold-real-editor-search-lifecycle").put("theme",theme).put("fontScale",fontScale)
                        .put("status","native search / replace expansion, focus return, stale input rejection and search cleanup passed"))

                    val panel="目标"
                    var groupOpen by mutableStateOf(false)
                    present("fold-real-section") {
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
                            FormSection(panel,expanded=groupOpen,onExpandedChange={groupOpen=it}) {
                                FormFields {repeat(4){EditorField("字段 ${it+1}","当前内容") {}}}
                                HintText("说明保持原有背景与间距。")
                            }
                        }
                    }
                    val section=drawFrames("fold-section-open",{groupOpen=true},{JSONObject().put("open",groupOpen).put("fields",texts().count{it.startsWith("字段")})})
                    check(section.last().getInt("fields")==4)
                    capture("fold-section-expanded")
                    drawFrames("fold-section-close",{groupOpen=false},{JSONObject().put("fields",texts().count{it.startsWith("字段")})})
                    check(texts().none{it.startsWith("字段")})
                    note("foldpages actual command descriptions / native editor search / FormSection passed $theme $fontScale")
                    }
                    checkFoldpages()
                }
                if(includes("foldpixels")) {
                    fun checkFoldpixels() {
                    var branch by mutableStateOf("A")
                    present("fold-pixels") {
                        Box(Modifier.fillMaxSize().background(Color.White).padding(top = 100.dp, start = 20.dp)) {
                            HukoriFormSwap(branch, Modifier.width(160.dp).testTag("fold_pixel_panel")) { shown ->
                                Column(Modifier.fillMaxWidth().height(100.dp)) {
                                    Spacer(Modifier.height(if (shown == "A") 0.dp else 40.dp))
                                    Box(Modifier.fillMaxWidth().height(20.dp).background(if (shown == "A") Color.Red else Color.Green))
                                }
                            }
                        }
                    }
                    SystemClock.sleep(500)
                    var area = android.graphics.Rect()
                    ui { val r = find("fold_pixel_panel")!!.boundsInWindow
                        area = android.graphics.Rect(r.left.toInt(), r.top.toInt(), r.right.toInt(), r.bottom.toInt()) }
                    val pixels = DisclosurePixelChecks.check(activity!!, dir, "fold-pixels-$theme-$fontScale", area, density) { target -> ui { branch = target } }
                    report.put(pixels.put("theme", theme).put("fontScale", fontScale))
                    note("foldpixels composited opacity and reversal passed $theme $fontScale")
                    }
                    checkFoldpixels()
                }
                if(includes("foldinteraction")) {
                    fun checkFoldinteraction() {
                    // Real pointer input, independent of accessibility's programmatic click.
                    fun touchDescriptionButton(tag: String, id: String, cancel: Boolean = false) {
                        SystemClock.sleep(500)
                        lateinit var located: Located
                        ui { located = nodes().last { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == tag } }
                        val box = located.node.boundsInRoot
                        check(abs(box.width - 40 * density) <= 1 && abs(box.height - 40 * density) <= 1)
                        val title = find("command_title")!!.boundsInRoot
                        check(box.left >= title.left && box.right <= title.right + 1 &&
                            box.top >= title.top && box.bottom <= title.bottom + 1) {
                            "Description toggle must stay inside the title: $box / $title"
                        }
                        val origin = IntArray(2); ui { located.root.getLocationOnScreen(origin) }
                        val x = box.left + origin[0] + box.width * .42f
                        val y = box.center.y + origin[1]
                        var downAt = 0L
                        fun send(action: Int) {
                            val now = SystemClock.uptimeMillis()
                            if (action == android.view.MotionEvent.ACTION_DOWN) downAt = now
                            val event = android.view.MotionEvent.obtain(downAt, now, action, x, y, 0)
                                .apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                            try { check(runner.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
                        }
                        val before = checkNotNull(runner.uiAutomation.takeScreenshot())
                        val beforeName = "${serial++}-$id-before-$theme-$fontScale.png"
                        File(dir, beforeName).outputStream().use { before.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        var ended = false
                        try {
                            send(android.view.MotionEvent.ACTION_DOWN)
                            // LazyColumn delays its press interaction until the tap/scroll
                            // decision. Observe actual draws after delivery; encoding the
                            // before screenshot must not age the synthetic DOWN timestamp.
                            val heldFrames = mutableListOf<Long>()
                            val pressedDrawn = CountDownLatch(1)
                            var firstDraw = 0L
                            var frameTime = 0L
                            lateinit var pressFrame: Choreographer.FrameCallback
                            ui {
                                pressFrame = Choreographer.FrameCallback { time ->
                                    frameTime = time; drawTick++; activity!!.window.decorView.invalidate()
                                    if (pressedDrawn.count > 0) Choreographer.getInstance().postFrameCallback(pressFrame)
                                }
                                afterDraw = {
                                    if (frameTime != 0L && heldFrames.lastOrNull() != frameTime) {
                                        if (firstDraw == 0L) firstDraw = frameTime
                                        heldFrames += frameTime
                                        if (heldFrames.size >= 8 && frameTime-firstDraw >= 300_000_000L) pressedDrawn.countDown()
                                    }
                                }
                                Choreographer.getInstance().postFrameCallback(pressFrame)
                            }
                            try { check(pressedDrawn.await(3, TimeUnit.SECONDS)) { "Description press did not draw" } }
                            finally { ui { Choreographer.getInstance().removeFrameCallback(pressFrame); afterDraw=null } }
                            val pressed = checkNotNull(runner.uiAutomation.takeScreenshot())
                            val pressedName = "${serial++}-$id-pressed-$theme-$fontScale.png"
                            File(dir, pressedName).outputStream().use { pressed.compress(Bitmap.CompressFormat.PNG, 100, it) }
                            fun difference(dx: Float, dy: Float): Int {
                                val px = (box.left + origin[0] + dx * density).toInt()
                                val py = (box.top + origin[1] + dy * density).toInt()
                                val a = before.getPixel(px, py); val b = pressed.getPixel(px, py)
                                return maxOf(abs(android.graphics.Color.red(a) - android.graphics.Color.red(b)),
                                    abs(android.graphics.Color.green(a) - android.graphics.Color.green(b)),
                                    abs(android.graphics.Color.blue(a) - android.graphics.Color.blue(b)))
                            }
                            // Sample the circle above its glyph, which must not mask the indication.
                            val inner = difference(20f, 4f); val corner = difference(1f, 1f)
                            pressed.recycle()
                            check(inner >= 3 && corner <= 2) { "Description button press is missing or square: $inner / $corner" }
                            send(if (cancel) android.view.MotionEvent.ACTION_CANCEL else android.view.MotionEvent.ACTION_UP)
                            ended = true
                            report.put(JSONObject().put("id", id).put("theme", theme).put("fontScale", fontScale)
                                .put("heightDp", box.height / density).put("widthDp", box.width / density)
                                .put("innerDelta", inner).put("cornerDelta", corner).put("cancelled", cancel)
                                .put("heldDrawFrames", heldFrames.size).put("heldDrawMillis", (heldFrames.last()-heldFrames.first())/1_000_000.0)
                                .put("before", beforeName).put("pressed", pressedName))
                        } finally {
                            if (!ended) send(android.view.MotionEvent.ACTION_CANCEL)
                            before.recycle()
                        }
                        SystemClock.sleep(600)
                    }
                    for (direct in listOf(false, true)) {
                        val id = "$ruleId-heading-$direct-$t-$scale"
                        val definition = newCommandDefinition(direct).copy(id = id, name = "描述交互验证")
                        val draft = repo.edits.open(id, definition, false); runBlocking { draft.declineRecovery() }
                        present("description-heading-$direct") { CommandEditor(vm, Route.Editor(id, direct), {}, {}) }
                        await("Title description toggle missing") { find("command_description_toggle") != null }
                        check(find("command_description") == null && !draft.modified)
                        check(nodes().none { it.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == "描述（可选）" } })
                        // Establish the fully laid-out title after async draft restore
                        // and native input/scroll placement, before comparing heights.
                        top()
                        val titleBefore = find("command_title")!!.boundsInRoot
                        val nextTitle = find(if (direct) "section_title_ACTION" else "section_title_TRIGGER")!!.boundsInRoot
                        check(nextTitle.top - titleBefore.bottom < 24 * density) { "An extra description row still occupies space" }
                        touchDescriptionButton("command_description_toggle", "description-$direct-cancel", cancel = true)
                        check(find("command_description") == null && !draft.modified)
                        touchDescriptionButton("command_description_toggle", "description-$direct-open")
                        await("Title button did not expand description") { find("command_description") != null }
                        val titleAfter = find("command_title")!!.boundsInRoot
                        report.put(JSONObject().put("id","description-title-geometry").put("before",titleBefore.toString()).put("after",titleAfter.toString()))
                        check(abs(titleAfter.height - titleBefore.height) <= 1) { "Description changed title height: $titleBefore / $titleAfter" }
                        check(!find("command_description")!!.config.getOrElse(SemanticsProperties.Focused) { false })
                        check(!draft.modified)
                        val beforeRotation = activity
                        ui { activity!!.recreate() }
                        await("Description presentation lost on recreation") { activity !== beforeRotation && find("command_description") != null }
                        check(!draft.modified)
                        touchDescriptionButton("command_description_toggle", "description-$direct-close")
                        check(find("command_description") == null && !draft.modified)
                        runBlocking { draft.discard() }
                    }

                    // Exercise the real destination and retained parent through HukoriApp.
                    val referenceState = DialogHostState(connected = true, levels = listOf(
                        DialogWindowLevel(2038, "TYPE_APPLICATION_OVERLAY", 12, true),
                        DialogWindowLevel(2015, "TYPE_SECURE_SYSTEM_OVERLAY", 20, false, "仅系统宿主可用"),
                        DialogWindowLevel(2003, "TYPE_SYSTEM_ALERT", 10, true),
                    ))
                    val originalRuntime = repo.runtime.value
                    repo.runtime.value = EditorUiChecks.FakeRuntime(repo).apply {
                        protocol = RuntimeWindows.MIN_RUNTIME_VERSION; dialogState = referenceState
                    }
                    val node = ScriptNode(provider = DialogCapabilities.provider(DialogKind.INPUT),
                        configuration = DialogCapabilities.config(DialogCapabilities.default(DialogKind.INPUT)))
                    val nodeEdit = repo.edits.beginNode(ruleId, NodeFragment(CapabilityKind.ACTION, node = node), InsertionTarget(CapabilityKind.ACTION))
                    try {
                        present("reference-navigation") { HukoriApp(vm, initialRoute = Route.CapabilityInstance(nodeEdit.key, nodeEdit.id, nodeEdit.kind)) }
                        await("Node form missing") { find("reference_input_标题") != null }
                        ui { check(find("reference_input_标题")!!.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("仅保存在节点草稿"))) }
                        val beforeReference = nodeEdit.value
                        check(nodeEdit.modified)
                        var visible = false
                        repeat(24) {
                            if (!visible) {
                                ui {
                                    val link = find("window_reference_open")
                                    visible = link != null && link.boundsInWindow.height >= link.size.height - 1 && link.boundsInWindow.height > 40 * density
                                    if (!visible) nodes().map { it.node }.firstOrNull { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
                                        ?.config?.get(SemanticsActions.ScrollBy)?.action?.invoke(0f, 180 * density)
                                }
                                SystemClock.sleep(150)
                            }
                        }
                        check(visible) { "Reference entry did not become visible" }
                        SystemClock.sleep(600)
                        val linkTop = find("window_reference_open")!!.boundsInWindow.top
                        click("window_reference_open")
                        await("Actual reference destination missing") { find("window_reference_2015") != null }
                        check(nodeEdit.value == beforeReference && !nodeEdit.closed && parent.working.value.actions.isEmpty())
                        ui { check(find("window_reference_search")!!.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("2038"))) }
                        await("Reference number filter missing") { find("window_reference_2038") != null && find("window_reference_2015") == null }
                        val old = activity; ui { activity!!.recreate() }
                        await("Reference route/query lost on recreation") {
                            activity !== old && find("window_reference_2038") != null && find("window_reference_2015") == null &&
                                find("window_reference_search")?.config?.getOrElse(SemanticsProperties.EditableText) { AnnotatedString("") }?.text == "2038"
                        }
                        capture("reference-query-after-recreation")
                        clickDescription("返回")
                        await("Reference did not return to node") { find("window_reference_open") != null && find("window_reference_search") == null }
                        SystemClock.sleep(700)
                        check(abs(find("window_reference_open")!!.boundsInWindow.top - linkTop) < 2) { "Parent scroll position changed after reference" }
                        check(nodeEdit.value == beforeReference && !nodeEdit.closed && parent.working.value.actions.isEmpty())
                        capture("reference-return-keeps-scroll")
                        clickDescription("返回")
                        await("Dirty parent did not ask to discard") { find("node_discard_confirm") != null }
                        clickText("继续编辑")
                        check(!nodeEdit.closed && nodeEdit.value == beforeReference)
                        report.put(JSONObject().put("id", "reference-route-query-recreation-return-draft-scroll").put("theme", theme).put("fontScale", fontScale)
                            .put("linkTopBefore", linkTop).put("linkTopAfter", find("window_reference_open")!!.boundsInWindow.top)
                            .put("status", "actual HukoriApp route, query recreation, parent draft and scroll retained; runtime metadata is an owned fixture"))
                        present("reference-navigation-finished") { Text("参考页验收完成") }
                    } finally {
                        repo.runtime.value = originalRuntime
                        runBlocking { nodeEdit.discard() }
                    }
                    note("foldinteraction pointer/cancel/focus/recreation and actual reference navigation passed $theme $fontScale")
                    }
                    checkFoldinteraction()
                }
                if(includes("foldforms")) {
                    fun checkFoldforms() {
                    fun animatorScale() = android.provider.Settings.Global.getFloat(app.contentResolver,
                        android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
                    val startScale = animatorScale()
                    check(startScale == 1f) { "Long form movement requires the normal animation scale, device reports $startScale" }
                    // The user's named examples use the actual form renderers. Fold buttons
                    // must only change presentation, leaving the isolated node draft intact.
                    val inputNode=ScriptNode(provider=InputActions.TEXT,configuration=mapOf("text" to JsonPrimitive("原始输入")))
                    val inputEdit=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=inputNode),InsertionTarget(CapabilityKind.ACTION))
                    present("fold-input-text-target") {
                        FormBlocks(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
                            InputActionFields(vm,inputEdit,InputActions.TEXT,inputEdit.value.node!!.configuration) {
                                inputEdit.update(inputEdit.value.copy(node=inputEdit.value.node!!.copy(configuration=it)))
                            }
                        }
                    }
                    fun sectionNode(title: String): SemanticsNode {
                        val heading = requireNotNull(find("form_section_$title")) { "Missing heading for $title" }
                        return generateSequence(heading) { it.parent }.first {
                            it.config.getOrElse(FormContentKindKey) { "" } == FormContentKind.SECTION.name
                        }
                    }
                    fun toggleSection(title:String) {check(find("form_section_$title")!!.config[SemanticsActions.OnClick].action!!.invoke())}
                    fun foldSection(title: String) {
                        // Resolving every window's full semantics tree on every draw competes
                        // with the animation. Sample the actual section's live layout instead.
                        lateinit var section: SemanticsNode
                        ui { section = sectionNode(title) }
                        fun probe(): JSONObject {
                            check(section.layoutInfo.isAttached && section.layoutInfo.isPlaced)
                            return JSONObject().put("height", section.size.height)
                        }
                        fun visibleMovement(frames:List<JSONObject>, opening:Boolean) {
                            val low=frames.minOf{it.getDouble("height")}
                            val span=frames.maxOf{it.getDouble("height")}-low
                            check(span>100*density){"Actual $title must contain a long form"}
                            val steps=frames.drop(1).map {
                                val fraction=(it.getDouble("height")-low)/span
                                (if(opening)fraction else 1.0-fraction) to it.getLong("frameTimeNanos")
                            }
                            val main=steps.filter{it.first in .1.. .9}
                            check(main.size>=7){"Actual $title fold skipped its visible middle: $steps"}
                            val mainMillis=(main.last().second-main.first().second)/1_000_000.0
                            check(mainMillis>=140.0){"Actual $title fold looked like an instant switch: $mainMillis ms"}
                            report.put(JSONObject().put("id","fold-visible-$title-${if(opening)"open" else "close"}")
                                .put("theme",theme).put("fontScale",fontScale).put("middleFrames",main.size)
                                .put("middleMillis",mainMillis).put("status","visible 10–90% folding interval passed"))
                        }
                        val open=drawFrames("fold-actual-$title-open",{toggleSection(title)},::probe)
                        ui { check(sectionNode(title).layoutInfo === section.layoutInfo) }
                        check(open.last().getDouble("height")>open.first().getDouble("height")+10*density)
                        check(open.any {it.getDouble("height")>open.first().getDouble("height")+1 &&
                            it.getDouble("height")<open.last().getDouble("height")-1}){"Actual $title skipped intermediate height"}
                        visibleMovement(open,true)
                        capture("fold-actual-$title-expanded")
                        val close=drawFrames("fold-actual-$title-close",{toggleSection(title)},::probe)
                        ui { check(sectionNode(title).layoutInfo === section.layoutInfo) }
                        visibleMovement(close,false)
                        check(abs(close.last().getDouble("height")-open.first().getDouble("height"))<=2){"Actual $title failed to return to its starting height"}
                    }
                    foldSection("目标")
                    check(inputEdit.value==inputEdit.original){"Folding text target modified its node"}
                    runBlocking{inputEdit.discard()}
                    val spec=DialogCapabilities.default(DialogKind.ALERT)
                    var dialogNode by mutableStateOf(ScriptNode(provider=DialogCapabilities.provider(spec.kind),configuration=DialogCapabilities.config(spec)))
                    val dialogBaseline=dialogNode
                    present("fold-dialog-sections") {
                        FormBlocks(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) { DialogActionFields(vm,dialogNode,{dialogNode=it}) }
                    }
                    for(title in listOf("外观与间距")) {
                        foldSection(title)
                        check(dialogNode==dialogBaseline){"Folding $title changed dialog configuration"}
                    }
                    // Exercise the actual read-only screen with owned metadata, without
                    // claiming the privileged host or any system window has been activated.
                    var referenceBacks=0
                    val reference=RuntimeWindowState(levels=listOf(
                        DialogWindowLevel(2003,"TYPE_SYSTEM_ALERT",10,true),
                        DialogWindowLevel(2038,"TYPE_APPLICATION_OVERLAY",12,true),
                        DialogWindowLevel(2015,"TYPE_SECURE_SYSTEM_OVERLAY",20,false,"仅系统宿主可用")))
                    present("window-type-reference") { WindowReferenceContent(reference,{referenceBacks++}) }
                    await("Reference rows missing"){find("window_reference_2015")!=null}
                    check(find("window_reference_2015")!!.boundsInRoot.top<find("window_reference_2003")!!.boundsInRoot.top)
                    ui{check(find("window_reference_search")!!.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("2038")))}
                    await("Window number search failed"){find("window_reference_2038")!=null && find("window_reference_2015")==null}
                    ui{check(find("window_reference_search")!!.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("仅系统")))}
                    await("Window restriction search failed"){find("window_reference_2015")!=null && find("window_reference_2038")==null}
                    capture("window-reference-filtered")
                    check(dialogNode==dialogBaseline)
                    present("window-type-unavailable") { WindowReferenceContent(null,{referenceBacks++}) }
                    check(texts().any{it.contains("窗口宿主尚未就绪")})
                    capture("window-reference-unavailable")
                    report.put(JSONObject().put("id","window-reference-search-read-only").put("theme",theme).put("fontScale",fontScale)
                        .put("status","real reference page, layer order, number/restriction search and disconnected state; owned metadata only"))
                    present("fold-capability-group") {CapabilityPickerPage(vm,Route.Capabilities(CapabilityKind.ACTION,ruleId,InsertionTarget(CapabilityKind.ACTION)),{}, {})}
                    await("Capability fold group missing") {
                        nodes().any{it.node.config.getOrElse(SemanticsProperties.TestTag){""}.startsWith("picker_group_") &&
                            !it.node.config.getOrElse(SemanticsProperties.TestTag){""}.startsWith("picker_group_chevron_")}
                    }
                    var groupTag=""
                    ui { groupTag=nodes().first { it.node.config.getOrElse(SemanticsProperties.TestTag){""}.startsWith("picker_group_") &&
                        !it.node.config.getOrElse(SemanticsProperties.TestTag){""}.startsWith("picker_group_chevron_") }.node.config[SemanticsProperties.TestTag] }
                    fun toggleCatalog(){check(find(groupTag)!!.config[SemanticsActions.OnClick].action!!.invoke())}
                    // Catalog groups legitimately start collapsed. Establish the actual
                    // expanded precondition before testing a close/open cycle.
                    ui { if(find(groupTag)!!.config[SemanticsProperties.StateDescription]=="已折叠")toggleCatalog() }
                    await("Catalog setup did not expand") { find(groupTag)?.config?.getOrNull(SemanticsProperties.StateDescription)=="已展开" }
                    SystemClock.sleep(600)
                    val closed=drawFrames("fold-actual-catalog-close",::toggleCatalog,
                        {JSONObject().put("state",find(groupTag)?.config?.getOrElse(SemanticsProperties.StateDescription){""})})
                    check(closed.last().getString("state")=="已折叠")
                    val opened=drawFrames("fold-actual-catalog-open",::toggleCatalog,
                        {JSONObject().put("state",find(groupTag)?.config?.getOrElse(SemanticsProperties.StateDescription){""})})
                    check(opened.last().getString("state")=="已展开")
                    capture("fold-actual-catalog-expanded")
                    val endScale = animatorScale()
                    report.put(JSONObject().put("id", "fold-actual-animation-scale").put("theme", theme)
                        .put("fontScale", fontScale).put("startScale", startScale.toDouble()).put("endScale", endScale.toDouble()))
                    check(endScale == startScale) { "Animation scale changed during the long form measurements" }
                    note("foldforms actual input target / dialog sections / catalog groups passed $theme $fontScale")
                    }
                    checkFoldforms()
                }
                if(includes("foldpicker")) {
                    fun checkFoldpicker() {
                    val snapshot=ScreenSnapshot(capturedAt=1,capturedNanos=1,durationNanos=1,userId=0,displayId=0,generation=1,
                        windows=listOf(ScreenWindow(1,0,1,bounds=ScreenRect(0,0,4000,8000))),
                        nodes=listOf(ScreenNode("short",1,1,text="短内容",boundsInScreen=ScreenRect(0,0,4000,8000)),
                            ScreenNode("long",1,1,order=1,text="用于检查候选切换时面板高度连续变化的长内容，保留原有字号、背景、按钮和留白。".repeat(5),boundsInScreen=ScreenRect(0,0,4000,8000))))
                    present("fold-picker-surface"){com.hewei.hukori.dialog.PickerSurface(InputPickRequest(InputPickMode.NODE),snapshot,again={},finish={})}
                    fun tap(x:Float,y:Float) {
                        val down=SystemClock.uptimeMillis()
                        for(action in listOf(android.view.MotionEvent.ACTION_DOWN,android.view.MotionEvent.ACTION_UP)) {
                            val event=android.view.MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,y,0).apply{source=android.view.InputDevice.SOURCE_TOUCHSCREEN}
                            try{check(runner.uiAutomation.injectInputEvent(event,true))}finally{event.recycle()}
                        }
                    }
                    var hit=androidx.compose.ui.geometry.Offset.Zero
                    ui{val root=find("sample_$sample")!!.boundsInWindow;hit=androidx.compose.ui.geometry.Offset(root.center.x,root.top+root.height*.25f)}
                    tap(hit.x,hit.y)
                    await("Picker candidates missing"){texts().contains("短内容")}
                    SystemClock.sleep(350)
                    fun panelProbe():JSONObject {
                        val panel=find("input_picker_panel")!!.boundsInRoot
                        return JSONObject().put("height",panel.height).put("top",panel.top).put("bottom",panel.bottom)
                    }
                    fun nextCandidate() {
                        val label=nodes().map{it.node}.first{it.config.getOrElse(SemanticsProperties.ContentDescription){emptyList()}.any{label->label.startsWith("下一个控件")}}
                        check(generateSequence(label){it.parent}.first{it.config.contains(SemanticsActions.OnClick)}.config[SemanticsActions.OnClick].action!!.invoke())
                    }
                    val growing=drawFrames("fold-picker-candidate-grow",::nextCandidate,::panelProbe)
                    val heights=growing.map{it.getDouble("height")}
                    check(heights.last()>heights.first()+20*density && heights.any{it>heights.first()+1 && it<heights.last()-1}){"Picker candidate height snapped"}
                    check(growing.all{abs(it.getDouble("bottom")-growing.first().getDouble("bottom"))<1.1}){"Bottom picker anchor lagged its height"}
                    capture("fold-picker-long-candidate")
                    val shrinking=drawFrames("fold-picker-candidate-shrink",::nextCandidate,::panelProbe)
                    check(abs(shrinking.last().getDouble("height")-heights.first())<1.1)
                    clickDescription("面板移到顶部")
                    // Placement is a separate spring. Prove its endpoint before
                    // attributing further movement to the candidate height owner.
                    val placed=drawFrames("fold-picker-place-top", {}, ::panelProbe)
                    check(placed.takeLast(5).all { abs(it.getDouble("top")-placed.last().getDouble("top"))<1.1 })
                    check(find("input_picker_panel")!!.boundsInRoot.top<200*density)
                    val topGrowing=drawFrames("fold-picker-top-grow",::nextCandidate,::panelProbe)
                    check(topGrowing.all{abs(it.getDouble("top")-topGrowing.first().getDouble("top"))<1.1}){"Top picker anchor moved during resize"}
                    capture("fold-picker-top-long")
                    note("foldpicker actual candidate resize preserves bottom/top anchor in same measure $theme $fontScale")
                    }
                    checkFoldpicker()
                }
                if(includes("collections","nested")) {
                    fun checkCollections() {
                    data class Fixture(val label:String,val node:ScriptNode,val address:String)
                    val fixtures=listOf(
                        Fixture("input-fields",ScriptNode(provider=DialogCapabilities.provider(DialogKind.INPUT),configuration=DialogCapabilities.config(DialogSpec(kind=DialogKind.INPUT,fields=listOf(DialogField("input1",editorId="field",kind=DialogFieldKind.SINGLE,options=listOf(DialogItem("a",title="选项 A",editorId="option"))))))),"fields"),
                        Fixture("menu-items",ScriptNode(provider=DialogCapabilities.provider(DialogKind.MENU),configuration=DialogCapabilities.config(DialogSpec(kind=DialogKind.MENU,items=listOf(DialogItem("a",title="选项 A",editorId="item"))))),"items"),
                        Fixture("dialog-buttons",ScriptNode(provider=DialogCapabilities.provider(DialogKind.ALERT),configuration=DialogCapabilities.config(DialogSpec(buttons=listOf(DialogButton(editorId="button"))))),"buttons"),
                        Fixture("notification-messages",NotificationSpecs.withSpec(ScriptNode(provider=SystemControls.POST),NotificationSpec(template=NotificationTemplate.MESSAGING,messages=listOf(NotificationMessage(text="内容",id="message")))),"messages"),
                        Fixture("notification-buttons",NotificationSpecs.withSpec(ScriptNode(provider=SystemControls.POST),NotificationSpec(buttons=listOf(NotificationButton(id="button")))),"buttons"),
                        Fixture("notification-steps",NotificationSpecs.withSpec(ScriptNode(provider=SystemControls.POST),NotificationSpec(bodyActions=listOf(DialogActionStep(node=ScriptNode(source="1"),editorId="step")))),"bodyActions"),
                        Fixture("flow-branches",FlowCapabilities.withSpec(ScriptNode(provider=FlowCapabilities.IF),FlowSpec(branches=listOf(FlowBranch(id="branch",condition=FlowCondition(children=listOf(FlowCondition(node=ScriptNode(source="true")))))))),"branches"),
                    )
                    for(fixture in fixtures) {
                        val edit=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=fixture.node),InsertionTarget(CapabilityKind.ACTION));current=edit
                        var currentRoute:Route?=null
                        present("manage-${fixture.label}") {
                            val stack=rememberNavBackStack<Route>(Route.CapabilityInstance(edit.key,edit.id,edit.kind))
                            SideEffect {currentRoute=stack.lastOrNull() as? Route}
                            NavigationInteractionHost(stack.lastOrNull()) {
                                NavDisplay(stack,onBack={stack.removeLastOrNull()}) {
                                    visibleEntry<Route.CapabilityInstance>{NodeConfigurationPage(vm,edit,{}, {},{stack.add(it)})}
                                    visibleEntry<Route.NodeCollection>{r->NodeCollectionPage(vm,r,{stack.removeLastOrNull()},{stack.add(it)})}
                                }
                            }
                        }
                        if(fixture.label=="flow-branches") {
                            // Native flow branches deliberately use tabs, not the generic
                            // compact collection link. Exercise their actual editing route.
                            fun branchRows()=FlowCapabilities.parse(requireNotNull(edit.value.node)).branches
                            fun branchMenu() {
                                // Pager retains neighboring branch trees. Resolve the fully
                                // visible menu, not an offscreen branch's guarded callback.
                                var target:SemanticsNode?=null
                                await("Visible native branch menu missing") {
                                    target=nodes().map{it.node}.filter { n ->
                                        n.config.getOrElse(SemanticsProperties.TestTag){""}=="flow_branch_menu" &&
                                            n.boundsInWindow.width>=n.size.width-1f &&
                                            n.boundsInWindow.height>=n.size.height-1f &&
                                            n.boundsInWindow.width>0f
                                    }.singleOrNull()
                                    target!=null
                                }
                                ui {
                                    val action=generateSequence(target!!){it.parent}
                                        .first{it.config.contains(SemanticsActions.OnClick)}
                                    check(action.config[SemanticsActions.OnClick].action!!.invoke())
                                }
                                SystemClock.sleep(350)
                            }
                            await("Native flow tabs missing"){find("flow_tabs")!=null && find("flow_branch_editor")!=null}
                            record("native-flow-branches")
                            click("flow_add_branch");clickText("添加否则如果")
                            await("Native branch add missing"){branchRows().size==2}
                            SystemClock.sleep(600);top()
                            val added=branchRows().last()
                            check(parent.working.value.actions.isEmpty()) {"Unconfirmed branch reached parent"}
                            branchMenu();clickText("重命名");editText("名称","取消的分支名");clickText("取消")
                            check(branchRows().last().name==added.name) {"Cancelled branch rename changed draft"}
                            branchMenu();clickText("重命名");editText("名称","自有分支名称");clickText("确定")
                            await("Branch rename not applied"){branchRows().last().name=="自有分支名称"}
                            branchMenu();clickText("复制分支")
                            await("Native branch copy missing"){branchRows().size==3}
                            SystemClock.sleep(600);top()
                            val copied=branchRows().last()
                            // Collection copies keep the source name and append the existing
                            // visible "副本" suffix; the source branch and stable IDs stay intact.
                            check(copied.id!=added.id && copied.name=="自有分支名称 副本") {
                                "Branch copy identity/name mismatch: source=${added.id}, copy=${copied.id}/${copied.name}"
                            }
                            check(branchRows().map { it.id }.distinct().size==3 &&
                                branchRows().single { it.id==added.id }.name=="自有分支名称") {
                                "Branch copy changed its source or reused an identity"
                            }
                            val baseline=edit.value
                            fun orderUp() {
                                ui {
                                    val row=find("collection_row_${copied.id}")!!
                                    fun descendants(n:SemanticsNode):List<SemanticsNode> = listOf(n)+n.children.flatMap(::descendants)
                                    check(descendants(row).flatMap {it.config.getOrElse(SemanticsActions.CustomActions){emptyList()}}
                                        .first {it.label=="上移"}.action())
                                }
                            }
                            branchMenu();clickText("排序")
                            await("Branch order page missing"){find("collection_save")!=null}
                            val cancelledOrder=repo.edits.obtainNode((currentRoute as Route.NodeCollection).editKey)!!
                            orderUp()
                            check(edit.value==baseline) {"Order child wrote to parent before confirmation"}
                            ui {activity!!.onBackPressedDispatcher.onBackPressed()};click("node_discard_confirm")
                            await("Cancelled order did not return"){find("flow_tabs")!=null}
                            check(cancelledOrder.closed && edit.value==baseline)
                            top();branchMenu();clickText("排序")
                            await("Branch order reopen missing"){find("collection_save")!=null}
                            orderUp();record("native-flow-branch-order")
                            click("collection_save")
                            await("Branch order save did not return"){find("flow_tabs")!=null}
                            check(branchRows()[1].id==copied.id) {"Confirmed order was not applied"}
                            record("native-flow-branches-edited")
                            runBlocking {edit.discard()};current=null
                            check(parent.working.value.actions.isEmpty()) {"Parent cancel published branch edits"}
                            report.put(JSONObject().put("id","native-flow-branch-drafts").put("theme",theme).put("fontScale",fontScale)
                                .put("status","tab add / rename cancel-confirm / new-identity copy / child order cancel-confirm / parent discard"))
                            continue
                        }
                        await("Compact collection missing"){find("collection_link_${fixture.address}")!=null}
                        check(nodes().none{it.node.config.getOrElse(SemanticsProperties.TestTag){""}.startsWith("form_row_")})
                        record("compact-${fixture.label}")
                        click("collection_link_${fixture.address}");await("Manager missing"){find("collection_save")!=null}
                        val manager=repo.edits.obtainNode((currentRoute as Route.NodeCollection).editKey)!!
                        val baseline=manager.value
                        record("manager-${fixture.label}")
                        click("collection_add");await("Item missing"){find("collection_item_save")!=null}
                        check(manager.value==baseline){"New item escaped confirmation"}
                        editText("编辑名称","新增条目")
                        record("new-item-${fixture.label}")
                        ui {activity!!.onBackPressedDispatcher.onBackPressed()};click("node_discard_confirm")
                        await("Cancel did not return to manager"){find("collection_save")!=null}
                        check(manager.value==baseline){"Cancelled item left a row"}
                        val row=EditorCollections.entries(manager.value.node!!,fixture.address).first()
                        click("collection_copy_${row.id}")
                        await("Copy not applied"){EditorCollections.entries(manager.value.node!!,fixture.address).size==2}
                        check(edit.value==edit.original){"Manager changed parent before save"}
                        val copy=EditorCollections.entries(manager.value.node!!,fixture.address).last()
                        click("collection_edit_${copy.id}");await("Copied item missing"){find("collection_item_save")!=null}
                        editText("编辑名称","我的${fixture.label}")
                        click("collection_item_save");await("Item save did not return"){find("collection_save")!=null}
                        check(EditorCollections.entries(manager.value.node!!,fixture.address).last().name=="我的${fixture.label}")
                        // Accessible reorder exercises the same pure order update as the drag handle.
                        ui {
                            val rowNode=find("collection_row_${copy.id}")!!
                            fun descendants(n:SemanticsNode):List<SemanticsNode> = listOf(n)+n.children.flatMap(::descendants)
                            val action=descendants(rowNode).flatMap{it.config.getOrElse(SemanticsActions.CustomActions){emptyList()}}.first{it.label=="上移"}
                            check(action.action())
                        }
                        await("Reorder failed"){EditorCollections.entries(manager.value.node!!,fixture.address).first().id==copy.id}
                        record("managed-${fixture.label}")
                        click("collection_save");await("Manager save did not return"){find("collection_link_${fixture.address}")!=null}
                        check(EditorCollections.entries(edit.value.node!!,fixture.address).first().id==copy.id)
                        runBlocking{edit.discard()};current=null
                        check(parent.working.value.actions.isEmpty()){"Parent cancel published nested edits"}
                    }
                    // Every field type has an item page, including its conditional numeric/option fields.
                    for(kind in DialogFieldKind.entries) {
                        val node=ScriptNode(provider=DialogCapabilities.provider(DialogKind.INPUT),configuration=DialogCapabilities.config(DialogSpec(kind=DialogKind.INPUT,fields=listOf(DialogField(editorId="field",kind=kind)))))
                        val edit=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=node),InsertionTarget(CapabilityKind.ACTION));current=edit
                        val child=repo.edits.beginNode(edit.key,edit.value,collectionAddress="fields")
                        present("field-type-$kind"){NodeCollectionPage(vm,Route.NodeCollection(child.key,"fields","field"),{}, {})}
                        record("field-type-$kind")
                        runBlocking{child.discard();edit.discard()};current=null
                    }
                    }
                    checkCollections()
                }
                if(includes("advanced")) {
                    fun checkAdvanced() {
                    fun expanded(id:String,node:ScriptNode) {
                        openNode(id,NodeFragment(CapabilityKind.ACTION,node=node));expandSections();record(id)
                    }
                    for(provider in InputActions.providers) {
                        val configurations=linkedMapOf<String,Map<String,JsonElement>>()
                        fun input(id:String,vararg values:Pair<String,String>){configurations[id]=values.associate{it.first to JsonPrimitive(it.second)}}
                        for(method in InputActions.methods.getValue(provider))input("method-${method.name}","method" to method.name)
                        for(target in InputTargetKind.entries.filter{it!=InputTargetKind.POINT || provider!=InputActions.TEXT})input("target-$target","target" to target.name)
                        if(provider==InputActions.CLICK)input("repeat-mouse","method" to "MOUSE","clickKind" to "REPEAT")
                        if(provider==InputActions.SWIPE) {
                            for(path in listOf("POINTS","PATH"))input("path-$path","method" to "TOUCH","pathMode" to path)
                            for(direction in listOf("POSITION","TOP","BOTTOM"))input("direction-$direction","method" to "NODE","direction" to direction)
                        }
                        for((name,config) in configurations)expanded("$provider-$name",ScriptNode(provider=provider,configuration=config))
                    }
                    for(mode in ScreenshotMode.entries)for(host in ScreenshotUiHost.entries) {
                        val spec=ScreenshotSpec(mode=mode,uiHost=host,format=if(host==ScreenshotUiHost.APPLICATION)ScreenshotFormat.JPEG else ScreenshotFormat.PNG,storage=if(host==ScreenshotUiHost.APPLICATION)ScreenshotStorage.TEMPORARY else ScreenshotStorage.GALLERY,feedback=ScreenshotFeedback(silent=host==ScreenshotUiHost.APPLICATION))
                        expanded("screenshot-$mode-$host",ScriptNode(provider=ScreenshotAction.PROVIDER,configuration=ScreenshotAction.configuration(spec)))
                    }
                    for(template in NotificationTemplate.entries)for(publisher in NotificationPublisher.entries) {
                        val spec=NotificationSpec(template=template,publisher=publisher,live=true)
                        expanded("notification-$template-$publisher",NotificationSpecs.withSpec(ScriptNode(provider=SystemControls.POST),spec))
                    }
                    current?.let{runBlocking{it.discard()}};current=null
                    }
                    checkAdvanced()
                }
                if(includes("branches","device")) {
                    fun checkBranches() {
                    for(d in BuiltinCapabilities.definitions.filter { it.trigger!=null || !it.script?.provider.isNullOrBlank() }) {
                        val provider=d.trigger?.provider ?: d.script!!.provider
                        if(includes("device") && !includes("branches") && provider !in DeviceCapabilities.providers)continue
                        val variants=linkedMapOf<String,Map<String,JsonElement>>()
                        fun variant(id:String,vararg values:Pair<String,JsonElement>) { variants[id]=values.toMap() }
                        if(provider in DeviceTriggers.measurements) variant("threshold","change" to JsonPrimitive("ABOVE"),"threshold" to JsonPrimitive("25"))
                        if(provider==StateTriggers.MOBILE_DATA) variant("sim-slot","sim" to JsonPrimitive("SLOT"))
                        if(provider==TimeTriggers.PERIOD) variant("interval","mode" to JsonPrimitive("INTERVAL"))
                        if(provider in TimeTriggers.ids) variant("invalid-time","time" to JsonPrimitive("25:90"),"count" to JsonPrimitive("0"),"start" to JsonPrimitive("25:90"))
                        if(provider in ApplicationTriggers.ids && provider!=ApplicationTriggers.TASK) variant("empty-events","events" to JsonArray(emptyList()))
                        if(provider in DeviceCapabilities.providers) {
                            if(d.parameters.any { it.key=="scope" }) variant("selected-display","scope" to JsonPrimitive("SELECTED"),"displayIds" to JsonPrimitive("missing-display"))
                            if(d.parameters.any { it.key=="source" }) variant("raw-touch","source" to JsonPrimitive("RAW_DEVICE"))
                        }
                        if(provider in VariableCapabilities.providers) {
                            if(provider.endsWith(".create")) for(value in listOf(false,true)) variant("hasValue-$value","hasValue" to JsonPrimitive(value))
                            if(provider.endsWith(".update")) for(op in listOf("Set","Clear","PlusDelta","RemoveAtIndex")) variant("operation-$op","operation" to JsonPrimitive(op))
                            if(provider.endsWith(".compare")) for(op in listOf("EqualTo","IsExists","IsEmpty")) variant("operation-$op","operation" to JsonPrimitive(op))
                        }
                        for((state,values) in variants) {
                            val f=if(d.trigger!=null) NodeFragment(d.kind,trigger=TriggerInstance(spec=d.trigger!!.copy(configuration=d.trigger!!.configuration+values)))
                                else NodeFragment(d.kind,node=d.script!!.copy(configuration=d.script!!.configuration+values))
                            openNode("${d.id}-$state",f);record("${d.id}-$state")
                        }
                        if(d.trigger!=null) TriggerTextMatching.fields(provider).filter { it.key!="packageName" }.forEach { field ->
                            val invalid=TriggerTextMatching.withMatch(d.trigger!!,field.key,TextMatchSpec(mode=TextMatchMode.REGEX_CONTAINS,patterns=listOf("[","中文")))
                            openNode("${d.id}-invalid-${field.key}",NodeFragment(d.kind,trigger=TriggerInstance(spec=invalid)));record("${d.id}-invalid-${field.key}")
                        }
                    }
                    current?.let { runBlocking { it.discard() } };current=null
                    }
                    checkBranches()
                }
                if(includes("fieldstates")) {
                    fun checkFieldstates() {
                    fun checkFields(definition:CapabilityDefinition,state:String,values:Map<String,JsonElement>,shown:List<String>,hidden:List<String> = emptyList()) {
                        val id="${definition.id}-fields-$state"
                        openNode(id,NodeFragment(definition.kind,node=definition.script!!.copy(configuration=definition.script!!.configuration+values)))
                        record(id)
                        val visible=report.getJSONObject(report.length()-1).getJSONArray("visibleText").let{list->(0 until list.length()).map(list::getString)}
                        check(shown.all{it in visible} && hidden.none{it in visible}){"Wrong conditional fields $id shown=$shown hidden=$hidden actual=$visible"}
                    }
                    for(d in SystemControls.definitions.filter{it.script!!.provider !in NotificationSpecs.publishers}) {
                        val labels=d.parameters.associate{it.key to it.label}
                        if("slot" in labels)checkFields(d,"sim-slot",mapOf("sim" to JsonPrimitive("SLOT")),listOf(labels.getValue("slot")))
                        if("toggleMode" in labels)checkFields(d,"toggle",mapOf("mode" to JsonPrimitive("TOGGLE")),listOf(labels.getValue("toggleMode")))
                        if(d.script!!.provider==SystemControls.AWAKE) {
                            checkFields(d,"timed",mapOf("duration" to JsonPrimitive("TIMED")),listOf("持续秒数","持续方式","息屏后"))
                            checkFields(d,"disabled",mapOf("operation" to JsonPrimitive("DISABLE")),emptyList(),listOf("持续秒数","持续方式","息屏后"))
                        }
                        if("buttonBy" in labels) {
                            checkFields(d,"button-index",mapOf("buttonBy" to JsonPrimitive("INDEX")),listOf(labels.getValue("buttonIndex")),listOf(labels.getValue("buttonLabel"),labels.getValue("buttonLabelMode")))
                            checkFields(d,"button-floating",mapOf("buttonBy" to JsonPrimitive("FLOATING_REPLY")),emptyList(),listOf(labels.getValue("buttonIndex"),labels.getValue("buttonLabel"),labels.getValue("buttonLabelMode")))
                        }
                        val combinations=d.parameters.filter{it.key.endsWith("Combination")}
                        if(combinations.isNotEmpty())checkFields(d,"multiline",combinations.associate{it.key.removeSuffix("Combination") to JsonPrimitive("第一项\n第二项")},combinations.map{it.label})
                    }
                    for(d in ConnectivityCapabilities.definitions) {
                        val p=d.script!!.provider
                        if(d.parameters.any{it.key=="slot"})checkFields(d,"sim-slot",mapOf("sim" to JsonPrimitive("SLOT")),listOf("卡槽"))
                        if(p in ConnectivityCapabilities.connections) {
                            checkFields(d,"multiline",mapOf(ConnectivityCapabilities.nameKey(p) to JsonPrimitive("第一项\n第二项")),listOf("批量条件"))
                            checkFields(d,"invalid-regex",mapOf(ConnectivityCapabilities.nameKey(p) to JsonPrimitive("["),"nameMode" to JsonPrimitive("REGEX_FULL")),listOf("名称正则表达式无效"),listOf("批量条件"))
                        }
                    }
                    current?.let{runBlocking{it.discard()}};current=null
                    }
                    checkFieldstates()
                }
                if(includes("extendedstates")) {
                    fun checkExtendedstates() {
                    // Exhaust the remaining presentation branches without running any capability.
                    fun assertRecorded(shown:List<String>,hidden:List<String> = emptyList()) {
                        val row=report.getJSONObject(report.length()-1)
                        val labels=row.getJSONArray("visibleText").let{list->(0 until list.length()).map(list::getString)}
                        check(shown.all{it in labels} && hidden.none{it in labels}){"Conditional content ${row.getString("id")}: shown=$shown hidden=$hidden actual=$labels"}
                    }
                    for(chunks in InputTextChunks.entries) {
                        val id="input-chunks-$chunks"
                        openNode(id,NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=InputActions.TEXT,configuration=mapOf("chunks" to JsonPrimitive(chunks.name)))))
                        expandSections();record(id)
                        assertRecorded(listOf("写入位置","输入节奏")+if(chunks!=InputTextChunks.ALL)listOf("最小间隔（毫秒）")else emptyList(),
                            if(chunks==InputTextChunks.COUNT)emptyList()else listOf("每次字符数"))
                        if(chunks==InputTextChunks.COUNT)assertRecorded(listOf("每次字符数"))
                    }
                    for(policy in FlowPolicy.entries)for(mode in listOf(FlowMode.CONDITIONS,FlowMode.VALUE)) {
                        val branch=FlowBranch(id="branch",condition=FlowCondition(node=ScriptNode(source="true")),
                            match=FlowMatch(operator=FlowOperator.ONE_OF,value=JsonArray(listOf(JsonPrimitive("one"),JsonPrimitive("two")))))
                        val node=FlowCapabilities.withSpec(ScriptNode(provider=FlowCapabilities.SWITCH),FlowSpec(mode=mode,policy=policy,branches=listOf(branch)))
                        val id="flow-branch-$policy-$mode"
                        openNode(id,NodeFragment(CapabilityKind.ACTION,node=node))
                        val edit=requireNotNull(current)
                        present(id){NodeConfigurationPage(vm,edit,{}, {}, {},branchId=branch.id)};record(id)
                        assertRecorded(if(mode==FlowMode.VALUE)listOf("匹配值数组")else listOf("添加条件"),if(mode==FlowMode.VALUE)listOf("区间上限")else emptyList())
                        top(); click("flow_branch_menu"); record("$id-menu", false)
                        assertRecorded(if(policy==FlowPolicy.ALL)listOf("命中后停止")else emptyList(),if(policy==FlowPolicy.FIRST)listOf("命中后停止")else emptyList())
                    }
                    for(kind in listOf(DialogKind.MENU,DialogKind.CHOICE,DialogKind.LIST))for(source in DialogSourceKind.entries) {
                        val spec=DialogCapabilities.default(kind).copy(source=DialogSource(source,""),multiple=true,bottomConfirm=false,
                            style=DialogStyle(capture=DialogCapture.ROUNDED_OVERLAY))
                        val id="dialog-source-$kind-$source"
                        openNode(id,NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=DialogCapabilities.provider(kind),configuration=DialogCapabilities.config(spec))))
                        record(id)
                        assertRecorded(if(source==DialogSourceKind.CONFIGURED)emptyList()else listOf("名称字段（自动：title / name / label）","图标字段（自动：__icon / icon）"),
                            if(source==DialogSourceKind.TEXT)emptyList()else listOf("分隔符（空表示不拆分）"))
                        if(source==DialogSourceKind.TEXT)assertRecorded(listOf("分隔符（空表示不拆分）"))
                        if(kind!=DialogKind.MENU)assertRecorded(listOf("全选 / 清空 / 反选","确认入口显示在顶部；返回键不会提交选择。"),listOf("选择后需要确认"))
                    }
                    val imageNode=NotificationSpecs.withSpec(ScriptNode(provider=SystemControls.POST),NotificationSpec(template=NotificationTemplate.IMAGE,image="data:image/png;base64,owned-presentation-fixture"))
                    openNode("notification-local-image",NodeFragment(CapabilityKind.ACTION,node=imageNode));expandSections();record("notification-local-image")
                    assertRecorded(listOf("已选本地图片"),listOf("通知大图 URI / app://包名"))
                    for(reply in listOf(false,true)) {
                        val node=NotificationSpecs.withSpec(ScriptNode(provider=SystemControls.POST),NotificationSpec(buttons=listOf(NotificationButton(id="button",reply=reply))))
                        openNode("notification-reply-$reply",NodeFragment(CapabilityKind.ACTION,node=node))
                        val edit=requireNotNull(current);val child=repo.edits.beginNode(edit.key,edit.value,collectionAddress="buttons")
                        present("notification-reply-$reply"){NodeCollectionPage(vm,Route.NodeCollection(child.key,"buttons","button"),{}, {})}
                        record("notification-reply-$reply")
                        assertRecorded(if(reply)listOf("回复输入提示")else emptyList(),if(reply)emptyList()else listOf("回复输入提示"))
                        runBlocking{child.discard()}
                    }
                    openNode("notification-invalid-number",NodeFragment(CapabilityKind.ACTION,node=NotificationSpecs.withSpec(ScriptNode(provider=SystemControls.POST),NotificationSpec(template=NotificationTemplate.PROGRESS))))
                    expandSections();editText("分段长度（逗号分隔，留空单段）","invalid");click("node_config_save")
                    await("Invalid notification was accepted"){"请检查配置" in texts()};record("notification-invalid-number");clickText("继续编辑")
                    current?.let{runBlocking{it.discard()}};current=null
                    val appSpec=BuiltinCapabilities.definitions.first{it.trigger?.provider in ApplicationTriggers.ids}.trigger!!
                    val appEdit=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(spec=appSpec)),InsertionTarget(CapabilityKind.TRIGGER));current=appEdit
                    var applicationLeft=false
                    present("application-picker-missing"){ApplicationPickerPage(vm,appEdit.key,{applicationLeft=true})}
                    await("Applications not loaded"){find("application_list_ready")!=null}
                    editText("手动填写包名 / 每行一个","com.hewei.hukori.owned.missing")
                    clickDescription("添加包名");record("application-picker-missing",false);assertRecorded(listOf("com.hewei.hukori.owned.missing"))
                    clickText("筛选方式");clickText("包名匹配");record("application-picker-match")
                    assertRecorded(listOf("应用包名"),listOf("手动填写包名 / 每行一个"))
                    clickDescription("返回");await("Application discard prompt missing"){find("node_discard_confirm")!=null}
                    record("application-picker-discard",false)
                    clickText("继续编辑");check(!applicationLeft)
                    clickDescription("返回");click("node_discard_confirm");check(applicationLeft)
                    check(appEdit.value==appEdit.original){"Cancelled application selector changed its parent"}
                    runBlocking{appEdit.discard()};current=null
                    }
                    checkExtendedstates()
                }
                if(includes("pages")) {
                    fun checkPages() {
                    val pages: List<Pair<String,@Composable () -> Unit>> = listOf(
                        "settings" to { SettingsPage(vm,{}) }, "workshop" to { WorkshopPage() },
                        "direct-home" to { CommandGrid(vm,true,{}) }, "auto-home" to { CommandGrid(vm,false,{}) },
                        "theme" to { ThemeSettingsScreen(AppearancePreferences(themeMode=t),{}, {}) },
                        "engines" to { EnginePage(vm,{}) }, "hook" to { HookPage(vm,{}, {}) },
                        "storage" to { StoragePage(vm,{}) }, "library" to { CapabilityCatalogPage(vm,Route.Capabilities(),{}, {}) },
                        "clipboard" to { CommandClipboardPage(vm,Route.Clipboard(),{}) },
                        "variables" to { VariableManagerPage(vm,null,{}) },
                        "parameters" to { VariableManagerPage(vm,ruleId,{}) },
                        "dictionary-empty" to { DictionaryManagerPage(vm,ruleId,"核查字典",false,VariableKind.DICTIONARY.empty(),{}, {}) },
                        "dictionary-values" to { DictionaryManagerPage(vm,ruleId,"核查字典",false,VariableValue(type=VariableType.DICTIONARY,dictionary=DictionaryValues.encode(mapOf("文本" to DictionaryValue(DictionaryKind.STRING,scalar="中文 English 123"),"空值" to DictionaryValue(DictionaryKind.NULL)))),{}, {}) },
                        "component-icon" to { IconPickerPage(vm,ruleId,{},component=true) },
                        "command-options" to { CommandOptionsPage(vm,ruleId,{}, {}) },
                        "editor-settings" to { EditorSettingsPage({}, {}) }, "shortcut-settings" to { ShortcutSettingsPage({}) },
                        "logs" to { LogPage(vm, "", back = {}, openResult = {}) },
                        "result-empty" to { ExecutionResultPage(repo,Route.ExecutionResult("missing"),{}) },
                        "icon-picker" to { IconPickerPage(vm,ruleId,{}) },
                        "action-order" to { ActionOrderPage(vm,ruleId,{}) },
                        "capability-editor" to { CapabilityEditorPage(vm,Route.CapabilityEditor(),{}, {}) },
                        "action-picker" to { CapabilityPickerPage(vm,Route.Capabilities(CapabilityKind.ACTION,ruleId,InsertionTarget(CapabilityKind.ACTION)),{}, {}) },
                        "trigger-picker" to { CapabilityPickerPage(vm,Route.Capabilities(CapabilityKind.TRIGGER,ruleId,InsertionTarget(CapabilityKind.TRIGGER)),{}, {}) },
                        "condition-picker" to { CapabilityPickerPage(vm,Route.Capabilities(CapabilityKind.CONDITION,ruleId,InsertionTarget(CapabilityKind.CONDITION)),{}, {}) },
                        "global-operations" to { CapabilityPickerPage(vm,Route.Capabilities(CapabilityKind.ACTION,ruleId,InsertionTarget(CapabilityKind.ACTION),"global"),{}, {}) },
                        "parameter-operations" to { CapabilityPickerPage(vm,Route.Capabilities(CapabilityKind.ACTION,ruleId,InsertionTarget(CapabilityKind.ACTION),"command"),{}, {}) },
                    )
                    for((id,body) in pages) { present(id,body);SystemClock.sleep(450);record(id) }
                    // Command editor has a draft opened above; no execution button is pressed.
                    present("auto-editor") { CommandEditor(vm,Route.Editor(ruleId,false),{}, {}) };record("auto-editor")
                    val direct=base.copy(id="$ruleId-direct-$t-$scale",automatic=false,name="一键界面核查",actions=listOf(ScriptNode(source="1 + 1")))
                    repo.save(direct);repo.edits.open(direct.id,direct,true)
                    present("direct-editor") { CommandEditor(vm,Route.Editor(direct.id,true),{}, {}) };record("direct-editor")
                    }
                    checkPages()
                }
                if(includes("catalogs")) {
                    fun checkCatalogs() {
                    present("icon-picker"){IconPickerPage(vm,ruleId,{})}
                    await("Icon catalog did not load"){ "AccountTree" in texts() };record("icon-picker")
                    present("component-icon"){IconPickerPage(vm,ruleId,{},selection="material:Edit",onChoose={})}
                    await("Component icon catalog did not load"){ "AccountTree" in texts() };record("component-icon")
                    }
                    checkCatalogs()
                }
                if(includes("pages","applications","catalogs")) {
                    fun checkPages() {
                    val appEdit=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(spec=TriggerSpec(provider=ApplicationTriggers.ACTIVITY))),InsertionTarget(CapabilityKind.TRIGGER))
                    present("application-picker") { ApplicationPickerPage(vm,appEdit.key,{}) }
                    await("Application list did not load") {find("application_list_ready")!=null};record("application-picker")
                    runBlocking { appEdit.discard() }
                    }
                    checkPages()
                }
                if(includes("library")) {
                    fun checkLibrary() {
                    var created=false
                    present("library-icons"){CapabilityCatalogPage(vm,Route.Capabilities(),back={},open={created=it is Route.CapabilityEditor})}
                    record("library-icons")
                    top();clickDescription("创建组件");check(created){"Component create icon did not navigate"}
                    }
                    checkLibrary()
                }
                if(includes("icons")) {
                    fun checkIcons() {
                    var chosen=""
                    fun recordIcons(id:String) {
                        // New grid semantics arrive before item-placement and search
                        // fades finish. Save the settled view for visual review.
                        SystemClock.sleep(900)
                        record(id,false)
                    }
                    present("icon-name-search"){IconPickerPage(vm,ruleId,{chosen=parent.working.value.icon})}
                    await("Icon catalog missing"){find("icon_tile_material:AccountTree")!=null}
                    ui {
                        val filter=nodes().first{it.node.config.getOrElse(SemanticsProperties.TestTag){""}=="icon_filters"}
                        val bounds=filter.node.boundsInWindow
                        check(abs(bounds.left/density-12f)<1f && abs((filter.root.width-bounds.right)/density-12f)<1f){"Icon filter touches page edges: $bounds"}
                        val tiles=nodes().map{it.node}.filter{it.config.getOrElse(SemanticsProperties.TestTag){""}.startsWith("icon_tile_") && it.boundsInWindow.width>0}
                        val grid=find("icon_grid")!!.boundsInWindow
                        check(abs((tiles.minOf{it.boundsInWindow.left}-grid.left)/density-12f)<1f)
                        check(abs((grid.right-tiles.maxOf{it.boundsInWindow.right})/density-12f)<1f)
                    }
                    recordIcons("icon-filter-margins")
                    clickText("用途分类");clickText("时间与日程")
                    await("Time category missing"){find("icon_tile_material:Alarm")!=null || find("icon_tile_material:AccessTime")!=null}
                    recordIcons("icon-time-category")
                    clickText("图标来源");clickText("Material")
                    recordIcons("icon-material-source")
                    click("home_search_anchor");await("Icon search field missing"){find("home_search_query")!=null}
                    ui{check(find("home_search_query")!!.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("复制"))==true)}
                    await("Chinese purpose search was retained"){"没有匹配的图标" in texts()}
                    recordIcons("icon-no-purpose-search")
                    ui{check(find("home_search_query")!!.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("ContentCopy"))==true)}
                    await("Icon name search did not find ContentCopy"){"ContentCopy" in texts()}
                    recordIcons("icon-name-search")
                    clickText("ContentCopy");await("Icon choice did not apply"){chosen=="material:ContentCopy"}
                    present("icon-recent"){IconPickerPage(vm,ruleId,{})}
                    clickText("用途分类");clickText("最近使用")
                    await("Recent icon missing"){find("icon_tile_material:ContentCopy")!=null}
                    ui{check(find("icon_tile_material:ContentCopy")!!.config[SemanticsProperties.Selected])}
                    recordIcons("icon-recent-selected")
                    }
                    checkIcons()
                }
                if(includes("iconpress", "glassiconpress")) {
                    fun checkIconpress() {
                    val glassIcon = "glassiconpress" in requested
                    val id = if (glassIcon) "miuix-glass:AccessControl" else "material:AccountTree"
                    var selected by mutableStateOf("material:Alarm")
                    var callbacks=0;var returns=0
                    present("icon-press"){IconPickerPage(vm,ruleId,{returns++},selection=selected,onChoose={selected=it;callbacks++})}
                    if (glassIcon) {
                        // Popup rows are native RadioButtons; the anchor also displays
                        // "全部". Never dispatch to the covered anchor's matching text.
                        fun selectOption(value: String) {
                            clickText(value, Role.RadioButton)
                            await("Icon dropdown did not close after $value") {
                                nodes().none { it.node.config.contains(SemanticsProperties.Role) && it.node.config[SemanticsProperties.Role] == Role.RadioButton }
                            }
                        }
                        clickText("用途分类"); selectOption("全部")
                        clickText("图标来源"); selectOption("Glass")
                    }
                    await("Press icon missing"){find("icon_tile_$id")!=null}
                    fun iconPress(area:String,finish:Int,drag:Boolean=false) {
                        top();SystemClock.sleep(600)
                        lateinit var located:Located
                        ui{located=nodes().last{it.node.config.getOrElse(SemanticsProperties.TestTag){""}=="icon_tile_$id"}}
                        val bounds=located.node.boundsInWindow
                        val initialSelected=selected;val initialCallbacks=callbacks;val initialReturns=returns
                        val before=checkNotNull(runner.uiAutomation.takeScreenshot())
                        val beforeFile="${serial++}-icon-before-$area-$theme-$fontScale.png"
                        File(dir,beforeFile).outputStream().use{before.compress(Bitmap.CompressFormat.PNG,100,it)}
                        val position=IntArray(2);ui{located.root.getLocationOnScreen(position)}
                        val x=bounds.center.x+position[0]
                        val y=bounds.top+position[1]+(if(area=="glyph")26f else bounds.height/density-22f)*density
                        val now=SystemClock.uptimeMillis()
                        fun send(action:Int,dy:Float=0f) {
                            val event=android.view.MotionEvent.obtain(now,SystemClock.uptimeMillis(),action,x,y+dy,0)
                                .apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                            try{check(runner.uiAutomation.injectInputEvent(event,true))}finally{event.recycle()}
                        }
                        var ended=false
                        try {
                            send(android.view.MotionEvent.ACTION_DOWN);SystemClock.sleep(220)
                            check(selected==initialSelected && callbacks==initialCallbacks && returns==initialReturns){"Icon committed on ACTION_DOWN"}
                            val pressed=checkNotNull(runner.uiAutomation.takeScreenshot())
                            val pressedFile="${serial++}-icon-down-$area-$theme-$fontScale.png"
                            File(dir,pressedFile).outputStream().use{pressed.compress(Bitmap.CompressFormat.PNG,100,it)}
                            var changed=0;var total=0;var maximum=0
                            for(dx in 4 until (bounds.width/density).toInt()-4 step 3)for(dy in 4 until (bounds.height/density).toInt()-4 step 3) {
                                val px=(bounds.left+position[0]+dx*density).toInt();val py=(bounds.top+position[1]+dy*density).toInt()
                                val a=before.getPixel(px,py);val b=pressed.getPixel(px,py)
                                val delta=maxOf(abs(android.graphics.Color.red(a)-android.graphics.Color.red(b)),abs(android.graphics.Color.green(a)-android.graphics.Color.green(b)),abs(android.graphics.Color.blue(a)-android.graphics.Color.blue(b)))
                                total++;if(delta>=3)changed++;maximum=maxOf(maximum,delta)
                            }
                            pressed.recycle()
                            check(changed>total/20 && maximum>=4){"Icon has no transient feedback: $area selected=${initialSelected==id} changed=$changed/$total max=$maximum"}
                            if(drag)repeat(10){send(android.view.MotionEvent.ACTION_MOVE,-(it+1)*18*density);SystemClock.sleep(20)}
                            send(finish,if(drag)-180*density else 0f);ended=true;SystemClock.sleep(600)
                            val commits=if(finish==android.view.MotionEvent.ACTION_UP && !drag)1 else 0
                            check(callbacks==initialCallbacks+commits && returns==initialReturns+commits){"Icon gesture callback count incorrect: $callbacks $returns"}
                            if(commits==0)check(selected==initialSelected){"Cancelled icon changed selection"}
                            if(!drag) {
                                val settled=checkNotNull(runner.uiAutomation.takeScreenshot())
                                val settledFile="${serial++}-icon-settled-$area-$theme-$fontScale.png"
                                File(dir,settledFile).outputStream().use{settled.compress(Bitmap.CompressFormat.PNG,100,it)}
                                if(commits==0) {
                                    var changedAfter=0
                                    for(dx in 4 until (bounds.width/density).toInt()-4 step 3)for(dy in 4 until (bounds.height/density).toInt()-4 step 3) {
                                        val px=(bounds.left+position[0]+dx*density).toInt();val py=(bounds.top+position[1]+dy*density).toInt()
                                        if(before.getPixel(px,py)!=settled.getPixel(px,py))changedAfter++
                                    }
                                    check(changedAfter<total/20){"Icon feedback did not release: $changedAfter/$total"}
                                }
                                settled.recycle()
                            }
                            report.put(JSONObject().put("id","icon-press-$area-$finish-$drag-${initialSelected==id}").put("theme",theme).put("fontScale",fontScale)
                                .put("before",beforeFile).put("screenshot",pressedFile).put("changedSamples",changed).put("totalSamples",total).put("callbackDelta",commits)
                                .put("status","transient pixels, gesture cancellation and callback counts passed"))
                        } finally {
                            if(!ended)send(android.view.MotionEvent.ACTION_CANCEL)
                            before.recycle()
                        }
                    }
                    iconPress("glyph",android.view.MotionEvent.ACTION_CANCEL)
                    iconPress("label",android.view.MotionEvent.ACTION_CANCEL)
                    iconPress("glyph",android.view.MotionEvent.ACTION_UP,true)
                    iconPress("label",android.view.MotionEvent.ACTION_UP)
                    check(selected==id)
                    iconPress("glyph",android.view.MotionEvent.ACTION_CANCEL)
                    iconPress("label",android.view.MotionEvent.ACTION_CANCEL)
                    record("icon-press-final",false)
                    }
                    checkIconpress()
                }
                if(includes("rollback")) {
                    fun checkRollback() {
                    // Both entry routes and both draft origins use the same restored
                    // overview. All mutations remain in this owned repository draft.
                    for(command in listOf(false,true))for(existing in listOf(false,true)) {
                        val fresh=newCommandDefinition(command).copy(name="布局核查",hook=null,enabled=false)
                        val key=if(existing)"$ruleId-rollback-$command-$t-$scale" else if(command)"new-command" else "new-rule"
                        val value=fresh.copy(id=if(existing)key else fresh.id)
                        if(existing)repo.save(value)
                        val session=repo.edits.open(key,value,existing)
                        var opened:Route?=null
                        val label="rollback-$command-$existing"
                        present(label){CommandEditor(vm,Route.Editor(if(existing)key else "",command),{}, {opened=it})}
                        await("Editor missing"){find("command_save")!=null}
                        val kinds=if(command)listOf(CapabilityKind.ACTION)else CapabilityKind.entries.toList()
                        record("$label-empty")
                        for(kind in kinds) {
                            top();click("add_node_$kind")
                            check((opened as? Route.Capabilities)?.kind==kind){"Add capsule changed its destination"};opened=null
                            val fragment=if(kind==CapabilityKind.TRIGGER)NodeFragment(kind,trigger=TriggerInstance(id="${label}-trigger",spec=TimeTriggers.definitions.first().trigger!!))
                                else NodeFragment(kind,node=ScriptNode(id="${label}-$kind",source=if(kind==CapabilityKind.CONDITION)"true" else "1",editor=EditorMetadata(name="保留名称"),note="保留备注"))
                            ui{session.update(session.working.value.insertNode(InsertionTarget(kind),fragment))}
                            val first=session.working.value.let{if(kind==CapabilityKind.TRIGGER)it.triggerInstances().single().id else if(kind==CapabilityKind.CONDITION)it.conditions.single().id else it.actions.single().id}
                            top();click("node_menu_$first");clickText("复制")
                            val copied=CommandClipboard.matching(kind).first()
                            CommandClipboard.matching(kind).filter{it.id!=copied.id}.forEach{CommandClipboard.remove(it.id)}
                            top();click("node_paste_area_$kind");clickText("粘贴")
                            fun count()=session.working.value.let{if(kind==CapabilityKind.TRIGGER)it.triggerInstances().size else if(kind==CapabilityKind.CONDITION)it.conditions.size else it.actions.size}
                            await("Paste did not add one node"){count()==2}
                            val snapshot=session.working.value
                            check(snapshot.fragment(kind,first)==(if(kind==CapabilityKind.TRIGGER)NodeFragment(kind,trigger=snapshot.triggerInstances().first())else NodeFragment(kind,node=(if(kind==CapabilityKind.CONDITION)snapshot.conditions else snapshot.actions).first())))
                            top();click("node_menu_$first");clickText("禁用")
                            check(session.working.value.fragment(kind,first)?.let{it.node?.enabled ?: it.trigger!!.enabled}==false)
                            top();click("node_menu_$first");clickText("启用")
                            if(kind==CapabilityKind.CONDITION) {
                                top();click("node_menu_$first");clickText("取反")
                                check(session.working.value.conditions.first{it.id==first}.invert)
                            }
                            if(kind==CapabilityKind.ACTION) {
                                top();click("node_menu_$first");clickText("排序")
                                check(opened is Route.ActionOrder);opened=null
                            }
                            top()
                            ui{check("保留名称" !in texts());check(fragment.title in texts() || fragment.trigger?.spec?.title() in texts())}
                            click("node_menu_$first")
                            ui{check("编辑名称" !in texts()){ "Main editor retained node renaming" }}
                            clickText("备注")
                            editText("备注","应当取消的备注");clickText("取消")
                            check(session.working.value.fragment(kind,first)?.let{it.node?.note ?: it.trigger!!.note}==fragment.let{it.node?.note ?: it.trigger!!.note})
                            top();click("node_menu_$first");clickText("备注")
                            editText("备注","保留备注更新");click("node_annotation_save")
                            check(session.working.value.fragment(kind,first)?.let{it.node?.note ?: it.trigger!!.note}=="保留备注更新")
                            if(kind!=CapabilityKind.TRIGGER)check(session.working.value.fragment(kind,first)!!.node!!.editor.name=="保留名称")
                            record("$label-$kind-multiple")
                            top();click("delete_node_$first");await("Delete did not retain the other node"){count()==1}
                            record("$label-$kind-single")
                            if(kind!=CapabilityKind.TRIGGER)check((if(kind==CapabilityKind.CONDITION)session.working.value.conditions else session.working.value.actions).single().let{it.editor.name=="保留名称" && it.note=="保留备注"})
                        }
                        ui {check(nodes().none{it.node.config.getOrElse(SemanticsProperties.TestTag){""}.startsWith("node_copy_")})}
                        if(existing)check(repo.getRule(value.id)==value){"Editor controls published without parent confirmation"}
                        runBlocking{session.discard()}
                    }
                    }
                    checkRollback()
                }
                if(includes("iconperf","iconperf_before","iconperf_after")) {
                    fun checkIconperf() {
                    val entries=com.hewei.hukori.ui.icons.IconRegistry.entries
                    fun previous(query:String)=entries.filter { entry ->
                        query.trim().split(Regex("\\s+")).all{word->entry.name.contains(word,true) || UnifiedIconCategoryBaseline.keywords(entry.name).contains(word,true)}
                    }
                    val searchTimes=JSONArray()
                    // The cold registry load is shared. Alternate order to reduce warm-up bias.
                    for(query in listOf("ContentCopy","wifi","not-a-real-icon","复制")) {
                        val old=mutableListOf<Long>();val next=mutableListOf<Long>()
                        repeat(3){previous(query);IconCategories.filter(entries,"全部","常用",query,emptyList())}
                        repeat(12){iteration->for(before in if(iteration%2==0)listOf(true,false)else listOf(false,true)) {
                            val start=SystemClock.elapsedRealtimeNanos()
                            val count=if(before)previous(query).size else IconCategories.filter(entries,"全部","常用",query,emptyList()).size
                            (if(before)old else next)+=SystemClock.elapsedRealtimeNanos()-start
                            check(count>=0)
                        }}
                        val a=old.sorted()[old.size/2];val b=next.sorted()[next.size/2]
                        check(b<a){"Name-only filtering regressed for $query: $a -> $b ns"}
                        searchTimes.put(JSONObject().put("query",query).put("beforeMedianNs",a).put("afterMedianNs",b).put("beforeSamplesNs",JSONArray(old)).put("afterSamplesNs",JSONArray(next)))
                    }
                    val pageTimes=JSONArray()
                    val choices=if(includes("iconperf_before"))listOf(true)else if(includes("iconperf_after"))listOf(false)else listOf(true,false,false,true,true,false)
                    for((iteration,before) in choices.withIndex()) {
                        present("perf-blank-$iteration"){Text("图标性能核查")}
                        val started=SystemClock.elapsedRealtimeNanos()
                        ui {sample="perf-${before}-$iteration";content={if(before)UnifiedIconPickerBaseline(vm,ruleId,{},selection="material:Edit",onChoose={})else IconPickerPage(vm,ruleId,{},selection="material:Edit",onChoose={})}}
                        await("Performance page did not show icons"){nodes().any{it.node.config.getOrElse(SemanticsProperties.TestTag){""}==(if(before)"baseline_icon_material:AccountTree" else "icon_tile_material:AccountTree") && it.node.boundsInWindow.height>0}}
                        val elapsed=SystemClock.elapsedRealtimeNanos()-started
                        pageTimes.put(JSONObject().put("before",before).put("iteration",iteration).put("firstVisibleNs",elapsed))
                        record("perf-icons-$before-$iteration",false)
                    }
                    report.put(JSONObject().put("id","icon-performance").put("theme",theme).put("fontScale",fontScale).put("entries",entries.size).put("search",searchTimes).put("page",pageTimes)
                        .put("scope","Owned debug APK; same device and registry; median filter CPU plus first visible common icon; baseline 26659f7"))
                    report.writeResult()
                    }
                    checkIconperf()
                }
                if(includes("pages","scripts")) {
                    fun checkPages() {
                    fun codeEditor(view: View): CodeEditor? {
                        if (view is CodeEditor) return view
                        if (view is android.view.ViewGroup) repeat(view.childCount) {
                            codeEditor(view.getChildAt(it))?.let { editor -> return editor }
                        }
                        return null
                    }
                    for(condition in listOf(false,true))for(language in Language.entries) {
                        val script=ScriptNode(language=language,source=if(language==Language.SHELL)"# 界面核查\nprintf '界面核查'" else "// 界面核查\n1 + 1")
                        val scriptRule=base.copy(id="$ruleId-script-$condition-$language-$t-$scale",actions=if(condition)emptyList()else listOf(script),conditions=if(condition)listOf(script)else emptyList())
                        repo.save(scriptRule);repo.edits.open(scriptRule.id,scriptRule,true)
                        present("script-$condition-$language") { CompletionScriptScene(repo,Route.ScriptEditor(scriptRule.id,script.id,condition)) }
                        await("Editor did not load") {find("editor_shortcut_panel")!=null}
                        await("Editor comment was not tokenized") {
                            val editor = codeEditor(activity!!.window.decorView) ?: return@await false
                            val span = editor.styles?.spans?.read()?.getSpansOnLine(0)?.firstOrNull()
                            span != null && span.foregroundColorId >= 255 &&
                                editor.colorScheme.getColor(span.foregroundColorId) !=
                                editor.colorScheme.getColor(EditorColorScheme.TEXT_NORMAL)
                        }
                        ui {
                            val editor = checkNotNull(codeEditor(activity!!.window.decorView))
                            val scheme = editor.colorScheme
                            val background = scheme.getColor(EditorColorScheme.WHOLE_BACKGROUND)
                            val currentLine = ColorUtils.compositeColors(
                                scheme.getColor(EditorColorScheme.CURRENT_LINE), background)
                            val styles = checkNotNull(editor.styles) { "Tokenized editor styles were released before color verification" }
                            val comment = scheme.getColor(styles.spans.read().getSpansOnLine(0).first().foregroundColorId)
                            val foregrounds = mapOf(
                                "comment" to comment,
                                "lineNumber" to scheme.getColor(EditorColorScheme.LINE_NUMBER),
                                "currentLineNumber" to scheme.getColor(EditorColorScheme.LINE_NUMBER_CURRENT),
                            )
                            val contrasts = JSONObject()
                            for ((name, color) in foregrounds) {
                                val surfaces = if (name == "comment") listOf(background, currentLine)
                                    else listOf(if (name == "currentLineNumber") currentLine else background)
                                val ratio = surfaces.minOf { ColorUtils.calculateContrast(color, it) }
                                check(ratio >= 4.5) { "$name is not readable at $theme / $fontScale: $ratio" }
                                contrasts.put(name, ratio)
                            }
                            report.put(JSONObject().put("id", "script-contrast-$condition-$language")
                                .put("theme", theme).put("fontScale", fontScale).put("contrast", contrasts)
                                .put("status", "resolved native editor colors and tokenized comment"))
                        }
                        record("script-$condition-$language",scroll=false)
                    }
                    }
                    checkPages()
                }
                if(includes("dynamic")) {
                    fun checkDynamic() {
                    // The middle reveal must retain the ordinary gap between its neighbours at zero.
                    var middle by mutableIntStateOf(24)
                    present("contracting-gap") { FormBlocks(Modifier.padding(12.dp)) {
                        Box(Modifier.fillMaxWidth().height(40.dp).testTag("gap_first"))
                        Box(Modifier.fillMaxWidth().height(middle.dp).testTag("gap_middle"))
                        Box(Modifier.fillMaxWidth().height(40.dp).testTag("gap_last"))
                    } }
                    val contractions=JSONArray()
                    var previousHeight=24
                    var previousGap=48f
                    for(h in listOf(24,12,6,2,1,0)) {
                        ui { middle=h };SystemClock.sleep(80)
                        ui {
                            val first=find("gap_first")!!.boundsInRoot
                            val last=find("gap_last")!!.boundsInRoot
                            val actual=(last.top-first.bottom)/density
                            // Both adjacent gaps may contract with the middle slot.
                            // Verify visible invariants, not the old layout's choice
                            // to keep all surviving spacing on the trailing side.
                            check(actual>=maxOf(12f,h.toFloat())-.6f && actual<=h+24.6f){"Reveal gap bounds $h: $actual"}
                            check(previousGap-actual>=-.6f && previousGap-actual<=3*(previousHeight-h)+.6f){"Reveal gap jumped $h: $previousGap -> $actual"}
                            if(h==0)check(abs(actual-12f)<.6f){"Surviving section gap missing: $actual"}
                            if(h>=12)check(abs(actual-(24+h))<.6f){"Full section gaps missing: $actual"}
                            if(h>0) {
                                val slot=find("gap_middle")!!.boundsInRoot
                                check(slot.top>=first.bottom-1 && slot.bottom<=last.top+1){"Shrinking slot overlaps neighbours: $slot"}
                            }
                            contractions.put(JSONObject().put("heightDp",h).put("distanceDp",actual))
                            previousHeight=h;previousGap=actual
                        }
                    }
                    report.put(JSONObject().put("id","contracting-section-gap").put("theme",theme).put("fontScale",fontScale)
                        .put("frames",contractions).put("status","nonoverlap, monotonic contraction, small final frames and surviving 12dp gap passed"))
                    note("contracting-gap actual geometry passed $theme $fontScale")
                    for(type in DialogFieldKind.entries) {
                        val spec=DialogCapabilities.default(DialogKind.INPUT).copy(fields=listOf(DialogField("field",label="${type.title}字段",kind=type)))
                        openNode("input-${type.name}",NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=DialogCapabilities.provider(DialogKind.INPUT),configuration=DialogCapabilities.config(spec))))
                        record("input-${type.name}")
                    }
                    for(source in DialogSourceKind.entries) {
                        val spec=DialogCapabilities.default(DialogKind.INPUT).copy(source=DialogSource(source,""))
                        openNode("source-${source.name}",NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=DialogCapabilities.provider(DialogKind.INPUT),configuration=DialogCapabilities.config(spec))))
                        record("source-${source.name}")
                    }
                    for(mode in DialogTimeoutMode.entries) {
                        val spec=DialogCapabilities.default(DialogKind.ALERT).copy(timeoutMode=mode)
                        openNode("timeout-${mode.name}",NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=DialogCapabilities.provider(DialogKind.ALERT),configuration=DialogCapabilities.config(spec))))
                        record("timeout-${mode.name}")
                        if(mode!=DialogTimeoutMode.OFF) {clickText("设置方式");clickText("时分秒滚轮");record("timeout-${mode.name}-wheel")}
                    }
                    current?.let { runBlocking { it.discard() } };current=null
                    }
                    checkDynamic()
                }
                if(includes("panels")) {
                    fun checkPanels() {
                    present("library-filters") { CapabilityCatalogPage(vm,Route.Capabilities(),{}, {}) };clickText("筛选");record("library-filters")
                    present("new-collection") { CommandGrid(vm,true,{}) };clickDescription("添加指令");record("add-command-menu",false)
                    clickText("新建集合");record("new-collection");clickText("取消")
                    present("url-import") { CommandGrid(vm,true,{}) };clickDescription("添加指令");clickText("从 URL 导入");record("url-import")
                    editText("HTTPS 分享链接","http://invalid.local/");clickText("读取");await("Invalid import error missing"){"请输入 HTTPS 分享链接" in texts()};record("import-error");clickText("关闭")
                    present("sort-menu") { CommandGrid(vm,true,{}) };click("command_sort");record("sort-menu",false)
                    CommandClipboard.copy(NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=ToastCapability.SHOW,configuration=mapOf("message" to JsonPrimitive("长文本\n第二段")),note="第一段说明。\n\n第二段说明。")))
                    val entry=CommandClipboard.entries.value.first()
                    var clipboardAppearance by mutableStateOf(UiAppearance.GLASS)
                    present("clipboard-filled") {
                        CompositionLocalProvider(LocalAppearance provides LocalAppearance.current.copy(uiAppearance=clipboardAppearance)) {
                            CommandClipboardPage(vm,Route.Clipboard(),{})
                        }
                    };record("clipboard-filled")
                    top()
                    for(presentation in UiAppearance.entries) {
                    ui {clipboardAppearance=presentation};SystemClock.sleep(500)
                    for(label in listOf("触发器","条件","动作","全部")) {
                        // A scrollable native row is allowed to place other labels offscreen.
                        // Reveal the actual tab before selecting it, then verify the selected
                        // label's complete visible box independently of text-layout metadata.
                        fun filterLabel():SemanticsNode {
                            val filter=requireNotNull(find("clipboard_filter"))
                            return nodes().map{it.node}.last { n ->
                                n.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{it.text==label} &&
                                    n.config.contains(SemanticsActions.GetTextLayoutResult) &&
                                    generateSequence(n){it.parent}.any{it.id==filter.id}
                            }
                        }
                        ui {
                            val tab=generateSequence(filterLabel()){it.parent}
                                .first{it.config.getOrNull(SemanticsProperties.Role)==Role.Tab}
                            val bounds=tab.layoutInfo.coordinates.boundsInWindow(clipBounds=false)
                            val scroll=generateSequence(tab.parent){it.parent}.firstOrNull {
                                it.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                                    it.config.contains(SemanticsActions.ScrollBy)
                            }
                            if(scroll!=null) {
                                val viewport=scroll.boundsInWindow
                                val dx=when {
                                    bounds.right>viewport.right -> bounds.right-viewport.right
                                    bounds.left<viewport.left -> bounds.left-viewport.left
                                    else -> 0f
                                }
                                if(abs(dx)>1f)check(scroll.config[SemanticsActions.ScrollBy].action!!.invoke(dx,0f))
                            }
                        }
                        SystemClock.sleep(400)
                        clickText(label)
                        ui {
                            val labelNode=filterLabel()
                            val fullLabel=labelNode.layoutInfo.coordinates.boundsInWindow(clipBounds=false)
                            val visibleLabel=labelNode.boundsInWindow
                            check(visibleLabel.width>=fullLabel.width-1f && visibleLabel.height>=fullLabel.height-1f) {
                                "Selected filter label clipped $label: visible=$visibleLabel, full=$fullLabel"
                            }
                            val filterNode=requireNotNull(find("clipboard_filter"))
                            fun children(n:SemanticsNode):List<SemanticsNode> = listOf(n)+n.children.flatMap(::children)
                            val filterNodes=children(filterNode)
                            val tabs=filterNodes.filter{it.config.getOrNull(SemanticsProperties.Role)==Role.Tab}
                            check(tabs.count{it.config.getOrElse(SemanticsProperties.Selected){false}}==1){"Clipboard filter lost its unique selection"}
                            val selected=tabs.single{it.config.getOrElse(SemanticsProperties.Selected){false}}
                            check(children(selected).any{n->n.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{it.text==label}}){"Clipboard filter selection mismatch $label"}
                            val layouts=nodes().map{it.node}.filter{node->
                                generateSequence(node){it.parent}.any{it.id==filterNode.id}
                            }.flatMap{n->
                                val values=mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                                n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(values)
                                values
                            }.distinctBy{it.layoutInput.text.text}
                            // Compose 1.13 ParagraphLayoutCache recreates the semantics
                            // MultiParagraph at the parent's max width, but returns the native
                            // text's smaller layoutSize. Its hasVisualOverflow then compares
                            // different coordinate spaces. Reflow the same resolved intrinsics
                            // in the actual text box and keep raw metrics as diagnostic evidence.
                            val renderedLayouts=layouts.map(::measuredTextLayout)
                            val labelMetrics=JSONArray()
                            layouts.zip(renderedLayouts).forEach { (layout, rendered) ->
                                labelMetrics.put(JSONObject().put("text",layout.layoutInput.text.text)
                                    .put("width",layout.size.width).put("height",layout.size.height)
                                    .put("paragraphWidth",layout.multiParagraph.width)
                                    .put("lineLeft",layout.getLineLeft(0)).put("lineRight",layout.getLineRight(0))
                                    .put("glyphs",JSONArray().apply { for (offset in layout.layoutInput.text.indices) {
                                        val box=layout.getBoundingBox(offset)
                                        put(JSONObject().put("offset",offset).put("left",box.left).put("right",box.right)
                                            .put("top",box.top).put("bottom",box.bottom))
                                    } })
                                    .put("overflowWidth",layout.didOverflowWidth).put("overflowHeight",layout.didOverflowHeight)
                                    .put("renderedParagraphWidth",rendered.multiParagraph.width)
                                    .put("renderedOverflow",rendered.hasVisualOverflow)
                                    .put("renderedLineLeft",rendered.getLineLeft(0)).put("renderedLineRight",rendered.getLineRight(0))
                                    .put("renderedGlyphs",JSONArray().apply { for (offset in rendered.layoutInput.text.indices) {
                                        val box=rendered.getBoundingBox(offset)
                                        put(JSONObject().put("left",box.left).put("right",box.right)
                                            .put("top",box.top).put("bottom",box.bottom))
                                    } })
                                    .put("lineCount",layout.lineCount).put("ellipsized",(0 until layout.lineCount).any(layout::isLineEllipsized)))
                            }
                            report.put(JSONObject().put("id","clipboard-filter-measurement").put("selected",label)
                                .put("theme",theme).put("fontScale",fontScale).put("appearance",presentation.name).put("labels",labelMetrics))
                            check(layouts.map{it.layoutInput.text.text}.toSet()==setOf("全部","触发器","条件","动作") &&
                                layouts.all{(0 until it.lineCount).none(it::isLineEllipsized)} &&
                                renderedLayouts.all { layout ->
                                    !layout.hasVisualOverflow && layout.lineCount==1 &&
                                        !layout.isLineEllipsized(0) && layout.layoutInput.text.indices.all { offset ->
                                            val glyph=layout.getBoundingBox(offset)
                                            glyph.left>=-1f && glyph.right<=layout.size.width+1f &&
                                                glyph.top>=-1f && glyph.bottom<=layout.size.height+1f
                                        }
                                }) {
                                "Clipboard filter clipped labels at $theme/$fontScale/$presentation: $labelMetrics"
                            }
                            check((find("clipboard_entry_${entry.id}")!=null)==(label in listOf("动作","全部"))) {"Clipboard filter did not filter its owned entry $label"}
                            if(presentation==UiAppearance.ORDINARY)check(find("clipboard_filter_contour")!=null){"Ordinary appearance retained Glass tabs"}
                            else check(find("clipboard_filter_glass")!=null || find("clipboard_filter_glass_scrollable")!=null) {
                                "Glass filters fell back to ordinary tabs"
                            }
                            report.put(JSONObject().put("id","clipboard-filter-labels").put("selected",label).put("theme",theme)
                                .put("appearance",presentation.name).put("fontScale",fontScale).put("labelsUnclipped",true).put("singleSelection",true)
                                .put("renderer",when {
                                    find("clipboard_filter_glass")!=null -> "native-glass"
                                    find("clipboard_filter_glass_scrollable")!=null -> "native-glass-scrollable"
                                    else -> "native-contour"
                                }))
                        }
                    }
                    capture("clipboard-filter-readable-${presentation.name}")
                    }
                    clickText(nodeTitle(entry.fragment,vm));await("Clipboard preview missing"){"关闭" in texts()};record("clipboard-preview")
                    present("command-colors") { CommandOptionsPage(vm,ruleId,{}, {}) };clickText("颜色");record("command-colors")
                    present("editor-reset") { EditorSettingsPage({}, {}) };clickText("恢复文字与缩进默认设置");record("editor-reset");clickText("取消")
                    present("theme-value") { ThemeSettingsScreen(AppearancePreferences(themeMode=t),{}, {}) };click("theme_scale_slider_setting");record("theme-value");clickText("取消")
                    present("variable-error") { VariableDialog("",VariableValue(),{},true,{}) {_,_->} };clickText("保存");record("variable-error")
                    present("dictionary-error") { DictionaryManagerPage(vm,ruleId,"核查字典",false,VariableKind.DICTIONARY.empty(),{}, {}) };clickDescription("添加条目");clickText("保存");record("dictionary-error")
                    present("time-input") { TimeMinuteField("时间","09:00","panel",{}) };click("time_open_panel");clickText("设置方式");clickText("输入");record("time-input")
                    editText("小时（0–23）","25");record("time-input-error")
                    val d=DialogCapabilities.editorIds(DialogCapabilities.default(DialogKind.INPUT))
                    openNode("input-tools",NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=DialogCapabilities.provider(DialogKind.INPUT),configuration=DialogCapabilities.config(d))))
                    click("input_tools_标题");record("input-tools");click("input_context");record("input-context");click("reference_tools_close")
                    current?.let {runBlocking{it.discard()}}
                    val jsonParent=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=DialogCapabilities.provider(DialogKind.INPUT),configuration=DialogCapabilities.config(d))),InsertionTarget(CapabilityKind.ACTION))
                    val jsonChild=repo.edits.beginNode(jsonParent.key,jsonParent.value,collectionAddress="fields");current=jsonChild
                    present("json-buffer"){NodeCollectionPage(vm,Route.NodeCollection(jsonChild.key,"fields",d.fields.first().editorId),{}, {})}
                    editText("默认值","null");ui {check(nodes().any { it.node.config.getOrElse(SemanticsProperties.EditableText){AnnotatedString("")}.text=="null" })};record("json-explicit-null")
                    editText("默认值","{");await("JSON error missing"){"JSON 无效，尚未应用" in texts()};record("json-error")
                    editText("默认值","");record("json-empty")
                    runBlocking{jsonChild.discard();jsonParent.discard()};current=null
                    for(kind in DialogKind.entries) {
                        val spec=DialogCapabilities.default(kind).copy(message="较长的独立说明。\n\n第二段说明。",search=true,multiple=true,batchSelection=true,
                            fields=if(kind==DialogKind.INPUT)listOf(DialogField("required",label="必填输入",required=true))else emptyList(),
                            items=if(kind in setOf(DialogKind.CHOICE,DialogKind.LIST,DialogKind.MENU))List(8){DialogItem("$it","项目 $it","条目说明",JsonPrimitive(it))}else emptyList())
                        present("runtime-expanded-$kind") {DialogContent(spec,AppearancePreferences(themeMode=t),finish={},preview=false)}
                        if(kind==DialogKind.INPUT) click("dialog_button_ok")
                        record("runtime-expanded-$kind")
                        if(kind in setOf(DialogKind.CHOICE,DialogKind.LIST,DialogKind.MENU)) ui {
                            val list=requireNotNull(find("dialog_rows"))
                            val last=requireNotNull(find("dialog_item_7"))
                            val full=last.layoutInfo.coordinates.boundsInWindow(clipBounds=false)
                            val visible=last.boundsInWindow
                            check(visible.height>=full.height-1f && visible.width>=full.width-1f) {
                                "Runtime $kind cannot expose one complete option: full=$full visible=$visible viewport=${list.boundsInWindow}"
                            }
                            val cancel=requireNotNull(find("dialog_button_cancel"))
                            (listOf(cancel)+listOfNotNull(find("dialog_button_ok"))).forEach { button ->
                                check(button.boundsInWindow.height>=button.size.height-1f) { "Runtime $kind clipped an action" }
                            }
                            report.put(JSONObject().put("id","runtime-readable-option").put("kind",kind.name)
                                .put("theme",theme).put("fontScale",fontScale).put("fullRowHeightPx",full.height)
                                .put("visibleRowHeightPx",visible.height).put("viewportHeightPx",list.boundsInWindow.height)
                                .put("lastOptionFullyVisible",true))
                        }
                    }
                    }
                    checkPanels()
                }
                fun verifyApplicationSetSharedSearch() {
                    // The shared SearchPage callback also owns CommandGrid's add menu.
                    // Exercise both real list consumers after recreation, without creating
                    // or publishing commands; picker-only coverage would miss this owner.
                    for(command in listOf(true,false)) {
                        val id="application-set-shared-search-"+if(command)"direct" else "auto"
                        fun hasDescription(value:String)=nodes().any { (_,node) ->
                            node.boundsInWindow.width>0 && node.boundsInWindow.height>0 &&
                                value in node.config.getOrElse(SemanticsProperties.ContentDescription){emptyList()}
                        }
                        present(id) {CommandGrid(vm,command,{})}
                        await("Command list add control missing") {hasDescription("添加指令")}
                        click("home_search_anchor")
                        await("Command list search missing") {find("home_search_query")!=null}
                        val retainedQuery="Hukori appset callback"
                        var inputAccepted = false
                        fun searchInputState(): JSONObject {
                            // Icon descriptions belong to children in the unmerged tree.
                            // Read the clickable button's merged node in the same window;
                            // retain the raw properties separately for diagnosis.
                            val mergedNodes = nodes(includeUnplaced = true, mergingEnabled = true)
                                .associateBy { it.root to it.node.id }
                            val searchNodes = JSONArray()
                            for ((root, node) in nodes(includeUnplaced = true)) {
                                val tag = node.config.getOrElse(SemanticsProperties.TestTag) { "" }
                                if (tag !in setOf("home_search_query", "home_search_cancel", "home_search_anchor")) continue
                                val mergedNode = mergedNodes[root to node.id]?.node
                                val mergedDescriptions = mergedNode?.config
                                    ?.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }.orEmpty()
                                searchNodes.put(JSONObject().put("tag", tag).put("nodeId", node.id)
                                    .put("rootIdentity", System.identityHashCode(root))
                                    .put("currentActivityRoot", root === activity?.window?.decorView)
                                    .put("attached", root.isAttachedToWindow).put("windowFocus", root.hasWindowFocus())
                                    .put("placed", isPlaced(node)).put("bounds", node.boundsInWindow.toString())
                                    .put("width", node.boundsInWindow.width).put("height", node.boundsInWindow.height)
                                    .put("descriptions", JSONArray(node.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }))
                                    .put("mergedNodePresent", mergedNode != null)
                                    .put("mergedDescriptions", JSONArray(mergedDescriptions))
                                    .put("clickable", node.config.contains(SemanticsActions.OnClick) && node.config[SemanticsActions.OnClick].action != null)
                                    .put("disabled", node.config.contains(SemanticsProperties.Disabled))
                                    .put("focused", node.config.getOrElse(SemanticsProperties.Focused) { false })
                                    .put("text", node.config.getOrElse(SemanticsProperties.EditableText) { AnnotatedString("") }.text))
                            }
                            return JSONObject().put("inputAccepted", inputAccepted).put("nodes", searchNodes)
                                .put("addVisible", hasDescription("添加指令"))
                                .put("closeAddVisible", hasDescription("关闭新增菜单"))
                        }
                        // Preserve early input and the original assertion. Record actual draws
                        // before any settle wait so overwritten input and stale roots stay visible.
                        drawFrames(id+"-input", {
                            inputAccepted = find("home_search_query")!!.config[SemanticsActions.SetText]
                                .action?.invoke(AnnotatedString(retainedQuery)) == true
                            File(dir, "$id-input-delivery.json").writeText(searchInputState().toString(2))
                            check(inputAccepted) { "Command-list search rejected SetText: $id" }
                        }, ::searchInputState)
                        capture(id+"-input")
                        await("Search text did not reach the rendered field") {
                            find("home_search_query")?.config?.getOrElse(SemanticsProperties.EditableText){AnnotatedString("")}?.text==retainedQuery
                        }
                        val preparedFrames=drawFrames(id+"-before-recreation",{
                            (app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                                .hideSoftInputFromWindow(activity!!.window.decorView.windowToken,0)
                        },{
                            JSONObject().put("query",find("home_search_query")?.config?.getOrElse(SemanticsProperties.EditableText){AnnotatedString("")}?.text)
                                .put("addVisible",hasDescription("添加指令"))
                                .put("closeAddVisible",hasDescription("关闭新增菜单"))
                        })
                        val preparedTail=preparedFrames.takeLast(5)
                        ui {check(preparedTail.size==5 && preparedTail.all {
                            it.optString("query")==retainedQuery && !it.getBoolean("addVisible") && !it.getBoolean("closeAddVisible")
                        }) {"Command-list search changed before recreation: $id"}}
                        val beforeRotation=activity
                        ui {activity!!.recreate()}
                        await("Command list search recreation") {activity!==beforeRotation && find("home_search_query")!=null}
                        val frames=drawFrames(id+"-restored",{}, {
                            JSONObject().put("query",find("home_search_query")?.config?.getOrElse(SemanticsProperties.EditableText){AnnotatedString("")}?.text)
                                .put("addVisible",hasDescription("添加指令"))
                                .put("closeAddVisible",hasDescription("关闭新增菜单"))
                        })
                        val tail=frames.takeLast(5)
                        ui {check(tail.size==5 && tail.all {it.optString("query")==retainedQuery && !it.getBoolean("addVisible") && !it.getBoolean("closeAddVisible")}) {
                            "Restored command-list search lost its text or visibility callback: $id"
                        }}
                        val restoredImage=capture(id+"-restored")
                        // Resolve before sampling; invoke on the main thread in mutate without
                        // click()'s sleeps, so the first closing/opening draws remain observable.
                        fun searchClick(tag: String): () -> Boolean {
                            var action: (() -> Boolean)? = null
                            ui {
                                fun descendants(node: SemanticsNode): List<SemanticsNode> =
                                    listOf(node) + node.children.flatMap(::descendants)
                                val root = checkNotNull(find(tag)) { "Missing search control: $tag" }
                                val target = descendants(root).firstOrNull { it.config.contains(SemanticsActions.OnClick) }
                                    ?: generateSequence(root.parent) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
                                action = checkNotNull(target).config[SemanticsActions.OnClick].action
                            }
                            return checkNotNull(action) { "Search control has no click action: $tag" }
                        }
                        fun searchNodes(frame: JSONObject, tag: String): List<JSONObject> {
                            val entries = frame.getJSONArray("nodes")
                            return (0 until entries.length()).map(entries::getJSONObject).filter { it.getString("tag") == tag }
                        }
                        fun visibleSearchNode(node: JSONObject) = node.getBoolean("currentActivityRoot") &&
                            node.getBoolean("attached") && node.getBoolean("windowFocus") && node.getBoolean("placed") &&
                            node.getDouble("width") > 0 && node.getDouble("height") > 0 && !node.getBoolean("disabled")
                        fun closedSearch(frame: JSONObject): Boolean {
                            val anchor = searchNodes(frame, "home_search_anchor").singleOrNull()
                            val descriptions = anchor?.getJSONArray("mergedDescriptions")
                            return searchNodes(frame, "home_search_query").isEmpty() &&
                                searchNodes(frame, "home_search_cancel").isEmpty() && anchor != null &&
                                visibleSearchNode(anchor) && anchor.getBoolean("clickable") && anchor.getBoolean("mergedNodePresent") &&
                                descriptions != null && (0 until descriptions.length()).any { descriptions.getString(it) == "搜索标题或描述" } &&
                                frame.getBoolean("addVisible") && !frame.getBoolean("closeAddVisible")
                        }
                        fun reopenedSearch(frame: JSONObject): Boolean {
                            val query = searchNodes(frame, "home_search_query").singleOrNull()
                            val cancel = searchNodes(frame, "home_search_cancel").singleOrNull()
                            return query != null && visibleSearchNode(query) && query.getString("text").isEmpty() &&
                                cancel != null && visibleSearchNode(cancel) &&
                                !frame.getBoolean("addVisible") && !frame.getBoolean("closeAddVisible")
                        }
                        fun settleSearch(suffix: String, tag: String, expected: (JSONObject) -> Boolean): List<JSONObject> {
                            val action = searchClick(tag)
                            val transition = drawFrames(id+suffix, { check(action()) { "Search click rejected: $tag" } }, ::searchInputState)
                            val drawn = transition.filter { it.getLong("frameTimeNanos") > 0 }
                            check(drawn.size >= 5 && drawn.takeLast(5).all(expected)) {
                                "Shared search did not settle after $suffix: $id"
                            }
                            if (suffix == "-closing" || suffix == "-final-closing") {
                                val anchorBounds = drawn.takeLast(5).map { frame ->
                                    searchNodes(frame, "home_search_anchor").single().getString("bounds")
                                }
                                check(anchorBounds.distinct().size == 1) {
                                    "Shared search anchor geometry did not settle after $suffix: $id"
                                }
                            }
                            return transition
                        }
                        settleSearch("-closing", "home_search_cancel", ::closedSearch)
                        val closedImage=capture(id+"-closed")
                        settleSearch("-reopening", "home_search_anchor", ::reopenedSearch)
                        val reopenedImage=capture(id+"-reopened")
                        settleSearch("-final-closing", "home_search_cancel", ::closedSearch)
                        val finalClosedImage=capture(id+"-final-closed")
                        report.put(JSONObject().put("id",id).put("theme",theme).put("fontScale",fontScale)
                            .put("queryRetained",true).put("addMenuSuppressed",true).put("addControlRestored",true)
                            .put("closeReopenContract",1).put("closedStableDrawFrames",5).put("reopenedStableDrawFrames",5)
                            .put("finalClosedStableDrawFrames",5).put("reopenedQueryEmpty",true)
                            .put("stableDrawFrames",5).put("restoredImage",restoredImage).put("closedImage",closedImage)
                            .put("reopenedImage",reopenedImage).put("finalClosedImage",finalClosedImage)
                            .put("screenshots",JSONArray(listOf(restoredImage,closedImage,reopenedImage,finalClosedImage)))
                            .put("status","drawn close / empty reopen / final close asserted; manual visual review pending"))
                    }
                }
                fun verifyApplicationSets() {
                    fun focusPickerSearch() {
                        ui { check(find("home_search_query")!!.config[SemanticsActions.RequestFocus].action!!.invoke()) }
                        await("Stationary picker search did not focus") { find("home_search_cancel") != null }
                    }
                    fun pickerSearchCancelled(): Boolean =
                        find("home_search_query")?.config?.getOrNull(SemanticsProperties.EditableText)?.text == "" &&
                            find("home_search_cancel") == null
                    val directorySnapshots = kotlinx.coroutines.flow.MutableStateFlow(
                        com.hewei.hukori.runtime.InstalledApplicationCatalog.Snapshot(ready=true, revision=41))
                    var directoryActive by mutableStateOf(true)
                    present("application-set-directory-lifecycle") {
                        val snapshot = rememberApplicationCatalog(directorySnapshots, directoryActive)
                        Text("directory-revision:${snapshot.revision}")
                    }
                    await("Warm directory snapshot or collector missing") {
                        directorySnapshots.subscriptionCount.value==1 && "directory-revision:41" in texts()
                    }
                    directorySnapshots.value=directorySnapshots.value.copy(revision=42)
                    await("Active directory update was lost") {"directory-revision:42" in texts()}
                    ui {directoryActive=false}
                    await("Leaving directory page retained its collector") {
                        directorySnapshots.subscriptionCount.value==0 && "directory-revision:42" in texts()
                    }
                    directorySnapshots.value=directorySnapshots.value.copy(revision=43)
                    runner.waitForIdleSync()
                    ui {check("directory-revision:42" in texts()) {"Leaving page changed its rendered snapshot"}}
                    ui {directoryActive=true}
                    await("Reactivated directory did not read the latest snapshot") {
                        directorySnapshots.subscriptionCount.value==1 && "directory-revision:43" in texts()
                    }
                    ui {content={}}
                    await("Disposed directory page retained its collector") {directorySnapshots.subscriptionCount.value==0}
                    report.put(JSONObject().put("id","application-set-directory-lifecycle").put("theme",theme)
                        .put("fontScale",fontScale).put("activeUpdates",true).put("inactiveFrozen",true)
                        .put("resumeLatest",true).put("collectorsAfterDispose",0))
                    for(multi in listOf(false,true)) for(component in listOf(false,true)) {
                        val provider=if(multi)ApplicationSetCapabilities.CREATE else ApplicationSetCapabilities.CONTAINS
                        val definition=ApplicationSetCapabilities.definitions.single {it.script?.provider==provider}
                        val fieldKey=if(multi)"packageNames" else "packageName"
                        val inputLabel=if(multi)"包名 / 每行一个" else "包名"
                        val original="hukori.field.original"
                        val raw=if(multi)"hukori.field.first\n\nhukori.field.second\n" else "hukori.field.second"
                        val values=mapOf(fieldKey to JsonPrimitive(original))
                        val node=if(component)ScriptNode(component=CapabilityRef(definition.id,definition.version,values))
                            else ScriptNode(provider=provider,configuration=values)
                        val parentBefore=repo.edits.find(ruleId)!!.working.value
                        val fieldEdit=repo.edits.beginNode(ruleId,NodeFragment(definition.kind,node=node),InsertionTarget(definition.kind));current=fieldEdit
                        var fieldClosed=false
                        var lateFieldInput:((AnnotatedString)->Boolean)?=null
                        fun fieldValue():String {
                            val selected=fieldEdit.value.node!!
                            return ((selected.component?.arguments ?: selected.configuration)[fieldKey] as JsonPrimitive).content
                        }
                        fun replaceField(text:String) {
                            val label=fieldLabel(inputLabel)
                            val input=nodes().first { (_,n)->n.config.contains(SemanticsActions.SetText) &&
                                generateSequence(n){it.parent}.any{it.id==label.id} }.node
                            lateFieldInput=input.config[SemanticsActions.SetText].action
                            check(lateFieldInput?.invoke(AnnotatedString(text))==true)
                        }
                        present("application-set-field-$multi-$component") {
                            ApplicationFieldPickerPage(vm,fieldEdit.key,fieldKey,multi,{fieldClosed=true;content={}})
                        }
                        await("Field child draft ready") {find("application_field_save")!=null}
                        ui {replaceField(raw);activity!!.onBackPressedDispatcher.onBackPressed()}
                        await("Same-turn field input lost its discard prompt") {find("node_discard_confirm")!=null}
                        check(fieldValue()==original && repo.edits.find(ruleId)!!.working.value==parentBefore)
                        clickText("继续编辑")
                        await("Field input was normalized before confirmation") {nodes().any {(_,n)->
                            n.config.getOrElse(SemanticsProperties.EditableText){AnnotatedString("")}.text==raw}}
                        val beforeRotation=activity
                        ui {activity!!.recreate()}
                        await("Field draft did not survive Activity recreation") {
                            activity!==beforeRotation && find("application_field_save")!=null && nodes().any {(_,n)->
                                n.config.getOrElse(SemanticsProperties.EditableText){AnnotatedString("")}.text==raw}}
                        val finalRaw=if(multi)raw+"hukori.field.last\n" else "hukori.field.last"
                        ui {replaceField(finalRaw);check(find("application_field_save")!!.config[SemanticsActions.OnClick].action?.invoke()==true)}
                        await("Same-turn field confirmation did not close") {fieldClosed}
                        check(fieldValue()==finalRaw.lines().map(String::trim).filter(String::isNotBlank).distinct().joinToString("\n"))
                        check(repo.edits.find(ruleId)!!.working.value==parentBefore) {"Field selection published the parent command"}
                        val confirmed=fieldValue()
                        ui {lateFieldInput?.invoke(AnnotatedString("hukori.field.late"))}
                        check(fieldValue()==confirmed)
                        fieldClosed=false
                        present("application-set-field-unchanged-$multi-$component") {
                            ApplicationFieldPickerPage(vm,fieldEdit.key,fieldKey,multi,{fieldClosed=true;content={}})
                        }
                        await("Reopened field child ready") {find("application_field_save")!=null}
                        ui {activity!!.onBackPressedDispatcher.onBackPressed()}
                        await("Unchanged field child did not close") {fieldClosed}
                        check(fieldValue()==confirmed)
                        runBlocking {fieldEdit.discard()};current=null
                        check(repo.edits.find(ruleId)!!.working.value==parentBefore)
                        report.put(JSONObject().put("id","application-set-field-draft-$multi-$component")
                            .put("theme",theme).put("fontScale",fontScale).put("rawInputRetained",true)
                            .put("sameTurnBack",true).put("rotation",true).put("explicitConfirm",true)
                            .put("parentUnpublished",true).put("lateInputRejected",true))
                    }
                    for (provider in ApplicationSetCapabilities.providers) {
                        val node=ScriptNode(provider=provider,configuration=mapOf("setId" to JsonPrimitive("all")))
                        val safe=node.copy(configuration=node.configuration.filterKeys { key -> ApplicationSetCapabilities.definitions.single { it.script?.provider==provider }.parameters.any { it.key==key } })
                        openNode("application-set-$provider",NodeFragment(if(provider in ApplicationSetCapabilities.conditions)CapabilityKind.CONDITION else CapabilityKind.ACTION,node=safe))
                        if(provider in setOf(ApplicationSetCapabilities.RENAME,ApplicationSetCapabilities.ADD,
                                ApplicationSetCapabilities.REMOVE,ApplicationSetCapabilities.DELETE,
                                ApplicationSetCapabilities.EXISTS,ApplicationSetCapabilities.CONTAINS)) {
                            ui {
                                val toolbar=requireNotNull(find("application_set_management_toolbar"))
                                check(generateSequence(toolbar.parent){it.parent}.none {
                                    it.config.getOrElse(PreferenceContourKey){""}=="transparent"
                                }) { "Independent application-set toolbar belongs outside the preference contour" }
                                val option=nodes().map {it.node}.filter {
                                    it.config.getOrElse(PreferenceContourKey){""} in setOf("row","surface") &&
                                        it.boundsInWindow.bottom<=toolbar.boundsInWindow.top+1 && it.boundsInWindow.height>0
                                }.maxBy {it.boundsInWindow.bottom}
                                check(abs((toolbar.boundsInWindow.top-option.boundsInWindow.bottom)/density-12f)<.6f) {
                                    "Independent application-set toolbar needs the shared 12dp section gap"
                                }
                                val icon=requireNotNull(find("manage_application_sets"))
                                check(icon.size.width>=48*density-1 && icon.size.height>=48*density-1)
                            }
                        }
                        ui { check(ApplicationSetCapabilities.definitions.single {it.script?.provider==provider}.name in texts()) {
                            "Native application-set title fell back to the script language: $provider"
                        } }
                        record("application-set-$provider")
                    }
                    // Run independent component/process drafts before opening the trigger picker.
                    // Closing these pages must not replace its still-unconfirmed selection.
                    // Both retained layouts must share history without publishing the child.
                    for(serviceProvider in listOf(ApplicationServices.START_SERVICE,ApplicationServices.KILL)) {
                        val definition=ApplicationServices.definitions.single {it.script?.provider==serviceProvider}
                        val single=serviceProvider==ApplicationServices.START_SERVICE
                        val fieldKey=if(single)"component" else "processes"
                        val label=if(single)"组件（包名/类名）" else "目标（每行一个）"
                        val original=if(single)"hukori.fixture/hukori.fixture.Service" else "hukori.fixture:worker"
                        val modified=if(single)"hukori.fixture/hukori.fixture.OtherService" else "hukori.fixture:other"
                        val originalValues=mapOf(fieldKey to JsonPrimitive(original))
                        val child=repo.edits.beginNode(ruleId,NodeFragment(definition.kind,
                            node=ScriptNode(provider=serviceProvider,configuration=originalValues)),InsertionTarget(definition.kind));current=child
                        val parentBefore=repo.edits.find(ruleId)!!.working.value
                        var serviceClosed=false
                        present("application-set-preserved-route-$serviceProvider") {
                            ApplicationServicePickerPage(vm,child,{serviceClosed=true;content={}})
                        }
                        val fieldTag="reference_input_$label"
                        await("Preserved route ready") {find(fieldTag)!=null}
                        ui {
                            check(find(fieldTag)!!.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(modified))==true)
                        }
                        await("Preserved route input updated") {find(fieldTag)?.config?.getOrElse(SemanticsProperties.EditableText){AnnotatedString("")}?.text==modified}
                        ui {check(find(fieldTag)!!.config[SemanticsActions.SetSelection].action?.invoke(1,5,false)==true)}
                        await("Preserved route initial selection") {
                            find(fieldTag)?.config?.getOrElse(SemanticsProperties.TextSelectionRange){androidx.compose.ui.text.TextRange.Zero}==androidx.compose.ui.text.TextRange(1,5)
                        }
                        val selectionFrames=drawFrames("application-set-preserved-route-$serviceProvider-anchor-selection",{}, {
                            val selection=find(fieldTag)!!.config[SemanticsProperties.TextSelectionRange]
                            JSONObject().put("selectionStart",selection.start).put("selectionEnd",selection.end)
                        })
                        check(selectionFrames.isNotEmpty() && selectionFrames.all {
                            it.getInt("selectionStart")==1 && it.getInt("selectionEnd")==5
                        }) { "$serviceProvider idle search geometry cleared the input selection" }
                        focusPickerSearch()
                        await("Preserved route search ready") {find("home_search_query")!=null && find(fieldTag)!=null}
                        ui {
                            check(find(fieldTag)!!.config[SemanticsProperties.EditableText].text==modified)
                            val restoredSelection=find(fieldTag)!!.config[SemanticsProperties.TextSelectionRange]
                            note("preserved route $serviceProvider search selection=$restoredSelection")
                            check(restoredSelection==androidx.compose.ui.text.TextRange(1,5)) { "$serviceProvider search lost selection: $restoredSelection" }
                        }
                        click("input_tools_$label")
                        await("Preserved route undo ready") {find("input_history_back")!=null}
                        click("input_history_back")
                        click("reference_tools_close")
                        await("Preserved route shared undo") {find("reference_tools_dialog")==null &&
                            find(fieldTag)?.config?.getOrElse(SemanticsProperties.EditableText){AnnotatedString("")}?.text==original}
                        click("home_search_cancel")
                        await("Preserved route browse field restored after closing search") {
                            pickerSearchCancelled() &&
                                find(fieldTag)?.config?.getOrNull(SemanticsProperties.EditableText)?.text==original &&
                                find(fieldTag)?.config?.contains(SemanticsActions.SetText)==true
                        }
                        ui {check(find(fieldTag)!!.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(modified))==true)}
                        check(child.value.node!!.configuration==originalValues)
                        ui {activity!!.onBackPressedDispatcher.onBackPressed()}
                        await("Preserved route discard prompt") {find("node_discard_confirm")!=null}
                        click("node_discard_confirm")
                        await("Preserved route closed") {serviceClosed}
                        check(child.value.node!!.configuration==originalValues && repo.edits.find(ruleId)!!.working.value==parentBefore)
                        runBlocking {child.discard()};current=null
                        report.put(JSONObject().put("id","application-set-preserved-route-"+serviceProvider).put("theme",theme).put("fontScale",fontScale)
                            .put("sharedHistory",true).put("selectionRetained",true).put("anchorSelectionRetained",true)
                            .put("undoRestored",true).put("cancelUnpublished",true))
                    }

                    // New explicit selections retain this exact directory/user identity.
                    // The legacy manual package below must retain its unqualified spelling.
                    val selectionProfile=directoryFixture?.profileKey ?: checkNotNull(repo.directoryProfiles.value).owner.key
                    check(repo.directoryProfiles.value?.owner?.key==selectionProfile)
                    val systemSet="system@${selectionProfile.directory}:${selectionProfile.serial}"
                    val userSet="user@${selectionProfile.directory}:${selectionProfile.serial}"
                    fun checkSelection(id:String, actual:ApplicationTargetSelection, expected:ApplicationTargetSelection) {
                        report.put(JSONObject().put("id",id).put("theme",theme).put("fontScale",fontScale)
                            .put("actualPackages",JSONArray(actual.packages.toList()))
                            .put("actualSetIds",JSONArray(actual.setIds.toList()))
                            .put("expectedPackages",JSONArray(expected.packages.toList()))
                            .put("expectedSetIds",JSONArray(expected.setIds.toList()))
                            .put("exactMatch",actual==expected))
                        check(actual==expected) { "$id saved $actual; expected $expected" }
                    }
                    val trigger=TriggerSpec(provider=ApplicationTriggers.PROCESS,configuration=mapOf("apps" to JsonArray(listOf(JsonPrimitive("hukori.missing.fixture")))))
                    val edit=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(spec=trigger)),InsertionTarget(CapabilityKind.TRIGGER));current=edit
                    var closed=false
                    present("application-set-trigger-picker") { ApplicationPickerPage(vm,edit.key,{closed=true},{}) }
                    await("Application picker ready") { texts().contains("监听范围") }
                    clickText("应用集")
                    await("Application set page ready") { texts().contains("Xposed 模块") }
                    fun pagerProbe():JSONObject {
                        val value=JSONObject()
                        for(label in listOf("系统应用","手动填写包名 / 每行一个")) {
                            val bounds=nodes().map { it.node }.filter { n -> n.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{it.text==label} }
                                .map { it.boundsInRoot }.filter { it.width>0 && it.height>0 }.maxByOrNull { it.width }
                            if(bounds!=null)value.put(label,JSONObject().put("x",bounds.left.toDouble()).put("width",bounds.width.toDouble()))
                        }
                        return value
                    }
                    fun pagerMotion(id:String,tab:String,reverse:Boolean=false) {
                        val frames=drawFrames(id,mutate={check(clickableLabel(tab).node.config[SemanticsActions.OnClick].action?.invoke()==true)},
                            probe=::pagerProbe,atFrame={frame->if(reverse && frame==6)check(clickableLabel("应用").node.config[SemanticsActions.OnClick].action?.invoke()==true)})
                        val positions=listOf("系统应用","手动填写包名 / 每行一个").map { label ->
                            frames.mapNotNull { it.optJSONObject(label)?.optDouble("x")?.toInt() }.distinct().size
                        }
                        check(positions.maxOrNull()!!>=3) { "Application-set pager jumped without measurable intermediate positions: $positions" }
                        report.put(JSONObject().put("id",id+"-assertions").put("theme",theme).put("fontScale",fontScale)
                            .put("distinctPositions",JSONArray(positions)).put("status","intermediate rendered positions checked; final page checked separately"))
                    }
                    pagerMotion("application-set-pager-to-app","应用")
                    await("Pager app endpoint") {nodes().any { (_,n)->n.boundsInWindow.width>100*density && n.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{it.text=="手动填写包名 / 每行一个"} }}
                    pagerMotion("application-set-pager-reverse","应用集",reverse=true)
                    await("Pager reverse endpoint") {nodes().any { (_,n)->n.boundsInWindow.width>0 && n.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{it.text=="手动填写包名 / 每行一个"} }}
                    pagerMotion("application-set-pager-to-sets","应用集")
                    await("Pager set endpoint") {clickableLabel("系统应用").node.boundsInWindow.width>100*density}
                    measuredGap("application-set-row-continuity",{clickableLabel("全部应用").node},{clickableLabel("系统应用").node},0f)
                    fun setChecked():Boolean {
                        fun descend(n:SemanticsNode):List<SemanticsNode> = listOf(n)+n.children.flatMap(::descend)
                        return descend(clickableLabel("系统应用").node).first { it.config.contains(SemanticsProperties.ToggleableState) }
                            .config[SemanticsProperties.ToggleableState]==androidx.compose.ui.state.ToggleableState.On
                    }
                    fun setPress(release:Boolean) {
                        runner.waitForIdleSync();SystemClock.sleep(600)
                        lateinit var row:Located
                        var beforeChecked=false
                        ui {row=clickableLabel("系统应用");beforeChecked=setChecked()}
                        val bounds=row.node.boundsInRoot
                        val offset=IntArray(2);ui {row.root.getLocationOnScreen(offset)}
                        check(bounds.width>120*density && bounds.height>=48*density)
                        val before=checkNotNull(runner.uiAutomation.takeScreenshot())
                        val prefix="${serial++}-appset-press-$release-$beforeChecked-$theme-$fontScale"
                        File(dir,"$prefix-before.png").outputStream().use {before.compress(Bitmap.CompressFormat.PNG,100,it)}
                        val down=SystemClock.uptimeMillis()
                        fun send(action:Int) {
                            val event=android.view.MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,
                                bounds.center.x+offset[0],bounds.center.y+offset[1],0).apply {source=android.view.InputDevice.SOURCE_TOUCHSCREEN}
                            try {check(runner.uiAutomation.injectInputEvent(event,true))} finally {event.recycle()}
                        }
                        var ended=false
                        try {
                            send(android.view.MotionEvent.ACTION_DOWN)
                            // The scroll container defers PressInteraction until tap/scroll
                            // resolution; sample drawn feedback, not a fixed sleep after input.
                            val heldFrames=mutableListOf<Long>()
                            val pressedDrawn=CountDownLatch(1)
                            var firstDraw=0L
                            var frameTime=0L
                            lateinit var pressFrame:Choreographer.FrameCallback
                            ui {
                                pressFrame=Choreographer.FrameCallback { time ->
                                    frameTime=time;drawTick++;activity!!.window.decorView.invalidate()
                                    if(pressedDrawn.count>0)Choreographer.getInstance().postFrameCallback(pressFrame)
                                }
                                afterDraw={
                                    if(frameTime!=0L && heldFrames.lastOrNull()!=frameTime && pressedDrawn.count>0) {
                                        if(firstDraw==0L)firstDraw=frameTime
                                        heldFrames+=frameTime
                                        if(heldFrames.size>=8 && frameTime-firstDraw>=300_000_000L)pressedDrawn.countDown()
                                    }
                                }
                                Choreographer.getInstance().postFrameCallback(pressFrame)
                            }
                            try {check(pressedDrawn.await(3,TimeUnit.SECONDS)) {"Application-set press did not draw"}}
                            finally {ui {Choreographer.getInstance().removeFrameCallback(pressFrame);afterDraw=null}}
                            ui {check(setChecked()==beforeChecked) {"Application-set row committed on pointer down"}}
                            val pressed=checkNotNull(runner.uiAutomation.takeScreenshot())
                            try {
                                File(dir,"$prefix-down.png").outputStream().use {pressed.compress(Bitmap.CompressFormat.PNG,100,it)}
                                var changed=0;var total=0
                                for(x in 18 until (bounds.width/density).toInt()-18 step 4)for(y in 8 until (bounds.height/density).toInt()-8 step 4) {
                                    val px=(bounds.left+offset[0]+x*density).toInt();val py=(bounds.top+offset[1]+y*density).toInt()
                                    val a=before.getPixel(px,py);val b=pressed.getPixel(px,py)
                                    if(maxOf(abs(android.graphics.Color.red(a)-android.graphics.Color.red(b)),abs(android.graphics.Color.green(a)-android.graphics.Color.green(b)),abs(android.graphics.Color.blue(a)-android.graphics.Color.blue(b)))>=3)changed++
                                    total++
                                }
                                check(changed>total/25) {"Application-set row has no transient press feedback: $changed/$total"}
                                var tintedCorners=0
                                for(dx in 1..3)for(dy in 1..3)for(right in listOf(false,true))for(bottom in listOf(false,true)) {
                                    val px=(offset[0]+if(right)bounds.right-dx*density else bounds.left+dx*density).toInt()
                                    val py=(offset[1]+if(bottom)bounds.bottom-dy*density else bounds.top+dy*density).toInt()
                                    val a=before.getPixel(px,py);val b=pressed.getPixel(px,py)
                                    if(maxOf(abs(android.graphics.Color.red(a)-android.graphics.Color.red(b)),abs(android.graphics.Color.green(a)-android.graphics.Color.green(b)),abs(android.graphics.Color.blue(a)-android.graphics.Color.blue(b)))>4)tintedCorners++
                                }
                                check(tintedCorners==0) {"Transparent application-set row leaked press color into rounded corners: $tintedCorners"}

                                report.put(JSONObject().put("id","application-set-press-feedback").put("theme",theme).put("fontScale",fontScale)
                                    .put("selectedBefore",beforeChecked).put("release",release).put("changedSamples",changed).put("samples",total)
                                    .put("heldDrawFrames",heldFrames.size).put("heldDrawMillis",(heldFrames.last()-heldFrames.first())/1_000_000.0)
                                    .put("sampling","actual drawn frames after pointer delivery; original pixel and corner thresholds")
                                    .put("before","$prefix-before.png").put("pressed","$prefix-down.png"))
                            } finally {pressed.recycle()}
                            send(if(release)android.view.MotionEvent.ACTION_UP else android.view.MotionEvent.ACTION_CANCEL);ended=true
                            SystemClock.sleep(600)
                            ui {check(setChecked()==if(release)!beforeChecked else beforeChecked) {"Application-set release/cancel changed selection incorrectly"}}
                            val settled=checkNotNull(runner.uiAutomation.takeScreenshot())
                            try {
                                File(dir,"$prefix-settled.png").outputStream().use {settled.compress(Bitmap.CompressFormat.PNG,100,it)}
                                if(!release) {
                                    var changed=0;var total=0
                                    for(x in 18 until (bounds.width/density).toInt()-18 step 4)for(y in 8 until (bounds.height/density).toInt()-8 step 4) {
                                        val px=(bounds.left+offset[0]+x*density).toInt();val py=(bounds.top+offset[1]+y*density).toInt()
                                        val a=before.getPixel(px,py);val b=settled.getPixel(px,py)
                                        if(maxOf(abs(android.graphics.Color.red(a)-android.graphics.Color.red(b)),abs(android.graphics.Color.green(a)-android.graphics.Color.green(b)),abs(android.graphics.Color.blue(a)-android.graphics.Color.blue(b)))>4)changed++
                                        total++
                                    }
                                    check(changed<=total/50) {"Cancelled application-set row retained press feedback: $changed/$total"}
                                }
                            } finally {settled.recycle()}
                            check(ApplicationTargetSelection.from(edit.value.trigger!!.spec).setIds.isEmpty()) {"Row press bypassed picker confirmation"}
                        } finally {if(!ended)send(android.view.MotionEvent.ACTION_CANCEL);before.recycle()}
                    }
                    setPress(false);setPress(true);setPress(false)
                    fun visibleText(value:String)=nodes().any { (_,n) ->
                        n.boundsInWindow.width>0 && n.boundsInWindow.height>0 &&
                            n.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{it.text==value}
                    }
                    val pagerProbe=ApplicationPickerPagerProbe()
                    fun settleApplicationPicker(id:String, labels:List<String>, absent:String?=null, imeHidden:Boolean=false) {
                        // Visibility can become true during pager/animateItem motion. Capture
                        // actual draw frames, then prove a stable endpoint before geometry.
                        val frames=drawFrames(id,{}, {
                            JSONObject().also { snapshot ->
                                val unplaced=nodes(includeUnplaced=true).map { it.node }.filter { !isPlaced(it) }
                                    .flatMap { it.config.getOrElse(SemanticsProperties.Text){emptyList()}.map { text -> text.text } }
                                    .filter { it in labels || it==absent }
                                snapshot.put("unplacedLabels",JSONArray(unplaced))
                                snapshot.put("pagerStates",pagerProbe.snapshot(nodes().map {it.node}))
                                val decor = activity?.window?.decorView
                                val insets = decor?.let { androidx.core.view.ViewCompat.getRootWindowInsets(it) }
                                snapshot.put("imeBottom", insets?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom ?: 0)
                                    .put("imeVisible", insets?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) ?: false)
                                    .put("viewFocus", decor?.findFocus()?.javaClass?.name ?: "")
                                val inputs = JSONArray()
                                for ((root, node) in nodes(includeUnplaced = true)) {
                                    val focused = node.config.getOrElse(SemanticsProperties.Focused) { false }
                                    if (!focused && !node.config.contains(SemanticsProperties.EditableText)) continue
                                    inputs.put(JSONObject().put("nodeId", node.id)
                                        .put("tag", node.config.getOrElse(SemanticsProperties.TestTag) { "" })
                                        .put("focused", focused).put("placed", isPlaced(node))
                                        .put("currentActivityRoot", root === decor)
                                        .put("rootIdentity", System.identityHashCode(root))
                                        .put("windowFocus", root.hasWindowFocus())
                                        .put("bounds", node.boundsInWindow.toString()))
                                }
                                snapshot.put("inputs", inputs)
                                for(label in labels+listOfNotNull(absent)) {
                                    val node=nodes().map {it.node}.filter { n ->
                                        n.config.getOrElse(SemanticsProperties.Text){emptyList()}.any {it.text==label} &&
                                            n.boundsInWindow.width>0 && n.boundsInWindow.height>0
                                    }.maxByOrNull {it.boundsInWindow.width*it.boundsInWindow.height}
                                    if(node!=null) {
                                        val b=node.boundsInWindow
                                        // Floating labels scale after layout. Compare drawn window bounds,
                                        // keeping the unscaled layout width for diagnosis.
                                        val full=node.layoutInfo.coordinates.boundsInWindow(clipBounds=false)
                                        snapshot.put(label,JSONObject().put("left",b.left.toDouble()).put("top",b.top.toDouble())
                                            .put("right",b.right.toDouble()).put("bottom",b.bottom.toDouble())
                                            .put("layoutWidth",node.size.width).put("drawnWidth",full.width.toDouble())
                                            .put("drawnHeight",full.height.toDouble()))
                                    }
                                }
                            }
                        })
                        val tail=frames.takeLast(5)
                        try {
                        check(tail.size==5)
                        if (imeHidden) check(tail.all { !it.optBoolean("imeVisible") && it.optInt("imeBottom") == 0 }) {
                            "$id: the closed search must not leave or reopen its keyboard"
                        }
                        for(label in labels) {
                            check(tail.all {it.has(label)}) {"$id: expected visible endpoint $label"}
                            val boxes=tail.map {it.getJSONObject(label)}
                            check(boxes.all { box ->
                                box.getDouble("right") - box.getDouble("left") >= box.getDouble("drawnWidth") - 1.0 &&
                                    box.getDouble("bottom") - box.getDouble("top") >= box.getDouble("drawnHeight") - 1.0
                            }) {
                                "$id: endpoint still clipped for $label"
                            }
                            for(edge in listOf("left","top","right","bottom")) {
                                val values=boxes.map {it.getDouble(edge)}
                                check(values.maxOrNull()!!-values.minOrNull()!!<=1.0) {"$id: endpoint still moving for $label/$edge"}
                            }
                        }
                        if(absent!=null)check(tail.none {it.has(absent)}) {"$id: outgoing page still visible"}
                        report.put(JSONObject().put("id",id+"-assertions").put("theme",theme).put("fontScale",fontScale)
                            .put("stableDrawFrames",5).put("expectedLabels",JSONArray(labels)).put("endpointStable",true))
                        } catch(failure:Throwable) {
                            runner.uiAutomation.takeScreenshot()?.let { bitmap ->
                                try {File(dir,"$id-failed-$theme-$fontScale.png").outputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}}
                                finally {bitmap.recycle()}
                            }
                            throw failure
                        }
                    }
                    fun swipeApplications(left:Boolean, stationaryRelease:Boolean=true, distanceFraction:Float=.8f) {
                        var box=androidx.compose.ui.geometry.Rect.Zero
                        var offset=IntArray(2)
                        ui {
                            val page=checkNotNull(nodes().filter { it.node.config.getOrElse(SemanticsProperties.TestTag){""}=="application_list_ready" }
                                .maxByOrNull { it.node.boundsInRoot.width*it.node.boundsInRoot.height }) {
                                "Application picker must remain mounted before its physical swipe"
                            }
                            box=page.node.boundsInRoot
                            page.root.getLocationOnScreen(offset)
                            check(box.width>150*density && box.height>100*density)
                        }
                        val down=SystemClock.uptimeMillis()
                        val points=JSONArray()
                        val trace=JSONObject().put("id","application-set-physical-swipe").put("theme",theme).put("fontScale",fontScale)
                            .put("left",left).put("boxLeft",box.left.toDouble()).put("boxRight",box.right.toDouble())
                            .put("boxTop",box.top.toDouble()).put("boxBottom",box.bottom.toDouble()).put("distanceFraction",distanceFraction.toDouble())
                            .put("stationaryRelease",stationaryRelease)
                            .put("gesture",if(stationaryRelease) "physical drag with stationary release; not a fling-speed benchmark" else "physical drag with immediate release").put("points",points)
                        report.put(trace)
                        fun send(action:Int,fraction:Float) {
                            val x=box.left+box.width*(if(left).9f-distanceFraction*fraction else .1f+distanceFraction*fraction)+offset[0]
                            val y=box.top+box.height*.6f+offset[1]
                            val eventTime=SystemClock.uptimeMillis()
                            val event=android.view.MotionEvent.obtain(down,eventTime,action,x,y,0)
                                .apply{source=android.view.InputDevice.SOURCE_TOUCHSCREEN}
                            try {
                                check(runner.uiAutomation.injectInputEvent(event,true))
                                points.put(JSONObject().put("action",action).put("eventTime",eventTime)
                                    .put("deliveredAt",SystemClock.uptimeMillis()).put("x",x.toDouble()).put("y",y.toDouble()))
                            } finally {event.recycle()}
                        }
                        fun endpoint(name:String) { ui {
                            val labels=JSONArray()
                            for(label in listOf("手动填写包名 / 每行一个","应用包名 / 每行一个","系统应用")) {
                                nodes().map {it.node}.filter {n->n.config.getOrElse(SemanticsProperties.Text){emptyList()}.any {it.text==label}}
                                    .forEach {n->labels.put(JSONObject().put("label",label).put("left",n.boundsInWindow.left.toDouble())
                                        .put("right",n.boundsInWindow.right.toDouble()).put("layoutWidth",n.size.width))}
                            }
                            trace.put(name,labels)
                            trace.put(name+"Pager",pagerProbe.snapshot(nodes().map {it.node}))
                        } }
                        var ended=false
                        try {
                            endpoint("beforeDown");send(android.view.MotionEvent.ACTION_DOWN,0f);endpoint("afterDown")
                            repeat(12) {SystemClock.sleep(16);send(android.view.MotionEvent.ACTION_MOVE,(it+1)/12f)}
                            endpoint("dragEnd")
                            // End a deliberate drag at rest. Record real timestamps so a
                            // failed snap is distinguishable from injected fling timing.
                            if(stationaryRelease) repeat(12) {SystemClock.sleep(16);send(android.view.MotionEvent.ACTION_MOVE,1f)}
                            endpoint("beforeRelease")
                            send(android.view.MotionEvent.ACTION_UP,1f);ended=true
                            endpoint("afterRelease")
                        } finally {if(!ended)send(android.view.MotionEvent.ACTION_CANCEL,1f)}
                    }
                    fun awaitSearchApplicationPage(id:String, appLabel:String) {
                        // The stationary input stays mounted; still require the requested
                        // query and the actual result page before measuring geometry.
                        await("Search query and application page ready: $id") {
                            find("home_search_query")?.config?.getOrElse(SemanticsProperties.EditableText){AnnotatedString("")}?.text=="系统" &&
                                find("application_list_ready")!=null && visibleText(appLabel)
                        }
                        ui {
                            (app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                                .hideSoftInputFromWindow(activity!!.window.decorView.windowToken,0)
                        }
                        settleApplicationPicker(id,listOf(appLabel),"系统应用")
                    }
                    fun rotatedSearchRoundTrip(id:String, appLabel:String) {
                        val beforeRotation=activity
                        ui {activity!!.recreate()}
                        // WindowInspector can still expose the old window during recreation.
                        // Require an actual draw and the query in this new focused decor.
                        await("Application picker search recreation") {
                            val host=activity
                            host!=null && host!==beforeRotation && lastDrawnActivity===host &&
                                host.window.decorView.isAttachedToWindow && host.window.decorView.isShown &&
                                host.window.decorView.hasWindowFocus() && nodes().any { located ->
                                    located.root===host.window.decorView &&
                                        located.node.config.getOrElse(SemanticsProperties.TestTag){""}=="home_search_query"
                                }
                        }
                        ui {
                            check(find("home_search_query")!!.config[SemanticsProperties.EditableText].text=="系统")
                            (app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                                .hideSoftInputFromWindow(activity!!.window.decorView.windowToken,0)
                        }
                        settleApplicationPicker("$id-restored-search-sets",listOf("系统应用"))
                        swipeApplications(false)
                        await("Restored search swiped to applications") {visibleText(appLabel) && !visibleText("系统应用")}
                        settleApplicationPicker("$id-restored-search-app",listOf(appLabel),"系统应用")
                        click("home_search_cancel")
                        await("Restored search closed on applications") {pickerSearchCancelled() && visibleText(appLabel)}
                        // This endpoint proves the restored search layout owns currentPage.
                        // Returning to sets before closing would mask a stale ordinary page.
                        settleApplicationPicker("$id-restored-close-app",listOf(appLabel),"系统应用",imeHidden=true)
                        focusPickerSearch()
                        await("Reopened search after recreation") {find("home_search_query")!=null}
                        ui {
                            check(find("home_search_query")!!.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("系统"))==true)
                        }
                        awaitSearchApplicationPage("$id-reopened-search-app",appLabel)
                        swipeApplications(true)
                        await("Reopened search swiped to sets") {visibleText("系统应用")}
                        settleApplicationPicker("$id-reopened-search-sets",listOf("系统应用"))
                        report.put(JSONObject().put("id",id+"-rotation").put("theme",theme).put("fontScale",fontScale)
                            .put("queryRetained",true).put("closedOnSwipedPage",true).put("reopenedAndSwiped",true))
                    }
                    var sharedInputHistoryVerified=false
                    fun actionSearchRoundTrip(id:String) {
                        clickText("应用")
                        settleApplicationPicker("$id-app-page",listOf("应用包名 / 每行一个"),"系统应用")
                        if(!sharedInputHistoryVerified) {
                            val fieldTag="reference_input_应用包名 / 每行一个"
                            var originalInput=""
                            var updatedInput=""
                            ui {
                                val field=checkNotNull(find(fieldTag))
                                originalInput=field.config[SemanticsProperties.EditableText].text
                                updatedInput=originalInput+"\nhukori.history.probe"
                                check(field.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(updatedInput))==true)
                            }
                            await("Shared picker input did not update") {find(fieldTag)?.config?.getOrElse(SemanticsProperties.EditableText){AnnotatedString("")}?.text==updatedInput}
                            ui {
                                check(find(fieldTag)!!.config[SemanticsActions.SetSelection].action?.invoke(1,5,false)==true)
                                (app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                                    .hideSoftInputFromWindow(activity!!.window.decorView.windowToken,0)
                            }
                            clickText("应用集")
                            await("Input history set page") {visibleText("系统应用")}
                            focusPickerSearch()
                            await("Input history search presentation") {find("home_search_query")!=null && find(fieldTag)!=null}
                            ui {
                                val field=find(fieldTag)!!
                                check(field.config[SemanticsProperties.EditableText].text==updatedInput)
                                check(field.config[SemanticsProperties.TextSelectionRange]==androidx.compose.ui.text.TextRange(1,5))
                            }
                            click("input_tools_应用包名 / 每行一个")
                            await("Input history tools") {find("input_history_back")!=null}
                            click("input_history_back")
                            click("reference_tools_close")
                            await("Shared undo did not restore the original package input") {
                                find("reference_tools_dialog")==null && find(fieldTag)?.config?.getOrElse(SemanticsProperties.EditableText){AnnotatedString("")}?.text==originalInput
                            }
                            click("home_search_cancel")
                            await("History search did not cancel") {pickerSearchCancelled()}
                            clickText("应用")
                            settleApplicationPicker("$id-history-restored",listOf("应用包名 / 每行一个"),"系统应用")
                            ui {check(find(fieldTag)!!.config[SemanticsProperties.EditableText].text==originalInput)}
                            report.put(JSONObject().put("id","application-set-input-history").put("theme",theme).put("fontScale",fontScale)
                                .put("sharedAcrossPagesAndSearch",true).put("selectionRetained",true).put("undoRestored",true))
                            sharedInputHistoryVerified=true
                        }
                        focusPickerSearch()
                        await("Action shared search") {find("home_search_query")!=null}
                        ui {check(find("home_search_query")!!.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("系统"))==true)}
                        awaitSearchApplicationPage("$id-initial-search-app","应用包名 / 每行一个")
                        swipeApplications(true)
                        await("Action search set page") {visibleText("系统应用")}
                        settleApplicationPicker("$id-filtered-page",listOf("系统应用"))
                        rotatedSearchRoundTrip(id,"应用包名 / 每行一个")
                        click("home_search_cancel")
                        await("Action restored set page") {visibleText("全部应用") && visibleText("Xposed 模块")}
                        settleApplicationPicker("$id-restored-list",listOf("全部应用","系统应用","用户应用","Xposed 模块"),imeHidden=true)
                        measuredGap("$id-restored-continuity",{clickableLabel("全部应用").node},{clickableLabel("系统应用").node},0f)
                    }
                    swipeApplications(false)
                    await("Swipe to applications") {visibleText("手动填写包名 / 每行一个")}
                    settleApplicationPicker("application-set-app-page-settle",listOf("手动填写包名 / 每行一个"),"系统应用")
                    swipeApplications(true,distanceFraction=.2f)
                    settleApplicationPicker("application-set-short-left-stays",listOf("手动填写包名 / 每行一个"),"系统应用")
                    swipeApplications(true,stationaryRelease=false)
                    settleApplicationPicker("application-set-immediate-left",listOf("系统应用"),"手动填写包名 / 每行一个")
                    swipeApplications(false,distanceFraction=.2f)
                    settleApplicationPicker("application-set-short-right-stays",listOf("系统应用"),"手动填写包名 / 每行一个")
                    swipeApplications(false,stationaryRelease=false)
                    settleApplicationPicker("application-set-immediate-right",listOf("手动填写包名 / 每行一个"),"系统应用")
                    focusPickerSearch()
                    await("Shared app/set search") {find("home_search_query")!=null}
                    ui {check(find("home_search_query")!!.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("系统"))==true)}
                    awaitSearchApplicationPage("application-set-trigger-initial-search-app","手动填写包名 / 每行一个")
                    swipeApplications(true)
                    await("Shared search on set page") {visibleText("系统应用") && !visibleText("用户应用")}
                    ui {check(find("home_search_query")!!.config[SemanticsProperties.EditableText].text=="系统")}
                    settleApplicationPicker("application-set-filtered-page-settle",listOf("系统应用"),"手动填写包名 / 每行一个")
                    rotatedSearchRoundTrip("application-set-trigger-search","手动填写包名 / 每行一个")
                    record("application-set-swipe-shared-search",false)
                    ui {check(find("home_search_query")!!.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(""))==true)}
                    click("home_search_cancel")
                    await("Set page after closing search") {visibleText("用户应用")}
                    settleApplicationPicker("application-set-restored-list-settle",listOf("全部应用","系统应用","用户应用","Xposed 模块"),"手动填写包名 / 每行一个")
                    record("application-set-picker-union",false)
                    click("application_picker_save")
                    await("Application selection confirmation") { closed }
                    val selection=ApplicationTargetSelection.from(requireNotNull(edit.value.trigger).spec)
                    checkSelection("application-set-trigger-saved-identity",selection,
                        ApplicationTargetSelection(setOf("hukori.missing.fixture"),setOf(systemSet)))
                    closed=false
                    present("application-set-trigger-cancel") { ApplicationPickerPage(vm,edit.key,{closed=true},{}) }
                    await("Reopened application picker") { texts().contains("监听范围") }
                    clickText("应用集")
                    ui {
                        check(clickableLabel("用户应用").node.config[SemanticsActions.OnClick].action?.invoke()==true)
                        activity!!.onBackPressedDispatcher.onBackPressed()
                    }
                    await("Same-turn set selection lost its discard prompt") {find("node_discard_confirm")!=null}
                    clickText("继续编辑")
                    check(!closed)
                    clickDescription("返回");clickText("放弃修改")
                    await("Picker discard completion") {closed}
                    check(ApplicationTargetSelection.from(requireNotNull(edit.value.trigger).spec)==selection)
                    closed=false
                    present("application-set-trigger-immediate-save") {ApplicationPickerPage(vm,edit.key,{closed=true},{})}
                    await("Immediate-save trigger picker") {texts().contains("监听范围")}
                    clickText("应用集")
                    ui {
                        check(clickableLabel("用户应用").node.config[SemanticsActions.OnClick].action?.invoke()==true)
                        check(find("application_picker_save")!!.config[SemanticsActions.OnClick].action?.invoke()==true)
                    }
                    await("Same-turn trigger selection was not saved") {closed}
                    checkSelection("application-set-trigger-immediate-saved-identity",
                        ApplicationTargetSelection.from(requireNotNull(edit.value.trigger).spec),selection.copy(setIds=setOf(systemSet,userSet)))
                    report.put(JSONObject().put("id","application-set-same-turn-trigger-back-save").put("theme",theme).put("fontScale",fontScale))
                    runBlocking {edit.discard()};current=null
                    for(provider in ApplicationActions.targeted+ApplicationActions.CLEAR_BACKGROUND+ApplicationPackageTargets.providers) {
                        val packageKey=ApplicationPackageTargets.packageKey(provider) ?: if(provider==ApplicationActions.CLEAR_BACKGROUND)"excludedPackages" else "packages"
                        val setKey=if(provider==ApplicationActions.CLEAR_BACKGROUND)"excludedApplicationSetIds" else "applicationSetIds"
                        val node=ScriptNode(provider=provider,configuration=mapOf(packageKey to JsonPrimitive("hukori.uninstalled.fixture")))
                        val kind=if(provider in SystemControls.conditions) CapabilityKind.CONDITION else CapabilityKind.ACTION
                        val actionEdit=repo.edits.beginNode(ruleId,NodeFragment(kind,node=node),InsertionTarget(kind));current=actionEdit
                        var actionClosed=false
                        present("application-set-action-$provider") {ApplicationPickerPage(vm,actionEdit.key,{actionClosed=true},{})}
                        await("Action app/set tabs") {"应用集" in texts()}
                        clickText("应用集");clickText("用户应用")
                        actionSearchRoundTrip("application-set-native-search-$provider")
                        click("application_action_picker_save");await("Action union confirmation") {actionClosed}
                        check(actionEdit.value.node!!.configuration[packageKey]==JsonPrimitive("hukori.uninstalled.fixture"))
                        val actualSets=actionEdit.value.node!!.configuration[setKey]
                        check(actualSets==JsonPrimitive(userSet)) { "$provider saved $actualSets; expected $userSet" }
                        report.put(JSONObject().put("id","application-set-action-saved-identity-$provider").put("theme",theme)
                            .put("fontScale",fontScale).put("setId",actualSets.toString()).put("expectedSetId",userSet))
                        present("application-set-action-summary-$provider") {NodeConfigurationPage(vm,actionEdit,{}, {}, {})}
                        await("Set summary missing") {texts().any { "1 个应用集" in it }}
                        record("application-set-action-union-$provider",false)
                        runBlocking {actionEdit.discard()};current=null
                    }
                    for(provider in ApplicationPackageTargets.providers) {
                        val definition=requireNotNull(SystemControls.definition(provider))
                        val packageKey=requireNotNull(ApplicationPackageTargets.packageKey(provider))
                        // Set-only selection and confirm in one main-thread turn: validation must
                        // read the current child, not the last rendered empty configuration.
                        val original=mapOf(packageKey to JsonPrimitive(""))
                        val node=ScriptNode(component=CapabilityRef(definition.id,definition.version,original))
                        val child=repo.edits.beginNode(ruleId,NodeFragment(definition.kind,node=node),InsertionTarget(definition.kind));current=child
                        var closedChild=false
                        present("application-set-component-$provider") {ApplicationPickerPage(vm,child.key,{closedChild=true},{})}
                        await("Component app/set tabs") {"应用集" in texts()}
                        actionSearchRoundTrip("application-set-component-search-$provider")
                        ui {
                            check(clickableLabel("系统应用").node.config[SemanticsActions.OnClick].action?.invoke()==true)
                            check(child.value.node!!.component!!.arguments==original) {"Selection leaked before confirmation"}
                            check(find("application_action_picker_save")!!.config[SemanticsActions.OnClick].action?.invoke()==true)
                        }
                        await("Component set-only immediate confirmation") {closedChild}
                        check(child.value.node!!.component!!.arguments[packageKey]==original[packageKey])
                        val actualSets=child.value.node!!.component!!.arguments["applicationSetIds"]
                        check(actualSets==JsonPrimitive(systemSet)) { "$provider component saved $actualSets; expected $systemSet" }
                        report.put(JSONObject().put("id","application-set-component-saved-identity-$provider").put("theme",theme)
                            .put("fontScale",fontScale).put("setId",actualSets.toString()).put("expectedSetId",systemSet))
                        runBlocking {child.discard()};current=null
                        report.put(JSONObject().put("id","application-set-component-union-$provider").put("theme",theme).put("fontScale",fontScale))
                    }
                    val manager="hukori-ui-appsets-${java.util.UUID.randomUUID()}"
                    try {
                        activeApplicationSetManager=manager
                        val managerSession=runBlocking {repo.openApplicationSetManagementDraft(manager)}
                        val managerBeforeSectionCheck = managerSession.value
                        val sectionFixture = ApplicationSet(name = "Hukori section boundary")
                        try {
                            ui {
                                managerSession.value = managerBeforeSectionCheck.copy(
                                    working = managerBeforeSectionCheck.working.copy(sets = listOf(sectionFixture)))
                            }
                            present("application-set-manager") {ApplicationSetManagementPage(vm,manager,{}, {})}
                            await("Application set management section ready") {texts().contains(sectionFixture.name)}
                            record("application-set-manager")
                        } finally {
                            ui { managerSession.value = managerBeforeSectionCheck }
                        }
                        fun verifyManagerSearchScroll() {
                            val original=managerSession.value
                            val fixtures=List(32) { index ->
                                ApplicationSet(name="Hukori scroll fixture ${index.toString().padStart(2,'0')}")
                            }
                            val browseAnchorIndex=16
                            val sectionItems=ApplicationSetCapabilities.builtins.size+2
                            val browseTag="application_set_manager_browse_list"
                            val searchTag="application_set_manager_search_list"
                            fun offset(tag:String)=checkNotNull(find(tag))
                                .config[SemanticsProperties.VerticalScrollAxisRange].value()
                            fun probe()=JSONObject().also { row ->
                                row.put("queryVisible",find("home_search_query")!=null)
                                row.put("cancelVisible",find("home_search_cancel")!=null)
                                val list=find(browseTag)
                                if(list!=null)row.put("browseOffset",offset(browseTag).toDouble())
                                val anchor=find("application_set_edit_${fixtures[browseAnchorIndex].id}")
                                if(anchor!=null)row.put("anchorTop",anchor.boundsInWindow.top.toDouble())
                            }
                            try {
                                repo.updateApplicationSetManagementDraft(manager,
                                    original.copy(working=original.working.copy(sets=fixtures)))
                                await("Management fixture list ready") {visibleText(fixtures.first().name)}
                                ui {check(find(browseTag)!!.config[SemanticsActions.ScrollToIndex].action
                                    ?.invoke(sectionItems+browseAnchorIndex)==true)}
                                await("Management browse anchor scrolled") {
                                    visibleText(fixtures[browseAnchorIndex].name) && offset(browseTag)>0f
                                }
                                val before=drawFrames("application-set-manager-scroll-before",{},::probe).takeLast(5)
                                val originalOffset=before.last().getDouble("browseOffset")
                                val originalTop=before.last().getDouble("anchorTop")
                                check(before.all {kotlin.math.abs(it.getDouble("browseOffset")-originalOffset)<0.01 &&
                                    kotlin.math.abs(it.getDouble("anchorTop")-originalTop)<=1.0})
                                click("home_search_anchor")
                                await("Management search list opened") {find("home_search_query")!=null && find(searchTag)!=null}
                                ui {check(find("home_search_query")!!.config[SemanticsActions.SetText].action
                                    ?.invoke(AnnotatedString(fixtures.last().name))==true)}
                                await("Management exact search result") {
                                    visibleText(fixtures.last().name) && !visibleText(fixtures[browseAnchorIndex].name)
                                }
                                // Clearing may retain the selected result's key at the viewport edge.
                                // Wait for the expanded list to draw before scrolling it separately.
                                drawFrames("application-set-manager-search-cleared",{
                                    check(find("home_search_query")!!.config[SemanticsActions.SetText].action
                                        ?.invoke(AnnotatedString(""))==true)
                                },::probe)
                                ui {check(find(searchTag)!!.config[SemanticsActions.ScrollToIndex].action
                                    ?.invoke(sectionItems+4)==true)}
                                await("Management search scrolled independently") {
                                    visibleText(fixtures[4].name) && offset(searchTag)>0f &&
                                        kotlin.math.abs(offset(searchTag).toDouble()-originalOffset)>0.01
                                }
                                val closing=drawFrames("application-set-manager-scroll-closing",{
                                    check(find("home_search_cancel")!!.config[SemanticsActions.OnClick].action?.invoke()==true)
                                },::probe)
                                val tail=closing.takeLast(5)
                                check(tail.all {!it.getBoolean("queryVisible") && !it.getBoolean("cancelVisible") &&
                                    kotlin.math.abs(it.getDouble("browseOffset")-originalOffset)<0.01 &&
                                    kotlin.math.abs(it.getDouble("anchorTop")-originalTop)<=1.0}) {
                                    "Application-set manager search changed the browsing anchor"
                                }
                                record("application-set-manager-search-restored",false)
                                click("home_search_anchor")
                                await("Management search reopened empty") {find("home_search_query")
                                    ?.config?.getOrElse(SemanticsProperties.EditableText){AnnotatedString("missing")}?.text==""}
                                click("home_search_cancel")
                                await("Management reopened search closed") {find("home_search_query")==null}
                                check(repo.applicationSets.value==original.baseline) {"Management scroll fixture published its draft"}
                                report.put(JSONObject().put("id","application-set-manager-search-scroll").put("theme",theme)
                                    .put("fontScale",fontScale).put("stableDrawFrames",5).put("browseOffset",originalOffset)
                                    .put("browseAnchorRetained",true).put("searchScrolledSeparately",true)
                                    .put("reopenedQueryEmpty",true).put("published",false))
                            } finally {
                                repo.updateApplicationSetManagementDraft(manager,original)
                            }
                        }
                        verifyManagerSearchScroll()
                        val id=java.util.UUID.randomUUID().toString()
                        var itemClosed=false
                        present("application-set-item") {ApplicationSetItemPage(vm,manager,id,true,{itemClosed=true})}
                        await("Application set item ready") {texts().contains("应用集名称")}
                        editText("应用集名称","Hukori UI fixture")
                        editText("描述","应用集描述 / description")
                        editText("应用包名 / 每行一个","hukori.uninstalled.fixture")
                        record("application-set-item")
                        top()
                        var memberInput:Located?=null
                        ui {
                            val name=fieldLabel("应用集名称")
                            memberInput=nodes().first { (_,n) -> n.config.contains(SemanticsActions.SetText) &&
                                generateSequence(n){it.parent}.any{it.id==name.id} }
                            check(memberInput!!.node.config[SemanticsActions.OnClick].action?.invoke()==true)
                            check(memberInput!!.node.config[SemanticsActions.SetSelection].action?.invoke(0,"Hukori UI fixture".length,false)==true)
                        }
                        ui {(app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                            .showSoftInput(memberInput!!.root.findFocus(),android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)}
                        await("Application-set docked IME") {
                            val insets=androidx.core.view.ViewCompat.getRootWindowInsets(memberInput!!.root)
                            insets?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())==true &&
                                insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom>=100*density
                        }
                        ui {
                            val name=fieldLabel("应用集名称")
                            check(name.boundsInWindow.height>=minOf(name.size.height.toFloat(),48*density)-1)
                            val save=checkNotNull(find("application_set_item_save"))
                            val area=android.graphics.Rect();memberInput!!.root.getWindowVisibleDisplayFrame(area)
                            val screen=IntArray(2);val window=IntArray(2)
                            memberInput!!.root.getLocationOnScreen(screen);memberInput!!.root.getLocationInWindow(window)
                            check(save.boundsInWindow.height>=40*density && save.boundsInWindow.bottom+screen[1]-window[1]<=area.bottom+1)
                        }
                        record("application-set-member-ime-selection",false)
                        ui {(app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                            .hideSoftInputFromWindow(memberInput!!.root.windowToken,0)}
                        await("Application-set IME hidden") {androidx.core.view.ViewCompat.getRootWindowInsets(memberInput!!.root)
                            ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())!=true}
                        val beforeRotation=activity
                        ui {activity!!.recreate()}
                        await("Application-set item rotation") {activity!==beforeRotation && find("application_set_item_save")!=null}
                        await("Application-set description after rotation") {nodes().any {it.node.config.getOrElse(SemanticsProperties.EditableText){AnnotatedString("")}.text=="应用集描述 / description"}}
                        click("application_set_item_save");await("Member confirmation") {itemClosed}
                        check(repo.applicationSets.value.find(id)==null)
                        // Cancellation while selection survives must reject late text callbacks.
                        val cancelledId=java.util.UUID.randomUUID().toString()
                        var cancelledClosed=false
                        var staleText:((AnnotatedString)->Boolean)?=null
                        present("application-set-selected-text-cancel") {
                            ApplicationSetItemPage(vm,manager,cancelledId,true,{cancelledClosed=true;content={}})
                        }
                        await("Cancellation item ready") {texts().contains("应用集名称")}
                        editText("应用集名称","cancelled selected fixture")
                        val cancelledDraft=runBlocking {repo.openApplicationSetMemberDraft(manager,cancelledId,true)}
                        await("Cancellation name reached member draft") {cancelledDraft.value.workingName=="cancelled selected fixture"}
                        check(cancelledDraft.value.baselineName==null)
                        top()
                        ui {
                            val label=fieldLabel("应用集名称")
                            val input=nodes().first { (_,n)->n.config.contains(SemanticsActions.SetText) &&
                                generateSequence(n){it.parent}.any{it.id==label.id} }.node
                            check(input.config[SemanticsActions.OnClick].action?.invoke()==true)
                            val requestedSelection=androidx.compose.ui.text.TextRange(0,9)
                            val currentSelection=input.config.getOrElse(SemanticsProperties.TextSelectionRange){androidx.compose.ui.text.TextRange.Zero}
                            note("cancel selection current=$currentSelection requested=$requestedSelection")
                            // Compose returns false when the requested range is already selected.
                            if(currentSelection!=requestedSelection) {
                                check(input.config[SemanticsActions.SetSelection].action?.invoke(0,9,false)==true) {
                                    "Cancellation selection change rejected: $currentSelection -> $requestedSelection"
                                }
                            }
                            staleText=input.config[SemanticsActions.SetText].action
                        }
                        await("Text selection before cancellation") {nodes().any { (_,n)->
                            n.config.getOrElse(SemanticsProperties.EditableText){AnnotatedString("")}.text=="cancelled selected fixture" &&
                                n.config.getOrElse(SemanticsProperties.TextSelectionRange){androidx.compose.ui.text.TextRange.Zero}==androidx.compose.ui.text.TextRange(0,9)
                        }}
                        clickDescription("返回")
                        note("selected-text back closed=$cancelledClosed currentName=${cancelledDraft.value.workingName}")
                        check(!cancelledClosed) {"Edited member closed without a discard decision"}
                        await("Selected-text discard dialog") {"放弃条目修改？" in texts()}
                        clickText("继续编辑")
                        await("Member continue-edit decision") {"放弃条目修改？" !in texts() && !cancelledClosed}
                        check(cancelledDraft.value.workingName=="cancelled selected fixture")
                        ui {
                            val label=fieldLabel("应用集名称")
                            val input=nodes().first { (_,n)->n.config.contains(SemanticsActions.SetText) &&
                                generateSequence(n){it.parent}.any{it.id==label.id} }.node
                            check(input.config[SemanticsActions.OnClick].action?.invoke()==true)
                            val requestedSelection=androidx.compose.ui.text.TextRange(0,9)
                            val currentSelection=input.config.getOrElse(SemanticsProperties.TextSelectionRange){androidx.compose.ui.text.TextRange.Zero}
                            note("cancel selection current=$currentSelection requested=$requestedSelection")
                            // Compose returns false when the requested range is already selected.
                            if(currentSelection!=requestedSelection) {
                                check(input.config[SemanticsActions.SetSelection].action?.invoke(0,9,false)==true) {
                                    "Cancellation selection change rejected: $currentSelection -> $requestedSelection"
                                }
                            }
                            staleText=input.config[SemanticsActions.SetText].action
                        }
                        await("Selection restored before discard") {nodes().any { (_,n)->
                            n.config.getOrElse(SemanticsProperties.EditableText){AnnotatedString("")}.text=="cancelled selected fixture" &&
                                n.config.getOrElse(SemanticsProperties.TextSelectionRange){androidx.compose.ui.text.TextRange.Zero}==androidx.compose.ui.text.TextRange(0,9)
                        }}
                        clickDescription("返回")
                        check(!cancelledClosed) {"Edited member closed after continuing without a discard decision"}
                        await("Selected-text discard dialog after continue") {"放弃条目修改？" in texts()}
                        clickText("放弃修改")
                        await("Selected-text item disposed") {cancelledClosed && find("application_set_item_save")==null}
                        ui {staleText?.invoke(AnnotatedString("late selection cleanup"))}
                        runBlocking {
                            repo.flushDrafts()
                            check(repo.loadDraft(com.hewei.hukori.data.ApplicationSetDraftKeys.member(manager,cancelledId))==null)
                            val recovered=repo.openApplicationSetMemberDraft(manager,cancelledId,true).value
                            check(recovered.workingName.isEmpty() && recovered.workingDescription.isEmpty() && recovered.workingPackages.isEmpty())
                            repo.discardApplicationSetMemberDraft(manager,cancelledId)
                        }
                        check(repo.applicationSets.value.find(cancelledId)==null)
                        report.put(JSONObject().put("id","application-set-selected-text-cancel").put("theme",theme)
                            .put("fontScale",fontScale).put("continuePreservedName",true).put("discardConfirmed",true)
                            .put("lateCallbackRejected",true).put("selectionStart",0).put("selectionEnd",9)
                            .put("status","selection retained through cancellation; disposed callback cannot recreate draft"))
                        var managerClosed=false
                        present("application-set-manager-cancel") {ApplicationSetManagementPage(vm,manager,{managerClosed=true}, {})}
                        await("Member in parent draft") {"Hukori UI fixture" in texts()}
                        clickDescription("返回");clickText("放弃修改")
                        await("Parent manager discard") {managerClosed}
                        check(repo.applicationSets.value.find(id)==null)
                    } finally {
                        runBlocking {repo.discardApplicationSetManagementDraft(manager)}
                        activeApplicationSetManager=null
                    }
                }
                fun verifyApplicationSetUndo() {
                    val manager = "hukori-ui-appsets-undo-${UUID.randomUUID()}"
                    val published = repo.applicationSets.value
                    val removed = ApplicationSet(name = "Hukori undo removed")
                    val retained = ApplicationSet(name = "Hukori undo retained")
                    val edited = retained.copy(description = "Edited after deletion")
                    val added = ApplicationSet(name = "Hukori undo added")
                    val undo = HukoriUndoController()
                    activeApplicationSetManager = manager
                    try {
                        val session = runBlocking { repo.openApplicationSetManagementDraft(manager) }
                        ui { repo.updateApplicationSetManagementDraft(manager, session.value.copy(
                            working = ApplicationSetsSettings(listOf(removed, retained)))) }
                        present("application-set-undo") {
                            CompositionLocalProvider(LocalHukoriUndo provides undo) {
                                Box(Modifier.fillMaxSize()) {
                                    ApplicationSetManagementPage(vm, manager, {}, {})
                                    HukoriUndoCapsuleHost(undo, Modifier.align(androidx.compose.ui.Alignment.BottomCenter))
                                }
                            }
                        }
                        click("application_set_delete_${removed.id}")
                        check(session.value.working.find(removed.id) == null)
                        val current = session.value
                        ui { repo.updateApplicationSetManagementDraft(manager, current.copy(
                            working = ApplicationSetsSettings(listOf(edited, added)),
                            memberDraftIds = current.memberDraftIds + retained.id + added.id)) }
                        click("hukori_undo_action")
                        check(session.value.working.sets == listOf(removed, edited, added)) {
                            "Undo replaced edits made after deletion"
                        }
                        check(session.value.memberDraftIds == current.memberDraftIds + retained.id + added.id) {
                            "Undo replaced current child-draft ownership"
                        }
                        check(session.value.baseline == current.baseline)
                        check(repo.applicationSets.value == published) { "Undo published the management draft" }
                        record("application-set-undo-restored", false)

                        click("application_set_delete_${removed.id}")
                        present("application-set-undo-disposed") { Text("Owned undo page disposed") }
                        ui { check(undo.current == null) { "Disposed manager retained its undo callback" } }
                        check(session.value.working.find(removed.id) == null)
                        ui { repo.restoreDeletedApplicationSet(manager, removed, 0) }
                        present("application-set-undo-reopened") {
                            CompositionLocalProvider(LocalHukoriUndo provides undo) {
                                ApplicationSetManagementPage(vm, manager, {}, {})
                            }
                        }
                        click("application_set_delete_${removed.id}")
                        var unrelatedId = 0L
                        ui { unrelatedId = undo.showUndo("Unrelated owned fixture", onUndo = {}) }
                        present("application-set-undo-unrelated") { Text("Unrelated undo remains owned by its caller") }
                        ui {
                            check(undo.current?.id == unrelatedId) { "Manager disposal settled another owner's undo" }
                            undo.commitPending(unrelatedId)
                        }
                        runBlocking { repo.discardApplicationSetManagementDraft(manager) }
                        check(runCatching { repo.restoreDeletedApplicationSet(manager, removed, 0) }.isFailure) {
                            "Undo recreated a closed management session"
                        }
                        check(repo.applicationSets.value == published)
                        report.put(JSONObject().put("id", "application-set-undo-live-draft").put("theme", theme)
                            .put("fontScale", fontScale).put("laterEditsRetained", true).put("childOwnershipRetained", true)
                            .put("unpublished", true).put("disposedOwnedUndoRetired", true)
                            .put("unrelatedUndoRetained", true).put("closedSessionRejected", true))
                    } finally {
                        ui { undo.commitPending() }
                        runBlocking { repo.discardApplicationSetManagementDraft(manager) }
                        activeApplicationSetManager = null
                    }
                }
                if(includes("application-sets", "application-set-undo")) verifyApplicationSetUndo()
                if(includes("application-sets", "application-set-search", "application-set-search-close")) verifyApplicationSetSharedSearch()
                if(includes("application-sets")) verifyApplicationSets()
                fun verifyFlowConfigurationFixtures() {
                    fun checkFlows() {
                    for(provider in FlowCapabilities.providers) {
                        if(!includes("flows") && provider!=FlowCapabilities.APPLICATION_SET) continue
                        val modes=when(provider) {
                            FlowCapabilities.IF -> listOf(FlowMode.CONDITIONS)
                            FlowCapabilities.APPLICATION_SET -> listOf(FlowMode.APPLICATION_SET)
                            else -> listOf(FlowMode.CONDITIONS,FlowMode.VALUE)
                        }
                        for(mode in modes) {
                            val setFlow=provider==FlowCapabilities.APPLICATION_SET
                            val branches=if(setFlow) listOf(FlowBranch(id="applications",name="每个应用",
                                block=FlowBlock(actions=listOf(ScriptNode(language=Language.JS,source="1 + 1")),execution=FlowExecution.SEQUENTIAL)))
                            else List(3) { index -> FlowBranch(name="分支 ${index+1}",
                                condition=FlowCondition(children=listOf(FlowCondition(node=ScriptNode(language=Language.MVEL,source="false")),FlowCondition(children=listOf(FlowCondition(node=ScriptNode(language=Language.MVEL,source="true")))))),
                                match=FlowMatch(operator=FlowOperator.RANGE,value=JsonPrimitive(1),upper=JsonPrimitive(10)),
                                block=FlowBlock(actions=listOf(ScriptNode(language=Language.JS,source="1 + 1"),ScriptNode(provider=ToastCapability.SHOW,configuration=mapOf("message" to JsonPrimitive("示例")))),execution=if(index==0)FlowExecution.PARALLEL else FlowExecution.SEQUENTIAL)) }
                            val spec=FlowSpec(mode=mode,applicationSetId=if(setFlow)"work_set" else "",branches=branches,fallback=if(setFlow)null else FlowBlock())
                            val node=ScriptNode(provider=provider,configuration=FlowCapabilities.config(spec))
                            val edit=repo.edits.beginNode(ruleId,NodeFragment(CapabilityKind.ACTION,node=node),InsertionTarget(CapabilityKind.ACTION));current=edit
                            present("$provider-$mode-overview") {NodeConfigurationPage(vm,edit,{}, {}, {})};record("$provider-$mode-overview")
                            check(find("flow_tabs")!=null && find("flow_branch_editor")!=null)
                            if(setFlow) {
                                check(find("flow_add_branch")==null && find("flow_switch_options")==null)
                                val editedFlow=FlowCapabilities.parse(requireNotNull(edit.value.node))
                                check(editedFlow.mode==FlowMode.APPLICATION_SET && editedFlow.applicationSetId=="work_set")
                                check(editedFlow.branches.size==1 && editedFlow.branches.single().block.execution==FlowExecution.SEQUENTIAL)
                                report.put(JSONObject().put("id","application-set-flow-configuration").put("theme",theme)
                                    .put("fontScale",fontScale).put("applicationSetMode",true).put("selectionRetained",true)
                                    .put("singleSequentialBranch",true).put("noConditionalBranchControls",true)
                                    .put("scope","owned configuration only; no child action executed"))
                            }
                            for(id in if(setFlow)listOf(branches.first().id)else listOf(branches.first().id,"default")) {
                                present("$provider-$mode-$id") {NodeConfigurationPage(vm,edit,{}, {}, {},branchId=id)}
                                record("$provider-$mode-${if(id=="default")"default" else "branch"}")
                            }
                            if(!setFlow) {
                                present("$provider-order") {FlowOrderPage(vm,Route.FlowOrder(edit.key,node.id,"branches"),{})};record("$provider-order")
                            }
                            runBlocking {edit.discard()};current=null
                        }
                    }
                    }
                    checkFlows()
                }
                if(includes("flows", "application-sets")) verifyFlowConfigurationFixtures()
                fun checkPreviews(prefix:String) {
                    for(kind in DialogKind.entries) {
                        openNode("$prefix-preview-$kind",NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=DialogCapabilities.provider(kind),configuration=DialogCapabilities.config(DialogCapabilities.default(kind)))))
                        click("form_section_外观与间距");click("dialog_preview_open")
                        await("Preview close missing") {find("dialog_preview_close")!=null}
                        ui {val b=find("dialog_preview_close")!!.boundsInRoot;check(b.width>0 && b.height>0) {"Preview action clipped"}}
                        SystemClock.sleep(250)
                        record("$prefix-preview-$kind-initial",false)
                        record("$prefix-preview-$kind");click("dialog_preview_close")
                        current?.let {runBlocking {it.discard()}};current=null
                    }
                }
                if(includes("supplement")) {
                    fun checkSupplement() {
                    val script=ScriptNode(source="1 + 1")
                    val rule=base.copy(id="$ruleId-diagnostic-$t-$scale",actions=listOf(script))
                    repo.save(rule);val draft=repo.edits.open(rule.id,rule,true)
                    present("editor-diagnostics") {CompletionDiagnosticScene(repo,rule.id,script.id)}
                    await("Diagnostics missing") {texts().any {it.startsWith("2 项诊断")}}
                    val diagnosticText=texts().first {it.startsWith("2 项诊断")};clickText(diagnosticText)
                    await("Diagnostic sheet missing") {"诊断" in texts()};record("editor-diagnostics")
                    present("end-diagnostics") {Text("核查结束")};runBlocking {draft.discard()}
                    val oldState=vm.state.value
                    try {
                        ui {vm.state.value=oldState.copy(connected=true,systemUiConnected=true,shellProxyConnected=true,injectedShellConnected=false,
                            hooks=12,dropped=3,eventCounters=mapOf("示例事件 · 中文 English" to 123L),reloadReason="示例状态说明：当前任务尚未结束，稍后可重试。",
                            errors=mapOf("bridge" to "示例连接错误说明，用于检查图标、文本和状态列对齐。","示例进程" to "较长的错误信息，中文 English 123 混合内容需要完整换行并与相邻卡片保持间距。"))}
                        present("hook-populated-errors") {HookPage(vm,{}, {})};record("hook-populated-errors")
                    } finally {ui {vm.state.value=oldState}}
                    // Render the exact shared confirmation with inert callbacks; never touch a framework handle.
                    present("hook-reload-confirmation") {ConfirmDialog(true,"重载系统模块","将更新所选进程中的应弦模块。运行任务或存储操作未结束时会保留当前实例，稍后可重试。",{},{})}
                    record("hook-reload-confirmation",false)
                    }
                    checkSupplement()
                }
                if(includes("storage")) {
                    fun checkStorage() {
                    val client=checkNotNull(repo.client)
                    val previous=client.entry("migration-backup","snapshot.json")
                    val entry=com.hewei.hukori.store.proto.StoreProto.Entry.newBuilder().setDomain("migration-backup").setKey("snapshot.json")
                        .setValue(com.google.protobuf.ByteString.copyFromUtf8(Wire.json.encodeToString(RuleSnapshot(rules=List(12){base.copy(id="$ruleId-legacy-$it",name="旧配置第 ${it+1} 条 · 中文 English 123 用于检查长名称换行和按钮间距")})))).build()
                    client.commit(com.hewei.hukori.store.proto.StoreProto.Mutation.newBuilder().addPuts(entry).build())
                    try {
                        for(landscape in listOf(false,true)) {
                            if(landscape) {
                                val old=activity;ui {activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE}
                                await("Storage landscape missing") {activity!==old && activity!!.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE}
                            }
                            present("storage-legacy-$landscape") {StoragePage(vm,{})}
                            clickText("查看旧配置备份");await("Legacy preview missing") {"旧数据预览" in texts()};record("storage-legacy-$landscape")
                            clickText("替换规则库…");await("Replace confirmation missing") {"替换规则库" in texts()};record("storage-replace-$landscape",false);clickText("取消");clickText("关闭")
                        }
                        val old=activity;ui {activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT}
                        await("Storage portrait missing") {activity!==old && activity!!.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT}
                    } finally {
                        client.commit(com.hewei.hukori.store.proto.StoreProto.Mutation.newBuilder().apply {if(previous!=null)addPuts(previous)else addRemoves(entry)}.build())
                    }
                    }
                    checkStorage()
                }
                if(includes("extras")) {
                    fun checkExtras() {
                    // Remove only this harness's old owned menu fixtures, so previous failures
                    // cannot turn a short popup check into a large paginated grid traversal.
                    val oldTiles=repo.allCards(1).filter {it.id.startsWith("ui-completion-") && it.name=="菜单与集合核查"}.map {it.id}.toSet()
                    if(oldTiles.isNotEmpty())repo.deleteRules(oldTiles)
                    val conflict=repo.edits.open("$ruleId-conflict-$t-$scale",base.copy(actions=listOf(ScriptNode(id="first",source="1"))),false)
                    present("organizer-error") {ActionOrderPage(vm,conflict.key,{})}
                    await("Manager did not load"){find("collection_save")!=null}
                    ui {conflict.update(conflict.working.value.copy(actions=listOf(ScriptNode(id="changed",source="2"))))}
                    click("collection_save");await("Conflict missing"){"无法保存" in texts()};record("organizer-error");clickText("继续编辑")
                    runBlocking{conflict.discard()}
                    val component=CapabilityDefinition(id="$ruleId-custom-$t-$scale",name="自定义组件详情",description="第一段组件说明。\n\n第二段组件说明。",script=ScriptNode(source="1 + 1"))
                    repo.publishCapability(component);repo.publishCapability(component.copy(version=2,description="新版说明"))
                    present("custom-component-details") {CapabilityEditorPage(vm,Route.CapabilityEditor(component.id,1),{}, {})}
                    await("Custom detail missing") {"查看历史版本" in texts()};record("custom-component-details")
                    val triggerComponent=component.copy(id="${component.id}-trigger",kind=CapabilityKind.TRIGGER,script=null,trigger=BuiltinCapabilities.definitions.first{it.trigger!=null && it.trigger!!.provider!=Providers.HOOK}.trigger)
                    repo.writeDraft("capability:${triggerComponent.id}",Wire.json.encodeToString(triggerComponent))
                    present("trigger-component-editor") {CapabilityEditorPage(vm,Route.CapabilityEditor(triggerComponent.id),{}, {})}
                    await("Trigger component missing") {"基础触发器" in texts()};record("trigger-component-editor")
                    val tile=base.copy(id="$ruleId-tile-$t-$scale",name="菜单与集合核查",automatic=false,pinned=true)
                    repo.save(tile)
                    present("command-delete") {CommandGrid(vm,true,{})}
                    longClick("command_tile_${tile.id}");clickText("删除");record("command-delete");clickText("取消")
                    longClick("command_tile_${tile.id}");clickText("移动到集合");record("move-collection-empty");clickText("取消")
                    val groups=List(16){CommandCollection(name="核查集合 ${it+1}",command=true)}
                    try {
                        groups.forEach(repo::saveCollection)
                        ui {repo.directLayout.value=repo.directLayout.value.copy(group="置顶")}
                        present("move-collection-long") {CommandGrid(vm,true,{})}
                        longClick("command_tile_${tile.id}");clickText("移动到集合");record("move-collection-long");clickText("取消")
                        ui {repo.directLayout.value=repo.directLayout.value.copy(group="全部")}
                        present("collection-management") {CommandGrid(vm,true,{})}
                        top();clickDescription("集合菜单",firstVisible=true);clickText("编辑集合");record("collection-edit");clickText("取消")
                        clickDescription("集合菜单",firstVisible=true);clickText("删除集合");record("collection-delete");clickText("取消")
                    } finally {groups.forEach {repo.deleteCollection(it.id)};repo.deleteRules(setOf(tile.id));ui {repo.directLayout.value=repo.directLayout.value.copy(group="全部")}}
                    }
                    checkExtras()
                }
                if(includes("imports")) {
                    fun checkImports() {
                    val clipboard=app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    var savedClip:android.content.ClipData?=null
                    val importText=CommandTransfer.export(List(24){base.copy(id="$ruleId-import-$it",name="导入预览第 ${it+1} 项 中文 English 123")})
                    check(CommandTransfer.parse(importText).canImport)
                    ui {savedClip=clipboard.primaryClip}
                    try {
                        for(landscape in listOf(false,true)) {
                            if(landscape) {
                                val old=activity;ui {activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE}
                                await("Extra landscape missing") {activity!==old && activity!!.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE}
                            }
                            present("long-import-$landscape") {CommandGrid(vm,true,{})}
                            SystemClock.sleep(500)
                            ui {clipboard.setPrimaryClip(android.content.ClipData.newPlainText("核查",importText));check(clipboard.primaryClip?.getItemAt(0)?.text?.toString()==importText)}
                            clickDescription("添加指令");clickText("从剪贴板导入")
                            await("Long import missing") {"导入" in texts()};record("long-import-$landscape");clickText("关闭")
                        }
                        val old=activity;ui {activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT}
                        await("Extra portrait missing") {activity!==old && activity!!.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT}
                    } finally {ui {savedClip?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()}}
                    }
                    checkImports()
                }
                if(includes("sql")) {
                    fun checkSql() {
                    // Only render/edit the owned draft. Never open or execute a database.
                    val variants=buildList<Pair<String,Map<String,JsonElement>>> {
                        for(operation in SqlCapability.operations) for(profile in listOf("plain","sqlcipher4")) {
                            add("$operation-$profile" to mapOf("operation" to JsonPrimitive(operation),"profile" to JsonPrimitive(profile)))
                        }
                        for(profile in listOf("sqlcipher1","sqlcipher2","sqlcipher3"))
                            add("query-$profile" to mapOf("profile" to JsonPrimitive(profile)))
                        for(operation in listOf("backup","convert")) for(profile in listOf("sqlcipher1","sqlcipher2","sqlcipher3","sqlcipher4"))
                            add("$operation-target-$profile" to mapOf("operation" to JsonPrimitive(operation),"targetProfile" to JsonPrimitive(profile),"profile" to JsonPrimitive("sqlcipher4")))
                        for(operation in listOf("export","import")) for(format in listOf("csv","sql"))
                            add("$operation-$format" to mapOf("operation" to JsonPrimitive(operation),"format" to JsonPrimitive(format)))
                    }
                    for((label,values) in variants) {
                        openNode("sql-$label",NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=SqlCapability.PROVIDER,configuration=values)))
                        record("sql-$label")
                        val last=report.getJSONObject(report.length()-1).getJSONArray("visibleText")
                        val visible=(0 until last.length()).map{last.getString(it)}
                        for(field in SqlCapability.fields(values)) check(visible.contains(field.label+if(field.required)" *" else "")) {"SQL field missing: $label/${field.key}"}
                        current?.let {runBlocking {it.discard()}};current=null
                    }
                    // An untouched empty configuration is an allowed catalog template; validate an edited draft.
                    openNode("sql-validation",NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=SqlCapability.PROVIDER,configuration=mapOf("operation" to JsonPrimitive("query")))))
                    click("node_config_save");await("SQL error missing") {"请检查配置" in texts()};record("sql-validation")
                    current?.let {runBlocking {it.discard()}};current=null
                    }
                    checkSql()
                }
                if(includes("details")) {
                    fun checkDetails() {
                    present("home-navigation") {MainPages(vm,{})}
                    listOf("一键指令", "自动指令", "创意工坊", "设置").forEachIndexed { index, label ->
                        if (find("bottom_tab_$index") != null) click("bottom_tab_$index") else clickDescription(label)
                        record("home-tab-$index")
                    }
                    for(mode in HookMode.entries) {
                        val hookRule=base.copy(id="$ruleId-hook-$mode-$t-$scale",hook=HookSpec(mode=mode,expressions=List(2){HookExpression("return null;","context$it")}))
                        val draft=repo.edits.open(hookRule.id,hookRule,false)
                        present("hook-editor-$mode") {HookEditorPage(vm,draft.key,{},open={})};record("hook-editor-$mode")
                        runBlocking {draft.discard()}
                    }
                    val parameterRule=base.copy(id="$ruleId-parameter-dialog-$t-$scale",commandParameters=mapOf("核查字典" to VariableValues.encode(VariableKind.DICTIONARY,mapOf("子项" to "中文"))))
                    val draft=repo.edits.open(parameterRule.id,parameterRule,false)
                    present("parameters-filled") {VariableManagerPage(vm,draft.key,{})};record("parameters-filled")
                    clickDescription("重命名核查字典");record("dictionary-rename");editText("名称","");clickText("确定");record("dictionary-rename-error");clickText("取消")
                    clickDescription("删除核查字典");record("parameter-delete");clickText("取消")
                    val edit=repo.edits.beginNode(draft.key,NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider="dictionary.command.listKeys")),InsertionTarget(CapabilityKind.ACTION));current=edit
                    present("variable-name-picker") {NodeConfigurationSheet(vm,edit,closed={})};clickDescription("选择当前指令参数");record("variable-name-picker");clickText("取消")
                    runBlocking {edit.discard()};current=null;runBlocking {draft.discard()}
                    present("context-rename") {NodeContextSheet(vm,NodeFragment(CapabilityKind.ACTION,node=ScriptNode(language=Language.SHELL)),null,true,{},{})}
                    click("edit_context_shellOut");record("context-rename");clickText("取消")
                    present("capability-info") {CapabilityPickerPage(vm,Route.Capabilities(CapabilityKind.ACTION,ruleId,InsertionTarget(CapabilityKind.ACTION)),{}, {})}
                    // Filter before locating the detail action: a fixed 500px lazy-list
                    // scroll can skip this row on a shorter phone with large text.
                    await("Capability search unavailable") { find("picker_search")?.config?.contains(SemanticsActions.SetText) == true }
                    ui { check(find("picker_search")!!.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Toast"))) }
                    await("Filtered Toast detail missing") { find("picker_info_builtin.action.toast") != null }
                    click("picker_info_builtin.action.toast");record("capability-info");click("picker_info_confirm")
                    openNode("node-error-popup",NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(spec=TriggerSpec(provider=Providers.BROADCAST,textMatchers=mapOf("action" to TextMatchSpec(mode=TextMatchMode.REGEX_FULL,patterns=listOf("[")))))))
                    click("node_config_save");await("Node error popup missing") {"请检查配置" in texts()};record("node-error-popup")
                    current?.let{runBlocking {it.discard()}};current=null
                    for(language in Language.entries) {
                        val script=ScriptNode(language=language,source="// 中文 English 123\n1 + 1")
                        val scriptRule=base.copy(id="$ruleId-search-$language-$t-$scale",actions=listOf(script))
                        repo.save(scriptRule);val scriptDraft=repo.edits.open(scriptRule.id,scriptRule,true)
                        present("editor-search-$language") {CompletionScriptScene(repo,Route.ScriptEditor(scriptRule.id,script.id))}
                        click("editor_shortcut_SEARCH");record("editor-search-$language",false)
                        // Search and snippets only inspect owned text, and never execute it.
                        click("editor_shortcut_SEARCH");click("editor_shortcut_SNIPPETS");record("editor-snippets-$language")
                        present("end-editor-$language") {Text("核查结束")};runBlocking {scriptDraft.discard()}
                    }
                    }
                    checkDetails()
                }
                if(includes("states","results")) {
                    fun checkStates() {
                    // Only fixture records in the owned application; no real action is executed.
                    val previousRecords=repo.executions.records.value
                    val fixtureSteps=listOf(
                        StepRecord("fixture-success",Language.JS,false,RunStatus.SUCCESS,1,output=mapOf("jsRet" to "第一行 English 123\n第二行内容"),actualProcess="owned-ui-fixture",actualUid=android.os.Process.myUid(),executionDurationNs=1000000),
                        StepRecord("fixture-error",Language.MVEL,false,RunStatus.FAILED,0,error="错误说明：此处展示较长的定位信息，确保中文与 English 混排仍然可读。",diagnostic=SourceDiagnostic(2,3,"示例错误"),branchPath=listOf("如果条件成立","分支 1")))
                    val fixtureRecords=listOf(RunStatus.SUCCESS,RunStatus.FAILED,RunStatus.CANCELLED).map { status ->
                        ExecutionRecord(id="ui-result-$status-$t-${scale.toString().replace('.','_')}",ruleId=ruleId,ruleName="运行记录 · $status",environment="owned-ui-fixture",status=status,
                            steps=fixtureSteps,error=if(status==RunStatus.FAILED)"页面核查错误，不执行任何真实能力。" else null)
                    }
                    val detailFiles=fixtureRecords.map { r ->
                        File(app.cacheDir,"execution-details/${r.id}.json").apply {
                            parentFile!!.mkdirs()
                            writeText(Wire.json.encodeToString(ExecutionDetail(sections=listOf(
                                ResultSection("完整详情",(1..12).joinToString("\n") { "第 $it 行 · 中文 English 123 完整结果内容" },"fixture-success"),
                                ResultSection("错误",fixtureSteps[1].error.orEmpty(),"fixture-error","error")
                            ),truncated=r.status==RunStatus.CANCELLED)))
                        }
                    }
                    try {
                        ui {repo.executions.records.value=fixtureRecords}
                        present("logs-populated") {LogPage(vm, ruleId, back = {}, openResult = {})};record("logs-populated")
                        for(r in fixtureRecords) {
                            present("result-${r.status}") {ExecutionResultPage(repo,Route.ExecutionResult("",r.id),{})}
                            await("Fixture result missing") {find("execution_result_text")!=null && repo.executions.cachedDetail(r.id)!=null}
                            check(repo.executions.cachedDetail(r.id)!!.sections.first().label=="完整详情")
                            check(texts().none {it.contains("Failed requirement.") || it.contains("此记录仅保留摘要")})
                            record("result-${r.status}")
                            clickText("执行步骤");record("result-${r.status}-steps",false);clickText("2 / ${Language.MVEL.displayName()}")
                            record("result-${r.status}-diagnostic")
                        }
                        val old=activity;ui {activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE}
                        await("Result landscape missing") {activity!==old && activity!!.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE}
                        record("result-loaded-landscape")
                        val wide=activity;ui {activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT}
                        await("Result portrait missing") {activity!==wide && activity!!.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT}
                    } finally { ui {repo.executions.records.value=previousRecords};detailFiles.forEach {it.delete()} }
                    }
                    checkStates()
                }
                if(includes("states")) {
                    fun checkStates() {
                    for(kind in VariableKind.entries.filter {it!=VariableKind.OBJECT}) {
                        val value=when(kind) {
                            VariableKind.DICTIONARY -> VariableValues.encode(kind,mapOf("字段" to "中文 123", "列表" to listOf("第一项","第二项")))
                            else -> kind.empty().copy(isSet=true,scalar=if(kind.element==VariableType.BOOLEAN)"true" else if(kind.element==VariableType.INT64)"123" else "中文 English 123",items=if(kind.list)listOf(if(kind.element==VariableType.BOOLEAN)"true" else if(kind.element==VariableType.INT64)"123" else "第一项","${if(kind.element==VariableType.BOOLEAN)"false" else if(kind.element==VariableType.INT64)"456" else "第二项"}")else null)
                        }
                        present("variable-set-$kind") {VariableDialog("核查变量",value,{},true,{}) {_,_->}};record("variable-set-$kind")
                    }
                    for(kind in DictionaryKind.entries) {
                        val value=when(kind) {
                            DictionaryKind.STRING->DictionaryValue(kind,scalar="中文 English 123")
                            DictionaryKind.INT64->DictionaryValue(kind,scalar="123")
                            DictionaryKind.BOOLEAN->DictionaryValue(kind,scalar="true")
                            DictionaryKind.DICTIONARY->DictionaryValues.encode(mapOf("子键" to "内容"))
                            DictionaryKind.LIST->DictionaryValues.encode(listOf("第一项",123,true))
                            else->DictionaryValue(kind)
                        }
                        val seed=VariableValue(type=VariableType.DICTIONARY,dictionary=DictionaryValues.encode(mapOf("核查条目" to value)))
                        present("dictionary-edit-$kind") {DictionaryManagerPage(vm,ruleId,"条目类型",false,seed,{}, {})}
                        clickText("核查条目");record("dictionary-edit-$kind")
                    }
                    val deleteSeed=VariableValue(type=VariableType.DICTIONARY,dictionary=DictionaryValues.encode(mapOf("核查条目" to DictionaryValue(DictionaryKind.STRING,scalar="内容"))))
                    present("dictionary-delete") {DictionaryManagerPage(vm,ruleId,"删除确认",false,deleteSeed,{}, {})};clickDescription("删除核查条目");record("dictionary-delete");clickText("取消")
                    for(type in ParameterType.entries) {
                        val componentId="ui-parameter-$type-$t-$scale"
                        val component=CapabilityDefinition(id=componentId,name="组件参数 · $type",parameters=listOf(ParameterField("field","参数名称",type=type,choices=listOf("第一项","第二项"),editorId="parameter")))
                        repo.writeDraft("capability:$componentId",Wire.json.encodeToString(component))
                        present("component-parameter-$type") {CapabilityEditorPage(vm,Route.CapabilityEditor(componentId),{}, {})}
                        await("Component parameter did not load") {"名称" in texts()}
                        click("component_parameter_link");await("Parameter manager missing"){find("collection_edit_parameter")!=null}
                        click("collection_edit_parameter");await("Parameter item missing"){find("parameter_item_save")!=null}
                        record("component-parameter-$type")
                        editText("编辑名称","我的参数")
                        click("parameter_item_save");await("Parameter manager did not return"){find("collection_save")!=null}
                        click("collection_save");await("Parameter parent did not return"){"编辑组件" in texts() && find("collection_save")==null}
                        click("component_parameter_link");await("Parameter manager reopening failed"){find("collection_edit_parameter")!=null}
                        click("collection_edit_parameter");await("Reopened parameter missing"){find("parameter_item_save")!=null}
                        editText("编辑名称","再次编辑")
                        click("parameter_item_save");await("Reopened parameter did not apply"){"再次编辑" in texts()}
                        record("component-parameter-reopened-$type")
                    }
                    checkPreviews("portrait")
                    val builtin=BuiltinCapabilities.definitions.first {it.kind==CapabilityKind.ACTION}
                    present("component-details") {CapabilityEditorPage(vm,Route.CapabilityEditor(builtin.id,builtin.version),{}, {})}
                    await("Component detail did not load") {builtin.name in texts()};record("component-details")
                    val runtime=DialogCapabilities.default(DialogKind.INPUT).copy(title="输入类型核查",fields=DialogFieldKind.entries.mapIndexed { index,kind ->
                        DialogField("field$index",label=kind.title,kind=kind,options=listOf(DialogItem("a","第一项",value=JsonPrimitive("a")),DialogItem("b","第二项",value=JsonPrimitive("b")))) })
                    present("runtime-all-input-types") {DialogContent(runtime,AppearancePreferences(themeMode=t),finish={},preview=false)};record("runtime-all-input-types")
                    val annotated=base.copy(id="$ruleId-annotation-$t-$scale",actions=listOf(ScriptNode(provider=ToastCapability.SHOW,configuration=mapOf("message" to JsonPrimitive("示例")))))
                    repo.save(annotated);val annotationDraft=repo.edits.open(annotated.id,annotated,true)
                    present("node-menu") {CommandEditor(vm,Route.Editor(annotated.id,false),{}, {})};click("node_menu_${annotated.actions.single().id}");record("node-menu",false)
                    clickText("备注");record("node-annotation");clickText("取消")
                    runBlocking {annotationDraft.discard()}
                    val clipboard=app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    var savedClip:android.content.ClipData?=null
                    present("import-preview") {CommandGrid(vm,true,{})}
                    ui {savedClip=clipboard.primaryClip;clipboard.setPrimaryClip(android.content.ClipData.newPlainText("核查",CommandTransfer.export(listOf(base.copy(name="导入预览核查")))))}
                    try {clickDescription("添加指令");clickText("从剪贴板导入");await("Import preview missing") {"导入" in texts()};record("import-preview");clickText("关闭")}
                    finally {ui {savedClip?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()}}
                    }
                    checkStates()
                }
                if(includes("miuixrail")) {
                    fun checkMiuixrail() {
                    val beforeRail = repo.appearance.value
                    val portraitActivity = activity
                    ui { activity!!.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                    await("Rail landscape window missing") { activity !== portraitActivity && activity!!.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE }
                    ui { repo.previewAppearance { it.copy(uiAppearance = UiAppearance.GLASS, glassEffectsEnabled = true, navigationRailExpanded = false) } }
                    present("miuix-rail") { MainPages(vm,{}) }
                    await("Glass rail expand control missing") { nodes().any { it.node.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }.contains("展开导航") } }
                    fun fabPixel(id: String): Int {
                        lateinit var bounds: androidx.compose.ui.geometry.Rect
                        ui {
                            val icon = nodes().map { it.node }.last { it.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }.contains("添加指令") }
                            bounds = generateSequence(icon) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }.boundsInWindow
                        }
                        val screenshot = capture(id)
                        val bitmap = android.graphics.BitmapFactory.decodeFile(File(dir, screenshot).path)
                        val pixel = bitmap.getPixel((bounds.center.x - 12f * density).toInt(), (bounds.center.y - 8f * density).toInt())
                        bitmap.recycle()
                        report.put(JSONObject().put("id", id).put("theme", theme).put("fontScale", fontScale)
                            .put("screenshot", screenshot).put("pixel", pixel).put("bounds", bounds.toString()))
                        report.writeResult()
                        return pixel
                    }
                    val collapsed = find("main_pager")!!.boundsInWindow
                    SystemClock.sleep(600)
                    val initialFab = fabPixel("miuix-rail-fab-collapsed")
                    record("miuix-rail-collapsed",false)
                    clickDescription("展开导航")
                    await("Rail did not expand") { repo.appearance.value.navigationRailExpanded && find("main_pager")!!.boundsInWindow.left > collapsed.left + 100 * density }
                    SystemClock.sleep(600)
                    record("miuix-rail-expanded",false)
                    val expandedFab = fabPixel("miuix-rail-fab-expanded")
                    val materialDelta = maxOf(
                        abs(android.graphics.Color.red(initialFab) - android.graphics.Color.red(expandedFab)),
                        abs(android.graphics.Color.green(initialFab) - android.graphics.Color.green(expandedFab)),
                        abs(android.graphics.Color.blue(initialFab) - android.graphics.Color.blue(expandedFab)),
                    )
                    check(materialDelta <= 24) { "Expanded rail lost Glass FAB theme material: delta=$materialDelta" }
                    clickDescription("设置")
                    await("Expanded rail did not select settings") { find("main_page_3") != null }
                    clickDescription("收起导航")
                    await("Rail did not restore content width") { !repo.appearance.value.navigationRailExpanded && abs(find("main_pager")!!.boundsInWindow.left - collapsed.left) < 1f }
                    check(find("main_page_3") != null) { "Rail collapse changed selection" }
                    record("miuix-rail-settings-collapsed",false)
                    ui { repo.previewAppearance { it.copy(glassEffectsEnabled = false) } }; SystemClock.sleep(500)
                    check(find("main_page_3") != null) { "Effect toggle changed wide-screen selection" }
                    record("miuix-rail-effects-off",false)
                    ui { repo.previewAppearance { it.copy(uiAppearance = UiAppearance.ORDINARY) } }; SystemClock.sleep(500)
                    check(find("main_page_3") != null) { "Ordinary rail reset the pager" }
                    record("miuix-rail-ordinary",false)
                    click("rail_tab_0")
                    await("Ordinary rail did not leave settings") { find("main_page_0") != null }
                    val railSettings = nodes().last { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "rail_tab_3" }
                    val railScroller = generateSequence(railSettings.node.parent) { it.parent }.first {
                        it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
                    }
                    var viewport = androidx.compose.ui.geometry.Rect.Zero
                    var scrollBefore = 0f
                    ui {
                        check(railSettings.root.hasWindowFocus() && railSettings.root.isShown)
                        viewport = railScroller.boundsInRoot
                        scrollBefore = railScroller.config[SemanticsProperties.VerticalScrollAxisRange].value()
                        check(viewport.width > 0f && viewport.height > 80 * density)
                    }
                    // Exercise the ordinary rail's real pointer/scroll handlers in its
                    // owned View. Never dispatch to a different app or system overlay.
                    fun railTouch(down: Long, action: Int, x: Float, y: Float) {
                        ui {
                            val event = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                            try { check(railSettings.root.dispatchTouchEvent(event)) }
                            finally { event.recycle() }
                        }
                    }
                    val dragDown = SystemClock.uptimeMillis()
                    railTouch(dragDown, android.view.MotionEvent.ACTION_DOWN, viewport.center.x, viewport.bottom - viewport.height * .15f)
                    for (step in 1..12) {
                        SystemClock.sleep(16)
                        railTouch(dragDown, android.view.MotionEvent.ACTION_MOVE, viewport.center.x,
                            viewport.bottom - viewport.height * (.15f + .7f * step / 12))
                    }
                    SystemClock.sleep(100)
                    railTouch(dragDown, android.view.MotionEvent.ACTION_UP, viewport.center.x, viewport.top + viewport.height * .15f)
                    SystemClock.sleep(400)
                    var target = androidx.compose.ui.geometry.Rect.Zero
                    var scrollAfter = 0f
                    ui {
                        target = checkNotNull(find("rail_tab_3")).boundsInRoot
                        scrollAfter = railScroller.config[SemanticsProperties.VerticalScrollAxisRange].value()
                        val maxScroll = railScroller.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
                        check(maxScroll == 0f || scrollAfter > scrollBefore) { "Ordinary rail ignored its upward drag" }
                        check(target.width > 0f && target.height >= 48 * density - 1f &&
                            target.top >= viewport.top - 1f && target.bottom <= viewport.bottom + 1f) {
                            "Ordinary settings entry is clipped after scrolling: $target viewport=$viewport"
                        }
                    }
                    record("miuix-rail-ordinary-settings-reachable",false)
                    val tapDown = SystemClock.uptimeMillis()
                    railTouch(tapDown, android.view.MotionEvent.ACTION_DOWN, target.center.x, target.center.y)
                    SystemClock.sleep(80)
                    railTouch(tapDown, android.view.MotionEvent.ACTION_UP, target.center.x, target.center.y)
                    await("Visible ordinary settings entry did not respond to touch") { find("main_page_3") != null }
                    report.put(JSONObject().put("id","miuix-rail-ordinary-settings-touch").put("theme",theme).put("fontScale",fontScale)
                        .put("inputRoute","owned View.dispatchTouchEvent").put("scrollBefore",scrollBefore.toDouble())
                        .put("scrollAfter",scrollAfter.toDouble()).put("settingsBounds",target.toString()).put("selectedSettings",true))
                    report.writeResult()
                    ui { repo.previewAppearance { it.copy(uiAppearance = UiAppearance.GLASS) } }; SystemClock.sleep(500)
                    check(find("main_page_3") != null) { "Glass rail reset the pager" }
                    ui { repo.previewAppearance { beforeRail } }
                    val landscapeActivity = activity
                    ui { activity!!.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
                    await("Rail portrait window missing") { activity !== landscapeActivity && activity!!.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT }
                    }
                    checkMiuixrail()
                }
                if (includes("pagerinput")) {
                    // The no-argument TestApi waits for animations on both Android 11
                    // and newer releases; the Boolean overload is absent on older phones.
                    val syncWindows = org.lsposed.hiddenapibypass.HiddenApiBypass.getDeclaredMethod(
                        android.app.UiAutomation::class.java, "syncInputTransactions"
                    ).apply { isAccessible = true }
                    check(syncWindows.declaringClass == android.app.UiAutomation::class.java &&
                        syncWindows.parameterCount == 0 && syncWindows.returnType == Void.TYPE)
                    val rotationSync = JSONArray()
                    try {
                        PagerInputCheck.run({ checkNotNull(activity) }, ::present, ::ui, ::await,
                            { checkNotNull(find("inputcheck_pager")).boundsInWindow },
                            {
                                val started = SystemClock.uptimeMillis()
                                syncWindows.invoke(runner.uiAutomation)
                                runner.waitForIdleSync()
                                rotationSync.put(JSONObject().put("orientation", activity!!.resources.configuration.orientation)
                                    .put("waitForAnimations", true).put("method", "UiAutomation.syncInputTransactions()")
                                    .put("elapsedMs", SystemClock.uptimeMillis() - started))
                            },
                            { record(it, false) })
                    } finally {
                        File(dir, "pager-input-rotation-sync-$theme-$fontScale.json").writeText(rotationSync.toString(2))
                    }
                }
                if(includes("tabresize")) {
                    fun checkTabResize() {
                        var width by mutableStateOf(280.dp)
                        var selected by mutableIntStateOf(4)
                        val labels = List(10) { "分支$it" }
                        present("tab-resize") {
                            val list = androidx.compose.foundation.lazy.rememberLazyListState()
                            Box(Modifier.fillMaxSize().safeDrawingPadding().testTag("tab_resize_safe")) {
                                Box(Modifier.layout { measurable, constraints ->
                                    val pixels = width.roundToPx().coerceAtMost(constraints.maxWidth)
                                    val child = measurable.measure(constraints.copy(minWidth = pixels, maxWidth = pixels))
                                    layout(child.width, child.height) { child.place(0, 0) }
                                }.testTag("tab_resize_row")) {
                                    TabRow(tabs = labels, selectedTabIndex = selected, onTabSelected = { selected = it },
                                        listState = list, minWidth = 100.dp, maxWidth = 100.dp, height = 48.dp)
                                }
                            }
                        }
                        fun selectedTab() = nodes().map { it.node }.singleOrNull {
                            it.config.getOrElse(SemanticsProperties.Selected) { false } &&
                                it.config.getOrNull(SemanticsProperties.CollectionItemInfo)?.columnIndex == selected
                        }
                        fun centered(stage: String) {
                            await("Target branch and current width not centered after layout resize") {
                                val row = find("tab_resize_row") ?: return@await false
                                val safe = find("tab_resize_safe") ?: return@await false
                                val tab = selectedTab() ?: return@await false
                                val expectedWidth = minOf(width.value * density, safe.boundsInWindow.width)
                                abs(row.boundsInWindow.width - expectedWidth) <= 2f &&
                                    abs(tab.boundsInWindow.center.x - row.boundsInWindow.center.x) <= 2f
                            }
                            // The previous fixture could accept the old selected node before
                            // recomposition. Confirm the actual target and layout after drawing.
                            val frames = drawFrames("tab-resize-$stage-rendered", mutate = {}, probe = {
                                val row = checkNotNull(find("tab_resize_row")).boundsInWindow
                                val tab = checkNotNull(selectedTab())
                                val systemTop = checkNotNull(androidx.core.view.ViewCompat.getRootWindowInsets(activity!!.window.decorView))
                                    .getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars()).top
                                check(row.top >= systemTop - 1f) { "Tab fixture overlaps system bars" }
                                JSONObject().put("selectedIndex", tab.config[SemanticsProperties.CollectionItemInfo].columnIndex)
                                    .put("rowWidthPixels", row.width.toDouble())
                                    .put("expectedWidthPixels", minOf(width.value * density,
                                        checkNotNull(find("tab_resize_safe")).boundsInWindow.width).toDouble())
                                    .put("centerErrorPixels", abs(tab.boundsInWindow.center.x - row.center.x).toDouble())
                            })
                            check(frames.takeLast(4).all {
                                it.getInt("selectedIndex") == selected &&
                                    abs(it.getDouble("rowWidthPixels") - it.getDouble("expectedWidthPixels")) <= 2.0 &&
                                    it.getDouble("centerErrorPixels") <= 2.0
                            }) { "Target branch did not settle in the resized row" }
                            check(selected in labels.indices)
                        }
                        centered("initial");record("tab-resize-initial", false)
                        ui { width = 320.dp };centered("wide");check(selected == 4);record("tab-resize-wide", false)
                        ui { width = 280.dp; selected = 6 };centered("selection");check(selected == 6);record("tab-resize-selection", false)
                        ui { width = 300.dp };centered("retained");check(selected == 6);record("tab-resize-retained", false)
                    }
                    checkTabResize()
                }
                if(includes("adaptive")) {
                    fun checkAdaptive() {
                    val old=activity;ui { activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                    await("Landscape window missing") { activity!==old && activity!!.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE }
                    SystemClock.sleep(300)
                    checkPreviews("landscape")
                    present("landscape-variable") { VariableDialog("",VariableKind.DICTIONARY.empty(),{},true,{}) {_,_->} };record("landscape-variable")
                    present("landscape-context") { NodeContextSheet(vm,NodeFragment(CapabilityKind.ACTION,node=ScriptNode(language=Language.SHELL)),null,true,{},{}) };record("landscape-context")
                    present("landscape-time") { TimeMinuteField("时间","09:00","landscape",{}) };click("time_open_landscape");record("landscape-time")
                    openNode("landscape-input",NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=DialogCapabilities.provider(DialogKind.INPUT),configuration=DialogCapabilities.config(DialogCapabilities.default(DialogKind.INPUT)))))
                    record("landscape-input");click("input_tools_标题");record("landscape-input-tools");click("reference_tools_close")
                    current?.let {runBlocking {it.discard()}};current=null
                    val landscape=activity;ui {activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT}
                    await("Portrait window missing") {activity!==landscape && activity!!.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT}
                    }
                    checkAdaptive()
                }
                if(includes("ime")) {
                    fun checkIme() {
                    val previousActivity=activity
                    ui {activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE}
                    await("IME landscape window missing") {activity!==previousActivity && activity!!.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE}
                    for(id in listOf("variable","dictionary","shortcut","goto","time","node")) {
                        when(id) {
                            "node"->openNode("ime-$id",NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider="variable.global.read")))
                            "variable"->present("ime-$id"){VariableDialog("",VariableKind.DICTIONARY.empty(),{},true,{}){_,_->}}
                            "dictionary"->{present("ime-$id"){DictionaryManagerPage(vm,ruleId,"核查字典",false,VariableKind.DICTIONARY.empty(),{}, {})};clickDescription("添加条目")}
                            "shortcut"->{present("ime-$id"){ShortcutSettingsPage({})};click("shortcut_character_add")}
                            "goto"->present("ime-$id"){EditorGoToDialog(true,null,{})}
                            "time"->{present("ime-$id"){TimeMinuteField("时间","09:00","ime",{})};click("time_open_ime");clickText("设置方式");clickText("输入")}
                        }
                        var inputRoot:View?=null
                        await("IME input missing $id") {nodes().any{it.node.config.contains(SemanticsActions.SetText)}}
                        ui {
                            val input=nodes().last{it.node.config.contains(SemanticsActions.SetText)}
                            inputRoot=input.root
                            check(input.node.config[SemanticsActions.OnClick].action?.invoke()==true)
                        }
                        SystemClock.sleep(200)
                        ui {(app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(inputRoot!!.findFocus(),android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)}
                        await("Docked keyboard did not appear $id") {
                            val insets=androidx.core.view.ViewCompat.getRootWindowInsets(inputRoot!!)
                            insets?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())==true &&
                                insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom>=100*density
                        }
                        note("IME docked $id bottom="+androidx.core.view.ViewCompat.getRootWindowInsets(inputRoot!!)!!.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom)
                        SystemClock.sleep(350)
                        ui {
                            val focused=nodes().last { it.node.config.contains(SemanticsActions.SetText) && it.node.config.getOrElse(SemanticsProperties.Focused){false} }.node
                            check(focused.boundsInWindow.height >= minOf(focused.size.height.toFloat(),48*density)-1) {
                                "IME input is unreadable $id ${focused.boundsInWindow} ${focused.size}"
                            }
                            for(label in listOf("取消",when(id){"time","node"->"确定";"goto"->"跳转";else->"保存"})) {
                                val located=nodes().last{it.node.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{it.text==label}}
                                val button=generateSequence(located.node){it.parent}.first{it.config.contains(SemanticsActions.OnClick)}
                                val rect=android.graphics.Rect();located.root.getWindowVisibleDisplayFrame(rect)
                                val screen=IntArray(2);val window=IntArray(2);located.root.getLocationOnScreen(screen);located.root.getLocationInWindow(window)
                                val box=button.boundsInWindow
                                check(box.height>=button.size.height-1 && box.height>=40*density){"Clipped IME action $id $label $box ${button.size}"}
                                check(box.bottom+screen[1]-window[1]<=rect.bottom+1){"Action under keyboard $id $label $box $rect"}
                            }
                        }
                        record("ime-$id",false)
                        ui {(app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(inputRoot!!.windowToken,0)}
                        await("Keyboard did not hide $id") {androidx.core.view.ViewCompat.getRootWindowInsets(inputRoot!!)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())!=true}
                    }
                    val landscapeActivity=activity;ui {activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT}
                    await("IME portrait window missing") {activity!==landscapeActivity && activity!!.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT}
                    }
                    checkIme()
                }
                if(includes("shortcuts")) {
                    fun checkShortcuts() {
                    val preferences=com.hewei.hukori.ui.editor.EditorPreferencesStore.get(app)
                    val initialLayout=preferences.layout.value
                    try {
                        present("shortcut-interaction") { ShortcutSettingsPage({}) }
                        click("shortcut_character_add")
                        await("Shortcut input missing") {find("shortcut_character_input")!=null}
                        ui {check(find("shortcut_character_input")!!.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("UI测"))==true)}
                        click("shortcut_character_save")
                        await("Shortcut save did not close") {find("shortcut_character_input")==null}
                        check("UI测" in preferences.layout.value.characters)
                        clickDescription("编辑字符 UI测")
                        await("Shortcut edit missing") {find("shortcut_character_delete")!=null}
                        measuredGap("shortcut-input-switch",{find("shortcut_character_input")!!},{clickableLabel("在快捷栏显示").node},6f)
                        record("shortcut-edited")
                        click("shortcut_character_delete")
                        await("Shortcut delete did not close") {find("shortcut_character_input")==null}
                        check("UI测" !in preferences.layout.value.characters)
                        note("shortcut add/edit/delete passed $theme $fontScale")
                    } finally {ui {preferences.updateLayout(initialLayout)}}
                    }
                    checkShortcuts()
                }
                if(includes("popups")) {
                    fun checkPopups() {
                    val dialogs: List<Pair<String,@Composable () -> Unit>> = listOf(
                        "variable-new" to { VariableDialog("",VariableValue(),{},true,{}) {_,_->} },
                        "variable-dictionary" to { VariableDialog("字典",VariableKind.DICTIONARY.empty(),{},true,{}) {_,_->} },
                        "variable-object" to { VariableDialog("对象",VariableKind.OBJECT.empty(),{},true,{}) {_,_->} },
                        "context-shell" to { NodeContextSheet(vm,NodeFragment(CapabilityKind.ACTION,node=ScriptNode(language=Language.SHELL)),null,true,{},{}) },
                        "context-dialog" to { NodeContextSheet(vm,NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=DialogCapabilities.provider(DialogKind.INPUT))),null,true,{},{}) },
                        "discard" to { DiscardNodeDialog(true,{},{}) },
                        "unsaved" to { UnsavedEditDialog(true,{},{},{}) },
                        "recovery" to { RecoveryDialog(true,{},{}) },
                        "time-wheel" to { TimeMinuteField("时间","09:00","fixture",{}) },
                    )
                    for((id,body) in dialogs) {
                        present(id,body)
                        if(id=="time-wheel") { click("time_open_fixture");await("Time popup missing"){find("time_hour_wheel_fixture")!=null} }
                        record(id)
                    }
                    for((id,title) in listOf("storage-clear" to "删除应弦系统数据","storage-restore" to "从系统备份恢复")) {
                        present(id) { StoragePage(vm,{}) };clickText(title)
                        await("Storage confirmation missing") { "取消" in texts() && "确认" in texts() };record(id);clickText("取消")
                    }
                    for(kind in VariableKind.entries) {
                        present("variable-${kind.name}") { VariableDialog("",kind.empty(),{},true,{}) {_,_->} }
                        await("Variable popup missing") { "新增变量" in texts() };record("variable-${kind.name}")
                    }
                    present("dictionary-entry") { DictionaryManagerPage(vm,ruleId,"核查字典",false,VariableKind.DICTIONARY.empty(),{}, {}) }
                    clickDescription("添加条目");await("Entry dialog missing") { "新增字典条目" in texts() };record("dictionary-entry")
                    present("shortcut-add") { ShortcutSettingsPage({}) };click("shortcut_character_add");await("Shortcut popup missing") {find("shortcut_character_input")!=null};record("shortcut-add")
                    present("go-to") { EditorGoToDialog(true,null,{}) };record("go-to")
                    for(kind in DialogKind.entries) {
                        val spec=DialogCapabilities.default(kind).copy(title="${kind.title}预览",message="第一段说明。\n\n第二段说明。",
                            fields=if(kind==DialogKind.INPUT)listOf(DialogField("a",label="输入字段"),DialogField("b",label="多行字段",kind=DialogFieldKind.MULTILINE)) else emptyList(),
                            items=if(kind in setOf(DialogKind.MENU,DialogKind.CHOICE,DialogKind.LIST))listOf(DialogItem("1","第一项","条目说明"),DialogItem("2","第二项","另一项说明"))else emptyList())
                        present("runtime-${kind.name}") { DialogContent(spec,AppearancePreferences(themeMode=t),finish={},preview=false) }
                        record("runtime-${kind.name}")
                    }
                    }
                    checkPopups()
                }
                closeOwnedActivity()
                report.put(JSONObject().put("id","fixture-window-disposal").put("theme",theme)
                    .put("fontScale",fontScale).put("compositionDisposed",true)
                    .put("ownedRecomposersStopped", ownedRecomposers.isEmpty())
                    .put("sampling","owned DisposableEffect onDispose before releasing Activity and restoring appearance"))
            }
            check(parent.working.value.actions.isEmpty()) { "UI checks published actions" }
            runBlocking { parent.discard() }
        } catch(e: Throwable) {
            completionFailure=e
            // Persist the primary failure before optional UIAutomation diagnostics.
            runCatching { File(dir,"failure.txt").writeText(e.stackTraceToString()) }
            runCatching { File(dir,"owned-threads.txt").writeText(Thread.getAllStackTraces().entries.joinToString("\n\n") { (thread,stack)->thread.name+" "+thread.state+"\n"+stack.joinToString("\n") }) }
            runCatching { capture("failure") }
        } finally {
            cleanupOwnedFixture()
        }
        val error=completionFailure
        report.writeResult(JSONObject().put("complete",error==null).put("cleanupCompleted",cleanupCompleted).put("ruleId",ruleId).put("fixture",ownedFixtureEvidence()).put("directory",directoryFixture?.evidence() ?: JSONObject.NULL))
        error?.let {File(dir,"failure.txt").writeText(it.stackTraceToString())}
        runner.finish(if(error==null)Activity.RESULT_OK else Activity.RESULT_CANCELED,Bundle().apply {
            putString("stream",if(error==null)"HUKORI_UI_COMPLETION cases=${report.length()} dir=$dir\n"
                else "HUKORI_UI_COMPLETION FAIL ${error.message} dir=$dir\n")
        })
    }
}

@Composable private fun CompletionScriptScene(repo:Repository, route:Route.ScriptEditor) {
    val owner=remember { object: androidx.lifecycle.ViewModelStoreOwner { override val viewModelStore=androidx.lifecycle.ViewModelStore() } }
    DisposableEffect(owner) { onDispose { owner.viewModelStore.clear() } }
    CompositionLocalProvider(androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner provides owner,
        LocalEditorSessions provides remember { mutableMapOf() }) {
        ScriptEditorRoute(repo,route,{},result={})
    }
}

@Composable private fun CompletionDiagnosticScene(repo: Repository,key: String,nodeId: String) {
    val session=remember {com.hewei.hukori.ui.editor.EditorSession()}
    val context=androidx.compose.ui.platform.LocalContext.current.applicationContext
    val owner=remember {androidx.lifecycle.ViewModelStore()}
    var ready by remember {mutableStateOf(false)}
    DisposableEffect(Unit) {owner.put("owned-diagnostic",session);onDispose {owner.clear()}}
    LaunchedEffect(Unit) {
        com.hewei.hukori.ui.editor.SoraLanguages.preload(context)
        session.initialize(context,repo,key,nodeId,false,-1)
        kotlinx.coroutines.delay(900)
        session.diagnostics.value=listOf(SourceDiagnostic(1,1,"第一项示例错误 · 中文 English 123"),SourceDiagnostic(1,3,"第二项较长的诊断说明，检查换行、间距和底部安全区域。"))
        ready=true
    }
    if(ready) ScriptEditorPage(session,repo,{}, {})
}

/** Test-only draw sampling with the same child-draw ordering as drawWithContent. */
private data class HukoriFrameProbeElement(
    val attached: (HukoriFrameProbeNode) -> Unit,
    val detached: (HukoriFrameProbeNode) -> Unit,
    val afterDraw: () -> Unit,
) : ModifierNodeElement<HukoriFrameProbeNode>() {
    override fun create() = HukoriFrameProbeNode(attached, detached, afterDraw)
    override fun update(node: HukoriFrameProbeNode) {
        node.attached = attached
        node.detached = detached
        node.afterDraw = afterDraw
    }
    override fun InspectorInfo.inspectableProperties() { name = "hukoriFrameProbe" }
}

private class HukoriFrameProbeNode(
    var attached: (HukoriFrameProbeNode) -> Unit,
    var detached: (HukoriFrameProbeNode) -> Unit,
    var afterDraw: () -> Unit,
) : Modifier.Node(), DrawModifierNode {
    override fun onAttach() { attached(this) }
    override fun onDetach() { detached(this) }
    override fun ContentDrawScope.draw() {
        drawContent()
        afterDraw()
    }

}

@Composable
private fun RetainedNavigationProbe(compositions: IntArray) {
    SideEffect { compositions[0] += 1 }
    Text("Owned retained content")
}
