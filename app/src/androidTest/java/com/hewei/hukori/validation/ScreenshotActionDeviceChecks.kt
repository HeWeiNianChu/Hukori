package com.hewei.hukori.validation

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.os.*
import android.view.*
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.MainActivity
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.*
import kotlin.math.abs

/** Configuration-only checks in a separate package. No backend connection or system capture. */
object ScreenshotActionDeviceChecks {
    @JvmStatic fun run(runner:HukoriInstrumentation,focused:Boolean) {
        val context=runner.targetContext
        check(context.packageName in setOf("com.hewei.hukori.screenshotaction.editorcheck","com.hewei.hukori.screenshotoptions.editorcheck","com.hewei.hukori.protectedcapture.editorcheck"))
        val directory=File(context.getExternalFilesDir(null),"screenshot-configuration/${System.currentTimeMillis()}").apply { mkdirs() }
        var activity:MainActivity?=null;var draft:NodeEditSession?=null;var parent:CommandEditSession?=null
        fun ui(action:()->Unit) { var failure:Throwable?=null;runner.runOnMainSync { try { action() } catch(t:Throwable) { failure=t } };failure?.let { throw it } }
        fun settle() { val latch=CountDownLatch(1);Handler(Looper.getMainLooper()).postDelayed({latch.countDown()},350);check(latch.await(3,TimeUnit.SECONDS));runner.waitForIdleSync() }
        fun nodes():List<SemanticsNode> {
            fun owner(view:View):SemanticsOwner? {
                if(view.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView")return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is ViewGroup)repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            return android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown }.flatMap { owner(it)?.getAllSemanticsNodes(mergingEnabled=false).orEmpty() }
                .filter { n->generateSequence(n.parent){it.parent}.none { it.config.isClearingSemantics } }
        }
        fun tagged(tag:String)=nodes().lastOrNull { it.config.getOrElse(SemanticsProperties.TestTag){""}==tag }
        fun scroll(y:Float) { ui { check(nodes().firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.ScrollBy)?.action }?.invoke(0f,y)==true) };settle() }
        fun label(text:String)=nodes().asReversed().firstOrNull { it.config.getOrElse(SemanticsProperties.Text){emptyList()}.any { value->value.text==text } ||
            text in it.config.getOrElse(SemanticsProperties.ContentDescription){emptyList()} }
        fun descendants(node:SemanticsNode):List<SemanticsNode> = listOf(node)+node.children.flatMap(::descendants)
        fun row(text:String)=label(text)
            ?.let { value->generateSequence(value){it.parent}.firstOrNull { it.config.contains(SemanticsActions.OnClick) } }
        fun visible(find:()->SemanticsNode?):SemanticsNode {
            scroll(-100000f)
            for(step in 0..40) {
                var candidate:SemanticsNode?=null
                ui { candidate=find()?.takeIf { it.boundsInRoot.height>8 && it.boundsInRoot.top>=80 && it.boundsInRoot.bottom<activity!!.window.decorView.height-60 } }
                candidate?.let { return it }
                scroll(activity!!.window.decorView.height*.4f)
            }
            error("Configuration control did not become visible")
        }
        fun expand(title:String) {
            val section=visible { tagged("form_section_$title") }
            ui { if(section.config.getOrElse(SemanticsProperties.StateDescription){""}=="已折叠")
                check(section.config[SemanticsActions.OnClick].action?.invoke()==true) }
            settle()
        }
        fun click(text:String,scrollTo:Boolean=true) {
            val target=if(scrollTo)visible { row(text) } else { var value:SemanticsNode?=null;ui {value=row(text)};requireNotNull(value){"Missing action $text"} }
            ui { check(target.config[SemanticsActions.OnClick].action?.invoke()==true) };settle()
        }
        fun edit(label:String,value:String) {
            ui {
                val labelNode=nodes().last { it.config.getOrElse(SemanticsProperties.Text){emptyList()}.any { text->text.text==label } }
                val input=generateSequence(labelNode){it.parent}.firstNotNullOf { parent->descendants(parent).firstOrNull { it.config.contains(SemanticsActions.SetText) } }
                check(input.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(value))==true)
            };settle()
        }
        fun pixels():Bitmap {
            lateinit var bitmap:Bitmap;val ready=CountDownLatch(1);var code=-1
            ui { val window=activity!!.window;bitmap=Bitmap.createBitmap(window.decorView.width,window.decorView.height,Bitmap.Config.ARGB_8888)
                PixelCopy.request(window,bitmap,{code=it;ready.countDown()},Handler(Looper.getMainLooper())) }
            check(ready.await(5,TimeUnit.SECONDS) && code==PixelCopy.SUCCESS)
            return bitmap
        }
        fun savePixels(bitmap:Bitmap,name:String) { File(directory,"$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) } }
        fun capture(name:String) { val bitmap=pixels();try { savePixels(bitmap,name) } finally { bitmap.recycle() } }
        val report=JSONObject().put("scope",if(focused)"isolated shared selectors, application picker, actual press pixels and spacing, draft/broker cancellation; no system capture"
            else "isolated FULL/SELECT/RECTANGLE configurations, four themes and large font, unsupported controls, corner/directory choices, application/component drafts and broker cancellation; no system capture")
        val geometry=org.json.JSONArray();report.put("geometry",geometry)
        fun gap(id:String,first:()->SemanticsNode,last:()->SemanticsNode,expected:Float) {
            ui {
                val density=context.resources.displayMetrics.density
                val a=first().boundsInWindow;val b=last().boundsInWindow
                val actual=(b.top-a.bottom)/density
                check(abs(actual-expected)<.6f) { "$id expected $expected dp, got $actual dp: $a -> $b" }
                geometry.put(JSONObject().put("id",id).put("gapDp",actual).put("expectedDp",expected))
            }
        }
        fun press(target:SemanticsNode,id:String,release:Boolean=false) {
            settle();settle()
            val density=context.resources.displayMetrics.density
            val bounds=target.boundsInWindow
            check(bounds.width>80*density && bounds.height>32*density)
            val before=pixels();savePixels(before,"$id-before")
            val now=SystemClock.uptimeMillis()
            fun event(action:Int)=MotionEvent.obtain(now,SystemClock.uptimeMillis(),action,bounds.center.x,bounds.center.y,0)
            fun send(action:Int) { val value=event(action);try { ui { activity!!.window.decorView.dispatchTouchEvent(value) } } finally { value.recycle() } }
            try {
                send(MotionEvent.ACTION_DOWN);settle()
                val during=pixels()
                try {
                    savePixels(during,"$id-down")
                    fun delta(x:Float,y:Float):Int {
                        val px=(bounds.left+x*density).toInt();val py=(bounds.top+y*density).toInt()
                        val a=before.getPixel(px,py);val b=during.getPixel(px,py)
                        return maxOf(abs(android.graphics.Color.red(a)-android.graphics.Color.red(b)),
                            abs(android.graphics.Color.green(a)-android.graphics.Color.green(b)),abs(android.graphics.Color.blue(a)-android.graphics.Color.blue(b)))
                    }
                    val inner=delta(14f,14f);val corner=delta(1f,1f)
                    check(inner>=3) { "$id lacks press feedback: $inner" }
                    check(corner<=2) { "$id has square press corners: $corner" }
                    geometry.put(JSONObject().put("id",id).put("innerDelta",inner).put("cornerDelta",corner))
                } finally { during.recycle() }
            } finally { send(if(release)MotionEvent.ACTION_UP else MotionEvent.ACTION_CANCEL);before.recycle();settle() }
            capture("$id-${if(release)"up" else "cancel"}")
        }
        try {
            activity=runner.startActivitySync(Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            ui { activity!!.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);activity!!.setTurnScreenOn(true);activity!!.setShowWhenLocked(true) }
            val app=context.applicationContext as HukoriApplication;val repo=app.repository;val vm=HukoriViewModel(app)
            val rule=RuleDefinition(id="screenshot-owned-${UUID.randomUUID()}",name="截图配置验证",enabled=false,hook=null,automatic=false,actions=emptyList())
            repo.save(rule);parent=repo.edits.open(rule.id,repo.getRule(rule.id),true)
            val original=NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=ScreenshotAction.PROVIDER))
            draft=repo.edits.beginNode(rule.id,original,InsertionTarget(CapabilityKind.ACTION))
            var renders=0
            if(!focused)for((theme,fontScale) in listOf(HukoriThemeMode.LIGHT to 1f,HukoriThemeMode.DARK to 1f,HukoriThemeMode.MONET_LIGHT to 1f,HukoriThemeMode.MONET_DARK to 1.4f)) {
                val current=draft!!
                ui { activity!!.setContent { HukoriAppTheme(themeMode=theme) {
                    val density=LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(density.density,fontScale)) { NodeConfigurationPage(vm,current,back={},saved={},open={}) }
                } } };settle()
                for(mode in ScreenshotMode.entries) {
                    val spec=ScreenshotSpec(mode=mode,uiHost=if(mode==ScreenshotMode.SELECT)ScreenshotUiHost.APPLICATION else ScreenshotUiHost.SYSTEM_SERVER,
                        windowType=if(mode==ScreenshotMode.SELECT)2038 else 2010,right="240",bottom="360",format=ScreenshotFormat.JPEG,
                        feedback=ScreenshotFeedback(silent=mode==ScreenshotMode.RECTANGLE,preview=mode==ScreenshotMode.SELECT),
                        uidMode=if(mode==ScreenshotMode.RECTANGLE)ScreenshotUidMode.APPLICATION else ScreenshotUidMode.ALL,
                        application=if(mode==ScreenshotMode.RECTANGLE)context.packageName else "")
                    ui { current.update(original.copy(node=original.node!!.copy(configuration=ScreenshotAction.configuration(spec)))) };settle()
                    check(nodePresentation(current.value,ScreenshotAction.definition)==NodePresentation.PAGE)
                    check(current.value.title=="截图")
                    listOf("内容保护","图层与高级捕获","缩放").forEach(::expand)
                    check(ScreenshotAction.parse(current.value.node!!).protectedContent==ScreenshotProtection.CAPTURE)
                    click("硬件受保护内容");capture("$theme-$mode-protected-default")
                    click(ScreenshotProtection.REDACT.label,false)
                    check(ScreenshotAction.parse(current.value.node!!).protectedContent==ScreenshotProtection.REDACT)
                    click("硬件受保护内容");click(ScreenshotProtection.CAPTURE.label,false)
                    check(ScreenshotAction.parse(current.value.node!!).protectedContent==ScreenshotProtection.CAPTURE) {
                        "Capture preference must remain selectable without a connected backend"
                    }
                    val disabledLabel=visible { label("包含系统覆盖层") }
                    val before=current.value
                    ui {
                        // Miuix removes BasicComponent's clickable modifier when disabled; the
                        // actual Switch child still exposes its disabled/toggle semantics.
                        val disabled=generateSequence(disabledLabel){it.parent}.firstNotNullOf { parent ->
                            descendants(parent).firstOrNull { it.config.contains(SemanticsProperties.ToggleableState) }
                        }
                        check(disabled.config.contains(SemanticsProperties.Disabled))
                        disabled.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                    }
                    check(current.value==before) { "Disabled unsupported option changed its draft" }
                    scroll(-100000f)
                    val height=activity!!.window.decorView.height*.65f
                    var reachedEnd=false
                    for(index in 0..25) {
                        var position=0f
                        ui { position=nodes().first { it.config.contains(SemanticsActions.ScrollBy) }.config[SemanticsProperties.VerticalScrollAxisRange].value() }
                        capture("$theme-$mode-$index");renders++
                        scroll(height)
                        var next=0f
                        ui { next=nodes().first { it.config.contains(SemanticsActions.ScrollBy) }.config[SemanticsProperties.VerticalScrollAxisRange].value() }
                        if(next==position) { reachedEnd=true;break }
                    }
                    check(reachedEnd) { "configuration traversal did not reach its actual end" }

                }
            }
            // These selectors remain useful even while the capture module is not connected.
            val current=draft!!
            ui { current.update(original.copy(node=original.node!!.copy(configuration=ScreenshotAction.configuration(
                ScreenshotSpec(feedback=ScreenshotFeedback(preview=true))))))
                if(focused)activity!!.setContent { HukoriAppTheme { NodeConfigurationPage(vm,current,back={},saved={},open={}) } }
            };settle()
            for(corner in ScreenshotCorner.entries) {
                click("预览位置");click(corner.label,false)
                check(ScreenshotAction.parse(current.value.node!!).feedback.corner==corner)
            }
            for(preset in ScreenshotDirectory.entries) {
                click("存储位置");click(preset.label,false)
                val spec=ScreenshotAction.parse(current.value.node!!)
                check(spec.directoryPreset==preset && (preset==ScreenshotDirectory.CUSTOM || spec.directory==preset.path))
            }
            capture("corner-directory-controls")
            if(focused) {
                for(theme in HukoriThemeMode.entries.filter { it in setOf(HukoriThemeMode.LIGHT,HukoriThemeMode.DARK,HukoriThemeMode.MONET_LIGHT,HukoriThemeMode.MONET_DARK) }) {
                    var single by mutableStateOf("可选一")
                    var choices by mutableStateOf(setOf("旧值"))
                    var extra by mutableStateOf(false)
                    var live by mutableStateOf(true)
                    var writes=0
                    ui { activity!!.setContent { HukoriAppTheme(themeMode=theme) {
                        CompositionLocalProvider(LocalHukoriContentActive provides live) {
                            top.yukonga.miuix.kmp.basic.Scaffold { padding ->
                                Column(Modifier.fillMaxSize().padding(padding).padding(12.dp)) {
                                    FormBlocks {
                                        FormPreferences(outlined=false) {
                                            CapabilityChoice("单选检查",single,listOf("可选一","可选二","不可选"),disabledReason={if(it=="不可选")"当前接口不可用" else null}) { single=it;writes++ }
                                            MultiChoice(linkedMapOf("旧值" to "旧值","可选" to "可选"),choices,"多选检查",disabledReason={if(it=="旧值")"当前接口不可用" else null}) { choices=it;writes++ }
                                        }
                                        HukoriReveal(extra,scene=HukoriDisclosureScene.DependentField) { EditorField("联动字段","") {} }
                                        FormPreferences(outlined=false) { FormSwitchPreference(title="联动检查",checked=extra,onCheckedChange={extra=it}) }
                                        Box(Modifier.testTag("screenshot_spacing_hint")) { HintText("间距说明") }
                                    }
                                }
                            }
                        }
                    } } };settle();settle()
                    gap("$theme-continuous-choices",{requireNotNull(row("单选检查"))},{requireNotNull(row("多选检查"))},0f)
                    gap("$theme-hidden-field",{requireNotNull(row("多选检查"))},{requireNotNull(row("联动检查"))},0f)
                    gap("$theme-description",{requireNotNull(row("联动检查"))},{requireNotNull(tagged("screenshot_spacing_hint"))},12f)
                    var first:SemanticsNode?=null;ui { first=row("单选检查") };press(requireNotNull(first),"$theme-choice")
                    check(writes==0)
                    click("联动检查",false)
                    fun field()=generateSequence(requireNotNull(label("联动字段"))){it.parent}.first { it.config.getOrElse(FormGeometryKey){""}=="field" }
                    gap("$theme-field-before",{requireNotNull(row("多选检查"))},::field,6f)
                    gap("$theme-field-after",::field,{requireNotNull(row("联动检查"))},6f)
                    click("联动检查",false);settle()
                    gap("$theme-field-hidden-again",{requireNotNull(row("多选检查"))},{requireNotNull(row("联动检查"))},0f)
                    click("单选检查",false)
                    ui {
                        val unavailable=requireNotNull(label("不可选"))
                        check(generateSequence(unavailable){it.parent}.any { it.config.contains(SemanticsProperties.Disabled) })
                        row("不可选")?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                    }
                    check(single=="可选一" && writes==0)
                    click("可选二",false);check(single=="可选二" && writes==1)
                    click("多选检查",false);click("旧值",false);check(choices.isEmpty() && writes==2)
                    ui { row("旧值")?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() }
                    check(choices.isEmpty() && writes==2)
                    click("可选",false);check(choices==setOf("可选") && writes==3)
                    var late:(()->Boolean)?=null
                    ui { late=requireNotNull(row("可选")).config[SemanticsActions.OnClick].action;live=false };settle()
                    ui { late?.invoke() };check(choices==setOf("可选") && writes==3)
                    ui { activity!!.setContent { HukoriAppTheme { Spacer(Modifier) } } };settle()
                    // Detached Compose semantics callbacks are invalid platform objects; the
                    // retained/inactive callback above tests the product's exit guard.
                    check(writes==3)
                }
                report.put("sharedChoiceCancelDisabledAndLateCallbacks",true)
            }
            var pickerClosed=0
            ui { activity!!.setContent { HukoriAppTheme { ScreenshotApplicationPickerPage(vm,current,{pickerClosed++}) } } };settle()
            if(focused) {
                settle();settle()
                fun appRows()=nodes().filter { it.config.getOrNull(SemanticsProperties.Role)==Role.RadioButton && it.config.contains(SemanticsActions.OnClick) }
                    .filter { it.boundsInWindow.top>160 && it.boundsInWindow.bottom<activity!!.window.decorView.height-50 && it.boundsInWindow.height>40 }
                    .sortedBy { it.boundsInWindow.top }
                var entries:List<SemanticsNode> = emptyList()
                // Package labels are loaded by the production page on IO. A fixed one-second
                // pause is not its completion contract; this bounded fixture wait observes UI.
                for(attempt in 0..40) { ui { entries=appRows() };if(entries.size>=2)break;settle() }
                settle();settle();ui { entries=appRows() }
                if(entries.size<2) {
                    capture("application-list-not-ready")
                    ui { File(directory,"application-list-semantics.txt").writeText(nodes().joinToString("\n") { "${it.boundsInWindow} ${it.config}" }) }
                }
                check(entries.size>=2) { "Installed application list did not load" }
                gap("application-list",{entries[0]},{entries[1]},0f)
                ui {
                    val bounds=entries[0].boundsInWindow;val density=context.resources.displayMetrics.density
                    check(abs(bounds.left/density-12f)<.6f && abs((activity!!.window.decorView.width-bounds.right)/density-12f)<.6f)
                }
                capture("application-list")
                press(entries[0],"application-unselected-cancel")
                ui { check(descendants(requireNotNull(row("应用包名") ?: label("应用包名"))).none { it.config.getOrNull(SemanticsProperties.EditableText)?.text?.isNotEmpty()==true }) }
                press(entries[0],"application-select",release=true)
                check(ScreenshotAction.parse(current.value.node!!).application.isEmpty())
                ui { entries=appRows() };press(entries[0],"application-selected-cancel")
                report.put("applicationListPixelsAndGeometry",true)
            }
            edit("应用包名",context.packageName)
            ui { check(ScreenshotAction.parse(current.value.node!!).application.isEmpty()) }
            click("返回",false)
            // Back uses an icon description, so exercise the explicit discard through the page's dialog.
            ui { check(requireNotNull(tagged("node_discard_confirm")).config[SemanticsActions.OnClick].action?.invoke()==true) };settle()
            check(pickerClosed==1 && ScreenshotAction.parse(current.value.node!!).application.isEmpty())
            ui { activity!!.setContent { HukoriAppTheme { key("confirmed-picker") { ScreenshotApplicationPickerPage(vm,current,{pickerClosed++}) } } } };settle()
            edit("应用包名",context.packageName)
            ui { check(requireNotNull(tagged("screenshot_application_save")).config[SemanticsActions.OnClick].action?.invoke()==true) };settle()
            check(pickerClosed==2 && ScreenshotAction.parse(current.value.node!!).application==context.packageName)
            // A component instance uses the same fields and writes its own arguments only.
            val component=NodeFragment(CapabilityKind.ACTION,node=ScriptNode(component=CapabilityRef(ScreenshotAction.definition.id,1,
                arguments=ScreenshotAction.configuration(ScreenshotSpec(mode=ScreenshotMode.RECTANGLE)))))
            val componentDraft=repo.edits.beginNode(rule.id,component,InsertionTarget(CapabilityKind.ACTION))
            try {
                ui { activity!!.setContent { HukoriAppTheme { ApplicationPickerPage(vm,componentDraft.key,{pickerClosed++}) } } };settle()
                edit("应用包名",context.packageName)
                ui { check(requireNotNull(tagged("screenshot_application_save")).config[SemanticsActions.OnClick].action?.invoke()==true) };settle()
                val arguments=componentDraft.value.node!!.component!!.arguments
                check(ScreenshotAction.parse(ScreenshotAction.definition.script!!.copy(boundParameters=arguments)).application==context.packageName)
                check(parent!!.working.value.actions.isEmpty())
            } finally { runBlocking { componentDraft.discard() } }
            ui { activity!!.setContent { HukoriAppTheme { NodeConfigurationPage(vm,current,back={},saved={},open={}) } } };settle()
            scroll(-100000f)
            ui {
                val field=requireNotNull(tagged("reference_input_显示屏 ID"))
                check(field.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("0"))==true)
                check(field.config[SemanticsActions.SetSelection].action?.invoke(0,1,false)==true)
                check(requireNotNull(tagged("input_tools_显示屏 ID")).config[SemanticsActions.OnClick].action?.invoke()==true)
            };settle()
            ui { check(requireNotNull(tagged("reference_tools_close")).config[SemanticsActions.OnClick].action?.invoke()==true) };settle()
            val edited=draft!!.value
            draft!!.validate();check(parent!!.working.value.actions.isEmpty())
            runBlocking { draft!!.discard() };ui { activity!!.setContent { HukoriAppTheme { Spacer(Modifier) } } };settle()
            check(parent!!.working.value.actions.isEmpty())
            draft=repo.edits.beginNode(rule.id,original,InsertionTarget(CapabilityKind.ACTION));draft!!.update(edited)
            runBlocking { draft!!.confirm() };check(parent!!.working.value.actions.size==1 && repo.getRule(rule.id).actions.isEmpty())
            runBlocking { parent!!.discard() };check(repo.getRule(rule.id).actions.isEmpty())
            ScreenshotBridgeChecks.run(runner.targetContext)
            report.put("ownedBrokerCancellationRetirement",true)
            report.put("success",true).put("renders",renders).put("draftCancelAndParentBoundary",true).put("activeSelectionToolClose",true)
                .put("unsupportedVisibleDisabled",!focused).put("fourCornersAndStoragePresets",true).put("applicationAndComponentChildDrafts",true)
            File(directory,"result.json").writeText(report.toString(2))
            runner.finish(Activity.RESULT_OK,Bundle().apply { putString("stream",report.toString(2)) })
        } catch(t:Throwable) {
            report.put("success",false).put("error",t.stackTraceToString());File(directory,"result.json").writeText(report.toString(2))
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply { putString("stream",report.toString(2)) })
        } finally { runCatching { runBlocking { draft?.discard();parent?.discard() } };ui { activity?.finish() } }
    }
}
