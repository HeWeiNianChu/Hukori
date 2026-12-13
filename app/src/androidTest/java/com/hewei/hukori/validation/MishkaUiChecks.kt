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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.hewei.hukori.*
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.nav.core.*

/** Isolated UI only: no framework binding, real capability execution, global settings or user data. */
object MishkaUiChecks {
    @JvmStatic fun run(runner:Instrumentation,quick:Boolean=false) {
        check(runner.targetContext.packageName in setOf("com.hewei.hukori.mishka.editorcheck","com.hewei.hukori.completion.editorcheck","com.hewei.hukori.unification.editorcheck","com.hewei.hukori.uicorrection.editorcheck"))
        val app=runner.targetContext.applicationContext as HukoriApplication
        val repo=app.repository
        val dir=File(app.getExternalFilesDir(null),"mishka-ui-${System.currentTimeMillis()}").apply{mkdirs()}
        fun note(s:String){File(dir,"progress.txt").appendText("$s\n")}
        val previous=Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _,e ->
            File(dir,"uncaught.txt").writeText(android.util.Log.getStackTraceString(e))
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply{putString("stream","HUKORI_MISHKA_UI uncaught=1 dir=$dir\n")})
            Runtime.getRuntime().halt(2)
        }
        val catalog=JSONArray();val checks=JSONArray();val geometry=JSONArray()
        var activity:MainActivity?=null
        var current by mutableStateOf<NodeEditSession?>(null)
        var mode by mutableStateOf("node")
        var orderRoute by mutableStateOf<Route.NodeCollection?>(null)
        var theme by mutableStateOf("LIGHT")
        var large by mutableStateOf(false)
        var text by mutableStateOf("123")
        var context by mutableStateOf(NodeFragment(CapabilityKind.ACTION,node=ScriptNode(language=Language.SHELL)))
        var orderResult:List<String>?=null
        var orderRows by mutableStateOf(listOf(ManagedRow("a","显示对话框",""),ManagedRow("b","写入全局变量",""),ManagedRow("c","JavaScript","")))
        var render:(()->Unit)?=null
        val life=object:android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a:Activity){if(a is MainActivity && a!==activity){activity=a;render?.invoke()}}
            override fun onActivityCreated(a:Activity,b:Bundle?){};override fun onActivityStarted(a:Activity){};override fun onActivityPaused(a:Activity){}
            override fun onActivityStopped(a:Activity){};override fun onActivitySaveInstanceState(a:Activity,b:Bundle){};override fun onActivityDestroyed(a:Activity){}
        }
        fun ui(block:()->Unit){var e:Throwable?=null;runner.runOnMainSync{try{block()}catch(t:Throwable){e=t}};e?.let{throw it}}
        data class Located(val root:View,val node:SemanticsNode)
        fun nodes():List<Located> {
            fun owner(v:View):SemanticsOwner? {
                if(v.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView")return v.javaClass.getMethod("getSemanticsOwner").invoke(v) as SemanticsOwner
                if(v is android.view.ViewGroup)repeat(v.childCount){owner(v.getChildAt(it))?.let{return it}}
                return null
            }
            val roots=(if(android.os.Build.VERSION.SDK_INT>=29)android.view.inspector.WindowInspector.getGlobalWindowViews()else listOf(activity!!.window.decorView)).filter{it.isShown}
            return roots.flatMap{r->owner(r)?.getAllSemanticsNodes(mergingEnabled=false).orEmpty().filter{n->generateSequence(n.parent){it.parent}.none{it.config.isClearingSemantics}}.map{Located(r,it)}}
        }
        fun find(tag:String)=nodes().lastOrNull{it.node.config.getOrElse(SemanticsProperties.TestTag){""}==tag}
        fun texts()=nodes().flatMap{it.node.config.getOrElse(SemanticsProperties.Text){emptyList()}.map{t->t.text}}
        fun waitFor(message:String,condition:()->Boolean){val end=SystemClock.uptimeMillis()+12000;while(true){var ok=false;ui{ok=condition()};if(ok)return;check(SystemClock.uptimeMillis()<end){message};SystemClock.sleep(60)}}
        fun click(tag:String){
            fun target():SemanticsNode? {
                fun descendants(n:SemanticsNode):List<SemanticsNode> = listOf(n)+n.children.flatMap(::descendants)
                val n=find(tag)?.node ?: return null
                return descendants(n).firstOrNull{it.config.contains(SemanticsActions.OnClick)} ?: generateSequence(n.parent){it.parent}.firstOrNull{it.config.contains(SemanticsActions.OnClick)}
            }
            waitFor("Missing $tag"){target()!=null};ui{check(target()!!.config[SemanticsActions.OnClick].action?.invoke()==true)};SystemClock.sleep(350)
        }
        fun clickText(value:String){waitFor("Missing text $value"){value in texts()};ui{val n=nodes().last{it.node.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{t->t.text==value}}.node;check(generateSequence(n){it.parent}.first{it.config.contains(SemanticsActions.OnClick)}.config[SemanticsActions.OnClick].action?.invoke()==true)};SystemClock.sleep(160)}
        fun capture(name:String){SystemClock.sleep(650);runner.uiAutomation.takeScreenshot()?.let{b->File(dir,"$name.png").outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)};b.recycle()}}
        try {
            val id="mishka-owned-${UUID.randomUUID()}"
            val rule=RuleDefinition(id=id,name="Mishka 界面验证",hook=null,automatic=true,actions=emptyList())
            repo.save(rule);val parent=repo.edits.open(id,rule,true);runBlocking{parent.declineRecovery()}
            val vm=HukoriViewModel(app)
            activity=runner.startActivitySync(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            render={activity!!.setContent {
                val density=LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density,if(large)1.4f else 1f)) {
                    HukoriAppTheme(parseThemeModeOrDefault(theme)) {
                        val stack=rememberNavBackStack<Route>(Route.Editor(id,false))
                        NavDisplay(stack,onBack={}){entry<Route.Editor>{Scaffold {
                            when(mode){
                                "node" -> current?.let{edit->key(edit.key){if(nodePresentation(edit.value,edit.value.component?.let(repo::cachedCapability))==NodePresentation.PAGE)NodeConfigurationPage(vm,edit,{current=null},{current=null},{next->if(next is Route.NodeCollection){orderRoute=next;mode="dialogOrder"}})else NodeConfigurationSheet(vm,edit){current=null}}}
                                "inputs" -> {
                                    val measurer=androidx.compose.ui.text.rememberTextMeasurer()
                                    val base=hcInputTextStyle()
                                    LaunchedEffect(theme,large) {
                                        val samples=JSONArray()
                                        for(align in listOf(androidx.compose.ui.text.style.LineHeightStyle.Alignment.Top,androidx.compose.ui.text.style.LineHeightStyle.Alignment.Center,androidx.compose.ui.text.style.LineHeightStyle.Alignment.Proportional,androidx.compose.ui.text.style.LineHeightStyle.Alignment.Bottom))for(v in listOf("123","中文","English","1中A","123\n456","中文\n测试")) {
                                            val r=measurer.measure(v,base.copy(lineHeightStyle=androidx.compose.ui.text.style.LineHeightStyle(align,androidx.compose.ui.text.style.LineHeightStyle.Trim.None,androidx.compose.ui.text.style.LineHeightStyle.Mode.Fixed)))
                                            samples.put(JSONObject().put("alignment",align.toString()).put("text",v).put("height",r.size.height).put("baseline",r.firstBaseline))
                                        }
                                        File(dir,"metrics-$theme-$large.json").writeText(samples.toString(2))
                                    }
                                    Column(Modifier.fillMaxSize().padding(top=100.dp,start=12.dp,end=12.dp)) {
                                    HukoriTextField(text,{text=it},Modifier.fillMaxWidth().testTag("mixed_single"),label="输入")
                                    Spacer(Modifier.height(12.dp))
                                    HukoriTextField(text,{text=it},Modifier.fillMaxWidth().testTag("mixed_multi"),label="多行",singleLine=false)
                                    FormSection("动画测试",false){Text("第一段说明");Text("第二段说明")}
                                    Text("下方固定项",Modifier.testTag("reveal_anchor"))
                                }}
                                "context" -> NodeContextSheet(vm,context,null,true,{context=it},{mode="inputs"})
                                "order" -> key(orderRows.map{it.id}) {
                                    var order by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(orderRows.map{it.id}) }
                                    CollectionListPage("动作","动作",order.map{id->orderRows.first{it.id==id}},
                                        {mode="inputs"},{orderResult=order},add={},canAdd=false,rename={},edit={},copy={},
                                        delete={order=order-it},reorder={order=it})
                                }
                                "dialogOrder" -> orderRoute?.let{NodeCollectionPage(vm,it,{mode="node"},{next->if(next is Route.NodeCollection)orderRoute=next})}
                                "globalOpsNarrow" -> Box(Modifier.width(280.dp)){CapabilityPickerPage(vm,Route.Capabilities(CapabilityKind.ACTION,id,InsertionTarget(CapabilityKind.ACTION),"global"),{}, {})}
                                "globalOps" -> CapabilityPickerPage(vm,Route.Capabilities(CapabilityKind.ACTION,id,InsertionTarget(CapabilityKind.ACTION),"global"),{}, {})
                                "parameterOps" -> CapabilityPickerPage(vm,Route.Capabilities(CapabilityKind.ACTION,id,InsertionTarget(CapabilityKind.ACTION),"command"),{}, {})
                                "hook" -> HookPage(vm,{}, {})
                                "library" -> CapabilityCatalogPage(vm,Route.Capabilities(),{}, {})
                                "engines" -> EnginePage(vm,{})
                                "theme" -> ThemeSettingsScreen(AppearancePreferences(themeMode=theme),{}, {})
                            }
                        }}}
                    }
                }
            }}
            ui{render!!.invoke();app.registerActivityLifecycleCallbacks(life)}
            fun open(fragment:NodeFragment):NodeEditSession {
                current?.let{runBlocking{it.discard()}}
                note("open ${fragment.title}")
                val edit=repo.edits.beginNode(id,fragment,InsertionTarget(fragment.kind))
                ui{mode="node";current=edit}
                waitFor("Form missing ${fragment.title}"){find("node_config_save")!=null && find("node_editor_${edit.key}")!=null}
                return edit
            }
            for(d in if(quick)emptyList() else BuiltinCapabilities.definitions.filter{it.script?.provider?.isNotEmpty()!=false}) {
                val f=if(d.kind==CapabilityKind.TRIGGER)NodeFragment(d.kind,trigger=TriggerInstance(spec=d.trigger!!))else NodeFragment(d.kind,node=d.script!!)
                val edit=open(f);SystemClock.sleep(100)
                ui{check(texts().none{it in setOf("展开","收起","手动输入")})}
                catalog.put(JSONObject().put("id",d.id).put("presentation",nodePresentation(f,null).name))
                runBlocking{edit.discard()};ui{current=null}
            }
            if(!quick)checks.put("native_catalog_render")
            for(kind in DialogKind.entries){open(NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=DialogCapabilities.provider(kind))));capture("dialog-${kind.name.lowercase()}")}
            ui{current?.let{runBlocking{it.discard()}};current=null;mode="inputs"}
            for(t in listOf("LIGHT","DARK","MONET_LIGHT","MONET_DARK"))for(big in listOf(false,true)) {
                ui{theme=t;large=big};SystemClock.sleep(700)
                val bounds=mutableListOf<Pair<Float,Float>>()
                val baselines=mutableListOf<Float>()
                for(value in listOf("123","中文","English","1中A")) {
                    ui{text=value};SystemClock.sleep(100)
                    ui{
                        bounds+=find("mixed_single")!!.node.boundsInRoot.height to find("mixed_multi")!!.node.boundsInRoot.height
                        val layouts=mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                        val field=find("mixed_single")!!.node
                        field.config.getOrElseNullable(SemanticsActions.GetTextLayoutResult){null}?.action?.invoke(layouts)
                        layouts.firstOrNull()?.let{baselines+=it.firstBaseline}
                    }
                }
                check(bounds.map{it.first}.distinct().size==1 && bounds.map{it.second}.distinct().size==1 && (baselines.maxOrNull() ?: 0f)-(baselines.minOrNull() ?: 0f)<=1f){"CJK shift $t/$big $bounds baselines=$baselines"}
                geometry.put(JSONObject().put("theme",t).put("fontScale",if(big)1.4 else 1.0).put("inputHeights",bounds.toString()).put("baselines",JSONArray(baselines)))
                check(baselines.size==4){"Missing baseline semantics"}
                val multiline=mutableListOf<Pair<Float,Float>>()
                for(value in listOf("123\n456","中文\n测试","English\nText","1中\nA文")) {
                    ui{text=value};SystemClock.sleep(100)
                    ui {
                        val field=find("mixed_multi")!!.node
                        val layouts=mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                        check(field.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)==true)
                        multiline+=field.boundsInRoot.height to layouts.single().firstBaseline
                    }
                }
                check(multiline.distinct().size==1){"Multiline CJK shift $t/$big: $multiline"}
                geometry.put(JSONObject().put("multiline",multiline.toString()).put("theme",t).put("fontScale",if(big)1.4 else 1.0))
                capture("input-$t-$big")
            }
            checks.put("cjk_latin_numeric_stable_height_all_themes")
            ui{large=false;theme="LIGHT"}
            click("form_section_动画测试");SystemClock.sleep(700)
            val frames=mutableListOf<Float>()
            val cb=object:android.view.Choreographer.FrameCallback {override fun doFrame(t:Long){frames+=find("reveal_anchor")?.node?.boundsInRoot?.top ?: -1f;android.view.Choreographer.getInstance().postFrameCallback(this)}}
            ui{android.view.Choreographer.getInstance().postFrameCallback(cb)}
            click("form_section_动画测试");SystemClock.sleep(1000)
            ui{android.view.Choreographer.getInstance().removeFrameCallback(cb)}
            check(frames.takeLast(15).distinct().size==1){"Collapse shifted after settling: $frames"}
            val finalMovement=frames.zipWithNext().map{(a,b)->kotlin.math.abs(b-a)}.lastOrNull{it>0f} ?: 0f
            check(finalMovement<=4f){"Final collapse gap jumped $finalMovement px: $frames"}
            geometry.put(JSONObject().put("collapseAnchor",JSONArray(frames)));checks.put("collapse_settled_geometry")
            ui{mode="context"};click("edit_context_shellErr")
            ui{val edit=nodes().last{it.node.config.contains(SemanticsActions.SetText)};check(edit.node.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("stderrText"))==true)}
            clickText("确定");waitFor("Rename failed"){context.node!!.contextKeyOverrides["shellErr"]=="stderrText"}
            capture("context-renamed");checks.put("context_fixed_field_edit")
            ui{mode="order"};waitFor("Order missing"){find("collection_delete_b")!=null}
            click("collection_delete_b")
            var from=androidx.compose.ui.geometry.Offset.Zero;var to=androidx.compose.ui.geometry.Offset.Zero
            ui {
                fun point(tag:String):androidx.compose.ui.geometry.Offset {
                    val n=find(tag)!!;val offset=IntArray(2);n.root.getLocationOnScreen(offset)
                    return n.node.boundsInRoot.center+androidx.compose.ui.geometry.Offset(offset[0].toFloat(),offset[1].toFloat())
                }
                from=point("collection_drag_a");to=point("collection_drag_c")
            }
            val down=SystemClock.uptimeMillis()
            fun pointer(action:Int,x:Float,y:Float){val event=android.view.MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,y,0);event.source=android.view.InputDevice.SOURCE_TOUCHSCREEN;runner.sendPointerSync(event);event.recycle()}
            pointer(android.view.MotionEvent.ACTION_DOWN,from.x,from.y);SystemClock.sleep(650)
            for(i in 1..12){pointer(android.view.MotionEvent.ACTION_MOVE,from.x,from.y+(to.y-from.y)*i/12f);SystemClock.sleep(32)}
            pointer(android.view.MotionEvent.ACTION_UP,to.x,to.y);SystemClock.sleep(500)

            click("collection_save");check(orderResult==listOf("c","a")){"Unexpected order $orderResult"};capture("order-delete-reorder");checks.put("organizer_long_press_drag_delete_save");note("PASS organizer_long_press_drag_delete_save")
            ui{activity!!.recreate()};waitFor("Recreated order missing"){find("collection_delete_c")!=null};SystemClock.sleep(700)
            orderResult=null;click("collection_save");check(orderResult==listOf("c","a"));checks.put("organizer_rotation_preserves_draft")
            ui{orderRows=List(24){ManagedRow("edge-$it","动作 ${it+1}","")};orderResult=null}
            waitFor("Edge drag handle missing"){find("collection_drag_edge-0")!=null};SystemClock.sleep(600)
            ui {val n=find("collection_drag_edge-0")!!;from=n.node.boundsInRoot.center;to=from.copy(y=n.root.height-110f)}
            val edgeDown=SystemClock.uptimeMillis()
            fun edgePointer(action:Int,y:Float){val e=android.view.MotionEvent.obtain(edgeDown,SystemClock.uptimeMillis(),action,from.x,y,0);e.source=android.view.InputDevice.SOURCE_TOUCHSCREEN;runner.sendPointerSync(e);e.recycle()}
            edgePointer(android.view.MotionEvent.ACTION_DOWN,from.y);SystemClock.sleep(650)
            for(i in 1..20){edgePointer(android.view.MotionEvent.ACTION_MOVE,from.y+(to.y-from.y)*i/20f);SystemClock.sleep(25)}
            SystemClock.sleep(1200);edgePointer(android.view.MotionEvent.ACTION_UP,to.y);SystemClock.sleep(400)
            click("collection_save");check(orderResult!!.size==24 && orderResult!!.distinct().size==24 && orderResult!!.indexOf("edge-0")>5){"Edge drag failed $orderResult"}
            checks.put("organizer_edge_scroll_keeps_all_rows");note("PASS organizer_edge_scroll_keeps_all_rows")
            val inputSpec=DialogSpec(kind=DialogKind.INPUT,fields=listOf(DialogField("input1",label="第一项"),DialogField("input2",label="第二项")))
            val input=open(NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=DialogCapabilities.provider(DialogKind.INPUT),configuration=DialogCapabilities.config(inputSpec))))
            click("collection_link_fields");waitFor("Nested organizer missing"){find("collection_delete_field-0")!=null}
            click("collection_delete_field-0")
            check(DialogCapabilities.parse(input.value.node!!).fields.size==2)
            click("collection_save");waitFor("Nested order did not apply"){DialogCapabilities.parse(input.value.node!!).fields.map{it.key}==listOf("input2")}
            check(parent.working.value.actions.isEmpty());capture("dialog-organized-draft")
            runBlocking{input.discard()};ui{current=null;mode="inputs"};check(parent.working.value.actions.isEmpty())
            checks.put("dialog_order_confirm_then_parent_cancel")
            val selection=open(NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=ToastCapability.SHOW,configuration=mapOf("message" to kotlinx.serialization.json.JsonPrimitive("ABCD")))))
            waitFor("Reference field missing"){find("reference_input_文本")!=null}
            ui{check(find("reference_input_文本")!!.node.config[SemanticsActions.SetSelection].action?.invoke(1,3,false)==true)}
            click("input_tools_文本");clickText("上下文变量")
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);SystemClock.sleep(350)
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);SystemClock.sleep(450)
            click("node_config_cancel");waitFor("Selection draft not closed"){selection.closed}
            ui{check(parent.working.value.actions.isEmpty())};checks.put("reference_selection_cancel_does_not_publish")
            for(screen in listOf("hook","library","engines","theme","globalOps","parameterOps")){ui{mode=screen};capture(screen);if(screen=="library")ui{check(texts().none{it.contains("收藏")})}}
            ui{mode="globalOpsNarrow";large=true};capture("global-operations-narrow-large");ui{large=false}
            File(dir,"result.json").writeText(JSONObject().put("passed",checks).put("catalog",catalog).put("geometry",geometry).toString(2))
            runner.finish(Activity.RESULT_OK,Bundle().apply{putString("stream","HUKORI_MISHKA_UI passed=${checks.length()} catalog=${catalog.length()} dir=$dir\n")})
        } catch(e:Throwable) {
            File(dir,"failure.txt").writeText(android.util.Log.getStackTraceString(e));capture("failure")
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply{putString("stream","HUKORI_MISHKA_UI failed=1 dir=$dir ${e.message}\n")})
        } finally {ui{app.unregisterActivityLifecycleCallbacks(life);activity?.finish()};Thread.setDefaultUncaughtExceptionHandler(previous)}
    }
}
