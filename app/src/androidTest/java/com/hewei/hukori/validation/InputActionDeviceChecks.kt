package com.hewei.hukori.validation

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.os.*
import android.view.*
import android.view.inputmethod.*
import android.widget.EditText
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import com.hewei.hukori.runtime.RunToken
import java.lang.reflect.Proxy
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.MainActivity
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.InputTextSegments
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.io.File
import java.util.concurrent.*

/** Isolated package, owned editor and real served InputConnection only. No system injection or hooks. */
object InputActionDeviceChecks {
    @JvmStatic fun run(runner:HukoriInstrumentation){
        check(runner.targetContext.packageName=="com.hewei.hukori.inputactions.editorcheck")
        val directory=File(runner.targetContext.getExternalFilesDir(null),"input-actions/${System.currentTimeMillis()}").apply{mkdirs()}
        fun ui(action:()->Unit){var error:Throwable?=null;runner.runOnMainSync{try{action()}catch(t:Throwable){error=t}};error?.let{throw it}}
        var activity:MainActivity?=null
        fun settle(){val ready=CountDownLatch(1);Handler(Looper.getMainLooper()).postDelayed({ready.countDown()},350);check(ready.await(3,TimeUnit.SECONDS));runner.waitForIdleSync()}
        fun nodes():List<SemanticsNode> {
            fun owner(view:View):SemanticsOwner? {
                if(view.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView")return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is ViewGroup)repeat(view.childCount){owner(view.getChildAt(it))?.let{return it}}
                return null
            }
            return android.view.inspector.WindowInspector.getGlobalWindowViews().filter{it.isShown}.flatMap{owner(it)?.getAllSemanticsNodes(mergingEnabled=false).orEmpty()}
                .filter{n->generateSequence(n.parent){it.parent}.none{it.config.isClearingSemantics}}
        }
        fun tagged(tag:String)=nodes().lastOrNull{it.config.getOrElse(SemanticsProperties.TestTag){""}==tag}
        fun scroll(y:Float){ui{nodes().firstOrNull{it.config.contains(SemanticsActions.ScrollBy)}?.config?.getOrNull(SemanticsActions.ScrollBy)?.action?.invoke(0f,y)};settle()}
        fun capture(name:String){
            lateinit var image:Bitmap;val done=CountDownLatch(1);var code=-1
            ui{image=Bitmap.createBitmap(activity!!.window.decorView.width,activity!!.window.decorView.height,Bitmap.Config.ARGB_8888)
                PixelCopy.request(activity!!.window,image,{code=it;done.countDown()},Handler(Looper.getMainLooper()))}
            check(done.await(5,TimeUnit.SECONDS)&&code==PixelCopy.SUCCESS)
            File(directory,"$name.png").outputStream().use{image.compress(Bitmap.CompressFormat.PNG,100,it)};image.recycle()
        }
        try{
            activity=runner.startActivitySync(Intent(runner.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            ui{activity!!.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);activity!!.setTurnScreenOn(true);activity!!.setShowWhenLocked(true)}
            runner.waitForIdleSync()
            val created=CountDownLatch(1);lateinit var editor:EditText;var actual:InputConnection?=null
            ui{
                editor=object:EditText(activity){
                    override fun onWindowFocusChanged(hasWindowFocus:Boolean){super.onWindowFocusChanged(hasWindowFocus);if(hasWindowFocus){requestFocus();context.getSystemService(InputMethodManager::class.java).showSoftInput(this,InputMethodManager.SHOW_IMPLICIT)}}
                    override fun onCreateInputConnection(info:EditorInfo):InputConnection?=super.onCreateInputConnection(info).also{actual=it;post{created.countDown()}}
                }
                editor.setText("甲乙");editor.setSelection(1)
                activity!!.setContentView(editor);editor.requestFocus()
                activity!!.getSystemService(InputMethodManager::class.java).showSoftInput(editor,InputMethodManager.SHOW_IMPLICIT)
            }
            check(created.await(10,TimeUnit.SECONDS)){"Owned editor did not obtain an input connection"};runner.waitForIdleSync()
            org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("Landroid/view/","Lcom/android/internal/inputmethod/","Lcom/android/internal/view/")
            lateinit var ref:InputNodeReference
            ui{val info=editor.createAccessibilityNodeInfo();try{
                val id=info.javaClass.getDeclaredMethod("getSourceNodeId").apply{isAccessible=true}.invoke(info) as Long
                ref=InputNodeReference(Process.myUid()/100000,editor.display.displayId,info.windowId,1,id.toString(),runner.targetContext.packageName)
            }finally{@Suppress("DEPRECATION")info.recycle()}}
            val type=Class.forName("com.hewei.hukori.hook.ApplicationInputConnection")
            val caller:()->Unit={check(Binder.getCallingUid()==Process.myUid())}
            val adapter=type.getDeclaredConstructor(Application::class.java,kotlin.jvm.functions.Function0::class.java).apply{isAccessible=true}.newInstance(runner.targetContext.applicationContext,caller)
            val execute=type.getDeclaredMethod("execute",String::class.java).apply{isAccessible=true}
            val borrow=type.getDeclaredMethod("connection",InputNodeReference::class.java).apply{isAccessible=true}
            ui{check(borrow.invoke(adapter,ref)===actual){"Adapter did not borrow served connection: focused=${editor.isFocused}, window=${editor.hasWindowFocus()}, attached=${editor.isAttachedToWindow}, reference=$ref"}}
            fun edit(text:String,operation:String="INSERT",cursor:String="AFTER"){
                val request=buildJsonObject{put("target",Wire.json.encodeToJsonElement(ref));put("command","text");put("text",text);put("operation",operation);put("cursor",cursor)}
                check(Wire.json.parseToJsonElement(execute.invoke(adapter,request.toString()) as String).jsonObject["accepted"]!!.jsonPrimitive.boolean)
            }
            edit("a👩🏽‍💻");ui{check(editor.text.toString()=="甲a👩🏽‍💻乙")}
            edit("末","APPEND","SELECT");ui{check(editor.text.toString()=="甲a👩🏽‍💻乙末");check(editor.selectionEnd-editor.selectionStart==1)}
            edit("完整","REPLACE");ui{check(editor.text.toString()=="完整")}
            val graphemes=InputTextSegments.split("á👩🏽‍💻🇨🇳",InputTextChunks.GRAPHEME,1);check(graphemes.size==3){graphemes.toString()}
            graphemes.forEach{edit(it)};ui{check(editor.text.toString()=="完整á👩🏽‍💻🇨🇳")}
            val stale=buildJsonObject{put("target",Wire.json.encodeToJsonElement(ref.copy(nodeId="0")));put("command","probe")}
            check(!Wire.json.parseToJsonElement(execute.invoke(adapter,stale.toString()) as String).jsonObject["available"]!!.jsonPrimitive.boolean)
            val cancelledId="owned-cancel-${System.nanoTime()}"
            execute.invoke(adapter,buildJsonObject{put("command","cancel");put("requestId",cancelledId)}.toString())
            val cancelled=buildJsonObject{put("target",Wire.json.encodeToJsonElement(ref));put("command","text");put("requestId",cancelledId);put("text","不应写入")}
            check(runCatching{execute.invoke(adapter,cancelled.toString())}.isFailure)
            val expired=JsonObject(cancelled+mapOf("requestId" to JsonPrimitive("expired"),"deadlineNanos" to JsonPrimitive(System.nanoTime()-1)))
            check(runCatching{execute.invoke(adapter,expired.toString())}.isFailure)
            ui{check(editor.text.toString()=="完整á👩🏽‍💻🇨🇳")}
            (adapter as AutoCloseable).close()
            // Original sampled callback ABI, exercised only with an owned local Binder and proxy.
            val loader=activity!!.classLoader
            val connectionType=Class.forName("android.view.accessibility.IAccessibilityInteractionConnection",false,loader)
            val callbackType=Class.forName("android.view.accessibility.IAccessibilityInteractionConnectionCallback",false,loader)
            val callbackStub=Class.forName("android.view.accessibility.IAccessibilityInteractionConnectionCallback\$Stub",false,loader)
            val resultMethod=callbackType.getMethod("setPerformAccessibilityActionResult",Boolean::class.javaPrimitiveType,Int::class.javaPrimitiveType).apply{isAccessible=true}
            val screenType=Class.forName("com.hewei.hukori.hook.SystemScreenConnection")
            val connection=screenType.getDeclaredConstructor(ClassLoader::class.java).apply{isAccessible=true}.newInstance(loader)
            val action=screenType.getDeclaredMethod("action",Any::class.java,Long::class.javaPrimitiveType,Int::class.javaPrimitiveType,Bundle::class.java,RunToken::class.java).apply{isAccessible=true}
            var reply=true;var wire=false;var actionCalls=0
            val endpoint=Proxy.newProxyInstance(connectionType.classLoader,arrayOf(connectionType)){_,method,args->
                if(method.name=="performAccessibilityAction"){
                    actionCalls++;check(args!![0]==42L && args[1]==16)
                    val target=if(wire)callbackStub.getMethod("asInterface",IBinder::class.java).invoke(null,(args[4] as IInterface).asBinder()) else args[4]
                    resultMethod.invoke(target,false,(args[3] as Int)+1)
                    resultMethod.invoke(target,reply,args[3])
                };null
            }
            for(transport in listOf(false,true)){wire=transport;for(accepted in listOf(false,true)){reply=accepted;check(action.invoke(connection,endpoint,42L,16,Bundle(),RunToken())==accepted)}}
            check(actionCalls==4)
            check(runCatching{action.invoke(connection,endpoint,42L,16,Bundle(),RunToken().apply{this.cancelled=true})}.isFailure);check(actionCalls==4)
            ui{activity!!.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(editor.windowToken,0)}
            val app=runner.targetContext.applicationContext as HukoriApplication;val repo=app.repository;val vm=HukoriViewModel(app)
            var renders=0;var advancedRenders=0;var selectionCancel=false
            for(definition in InputActions.definitions){
                val rule=RuleDefinition(id="input-owned-${java.util.UUID.randomUUID()}",name=definition.name,enabled=false,hook=null,automatic=false,actions=emptyList())
                repo.save(rule);val parent=repo.edits.open(rule.id,repo.getRule(rule.id),true)
                val original=NodeFragment(CapabilityKind.ACTION,node=definition.script!!.copy(id=java.util.UUID.randomUUID().toString()))
                var draft:NodeEditSession?=null
                try{
                    draft=repo.edits.beginNode(rule.id,original,InsertionTarget(CapabilityKind.ACTION))
                    for(mode in listOf(HukoriThemeMode.LIGHT,HukoriThemeMode.DARK,HukoriThemeMode.MONET_LIGHT,HukoriThemeMode.MONET_DARK)){
                        val drawn=CountDownLatch(1)
                        val editDraft=draft
                        ui{activity!!.setContent{HukoriAppTheme(themeMode=mode){
                            NodeConfigurationPage(vm,editDraft!!,back={},saved={},open={})
                            val view=LocalView.current
                            DisposableEffect(view,drawn){val listener=ViewTreeObserver.OnDrawListener{drawn.countDown()};view.viewTreeObserver.addOnDrawListener(listener);onDispose{view.post{if(view.viewTreeObserver.isAlive)view.viewTreeObserver.removeOnDrawListener(listener)}}}
                        }}}
                        check(drawn.await(10,TimeUnit.SECONDS)){"No draw: ${definition.name}/$mode"};runner.waitForIdleSync();capture("${definition.script!!.provider}-$mode");renders++
                    }
                    ui{check(nodes().any{n->n.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{it.text==definition.name}}){"Wrong input action page title"}}
                    if(definition.script!!.provider==InputActions.TEXT){
                        ui{
                            val field=requireNotNull(tagged("reference_input_输入文字"))
                            check(field.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("选择中的输入"))==true)
                        };settle()
                        ui{check(requireNotNull(tagged("reference_input_输入文字")).config[SemanticsActions.SetSelection].action?.invoke(1,3,false)==true)
                            check(requireNotNull(tagged("input_tools_输入文字")).config[SemanticsActions.OnClick].action?.invoke()==true)}
                        settle();ui{check(requireNotNull(tagged("reference_tools_close")).config[SemanticsActions.OnClick].action?.invoke()==true)};settle()
                        check(draft!!.value.node!!.configuration["text"]?.jsonPrimitive?.content=="选择中的输入")
                        // Closing a node while text selection is still present must not update its parent.
                        runBlocking{draft!!.discard()};ui{activity!!.setContent{HukoriAppTheme{Spacer(Modifier)}}};settle();check(parent.working.value.actions.isEmpty());selectionCancel=true
                        draft=repo.edits.beginNode(rule.id,original,InsertionTarget(CapabilityKind.ACTION))
                        val next=draft;ui{activity!!.setContent{HukoriAppTheme{NodeConfigurationPage(vm,next!!,back={},saved={},open={})}}};settle()
                    }
                    for(method in InputActions.methods.getValue(definition.script!!.provider)){
                        val settings=mapOf("method" to JsonPrimitive(method.name),"target" to JsonPrimitive(if(definition.script!!.provider==InputActions.TEXT || method==InputMethod.NODE)"NODE" else "POINT"),
                            "viewId" to JsonPrimitive("owned:id/editor"),"text" to JsonPrimitive("多段输入👩🏽‍💻"),"chunks" to JsonPrimitive("COUNT"),"chunkSize" to JsonPrimitive("2"),"pathMode" to JsonPrimitive("PATH"),"points" to JsonPrimitive("20,80\n50,50\n80,20"))
                        ui{draft!!.update(original.copy(node=original.node!!.copy(configuration=settings)))};settle();scroll(-100000f)
                        capture("${definition.script!!.provider}-${method.name}-advanced-top");scroll(100000f);capture("${definition.script!!.provider}-${method.name}-advanced-bottom");advancedRenders++
                    }
                    scroll(-100000f)
                    val values=mapOf("text" to JsonPrimitive("输入样本"),"target" to JsonPrimitive("NODE"),"viewId" to JsonPrimitive("sample:id/editor"))
                    ui{draft!!.update(original.copy(node=original.node!!.copy(configuration=values)))}
                    draft!!.validate();check(parent.working.value.actions.isEmpty())
                    val selected=InputPicker.selection(InputPickRequest(InputPickMode.POINT),ScreenSnapshot(capturedAt=1,capturedNanos=1,durationNanos=1,userId=0,displayId=0,generation=1,windows=emptyList(),nodes=emptyList()),listOf(InputPoint(50.0,80.0)))
                    check(selected.values["x"]!!.jsonPrimitive.double==50.0)
                    val edited=draft!!.value
                    runBlocking{draft!!.discard()};check(parent.working.value.actions.isEmpty())
                    ui{activity!!.setContent{HukoriAppTheme{Spacer(Modifier)}}};runner.waitForIdleSync()
                    check(parent.working.value.actions.isEmpty()) // focus disposal did not write the retired node
                    draft=repo.edits.beginNode(rule.id,original,InsertionTarget(CapabilityKind.ACTION));draft!!.update(edited)
                    runBlocking{draft!!.confirm()};check(parent.working.value.actions.size==1);check(repo.getRule(rule.id).actions.isEmpty())
                    runBlocking{parent.commit()}
                    val saved=repo.getRule(rule.id);check(saved.actions.single().configuration==values)
                    val roundtrip=CommandTransfer.materialize(CommandTransfer.parse(CommandTransfer.export(listOf(saved))))
                    check(roundtrip.rules.single().actions.single().configuration==values)
                }finally{runBlocking{draft?.takeUnless{it.closed}?.discard();if(!parent.closed)parent.discard()};repo.deleteRules(setOf(rule.id))}
            }
            File(directory,"result.json").writeText(buildJsonObject{put("actualServedConnection",true);put("unicodeGraphemes",true);put("insertReplaceAppendSelection",true);put("staleTargetRejected",true);put("renderedForms",renders);put("advancedMethodForms",advancedRenders);put("activeSelectionCancel",selectionCancel);put("expiredAndPreCancelledInputRejected",true);put("ownedNodeActionCallbackTransport",true);put("nodeDraftStorageTransfer",4);put("systemActionsTested",false);put("systemPickerWindowTested",false)}.toString())
            runner.finish(0,Bundle().apply{putString("stream","INPUT_ACTIONS_PASS ${directory.absolutePath}\n")})
        }catch(t:Throwable){File(directory,"failure.txt").writeText(t.stackTraceToString());runner.finish(1,Bundle().apply{putString("stream",t.stackTraceToString())})}
        finally{activity?.let{ui{it.finish()}}}
    }
}
