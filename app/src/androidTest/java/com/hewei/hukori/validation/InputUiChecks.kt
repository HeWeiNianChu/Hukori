package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.nav.core.*

/** Only an isolated app and owned drafts. Rendering native actions never executes them. */
object InputUiChecks {
    @JvmStatic fun run(runner:Instrumentation) {
        check(runner.targetContext.packageName=="com.hewei.hukori.uiinput.editorcheck")
        val app=runner.targetContext.applicationContext as HukoriApplication
        val repo=app.repository
        val dir=File(app.getExternalFilesDir(null),"input-ui-${System.currentTimeMillis()}").apply{mkdirs()}
        fun checkpoint(value:String){File(dir,"progress.txt").appendText(value+"\n")}
        val previousHandler=Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _,error ->
            File(dir,"uncaught.txt").writeText(android.util.Log.getStackTraceString(error))
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply{putString("stream","HUKORI_INPUT_UI uncaught=1 dir=$dir\n")})
            Runtime.getRuntime().halt(2)
        }
        val passed=JSONArray();val catalog=JSONArray();val geometry=JSONArray()
        var activity:MainActivity?=null
        var render:(()->Unit)?=null
        val lifecycle=object:android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(next:Activity) { if(next is MainActivity && next!==activity){activity=next;render?.invoke()} }
            override fun onActivityCreated(a:Activity,b:Bundle?){}
            override fun onActivityStarted(a:Activity){}
            override fun onActivityPaused(a:Activity){}
            override fun onActivityStopped(a:Activity){}
            override fun onActivitySaveInstanceState(a:Activity,b:Bundle){}
            override fun onActivityDestroyed(a:Activity){}
        }
        val clipboard=app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        var priorClip:android.content.ClipData?=null
        var clipboardUsed=false
        var current by mutableStateOf<NodeEditSession?>(null)
        var dark by mutableStateOf(false);var large by mutableStateOf(false);var integrated by mutableStateOf(false)
        val id="input-owned-${UUID.randomUUID()}"
        val globalName="owned_global_${id.takeLast(6)}"
        val rule=RuleDefinition(id=id,name="输入界面验证",hook=null,automatic=true,triggers=emptyList(),commandParameters=mapOf("own_parameter" to VariableValue("P")))
        fun ui(block:()->Unit){var error:Throwable?=null;runner.runOnMainSync{try{block()}catch(e:Throwable){error=e}};error?.let{throw it}}
        data class Located(val root:View,val node:SemanticsNode)
        fun nodes():List<Located> {
            fun owner(view:View):SemanticsOwner? {
                if(view.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView")return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is android.view.ViewGroup)repeat(view.childCount){owner(view.getChildAt(it))?.let{return it}}
                return null
            }
            val roots=if(android.os.Build.VERSION.SDK_INT>=29)android.view.inspector.WindowInspector.getGlobalWindowViews()else listOf(activity!!.window.decorView)
            return roots.filter{it.isShown}.flatMap{root->owner(root)?.getAllSemanticsNodes(mergingEnabled=false).orEmpty().filter { n ->
                generateSequence(n.parent){it.parent}.none { it.config.isClearingSemantics }
            }.map { Located(root,it) }}
        }
        fun find(tag:String)=nodes().lastOrNull{it.node.config.getOrElse(SemanticsProperties.TestTag){""}==tag}
        fun waitFor(message:String,condition:()->Boolean){val end=SystemClock.uptimeMillis()+12000;while(true){var done=false;ui{done=condition()};if(done)return;check(SystemClock.uptimeMillis()<end){message};SystemClock.sleep(60)}}
        fun click(tag:String){waitFor("Missing enabled $tag"){find(tag)?.node?.config?.contains(SemanticsActions.OnClick)==true};ui{check(requireNotNull(find(tag)).node.config[SemanticsActions.OnClick].action?.invoke()==true)};SystemClock.sleep(120)}
        fun texts()=nodes().flatMap{it.node.config.getOrElse(SemanticsProperties.Text){emptyList()}.map { t->t.text }}
        fun clickText(text:String){waitFor("Missing $text"){nodes().any{it.node.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{t->t.text==text}}};ui{
            val located=nodes().last{it.node.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{t->t.text==text}}
            val target=generateSequence(located.node){it.parent}.first{it.config.contains(SemanticsActions.OnClick)}
            check(target.config[SemanticsActions.OnClick].action?.invoke()==true)
        };SystemClock.sleep(120)}
        fun capture(name:String){SystemClock.sleep(700);runner.uiAutomation.takeScreenshot()?.let{image->File(dir,"$name.png").outputStream().use{image.compress(Bitmap.CompressFormat.PNG,100,it)};image.recycle()}}
        try {
            val vm=HukoriViewModel(app)
            repo.save(rule)
            repo.save(rule.copy(id="$id.other",name="其他指令",commandParameters=mapOf("other_parameter" to VariableValue("private"))))
            repo.saveVariable(globalName,VariableValue("G"))
            val parent=repo.edits.open(id,rule,true);runBlocking{parent.declineRecovery()}
            repo.runtime.value=EditorUiChecks.FakeRuntime(repo).apply{protocol=15;deviceState=DeviceCapabilityState(displays=listOf(DeviceDisplay("physical:1","测试屏幕",0,1,true)))}
            activity=runner.startActivitySync(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            render = {
                activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                activity!!.setContent {
                    val density=LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(density.density,if(large)1.4f else 1f)) {
                        HukoriAppTheme(parseThemeModeOrDefault(if(dark)"DARK" else "LIGHT")) {
                            if(integrated)HukoriApp(vm,initialRoute=Route.Editor(id,false)) else {
                                val stack=rememberNavBackStack<Route>(Route.Editor(id,false))
                                NavDisplay(stack,onBack={}) { entry<Route.Editor> {
                                    Scaffold { current?.let { edit ->
                                        val definition=edit.value.component?.let(repo::cachedCapability)
                                        if(nodePresentation(edit.value,definition)==NodePresentation.PAGE) NodeConfigurationPage(vm,edit,{current=null},{current=null},{})
                                        else NodeConfigurationSheet(vm,edit){current=null}
                                    } }
                                } }
                            }
                        }
                    }
                }
            }
            ui{render!!.invoke();app.registerActivityLifecycleCallbacks(lifecycle)}
            fun open(fragment:NodeFragment):NodeEditSession {
                current?.let{runBlocking{it.discard()}}
                checkpoint("open ${fragment.title}")
                val edit=repo.edits.beginNode(id,fragment,InsertionTarget(fragment.kind))
                ui{current=edit}
                waitFor("Form missing ${fragment.title}"){find("node_config_save")!=null && find("node_editor_${edit.key}")!=null}
                return edit
            }
            // Every current native capability must render; no selector/progress-text exemptions.
            for(d in BuiltinCapabilities.definitions.filter{it.script?.provider?.isNotEmpty()!=false}) {
                val fragment=if(d.kind==CapabilityKind.TRIGGER)NodeFragment(d.kind,trigger=TriggerInstance(spec=requireNotNull(d.trigger)))else NodeFragment(d.kind,node=requireNotNull(d.script))
                val edit=open(fragment);SystemClock.sleep(70)
                ui{check(texts().none{it=="内容来源" || it in setOf("正在添加…","正在打开…","正在加载…","正在读取组件…")})}
                catalog.put(JSONObject().put("id",d.id).put("presentation",nodePresentation(fragment,null).name))
                runBlocking{edit.discard()};ui{current=null};SystemClock.sleep(30)
            }
            passed.put("all_native_capabilities_render_without_source_or_transient_rows")
            fun sampleReveal(tag:String, change:()->Unit) {
                val heights=mutableListOf<Float>()
                val callback=object:android.view.Choreographer.FrameCallback {
                    override fun doFrame(time:Long) {
                        heights+=find(tag)?.node?.boundsInRoot?.height ?: 0f
                        android.view.Choreographer.getInstance().postFrameCallback(this)
                    }
                }
                ui{android.view.Choreographer.getInstance().postFrameCallback(callback)}
                try { change();SystemClock.sleep(700) } finally {ui{android.view.Choreographer.getInstance().removeFrameCallback(callback)}}
                val full=heights.maxOrNull() ?: 0f
                check(full>20f && heights.filter{it>1f && it<full-1f}.distinct().size>=2){"No gradual reveal $tag: $heights"}
                geometry.put(JSONObject().put("case",tag).put("heightsPx",JSONArray(heights)))
            }
            val variable=open(NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider="variable.global.create",configuration=mapOf("name" to JsonPrimitive("owned_visual")))))
            checkpoint("variable reveal")
            sampleReveal("variable_value_reveal"){clickText("设置初值")}
            val valueLabel="内容（支持变量引用；列表使用 JSON）"
            ui{check(find("reference_input_$valueLabel")!!.node.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("kept draft"))==true)}
            SystemClock.sleep(180)
            checkpoint("hide and show")
            clickText("设置初值");SystemClock.sleep(650);clickText("设置初值");SystemClock.sleep(650)
            ui{check(find("reference_input_$valueLabel")!!.node.config[SemanticsProperties.EditableText].text=="kept draft"){"Hidden draft lost: ${variable.value.node?.configuration}"}}
            capture("00-variable-page")
            runBlocking{variable.discard()};ui{current=null}
            val threshold=open(NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(spec=TriggerSpec(DeviceTriggers.BATTERY_LEVEL))))
            clickText("变化方式")
            sampleReveal("trigger_threshold_reveal"){clickText("上升至阈值或以上")}
            capture("00-threshold-dialog")
            runBlocking{threshold.discard()};ui{current=null}
            open(NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=DeviceCapabilities.TOUCH_READ)))
            capture("00-touch-idle-dialog");runBlocking{current!!.discard()};ui{current=null}
            passed.put("conditional_inputs_animate_and_keep_hidden_drafts")
            File(dir,"geometry.json").writeText(geometry.toString(2))
            checkpoint("custom keyboard")
            val custom=CapabilityDefinition(id="$id.input",name="输入间距",parameters=listOf(ParameterField("content","内容")),script=ScriptNode(source="true"))
            repo.publishCapability(custom)
            repo.capability(CapabilityRef(custom.id,1))
            val customFragment=NodeFragment(CapabilityKind.ACTION,node=ScriptNode(component=CapabilityRef(custom.id,1,mapOf("content" to JsonPrimitive("")))))
            open(customFragment)
            waitFor("Reference input missing"){find("reference_input_内容")!=null}
            fun showKeyboard() {
                waitFor("Reference input missing after appearance change"){find("reference_input_内容")!=null}
                ui{check(find("reference_input_内容")!!.node.config[SemanticsActions.RequestFocus].action?.invoke()==true)}
                SystemClock.sleep(300)
                ui{val root=find("reference_input_内容")!!.root;(app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(root.findFocus(),0)}
                waitFor("IME did not open"){find("node_configuration_dialog")?.root?.let{ViewCompat.getRootWindowInsets(it)?.isVisible(WindowInsetsCompat.Type.ime())}==true}
                SystemClock.sleep(600)
            }
            showKeyboard()
            fun measure(label:String) {ui{
                val dialog=requireNotNull(find("node_configuration_dialog"));val button=requireNotNull(find("node_config_save"))
                val insets=requireNotNull(ViewCompat.getRootWindowInsets(dialog.root));val ime=insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                val location=IntArray(2);dialog.root.getLocationOnScreen(location)
                val density=app.resources.displayMetrics.density
                val windowBottom=dialog.root.height+location[1]
                val bottom=dialog.node.boundsInRoot.bottom+location[1]
                val outside=(windowBottom-ime-bottom)/density
                val inside=(dialog.node.boundsInRoot.bottom-button.node.boundsInRoot.bottom)/density
                geometry.put(JSONObject().put("case",label).put("outsideDp",outside).put("insideDp",inside).put("ime",ime)
                    .put("floatingImePossible",ime<dialog.root.height/4))
                File(dir,"geometry.json").writeText(geometry.toString(2))
                check(outside in 10f..14f){"Dialog/IME gap $outside dp"};check(inside in 22f..26f){"Button/dialog gap $inside dp"}
            }}
            measure("light_keyboard");capture("01-light-keyboard")
            ui{dark=true;large=true};SystemClock.sleep(650);showKeyboard();measure("dark_large_keyboard");capture("02-dark-large-keyboard")
            passed.put("keyboard_external_12dp_internal_24dp_light_dark_large")
            checkpoint("landscape")
            ui{dark=false;large=false;activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE}
            waitFor("Landscape activity missing"){activity!!.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE && find("reference_input_内容")!=null}
            SystemClock.sleep(650);showKeyboard();measure("landscape_keyboard");capture("02-landscape-keyboard")
            ui{activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT}
            waitFor("Portrait activity missing"){activity!!.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT && find("reference_input_内容")!=null}
            SystemClock.sleep(650);showKeyboard()
            passed.put("landscape_inset_geometry_floating_ime_on_device")
            checkpoint("reference tools")
            click("input_tools_内容");clickText("全局变量");click("reference_candidate_$globalName")
            waitFor("Global token not inserted"){current!!.value.node!!.component!!.arguments["content"]==JsonPrimitive("globalVarOf\$$globalName")}
            click("input_tools_内容");clickText("指令参数")
            waitFor("Own parameter missing"){find("reference_candidate_own_parameter")!=null}
            ui{check(find("reference_candidate_other_parameter")==null)}
            capture("03-current-command-parameters");click("reference_candidate_own_parameter")
            checkpoint("history back")
            click("input_tools_内容");click("input_history_back")
            waitFor("History back wrong"){current!!.value.node!!.component!!.arguments["content"]==JsonPrimitive("globalVarOf\$$globalName")}
            click("input_history_forward")
            waitFor("History forward wrong"){current!!.value.node!!.component!!.arguments["content"]==JsonPrimitive("globalVarOf\$${globalName}argOf\$own_parameter")}
            checkpoint("selection paste")
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);SystemClock.sleep(350)
            ui {
                val field=find("reference_input_内容")!!.node
                check(field.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("ABCD"))==true)
            }
            SystemClock.sleep(120)
            ui {
                check(find("reference_input_内容")!!.node.config[SemanticsActions.SetSelection].action?.invoke(1,3,false)==true)
                priorClip=clipboard.primaryClip;clipboardUsed=true
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Hukori owned input test","XY"))
            }
            click("input_tools_内容");click("input_paste")
            waitFor("Paste did not replace selection"){current!!.value.node!!.component!!.arguments["content"]==JsonPrimitive("AXYD")}
            click("input_tools_内容");click("input_history_back")
            waitFor("Paste undo failed"){current!!.value.node!!.component!!.arguments["content"]==JsonPrimitive("ABCD")}
            ui{check(find("reference_input_内容")!!.node.config[SemanticsProperties.TextSelectionRange]==androidx.compose.ui.text.TextRange(1,3))}
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);SystemClock.sleep(300)
            checkpoint("cancel with restored selection")
            click("node_config_cancel");passed.put("reference_insertion_current_scope_and_input_history")
            ui{integrated=true}
            waitFor("Command page missing"){find("command_node_list")!=null}
            fun reveal(tag:String){repeat(16){var shown=false;ui{shown=find(tag)!=null};if(shown)return;ui{find("command_node_list")?.node?.config?.getOrNull(SemanticsActions.ScrollBy)?.action?.invoke(0f,450f)};SystemClock.sleep(100)};error("Cannot reveal $tag")}
            reveal("add_node_ACTION");click("add_node_ACTION")
            waitFor("Picker missing"){find("picker_search")!=null}
            fun revealPicker(tag:String){repeat(20){var shown=false;ui{shown=find(tag)!=null};if(shown)return;ui{find("capability_picker")?.node?.config?.getOrNull(SemanticsActions.ScrollBy)?.action?.invoke(0f,500f)};SystemClock.sleep(100)};error("Cannot reveal $tag")}
            revealPicker("picker_select_variable-group:global");click("picker_select_variable-group:global")
            waitFor("Operation grid missing"){find("variable_operations")!=null};capture("04-variable-grid")
            click("picker_select_builtin.variable.global.names")
            waitFor("Operation page missing"){find("node_config_save")!=null};click("node_config_save")
            waitFor("Save did not return to command"){find("command_node_list")!=null}
            ui{check(find("variable_operations")==null);check(find("picker_search")==null)}
            check(parent.working.value.actions.count{it.provider=="variable.global.names"}==1)
            passed.put("variable_grid_save_returns_directly_to_command_once")
            val report=JSONObject().put("passed",passed).put("catalog",catalog).put("geometry",geometry).put("status","passed")
            File(dir,"result.json").writeText(report.toString(2))
            runner.finish(Activity.RESULT_OK,Bundle().apply{putString("stream","HUKORI_INPUT_UI passed=${passed.length()} catalog=${catalog.length()} dir=$dir\n")})
        } catch(e:Throwable) {
            File(dir,"result.json").writeText(JSONObject().put("passed",passed).put("catalog",catalog).put("geometry",geometry).put("status","failed").put("error",android.util.Log.getStackTraceString(e)).toString(2))
            capture("failure")
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply{putString("stream",android.util.Log.getStackTraceString(e)+"\n$dir")})
        } finally {ui{
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
            app.unregisterActivityLifecycleCallbacks(lifecycle)
            if(clipboardUsed && clipboard.primaryClip?.description?.label=="Hukori owned input test") {
                priorClip?.let(clipboard::setPrimaryClip) ?: if(android.os.Build.VERSION.SDK_INT>=28) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(android.content.ClipData.newPlainText("",""))
            }
            activity?.finish()
        }}
    }
}
