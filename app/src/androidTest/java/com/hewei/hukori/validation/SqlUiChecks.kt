package com.hewei.hukori.validation

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.view.PixelCopy
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.hewei.hukori.MainActivity
import com.hewei.hukori.HukoriApplication
import kotlinx.coroutines.runBlocking
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.io.File
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTopAppBar

/** Renders only a task-owned editor package; never invokes SQL or system actions. */
object SqlUiChecks {
    @JvmStatic fun run(runner:Instrumentation) {
        check(runner.targetContext.packageName=="com.hewei.hukori.sql.editorcheck")
        val directory=File(runner.targetContext.getExternalFilesDir(null),"sql-ui").apply{mkdirs()}
        var activity:MainActivity?=null
        try {
            val repo=(runner.targetContext.applicationContext as HukoriApplication).repository
            val original=ScriptNode(provider=SqlCapability.PROVIDER,configuration=mapOf("path" to JsonPrimitive("/owned/original.db")))
            val parent=repo.edits.open("new-sql-${java.util.UUID.randomUUID()}",RuleDefinition(hook=null,actions=listOf(original)),false)
            val fragment=NodeFragment(CapabilityKind.ACTION,node=original)
            val edited=fragment.copy(node=original.copy(configuration=original.configuration+("path" to JsonPrimitive("/owned/edited.db"))))
            runBlocking {
                val cancelled=repo.edits.beginNode(parent.key,fragment)
                cancelled.update(edited);check(parent.working.value.actions.single()==original)
                cancelled.discard();check(parent.working.value.actions.single()==original)
                check(runCatching{cancelled.update(edited)}.isFailure)
                val confirmed=repo.edits.beginNode(parent.key,fragment)
                confirmed.update(edited);confirmed.confirm()
                check(parent.working.value.actions.single()==edited.node)
                parent.discard()
            }
            activity=runner.startActivitySync(Intent(runner.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            var config by mutableStateOf<Map<String,JsonElement>>(mapOf("operation" to JsonPrimitive("query"),"profile" to JsonPrimitive("sqlcipher1"),"path" to JsonPrimitive("/owned/EnMicroMsg.db")))
            var dark by mutableStateOf(false);var large by mutableStateOf(false)
            val scroll = androidx.compose.foundation.ScrollState(0)
            runner.runOnMainSync {activity!!.setContent {
                val density=LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density,if(large)1.4f else 1f)) {
                    HukoriAppTheme(parseThemeModeOrDefault(if(dark)"DARK" else "LIGHT")) {
                        Scaffold(topBar={SmallTopAppBar(title="SQL 数据库")}) { padding ->
                            Column(Modifier.fillMaxSize().padding(padding).verticalScroll(scroll).padding(12.dp)) {SqlActionFields(config){config=it}}
                        }
                    }
                }
            }}
            for(mode in listOf("query","convert","batch"))for(night in listOf(false,true)) {
                runner.runOnMainSync {dark=night;large=night;config=config+("operation" to JsonPrimitive(mode))}
                runner.waitForIdleSync()
                val frame=CountDownLatch(1)
                runner.runOnMainSync {Choreographer.getInstance().postFrameCallback {Choreographer.getInstance().postFrameCallback {frame.countDown()}}}
                check(frame.await(5,TimeUnit.SECONDS))
                runner.waitForIdleSync()
                val view=activity!!.window.decorView
                val bitmap=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)
                val captured=CountDownLatch(1);var copyStatus=-1
                try {
                    PixelCopy.request(activity!!.window,bitmap,{code->copyStatus=code;captured.countDown()},Handler(Looper.getMainLooper()))
                    check(captured.await(5,TimeUnit.SECONDS) && copyStatus==PixelCopy.SUCCESS)
                    File(directory,"$mode-${if(night)"dark-large" else "light"}.png").outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
                }finally{bitmap.recycle()}
                if(mode=="query" && !night){
                    var layoutError:Throwable?=null
                    runner.runOnMainSync {try{
                        fun owner(view:android.view.View):androidx.compose.ui.semantics.SemanticsOwner? {
                            if(view.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView")return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as androidx.compose.ui.semantics.SemanticsOwner
                            if(view is android.view.ViewGroup)repeat(view.childCount){owner(view.getChildAt(it))?.let{return it}}
                            return null
                        }
                        val nodes=requireNotNull(owner(activity!!.window.decorView)).getAllSemanticsNodes(mergingEnabled=false)
                        fun top(label:String)=nodes.first{it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.any{t->t.text.startsWith(label)}==true}.boundsInRoot.top
                        check(top("操作")<top("数据库路径") && top("数据库路径")<top("数据库格式")){"SQL input groups overlap"}
                    }catch(error:Throwable){layoutError=error}}
                    layoutError?.let{throw it}
                }
            }
            check(nodePresentation(NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=SqlCapability.PROVIDER)),null)==NodePresentation.PAGE)
            File(directory,"result.json").writeText(JSONObject().put("ok",true).put("renders",6).put("draftCancelConfirmLateWrite",true).put("scope","SQL fields in shared theme/page; no system execution").toString(2))
            runner.finish(-1,Bundle().apply{putString("result",directory.absolutePath)})
        }catch(error:Throwable){File(directory,"failure.txt").writeText(error.stackTraceToString());runner.finish(1,Bundle().apply{putString("error",error.toString())})}
        finally{activity?.let{runner.runOnMainSync{it.finish()}}}
    }
}
