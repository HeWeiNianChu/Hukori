package com.hewei.hukori.validation

import android.app.*
import android.content.*
import android.os.*
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import com.hewei.hukori.*
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.json.*
import java.io.File
import java.lang.invoke.MethodHandles
import java.util.UUID
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.nav.core.*

/** Own app storage/UI only. Native notification/SMS/audio/power actions are never called. */
object SystemControlsChecks {
    const val PACKAGE="com.hewei.hukori.controls.editorcheck"
    const val SENSOR_PACKAGE="com.hewei.hukori.sensorcontrols.editorcheck"
    const val SCREEN_PACKAGE="com.hewei.hukori.screencontrols.editorcheck"
    @JvmStatic fun startup(runner:Instrumentation) {
        if(runner.targetContext.packageName==NotificationPanelUiChecks.PACKAGE) { NotificationPanelUiChecks.startup(runner);return }
        check(runner.targetContext.packageName in setOf(PACKAGE,SCREEN_PACKAGE,SENSOR_PACKAGE))
        Thread.setDefaultUncaughtExceptionHandler { _,error ->
            runCatching { File(runner.targetContext.cacheDir,"controls-uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
    }
    class Target { var value=0f;fun set(display:Int,level:Float) { check(display==0);value=level } }
    @JvmStatic fun run(runner:Instrumentation) {
        if(runner.targetContext.packageName==NotificationPanelUiChecks.PACKAGE) { NotificationPanelUiChecks.run(runner);return }
        check(runner.targetContext.packageName in setOf(PACKAGE,SCREEN_PACKAGE,SENSOR_PACKAGE))
        val sensorOnly=runner.targetContext.packageName==SENSOR_PACKAGE
        val screenOnly=runner.targetContext.packageName==SCREEN_PACKAGE
        val screenProviders=setOf(SystemControls.WAKE,SystemControls.AWAKE,SystemControls.SLEEP,SystemControls.TIMEOUT,
            SystemControls.LOCK,SystemControls.SCREEN_MATCH,SystemControls.AWAKE_MATCH,SystemControls.TIMEOUT_MATCH,SystemControls.LOCK_MATCH)
        val definitions=SystemControls.definitions.filter { (!screenOnly || it.script!!.provider in screenProviders) && (!sensorOnly || it.script!!.provider in SensorCapabilities.providers) }
        val app=runner.targetContext.applicationContext as HukoriApplication
        val repo=app.repository;val vm=HukoriViewModel(app)
        val dir=File(app.getExternalFilesDir(null),"system-controls-${System.currentTimeMillis()}").apply { mkdirs() }
        val passed=JSONArray();val rendered=JSONArray()
        var activity:MainActivity?=null
        var current by mutableStateOf<NodeEditSession?>(null)
        var presentation by mutableStateOf(NodePresentation.SHEET)
        var dark by mutableStateOf(false)
        var monet by mutableStateOf(false)
        fun ui(work:()->Unit) { var error:Throwable?=null;runner.runOnMainSync { try { work() } catch(t:Throwable) { error=t } };error?.let { throw it } }
        fun nodes():List<SemanticsNode> {
            fun owner(view:android.view.View):SemanticsOwner? {
                if(view.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView")return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is android.view.ViewGroup)repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            return android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown }.flatMap { owner(it)?.getAllSemanticsNodes(false).orEmpty() }.filter { node ->
                generateSequence(node.parent) { it.parent }.none { it.config.isClearingSemantics }
            }
        }
        fun tag(value:String)=nodes().firstOrNull { it.config.getOrElse(SemanticsProperties.TestTag){""}==value }
        fun waitFor(message:String,condition:()->Boolean) {
            val end=SystemClock.uptimeMillis()+8000
            while(true) { var ready=false;ui { ready=condition() };if(ready)return;check(SystemClock.uptimeMillis()<end){message};SystemClock.sleep(40) }
        }
        fun click(value:String) { waitFor(value) { tag(value)!=null };ui { check(tag(value)!!.config[SemanticsActions.OnClick].action!!.invoke()) } }
        fun capture(name:String) { runner.waitForIdleSync();SystemClock.sleep(300);runner.uiAutomation.takeScreenshot()?.let { image -> File(dir,"$name.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) };image.recycle() } }
        try {
            // Exercise the actual Java MethodHandle adapter on ART with an owned pure target.
            val target=Target()
            val handle=MethodHandles.lookup().unreflect(Target::class.java.getMethod("set",Int::class.javaPrimitiveType,Float::class.javaPrimitiveType)).bindTo(target)
            val type=Class.forName("com.hewei.hukori.hook.ControlCalls",true,app.classLoader)
            val constructor=type.getDeclaredConstructor(java.lang.invoke.MethodHandle::class.java,Class::class.java,emptyArray<Class<*>>().javaClass).apply { isAccessible=true }
            val bound=constructor.newInstance(MethodHandles.insertArguments(handle,0,0),Void.TYPE,arrayOf(Float::class.javaPrimitiveType!!))
            val method=type.getDeclaredMethod("decimal",Float::class.javaPrimitiveType).apply { isAccessible=true }
            repeat(1000) { method.invoke(bound,.75f) };check(target.value==.75f)
            passed.put("ART_prepared_call_1000_owned_invocations")
            val filter=IntentFilter("com.hewei.hukori.fixture.SENT").apply { addDataScheme("hukori-sms");addDataAuthority("fixture",null) }
            check(filter.matchData(null,"hukori-sms",android.net.Uri.parse("hukori-sms://fixture/0"))>=0)
            check(filter.matchData(null,"hukori-sms",android.net.Uri.parse("hukori-sms://other/0"))<0)
            passed.put("sms_receipt_uri_filter_accepts_only_owned_identity")
            val rule=RuleDefinition(id="controls-owned-${UUID.randomUUID()}",name="系统配置验证",hook=null,automatic=true,actions=emptyList())
            repo.save(rule);val parent=repo.edits.open(rule.id,rule,true);runBlocking { parent.declineRecovery() }
            repo.runtime.value=EditorUiChecks.FakeRuntime(repo).apply { protocol=com.hewei.hukori.ipc.Protocol.RUNTIME_VERSION }
            activity=runner.startActivitySync(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            ui { activity!!.setContent {
                HukoriAppTheme(parseThemeModeOrDefault((if(monet)"MONET_" else "")+(if(dark)"DARK" else "LIGHT"))) {
                    val nav=rememberNavBackStack<Route>(Route.Editor(rule.id,false))
                    NavDisplay(nav,onBack={}) { entry<Route.Editor> {
                        if(presentation==NodePresentation.PAGE && current!=null)NodeConfigurationPage(vm,current!!,{current=null},{current=null},{})
                        else Scaffold { Column(Modifier.fillMaxSize()){Text("系统能力配置验证")};NodeConfigurationSheet(vm,current){current=null} }
                    } }
                }
            } }
            for(d in definitions) {
                val fragment=NodeFragment(d.kind,node=d.script!!.copy(id=UUID.randomUUID().toString()))
                val before=parent.working.value
                val session=repo.edits.beginNode(rule.id,fragment,InsertionTarget(d.kind))
                ui { current=session;presentation=nodePresentation(fragment,null) }
                waitFor("missing ${d.id}") { tag("node_config_save")!=null }
                if(screenOnly || sensorOnly)for(theme in 0..3) {
                    ui { dark=theme%2==1;monet=theme>=2 };capture(d.script!!.provider+"-theme-$theme")
                } else if(d.script!!.provider in setOf(SystemControls.POST,SystemControls.SEND_SMS,SystemControls.AWAKE,SystemControls.VOLUME))capture(d.script!!.provider)
                if(presentation==NodePresentation.SHEET) { click("node_config_cancel");waitFor("cancel failed") { current==null } }
                else { runBlocking { session.discard() };ui { current=null } }
                check(parent.working.value==before);rendered.put(d.id)
                runner.sendStatus(0,Bundle().apply { putString("form",d.id) })
            }
            passed.put("all_${definitions.size}_forms_render_and_cancel_without_parent_mutation")
            for(d in definitions) {
                val args=when(d.script!!.provider) {
                    NotificationHiding.RESTORE->mapOf("hideId" to JsonPrimitive("controls-owned-fixture"))
                    SystemControls.SEND_SMS->mapOf("address" to JsonPrimitive("+15550000000"),"body" to JsonPrimitive("not sent"))
                    SystemControls.REMOVE->mapOf("packageName" to JsonPrimitive(PACKAGE))
                    SystemControls.BUTTON->mapOf("buttonLabel" to JsonPrimitive("fixture"))
                    in SensorCapabilities.providers->if(SensorCapabilities.sensor(d.script!!.provider)==SensorCapabilities.Sensor.APP)mapOf("packageName" to JsonPrimitive(SENSOR_PACKAGE))else emptyMap()
                    in DeviceAppControls.providers -> DeviceAppControls.targetField(d.script!!.provider, false)
                        ?.let { mapOf(it to JsonPrimitive(app.packageName)) }.orEmpty()
                    else->emptyMap()
                }
                val fragment=NodeFragment(d.kind,node=d.script!!.copy(id=UUID.randomUUID().toString(),configuration=args))
                val session=repo.edits.beginNode(rule.id,fragment,InsertionTarget(d.kind))
                runBlocking { session.confirm() }
                val inserted=(if(d.kind==CapabilityKind.ACTION)parent.working.value.actions else parent.working.value.conditions).last()
                check(inserted.provider==d.script!!.provider && inserted.configuration==args)
                check(inserted.id!=fragment.instanceId) // Parent insertion deliberately creates a fresh node identity.
                if(d.script!!.provider==SystemControls.SEND_SMS)check(fragment.node!!.timeoutMs==90000L)
            }
            passed.put("all_${definitions.size}_node_drafts_validate_and_confirm_into_parent_draft_only")
            if(!sensorOnly) {
            val awake=SystemControls.definition(SystemControls.AWAKE)!!
            val fragment=NodeFragment(awake.kind,node=awake.script!!.copy(id=UUID.randomUUID().toString(),configuration=mapOf("duration" to JsonPrimitive("TIMED"))))
            val session=repo.edits.beginNode(rule.id,fragment,InsertionTarget(awake.kind))
            ui { current=session;presentation=NodePresentation.SHEET }
            waitFor("timed duration field") { nodes().any { n -> n.config.getOrElse(SemanticsProperties.Text){emptyList()}.any { it.text=="持续秒数" } } }
            for(theme in 0..3) { ui { dark=theme%2==1;monet=theme>=2 };capture("awake-theme-$theme") }
            ui { session.update(fragment.copy(node=fragment.node!!.copy(configuration=mapOf("operation" to JsonPrimitive("DISABLE"))))) }
            waitFor("duration did not hide") { nodes().none { n -> n.config.getOrElse(SemanticsProperties.Text){emptyList()}.any { it.text=="持续秒数" } } }
            click("node_config_cancel");passed.put("timed_off_branch_and_four_theme_renderings")
            }
            runBlocking { parent.discard() }
            val report=JSONObject().put("passed",passed).put("forms",rendered).put("sdk",Build.VERSION.SDK_INT).put("failed",0)
            File(dir,"result.json").writeText(report.toString(2))
            runner.finish(Activity.RESULT_OK,Bundle().apply { putString("stream","HUKORI_CONTROLS passed=${passed.length()} forms=${rendered.length()} failed=0");putString("artifacts",dir.path) })
        } catch(t:Throwable) {
            runCatching { capture("failure") }
            File(dir,"result.json").writeText(JSONObject().put("passed",passed).put("forms",rendered).put("failed",1).put("error",t.stackTraceToString()).toString(2))
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply { putString("stack",t.stackTraceToString());putString("artifacts",dir.path) })
        } finally { repo.runtime.value=null;ui { activity?.finish() } }
    }
}
