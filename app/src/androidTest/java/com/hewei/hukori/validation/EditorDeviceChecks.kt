package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.ScriptEditorActivity
import com.hewei.hukori.ui.editor.*
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.EditorSearcher
import io.github.rosemoe.sora.lang.completion.snippet.parser.CodeSnippetParser
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.*
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Uses only the isolated editorcheck application, its database and harmless text. */
object EditorDeviceChecks {
    @JvmStatic fun run(runner:Instrumentation, profile:Boolean=false) {
        val results=JSONArray();val failures=JSONArray();val timings=JSONArray()
        val output=File(runner.targetContext.getExternalFilesDir(null),"editor-${System.currentTimeMillis()}").apply{mkdirs()}
        var activity:Activity?=null
        var model:EditorSession?=null
        fun ui(action:()->Unit){var failure:Throwable?=null;runner.runOnMainSync{try{action()}catch(e:Throwable){failure=e}};failure?.let{throw it}}
        fun test(name:String,action:()->Unit){try{action();results.put(name)}catch(e:Throwable){failures.put(JSONObject().put("name",name).put("error",android.util.Log.getStackTraceString(e)))}}
        fun locate(view:View):CodeEditor? {
            if(view is CodeEditor)return view
            if(view is ViewGroup)repeat(view.childCount){locate(view.getChildAt(it))?.let{return it}}
            return null
        }
        fun editor():CodeEditor {var found:CodeEditor?=null;ui{found=locate(activity!!.window.decorView)};return requireNotNull(found)}
        try {
            check(runner.targetContext.packageName.startsWith("com.hewei.hukori.") && runner.targetContext.packageName.endsWith(".editorcheck"))
            val app=runner.targetContext.applicationContext as HukoriApplication
            val repo=app.repository
            val node=ScriptNode(id="owned-editor-node",source="var value = 2;\nconsole.log(value);\n")
            val rule=RuleDefinition(id="owned-editor-rule",name="Editor validation",hook=null,actions=listOf(node))
            repo.save(rule)
            runBlocking { repo.edits.obtain(rule.id).declineRecovery() }
            activity=runner.startActivitySync(Intent(runner.targetContext,ScriptEditorActivity::class.java)
                .putExtra("draftKey",rule.id).putExtra("nodeId",node.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val deadline=SystemClock.elapsedRealtime()+15000
            while(SystemClock.elapsedRealtime()<deadline){var ready=false;ui{ready=locate(activity!!.window.decorView)!=null};if(ready)break;Thread.sleep(50)}
            ui { activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            val view=editor()
            ui{model=ViewModelProvider(activity as ScriptEditorActivity)[EditorSession::class.java]}
            val session=requireNotNull(model)
            test("sora_content_owned_by_session"){ui{check(view.text===session.content);check(view.text.toString()==node.source)}}
            test("ime_chinese_undo_and_immediate_snapshot"){
                ui{
                    view.setSelection(0,0)
                    val input=view.onCreateInputConnection(EditorInfo())!!
                    input.setComposingText("中文",1);input.commitText("中文",1);input.finishComposingText()
                    check(view.text.toString().startsWith("中文"))
                    view.undo();check(!view.text.toString().startsWith("中文"));view.redo()
                }
                val latest=runBlocking(Dispatchers.Main){session.currentNode()}
                check(latest.source.startsWith("中文"))
            }
            test("language_switch_preserves_text_history_and_selection"){
                val original=view.text.toString()
                for(language in Language.entries){ui{session.updateNode(session.node.value.copy(language=language))};runner.waitForIdleSync();ui{check(view.text.toString()==original);check(view.canUndo())}}
                ui{session.updateNode(session.node.value.copy(language=Language.JS))};runner.waitForIdleSync()
            }
            test("line_comments_are_one_undo_step"){
                var before=""
                ui{view.setSelectionRegion(0,0,1,view.text.getColumnCount(1));before=view.text.toString();view.toggleLineComment(Language.JS);check(view.text.getLineString(0).startsWith("//"));view.undo();check(view.text.toString()==before)}
            }
            test("snippet_placeholders"){
                ui{view.setSelection(view.lineCount-1,0);view.snippetController.startSnippet(view.cursor.left,CodeSnippetParser.parse("if (\${1:condition}) {\n    \$0\n}"));check(view.snippetController.isInSnippet());view.snippetController.shiftToNextTabStop();view.snippetController.stopSnippet()}
            }
            test("search_panel_empty_query_stop_and_invalid_regex_do_not_crash") {
                fun find(node: android.view.accessibility.AccessibilityNodeInfo?, label: String): android.view.accessibility.AccessibilityNodeInfo? {
                    if (node == null) return null
                    if (node.isVisibleToUser && (node.contentDescription?.toString() == label || node.text?.toString() == label || node.viewIdResourceName == label)) return node
                    repeat(node.childCount) { find(node.getChild(it), label)?.let { found -> return found } }
                    return null
                }
                fun click(label: String) {
                    var target: android.view.accessibility.AccessibilityNodeInfo? = null
                    val until = SystemClock.elapsedRealtime() + 4000
                    while (target == null && SystemClock.elapsedRealtime() < until) {
                        target = find(runner.uiAutomation.rootInActiveWindow, label)
                        if (target == null) Thread.sleep(50)
                    }
                    var item = requireNotNull(target) { "Missing $label" }
                    while (!item.isClickable) item = requireNotNull(item.parent)
                    check(item.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
                    Thread.sleep(600)
                }
                repeat(3) {
                    click("查找")
                    ui { check(!view.searcher.hasQuery()) }
                    click("editor_shortcut_SEARCH")
                }
                click("查找")
                ui {
                    view.searcher.search("value", EditorSearcher.SearchOptions(EditorSearcher.SearchOptions.TYPE_NORMAL, false))
                }
                Thread.sleep(200)
                ui { view.searcher.stopSearch() }
                val until = SystemClock.elapsedRealtime() + 4000
                var field: android.view.accessibility.AccessibilityNodeInfo? = null
                fun editable(node: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? {
                    if (node == null) return null
                    if (node.isEditable && node.className?.toString()?.contains("EditText") == true) return node
                    repeat(node.childCount) { editable(node.getChild(it))?.let { found -> return found } }
                    return null
                }
                while (field == null && SystemClock.elapsedRealtime() < until) { field = editable(runner.uiAutomation.rootInActiveWindow); if (field == null) Thread.sleep(50) }
                check(requireNotNull(field).performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "value") }))
                Thread.sleep(400)
                click("普通"); click("正则")
                field?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "[") })
                Thread.sleep(400)
                ui { check(!view.isReleased) }
                click("editor_shortcut_SEARCH")
            }
            test("regex_search_replace"){
                ui{view.searcher.search("value",EditorSearcher.SearchOptions(EditorSearcher.SearchOptions.TYPE_REGULAR_EXPRESSION,false))}
                Thread.sleep(350);ui{check(view.searcher.matchedPositionCount==2);view.searcher.gotoNext();view.searcher.replaceCurrentMatch("result");view.searcher.stopSearch()}
            }
            test("editor_preferences_and_diagnostics"){
                ui{session.updatePreferences(session.preferences.value.copy(minimap=true,wordwrap=false,whitespace=true));session.diagnostics.value=listOf(SourceDiagnostic(1,1,"owned diagnostic"))}
                runner.waitForIdleSync();ui{check(view.props.showMinimap);check(!view.isWordwrap);check(view.diagnostics!=null)}
                ui{session.updatePreferences(session.preferences.value.copy(minimap=false,wordwrap=true))}
            }
            test("theme_switch_preserves_selection_and_history") {
                val original=repo.appearance.value
                ui{view.setSelection(1,3);repo.appearance.value=original.copy(themeMode="DARK")}
                runner.waitForIdleSync();ui{check(view.text===session.content&&view.canUndo());check(view.cursor.leftLine==1&&view.cursor.leftColumn==3)}
                ui{repo.appearance.value=original};runner.waitForIdleSync()
            }
            test("editor_cursor_and_handles_follow_live_accent") {
                val original = repo.appearance.value
                var first = 0
                ui { repo.appearance.value = original.copy(themeMode = "MONET_LIGHT", accentColorHex = "#006D39") }
                runner.waitForIdleSync(); SystemClock.sleep(250)
                ui {
                    first = view.colorScheme.getColor(io.github.rosemoe.sora.widget.schemes.EditorColorScheme.SELECTION_INSERT)
                    check(first == view.colorScheme.getColor(io.github.rosemoe.sora.widget.schemes.EditorColorScheme.SELECTION_HANDLE))
                    repo.appearance.value = original.copy(themeMode = "MONET_LIGHT", accentColorHex = "#B94073")
                }
                runner.waitForIdleSync(); SystemClock.sleep(250)
                ui {
                    val second = view.colorScheme.getColor(io.github.rosemoe.sora.widget.schemes.EditorColorScheme.SELECTION_INSERT)
                    check(first != second) { "Cursor ignored the changed theme accent" }
                    check(second == view.colorScheme.getColor(io.github.rosemoe.sora.widget.schemes.EditorColorScheme.SELECTION_HANDLE))
                    repo.appearance.value = original
                }
                runner.waitForIdleSync()
            }
            test("shortx_function_colors_and_hukori_keywords") {
                val original = repo.appearance.value
                val originalText = view.text.toString()
                try {
                    ui {
                        repo.appearance.value = original.copy(themeMode = "LIGHT")
                        view.text.replace(0, view.text.length, "importPackage(android.content);\nimportClass(android.app.Activity);\nvar value = true;")
                    }
                    runner.waitForIdleSync(); SystemClock.sleep(700)
                    fun firstColor(line: Int): Int {
                        val span = requireNotNull(view.styles?.spans?.read()?.getSpansOnLine(line)?.firstOrNull())
                        return view.colorScheme.getColor(span.foregroundColorId)
                    }
                    ui {
                        check(firstColor(0) == android.graphics.Color.parseColor("#AA3731")) { "importPackage is not a red function" }
                        check(firstColor(1) == firstColor(0))
                        check(firstColor(2) != firstColor(0)) { "var was misclassified as a function" }
                        repo.appearance.value = original.copy(themeMode = "DARK")
                    }
                    runner.waitForIdleSync(); SystemClock.sleep(500)
                    ui { check(firstColor(0) == android.graphics.Color.parseColor("#FFC66D")) }
                } finally {
                    ui { view.text.replace(0, view.text.length, originalText); repo.appearance.value = original }
                    runner.waitForIdleSync()
                }
            }
            test("hook_expression_uses_same_document_and_preserves_context_key") {
                val key="owned-hook-editor-${System.nanoTime()}"
                val hookRule=RuleDefinition(id=key,name="Expression fixture",hook=HookSpec(mode=HookMode.MUTATE,expressions=listOf(HookExpression("param.result","resultContext"))))
                repo.save(hookRule)
                val hookSession=EditorSession()
                try {
                    runBlocking(Dispatchers.Main) {
                        hookSession.initialize(runner.targetContext,repo,key,null,false,0)
                        check(hookSession.isHookExpression&&hookSession.node.value.language==Language.MVEL)
                        hookSession.content.replace(0,hookSession.content.length,"param.setResult(3);");hookSession.changed();hookSession.save()
                    }
                    val saved=repo.edits.find(key)!!.working.value.hook!!.expressions.single()
                    check(saved==HookExpression("param.setResult(3);","resultContext"))
                } finally {androidx.lifecycle.ViewModelStore().apply {put("hook",hookSession);clear()}}
            }
            test("debounced_durable_snapshot"){
                runBlocking(Dispatchers.Main){session.flush()}
                val source=runBlocking(Dispatchers.Main){session.currentNode().source}
                val recovered=com.hewei.hukori.data.CommandEditStore(runner.targetContext,repo).obtain(rule.id)
                check(recovered.working.value.actions.single().source==node.source)
                check(recovered.recovery.value!!.nodes.values.single().value.source==source)
            }
            test("offline_checkpoint_and_fresh_session_recovery") {
                ui { repo.connection.value=com.hewei.hukori.data.StoreConnectionState.READ_ONLY_CACHE;view.text.insert(0,0,"// offline\n") }
                runner.waitForIdleSync();ui { check(view.isEditable) }
                runBlocking(Dispatchers.Main) { session.flush() }
                check(session.notice.value.isEmpty())
                val recovered=com.hewei.hukori.data.CommandEditStore(runner.targetContext,repo).obtain(rule.id)
                check(recovered.working.value.actions.single().source==node.source)
                check(recovered.recovery.value!!.nodes.values.single().value.source==view.text.toString())
                ui { repo.connection.value=com.hewei.hukori.data.StoreConnectionState.CONNECTED }
                runBlocking(Dispatchers.Main) { session.flush() }
            }
            test("stale_runtime_error_does_not_move_selection") {
                val step=StepRecord(node.id,Language.JS,false,RunStatus.FAILED,0,sourceDigest="old",diagnostic=SourceDiagnostic(1,1,"old failure"))
                check(runBlocking(Dispatchers.Main){session.showRuntimeError(step)}==null)
            }
            test("native_edit_path_1k_8k_32k_and_long_line"){
                ui {session.updatePreferences(EditorPreferences())};runner.waitForIdleSync()
                for(baseline in listOf(true,false)) {
                    // Controlled baseline: the previous native wrapping/ligature settings and
                    // per-keystroke full JSON conversion, using the same grammar and geometry.
                    var legacy:CodeEditor?=null
                    if(baseline)ui {
                        legacy=CodeEditor(activity!!).apply {
                            setTextSize(15f);setWordwrap(true);setEditorLanguage(SoraLanguages.create(Language.JS,false,emptyList(),EditorPreferences()))
                            subscribeEvent(io.github.rosemoe.sora.event.ContentChangeEvent::class.java){_,_->Wire.json.encodeToString(node.copy(source=text.toString()))}
                        }
                        activity!!.addContentView(legacy,ViewGroup.LayoutParams(view.width,view.height))
                    }
                    val measured=legacy ?: view
                    for(size in listOf(1024,8192,32700))for(longLine in listOf(false,true)){
                        val source=if(longLine)"//"+"x".repeat(size-2)else "var x=1;\n".repeat(size/9).take(size)
                        ui{measured.text.replace(0,measured.text.length,source)};Thread.sleep(350);runner.waitForIdleSync()
                        val samples=ArrayList<Long>()
                        repeat(40){ui{val start=System.nanoTime();measured.text.insert(0,0,"x");measured.text.delete(0,1);samples+=(System.nanoTime()-start)}}
                        samples.sort();timings.put(JSONObject().put("baseline",baseline).put("characters",size).put("long_line",longLine).put("edit_pair_p50_us",samples[20]/1000).put("edit_pair_p95_us",samples[38]/1000))
                        if(profile&&!baseline&&longLine&&size==32700) {
                            val sampling=java.util.concurrent.atomic.AtomicBoolean(true)
                            val stacks=java.util.concurrent.ConcurrentHashMap<String,Int>()
                            val sampler=Thread {
                                while(sampling.get()) {
                                    val stack=Looper.getMainLooper().thread.stackTrace.joinToString("\n")
                                    stacks.merge(stack,1,Int::plus)
                                    Thread.sleep(2)
                                }
                            }.apply {start()}
                            repeat(20){ui{measured.text.insert(0,0,"x");measured.text.delete(0,1)}}
                            sampling.set(false);sampler.join(2000)
                            File(output,"long-line-stacks.txt").writeText(stacks.entries.sortedByDescending{it.value}.joinToString("\n\n"){"${it.value} samples\n${it.key}"})
                        }
                    }
                    legacy?.let {ui{(it.parent as ViewGroup).removeView(it);it.release()}}
                }
                ui{view.text.replace(0,view.text.length,node.source);view.setSelection(1,4)}
            }
            test("rotation_retains_session_and_undo"){
                val monitor=runner.addMonitor(ScriptEditorActivity::class.java.name,null,false)
                ui{activity!!.recreate()}
                val replacement=runner.waitForMonitorWithTimeout(monitor,10000)
                runner.removeMonitor(monitor)
                if(replacement!=null)activity=replacement
                Thread.sleep(500)
                ui{check(ViewModelProvider(activity as ScriptEditorActivity)[EditorSession::class.java]===session)}
                check(editor().text===session.content)
                val rotated=editor();ui {check(rotated.cursor.leftLine==1 && rotated.cursor.leftColumn==4)}
            }
            runner.waitForIdleSync()
            test("hardware_rendered_editor_capture") {
                val captured=java.util.concurrent.CountDownLatch(1)
                var status=-1
                val bitmap=android.graphics.Bitmap.createBitmap(activity!!.window.decorView.width,activity!!.window.decorView.height,android.graphics.Bitmap.Config.ARGB_8888)
                ui { android.view.PixelCopy.request(activity!!.window,bitmap,{result->status=result;captured.countDown()},Handler(Looper.getMainLooper())) }
                check(captured.await(3,java.util.concurrent.TimeUnit.SECONDS)&&status==android.view.PixelCopy.SUCCESS){"PixelCopy status=$status"}
                File(output,"editor.png").outputStream().use {bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
            }
            test("save_reads_latest_text"){
                val latestEditor=editor();ui{latestEditor.text.insert(0,0,"// latest\n")}
                runBlocking(Dispatchers.Main){session.save()}
                val saved=session.command.working.value
                check(saved.actions.single().source.startsWith("// latest\n"))
            }
        } catch(e:Throwable){failures.put(JSONObject().put("name","startup").put("error",android.util.Log.getStackTraceString(e)))}
        finally {
            activity?.let{ui{it.finish()}}
            File(output,"result.json").writeText(JSONObject().put("passed",results).put("failed",failures).put("timings",timings).toString(2))
            runner.finish(if(failures.length()==0)Activity.RESULT_OK else Activity.RESULT_CANCELED,Bundle().apply{
                putString("resultDir",output.absolutePath);putInt("passed",results.length());putInt("failed",failures.length());putString("failures",failures.toString())
            })
        }
    }
}
