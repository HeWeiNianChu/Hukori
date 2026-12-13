package com.hewei.hukori.hook

import android.app.Application
import android.os.*
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ipc.IHukoriInputPeer
import com.hewei.hukori.ipc.IHukoriInputResult
import com.hewei.hukori.runtime.CapabilityUnavailable
import kotlinx.serialization.json.*
import kotlinx.coroutines.android.asCoroutineDispatcher
import java.util.concurrent.*

/** Borrows the actual served connection. Never creates an editor connection or guesses a session id. */
internal class ApplicationInputConnection(private val app:Application,private val main:Handler=Handler(Looper.getMainLooper()),private val enforceCaller:()->Unit={check(Binder.getCallingUid()==Process.SYSTEM_UID){"system_uid_required"}}) : AutoCloseable {
    private val queue=ApplicationInputQueue({ main.post(it) },{ main.removeCallbacks(it) },main.asCoroutineDispatcher().immediate)
    val endpoint:IHukoriInputPeer=object:IHukoriInputPeer.Stub() {
        override fun execute(requestId:String,payload:String,callback:IHukoriInputResult) {
            enforceCaller()
            submit(requestId,payload) { result ->
                val output=result.getOrElse { error -> buildJsonObject {
                    put("accepted",false);put("error",(error.message ?: "输入失败").take(512))
                }.toString() }
                callback.finished(requestId,output)
            }
        }
        override fun cancel(requestId:String) { enforceCaller();require(requestId.length in 1..128);queue.cancel(requestId) }
    }
    @Volatile private var closed=false
    private val imm=app.getSystemService(InputMethodManager::class.java)
    private val servedHolder=lazy {HukoriServedConnection(imm,View::class.java,InputConnection::class.java)}
    private val served get()=servedHolder.value
    private var composeEditor: Pair<Class<*>, Result<ComposeEditorBindings?>>? = null
    init {queue.whenDrained {if(servedHolder.isInitialized())served.clear();composeEditor=null}}
    private val id=AccessibilityNodeInfo::class.java.getDeclaredMethod("getSourceNodeId").apply{isAccessible=true}
    // Intentional Hook/framework contract lookup; existing preparation failure/optional handling stays active.
    @android.annotation.SuppressLint("SoonBlockedPrivateApi")
    private val virtualId = AccessibilityNodeInfo::class.java.getDeclaredMethod("getVirtualDescendantId", Long::class.javaPrimitiveType).apply { isAccessible = true }
    private class FocusedNode(val info: AccessibilityNodeInfo, val provider: android.view.accessibility.AccessibilityNodeProvider? = null) : AutoCloseable {
        override fun close() { @Suppress("DEPRECATION") info.recycle() }
    }
    /** A served View can host many virtual editors. Match the actual focused descendant. */
    private fun focusedNode(ref: InputNodeReference, view: View): FocusedNode? {
        fun matches(info: AccessibilityNodeInfo) = info.windowId == ref.windowId &&
            (id.invoke(info) as Long).toString() == ref.nodeId
        val host = view.createAccessibilityNodeInfo()
        if (runCatching { matches(host) }.getOrElse { @Suppress("DEPRECATION") host.recycle(); throw it })
            return FocusedNode(host)
        @Suppress("DEPRECATION") host.recycle()
        val provider = view.accessibilityNodeProvider ?: return null
        val focused = provider.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
        try {
            if (focused.isFocused && matches(focused)) return FocusedNode(focused, provider)
        } catch (error: Throwable) {
            @Suppress("DEPRECATION") focused.recycle()
            throw error
        }
        @Suppress("DEPRECATION") focused.recycle()
        return null
    }
    private fun target(ref:InputNodeReference, editing:Boolean=false, editingAction:String?=null):Pair<View,InputConnection>? {
        check(Looper.myLooper() === main.looper) { "输入目标必须在界面线程核对" }
        if(closed || ref.userId!=Process.myUid()/100000 || ref.packageName!=app.packageName)return null
        val pair=served.current() ?: return null
        val view=pair.first as View
        if(!view.isAttachedToWindow || view.handler?.looper !== main.looper || !view.isFocused || !view.hasWindowFocus() || view.display?.displayId!=ref.displayId)return null
        val node = focusedNode(ref, view) ?: return null
        node.use {
            if (editing && !node.info.isEditable) return null
            // Apply extraction protection to the editor, including virtual password nodes.
            if (editing && node.info.isPassword && editingAction in setOf("COPY", "CUT"))
                throw CapabilityUnavailable("密码输入框不支持复制或剪切")
        }
        val result=pair.second as InputConnection
        return view to result
    }
    /** View validation remains on UI; borrowed connection calls use their declared callback Looper. */
    private inner class ConnectionCalls(private val ref: InputNodeReference, private val connection: InputConnection,
                                       private val scope: ApplicationInputWork) {
        private var callback: Handler? = null
        suspend fun <T> call(editing: Boolean = false, action: String? = null, work: (InputConnection) -> T): T {
            scope.check()
            check(Looper.myLooper() === main.looper) { "输入目标核对应在界面线程执行" }
            check(target(ref, editing, action)?.second === connection) { "输入目标已改变；未提交下一步骤" }
            val binding = served.capture()?.takeIf { it.connection === connection }
                ?: error("实际输入连接已更换；未提交下一步骤")
            val looper = connection.handler?.looper ?: main.looper
            val handler = callback?.also { check(it.looper === looper) { "输入连接线程已变化；未提交下一步骤" } }
                ?: (if (looper === main.looper) main else Handler(looper)).also { callback = it }
            val invoke = {
                scope.check()
                check(Looper.myLooper() === looper && binding.isCurrent()) { "输入连接或所属线程已变化；未提交下一步骤" }
                work(connection)
            }
            return (if (looper === main.looper) invoke()
                else scope.onThread({ handler.post(it) }, { handler.removeCallbacks(it) }, invoke)).also {
                scope.check()
                check(Looper.myLooper() === main.looper) { "界面线程已退出；未提交下一步骤" }
            }
        }
        suspend fun state(editing: Boolean = false, action: String? = null): SelectionState? = call(editing, action) { c ->
            // Carry only immutable offsets/length, never a live Editable or a full text copy.
            c.getExtractedText(ExtractedTextRequest(), 0)?.let { value -> value.text?.let { text ->
                SelectionState(text.length, value.startOffset, value.partialStartOffset, value.selectionStart, value.selectionEnd)
            } }
        }
    }
    private data class SelectionState(val length: Int, val startOffset: Int, val partialStartOffset: Int,
                                     val selectionStart: Int, val selectionEnd: Int)
    private val selection by lazy { TextSelectionBindings() }
    private fun parse(payload:String):JsonObject {
        require(payload.length<=256*1024)
        return Wire.json.parseToJsonElement(payload).jsonObject
    }
    private fun submit(requestId:String,payload:String,reply:(Result<String>)->Unit) {
        val parsed=runCatching { parse(payload) }
        val request=parsed.getOrNull()
        val until=runCatching { minOf(request?.get("deadlineNanos")?.jsonPrimitive?.long ?: Long.MAX_VALUE,
            System.nanoTime()+TimeUnit.SECONDS.toNanos(3)) }.getOrElse { System.nanoTime() }
        queue.submitSuspending(requestId,until,{ scope -> executeOnMain(parsed.getOrThrow(),scope) },reply)
    }
    /** Compatibility entry for older system modules. New modules use the oneway endpoint. */
    fun execute(payload:String):String {
        enforceCaller()
        val request=parse(payload)
        val requestId=request["requestId"]?.jsonPrimitive?.content ?: java.util.UUID.randomUUID().toString()
        require(requestId.length in 1..128)
        if(request["command"]?.jsonPrimitive?.content=="cancel") { queue.cancel(requestId);return "{\"accepted\":true}" }
        val result=CompletableFuture<String>()
        submit(requestId,payload) { it.fold(result::complete,result::completeExceptionally) }
        return try { result.get(3,TimeUnit.SECONDS) }
        finally { if(!result.isDone)queue.cancel(requestId) }
    }
    private suspend fun executeOnMain(request:JsonObject,scope:ApplicationInputWork):String {
        val live = scope::check
        live()
        check(Looper.myLooper() === main.looper) { "输入请求未进入界面线程" }
        val ref=Wire.json.decodeFromJsonElement<InputNodeReference>(request.getValue("target"))
        val op=request["command"]?.jsonPrimitive?.content.orEmpty()
        // Only known layout unavailability in this side-effect-free probe permits AUTO selection.
        // Editing errors, cancellation and unknown outcomes keep their original failure contract.
        val editAction=request["editAction"]?.jsonPrimitive?.content.orEmpty()
        if(op=="probe") {
            val available=try {target(ref, request["editing"]?.jsonPrimitive?.booleanOrNull == true, editAction)!=null} catch(_:CapabilityUnavailable) {false}
            return buildJsonObject{put("available",available);put("textEditing",ContentCommandCapabilities.MIN_RUNTIME_VERSION)}.toString()
        }
        val selected=target(ref, op=="edit", editAction)
        val c=selected?.second
        check(c!=null){"目标已失去焦点或实际输入连接不可用"}
        val calls = ConnectionCalls(ref, c, scope)
        if(op=="edit") {
            val action=editAction
            if(action in setOf("START_SELECTION","STOP_SELECTION") && selected?.first is android.widget.TextView) {
                live();check(target(ref,true,action)?.second===c){"文本编辑目标已失去焦点"}
                selection.execute(selected.first as android.widget.TextView,action=="START_SELECTION")
                return "{\"accepted\":true}"
            }
            if (editVirtual(ref, requireNotNull(selected).first, c, action, live, calls)) return "{\"accepted\":true}"
            val ids=when(action) {
                "SELECT_ALL"->listOf(android.R.id.selectAll)
                "CUT"->listOf(android.R.id.cut)
                "COPY"->listOf(android.R.id.copy)
                "PASTE"->listOf(android.R.id.paste)
                "SELECT_ALL_PASTE"->listOf(android.R.id.selectAll,android.R.id.paste)
                "UNDO"->listOf(android.R.id.undo)
                "REDO"->listOf(android.R.id.redo)
                "START_SELECTION"->listOf(android.R.id.startSelectingText)
                "STOP_SELECTION"->listOf(android.R.id.stopSelectingText)
                else->error("未知文本编辑操作")
            }
            ids.forEachIndexed { index, actionId ->
                live()
                check(target(ref, true, action)?.second === c) { "文本编辑目标已改变；此前已提交 $index 个菜单步骤" }
                check(calls.call(true, action) { it.performContextMenuAction(actionId) }) { "第${index + 1}个文本编辑步骤未确认接受，可能已经执行；此前已确认 $index 个步骤，未重试" }
            }
            return "{\"accepted\":true}"
        }
        require(op=="text"){"未知输入命令"}
        val text=request["text"]?.jsonPrimitive?.content.orEmpty()
        val operation=InputTextOperation.valueOf(request["operation"]?.jsonPrimitive?.content ?: "INSERT")
        val cursor=InputCursor.valueOf(request["cursor"]?.jsonPrimitive?.content ?: "AFTER")
        val editor=request["editorAction"]?.jsonPrimitive?.content ?: "NONE"
        val selectionLength=request["selectionLength"]?.jsonPrimitive?.int ?: text.length
        var extracted=calls.state()
        if(operation!=InputTextOperation.INSERT || cursor!=InputCursor.AFTER)check(extracted!=null && extracted.startOffset==0 && extracted.partialStartOffset<0){"输入连接未提供完整选区，无法安全修改光标"}
        val original=extracted?.length ?: 0
        val start=when(operation){InputTextOperation.REPLACE->0;InputTextOperation.APPEND->original;else->minOf(extracted?.selectionStart ?: 0,extracted?.selectionEnd ?: 0)}
        val end=when(operation){InputTextOperation.REPLACE->original;InputTextOperation.APPEND->original;else->maxOf(extracted?.selectionStart ?: 0,extracted?.selectionEnd ?: 0)}
        live()
        // commitText replaces an active composing region even when the caret/selection
        // has moved elsewhere. All three operations address the configured selection,
        // so finish composition without changing text or the caret before committing.
        check(calls.call { it.finishComposingText() }){"输入连接拒绝结束组合输入；未提交文字"}
        live();check(target(ref,false)?.second===c){"文字提交前输入目标已改变"}
        if(operation!=InputTextOperation.INSERT) {
            check(calls.call { it.setSelection(start,end) }){"输入连接拒绝选区"}
            // setSelection may synchronously invoke app callbacks that move focus.
            live();check(target(ref,false)?.second===c){"选区已设置，文字提交前输入目标已改变；未提交文字"}
        }
        live();check(calls.call { it.commitText(text,1) }){"输入连接拒绝提交文字"}
        if(cursor!=InputCursor.AFTER){
            extracted=calls.state()
            check(extracted!=null && extracted.startOffset==0 && extracted.partialStartOffset<0){"文字已提交，无法确认最终光标"}
            val a=when(cursor){InputCursor.START->0;InputCursor.END->extracted.length;InputCursor.SELECT->(start+text.length-selectionLength).coerceAtLeast(0);else->start+text.length}
            live();check(target(ref,false)?.second===c){"文字已提交，输入目标已改变；未调整光标"}
            check(calls.call { it.setSelection(a,if(cursor==InputCursor.SELECT)start+text.length else a) }){"文字已提交，光标设置被拒绝"}
        }
        live()
        if(editor!="NONE")check(target(ref,false)?.second===c){"文字已提交，输入目标已改变；未提交编辑器动作"}
        check(editor=="NONE" || calls.call { editor(it,editor) }){"文字已提交，编辑器动作被拒绝"}
        return "{\"accepted\":true}"
    }
    /** Verified virtual editor routes avoid menu implementations that mutate and still return false. */
    private suspend fun editVirtual(ref: InputNodeReference, view: View, connection: InputConnection,
                            action: String, live: () -> Unit, calls: ConnectionCalls): Boolean {
        if (action !in setOf("SELECT_ALL", "STOP_SELECTION", "COPY", "CUT", "PASTE", "SELECT_ALL_PASTE", "UNDO", "REDO", "START_SELECTION")) return false
        val initial = focusedNode(ref, view) ?: throw CapabilityUnavailable("文本编辑目标已改变")
        var descendant = -1
        val provider = initial.use {
            descendant = virtualId.invoke(null, id.invoke(it.info) as Long) as Int
            it.provider
        } ?: return false
        if (action in setOf("UNDO", "REDO", "START_SELECTION", "STOP_SELECTION")) {
            val cached = composeEditor?.takeIf { it.first === view.javaClass }
                ?: (view.javaClass to runCatching { ComposeEditorBindings.prepare(view) }).also { composeEditor = it }
            val binding = cached.second.getOrNull()
            if (binding?.supports(action) == true) {
                binding.execute(view, descendant, action) {
                    live()
                    check(target(ref, true, action)?.second === connection) { "文本编辑目标已改变；未提交编辑操作" }
                }
                return true
            }
            // No operation has been submitted: retain the checked generic stop-selection
            // route for editors whose private state contract is unavailable.
            if (action != "STOP_SELECTION") {
                if (cached.second.isFailure) throw CapabilityUnavailable("Compose 编辑契约未匹配：${cached.second.exceptionOrNull()?.message}")
                if (binding != null) throw CapabilityUnavailable("目标 Compose 编辑器未提供该操作的完整契约")
                return false
            }
        }
        fun submit(accessibilityAction: Int) {
            live()
            check(target(ref, true, action)?.second === connection) { "文本编辑目标已改变；未重试" }
            val current = focusedNode(ref, view) ?: throw CapabilityUnavailable("文本编辑目标已改变")
            current.use {
                check(it.provider === provider) { "文本编辑节点提供方已改变" }
                if (it.info.actionList.none { advertised -> advertised.id == accessibilityAction })
                    throw CapabilityUnavailable("目标未提供该文本编辑操作")
                val childId = virtualId.invoke(null, id.invoke(it.info) as Long) as Int
                check(provider.performAction(childId, accessibilityAction, null)) {
                    "目标未确认文本编辑操作，可能已经执行；未重试"
                }
            }
        }
        suspend fun select(all: Boolean) {
            live()
            check(target(ref, true, action)?.second === connection) { "文本编辑目标已改变；未调整选区" }
            // Accessibility text may be clipped, and its offsets may refer to a different
            // representation. Read and write selection through the same served connection.
            val state = calls.state(true, action)
            check(state != null && state.startOffset == 0 && state.partialStartOffset < 0) {
                "输入连接未提供完整编辑文本与选区；未调整选区"
            }
            val end = if (all) state.length else state.selectionEnd
            check(end in 0..state.length) { "目标未提供有效选区" }
            live()
            check(target(ref, true, action)?.second === connection) { "文本编辑目标已改变；未调整选区" }
            check(calls.call(true, action) { it.setSelection(if (all) 0 else end, end) }) {
                "目标未确认选区操作，可能已经执行；未重试"
            }
            live()
            check(target(ref, true, action)?.second === connection) { "选区已提交，目标已改变；未重试" }
        }
        when (action) {
            "SELECT_ALL" -> select(true)
            "STOP_SELECTION" -> select(false)
            "COPY" -> submit(AccessibilityNodeInfo.ACTION_COPY)
            "CUT" -> submit(AccessibilityNodeInfo.ACTION_CUT)
            "PASTE" -> submit(AccessibilityNodeInfo.ACTION_PASTE)
            "SELECT_ALL_PASTE" -> {
                select(true)
                live()
                check(target(ref, true, action)?.second === connection) { "全选已提交，目标已改变；未粘贴" }
                val state = calls.state(true, action)
                check(state != null && state.startOffset == 0 && state.partialStartOffset < 0 &&
                    minOf(state.selectionStart, state.selectionEnd) == 0 &&
                    maxOf(state.selectionStart, state.selectionEnd) == state.length) {
                    "全选已提交，完整选区尚未确认；未粘贴、未重试"
                }
                submit(AccessibilityNodeInfo.ACTION_PASTE)
            }
        }
        return true
    }
    private fun editor(c:InputConnection,action:String):Boolean=when(action){
        "NONE"->true
        "ENTER"->{val time=SystemClock.uptimeMillis();val down=android.view.KeyEvent(time,time,android.view.KeyEvent.ACTION_DOWN,android.view.KeyEvent.KEYCODE_ENTER,0)
            var accepted=false
            try { accepted=c.sendKeyEvent(down) }
            finally { check(c.sendKeyEvent(android.view.KeyEvent.changeAction(down,android.view.KeyEvent.ACTION_UP))){"回车键释放被拒绝"} }
            accepted}
        else->c.performEditorAction(when(action){"DONE"->EditorInfo.IME_ACTION_DONE;"GO"->EditorInfo.IME_ACTION_GO;"NEXT"->EditorInfo.IME_ACTION_NEXT;"PREVIOUS"->EditorInfo.IME_ACTION_PREVIOUS;"SEARCH"->EditorInfo.IME_ACTION_SEARCH;"SEND"->EditorInfo.IME_ACTION_SEND;else->error("未知编辑器动作")})
    }
    fun isIdle()=queue.isIdle()
    fun whenDrained(callback:()->Unit)=queue.whenDrained(callback)
    fun awaitClosed(timeoutMs:Long)=queue.awaitClosed(timeoutMs)
    override fun close(){closed=true;queue.close()}
}
