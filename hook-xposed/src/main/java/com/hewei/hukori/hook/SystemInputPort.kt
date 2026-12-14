package com.hewei.hukori.hook

import android.content.*
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import java.util.UUID
import java.util.concurrent.*
import kotlin.coroutines.resume

internal class SystemInputPort(private val context:Context,loader:ClassLoader,private val user:()->Int,
    private val screen:ScreenContentEngine,private val source:SystemScreenContent,private val peers:ScreenEnhancementBroker,
    private val selectTarget: (ScreenSnapshot, InputActionSpec, RunToken) -> ScreenNode?) : InputPort {
    private val eventsHolder=lazy {SystemInputEvents(context,loader)}
    private val events get()=eventsHolder.value
    private val contexts=HukoriUserContext(context)
    private val clipboardLock=java.util.concurrent.locks.ReentrantLock(true)
    private val deadlines=ScheduledThreadPoolExecutor(1){r->Thread(r,"hukori-input-events").apply{isDaemon=true}}.apply{
        removeOnCancelPolicy=true;setKeepAliveTime(10,TimeUnit.SECONDS);allowCoreThreadTimeOut(true)
    }
    override fun openChord(spec: KeyChordActionSpec, token: RunToken): KeyChordSession {
        token.check()
        val selectedUser = user()
        val route = events.prepare(InputMethod.KEYBOARD, spec.displayId.toInt(), mode = 1)
            ?: throw CapabilityUnavailable("当前输入服务不支持此显示屏的组合按键")
        return object : KeyChordSession {
            override fun uptimeMillis() = SystemClock.uptimeMillis()
            override fun send(event: ChordKeyEvent): Boolean {
                // Never prevent cleanup when scope/cancellation has changed.
                if(event.down) { token.check(); check(user() == selectedUser) { "组合按键所属用户已改变" } }
                return HukoriInputContracts.chordAcknowledgement(route.send(android.view.KeyEvent(event.downTime, event.eventTime,
                    if(event.down) android.view.KeyEvent.ACTION_DOWN else android.view.KeyEvent.ACTION_UP,
                    event.keyCode, 0, event.metaState, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD,
                    0, 0, android.view.InputDevice.SOURCE_KEYBOARD)))
            }
        }
    }
    override fun open(spec:InputActionSpec,token:RunToken):InputSession = openTarget(spec,token,null)
    override fun openGuarded(spec:InputActionSpec,token:RunToken,target:InputTargetGuard):InputSession = openTarget(spec,token,target)
    private fun openTarget(spec:InputActionSpec,token:RunToken,targetGuard:InputTargetGuard?):InputSession {
        val selectedUser=user()
        val query=spec.target.query();val lease=if(spec.target.kind==InputTargetKind.POINT)null else screen.acquire(query,token)
        try {
            val selected=if(spec.target.kind==InputTargetKind.POINT)null else InputTargetSnapshots().use { snapshots ->
                screen.observe("input-target:${UUID.randomUUID()}",query,snapshots::publish).use {
                    snapshots.publish(screen.read(query,token))
                    snapshots.awaitSelected(spec.target,token,targetGuard ?: InputTargetGuard { true }) { snapshot ->
                        token.check();check(user()==selectedUser && snapshot.userId==selectedUser) { "输入目标所属用户已改变" }
                        selectTarget(snapshot,spec,token).also {
                            token.check();check(user()==selectedUser) { "输入目标所属用户已改变" }
                        }
                    }
                }
            }
            var node=selected?.second
            if(spec.target.findParent && node!=null && spec.provider in setOf(InputActions.CLICK,InputActions.LONG_PRESS)){
                val index=requireNotNull(selected).first.nodes.associateBy{it.key};val seen=HashSet<String>()
                while(node!=null && !(if(spec.provider==InputActions.LONG_PRESS)node.longClickable else node.clickable) && seen.add(node.key)){
                    node=node.parentId?.let{index["${node!!.windowId}:${node!!.windowGeneration}:$it"]}
                };check(node!=null){"没有可操作的父控件"}
            }
            val ref=node?.let{InputTargetSelector.reference(requireNotNull(selected).first,it)}
            val display=requireNotNull(context.getSystemService(DisplayManager::class.java).getDisplay(spec.target.displayId)){"显示屏不可用"}
            val size=Point().also{ @Suppress("DEPRECATION") display.getRealSize(it) }
            check(user()==selectedUser) { "输入目标所属用户已改变" }
            return Session(spec,token,lease,ref,node,ScreenRect(0,0,size.x,size.y),selected?.first,targetGuard,selectedUser).also{it.prepare()}
        }catch(t:Throwable){lease?.close();throw t}
    }
    private inner class Session(private val spec:InputActionSpec,private val token:RunToken,private val lease:AutoCloseable?,
        override val target:InputNodeReference?,initial:ScreenNode?,override val bounds:ScreenRect,private var lastSnapshot:ScreenSnapshot?,
        private val targetGuard:InputTargetGuard?,private val selectedUser:Int):InputSession {
        private val clipboard by lazy {
            contexts.forUser(selectedUser).getSystemService(ClipboardManager::class.java)
        }
        override var node=initial;private set
        private var downTime=0L
        private var scrollLease:AutoCloseable?=null
        private var scrollFuture:CompletableFuture<Boolean>?=null
        private val inputScope=InputRequestScope()
        private var connectionBinding:PreparedInputBinding?=null
        private var nodeEditor:SystemNodeTextEditRoute?=null
        private var preparedEditAction:String?=null
        private var connectionPrepared=false
        private var scratch:MotionScratch?=null
        private var route:SystemInputEvents.Route?=null
        private val closed=java.util.concurrent.atomic.AtomicBoolean()
        fun prepare(){if((spec.provider==InputActions.TEXT || spec.provider in InputActions.editors) && spec.focus)focus()}
        private fun check(){token.check();check(selectedUser==user()){ "输入操作所属用户已改变" }
            check(targetGuard?.isReady(token)!=false){"输入目标 Activity 已变化"};token.check()}
        private fun supports(action:Int)=node?.actions?.containsKey(action.toString())==true
        private fun dispatch(method:InputMethod):Boolean {
            val prepared=events.prepare(method,spec.target.displayId) ?: return false
            if(route==null)route=prepared
            return true
        }
        override suspend fun available(method:InputMethod):Boolean=when(method){
            InputMethod.CONNECTION -> {
                if(!connectionPrepared) {
                    connectionBinding=target?.let { peers.prepareInput(it,inputScope,token,spec.editAction.takeIf { spec.provider in InputActions.editors }) }
                    connectionPrepared=true
                }
                connectionBinding!=null
            }
            InputMethod.SET_TEXT->node?.source=="SYSTEM_NODE" && supports(2097152) && !requireNotNull(node).password && spec.editorAction in setOf("NONE","ENTER") && (spec.editorAction!="ENTER" || dispatch(InputMethod.KEYBOARD))
            InputMethod.PASTE->node?.source=="SYSTEM_NODE" && supports(32768) && (spec.editorAction!="ENTER" || dispatch(InputMethod.KEYBOARD))
            InputMethod.KEYBOARD->node!=null && dispatch(method)
            InputMethod.NODE->node?.source=="SYSTEM_NODE" && when(spec.provider){InputActions.CLICK->supports(16);InputActions.LONG_PRESS->supports(32);else->node?.scrollable==true}
            InputMethod.TOUCH,InputMethod.MOUSE,InputMethod.WHEEL->dispatch(method)
            else->false
        }
        override fun refresh():ScreenNode {
            check();val ref=requireNotNull(target)
            if(ref.source=="SYSTEM_NODE")return source.inputNode(ref,token).also{check(it.visible && it.enabled){"输入目标已失效"};node=it}
            val current=screen.read(spec.target.query(),token);lastSnapshot=current
            check(current.userId==selectedUser)
            return requireNotNull(current.nodes.firstOrNull{it.id==ref.nodeId && it.windowId==ref.windowId && it.windowGeneration==ref.windowGeneration && it.visible && it.enabled}){"输入目标已失效"}.also{node=it}
        }
        override fun nodeAction(action:Int,arguments:Map<String,Any>):Boolean {
            check();val args=Bundle();arguments.forEach{(key,value)->when(value){is Int->args.putInt(key,value);is String->args.putCharSequence(key,value);else->error("不支持的节点参数")}}
            return source.inputAction(requireNotNull(target),action,args,token)
        }
        override fun canType(text:String)=events.canType(text)
        private fun focus(){
            val current=refresh()
            if(!current.focused){
                check(spec.focus){"目标未获得输入焦点"}
                val ref=requireNotNull(target);val focused=CompletableFuture<ScreenNode>()
                screen.observe("input-focus:${UUID.randomUUID()}",spec.target.query()){snapshot->
                    if(snapshot.userId==selectedUser)snapshot.nodes.firstOrNull{
                        it.id==ref.nodeId && it.windowId==ref.windowId && it.windowGeneration==ref.windowGeneration && it.focused && it.visible && it.enabled
                    }?.let{focused.complete(it)}
                }.use {
                    check(nodeAction(1)){"目标拒绝输入焦点"}
                    refresh().takeIf{it.focused}?.let{focused.complete(it)}
                    node=token.awaitCompletion(focused,TimeUnit.SECONDS.toNanos(3))
                }
            }
        }
        private fun selection(start:Int,end:Int)=check(nodeAction(131072,mapOf("ACTION_ARGUMENT_SELECTION_START_INT" to start,"ACTION_ARGUMENT_SELECTION_END_INT" to end))){"目标拒绝选区设置"}
        override suspend fun prepareEdit(action:String):InputMethod? {
            check();focus()
            val current=refresh()
            require(current.editable && current.focused){"文本编辑目标已改变"}
            require(!current.password || action !in setOf("COPY", "CUT")) { "密码输入框不支持复制或剪切" }
            val route=SystemNodeTextEditRoute.prepare(requireNotNull(target),current,action)
            nodeEditor=route
            preparedEditAction=action
            if(route!=null)return InputMethod.NODE
            return if(available(InputMethod.CONNECTION))InputMethod.CONNECTION else null
        }
        override suspend fun edit(action:String):Boolean {
            check();check(preparedEditAction==action){"文本编辑操作与准备结果不一致"};focus()
            // A selected node route never retries a false/failed/unknown submission through a peer.
            nodeEditor?.let { return it.execute(::refresh,::check,::nodeAction) }
            val current=refresh()
            require(current.editable && current.focused){"文本编辑目标已改变"}
            require(!current.password || action !in setOf("COPY", "CUT")) { "密码输入框不支持复制或剪切" }
            val binding = requireNotNull(connectionBinding) { "实际输入连接尚未准备" }
            val support = peers.input(binding, buildJsonObject { put("command", "probe"); put("editing", true); put("editAction", action) }, inputScope, token)
            check(support["available"]?.jsonPrimitive?.booleanOrNull == true) { "目标已失去焦点或不支持此文本编辑操作" }
            check((support["textEditing"] as? JsonPrimitive)?.intOrNull?.let { it >= ContentCommandCapabilities.MIN_RUNTIME_VERSION } == true) { "目标应用尚未加载支持文本编辑的应弦模块" }
            return peers.input(binding,buildJsonObject {
                put("command","edit");put("editAction",action)
            },inputScope,token)["accepted"]?.jsonPrimitive?.boolean ?: error("实际输入连接已失效")
        }
        override suspend fun prepareClipboardPaste(): Boolean = available(InputMethod.PASTE) &&
            supports(131072) && node?.password == false && node?.let {
                it.selectionStart in 0..it.text.orEmpty().length && it.selectionEnd in 0..it.text.orEmpty().length
            } == true
        override suspend fun pasteClipboard(expectedToken: String, text: String): Boolean =
            performText(InputMethod.PASTE, text, InputTextOperation.INSERT, InputCursor.AFTER, "NONE", false, text.length, expectedToken)
        override suspend fun text(method:InputMethod,text:String,operation:InputTextOperation,cursor:InputCursor,editorAction:String,restoreClipboard:Boolean,selectionLength:Int):Boolean =
            performText(method, text, operation, cursor, editorAction, restoreClipboard, selectionLength)
        private suspend fun performText(method:InputMethod,text:String,operation:InputTextOperation,cursor:InputCursor,editorAction:String,
            restoreClipboard:Boolean,selectionLength:Int,preparedClipboardToken:String? = null):Boolean {
            check();if(method!=InputMethod.SET_TEXT || spec.focus || editorAction!="NONE")focus()
            if(method==InputMethod.CONNECTION){
                val ref=requireNotNull(target)
                check()
                return peers.input(requireNotNull(connectionBinding) { "实际输入连接尚未准备" },buildJsonObject{put("command","text");put("text",text)
                    put("operation",operation.name);put("cursor",cursor.name);put("editorAction",editorAction);put("selectionLength",selectionLength)},inputScope,token)["accepted"]?.jsonPrimitive?.boolean ?: error("实际输入连接已失效")
            }
            check(editorAction in setOf("NONE","ENTER")){"此方式仅支持无后续动作或回车；编辑器动作请使用实际输入连接"}
            val current=refresh()
            check(!current.password || method!=InputMethod.SET_TEXT){"不能安全重写隐藏密码内容"}
            val value=current.text.orEmpty()
            check(operation!=InputTextOperation.INSERT || current.selectionStart in 0..value.length && current.selectionEnd in 0..value.length){"控件没有提供有效光标位置"}
            val start=when(operation){InputTextOperation.REPLACE->0;InputTextOperation.APPEND->value.length;else->minOf(current.selectionStart,current.selectionEnd)}
            val end=when(operation){InputTextOperation.REPLACE->value.length;InputTextOperation.APPEND->value.length;else->maxOf(current.selectionStart,current.selectionEnd)}
            val expected=value.substring(0,start)+text+value.substring(end)
            val accepted=when(method){
                InputMethod.SET_TEXT->nodeAction(2097152,mapOf("ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE" to expected))
                InputMethod.KEYBOARD->{selection(start,end);events.keys(text,requireNotNull(route)){check();check(refresh().focused){"输入目标已失去焦点"}}}
                InputMethod.PASTE -> {
                    selection(start,end)
                    if (preparedClipboardToken == null) paste(text,restoreClipboard)
                    else {
                        check()
                        fun isCurrent() = clipboard.primaryClipDescription?.extras
                            ?.getString(ClipboardHistoryCapture.SELF_WRITE_KEY) == preparedClipboardToken
                        check(isCurrent()) { "系统剪贴板已改变，未提交粘贴" }
                        val result = nodeAction(32768)
                        check(isCurrent()) { "粘贴期间系统剪贴板已改变，结果未确认；停止后续输入" }
                        result
                    }
                }
                else->error("输入方式不可用")
            }
            if(!accepted)return false
            // Never build a subsequent interval chunk from a stale pre-edit string.
            val updated=refresh();check(updated.text==expected){"文字已提交，控件转换了内容或结果尚未确认；停止后续输入"}
            val a=when(cursor){InputCursor.START->0;InputCursor.END->expected.length;InputCursor.AFTER->start+text.length;InputCursor.SELECT->(start+text.length-selectionLength).coerceAtLeast(0)}
            selection(a,if(cursor==InputCursor.SELECT)start+text.length else a)
            return editorAction!="ENTER" || events.enter(requireNotNull(route)){check()}
        }
        private fun paste(text:String,restore:Boolean):Boolean = token.withExecutionLock(clipboardLock) {
            check()
            val old=if(restore)clipboard.primaryClip else null
            val label="hukori-input:${UUID.randomUUID()}";val clip=ClipData.newPlainText(label,text)
            clipboard.setPrimaryClip(clip)
            var confirmed=false
            try {confirmed=nodeAction(32768);confirmed}
            finally {
                // A callback confirms consumption. A changed clipboard belongs to somebody else.
                if(restore && confirmed && clipboard.primaryClipDescription?.label?.toString()==label){
                    if(old!=null)clipboard.setPrimaryClip(old) else if(Build.VERSION.SDK_INT>=28)clipboard.clearPrimaryClip()
                    else clipboard.setPrimaryClip(ClipData.newPlainText("",""))
                }
            }
        }
        override fun motion(action:InputMotion):Boolean {
            if(action.phase!="CANCEL" && action.phase!="HOVER_EXIT"){check()
                if(action.phase=="DOWN" || action.phase=="HOVER_ENTER")downTime=SystemClock.uptimeMillis()}
            val buffer=scratch ?: events.borrow().also { scratch=it }
            return events.motion(action,requireNotNull(route),downTime,buffer)
        }
        override fun armScroll(){
            scrollLease?.close();val future=CompletableFuture<Boolean>();scrollFuture=future
            val ref=requireNotNull(target);lastSnapshot=screen.read(spec.target.query(),token);refresh()
            fun subtree(snapshot:ScreenSnapshot):List<ScreenNode>{
                val nodes=snapshot.nodes.filter{it.windowId==ref.windowId && it.windowGeneration==ref.windowGeneration}
                val children=nodes.groupBy{it.parentId};val ids=HashSet<String>();val queue=java.util.ArrayDeque<String>();queue.add(ref.nodeId)
                while(queue.isNotEmpty()){val id=queue.removeFirst();if(ids.add(id))children[id].orEmpty().forEach{queue.add(it.id)}}
                return nodes.filter{it.id in ids}
            }
            val before=subtree(requireNotNull(lastSnapshot));val armed=System.nanoTime()
            scrollLease=screen.observe("input-scroll:${UUID.randomUUID()}",spec.target.query()){snapshot->
                if(snapshot.capturedNanos>armed && snapshot.source!="EVENT_TEXT" && subtree(snapshot)!=before)future.complete(true)
            }
        }
        override suspend fun scrollChanged(timeoutMs:Long):Boolean=suspendCancellableCoroutine {continuation->
            val f=requireNotNull(scrollFuture);val deadline=deadlines.schedule({f.complete(false)},timeoutMs,TimeUnit.MILLISECONDS)
            continuation.invokeOnCancellation{deadline.cancel(false);f.cancel(false)}
            f.whenComplete{value,_->deadline.cancel(false);if(continuation.isActive)continuation.resume(value==true)}
        }
        override fun close(){
            nodeEditor=null;preparedEditAction=null
            if(!closed.compareAndSet(false,true))return
            inputScope.close()
            try { scrollFuture?.cancel(false);scrollLease?.close() }
            finally { connectionBinding=null }
        }
        override suspend fun awaitRetired() {
            inputScope.awaitRetired()
            try { lease?.close() } finally { scratch?.let { events.release(it) };scratch=null;route=null }
        }
    }
    override fun close(){deadlines.shutdown();if(eventsHolder.isInitialized())events.close()}
    override fun awaitClosed(timeoutMs:Long)=deadlines.awaitTermination(timeoutMs.coerceAtLeast(0),TimeUnit.MILLISECONDS)
}
