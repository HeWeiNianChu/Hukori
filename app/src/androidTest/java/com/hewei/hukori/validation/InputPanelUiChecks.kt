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
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.hewei.hukori.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import top.yukonga.miuix.kmp.basic.Scaffold

/** Controlled metadata latency in an isolated UID; no system actions or production data. */
object InputPanelUiChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        val app=runner.targetContext.applicationContext as HukoriApplication
        check(app.packageName in setOf("com.hewei.hukori.keys.editorcheck","com.hewei.hukori.uiinput.editorcheck","com.hewei.hukori.uicorrection.editorcheck","com.hewei.hukori.disclosure.editorcheck","com.hewei.hukori.scenemotion.editorcheck"))
        val dir=File(app.getExternalFilesDir(null),"input-panel-${System.currentTimeMillis()}").apply{mkdirs()}
        val checks=JSONArray(); val samples=JSONArray()
        var activity:MainActivity?=null
        var render:(()->Unit)?=null
        val lifecycle=object:android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(next:Activity) { if(next is MainActivity && next!==activity) { activity=next;render?.invoke() } }
            override fun onActivityCreated(a:Activity,b:Bundle?){}
            override fun onActivityStarted(a:Activity){}
            override fun onActivityPaused(a:Activity){}
            override fun onActivityStopped(a:Activity){}
            override fun onActivitySaveInstanceState(a:Activity,b:Bundle){}
            override fun onActivityDestroyed(a:Activity){}
        }
        val oldHandler=Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _,error ->
            File(dir,"uncaught.txt").writeText(android.util.Log.getStackTraceString(error))
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply{putString("stream","HUKORI_INPUT_PANEL uncaught $dir")})
            Runtime.getRuntime().halt(2)
        }
        fun ui(block:()->Unit) { var error:Throwable?=null;runner.runOnMainSync{try{block()}catch(e:Throwable){error=e}};error?.let{throw it} }
        data class Located(val root:View,val node:SemanticsNode)
        fun nodes():List<Located> {
            fun owner(view:View):SemanticsOwner? {
                if(view.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView")return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is android.view.ViewGroup)repeat(view.childCount){owner(view.getChildAt(it))?.let{return it}}
                return null
            }
            return android.view.inspector.WindowInspector.getGlobalWindowViews().filter{it.isShown}.flatMap{root ->
                owner(root)?.getAllSemanticsNodes(mergingEnabled=false).orEmpty().filter { node ->
                    generateSequence(node.parent){it.parent}.none{it.config.isClearingSemantics}
                }.map{Located(root,it)}
            }
        }
        fun find(tag:String)=nodes().lastOrNull{it.node.config.getOrElse(SemanticsProperties.TestTag){""}==tag}
        fun waitFor(message:String, condition:()->Boolean) {
            val deadline=SystemClock.uptimeMillis()+12000
            while(true){var ready=false;ui{ready=condition()};if(ready)return;check(SystemClock.uptimeMillis()<deadline){message};SystemClock.sleep(30)}
        }
        fun click(tag:String) { waitFor("Missing enabled $tag"){find(tag)?.node?.config?.contains(SemanticsActions.OnClick)==true};ui{check(find(tag)!!.node.config[SemanticsActions.OnClick].action?.invoke()==true)} }
        fun retiredClick(callback:(()->Boolean)?) {
            try {callback?.invoke()}
            catch(detached:IllegalStateException) {
                // Compose's public OnClick first reads the node's click-sound local.
                // A disposed node rejects there, before the application callback runs.
                check(detached.message=="Cannot read CompositionLocal because the Modifier node is not currently attached.")
            }
        }
        fun capture(name:String) { runner.uiAutomation.takeScreenshot()?.let { image ->
            File(dir,"$name.png").outputStream().use{image.compress(Bitmap.CompressFormat.PNG,100,it)};image.recycle()
        } }
        fun texts()=nodes().flatMap{it.node.config.getOrElse(SemanticsProperties.Text){emptyList()}.map{t->t.text}}
        fun descriptionText():String {
            val description=nodes().single{it.node.config.getOrElse(DescriptionBlock){false}}
            return nodes().filter{it.root==description.root && generateSequence(it.node){node->node.parent}.any{node->node.id==description.node.id}}
                .flatMap{it.node.config.getOrElse(SemanticsProperties.Text){emptyList()}.map{t->t.text}}.joinToString("\n")
        }
        var scene by mutableStateOf("ime")
        var theme by mutableStateOf(HukoriThemeMode.LIGHT)
        var fontScale by mutableFloatStateOf(1f)
        var panel by mutableStateOf("tools")
        var visible by mutableStateOf(true)
        var narrow by mutableStateOf(false)
        var selected by mutableStateOf("")
        val reads=AtomicInteger()
        var delayMs=0L;var fail=false;var empty=false
        fun newCatalog()=InputVariableCatalog { owner ->
            reads.incrementAndGet();Thread.sleep(delayMs)
            check(!fail){"测试读取失败"}
            if(empty) emptyMap() else (0 until 40).associate { "${if(owner.isEmpty())"global" else "param"}_$it" to VariableValue("value") }
        }
        var catalog by mutableStateOf(newCatalog())
        fun sample(name:String, resize:Boolean=true, action:()->Unit) {
            val heights=mutableListOf<Float>()
            val searchTops=mutableListOf<Float>()
            val callback=object:android.view.Choreographer.FrameCallback {
                override fun doFrame(time:Long) {
                    heights+=find("reference_panel_content")?.node?.boundsInRoot?.height ?: 0f
                    find("reference_candidate_search")?.node?.boundsInWindow?.top?.let{searchTops+=it}
                    android.view.Choreographer.getInstance().postFrameCallback(this)
                }
            }
            ui{android.view.Choreographer.getInstance().postFrameCallback(callback)}
            try {action();SystemClock.sleep(900)} finally {ui{android.view.Choreographer.getInstance().removeFrameCallback(callback)}}
            val nonzero=heights.filter{it>0f};val min=nonzero.minOrNull()?:0f;val max=nonzero.maxOrNull()?:0f
            if(resize)check(max-min>10 && nonzero.filter{it>min+1 && it<max-1}.distinct().size>=2){"No smooth size transition $name: $heights"}
            else {
                check(max-min<2){"Candidate phase resized the panel $name: $heights"}
                check(searchTops.isNotEmpty() && searchTops.max()-searchTops.min()<2){"Candidate phase moved search $name: $searchTops"}
            }
            samples.put(JSONObject().put("case",name).put("heights",JSONArray(heights)).put("searchTops",JSONArray(searchTops)))
        }
        try {
            val vm=HukoriViewModel(app)
            val rule=RuleDefinition(id="panel-owned",name="面板验证",hook=null,automatic=true,
                triggers=listOf(TriggerInstance(spec=TriggerSpec(provider=DeviceTriggers.IME))),
                commandParameters=mapOf("own_parameter" to VariableValue("P")))
            activity=runner.startActivitySync(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            render = {
                activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                activity!!.setContent {
                    val density=LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(density.density,fontScale)) {
                        HukoriAppTheme(theme) { Scaffold {
                            val editor=ReferenceEditorScope(vm,rule,"panel-node",CapabilityKind.ACTION,true,rememberSaveableStateHolder())
                            when(scene) {
                                "ime" -> FormDialog(true,title="输入法可见性") { DeviceTriggerFields(TriggerSpec(provider=DeviceTriggers.IME)) {} }
                                "bluetooth" -> Column { StateTriggerFields(TriggerSpec(provider=StateTriggers.BLUETOOTH_CONNECTION)) {} }
                                "overlay" -> FormOverlayDialog(true,title="能力说明") { HintText("同一行为的说明放在一个容器内。") }
                                else -> FormDialog(visible,modifier=Modifier.then(if(narrow)Modifier.width(240.dp).heightIn(max=400.dp)else Modifier).semantics{testTag="panel_dialog"},onDismissRequest={visible=false}) {
                                    // Android Dialog supplies a platform density; apply test font scaling inside its window.
                                    val windowDensity=LocalDensity.current
                                    CompositionLocalProvider(LocalDensity provides Density(windowDensity.density,fontScale)) {
                                        ReferenceToolsContent(editor,panel,visible,select={panel=it},dismiss={visible=false},canUndo=false,canRedo=false,
                                            undo={},redo={},paste={},insert={selected=it;visible=false},catalog=catalog)
                                    }
                                }
                            }
                        } }
                    }
                }
            }
            ui{render!!.invoke();app.registerActivityLifecycleCallbacks(lifecycle)}
            waitFor("Test screen is not interactive"){(app.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager).isInteractive}
            waitFor("Portrait test activity missing"){activity!!.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT}
            for(mode in listOf(HukoriThemeMode.LIGHT,HukoriThemeMode.DARK,HukoriThemeMode.MONET_LIGHT,HukoriThemeMode.MONET_DARK)) {
                ui{theme=mode;scene="ime"}
                waitFor("Description missing"){nodes().count{it.node.config.getOrElse(DescriptionBlock){false}}==1}
                SystemClock.sleep(650)
                var x=0;var y=0;var outsideY=0
                ui{
                    val description=nodes().single{it.node.config.getOrElse(DescriptionBlock){false}}
                    val pos=IntArray(2);description.root.getLocationOnScreen(pos)
                    x=(description.node.boundsInRoot.left+pos[0]+8*app.resources.displayMetrics.density).toInt()
                    y=(description.node.boundsInRoot.center.y+pos[1]).toInt()
                    outsideY=(description.node.boundsInRoot.top+pos[1]-8*app.resources.displayMetrics.density).toInt()
                    val text=descriptionText()
                    check(text.contains("以系统确认")&&text.contains("首次启用")){"IME paragraphs must share one description container: $text"}
                }
                val bitmap=checkNotNull(runner.uiAutomation.takeScreenshot())
                check(bitmap.getPixel(x,y)!=bitmap.getPixel(x,outsideY)){"Invisible $mode description background"}
                bitmap.recycle();capture("description-$mode")
                ui{scene="overlay"};SystemClock.sleep(500)
                ui{check(nodes().count{it.node.config.getOrElse(DescriptionBlock){false}}==1)}
                capture("overlay-$mode")
            }
            checks.put("description_window_overlay_light_dark_monet_and_merged_ime")
            ui{scene="bluetooth"};SystemClock.sleep(400)
            ui{val text=descriptionText();check(text.contains("任意设备")&&text.contains("首次启用")){"Bluetooth paragraphs must share one description container: $text"}}
            checks.put("bluetooth_one_description_group")
            ui{scene="tools";theme=HukoriThemeMode.LIGHT};waitFor("Tools missing"){find("input_globals")!=null};SystemClock.sleep(650);capture("tools-home")
            var staleHomeClose:(()->Boolean)?=null
            ui{staleHomeClose=find("reference_tools_close")!!.node.config[SemanticsActions.OnClick].action}
            delayMs=2500
            sample("home_to_loading"){click("input_globals")}
            waitFor("Spinner missing"){find("reference_loading_spinner")!=null}
            ui {
                retiredClick(staleHomeClose)
                check(visible && panel=="globals"){"Departing home callback closed the current panel"}
                val spinner=find("reference_loading_spinner")!!.node.boundsInRoot.center
                val area=find("reference_candidate_area")!!.node.boundsInRoot.center
                check(kotlin.math.abs(spinner.x-area.x)<2 && kotlin.math.abs(spinner.y-area.y)<2){"Spinner not centered"}
            }
            capture("loading-centered")
            sample("loading_to_results",resize=false) {waitFor("Rows missing"){find("reference_candidate_global_0")!=null}}
            check(reads.get()==1){"Animation duplicated read: ${reads.get()}"}
            capture("global-results")
            var staleCandidate:(()->Boolean)?=null
            var staleSearch:((AnnotatedString)->Boolean)?=null
            var staleResultClose:(()->Boolean)?=null
            ui{
                staleCandidate=find("reference_candidate_global_0")!!.node.config[SemanticsActions.OnClick].action
                staleSearch=find("reference_candidate_search")!!.node.config[SemanticsActions.SetText].action
                staleResultClose=find("reference_tools_close")!!.node.config[SemanticsActions.OnClick].action
            }
            sample("results_to_home"){click("reference_tools_back")}
            ui{
                retiredClick(staleCandidate);staleSearch?.invoke(AnnotatedString("no-such-name"));retiredClick(staleResultClose)
                check(visible && panel=="tools" && selected.isEmpty()){"Disposed results still accepted input"}
            }
            checks.put("centered_delayed_spinner_stable_loading_results_and_bidirectional_size_motion")
            delayMs=0
            click("input_globals");waitFor("Cached rows missing"){find("reference_candidate_global_0")!=null}
            ui{check(find("reference_loading_spinner")==null)}
            SystemClock.sleep(650) // Measure the settled panel, not clipped semantics during its entry.
            val beforeReads=reads.get();var beforeHeight=0f
            ui{beforeHeight=find("reference_candidate_area")!!.node.boundsInRoot.height;check(find("reference_candidate_search")!!.node.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("no-such-name"))==true)}
            waitFor("Search empty state missing"){texts().contains("没有匹配项")}
            ui{check(kotlin.math.abs(find("reference_candidate_area")!!.node.boundsInRoot.height-beforeHeight)<2){"Search resized area: $beforeHeight -> ${find("reference_candidate_area")!!.node.boundsInRoot.height}"}}
            check(reads.get()==beforeReads){"Typing caused metadata read"}
            checks.put("cached_content_no_spinner_search_stable_height_no_reads")
            checks.put("departing_and_disposed_panel_callbacks_rejected")
            click("reference_tools_back");waitFor("Tools missing"){find("input_parameters")!=null}
            click("input_parameters");waitFor("Parameters missing"){find("reference_candidate_own_parameter")!=null}
            ui{check(find("reference_candidate_global_0")==null)}
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            waitFor("System back did not return home"){find("input_context")!=null}
            click("input_context");SystemClock.sleep(500)
            ui{check(find("reference_loading_spinner")==null)}
            checks.put("current_parameters_context_and_system_back")
            click("reference_tools_back");waitFor("Home missing"){find("input_globals")!=null}
            fail=true;ui{catalog=newCatalog()};click("input_globals");waitFor("Retry missing"){find("reference_retry")!=null}
            fail=false;empty=true;click("reference_retry");waitFor("Empty result missing"){texts().contains("暂无可用条目")}
            checks.put("failure_retry_and_empty_results")
            click("reference_tools_back");waitFor("Home missing"){find("input_globals")!=null}
            empty=false;delayMs=900;ui{catalog=newCatalog()};click("input_globals")
            waitFor("Back missing"){find("reference_tools_back")!=null};click("reference_tools_back")
            SystemClock.sleep(1100);ui{check(find("input_globals")!=null);check(find("reference_candidate_global_0")==null)}
            checks.put("late_result_cannot_replace_home")
            delayMs=1800;ui{catalog=newCatalog()};click("input_globals")
            waitFor("Slow search spinner missing"){find("reference_loading_spinner")!=null}
            ui {
                val search=find("reference_candidate_search")!!.node
                check(search.config[SemanticsActions.RequestFocus].action?.invoke()==true)
                check(search.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("global_0"))==true)
            }
            waitFor("Search focus missing"){find("reference_candidate_search")?.node?.config?.getOrElse(SemanticsProperties.Focused){false}==true}
            waitFor("Filtered loaded row missing"){find("reference_candidate_global_0")!=null}
            SystemClock.sleep(650)
            ui{check(find("reference_candidate_search")!!.node.config.getOrElse(SemanticsProperties.Focused){false}){"Loading completion lost search focus"}}
            checks.put("loading_completion_preserves_search_and_focus")
            click("reference_tools_back");waitFor("Home missing"){find("input_globals")!=null}
            ui{fontScale=1.4f;theme=HukoriThemeMode.MONET_DARK};SystemClock.sleep(700);capture("tools-large-monet-dark")
            click("input_parameters");waitFor("Own parameter missing"){find("reference_candidate_own_parameter")!=null}
            capture("parameters-large-monet-dark");click("reference_candidate_own_parameter")
            waitFor("Insertion missing"){selected=="argOf$"+"own_parameter" && !visible}
            checks.put("large_font_layout_and_parameter_selection")
            SystemClock.sleep(700)
            ui{visible=true;panel="tools";narrow=true}
            waitFor("Narrow tools missing"){find("reference_tools_grid")!=null};SystemClock.sleep(650)
            ui{
                val grid=find("reference_tools_grid")!!.node
                check(grid.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()>0f){"Narrow panel never required scrolling"}
                check(grid.config[SemanticsActions.ScrollBy].action?.invoke(0f,2000f)==true)
            }
            SystemClock.sleep(400)
            ui {
                val item=find("input_context")!!.node.boundsInRoot
                val area=find("reference_tools_grid")!!.node.boundsInRoot
                check(item.height>40 && item.bottom<=area.bottom+1){"Narrow panel clipped last tool"}
            }
            capture("tools-narrow-large-scroll");click("input_context")
            waitFor("Narrow context navigation failed"){find("reference_tools_back")!=null}
            checks.put("narrow_large_tools_scroll_and_remain_accessible")
            File(dir,"result.json").writeText(JSONObject().put("status","passed").put("checks",checks).put("samples",samples).toString(2))
            runner.finish(Activity.RESULT_OK,Bundle().apply{putString("stream","HUKORI_INPUT_PANEL passed=${checks.length()} dir=$dir")})
        } catch(error:Throwable) {
            File(dir,"result.json").writeText(JSONObject().put("status","failed").put("checks",checks).put("samples",samples).put("error",android.util.Log.getStackTraceString(error)).toString(2))
            capture("failure");runner.finish(Activity.RESULT_CANCELED,Bundle().apply{putString("stream",android.util.Log.getStackTraceString(error)+"\ndir=$dir")})
        } finally {ui{Thread.setDefaultUncaughtExceptionHandler(oldHandler);app.unregisterActivityLifecycleCallbacks(lifecycle);activity?.finish()}}
    }
}
