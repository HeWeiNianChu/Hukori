package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import com.hewei.hukori.*
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.abs
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.nav.core.*

/** App-owned storage and simulated device metadata only. No native actions or hooks are executed. */
object NodeConfigurationUiChecks {
    /** Fixed owned package identities share the same full matrix and font/startup guards. */
    @JvmStatic fun isSystemStatePackage(packageName: String): Boolean = packageName in setOf(
        "com.hewei.hukori.config.editorcheck", "com.hewei.hukori.systemstate.editorcheck",
        "com.hewei.hukori.systemstatehewei.editorcheck"
    )
    @JvmStatic fun run(runner: Instrumentation) {
        check(isSystemStatePackage(runner.targetContext.packageName) || runner.targetContext.packageName in setOf("com.hewei.hukori.screenauto.editorcheck", "com.hewei.hukori.uiinput.editorcheck"))
        val app=runner.targetContext.applicationContext as HukoriApplication
        val repo=app.repository
        val dir=File(app.getExternalFilesDir(null),"node-config-${System.currentTimeMillis()}").apply {mkdirs()}
        val passed=JSONArray()
        val ownedClipboard=app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        var oldClip:android.content.ClipData?=null
        var clipChanged=false
        var activity:MainActivity?=null
        var render:(()->Unit)?=null
        val lifecycle=object:android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(next:android.app.Activity){if(next is MainActivity && next!==activity){activity=next;render?.invoke()}}
            override fun onActivityCreated(a:android.app.Activity,b:Bundle?){}
            override fun onActivityStarted(a:android.app.Activity){}
            override fun onActivityPaused(a:android.app.Activity){}
            override fun onActivityStopped(a:android.app.Activity){}
            override fun onActivitySaveInstanceState(a:android.app.Activity,b:Bundle){}
            override fun onActivityDestroyed(a:android.app.Activity){}
        }
        var current by mutableStateOf<NodeEditSession?>(null)
        var mode by mutableStateOf("sheet")
        var large by mutableStateOf(false)
        var matrixAppearance by mutableStateOf<AppearancePreferences?>(null)
        var matrixFont by mutableStateOf(1f)
        var matrixPicker by mutableStateOf<String?>(null)
        var currentMatrixCase: String? = null
        var currentInteractionCase: String? = null
        var lastInputOperation: String? = null
        val prefix="config-owned-${UUID.randomUUID()}"
        val rule=RuleDefinition(id=prefix,name="配置确认验证",hook=null,automatic=true,actions=emptyList(),triggers=emptyList())
        var contextFragment by mutableStateOf(NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(spec=TriggerSpec(ApplicationTriggers.RUNNING))))
        var contextShow by mutableStateOf(false)
        fun ui(block:()->Unit) {var error:Throwable?=null;runner.runOnMainSync{try{block()}catch(e:Throwable){error=e}};error?.let{throw it}}
        fun windows():List<Pair<android.view.View,List<SemanticsNode>>> {
            fun owner(view:android.view.View):SemanticsOwner? {
                if(view.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView") return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is android.view.ViewGroup) repeat(view.childCount) {owner(view.getChildAt(it))?.let{return it}}
                return null
            }
            return (if(android.os.Build.VERSION.SDK_INT>=29)android.view.inspector.WindowInspector.getGlobalWindowViews()else listOf(activity!!.window.decorView))
                .filter{it.isShown}.map { root -> root to owner(root)?.getAllSemanticsNodes(mergingEnabled=false).orEmpty().filter { n ->
                    generateSequence(n.parent) { it.parent }.none { it.config.isClearingSemantics }
                } }
        }
        fun requireUnlockedDisplay(operation: String) {
            check((app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive &&
                !(app.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked) {
                "Owned UI requires an unlocked interactive display before $operation; no input sent"
            }
        }
        fun requireOwnedInputWindow(operation: String) {
            lastInputOperation = operation
            requireUnlockedDisplay(operation)
            // Android 11's dispatcher uses the caller UID, not an explicit target UID.
            // Its cross-UID escape requires this permission; keep the fixture unprivileged.
            check(app.checkPermission("android.permission.INJECT_EVENTS", android.os.Process.myPid(), android.os.Process.myUid()) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) { "Owned UI must not hold INJECT_EVENTS" }
            var focused = false
            ui { focused = windows().any { (root, _) -> root.isAttachedToWindow && root.hasWindowFocus() } }
            // Pre-29 WindowInspector is unavailable: verify the accessible active package.
            if (!focused && android.os.Build.VERSION.SDK_INT < 29) {
                val root = runner.uiAutomation.rootInActiveWindow
                try { focused = root?.packageName?.toString() == app.packageName } finally { root?.recycle() }
            }
            check(focused) { "Owned UI lost input focus before $operation; no input sent" }
        }
        fun sendOwnedBack() {
            requireOwnedInputWindow("BACK")
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        }
        fun nodes():List<SemanticsNode> = windows().flatMap { it.second }
        fun node(tag:String)=nodes().firstOrNull{it.config.getOrElse(SemanticsProperties.TestTag){""}==tag}
        fun waitFor(message:String, block:()->Boolean) {val deadline=SystemClock.uptimeMillis()+12000;while(true){var yes=false;ui{yes=block()};if(yes)return;check(SystemClock.uptimeMillis()<deadline){message};SystemClock.sleep(60)}}
        fun click(tag:String) {
            fun focusedTarget() = windows().firstNotNullOfOrNull { (root, items) ->
                if (root.isAttachedToWindow && root.hasWindowFocus()) items.firstOrNull {
                    it.config.getOrElse(SemanticsProperties.TestTag){""} == tag
                } else null
            }
            // A newly composed Dialog can expose semantics before receiving window focus.
            // Wait before the first input; never resend a click that was already submitted.
            waitFor("Missing focused target $tag") { focusedTarget()!=null }
            requireOwnedInputWindow("semantic click $tag")
            ui { check(requireNotNull(focusedTarget()).config[SemanticsActions.OnClick].action?.invoke()==true) }
            SystemClock.sleep(250)
        }
        fun capture(name:String) {SystemClock.sleep(800);if(name!="failure")requireOwnedInputWindow("capture $name");runner.uiAutomation.takeScreenshot()?.let {b->File(dir,"$name.png").outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)};b.recycle()}}
        fun pending(fragment:NodeFragment):NodeEditSession=repo.edits.beginNode(rule.id,fragment,InsertionTarget(fragment.kind))
        fun configureFontScale(font: Float) {
            check(current == null)
            if (abs(activity!!.resources.configuration.fontScale - font) > .01f) {
                val previous = activity
                ui { activity!!.intent.putExtra("ownedNodeConfigurationFontScale", font); activity!!.recreate() }
                waitFor("Node Activity font override absent") {
                    activity !== previous && abs(activity!!.resources.configuration.fontScale - font) < .01f
                }
            }
        }
        val vm=HukoriViewModel(app)
        try {
            repo.save(rule)
            val parent=repo.edits.open(rule.id,rule,true)
            runBlocking {parent.declineRecovery()}
            repo.runtime.value=EditorUiChecks.FakeRuntime(repo).apply {protocol=maxOf(55,HukoriNetworkActions.MIN_RUNTIME_VERSION);savedWifi= listOf(SavedWifiNetwork(31, "Hukori fixture A"), SavedWifiNetwork(32, "Hukori fixture B"));deviceState=DeviceCapabilityState(displays=listOf(DeviceDisplay("physical:1","测试主屏",0,1,true)))}
            activity=runner.startActivitySync(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            render = {
                activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if(android.os.Build.VERSION.SDK_INT >= 27) { activity!!.setTurnScreenOn(true); activity!!.setShowWhenLocked(false) }
                activity!!.setContent {
                val density=LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density,if(matrixAppearance!=null)matrixFont else if(large)1.4f else 1f)) {
                    HukoriAppTheme(parseThemeModeOrDefault(matrixAppearance?.themeMode ?: if(large) "DARK" else "LIGHT"), appearance=matrixAppearance ?: AppearancePreferences()) {
                        if(mode=="integrated") HukoriApp(vm,initialRoute=Route.Editor(rule.id,false)) else {
                        val nav = rememberNavBackStack<Route>(Route.Editor(rule.id,false))
                        NavigationInteractionHost(nav.lastOrNull()) {
                        NavDisplay(nav, onBack={}) { visibleEntry<Route.Editor> {
                        CompositionLocalProvider(LocalOpenApplicationPicker provides { matrixPicker=it }) {
                        if(matrixPicker!=null) ApplicationPickerPage(vm, matrixPicker!!, back = { matrixPicker=null })
                        else {
                        if(mode=="wifi" && current!=null) SavedWifiPickerPage(vm,current!!,{mode="sheet"},null)
                        else if(mode=="page" && current!=null) NodeConfigurationPage(vm,current!!,{current=null},{current=null},{})
                        else if(mode=="editor") CommandEditor(vm,Route.Editor(rule.id,false),{},{})
                        else Scaffold { Column(Modifier.fillMaxSize()) {Text("节点配置验证")}
                            NodeConfigurationSheet(vm,current) {current=null}
                            NodeContextSheet(vm,contextFragment,null,contextShow){contextShow=false}
                        }
                        }
                        }
                        } }
                        }
                        }
                    }
                }
            }}
            ui{render!!.invoke();app.registerActivityLifecycleCallbacks(lifecycle)}
            val keyguard = app.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
            if (keyguard.isKeyguardLocked) {
                // Only dismiss an unsecured keyguard through the public Activity API.
                // Never change lock settings, supply credentials or use an over-lockscreen UI as success.
                check(!keyguard.isKeyguardSecure) { "Unlock the device before owned UI validation" }
                val dismissed = java.util.concurrent.CountDownLatch(1)
                var dismissal = "pending"
                ui { keyguard.requestDismissKeyguard(activity!!, object : android.app.KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() { dismissal = "succeeded"; dismissed.countDown() }
                    override fun onDismissCancelled() { dismissal = "cancelled"; dismissed.countDown() }
                    override fun onDismissError() { dismissal = "error"; dismissed.countDown() }
                }) }
                check(dismissed.await(10, java.util.concurrent.TimeUnit.SECONDS) && dismissal == "succeeded") {
                    "Owned UI keyguard dismissal did not succeed: $dismissal"
                }
            }
            waitFor("Owned UI display never became unlocked") { !keyguard.isKeyguardLocked && windows().any { it.first.hasWindowFocus() } }
            requireOwnedInputWindow("fixture preflight")
            File(dir,"input-ownership.json").writeText(JSONObject()
                .put("sdk", android.os.Build.VERSION.SDK_INT).put("uid", android.os.Process.myUid())
                .put("injectEventsPermissionGranted", false).put("unlocked", true)
                .put("pointerApi", "Instrumentation.sendPointerSync").toString(2))
            for (definition in StateConditions.definitions + SystemStateCapabilities.definitions) {
                val base=requireNotNull(definition.script)
                val configured=base.copy(configuration=when {
                    base.provider==StateConditions.APP || base.provider in SystemStateCapabilities.applications -> mapOf("packageName" to JsonPrimitive(app.packageName))
                    base.provider==SystemStateCapabilities.CONNECT -> mapOf("networkId" to JsonPrimitive("31"), "ssid" to JsonPrimitive("Hukori fixture A"))
                    else -> emptyMap()
                })
                val fragment=NodeFragment(definition.kind,node=configured)
                val before=parent.working.value
                val cancelled=pending(fragment)
                ui { current=cancelled }
                waitFor("state condition sheet missing: ${base.provider}") { node("node_configuration_sheet")!=null }
                click("node_config_cancel")
                waitFor("state cancel did not close") { current==null }
                check(parent.working.value==before)
                val confirmed=pending(fragment)
                ui { current=confirmed }
                click("node_config_save")
                waitFor("state confirmation did not close") { current==null }
                check(if(definition.kind==CapabilityKind.CONDITION) parent.working.value.conditions.size==before.conditions.size+1 else parent.working.value.actions.size==before.actions.size+1)
                check(repo.getRule(rule.id).conditions.isEmpty() && repo.getRule(rule.id).actions.isEmpty())
                ui { parent.transform { before } }
                passed.put("capability_sheet_cancel_confirm_${base.provider}")
            }
            // Each WindowDialog must inherit the test Activity's real font configuration.
            // No system settings are changed; fake runtime metadata remains installed throughout.
            if (isSystemStatePackage(app.packageName)) {
                val matrix = JSONArray()
                val definitions = SystemStateCapabilities.definitions
                check(definitions.size == 13 && definitions.map { it.script!!.provider }.toSet() == SystemStateCapabilities.providers)
                val pickerDefinitions = definitions.filter { it.script!!.provider in SystemStateCapabilities.applications } +
                    StateConditions.definitions.filter { it.script!!.provider == StateConditions.APP } +
                    DeviceInteractions.definitions.filter { it.script!!.provider == DeviceInteractions.MEDIA } +
                    SensorCapabilities.definitions.filter { SensorCapabilities.sensor(it.script!!.provider) == SensorCapabilities.Sensor.APP }
                val pickerProviders = pickerDefinitions.map { it.script!!.provider }.toSet()
                check(pickerProviders.size == 8) { "Shared single-app picker caller inventory changed" }
                fun configureMatrix(theme: String, font: Float, style: UiAppearance) {
                    configureFontScale(font)
                    ui { matrixFont = font; matrixAppearance = AppearancePreferences(themeMode=theme, uiAppearance=style); mode="sheet" }
                    runner.waitForIdleSync()
                }
                fun inspectMatrix(id: String) {
                    currentMatrixCase = id
                    waitFor("System-state dialog missing: $id") { node("node_config_save") != null }
                    // Wait for the actual dialog transition before measuring its clipped bounds.
                    SystemClock.sleep(800)
                    val geometry = JSONArray()
                    val fontScales = JSONArray()
                    ui {
                        check((app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive &&
                            !(app.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked) { "Display unavailable before geometry: $id" }
                        check((activity!!.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0) { "Owned Activity lost KEEP_SCREEN_ON: $id" }
                        val dialogWindows = windows().filter { (_, items) -> items.any {
                            it.config.getOrElse(SemanticsProperties.TestTag) { "" } == "node_config_save"
                        } }
                        check(dialogWindows.size == 1) { "Expected one visible system-state dialog in $id, found ${dialogWindows.size}; inspect failure-window-context.json" }
                        val (root, visible) = dialogWindows.single()
                        for (tag in listOf("node_config_cancel", "node_config_save")) {
                            val actions = visible.filter { it.config.getOrElse(SemanticsProperties.TestTag) { "" } == tag }
                            check(actions.size == 1) { "Expected one $tag in $id, found ${actions.size}" }
                            val action = actions.single()
                            val bounds = action.boundsInWindow
                            check(action.size.width > 0 && action.size.height > 0 &&
                                bounds.width >= action.size.width - 1 && bounds.height >= action.size.height - 1 &&
                                bounds.left >= -1 && bounds.top >= -1 && bounds.right <= root.width + 1 && bounds.bottom <= root.height + 1) {
                                "Clipped or unreachable $tag in $id: $bounds / ${action.size} / ${root.width}x${root.height}"
                            }
                            check(action.config.contains(SemanticsActions.OnClick) && !action.config.contains(SemanticsProperties.Disabled))
                        }
                        val layouts = mutableListOf<TextLayoutResult>()
                        visible.filter { it.boundsInWindow.width > 0 && it.boundsInWindow.height > 0 }.forEach {
                            it.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
                        }
                        check(layouts.isNotEmpty() && layouts.all { abs(it.layoutInput.density.fontScale - matrixFont) < .01f }) {
                            "Actual dialog font differs in $id: ${layouts.map { it.layoutInput.density.fontScale }}"
                        }
                        layouts.map { it.layoutInput.density.fontScale }.distinct().forEach { fontScales.put(it.toDouble()) }
                        for (item in visible) {
                            val tag = item.config.getOrElse(SemanticsProperties.TestTag) { "" }
                            if (item.config.contains(FormGeometryKey) || item.config.contains(PreferenceContourKey) || tag.startsWith("node_config_")) {
                                val b = item.boundsInWindow
                                geometry.put(JSONObject().put("tag", tag).put("kind", item.config.getOrElse(FormGeometryKey) {
                                    item.config.getOrElse(PreferenceContourKey) { "action" }
                                }).put("x", b.left.toDouble()).put("y", b.top.toDouble()).put("width", b.width.toDouble()).put("height", b.height.toDouble()))
                            }
                        }
                    }
                    check((app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive &&
                        !(app.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked) { "Display unavailable: $id" }
                    val image = requireNotNull(runner.uiAutomation.takeScreenshot()) { "No screenshot: $id" }
                    try {
                        var darkest = 765; var brightest = 0
                        for (x in 0 until image.width step maxOf(1,image.width/32)) for (y in 0 until image.height step maxOf(1,image.height/32)) {
                            val pixel = image.getPixel(x,y)
                            val value = android.graphics.Color.red(pixel)+android.graphics.Color.green(pixel)+android.graphics.Color.blue(pixel)
                            darkest=minOf(darkest,value); brightest=maxOf(brightest,value)
                        }
                        check(brightest-darkest > 24) { "Blank or unusable screenshot: $id" }
                        File(dir, "$id.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG,100,it)) }
                    }
                    finally { image.recycle() }
                    matrix.put(JSONObject().put("id",id).put("theme",matrixAppearance!!.themeMode)
                        .put("appearance",matrixAppearance!!.uiAppearance.name).put("fontScale",matrixFont.toDouble())
                        .put("actualFontScales",fontScales).put("geometry",geometry))
                    File(dir,"system-state-matrix.json").writeText(matrix.toString(2))
                    runner.sendStatus(0,Bundle().apply { putString("stream","SYSTEM_STATE_UI $id\n") })
                }
                fun matrixChoice(label: String) {
                    fun target() = nodes().firstOrNull { item -> item.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == label } }
                        ?.let { leaf -> generateSequence(leaf) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) } }
                    waitFor("Missing system-state choice: $label") { target() != null }
                    ui { check(target()!!.config[SemanticsActions.OnClick].action?.invoke() == true) }
                    SystemClock.sleep(250)
                }
                val interactions=JSONArray()
                fun interaction(id:String,detail:JSONObject=JSONObject()) {
                    interactions.put(detail.put("id",id));File(dir,"system-state-interactions.json").writeText(interactions.toString(2))
                    passed.put(id);runner.sendStatus(0,Bundle().apply {putString("stream","SYSTEM_STATE_INTERACTION $id\n")})
                }
                fun located(find:(List<SemanticsNode>)->SemanticsNode?):Pair<android.view.View,SemanticsNode> =
                    windows().asReversed().firstNotNullOfOrNull { (root,items)->find(items)?.let{root to it} } ?: error("Interaction target absent")
                fun tagTarget(tag:String)=located { items->items.lastOrNull{it.config.getOrElse(SemanticsProperties.TestTag){""}==tag} }
                fun labelTarget(label:String)=located { items->items.lastOrNull{it.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{it.text==label}}
                    ?.let { leaf->generateSequence(leaf){it.parent}.firstOrNull{it.config.contains(SemanticsActions.OnClick)} } }
                fun fieldTarget(label:String):Pair<android.view.View,SemanticsNode> = located { items ->
                    val group=items.lastOrNull { it.config.getOrElse(SemanticsProperties.TestTag){""}=="reference_input_$label" }
                    if(group!=null) items.lastOrNull { it.config.contains(SemanticsActions.SetText) && generateSequence(it){it.parent}.any{parent->parent.id==group.id} }
                    else {
                        val text=items.lastOrNull{it.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{value->value.text==label}}
                        text?.let { target->items.filter{it.config.contains(SemanticsActions.SetText)}.minByOrNull {
                            abs(it.positionInWindow.y-target.positionInWindow.y)+abs(it.positionInWindow.x-target.positionInWindow.x)
                        } }
                    }
                }
                val scrollEvidence=JSONArray()
                fun verticalScrollAncestor(target:SemanticsNode):SemanticsNode? =
                    generateSequence(target.parent){it.parent}.firstOrNull {
                        it.config.contains(SemanticsActions.ScrollBy) &&
                            it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
                    }
                fun revealTarget(find:()->Pair<android.view.View,SemanticsNode>) {
                    // Semantics bounds can belong to the entire scroll content. Match Compose's
                    // performScrollTo viewport calculation, and skip horizontal text scrollers.
                    repeat(4) { pass ->
                        var fullyVisible=false
                        var requestedScrollOwner:Int?=null
                        var requestedDelta=0f
                        var scrollAction:(suspend (Offset)->Offset)?=null
                        ui {
                            val target=find().second
                            val ancestors=generateSequence(target.parent){it.parent}.toList()
                            val ancestor=verticalScrollAncestor(target)
                            val record=JSONObject().put("case",currentInteractionCase ?: JSONObject.NULL)
                                .put("pass",pass).put("target",target.id)
                                .put("position",target.positionInWindow.toString()).put("size",target.size.toString())
                                .put("visible",target.boundsInWindow.toString())
                                .put("scrollAncestors",JSONArray().apply { ancestors.filter {
                                    it.config.contains(SemanticsActions.ScrollBy)
                                }.forEach { candidate -> put(JSONObject().put("id",candidate.id)
                                    .put("vertical",candidate.config.contains(SemanticsProperties.VerticalScrollAxisRange))
                                    .put("horizontal",candidate.config.contains(SemanticsProperties.HorizontalScrollAxisRange))
                                    .put("semanticsBounds",candidate.boundsInWindow.toString())) } })
                            val visible=target.boundsInWindow
                            fullyVisible=target.size.height>0 && visible.height>=target.size.height-1 &&
                                visible.width>=target.size.width-1
                            record.put("fullyVisible",fullyVisible)
                            if(!fullyVisible && ancestor!=null) {
                                val coordinates=ancestor.layoutInfo.coordinates
                                val parentPosition=coordinates.parentLayoutCoordinates?.positionInWindow() ?: Offset.Zero
                                val localViewport=coordinates.boundsInParent().translate(parentPosition)
                                // A parent clip can be narrower than the immediate scrolling layout.
                                // Respect all window clips, then correct any remaining target clipping.
                                val viewport=localViewport.intersect(coordinates.boundsInWindow())
                                // Match the clipped bounding-box transform, including scrolling layers.
                                // Use one bounding-box transform instead of mixing position and clipped bounds.
                                val unclipped=target.layoutInfo.coordinates.boundsInWindow(clipBounds=false)
                                check(abs(unclipped.height-target.size.height)<=1 && abs(unclipped.width-target.size.width)<=1) {
                                    "Input scroll geometry has different layout and semantics bounds: $unclipped / ${target.size}"
                                }
                                record.put("unclipped",unclipped.toString())
                                val top=unclipped.top;val bottom=unclipped.bottom
                                val delta=when {
                                    bottom>viewport.bottom -> bottom-viewport.bottom
                                    top<viewport.top -> top-viewport.top
                                    visible.height>0 && visible.top>top+1 -> top-visible.top
                                    visible.height>0 && visible.bottom<bottom-1 -> bottom-visible.bottom
                                    else -> 0f
                                }
                                record.put("localViewport",localViewport.toString())
                                    .put("ancestorClips",JSONArray().apply { ancestors.forEach { candidate ->
                                        put(JSONObject().put("id",candidate.id)
                                            .put("position",candidate.positionInWindow.toString())
                                            .put("size",candidate.size.toString())
                                            .put("visible",candidate.boundsInWindow.toString()))
                                    } })
                                val axis=ancestor.config[SemanticsProperties.VerticalScrollAxisRange]
                                val signedDelta=if(axis.reverseScrolling)-delta else delta
                                record.put("viewport",viewport.toString()).put("delta",signedDelta.toDouble())
                                    .put("scrollValue",axis.value().toDouble()).put("scrollMax",axis.maxValue().toDouble())
                                if(abs(delta)>1) {
                                    val destination=(axis.value()+signedDelta).coerceIn(0f,axis.maxValue())
                                    if(abs(destination-axis.value())>1) {
                                        requestedScrollOwner=ancestor.id;requestedDelta=signedDelta
                                        scrollAction=checkNotNull(ancestor.config.getOrNull(SemanticsActions.ScrollByOffset)) {
                                            "Current form lacks completion-aware scroll semantics"
                                        }
                                    }
                                }
                            }
                            scrollEvidence.put(record)
                        }
                        File(dir,"system-state-scroll.json").writeText(scrollEvidence.toString(2))
                        if(fullyVisible) return
                        scrollAction?.let { action ->
                            val settlement=JSONObject().put("requestedOwner",requestedScrollOwner)
                            try {
                                // ScrollBy only launches an animation. Await ScrollByOffset's actual
                                // completion on Compose's main dispatcher + frame clock instead.
                                val consumed=runBlocking(androidx.compose.ui.platform.AndroidUiDispatcher.Main) {
                                    kotlinx.coroutines.withTimeout(12000) { action(Offset(0f,requestedDelta)) }
                                }
                                settlement.put("consumedY",consumed.y.toDouble())
                            } catch(timeout:kotlinx.coroutines.TimeoutCancellationException) {
                                throw IllegalStateException("Vertical form scroll completion timed out",timeout)
                            } catch(cancelled:kotlinx.coroutines.CancellationException) {
                                // IME bring-into-view or owner replacement can interrupt scrolling.
                                // Record it and re-resolve geometry on the next bounded pass.
                                settlement.put("interrupted",cancelled.javaClass.simpleName)
                            } finally {
                                ui {
                                    val target=find().second
                                    val activeScrollOwner=verticalScrollAncestor(target)
                                    val activeRange=activeScrollOwner?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
                                    settlement.put("activeOwner",activeScrollOwner?.id ?: JSONObject.NULL)
                                        .put("ownerChanged",activeScrollOwner?.id!=requestedScrollOwner)
                                        .put("targetVisible",target.size.height>0 && target.boundsInWindow.height>=target.size.height-1)
                                        .put("scrollValue",activeRange?.value()?.toDouble() ?: JSONObject.NULL)
                                        .put("scrollMax",activeRange?.maxValue()?.toDouble() ?: JSONObject.NULL)
                                }
                                scrollEvidence.getJSONObject(scrollEvidence.length()-1).put("settlement",settlement)
                                File(dir,"system-state-scroll.json").writeText(scrollEvidence.toString(2))
                            }
                        }
                        // Allow the completed scroll's layout and IME inset frame to be applied.
                        runner.waitForIdleSync()
                        SystemClock.sleep(180)
                    }
                }
                fun frames(count:Int,sample:()->Unit) {
                    val done=java.util.concurrent.CountDownLatch(1);var failure:Throwable?=null;var callback:android.view.Choreographer.FrameCallback?=null
                    ui {var remaining=count
                        val next=object:android.view.Choreographer.FrameCallback {override fun doFrame(time:Long) {
                            try {sample()} catch(t:Throwable) {failure=t;done.countDown();return}
                            if(--remaining<=0)done.countDown() else android.view.Choreographer.getInstance().postFrameCallback(this)
                        }};callback=next;android.view.Choreographer.getInstance().postFrameCallback(next)}
                    try {check(done.await(15,java.util.concurrent.TimeUnit.SECONDS)){"UI frame sampling timed out"}}
                    finally {ui {callback?.let{android.view.Choreographer.getInstance().removeFrameCallback(it)}}}
                    failure?.let{throw it}
                }
                fun touchTarget(find:()->Pair<android.view.View,SemanticsNode>,cancel:Boolean=false,evidence:String?=null) {
                    revealTarget(find)
                    var x=0f;var y=0f
                    ui {
                        val (root,target)=find();val bounds=target.boundsInWindow
                        check(bounds.width>=target.size.width-1 && bounds.height>=target.size.height-1 && target.size.height>0) { "Interaction target clipped" }
                        val screen=IntArray(2).also{root.getLocationOnScreen(it)};val window=IntArray(2).also{root.getLocationInWindow(it)}
                        x=bounds.center.x+screen[0]-window[0];y=bounds.center.y+screen[1]-window[1]
                        evidence?.let { File(dir,"$it-target.json").writeText(JSONObject().put("left",bounds.left+screen[0]-window[0]).put("top",bounds.top+screen[1]-window[1])
                            .put("right",bounds.right+screen[0]-window[0]).put("bottom",bounds.bottom+screen[1]-window[1]).put("density",root.resources.displayMetrics.density.toDouble()).toString(2)) }
                    }
                    evidence?.let {capture("$it-before")}
                    val down=SystemClock.uptimeMillis()
                    fun send(action:Int) {val event=android.view.MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,y,0)
                        event.source=android.view.InputDevice.SOURCE_TOUCHSCREEN
                        try {
                            requireOwnedInputWindow("touch $action")
                            // Caller-UID protection on legacy Android; newer Instrumentation also targets this UID.
                            runner.sendPointerSync(event)
                        } finally {event.recycle()} }
                    send(android.view.MotionEvent.ACTION_DOWN)
                    var released=false
                    try { SystemClock.sleep(180);evidence?.let{capture("$it-down")};send(if(cancel)android.view.MotionEvent.ACTION_CANCEL else android.view.MotionEvent.ACTION_UP);released=true }
                    catch (failure: Throwable) {
                        if (!released) runCatching { send(android.view.MotionEvent.ACTION_CANCEL) }
                            .exceptionOrNull()?.let(failure::addSuppressed)
                        throw failure
                    }
                    SystemClock.sleep(300);evidence?.let{capture("$it-after")}
                }
                fun openInteraction(provider:String,component:Boolean=false):NodeEditSession {
                    val def=definitions.singleOrNull{it.script!!.provider==provider} ?: pickerDefinitions.single{it.script!!.provider==provider}
                    val values=when(provider) {DeviceInteractions.MEDIA->mapOf("packageName" to JsonPrimitive(app.packageName),"target" to JsonPrimitive("APP"))
                        in pickerProviders->mapOf("packageName" to JsonPrimitive(app.packageName))
                        SystemStateCapabilities.CONNECT->mapOf("networkId" to JsonPrimitive("31"),"ssid" to JsonPrimitive("Hukori fixture A"))
                        else->emptyMap()}
                    val body=if(component)ScriptNode(component=CapabilityRef(def.id,def.version,values)) else def.script!!.copy(id=UUID.randomUUID().toString(),configuration=values)
                    val edit=pending(NodeFragment(def.kind,node=body));ui{current=edit}
                    waitFor("Interaction sheet missing"){node("node_config_save")!=null};SystemClock.sleep(800);return edit
                }
                fun values(edit:NodeEditSession)=edit.value.component?.arguments ?: edit.value.node!!.configuration
                fun cancelInteraction(before:RuleDefinition) {
                    touchTarget({tagTarget("node_config_cancel")});waitFor("Interaction cancel failed"){current==null && node("node_config_save")==null}
                    check(parent.working.value==before && repo.getRule(rule.id).conditions.isEmpty() && repo.getRule(rule.id).actions.isEmpty())
                }
                // Check the child draft exit boundary before the long capture matrix.
                configureMatrix("MONET_DARK",1.4f,UiAppearance.GLASS)
                for(provider in pickerProviders) for(component in listOf(false,true)) {
                    currentInteractionCase = "state-child-confirm-discard-parent-cancel-$provider-$component"
                    val before=parent.working.value;val edit=openInteraction(provider,component)
                    touchTarget({labelTarget("选择应用")});waitFor("Application child absent"){matrixPicker!=null && node("sensor_application_save")!=null}
                    ui {check(fieldTarget("应用包名").second.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("com.hewei.hukori.target")))}
                    touchTarget({tagTarget("sensor_application_save")});waitFor("Application child save did not return"){matrixPicker==null && node("node_config_save")!=null}
                    check(values(edit)["packageName"]==JsonPrimitive("com.hewei.hukori.target") && parent.working.value==before)
                    touchTarget({labelTarget("选择应用")});waitFor("Application child reopen absent"){node("sensor_application_save")!=null}
                    ui {check(fieldTarget("应用包名").second.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("com.example.discarded")))}
                    sendOwnedBack()
                    waitFor("Application discard absent"){node("node_discard_confirm")!=null}
                    touchTarget({labelTarget("继续编辑")})
                    // A retained exit-animation node cannot identify the next discard dialog.
                    // Observe this dialog leaving before exercising the second BACK request.
                    waitFor("Application continue dialog did not dismiss") {
                        matrixPicker!=null && node("node_discard_confirm")==null && node("sensor_application_save")!=null
                    }
                    val restoreSelection = provider==SystemStateCapabilities.FOCUS && !component
                    if(restoreSelection) {
                        val previous=activity
                        ui { activity!!.recreate() }
                        waitFor("Child selection did not survive recreation") {
                            activity!==previous && node("sensor_application_save")!=null &&
                                fieldTarget("应用包名").second.config.getOrElse(SemanticsProperties.EditableText){AnnotatedString("")}.text=="com.example.discarded"
                        }
                    }
                    sendOwnedBack();waitFor("Application repeated discard absent"){node("node_discard_confirm")!=null}
                    touchTarget({tagTarget("node_discard_confirm")});waitFor("Application discard did not return"){matrixPicker==null && node("node_config_save")!=null}
                    check(values(edit)["packageName"]==JsonPrimitive("com.hewei.hukori.target"))
                    cancelInteraction(before);interaction("state-child-confirm-discard-parent-cancel-$provider-$component",JSONObject().put("selectionRestore",restoreSelection))
                }
                // Exercise short-window input before the long matrix, preserving every case.
                for(font in listOf(1f,1.4f)) for(landscape in listOf(false,true)) {
                    configureMatrix("MONET_DARK",font,UiAppearance.GLASS)
                    ui {activity!!.requestedOrientation=if(landscape)android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT}
                    waitFor("Owned UI orientation absent"){activity!!.resources.configuration.orientation==if(landscape)android.content.res.Configuration.ORIENTATION_LANDSCAPE else android.content.res.Configuration.ORIENTATION_PORTRAIT}
                    for(provider in SystemStateCapabilities.applications + setOf(SystemStateCapabilities.CONNECT,SystemStateCapabilities.DATA_SIM)) {
                        currentMatrixCase=null
                        currentInteractionCase="state-ime-$provider-$font-$landscape"
                        val before=parent.working.value;val edit=openInteraction(provider)
                        val label=when(provider){SystemStateCapabilities.CONNECT->"WiFi 名称";SystemStateCapabilities.DATA_SIM->"SIM 槽位（从 1 开始）";else->"应用包名"}
                        touchTarget({fieldTarget(label)})
                        waitFor("Docked IME absent for $provider"){
                            val (root,_)=fieldTarget(label);val inset=androidx.core.view.ViewCompat.getRootWindowInsets(root)
                            inset?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())==true && inset.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom>=100*root.resources.displayMetrics.density
                        }
                        val value=when(provider){SystemStateCapabilities.CONNECT->"Hukori unsaved";SystemStateCapabilities.DATA_SIM->"2";else->"com.example.unsaved"}
                        ui {check(fieldTarget(label).second.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value)))}
                        revealTarget {fieldTarget(label)}
                        var insetPx=0
                        var lateInput:((AnnotatedString)->Boolean)?=null
                        ui {val (root,input)=fieldTarget(label);check(input.boundsInWindow.height>=input.size.height-1) {
                            "Input clipped in $currentInteractionCase: visible=${input.boundsInWindow}, position=${input.positionInWindow}, size=${input.size}"
                        }
                            insetPx=androidx.core.view.ViewCompat.getRootWindowInsets(root)!!.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom
                            check(input.config[SemanticsActions.SetSelection].action!!.invoke(0,minOf(5,value.length),false))
                            lateInput=input.config[SemanticsActions.SetText].action}
                        val id="state-ime-$provider-$font-$landscape";capture("$id-input")
                        if(!landscape) {
                            touchTarget({tagTarget("input_tools_$label")});waitFor("Input tools absent"){node("reference_tools_close")!=null}
                            touchTarget({tagTarget("reference_tools_close")});waitFor("Input tools did not close"){node("reference_tools_close")==null}
                        }
                        revealTarget {tagTarget("node_config_cancel")};capture("$id-buttons");cancelInteraction(before)
                        check(edit.closed)
                        val closedValue=edit.value
                        ui {lateInput?.invoke(AnnotatedString("com.example.late"))}
                        check(edit.value==closedValue && parent.working.value==before) {"Late input changed a closed node"}
                        val reopened=openInteraction(provider)
                        check(values(reopened)==reopened.original.node!!.configuration) {"Cancelled input leaked into a new node"}
                        cancelInteraction(before)
                        interaction(id,JSONObject().put("dockedImePx",insetPx).put("selectionCancel",true).put("lateInputIgnored",true))
                    }
                }
                ui { activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
                waitFor("Portrait matrix window absent") {
                    activity!!.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT
                }
                currentInteractionCase="state-owned-rotation-preserves-draft"
                configureMatrix("LIGHT",1f,UiAppearance.GLASS)
                val rotationParent=parent.working.value
                val rotating=openInteraction(SystemStateCapabilities.RUNNING)
                ui {
                    check(activity!!.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT) {
                        "Owned draft rotation must start in portrait"
                    }
                    check(fieldTarget("应用包名").second.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("com.example.rotationdraft")))
                }
                val rotationEvidence=JSONArray()
                fun rotationWindowReady(orientation: Int): Boolean {
                    if (activity!!.resources.configuration.orientation != orientation || node("node_config_save") == null) return false
                    val window = tagTarget("node_config_save").first
                    return window.isAttachedToWindow && window.hasWindowFocus() && window.width > 0 && window.height > 0 &&
                        if (orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) window.width > window.height else window.height > window.width
                }
                fun recordDraftRotation(stage:String) = ui {
                    check(current===rotating && values(rotating)["packageName"]==JsonPrimitive("com.example.rotationdraft")) {
                        "Owned draft was not retained at $stage"
                    }
                    val window=tagTarget("node_config_save").first
                    val orientation=activity!!.resources.configuration.orientation
                    check(if(orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE) window.width>window.height else window.height>window.width) {
                        "Owned draft window geometry did not rotate at $stage"
                    }
                    rotationEvidence.put(JSONObject().put("stage",stage).put("orientation",orientation)
                        .put("activityIdentity",System.identityHashCode(activity)).put("width",window.width).put("height",window.height)
                        .put("draftPreserved",true))
                    File(dir,"system-state-draft-rotation.json").writeText(rotationEvidence.toString(2))
                }
                waitFor("Owned draft initial portrait window absent") {
                    rotationWindowReady(android.content.res.Configuration.ORIENTATION_PORTRAIT)
                }
                recordDraftRotation("portrait-before")
                val oldActivity=activity
                ui {activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE}
                waitFor("Owned draft landscape rotation absent") {
                    activity!==oldActivity && rotationWindowReady(android.content.res.Configuration.ORIENTATION_LANDSCAPE)
                }
                recordDraftRotation("landscape")
                val landscapeActivity=activity
                ui {activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT}
                waitFor("Owned draft portrait restore absent") {
                    activity!==landscapeActivity && rotationWindowReady(android.content.res.Configuration.ORIENTATION_PORTRAIT)
                }
                recordDraftRotation("portrait-restored")
                cancelInteraction(rotationParent)
                interaction("state-owned-rotation-preserves-draft",JSONObject().put("landscapeAndPortrait",true).put("draftPreserved",true))
                currentInteractionCase = null
                for (style in UiAppearance.entries) for (font in listOf(1f,1.4f)) for (theme in listOf("LIGHT","DARK","MONET_LIGHT","MONET_DARK")) {
                    configureMatrix(theme,font,style)
                    for (definition in definitions) for (component in listOf(false,true)) {
                        val base = requireNotNull(definition.script)
                        val values = when (base.provider) {
                            in SystemStateCapabilities.applications -> mapOf("packageName" to JsonPrimitive(app.packageName))
                            SystemStateCapabilities.CONNECT -> mapOf("networkId" to JsonPrimitive("31"),"ssid" to JsonPrimitive("Hukori fixture A"))
                            else -> emptyMap()
                        }
                        val configured = if (component) ScriptNode(component=CapabilityRef(definition.id,definition.version,values))
                            else base.copy(id=UUID.randomUUID().toString(),configuration=values)
                        val fragment = NodeFragment(definition.kind,node=configured)
                        val before = parent.working.value
                        val form = pending(fragment)
                        ui { current=form }
                        val id = "state-${base.provider}-${if(component) "component" else "native"}-$theme-$font-${style.name}"
                        waitFor("System-state fields absent: $id") {
                            val visible=nodes()
                            definition.parameters.all { parameter ->
                                visible.any { item -> item.config.getOrElse(SemanticsProperties.TestTag){""}=="reference_input_${parameter.label}" ||
                                    item.config.getOrElse(SemanticsProperties.Text){emptyList()}.any { text -> text.text==parameter.label } }
                            } && when(base.provider) {
                                in SystemStateCapabilities.applications -> visible.any { item->item.config.getOrElse(SemanticsProperties.Text){emptyList()}.any { it.text=="选择应用" } }
                                SystemStateCapabilities.CONNECT -> visible.any { item->item.config.getOrElse(SemanticsProperties.Text){emptyList()}.any { it.text=="已保存的 WiFi" } }
                                else -> true
                            }
                        }
                        inspectMatrix(id)
                        if(base.provider==SystemStateCapabilities.CONNECT) ui {
                            val (root,items)=windows().single{(_,items)->items.any{it.config.getOrElse(SemanticsProperties.TestTag){""}=="node_config_save"}}
                            val first=items.single{it.config.getOrElse(SemanticsProperties.TestTag){""}=="reference_input_已保存网络 ID"}
                            val second=items.single{it.config.getOrElse(SemanticsProperties.TestTag){""}=="reference_input_WiFi 名称"}
                            val density=root.resources.displayMetrics.density
                            val gap=(second.boundsInWindow.top-first.boundsInWindow.bottom)/density
                            check(abs(gap-6f)<.6f){"WiFi field gap differs: $gap / $id"}
                            val hint=items.filter{it.config.getOrElse(DescriptionBlock){false} && it.boundsInWindow.top>=second.boundsInWindow.bottom}.minBy{it.boundsInWindow.top}
                            val descriptionGap=(hint.boundsInWindow.top-second.boundsInWindow.bottom)/density
                            check(abs(descriptionGap-12f)<.6f){"WiFi description gap differs: $descriptionGap / $id"}
                            File(dir,"$id-spacing.json").writeText(JSONObject().put("fieldGapDp",gap.toDouble()).put("descriptionGapDp",descriptionGap.toDouble()).toString(2))
                        }
                        if (base.provider == SystemStateCapabilities.DATA_SIM) {
                            matrixChoice("选择方式"); matrixChoice("下一张可用 SIM")
                            waitFor("Hidden SIM field retained after NEXT") { node("reference_input_SIM 槽位（从 1 开始）") == null }
                            val selected = form.value.component?.arguments ?: form.value.node!!.configuration
                            check(selected["selection"] == JsonPrimitive("NEXT"))
                            inspectMatrix("$id-next")
                            matrixChoice("选择方式"); matrixChoice("指定 SIM 槽位")
                            waitFor("SIM field did not return") { node("reference_input_SIM 槽位（从 1 开始）") != null }
                        }
                        click("node_config_cancel")
                        waitFor("Matrix cancellation did not close") { current == null && node("node_config_save") == null }
                        check(form.closed && parent.working.value == before)
                        check(repo.getRule(rule.id).actions.isEmpty() && repo.getRule(rule.id).conditions.isEmpty())
                        passed.put("${id}-cancel-parent-unpublished")
                    }
                }
                check(matrix.length() == 448) { "System-state theme/native/component matrix incomplete: ${matrix.length()}" }
                for(theme in listOf("LIGHT","DARK","MONET_LIGHT","MONET_DARK")) {
                    currentInteractionCase="state-touch-enum-cancel-$theme"
                    configureMatrix(theme,1f,UiAppearance.GLASS)
                    val before=parent.working.value;val edit=openInteraction(SystemStateCapabilities.DARK)
                    touchTarget({labelTarget("操作")},cancel=true,evidence="state-press-$theme")
                    check(values(edit)["operation"]==null)
                    touchTarget({labelTarget("操作")});touchTarget({labelTarget("关闭")})
                    waitFor("Touch choice did not update"){values(edit)["operation"]==JsonPrimitive("DISABLE")}
                    cancelInteraction(before);interaction("state-touch-enum-cancel-$theme")
                }
                for(theme in listOf("LIGHT","DARK","MONET_LIGHT","MONET_DARK")) {
                    currentInteractionCase="state-sim-motion-$theme"
                    configureMatrix(theme,1f,UiAppearance.GLASS)
                    val before=parent.working.value;val edit=openInteraction(SystemStateCapabilities.DATA_SIM)
                    fun mode(value:String) {ui {val body=edit.value.node!!;edit.update(edit.value.copy(node=body.copy(configuration=body.configuration+("selection" to JsonPrimitive(value)))))}}
                    val samples=JSONArray();var from=0f;var to=0f
                    ui {from=tagTarget("node_configuration_sheet").second.boundsInWindow.height}
                    mode("NEXT");frames(80) {samples.put(JSONObject().put("ns",System.nanoTime()).put("height",tagTarget("node_configuration_sheet").second.boundsInWindow.height.toDouble()))}
                    ui {to=tagTarget("node_configuration_sheet").second.boundsInWindow.height}
                    check(from-to>20) {"SIM field collapse had no main height change"}
                    val heights=(0 until samples.length()).map{samples.getJSONObject(it).getDouble("height")}
                    check(heights.any{it>to+2 && it<from-2}) {"SIM collapse had no intermediate geometry"}
                    val reversal=JSONArray()
                    mode("SLOT");frames(5){reversal.put(tagTarget("node_configuration_sheet").second.boundsInWindow.height.toDouble())}
                    mode("NEXT");frames(5){reversal.put(tagTarget("node_configuration_sheet").second.boundsInWindow.height.toDouble())}
                    mode("SLOT");frames(80){reversal.put(tagTarget("node_configuration_sheet").second.boundsInWindow.height.toDouble())}
                    ui {check(fieldTarget("SIM 槽位（从 1 开始）").second.size.height>0)}
                    val motion=JSONObject().put("collapse",samples).put("reversal",reversal).put("expandedHeight",from.toDouble()).put("collapsedHeight",to.toDouble())
                    File(dir,"state-sim-motion-$theme.json").writeText(motion.toString(2));cancelInteraction(before)
                    interaction("state-sim-motion-$theme",JSONObject().put("frameScope","Choreographer layout callbacks, not GPU frame time"))
                }
                check(interactions.length()==45) {"System-state interaction cases incomplete: ${interactions.length()}"}
                configureMatrix("LIGHT",1f,UiAppearance.GLASS)
                ui { matrixAppearance=null }
                passed.put("system_state_448_actual_font_and_action_geometry_captures")
            }
            // Exercise the actual selector with app-owned metadata; it never invokes WiFi actions.
            val wifiNode=ScriptNode(provider=SystemStateCapabilities.CONNECT,configuration=mapOf("networkId" to JsonPrimitive("31"),"ssid" to JsonPrimitive("Hukori fixture A")))
            val wifiDraft=pending(NodeFragment(CapabilityKind.ACTION,node=wifiNode))
            val wifiParent=parent.working.value
            fun clickLabel(label:String) {
                fun target()=nodes().firstOrNull { candidate ->
                    candidate.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{it.text==label} ||
                        label in candidate.config.getOrElse(SemanticsProperties.ContentDescription){emptyList()}
                }?.let { leaf -> generateSequence(leaf){it.parent}.firstOrNull{it.config.contains(SemanticsActions.OnClick)} }
                waitFor("Missing selector control $label"){target()!=null}
                ui{check(target()!!.config[SemanticsActions.OnClick].action?.invoke()==true)}
                SystemClock.sleep(250)
            }
            ui{current=wifiDraft;mode="wifi"}
            clickLabel("Hukori fixture B")
            check(wifiDraft.value.node==wifiNode && parent.working.value==wifiParent)
            sendOwnedBack()
            click("node_discard_confirm")
            waitFor("Selector discard did not return"){mode=="sheet"}
            check(wifiDraft.value.node==wifiNode)
            ui{mode="wifi"}
            clickLabel("Hukori fixture B");clickLabel("确定选择")
            waitFor("Selector confirm did not return"){mode=="sheet"}
            check(wifiDraft.value.node!!.configuration["networkId"]==JsonPrimitive("32"))
            check(parent.working.value==wifiParent && repo.getRule(rule.id).actions.isEmpty())
            click("node_config_cancel")
            waitFor("Parent WiFi cancellation did not close"){current==null}
            check(parent.working.value==wifiParent)
            passed.put("saved_wifi_child_cancel_confirm_and_parent_cancel")
            val screen=NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=DeviceCapabilities.SCREEN_CONTROL,outputKey="kept",continueOnError=true,singleShot=true))
            val first=pending(screen)
            ui {current=first}
            waitFor("sheet missing"){node("node_configuration_sheet")!=null}
            check(parent.working.value.actions.isEmpty())
            ui {first.update(first.value.copy(node=first.value.node!!.copy(configuration=mapOf("operation" to JsonPrimitive("DISABLE")))))}
            capture("01-screen-sheet")
            click("node_config_cancel")
            waitFor("cancel did not close"){current==null}
            check(parent.working.value.actions.isEmpty());passed.put("new_cancel_never_inserts")
            val second=pending(screen)
            ui {current=second}
            click("node_config_save")
            waitFor("confirm did not apply"){parent.working.value.actions.size==1}
            val saved=parent.working.value.actions.single()
            check(saved.outputKey=="kept" && saved.continueOnError && saved.singleShot)
            check(repo.getRule(rule.id).actions.isEmpty());passed.put("confirm_applies_once_to_parent_and_preserves_hidden_options")
            val existing=repo.edits.beginNode(rule.id,NodeFragment(CapabilityKind.ACTION,node=saved))
            ui {existing.update(existing.value.copy(node=saved.copy(configuration=mapOf("operation" to JsonPrimitive("DISABLE")))));current=existing}
            click("node_config_cancel")
            check(parent.working.value.actions.single()==saved);passed.put("existing_cancel_keeps_original")
            val clipboard=pending(NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(spec=TriggerSpec(DeviceTriggers.CLIPBOARD))))
            ui {mode="page";current=clipboard}
            waitFor("clipboard matcher missing"){node("match_text")!=null}
            ui {
                val group=requireNotNull(node("match_text"))
                val input=nodes().first{n->n.config.contains(SemanticsActions.SetText)&&n.boundsInRoot.overlaps(group.boundsInRoot)}
                check(input.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("one\ntwo"))==true)
            }
            waitFor("batch not retained"){clipboard.value.trigger!!.spec.textMatchers["text"]?.patterns==listOf("one","two")}
            capture("02-clipboard-page")
            check(parent.working.value.triggerInstances().isEmpty())
            click("node_config_save")
            waitFor("clipboard not saved"){parent.working.value.triggerInstances().size==1};passed.put("clipboard_text_batch_confirm")
            val edit=repo.edits.beginNode(rule.id,parent.working.value.fragment(CapabilityKind.TRIGGER,parent.working.value.triggerInstances().single().id)!!)
            ui {current=edit;edit.update(edit.value.copy(trigger=edit.value.trigger!!.copy(note="unsaved")));edit.confirmExit.value=true}
            click("node_discard_confirm")
            check(parent.working.value.triggerInstances().single().note.isEmpty());passed.put("page_discard_keeps_original")
            ui {mode="sheet";contextShow=true}
            // Context expressions copy from the variable card; the old copy icon was retired.
            waitFor("context copy card missing"){node("context_pkgName")!=null}
            ui{oldClip=ownedClipboard.primaryClip;clipChanged=true}
            click("context_pkgName")
            ui {check((app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip!!.getItemAt(0).text.toString()=="{pkgName}")}
            capture("03-context-reference");passed.put("context_copy_expression")
            ui {contextShow=false;mode="editor"}
            val triggerId=parent.working.value.triggerInstances().single().id
            waitFor("node context button missing"){node("node_context_$triggerId")!=null}
            ui {val book=requireNotNull(node("node_context_$triggerId")).boundsInRoot;val delete=requireNotNull(node("delete_node_$triggerId")).boundsInRoot;check(book.right<=delete.left)}
            capture("04-node-context-position");passed.put("context_before_delete")
            if(isSystemStatePackage(app.packageName)) configureFontScale(1.4f)
            ui {mode="sheet";large=true;current=pending(screen)}
            waitFor("large sheet missing"){node("node_config_save")!=null}
            capture("05-dark-large-sheet")
            click("node_config_cancel")
            waitFor("Dark sheet did not close") { current==null && node("node_config_save")==null }
            passed.put(if(isSystemStatePackage(app.packageName)) "dark_large_font_sheet_actions" else "dark_sheet_parent_density_override_actions")
            if(isSystemStatePackage(app.packageName)) configureFontScale(1f)
            val scriptNodes = CapabilityKind.entries.filter { it != CapabilityKind.TRIGGER }.flatMap { kind -> Language.entries.map { language ->
                kind to ScriptNode(id="owned-${kind.name}-${language.name}",language=language,source="true",continueOnError=true,singleShot=true)
            } }
            ui {
                parent.transform { it.copy(conditions=scriptNodes.filter {it.first==CapabilityKind.CONDITION}.map {it.second},actions=it.actions+scriptNodes.filter {it.first==CapabilityKind.ACTION}.map {it.second}) }
                large=false;mode="integrated"
            }
            fun reveal(tag:String) {
                repeat(12) {
                    var found=false
                    ui { found=node(tag)!=null; if(!found) node("command_node_list")?.config?.getOrNull(SemanticsActions.ScrollBy)?.action?.invoke(0f,450f) }
                    if(found)return
                    SystemClock.sleep(200)
                }
                waitFor("Cannot reveal $tag"){node(tag)!=null}
            }
            waitFor("integrated editor missing"){node("command_node_list")!=null}
            for((kind,script) in scriptNodes) {
                reveal("node_row_${script.id}");click("node_row_${script.id}")
                waitFor("script must open directly"){node("editor_thread")!=null}
                sendOwnedBack()
                waitFor("script back did not return"){node("command_node_list")!=null && node("editor_thread")==null}
                check(!parent.confirmExit.value){"Script back incorrectly asked to leave the command"}
                check(parent.working.value.fragment(kind,script.id)!!.node==script)
            }
            capture("06-integrated-script-return");passed.put("all_six_scripts_open_directly_and_cancel_without_mutation")
            fun scrollHome() { ui {node("command_node_list")?.config?.getOrNull(SemanticsActions.ScrollBy)?.action?.invoke(0f,-100000f)};SystemClock.sleep(300) }
            fun textNode(text:String):SemanticsNode? {
                val label=nodes().firstOrNull { n -> n.config.getOrElse(SemanticsProperties.Text){emptyList()}.any {it.text==text} } ?: return null
                return generateSequence(label) {it.parent}.firstOrNull {it.config.contains(SemanticsActions.OnClick)}
            }
            fun clickText(text:String) {
                waitFor("Missing clickable $text"){textNode(text)!=null}
                ui {check(textNode(text)!!.config[SemanticsActions.OnClick].action?.invoke()==true)}
                SystemClock.sleep(300)
            }
            fun codeEditor(view:android.view.View):io.github.rosemoe.sora.widget.CodeEditor? {
                if(view is io.github.rosemoe.sora.widget.CodeEditor && view.isShown)return view
                if(view is android.view.ViewGroup)repeat(view.childCount){codeEditor(view.getChildAt(it))?.let{return it}}
                return null
            }
            for((kind,script) in scriptNodes) {
                scrollHome();reveal("node_row_${script.id}");click("node_row_${script.id}")
                waitFor("save editor missing"){node("editor_save")!=null}
                val changed=if(script.language==Language.SHELL)"echo owned" else "true /* owned */"
                ui {requireNotNull(codeEditor(activity!!.window.decorView)).text.let{it.replace(0,it.length,changed)}}
                check(parent.working.value.fragment(kind,script.id)!!.node==script)
                click("editor_save")
                waitFor("script confirm did not return"){node("command_node_list")!=null && node("editor_save")==null}
                check(parent.working.value.fragment(kind,script.id)!!.node!!.let{it.source==changed && it.continueOnError && it.singleShot})
                check(repo.getRule(rule.id).conditions.isEmpty() && repo.getRule(rule.id).actions.isEmpty())
            }
            passed.put("all_six_scripts_confirm_actual_editor_content_only_to_parent_draft")
            scrollHome();reveal("node_row_${saved.id}");click("node_row_${saved.id}")
            waitFor("integrated sheet missing"){node("node_configuration_sheet")!=null}
            clickText("操作")
            capture("07a-floating-dropdown")
            clickText("关闭")
            check(parent.working.value.actions.first{it.id==saved.id}==saved)
            capture("07-integrated-dropdown-selection")
            sendOwnedBack()
            waitFor("sheet back did not close"){node("node_configuration_sheet")==null}
            check(parent.working.value.actions.first{it.id==saved.id}==saved);passed.put("anchored_choice_then_system_back_discards_sheet")
            val notification = TriggerInstance(id="owned-notification",spec=TriggerSpec(ApplicationTriggers.NOTIFICATION))
            val visibility = TriggerInstance(id="owned-visibility",spec=TriggerSpec(ApplicationTriggers.VISIBILITY))
            ui {parent.transform {it.copy(triggers=it.triggerInstances()+notification+visibility)}}
            scrollHome();reveal("node_row_${notification.id}");click("node_row_${notification.id}")
            waitFor("notification page missing"){node("node_config_save")!=null}
            ui {check(nodes().none { n -> n.config.getOrElse(SemanticsProperties.Text){emptyList()}.any {it.text=="保存更改？"} })}
            capture("08-notification-page")
            clickText("监听应用")
            waitFor("app picker missing"){node("application_picker_save")!=null}
            click("application_picker_save")
            waitFor("notification page did not resume"){node("node_config_save")!=null}
            clickText("匹配方式")
            capture("08a-notification-match-dropdown")
            clickText("正则全匹配")
            check(parent.working.value.triggerInstances().first{it.id==notification.id}==notification)
            sendOwnedBack()
            waitFor("notification discard prompt missing"){node("node_discard_confirm")!=null}
            ui {check(nodes().none { n -> n.config.getOrElse(SemanticsProperties.Text){emptyList()}.any {it.text=="保存更改？" || it.text=="保存"} })}
            capture("08b-page-discard-prompt")
            repeat(3) {
                clickText("继续编辑")
                waitFor("notification continue did not close prompt"){node("node_discard_confirm")==null}
                sendOwnedBack()
                waitFor("notification repeated discard prompt missing"){node("node_discard_confirm")!=null}
                SystemClock.sleep(800)
                check(parent.working.value.triggerInstances().first{it.id==notification.id}==notification)
            }
            click("node_discard_confirm")
            waitFor("notification back did not return"){node("command_node_list")!=null}
            passed.put("notification_floating_match_menu_and_two_option_back_prompt_discard_changes")
            check(parent.working.value.triggerInstances().first{it.id==notification.id}==notification)
            scrollHome();reveal("node_row_${visibility.id}");click("node_row_${visibility.id}")
            waitFor("visibility sheet missing"){node("node_configuration_sheet")!=null}
            clickText("监听应用")
            waitFor("nested app picker missing"){node("application_picker_save")!=null}
            capture("09-application-search")
            click("application_picker_save")
            waitFor("parent sheet must resume"){node("node_configuration_sheet")!=null}
            click("node_config_cancel")
            check(parent.working.value.triggerInstances().first{it.id==visibility.id}==visibility)
            passed.put("application_picker_returns_to_page_and_sheet_without_implicit_save")
            fun searchPicker(text:String) {
                waitFor("picker search missing"){node("picker_search")!=null}
                ui {check(node("picker_search")!!.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(text))==true)}
                SystemClock.sleep(350)
            }
            for((kind,query,card) in listOf(Triple(CapabilityKind.TRIGGER,"剪贴板","builtin.trigger.clipboard.changed"),Triple(CapabilityKind.CONDITION,"JavaScript","builtin.condition.js"))) {
                scrollHome();reveal("add_node_$kind");click("add_node_$kind");searchPicker(query)
                val beforeAdd=parent.working.value
                click("picker_select_$card")
                waitFor("selected editor missing"){node(if(kind==CapabilityKind.TRIGGER) "node_config_save" else "editor_thread")!=null}
                check(parent.working.value==beforeAdd)
                sendOwnedBack()
                waitFor("cancel must return to picker"){node("picker_search")!=null}
                check(parent.working.value==beforeAdd)
                repeat(3) {var still=false;ui {still=node("picker_search")!=null};if(still){sendOwnedBack();SystemClock.sleep(300)}}
                waitFor("picker return missing"){node("command_node_list")!=null}
            }
            scrollHome();reveal("add_node_ACTION");click("add_node_ACTION");searchPicker("息屏运行")
            val beforeAdd=parent.working.value.actions.size
            click("picker_select_builtin.system.screen.control");waitFor("new sheet missing"){node("node_config_save")!=null}
            check(parent.working.value.actions.size==beforeAdd);click("node_config_cancel")
            waitFor("picker must remain"){node("picker_search")!=null}
            click("picker_select_builtin.system.screen.control");click("node_config_save")
            waitFor("confirmed picker must close"){node("command_node_list")!=null && node("picker_search")==null}
            check(parent.working.value.actions.size==beforeAdd+1)
            passed.put("actual_picker_new_nodes_cancel_or_confirm_at_correct_boundary")
            ui {mode="sheet"}
            val conflictOriginal=parent.working.value.actions.first()
            val conflicting=repo.edits.beginNode(rule.id,NodeFragment(CapabilityKind.ACTION,node=conflictOriginal))
            conflicting.update(conflicting.value.copy(node=conflictOriginal.copy(note="mine")))
            parent.transform {it.updateNode(CapabilityKind.ACTION,conflictOriginal.id) { f->f.copy(node=f.node!!.copy(note="concurrent")) }}
            check(runCatching {runBlocking {conflicting.confirm()}}.isFailure)
            check(parent.working.value.actions.first().note=="concurrent")
            check(conflicting.value.node!!.note=="mine");runBlocking {conflicting.discard()}
            val both=pending(screen);parent.transform {it.copy(description="concurrent metadata")}
            runBlocking {both.confirm()};check(parent.working.value.description=="concurrent metadata")
            val countAfterConfirm=parent.working.value.actions.size
            check(runCatching {runBlocking {both.confirm()}}.isFailure)
            check(parent.working.value.actions.size==countAfterConfirm)
            passed.put("node_conflict_preserves_both_and_repeat_confirmation_cannot_duplicate")
            val invalid=pending(NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(spec=TriggerSpec(DeviceTriggers.CLIPBOARD,textMatchers=mapOf("text" to TextMatchSpec(listOf("["),TextMatchMode.REGEX_FULL))))))
            val beforeInvalid=parent.working.value
            check(runCatching {runBlocking {invalid.confirm()}}.isFailure)
            check(parent.working.value==beforeInvalid && !invalid.closed);runBlocking {invalid.discard()}
            passed.put("invalid_regex_does_not_apply_or_destroy_input")
            // Recovery creates a new store to exercise the actual on-disk editor metadata.
            val recover=pending(screen)
            recover.update(recover.value.copy(node=recover.value.node!!.copy(note="recover me")))
            runBlocking {recover.child.flush()}
            val otherStore=CommandEditStore(app,repo)
            val recovered=requireNotNull(otherStore.obtainNode(recover.key))
            check(recovered.child.recovery.value!=null)
            check(otherStore.find(rule.id)!!.working.value.actions.isEmpty())
            runBlocking {recovered.restoreRecovery()}
            check(recovered.value.node!!.note=="recover me")
            check(otherStore.find(rule.id)!!.working.value.actions.none{it.note=="recover me"})
            runBlocking {recovered.discard();recover.discard()};passed.put("recovery_is_explicit_and_does_not_insert")
            val metadataClass=Class.forName("com.hewei.hukori.hook.EventApplicationMetadata")
            val metadata=metadataClass.getConstructor(kotlin.jvm.functions.Function0::class.java).newInstance({app as Context})
            val appEvent=TriggerEvent(provider=ApplicationTriggers.VISIBILITY,userId=android.os.Process.myUid()/100000,values=mapOf("packageName" to JsonPrimitive(app.packageName),"event" to JsonPrimitive("FOREGROUND")))
            val enriched=metadataClass.getMethod("enrich",TriggerEvent::class.java).invoke(metadata,appEvent) as TriggerEvent
            check(enriched.values["pkgName"]==JsonPrimitive(app.packageName))
            check((enriched.values["uid"] as JsonPrimitive).int==app.applicationInfo.uid)
            check((enriched.values["appId"] as JsonPrimitive).int==app.applicationInfo.uid%100000)
            check((enriched.values["appName"] as JsonPrimitive).content==app.packageManager.getApplicationLabel(app.applicationInfo).toString())
            passed.put("application_metadata_from_owned_package_has_correct_name_uid_and_app_id")
            val custom=CapabilityDefinition(id="$prefix.custom",name="自定义表单",parameters=listOf(ParameterField("amount","数值",ParameterType.INTEGER,required=true,defaultValue=JsonPrimitive(1))),script=ScriptNode(source="true"))
            repo.publishCapability(custom)
            val customNode=NodeFragment(CapabilityKind.ACTION,node=ScriptNode(component=CapabilityRef(custom.id,1,mapOf("amount" to JsonPrimitive(1)))))
            val customEdit=pending(customNode)
            ui {current=customEdit;mode="sheet"}
            waitFor("custom form missing"){node("node_config_save")!=null}
            val badRef=customEdit.value.node!!.component!!.copy(arguments=mapOf("amount" to JsonPrimitive("not a number")))
            customEdit.update(customEdit.value.copy(node=customEdit.value.node!!.copy(component=badRef)))
            check(runCatching {runBlocking {customEdit.confirm()}}.isFailure)
            customEdit.update(customEdit.value.copy(node=customEdit.value.node!!.copy(component=badRef.copy(arguments=mapOf("amount" to JsonPrimitive(42))))))
            click("node_config_save")
            waitFor("custom confirm missing"){current==null}
            check(parent.working.value.actions.last().component!!.arguments["amount"]==JsonPrimitive(42))
            passed.put("custom_component_validates_parameters_and_confirms_only_once")
            val variable=pending(NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider="variable.global.create",outputKey="created",continueOnError=true)))
            ui {current=variable;mode="page"}
            waitFor("variable page missing"){node("node_config_save")!=null}
            val beforeVariable=parent.working.value
            check(runCatching{runBlocking{variable.confirm()}}.isFailure)
            check(parent.working.value==beforeVariable && !variable.closed)
            variable.update(variable.value.copy(node=variable.value.node!!.copy(configuration=mapOf("name" to JsonPrimitive("owned")))))
            capture("10-variable-create-page")
            click("node_config_save");waitFor("variable not confirmed"){current==null}
            check(parent.working.value.actions.last().let{it.outputKey=="created" && it.continueOnError && it.configuration["name"]==JsonPrimitive("owned")})
            passed.put("variable_fields_validate_and_confirm_preserving_hidden_options")
            val legacy=ShortXVariableImport.node(buildJsonObject {put("@type","WriteLocalVar");put("varName","owned");put("valueAsString","keep")},false)
            val local=pending(NodeFragment(CapabilityKind.ACTION,node=legacy))
            ui {current=local;mode="page"}
            waitFor("legacy variable missing"){textNode("修改方式")!=null}
            clickText("修改方式");clickText("Plus1")
            waitFor("legacy operation not updated"){(local.value.node!!.configuration["legacyOp"] as? JsonPrimitive)?.intOrNull==10}
            check(local.value.node!!.configuration["value"]==JsonPrimitive("keep"))
            runBlocking{local.validate();local.discard()};ui{current=null}
            passed.put("legacy_local_variable_dropdown_updates_actual_operation_and_preserves_value")
            val disabled=TriggerInstance(spec=TriggerSpec(DeviceTriggers.POWER),enabled=false)
            ui{parent.transform{it.copy(triggers=it.triggerInstances()+disabled)}}
            val disabledEdit=repo.edits.beginNode(rule.id,NodeFragment(CapabilityKind.TRIGGER,trigger=disabled))
            disabledEdit.update(disabledEdit.value.copy(trigger=disabled.copy(note="preserve disabled")))
            runBlocking{disabledEdit.confirm()}
            check(parent.working.value.triggerInstances().first{it.id==disabled.id}.let{!it.enabled && it.note=="preserve disabled"})
            passed.put("existing_disabled_trigger_can_confirm_without_changing_enabled_state")
            // Pure editor fixtures: no URL is requested, no provider grant or SystemUI call.
            // Child confirmation modifies only its node draft; cancelling that node discards all levels.
            for (provider in HukoriNetworkActions.providers) {
                val before=parent.working.value
                val persisted=repo.getRule(rule.id)
                val edit=pending(NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=provider)))
                ui { current=edit;mode="page" }
                waitFor("network page missing $provider") { node("node_config_save")!=null }
                val collection=if(provider==HukoriNetworkActions.HTTP) {
                    val request=HukoriNetworkActions.http(requireNotNull(edit.value.node)).requests.single()
                    "requests/${request.id}/headers"
                }else "outputs"
                val child=repo.edits.beginNode(edit.key,edit.value,collectionAddress=collection)
                val childNode=requireNotNull(child.value.node)
                val existing=EditorCollections.entries(childNode,collection)
                val type=if(provider==HukoriNetworkActions.HTTP)EditorCollections.Type.HTTP_FIELD else EditorCollections.Type.DOWNLOAD_OUTPUT
                val extra=if(type==EditorCollections.Type.HTTP_FIELD)Wire.json.encodeToJsonElement(HukoriHttpField(name="X-Owned",value="fixture")).jsonObject
                    else EditorCollections.newEntry(type,existing)
                child.update(child.value.copy(node=EditorCollections.set(childNode,collection,existing.map { it.value }+extra)))
                runBlocking { child.confirm() }
                check(EditorCollections.entries(requireNotNull(edit.value.node),collection).size==existing.size+1)
                check(parent.working.value==before && repo.getRule(rule.id)==persisted)
                val cancelledChild=repo.edits.beginNode(edit.key,edit.value,collectionAddress=collection)
                cancelledChild.update(cancelledChild.value.copy(node=EditorCollections.set(requireNotNull(cancelledChild.value.node),collection,emptyList())))
                runBlocking { cancelledChild.discard() }
                check(EditorCollections.entries(requireNotNull(edit.value.node),collection).size==existing.size+1)
                capture("network-${provider.substringAfter('.')}-nested-draft")
                runBlocking { edit.discard() };ui { current=null }
                check(parent.working.value==before && repo.getRule(rule.id)==persisted)
                passed.put("network_nested_confirm_cancel_parent_unpublished_$provider")

                val valid=ScriptNode(provider=provider).let { original ->
                    val config=if(provider==HukoriNetworkActions.HTTP) {
                        val spec=HukoriNetworkActions.http(original)
                        HukoriNetworkActions.configuration(spec.copy(requests=spec.requests.map { it.copy(url="https://example.invalid/owned-ui") }))
                    }else {
                        val spec=HukoriNetworkActions.download(original)
                        HukoriNetworkActions.configuration(spec.copy(
                            request=spec.request.copy(url="https://example.invalid/owned-ui"),
                            destination=spec.destination.copy(directory=File(dir,"network-download").absolutePath)))
                    }
                    HukoriNetworkActions.withConfiguration(original,config)
                }
                val confirmed=pending(NodeFragment(CapabilityKind.ACTION,node=valid))
                ui { current=confirmed;mode="page" }
                click("node_config_save");waitFor("network confirm did not exit") { current==null }
                check(parent.working.value.actions.size==before.actions.size+1)
                check(repo.getRule(rule.id)==persisted)
                check(runCatching { runBlocking { confirmed.confirm() } }.isFailure)
                check(parent.working.value.actions.size==before.actions.size+1)
                ui { parent.transform { before } }
                passed.put("network_confirm_once_parent_unpublished_$provider")
            }
            val audited=JSONArray()
            for(definition in BuiltinCapabilities.definitions.filter {it.kind==CapabilityKind.TRIGGER || it.script?.provider?.isNotEmpty()==true}) {
                val fragment=if(definition.kind==CapabilityKind.TRIGGER) NodeFragment(definition.kind,trigger=TriggerInstance(spec=requireNotNull(definition.trigger))) else NodeFragment(definition.kind,node=requireNotNull(definition.script))
                val before=parent.working.value
                val form=pending(fragment)
                ui {current=form;mode=if(nodePresentation(fragment,null)==NodePresentation.PAGE) "page" else "sheet"}
                waitFor("form missing ${definition.id}"){node("node_config_save")!=null}
                if(definition.script?.provider in VariableCapabilities.providers) waitFor("variable fields missing ${definition.id}") {
                    nodes().any { n -> n.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { text ->
                        if(definition.script!!.provider.endsWith(".names")) text.text.contains("无需额外参数") else text.text == "名称"
                    } }
                }
                ui {check(nodes().none {n->n.config.getOrElse(SemanticsProperties.Text){emptyList()}.any {it.text in setOf("启用触发器","运行设置","失败后继续","封装为新组件")}})}
                if (definition.trigger?.provider == Providers.BROADCAST) {
                    // Exercise the actual lazy native page: checking the embedded helper alone
                    // previously missed its generic TextMatchInputs call site.
                    fun actionHasText(label: String): Boolean {
                        fun contains(current: SemanticsNode): Boolean =
                            current.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == label } ||
                                current.children.any(::contains)
                        return node("match_action")?.let(::contains) == true
                    }
                    val exactLabel = "精确 Action（每行一条，至少一条）"
                    val genericLabel = "匹配内容（每行一条，留空不限）"
                    check(requireNotNull(form.value.trigger).spec.broadcast.mode == BroadcastMode.RECEIVER)
                    waitFor("Native receiver must render exact Action inputs") { actionHasText(exactLabel) }
                    for (broadcastMode in listOf(BroadcastMode.PRIVILEGED, BroadcastMode.RECEIVER)) {
                        ui {
                            val trigger = requireNotNull(form.value.trigger)
                            form.update(form.value.copy(trigger = trigger.copy(spec = trigger.spec.copy(
                                broadcast = trigger.spec.broadcast.copy(mode = broadcastMode)
                            ))))
                        }
                        val expected = if (broadcastMode == BroadcastMode.RECEIVER) exactLabel else genericLabel
                        val retired = if (broadcastMode == BroadcastMode.RECEIVER) genericLabel else exactLabel
                        waitFor("Native broadcast mode inputs did not switch to $broadcastMode") {
                            actionHasText(expected) && !actionHasText(retired)
                        }
                    }
                    passed.put("native_broadcast_action_inputs_follow_mode_and_cancel")
                }
                if(mode=="sheet")click("node_config_cancel") else {runBlocking {form.discard()};ui {current=null}}
                check(parent.working.value==before)
                audited.put(definition.id)
            }
            File(dir,"capability-audit.json").writeText(audited.toString(2));passed.put("all_${audited.length()}_native_forms_render_fields_and_cancel_without_mutation")
            File(dir,"result.json").writeText(JSONObject().put("passed",passed).put("failed",0).toString(2))
            runner.finish(Activity.RESULT_OK,Bundle().apply {putString("stream","HUKORI_NODE_CONFIG passed=${passed.length()} failed=0");putString("artifacts",dir.path)})
        } catch(error:Throwable) {
            // Keep the original failure and record only this process's window metadata.
            // System overlays may hide the dialog; never dismiss them or retry a failed case.
            runCatching {
                val context = JSONObject().put("matrixCase", currentMatrixCase ?: JSONObject.NULL)
                    .put("interactionCase", currentInteractionCase ?: JSONObject.NULL)
                    .put("lastInputOperation", lastInputOperation ?: JSONObject.NULL)
                    .put("interactive", (app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive)
                    .put("keyguardLocked", (app.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked)
                ui {
                    context.put("activityDestroyed", activity?.isDestroyed).put("activityFinishing", activity?.isFinishing)
                        .put("activityHasWindowFocus", activity?.hasWindowFocus())
                        .put("keepScreenOn", ((activity?.window?.attributes?.flags ?: 0) and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0)
                    val ownedWindows = JSONArray()
                    windows().forEach { (root, items) ->
                        ownedWindows.put(JSONObject().put("shown", root.isShown).put("focused", root.hasWindowFocus())
                            .put("width", root.width).put("height", root.height)
                            .put("tags", JSONArray(items.mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }.distinct().take(64))))
                    }
                    context.put("ownedWindows", ownedWindows)
                }
                File(dir,"failure-window-context.json").writeText(context.toString(2))
            }.onFailure { failure -> runCatching { File(dir,"failure-context-error.txt").writeText(failure.stackTraceToString()) } }
            capture("failure")
            File(dir,"result.json").writeText(JSONObject().put("passed",passed).put("failed",1).put("error",error.stackTraceToString()).toString(2))
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply {putString("stack",error.stackTraceToString());putString("artifacts",dir.path)})
        } finally {repo.runtime.value=null;ui{
            app.unregisterActivityLifecycleCallbacks(lifecycle)
            if(clipChanged && ownedClipboard.primaryClip?.description?.label=="pkgName") {
                oldClip?.let(ownedClipboard::setPrimaryClip) ?: if(android.os.Build.VERSION.SDK_INT>=28)ownedClipboard.clearPrimaryClip()else ownedClipboard.setPrimaryClip(android.content.ClipData.newPlainText("",""))
            }
            activity?.finish()
        }}
    }
}
