package com.hewei.hukori.validation

import android.app.Instrumentation
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import com.hewei.hukori.ui.icons.IconRegistry
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.UUID

/** Uses the production navigation and draft owners, confined to the notification test package. */
internal object NotificationDraftChecks {
    fun run(runner:Instrumentation,activity:ComponentActivity,vm:HukoriViewModel,results:MutableList<String>,directory:File) {
        val app=runner.targetContext.applicationContext as HukoriApplication
        check(app.packageName=="com.hewei.hukori.notificationlive.editorcheck")
        val repo=app.repository
        val nodes=listOf(SystemControls.POST,SystemControls.UPDATE,SystemControls.FINISH).map { provider->
            ScriptNode(provider=provider,configuration=NotificationSpecs.config(NotificationSpec(businessKey="owned-ui",title="原始标题")))
        }
        val rule=RuleDefinition(id="notification-ui-${UUID.randomUUID()}",name="通知草稿验证",hook=null,automatic=false,actions=nodes)
        fun ui(block:()->Unit) { var error:Throwable?=null;runner.runOnMainSync { try { block() } catch(t:Throwable) { error=t } };error?.let { throw it } }
        fun all():List<SemanticsNode> {
            fun owner(view:View):SemanticsOwner? {
                if(view.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView")return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is ViewGroup)repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            val roots=if(android.os.Build.VERSION.SDK_INT>=29)android.view.inspector.WindowInspector.getGlobalWindowViews() else listOf(activity.window.decorView)
            return roots.filter { it.isShown }.flatMap { owner(it)?.getAllSemanticsNodes(mergingEnabled=false).orEmpty() }
                .filter { n->generateSequence(n.parent){it.parent}.none { it.config.isClearingSemantics } }
        }
        fun tagged(tag:String)=all().firstOrNull { it.config.getOrElse(SemanticsProperties.TestTag){""}==tag }
        fun labeled(text:String)=all().firstOrNull { n->n.config.getOrElse(SemanticsProperties.Text){emptyList()}.any { it.text==text } || text in n.config.getOrElse(SemanticsProperties.ContentDescription){emptyList()} }
        fun clickable(n:SemanticsNode?)=n?.let { generateSequence(it){n->n.parent}.firstOrNull { it.config.contains(SemanticsActions.OnClick) } }
        fun waitFor(message:String,test:()->Boolean) {
            val end=SystemClock.uptimeMillis()+10000
            while(true) { var ready=false;ui { ready=test() };if(ready)return;check(SystemClock.uptimeMillis()<end){message};SystemClock.sleep(50) }
        }
        fun settle() { runner.waitForIdleSync();SystemClock.sleep(250) }
        fun scroller(anchor:SemanticsNode?)=anchor?.let { generateSequence(it.parent){n->n.parent}.firstOrNull { it.config.contains(SemanticsActions.ScrollBy) } }
            ?: all().lastOrNull { it.config.contains(SemanticsActions.ScrollBy) && it.boundsInWindow.height>100 }
        fun scroll(amount:Float,find:()->SemanticsNode?) { ui { scroller(find())?.config?.get(SemanticsActions.ScrollBy)?.action?.invoke(0f,amount) };settle() }
        fun reveal(find:()->SemanticsNode?) {
            scroll(-100000f,find)
            repeat(24) {
                var visible=false;var distance=400f
                ui {
                    val n=find();val viewport=scroller(n)?.boundsInWindow
                    val frame=android.graphics.Rect().also(activity.window.decorView::getWindowVisibleDisplayFrame)
                    val top=maxOf(viewport?.top ?: frame.top.toFloat(),frame.top+56f*activity.resources.displayMetrics.density)
                    val bottom=minOf(viewport?.bottom ?: frame.bottom.toFloat(),frame.bottom-24f*activity.resources.displayMetrics.density)
                    visible=n!=null && n.boundsInWindow.height>0 && n.boundsInWindow.top>=top && n.boundsInWindow.bottom<=bottom
                    distance=(bottom-top)*.45f
                }
                if(visible)return
                scroll(distance,find)
            }
            error("Cannot reveal owned form control")
        }
        fun tap(find:()->SemanticsNode?) { waitFor("Missing clickable control") { clickable(find())!=null };ui { check(clickable(find())!!.config[SemanticsActions.OnClick].action?.invoke()==true) };settle() }
        fun tag(name:String)=tap { tagged(name) }
        fun text(name:String)=tap { labeled(name) }
        fun capture(name:String) { runner.uiAutomation.takeScreenshot()?.let { b->File(directory,"$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG,100,it) };b.recycle() } }
        repo.save(rule)
        val persisted=repo.getRule(rule.id)
        val parent=repo.edits.open(rule.id,persisted,true)
        runBlocking { parent.declineRecovery() }
        repo.runtime.value=EditorUiChecks.FakeRuntime(repo).apply { protocol=33 }
        var large by mutableStateOf(false)
        try {
            ui { activity.setContent {
                val density=LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density,if(large)1.4f else 1f)) {
                    HukoriAppTheme(HukoriThemeMode.LIGHT) { HukoriApp(vm,initialRoute=Route.Editor(rule.id,false)) }
                }
            } }
            for((index,node) in nodes.withIndex()) {
                waitFor("Command editor missing") { tagged("command_node_list")!=null }
                reveal { tagged("node_row_${node.id}") };tag("node_row_${node.id}")
                waitFor("Notification page missing") { tagged("reference_input_标题")!=null && tagged("node_config_save")!=null }
                settle();reveal { tagged("reference_input_标题") }
                tap { tagged("reference_input_标题") }
                waitFor("Notification title IME missing") { androidx.core.view.ViewCompat.getRootWindowInsets(activity.window.decorView)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())==true }
                ui { check(tagged("reference_input_标题")!!.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("取消中的选区"))==true) }
                waitFor("Title edit did not render") { tagged("reference_input_标题")?.config?.getOrNull(SemanticsProperties.EditableText)?.text=="取消中的选区" }
                // Selection uses the newly rendered text, as a real user interaction does.
                ui { check(tagged("reference_input_标题")!!.config[SemanticsActions.SetSelection].action?.invoke(0,2,false)==true) }
                settle()
                tag("input_tools_标题");tag("reference_tools_close")
                waitFor("Input tool did not close") { tagged("reference_tools_dialog")==null }
                waitFor("Closing input tool reverted text") { tagged("reference_input_标题")?.config?.getOrNull(SemanticsProperties.EditableText)?.text=="取消中的选区" }
                text("返回");tag("node_discard_confirm")
                waitFor("Discard did not return") { tagged("command_node_list")!=null && tagged("node_config_save")==null }
                check(parent.working.value.actions[index]==node)
                settle();check(parent.working.value.actions[index]==node)
                reveal { tagged("node_row_${node.id}") };tag("node_row_${node.id}")
                waitFor("Notification reopen failed") { tagged("reference_input_标题")!=null }
                reveal { tagged("reference_input_标题") }
                ui { check(tagged("reference_input_标题")!!.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("已确认 $index"))==true) }
                if(index==0) {
                    reveal { labeled("图标与外观") };text("图标与外观")
                    reveal { labeled("小图标") };text("小图标")
                    val icon=IconRegistry.entries.first()
                    waitFor("Icon picker missing") { labeled(icon.name)!=null }
                    text(icon.name)
                    waitFor("Icon return did not restore node") { tagged("node_config_save")!=null }
                    check(parent.working.value.actions[index]==node)
                    reveal { labeled("声音") };text("声音");text("关闭声音")
                    reveal { labeled("振动") };text("振动");text("开启振动")
                    ui { large=true };settle();reveal { labeled("声音") };capture("notification-production-large-font")
                    ui { large=false };settle()
                }
                tag("node_config_save")
                waitFor("Confirm did not return") { tagged("command_node_list")!=null && tagged("node_config_save")==null }
                val updated=NotificationSpecs.parse(parent.working.value.actions[index])
                check(updated.title=="已确认 $index")
                if(index==0) { check(updated.smallIcon.isNotBlank());check(updated.sound==NotificationAlert.OFF && updated.vibration==NotificationAlert.ON) }
                check(repo.getRule(rule.id)==persisted) { "Node editing changed the saved command" }
                results+="${node.provider}: production page cancel with active selection/tool close and confirm-to-parent passed"
            }
            runBlocking { parent.discard() }
            check(repo.getRule(rule.id)==persisted) { "Node editing changed the saved command" }
            results+="production icon return, independent alert choices, large-font layout and parent discard passed"
        } catch(t:Throwable) { capture("notification-production-failure");throw t }
        finally {
            repo.runtime.value=null
            runCatching { runBlocking { parent.discard() } }
            repo.delete(rule.id)
        }
    }
}
