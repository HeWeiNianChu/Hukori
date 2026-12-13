package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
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

/** Own application/command drafts. No system bridge, active automation rule or native input Hook. */
object KeyTriggerUiChecks {
    @JvmStatic fun run(runner:Instrumentation) {
        val app=runner.targetContext.applicationContext as HukoriApplication
        check(app.packageName=="com.hewei.hukori.keys.editorcheck")
        val repo=app.repository
        val directory=File(app.getExternalFilesDir(null),"keys-${System.currentTimeMillis()}").apply{mkdirs()}
        val passed=JSONArray();val geometry=JSONArray();val motion=JSONArray()
        var drawTick by mutableIntStateOf(0)
        var afterDraw:(()->Unit)?=null
        val triggers=KeyTriggers.ids.map{TriggerInstance(id="owned-${it.substringAfterLast('.')}",spec=KeyTriggers.write(TriggerSpec(it),KeyTriggers.defaults(it)))}
        val rule=RuleDefinition(id="keys-owned-${UUID.randomUUID()}",name="按键配置验证",hook=null,automatic=true,enabled=false,triggers=triggers,actions=emptyList())
        var activity:MainActivity?=null
        var parent:CommandEditSession?=null
        var large by mutableStateOf(false)
        var imeBottom=0
        var measuredFont=1f
        val vm=HukoriViewModel(app)
        var render:(()->Unit)?=null
        val lifecycle=object:android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(next:Activity){if(next is MainActivity && next!==activity){activity=next;render?.invoke()}}
            override fun onActivityCreated(a:Activity,b:Bundle?){}
            override fun onActivityStarted(a:Activity){}
            override fun onActivityPaused(a:Activity){}
            override fun onActivityStopped(a:Activity){}
            override fun onActivitySaveInstanceState(a:Activity,b:Bundle){}
            override fun onActivityDestroyed(a:Activity){}
        }
        fun ui(block:()->Unit){var failure:Throwable?=null;runner.runOnMainSync{try{block()}catch(t:Throwable){failure=t}};failure?.let{throw it}}
        fun nodes():List<SemanticsNode>{
            fun owner(view:android.view.View):SemanticsOwner?{
                if(view.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView")return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is android.view.ViewGroup)repeat(view.childCount){owner(view.getChildAt(it))?.let{return it}}
                return null
            }
            return android.view.inspector.WindowInspector.getGlobalWindowViews().filter{it.isShown}.onEach{it.keepScreenOn=true}.flatMap{owner(it)?.getAllSemanticsNodes(mergingEnabled=false).orEmpty()}
                .filter{n->generateSequence(n.parent){it.parent}.none{it.config.isClearingSemantics}}
        }
        fun tag(name:String)=nodes().lastOrNull{it.config.getOrElse(SemanticsProperties.TestTag){""}==name}
        fun text(value:String)=nodes().lastOrNull{it.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{a->a.text==value}}
        fun await(message:String,condition:()->Boolean){val end=SystemClock.uptimeMillis()+12000;while(true){var ok=false;ui{ok=condition()};if(ok)return;check(SystemClock.uptimeMillis()<end){message};SystemClock.sleep(60)}}
        fun setFont(next:Boolean) {
            if(large==next)return
            val previous=activity
            ui{large=next;activity!!.intent.putExtra("ownedKeysFontScale",if(next)1.4f else 1f);activity!!.recreate()}
            await("font-scaled activity restored"){
                activity!==previous && activity!!.hasWindowFocus() &&
                    activity!!.resources.configuration.fontScale==(if(next)1.4f else 1f) &&
                    tag("node_row_${triggers.first().id}")!=null
            }
        }
        fun clickable(node:SemanticsNode):SemanticsNode? = if(node.config.contains(SemanticsActions.OnClick))node else node.children.firstNotNullOfOrNull(::clickable)
        fun click(name:String){
            await("Missing clickable $name"){tag(name)?.let(::clickable)!=null}
            ui{check(clickable(tag(name)!!)!!.config[SemanticsActions.OnClick].action?.invoke()==true){"click rejected: $name"}}
            SystemClock.sleep(350)
        }
        fun clickText(value:String){await("Missing text $value"){text(value)!=null};ui{check(generateSequence(text(value)){it.parent}.first{it.config.contains(SemanticsActions.OnClick)}.config[SemanticsActions.OnClick].action?.invoke()==true)};SystemClock.sleep(350)}
        fun screenshot(name:String):Bitmap{SystemClock.sleep(650);return requireNotNull(runner.uiAutomation.takeScreenshot()).also{b->File(directory,"$name.png").outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)}}}
        fun capture(name:String){screenshot(name).recycle()}
        fun back(){runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);SystemClock.sleep(400)}
        var openedProvider=KeyTriggers.SINGLE
        fun discardNode(){
            if(openedProvider==KeyTriggers.SINGLE)click("node_config_cancel") else back()
            if(openedProvider!=KeyTriggers.SINGLE){
                await("discard prompt"){tag("node_discard_confirm")!=null}
                click("node_discard_confirm")
            }
            await("editor restored"){tag("node_config_save")==null && tag("node_row_${triggers.first().id}")!=null}
        }
        fun open(provider:String){openedProvider=provider;click("node_row_${triggers.first{it.spec.provider==provider}.id}");await("key node page"){tag("node_config_save")!=null}}
        fun unchanged(){check(parent!!.working.value.triggerInstances()==triggers);check(repo.getRule(rule.id)==rule)}
        fun pickerBounds(name:String){
            ui {
                val list=requireNotNull(tag("key_button_choices")).boundsInWindow
                val cancel=requireNotNull(tag("key_picker_cancel")).boundsInWindow
                check(list.height>0 && list.bottom<=cancel.top+1){"candidate list overlaps decision row: $list / $cancel"}
                check(cancel.height>0 && cancel.bottom<=activity!!.resources.displayMetrics.heightPixels-imeBottom+1){"cancel outside usable window"}
                val windowScales=android.view.inspector.WindowInspector.getGlobalWindowViews().filter{it.isShown}.map{it.context.resources.configuration.fontScale}
                check(windowScales.isNotEmpty() && windowScales.all{it==measuredFont}){"dialog did not inherit actual font scale: $windowScales / $measuredFont"}
                geometry.put(JSONObject().put("scene",name).put("list",list.toString()).put("cancel",cancel.toString()).put("ime",imeBottom).put("fontScale",measuredFont).put("windowFontScales",JSONArray(windowScales)))
            }
        }
        fun foldSection(opening:Boolean) {
            val title="form_section_时间与适用范围"
            fun height():Int {
                val heading=requireNotNull(tag(title))
                return requireNotNull(generateSequence(heading){it.parent}.firstOrNull{
                    it.config.getOrElse(FormContentKindKey){""}==FormContentKind.SECTION.name
                }).size.height
            }
            val samples=mutableListOf<Pair<Long,Int>>()
            val done=java.util.concurrent.CountDownLatch(1)
            var error:Throwable?=null;var time=0L;var sampled=-1L
            lateinit var frame:android.view.Choreographer.FrameCallback
            ui {
                samples+=0L to height()
                frame=android.view.Choreographer.FrameCallback { next ->
                    time=next;drawTick++;activity!!.window.decorView.invalidate()
                    if(done.count>0)android.view.Choreographer.getInstance().postFrameCallback(frame)
                }
                afterDraw={
                    if(time!=0L && time!=sampled && done.count>0) {
                        sampled=time
                        try {samples+=time to height()}catch(t:Throwable){error=t;done.countDown()}
                        if(samples.size>42 && time-samples[1].first>=900_000_000L)done.countDown()
                    }
                }
                android.view.Choreographer.getInstance().postFrameCallback(frame)
                check(tag(title)!!.config[SemanticsActions.OnClick].action!!.invoke())
            }
            try {check(done.await(15,java.util.concurrent.TimeUnit.SECONDS)){"no drawn fold frames"}}
            finally {ui{android.view.Choreographer.getInstance().removeFrameCallback(frame);afterDraw=null}}
            error?.let{throw it}
            val low=samples.minOf{it.second};val span=samples.maxOf{it.second}-low
            check(span>100*activity!!.resources.displayMetrics.density){"fold fixture is not a long form"}
            val middle=samples.drop(1).filter{(it.second-low).toDouble()/span in .1.. .9}
            val middleMs=(middle.last().first-middle.first().first)/1_000_000.0
            val firstChanged=samples.drop(1).first{it.second!=samples.first().second}.first
            motion.put(JSONObject().put("opening",opening).put("middleFrames",middle.size).put("middleMs",middleMs)
                .put("firstChangeMs",(firstChanged-samples[1].first)/1_000_000.0)
                .put("frames",JSONArray(samples.map{JSONObject().put("timeNs",it.first).put("height",it.second)})))
            check(middle.size>=7 && middleMs>=140){"fold visible interval too short: ${middle.size} frames / $middleMs ms"}
            check(if(opening)samples.last().second>samples.first().second else samples.last().second<samples.first().second)
            if(!opening)check(samples.last().second-low<=2){"fold did not settle closed"}
        }
        try {
            repo.save(rule);parent=repo.edits.open(rule.id,rule,true);runBlocking{parent!!.declineRecovery()}
            repo.runtime.value=EditorUiChecks.FakeRuntime(repo).apply{protocol=KeyTriggers.MIN_RUNTIME_VERSION}
            repo.previewAppearance{it.copy(themeMode="LIGHT")}
            activity=runner.startActivitySync(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            render={
                activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                activity!!.setTurnScreenOn(true);activity!!.setShowWhenLocked(true)
                activity!!.setContent{
                    val density=LocalDensity.current
                    val effective=Density(density.density,if(large)1.4f else 1f)
                    CompositionLocalProvider(LocalDensity provides effective){
                        val bottom=WindowInsets.ime.getBottom(effective)
                        SideEffect{imeBottom=bottom;measuredFont=effective.fontScale}
                        Box(Modifier.fillMaxSize().drawWithContent{drawTick;drawContent();afterDraw?.invoke()}) {
                            HukoriApp(vm,initialRoute=Route.Editor(rule.id,false))
                        }
                    }
                }
            }
            ui{app.registerActivityLifecycleCallbacks(lifecycle);render!!.invoke()}
            runner.sendKeyDownUpSync(KeyEvent.KEYCODE_WAKEUP)
            await("owned editor focused"){activity!!.hasWindowFocus()}
            await("owned editor"){tag("node_row_${triggers.first().id}")!=null}

            for(theme in listOf("LIGHT","DARK","MONET_LIGHT","MONET_DARK")){
                setFont(theme=="MONET_DARK");ui{repo.previewAppearance{it.copy(themeMode=theme)}}
                open(KeyTriggers.SINGLE);clickText("按键")
                await("button picker"){tag("key_button_choices")!=null};SystemClock.sleep(700)
                pickerBounds(theme);capture("01-$theme-picker")
                click("key_picker_cancel");discardNode();unchanged()
            }
            passed.put("four_themes_normal_and_effective_large_font_candidate_bounds")
            setFont(false);ui{repo.previewAppearance{it.copy(themeMode="LIGHT")}}
            for(provider in listOf(KeyTriggers.SINGLE,KeyTriggers.CHORD)){
                open(provider)
                for((gesture,label) in KeyTriggers.gestures){
                    clickText("触发手势");clickText(label)
                    if(gesture==KeyGesture.DOUBLE || gesture==KeyGesture.LONG){
                        clickText("时间与适用范围")
                        await("gesture time visible"){text(if(gesture==KeyGesture.DOUBLE)"双击间隔（毫秒）" else "长按时长（毫秒）")!=null}
                        capture("02-${provider.substringAfterLast('.')}-${gesture.name}")
                        clickText("时间与适用范围")
                    }
                }
                discardNode();unchanged()
            }
            passed.put("single_and_chord_all_five_gestures_cancel_parent_unchanged")

            open(KeyTriggers.CHORD)
            foldSection(true);capture("02-chord-expanded-motion");foldSection(false)
            back();await("editor after visual fold"){tag("node_row_${triggers.first().id}")!=null};unchanged()
            passed.put("actual_chord_form_open_close_drawn_frames_and_parent_unchanged")

            open(KeyTriggers.SINGLE);clickText("按键");clickText("输入 Android KeyCode")
            await("manual key input"){tag("key_picker_confirm")!=null && nodes().any{it.config.contains(SemanticsActions.SetText)}}
            var late:((AnnotatedString)->Boolean)?=null
            ui{val field=nodes().last{it.config.contains(SemanticsActions.SetText)};late=field.config[SemanticsActions.SetText].action;check(late?.invoke(AnnotatedString("66"))==true)
                field.config.getOrNull(SemanticsActions.SetSelection)?.action?.invoke(0,2,false)}
            click("key_picker_cancel");SystemClock.sleep(800);ui{late?.invoke(AnnotatedString("24"))}
            clickText("按键");clickText("输入 Android KeyCode")
            await("fresh picker preserved original key"){nodes().any{it.config.getOrNull(SemanticsProperties.EditableText)?.text=="25"}}
            ui{nodes().last{it.config.contains(SemanticsActions.SetText)}.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("66"))}
            click("key_picker_confirm");await("Enter selected"){text("Enter")!=null}
            discardNode();unchanged();passed.put("manual_picker_selection_cancel_late_callback_and_parent_discard")

            open(KeyTriggers.SEQUENCE);click("collection_link_steps")
            click("collection_edit_first");click("collection_link_steps/first/members")
            click("collection_edit_button-24");clickText("按键")
            click("key_choice_25");click("collection_item_save");click("collection_save");click("collection_item_save");click("collection_save")
            await("sequence node resumed"){tag("node_config_save")!=null};unchanged()
            capture("03-nested-confirmed-draft")
            discardNode();unchanged();passed.put("nested_member_and_step_confirmation_never_cross_parent_cancel")

            open(KeyTriggers.SINGLE);clickText("触发手势");clickText("双击");click("node_config_save")
            await("confirmed single double draft"){KeyTriggers.parse(parent!!.working.value.triggerInstances().first().spec).gesture==KeyGesture.DOUBLE}
            check(repo.getRule(rule.id)==rule);passed.put("explicit_node_confirm_updates_only_parent_draft")

            open(KeyTriggers.SINGLE);clickText("按键")
            await("picker ready for press"){tag("key_choice_24")!=null};SystemClock.sleep(800)
            var bounds=androidx.compose.ui.geometry.Rect.Zero
            ui{bounds=tag("key_choice_24")!!.boundsInWindow}
            val before=screenshot("04-row-before-press")
            val start=SystemClock.uptimeMillis()
            fun touch(action:Int){val event=MotionEvent.obtain(start,SystemClock.uptimeMillis(),action,bounds.center.x,bounds.center.y,0);try{runner.sendPointerSync(event)}finally{event.recycle()}}
            touch(MotionEvent.ACTION_DOWN)
            val during=screenshot("05-row-during-press")
            touch(MotionEvent.ACTION_CANCEL);capture("06-row-after-cancel")
            var changes=0
            for(y in bounds.top.toInt().coerceAtLeast(0) until bounds.bottom.toInt().coerceAtMost(before.height) step 3)
                for(x in bounds.left.toInt().coerceAtLeast(0) until bounds.right.toInt().coerceAtMost(before.width) step 3)
                    if(before.getPixel(x,y)!=during.getPixel(x,y))changes++
            before.recycle();during.recycle();check(changes>10){"no visible row press feedback"}
            await("canceled press keeps picker"){tag("key_button_choices")!=null};passed.put("actual_pointer_press_feedback_and_cancel_without_selection")
            click("key_picker_cancel");discardNode()

            setFont(true);open(KeyTriggers.SINGLE);clickText("按键");clickText("输入 Android KeyCode")
            await("manual field for IME"){nodes().any{it.config.contains(SemanticsActions.SetText)}}
            ui{val field=nodes().last{it.config.contains(SemanticsActions.SetText)};field.config.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke()}
            // A real docked IME must change insets. Floating keyboard is recorded as a gap.
            var imeObserved=false
            val imeEnd=SystemClock.uptimeMillis()+4000
            while(SystemClock.uptimeMillis()<imeEnd && !imeObserved){ui{imeObserved=imeBottom>0};if(!imeObserved)SystemClock.sleep(80)}
            if(imeObserved){
                val image=screenshot("07-large-real-ime")
                val screenHeight=image.height;image.recycle()
                await("IME layout settled with accessible buttons"){
                    val b=tag("key_picker_confirm")?.boundsInWindow
                    b!=null && b.height>0 && imeBottom>0 && b.bottom<=screenHeight-imeBottom+1
                }
                ui{geometry.put(JSONObject().put("scene","LARGE_REAL_IME").put("confirm",tag("key_picker_confirm")!!.boundsInWindow.toString()).put("screenHeight",screenHeight).put("ime",imeBottom))}
                passed.put("large_font_real_ime_buttons_visible")
            }
            click("key_picker_cancel");click("node_config_cancel")
            setFont(false);ui{activity!!.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE}
            await("owned landscape editor"){activity!!.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE && tag("node_row_${triggers.first().id}")!=null}
            open(KeyTriggers.SINGLE);clickText("按键")
            await("landscape candidates"){tag("key_button_choices")!=null};SystemClock.sleep(650)
            pickerBounds("LANDSCAPE");capture("08-landscape-picker")
            click("key_picker_cancel");click("node_config_cancel")
            check(KeyTriggers.parse(parent!!.working.value.triggerInstances().first().spec).gesture==KeyGesture.DOUBLE)
            passed.put("landscape_short_window_candidate_bounds_and_confirmed_parent_draft_restored")
            File(directory,"result.json").writeText(JSONObject().put("passed",passed).put("failed",0).put("geometry",geometry).put("motion",motion)
                .put("gaps",JSONArray().apply{if(!imeObserved)put("No docked IME inset observed; IME compression unverified");put("Shared ReferenceTools candidate regression recorded by separate InputPanelUiChecks")}).toString(2))
            runner.finish(Activity.RESULT_OK,Bundle().apply{putString("stream","HUKORI_KEYS_UI passed=${passed.length()} failed=0");putString("artifacts",directory.path)})
        }catch(t:Throwable){
            runCatching{capture("failure")};File(directory,"result.json").writeText(JSONObject().put("passed",passed).put("geometry",geometry).put("motion",motion).put("failed",1).put("error",t.stackTraceToString()).toString(2))
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply{putString("stack",t.stackTraceToString());putString("artifacts",directory.path)})
        }finally{
            repo.runtime.value=null;ui{app.unregisterActivityLifecycleCallbacks(lifecycle);activity?.finish()}
            runBlocking{parent?.discard()};if(parent!=null)repo.delete(rule.id)
        }
    }
}
