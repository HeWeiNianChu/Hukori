package com.hewei.hukori.validation

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.view.Choreographer
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import com.hewei.hukori.*
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.nav.core.*
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Render actual node pages and collection ordering without installing Hooks or publishing rules. */
object ExternalTriggerUiChecks {
    fun run(runner:Instrumentation,output:File):JSONObject {
        val app=runner.targetContext.applicationContext as HukoriApplication
        check(app.packageName in setOf("com.hewei.hukori.external.editorcheck","com.hewei.hukori.externalaudit.editorcheck"))
        val repo=app.repository;val vm=HukoriViewModel(app)
        val initial=repo.contextMenus.value
        val renders=JSONArray();val checks=JSONArray()
        val parentKey="new-external-${UUID.randomUUID()}"
        val original=RuleDefinition(id=parentKey,enabled=false,automatic=true,hook=null,triggers=emptyList(),actions=emptyList())
        val parent=repo.edits.open(parentKey,original,false)
        var edit by mutableStateOf<NodeEditSession?>(null)
        var theme by mutableStateOf("LIGHT")
        var scale by mutableFloatStateOf(1f)
        var menu by mutableStateOf<Route.ContextMenus?>(null)
        var closed by mutableIntStateOf(0)
        val activity=runner.startActivitySync(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        fun ui(action:()->Unit) { var error:Throwable?=null;runner.runOnMainSync { try{action()}catch(t:Throwable){error=t} };error?.let{throw it} }
        fun frames(count:Int=32) {
            val done=CountDownLatch(1)
            ui { var left=count;val callback=object:Choreographer.FrameCallback {
                override fun doFrame(time:Long) { if(--left<=0)done.countDown() else Choreographer.getInstance().postFrameCallback(this) }
            };Choreographer.getInstance().postFrameCallback(callback) }
            check(done.await(10,TimeUnit.SECONDS)){"UI frames did not complete"};runner.waitForIdleSync()
        }
        fun nodes():List<SemanticsNode> {
            fun owner(view:android.view.View):SemanticsOwner? {
                if(view.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView")return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is android.view.ViewGroup)repeat(view.childCount){owner(view.getChildAt(it))?.let{return it}}
                return null
            }
            return owner(activity.window.decorView)?.getAllSemanticsNodes(mergingEnabled=false).orEmpty()
                .filter { n->generateSequence(n.parent){it.parent}.none { it.config.isClearingSemantics } }
        }
        fun tag(value:String)=nodes().lastOrNull { it.config.getOrElse(SemanticsProperties.TestTag){""}==value }
        fun capture(name:String) {
            check(activity.getSystemService(android.os.PowerManager::class.java).isInteractive) { "Screen is off: $name" }
            check(!activity.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) { "Screen is locked: $name" }
            val bitmap=requireNotNull(runner.uiAutomation.takeScreenshot())
            try {
                File(output,"$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it)) }
                // Reject blank/black evidence even when Compose semantics are still available.
                // Sample inside the app, excluding status/navigation bars and display corners.
                val colors=HashSet<Int>();var low=255;var high=0
                for(y in 4 until 36)for(x in 4 until 36) {
                    val color=bitmap.getPixel(x*bitmap.width/40,y*bitmap.height/40)
                    colors+=color
                    val light=(android.graphics.Color.red(color)+android.graphics.Color.green(color)+android.graphics.Color.blue(color))/3
                    low=minOf(low,light);high=maxOf(high,light)
                }
                check(colors.size>=8 && high-low>=32) { "Blank or unusable screenshot: $name (${colors.size} colors, range ${high-low})" }
            } finally { bitmap.recycle() }
        }
        try {
            ui { activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            ui { activity.setContent {
                val density=LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density,scale)) {
                    HukoriAppTheme(parseThemeModeOrDefault(theme)) {
                        val nav=rememberNavBackStack<Route>(Route.Editor(parentKey,false))
                        NavDisplay(nav,onBack={}) { entry<Route.Editor> {
                            menu?.let { route->ContextMenuPage(vm,route,{closed++},{}) }
                                ?: edit?.let { child->key(child.key) { NodeConfigurationPage(vm,child,{closed++},{closed++},{}) } }
                        } }
                    }
                }
            } }
            for(mode in listOf("LIGHT","DARK","MONET_LIGHT","MONET_DARK"))for(definition in ExternalTriggers.definitions)for(component in listOf(false,true)) {
                val fragment=NodeFragment(CapabilityKind.TRIGGER,trigger=if(component)TriggerInstance(component=CapabilityRef(definition.id,definition.version)) else TriggerInstance(spec=requireNotNull(definition.trigger)))
                val child=repo.edits.beginNode(parentKey,fragment,InsertionTarget(CapabilityKind.TRIGGER))
                ui { theme=mode;scale=if(component)1.4f else 1f;edit=child };frames()
                val name="${definition.trigger!!.provider.substringAfterLast('.')}-${if(component)"component" else "native"}-$mode"
                capture(name)
                var semanticDump=""
                ui { semanticDump=nodes().joinToString("\n") { "${it.size} ${it.config}" } }
                File(output,"$name-semantics.txt").writeText(semanticDump)
                ui {
                    val save=requireNotNull(tag("node_config_save")){"save missing: $name"}
                    val minimum=48*activity.resources.displayMetrics.density-1
                    check(save.size.width>=minimum && save.size.height>=minimum){"save touch target: $name"}
                    val text=nodes().flatMap { it.config.getOrElse(SemanticsProperties.Text){emptyList()} }.joinToString(" "){it.text}
                    check(text.contains(definition.name)){"page title missing: $name"}
                    check(text.contains(when(definition.trigger!!.provider) { ExternalTriggers.CALL->"调用标识";ExternalTriggers.MENU->"菜单项目";ExternalTriggers.BROWSER->"执行成功后继续打开";else->"接收系统分享" })){"fields missing: $name"}
                }
                renders.put(JSONObject().put("case",name).put("composeFontScale",if(component)1.4 else 1.0).put("saveTouch48dp",true))
                File(output,"render-progress.json").writeText(renders.toString(2))
                runBlocking { child.discard() };ui { edit=null }
            }
            check(parent.working.value==original);checks.put("all_native_component_forms_cancel_without_parent_changes")
            val root=vm.contextMenuDrafts.load("context-menu:${UUID.randomUUID()}")
            val entries=listOf(ContextMenuEntry(title="一"),ContextMenuEntry(title="二"))
            root.update(root.current.copy(entries=initial.entries+entries))
            val order=runBlocking { root.child() }
            val before=(order.current.order+ContextMenuSettings.systemItems.keys+order.current.entries.map{ContextMenuSettings.customKey(it.id)}).distinct()
            ui { menu=Route.ContextMenus(order.key,"order");theme="LIGHT";scale=1f };frames()
            ui {
                val row=requireNotNull(tag("collection_row_${before.first()}"))
                val custom=(listOf(row)+row.children).firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.CustomActions) }
                check(requireNotNull(custom).first { it.label=="下移" }.action())
            };frames()
            check(order.current.order.take(2)==listOf(before[1],before[0]))
            capture("menu-order-moved");checks.put("system_custom_order_accessible_move")
            ui { check(requireNotNull(tag("collection_save")).config[SemanticsActions.OnClick].action!!.invoke()) };frames()
            check(closed>0 && root.current.order==order.current.order && repo.contextMenus.value==initial)
            checks.put("order_save_changes_parent_draft_only");runBlocking { root.discard() }
            return JSONObject().put("renders",renders).put("checks",checks)
                .put("limits","Native font1.0/component Compose font1.4 across four themes; no full scroll/IME/rotation/physical drag/pixel/animation or system-process validation")
        } finally {
            runBlocking { edit?.takeUnless { it.closed }?.discard();parent.discard() }
            ui { activity.finish() }
        }
    }
}
