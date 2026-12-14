package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import java.util.concurrent.*
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.*
import kotlin.random.Random

/** Platform bindings live for one action; shared services remain owned by the platform. */
interface InputPort : AutoCloseable {
    fun open(spec: InputActionSpec, token: RunToken): InputSession
    /** Guarded targets must also be checked at each platform submission boundary. */
    fun openGuarded(spec: InputActionSpec, token: RunToken, target: InputTargetGuard): InputSession =
        throw CapabilityUnavailable("此输入端口没有目标 Activity 校验契约")
    fun openChord(spec: KeyChordActionSpec, token: RunToken): KeyChordSession = throw CapabilityUnavailable("组合按键不可用")
    override fun close() {}
    fun awaitClosed(timeoutMs:Long):Boolean=true
}
interface InputSession : AutoCloseable {
    val target: InputNodeReference?
    val bounds: ScreenRect
    val node: ScreenNode?
    suspend fun available(method: InputMethod): Boolean
    fun refresh(): ScreenNode
    fun nodeAction(action: Int, arguments: Map<String, Any> = emptyMap()): Boolean
    suspend fun text(method: InputMethod, text: String, operation: InputTextOperation, cursor: InputCursor,
        editorAction: String, restoreClipboard: Boolean, selectionLength: Int): Boolean
    /** Opt-in route that consumes an already-written clip without replacing it again. */
    suspend fun prepareClipboardPaste(): Boolean = false
    suspend fun pasteClipboard(expectedToken: String, text: String): Boolean =
        throw CapabilityUnavailable("当前输入端不支持已写入剪贴板的粘贴")
    /** Select an operation-specific route before submission; legacy ports retain their connection route. */
    suspend fun prepareEdit(action: String): InputMethod? =
        if (available(InputMethod.CONNECTION)) InputMethod.CONNECTION else null
    suspend fun edit(action: String): Boolean = throw CapabilityUnavailable("当前输入端不支持文本编辑")
    fun canType(text: String): Boolean
    /** True means the input dispatcher accepted this event, not that the application changed state. */
    fun motion(action: InputMotion): Boolean
    /** Wait for a real scroll/content event following the preceding action. Never polls. */
    suspend fun scrollChanged(timeoutMs: Long): Boolean
    fun armScroll()
    /** Actual remote exit, distinct from cancellation of the caller. */
    suspend fun awaitRetired() {}
    override fun close()
}
data class InputMotion(val phase: String, val point: InputPoint, val mouse: Boolean = false,
    val button: String = "PRIMARY", val horizontal: Double = 0.0, val vertical: Double = 0.0)
class InputActionFailure(val phase: String, val completed: Int, message: String, cause: Throwable? = null) :
    IllegalStateException("$message（阶段：$phase，已完成：$completed）", cause)

/** Bounded input work, display ordering, independent cancellation and explicit business timing. */
class InputRuntime(private val port: InputPort, private val guard: (RunToken) -> Unit = {}) : AutoCloseable {
    private val workerHere=ThreadLocal<Boolean>()
    private fun thread(task:Runnable,name:String)=Thread({ workerHere.set(true);try { task.run() } finally { workerHere.remove() } },name).apply { isDaemon=true }
    private val executor = ThreadPoolExecutor(0, 4, 10, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>(64),
        { r -> thread(r,"hukori-input") }, ThreadPoolExecutor.AbortPolicy())
    // Core workers may time out; coroutine delays release their worker.
    private val dispatcher = executor.apply { corePoolSize = 4; allowCoreThreadTimeOut(true) }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val deadlines = ScheduledThreadPoolExecutor(1) { r -> thread(r,"hukori-input-deadline") }.apply {
        removeOnCancelPolicy=true;setKeepAliveTime(10,TimeUnit.SECONDS);allowCoreThreadTimeOut(true)
    }
    private val lock=Any()
    private data class Lane(var tail:CompletableDeferred<Unit> = CompletableDeferred(Unit),var owners:Int=0)
    private val lanes=HashMap<Int,Lane>()
    private val tokens=HashSet<RunToken>()
    private val recordings=HashSet<Int>()
    @Volatile private var closed=false
    private val disposed=java.util.concurrent.atomic.AtomicBoolean()
    private val portClosed=CompletableFuture<Unit>()
    fun isIdle()=synchronized(lock){tokens.isEmpty() && recordings.isEmpty()}
    /** Same physical display cannot record and inject, including queued native input. */
    fun reserveRecording(displayId:Int):AutoCloseable {
        synchronized(lock) { check(!closed);check(displayId !in recordings && displayId !in lanes) { "BUSY: 显示屏正在执行输入或录制" };recordings+=displayId }
        val released=java.util.concurrent.atomic.AtomicBoolean()
        return AutoCloseable { if(released.compareAndSet(false,true)) { synchronized(lock) { recordings.remove(displayId) };disposeIfIdle() } }
    }
    fun register(handlers: CapabilityHandlers, host: RuntimeHost) {
        InputActions.providers.forEach { provider -> handlers.registerPrepared(provider, { node ->
            InputActions.parse(node, deferred=true, validatePatterns=false)
            PreparedScript { bindings, token ->
                token.check(); host.checkScope(token.executionScope)
                // Resolve here, while command-parameter/variable invocation identity is still installed.
                execute(InputActions.resolve(node,RuntimeInputReferences(host,bindings),validatePatterns=false),token)
            }
        }, ConditionHandler { error("输入动作不能作为条件") }) }
        handlers.registerPrepared(KeyChordAction.PROVIDER, { node ->
            val configured = KeyChordAction.parse(node).also { KeyChordAction.validate(it, deferred = true) }
            PreparedScript { bindings, token ->
                token.check(); host.checkScope(token.executionScope)
                execute(KeyChordAction.resolve(configured, RuntimeInputReferences(host, bindings)), token)
            }
        }, ConditionHandler { error("组合按键不能作为条件") })
    }
    fun execute(spec: InputActionSpec, parent: RunToken, target: InputTargetGuard? = null,
        preserveClipboard: Boolean = false, clipboardToken: String? = null): PendingAction = executeOnDisplay(spec.target.displayId, parent) { token, failed ->
        val session = if (target == null) port.open(spec, token) else port.openGuarded(spec, token, target)
        withInputSession(session, { session.awaitRetired() }, failed) { perform(spec, session, token, preserveClipboard, clipboardToken) }
    }
    /** Blocking platform worker entry; timeout cancels only this input, not the tool session. */
    fun executeAndWait(spec: InputActionSpec, parent: RunToken, target: InputTargetGuard, timeoutMs: Long): Any? {
        require(timeoutMs in 1..86_400_000)
        parent.check()
        val operation = RunToken().apply {
            executionScope = parent.executionScope
            deadlineNanos = minOf(parent.deadlineNanos, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs))
        }
        val cancellation = parent.onCancellation { operation.cancelled = true }
        try { return operation.awaitCompletion(execute(spec, operation, target).future) }
        finally { operation.cancelled = true; cancellation.close() }
    }
    fun execute(spec: KeyChordActionSpec, parent: RunToken): PendingAction {
        KeyChordAction.validate(spec)
        return executeOnDisplay(spec.displayId.toInt(), parent) { token, failed ->
            val session = port.openChord(spec, token)
            withInputSession(session, { session.awaitRetired() }, failed) {
                KeyChordExecution.perform(spec, session) { token.check(); guard(token) }
            }
        }
    }
    private suspend fun withInputSession(session: AutoCloseable, retired: suspend () -> Unit, failed: (Throwable) -> Unit, work: suspend () -> Any): Any {
        var failure: Throwable? = null
        try { return work() }
        catch(t: Throwable) { failure = t; failed(t); throw t }
        finally {
            // Keep the display lane until actual exit, even after cancellation.
            var cleanup: Throwable? = null
            try { session.close() } catch(t: Throwable) { cleanup = t; failed(t) }
            try { withContext(NonCancellable) { retired() } }
            catch(t: Throwable) { if(cleanup == null) cleanup = t else cleanup.addSuppressed(t) }
            cleanup?.let { if(failure == null) throw it else failure.addSuppressed(it) }
        }
    }
    /** Native input, screen-tool input, key chords and replay share one display lane. */
    fun executeOnDisplay(displayId: Int, parent: RunToken, action: suspend (RunToken, (Throwable) -> Unit) -> Any?): PendingAction {
        parent.check();guard(parent)
        val token=RunToken().apply { executionScope=parent.executionScope;deadlineNanos=parent.deadlineNanos }
        val result=CompletableFuture<Any?>()
        val retirement=CompletableFuture<Unit>()
        val turn=CompletableDeferred<Unit>()
        val (lane,previous)=synchronized(lock) { check(!closed);check(displayId !in recordings) { "BUSY: 显示屏正在录制" };check(tokens.size<32){"输入动作队列已满"};tokens+=token
            val lane=lanes.getOrPut(displayId){Lane()};val previous=lane.tail
            lane.owners++;lane.tail=turn;lane to previous }
        val running=java.util.concurrent.atomic.AtomicReference<Job?>()
        val localCancellation=token.onCancellation {result.completeExceptionally(CancellationException("输入动作已取消"));running.get()?.cancel()}
        val cancellation=parent.onCancellation { token.cancelled=true }
        val deadline=if(token.deadlineNanos!=Long.MAX_VALUE)deadlines.schedule({
            result.completeExceptionally(DeadlineExceeded());token.cancelled=true
        },(token.deadlineNanos-System.nanoTime()).coerceAtLeast(0),TimeUnit.NANOSECONDS) else null
        val job=scope.launch(start=CoroutineStart.LAZY) {
            try {
                previous.await();token.check();guard(token)
                result.complete(action(token) { result.completeExceptionally(it) })
            } catch(t:Throwable) {result.completeExceptionally(t)}
        }
        running.set(job)
        job.invokeOnCompletion { error ->
            if(error!=null)result.completeExceptionally(error)
            cancellation.close();localCancellation.close();deadline?.cancel(false)
            // A cancelled queued request cannot let its successor overtake a still-running predecessor.
            previous.invokeOnCompletion {
                turn.complete(Unit)
                synchronized(lock){tokens.remove(token);if(--lane.owners==0)lanes.remove(displayId,lane)}
                retirement.complete(Unit)
                disposeIfIdle()
            }
        }
        if(token.cancelled)job.cancel() else job.start()
        return PendingAction(result, retirement) {token.cancelled=true;result.completeExceptionally(CancellationException("输入动作已取消"));job.cancel()}
    }
    private suspend fun perform(spec:InputActionSpec,s:InputSession,token:RunToken,preserveClipboard:Boolean,clipboardToken:String?):Any {
        if (clipboardToken != null) {
            require(clipboardToken.isNotBlank() && !preserveClipboard && spec.provider == InputActions.TEXT &&
                spec.method == InputMethod.AUTO && spec.chunks == InputTextChunks.ALL &&
                spec.operation == InputTextOperation.INSERT && spec.cursor == InputCursor.AFTER &&
                spec.editorAction == "NONE" && !spec.restoreClipboard) { "已写入剪贴板的输入配置无效" }
        }
        var completed=0;var submitted=false;var stopReason="COMPLETED"
        fun check(){token.check();guard(token)}
        fun accepted(value:Boolean){if(!value)throw InputActionFailure(if(submitted)"PARTIAL" else "REJECTED",completed,"目标拒绝了输入操作");submitted=true}
        suspend fun interval(){check();val ms=if(spec.intervalMinMs==spec.intervalMaxMs)spec.intervalMinMs else Random.nextLong(spec.intervalMinMs,spec.intervalMaxMs+1);if(ms>0)delay(ms);check()}
        val editing=spec.provider in InputActions.editors
        val method=if(editing) s.prepareEdit(spec.editAction) ?: error("当前目标不支持此文本编辑操作，尚未提交操作")
            else if(spec.method!=InputMethod.AUTO)spec.method else when(spec.provider){
                InputActions.TEXT -> when {
                    s.available(InputMethod.CONNECTION) -> InputMethod.CONNECTION
                    clipboardToken != null && s.prepareClipboardPaste() -> InputMethod.PASTE
                    s.available(InputMethod.SET_TEXT) -> InputMethod.SET_TEXT
                    else -> null
                }
                else -> listOf(InputMethod.NODE,InputMethod.TOUCH).firstOrNull { s.available(it) }
            } ?: throw InputTargetUnavailable("当前目标没有可用的输入方式")
        if (preserveClipboard && (spec.provider != InputActions.TEXT || method !in setOf(InputMethod.CONNECTION, InputMethod.SET_TEXT)))
            throw CapabilityUnavailable("当前输入方式无法保持原剪贴板")
        if(!editing)check(s.available(method)){"当前目标不支持 ${method.name}，尚未提交操作"}
        val mouse=method==InputMethod.MOUSE || method==InputMethod.WHEEL
        var pressed=false;var hovering=false
        var last=spec.target.point
        fun move(phase:String,p:InputPoint=last,h:Double=0.0,v:Double=0.0){check();last=p
            // Mark ownership before the call: a lost reply can still have delivered DOWN/HOVER_ENTER.
            if(phase=="DOWN")pressed=true
            if(phase=="HOVER_ENTER")hovering=true
            accepted(s.motion(InputMotion(phase,p,mouse,spec.mouseButton,h,v)))
            if(phase=="UP" || phase=="CANCEL")pressed=false
            if(phase=="HOVER_EXIT")hovering=false
        }
        fun targetPoint():InputPoint {
            if(s.target!=null)s.refresh()
            return InputTargetSelector.point(spec.target,s.bounds,s.node)
        }
        try {
            check()
            when(spec.provider){
                InputActions.EDIT_FOCUSED,InputActions.EDIT_NODE -> { accepted(s.edit(spec.editAction));completed++ }
                InputActions.TEXT -> {
                    if(method==InputMethod.KEYBOARD)check(s.canType(spec.text)){"键盘无法表示这些字符，请使用文本或输入连接方式"}
                    val parts=InputTextSegments.split(spec.text,spec.chunks,spec.chunkSize)
                    require(parts.size<=10000 && parts.all{it.length<=65536}){"输入分段超过预算：每段最多 65536 字符、最多 10000 段"}
                    require((parts.size-1).toLong()*spec.intervalMaxMs<=86_400_000){"输入间隔总时间超过一天"}
                    parts.forEachIndexed { index,text ->
                        check()
                        if (method == InputMethod.PASTE && clipboardToken != null) {
                            accepted(s.pasteClipboard(clipboardToken, text))
                        } else {
                            accepted(s.text(method,text,if(index==0)spec.operation else InputTextOperation.INSERT,
                                if(index==parts.lastIndex)spec.cursor else InputCursor.AFTER,
                                if(index==parts.lastIndex)spec.editorAction else "NONE",spec.restoreClipboard,if(index==parts.lastIndex)spec.text.length else text.length))
                        }
                        completed++
                        if(index<parts.lastIndex)interval()
                    }
                }
                InputActions.CLICK,InputActions.LONG_PRESS -> repeat(spec.count){index ->
                    check()
                    if(method==InputMethod.NODE)accepted(s.nodeAction(if(spec.provider==InputActions.LONG_PRESS)32 else 16))
                    else {
                        val p=targetPoint();if(method==InputMethod.MOUSE)move("HOVER_ENTER",p)
                        move("DOWN",p);delay(if(spec.provider==InputActions.LONG_PRESS)spec.durationMs else spec.pressMs);move("UP")
                        if(method==InputMethod.MOUSE)move("HOVER_EXIT")
                    }
                    completed++;if(index<spec.count-1)interval()
                }
                InputActions.SWIPE -> when(method){
                    InputMethod.TOUCH -> {
                        var prepared:PreparedInputPath?=null
                        repeat(spec.count){index ->
                            if(s.target!=null)s.refresh()
                            val points=InputPaths.resolve(spec,s.bounds,s.node)
                            val path=prepared?.takeIf { it.points==points } ?: PreparedInputPath(points).also { prepared=it }
                            move("DOWN",points.first());val start=System.nanoTime()
                            val samples=ceil(spec.durationMs*spec.sampleHz/1000.0).toInt().coerceAtLeast(1)
                            for(i in 1..samples){
                                val target=start+TimeUnit.MILLISECONDS.toNanos(spec.durationMs)*i/samples
                                val wait=(target-System.nanoTime())/1_000_000;if(wait>0)delay(wait)
                                move("MOVE",path.at(i.toDouble()/samples,spec.curve))
                            }
                            move("UP",points.last());completed++;if(index<spec.count-1)interval()
                        }
                    }
                    InputMethod.WHEEL -> {
                        move("HOVER_ENTER",targetPoint())
                        repeat(spec.count){index ->
                            val amount=spec.wheelStep*(if(spec.direction in setOf(InputDirection.DOWN,InputDirection.LEFT))-1 else 1)
                            move("SCROLL",p=targetPoint(),h=if(spec.direction in setOf(InputDirection.LEFT,InputDirection.RIGHT))amount else 0.0,
                                v=if(spec.direction in setOf(InputDirection.UP,InputDirection.DOWN))amount else 0.0)
                            completed++;if(index<spec.count-1)interval()
                        };move("HOVER_EXIT")
                    }
                    InputMethod.NODE -> {
                        val edge=spec.direction in setOf(InputDirection.TOP,InputDirection.BOTTOM)
                        val until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(spec.scrollTimeoutMs)
                        val action=when(spec.direction){InputDirection.UP->16908344;InputDirection.DOWN->16908346;InputDirection.LEFT->16908345;InputDirection.RIGHT->16908347;InputDirection.FORWARD,InputDirection.BOTTOM->4096;InputDirection.BACKWARD,InputDirection.TOP->8192;InputDirection.POSITION->16908343}
                        val args=if(spec.direction==InputDirection.POSITION)mapOf("android.view.accessibility.action.ARGUMENT_ROW_INT" to spec.row,"android.view.accessibility.action.ARGUMENT_COLUMN_INT" to spec.column)else emptyMap()
                        var boundary=false
                        for(index in 0 until if(edge)spec.maxScrolls else spec.count){
                            check();if(System.nanoTime()>=until)throw InputActionFailure("PARTIAL",completed,"滚动截止时间已到")
                            s.armScroll();val ok=s.nodeAction(action,args)
                            if(!ok){if(edge){boundary=true;stopReason="NO_FURTHER_SCROLL_ACCEPTED";break}else accepted(false)}
                            submitted=true;completed++
                            if(edge || index<spec.count-1){
                                val remaining=TimeUnit.NANOSECONDS.toMillis(until-System.nanoTime()).coerceAtLeast(1)
                                if(!s.scrollChanged(minOf(remaining,3000)))throw InputActionFailure("UNKNOWN",completed,"滚动已提交，未收到目标变化事件")
                                s.refresh()
                                if(!edge)interval()
                            }
                        }
                        if(edge && !boundary)throw InputActionFailure("PARTIAL",completed,"达到滚动次数上限，尚未确认边界")
                    }
                    else -> error("不支持的滑动方式")
                }
            }
            check()
            return mapOf("method" to method.name,"target" to (s.target?.let {CapabilityRules.plain(Wire.json.encodeToJsonElement(InputNodeReference.serializer(),it))} ?: mapOf("displayId" to spec.target.displayId,"x" to last.x,"y" to last.y)),
                "completed" to completed,"stopReason" to stopReason,"status" to when {
                    spec.provider in InputActions.editors -> "SUBMITTED"
                    method in setOf(InputMethod.TOUCH,InputMethod.MOUSE,InputMethod.WHEEL,InputMethod.KEYBOARD) -> "DISPATCHED"
                    else -> "CONFIRMED"
                })
        } catch(t:Throwable){
            if(t is InputActionFailure || t is CancellationException || t is DeadlineExceeded)throw t
            throw InputActionFailure(if(submitted)"PARTIAL_OR_UNKNOWN" else "NOT_SUBMITTED_OR_UNKNOWN",completed,t.message ?: "输入失败",t)
        } finally {
            // Cleanup ignores the cancelled execution token and never triggers a new gesture.
            var cleanup:Throwable?=null
            if(pressed)runCatching {check(s.motion(InputMotion("CANCEL",last,method==InputMethod.MOUSE,spec.mouseButton))){"取消按压被拒绝"}}.onFailure{cleanup=it}
            if(hovering)runCatching {check(s.motion(InputMotion("HOVER_EXIT",last,true,spec.mouseButton))){"结束悬停被拒绝"}}.onFailure{if(cleanup==null)cleanup=it else cleanup!!.addSuppressed(it)}
            cleanup?.let {throw InputActionFailure("CLEANUP_UNKNOWN",completed,it.message.orEmpty(),it)}
        }
    }
    fun cancelAll(){synchronized(lock){tokens.toList()}.forEach{it.cancelled=true}}
    private fun disposeIfIdle(){if(closed && isIdle() && disposed.compareAndSet(false,true)){
        deadlines.shutdown();executor.shutdown()
        try { port.close();portClosed.complete(Unit) } catch(t:Throwable) { portClosed.completeExceptionally(t) }
    }}
    fun awaitClosed(timeoutMs:Long):Boolean {
        if(workerHere.get()==true)return false
        workerHere.remove()
        if(!closed)return false
        val until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0))
        fun remaining()=(until-System.nanoTime()).coerceAtLeast(0)
        if(!executor.awaitTermination(remaining(),TimeUnit.NANOSECONDS) || !deadlines.awaitTermination(remaining(),TimeUnit.NANOSECONDS))return false
        try { portClosed.get(remaining(),TimeUnit.NANOSECONDS) } catch(_:TimeoutException) { return false }
        return port.awaitClosed(TimeUnit.NANOSECONDS.toMillis(remaining()))
    }
    override fun close(){synchronized(lock){closed=true};cancelAll();scope.cancel();disposeIfIdle()}
}

object InputPaths {
    fun resolve(spec:InputActionSpec,display:ScreenRect,node:ScreenNode?):List<InputPoint>{
        if(spec.points.isNotEmpty())return spec.points.map {InputTargetSelector.point(spec.target,display,node,it)}
        val center=InputTargetSelector.point(spec.target,display,node)
        val area=if(spec.target.space==InputCoordinateSpace.NODE_PERCENT)requireNotNull(node?.visibleRegions?.maxByOrNull{it.width.toLong()*it.height} ?: node?.boundsInScreen)else display
        val vertical=spec.direction in setOf(InputDirection.UP,InputDirection.DOWN)
        val distance=if(spec.target.space==InputCoordinateSpace.PIXEL)spec.distance else (if(vertical)area.height-1 else area.width-1)*spec.distance/100
        val sign=if(spec.direction in setOf(InputDirection.UP,InputDirection.LEFT))-1 else 1
        val a=InputPoint(center.x-if(vertical)0.0 else sign*distance/2,center.y-if(vertical)sign*distance/2 else 0.0)
        val b=InputPoint(center.x+if(vertical)0.0 else sign*distance/2,center.y+if(vertical)sign*distance/2 else 0.0)
        return listOf(a,b).also {points->require(points.all{it.x>=area.left&&it.x<area.right&&it.y>=area.top&&it.y<area.bottom}){"滑动轨迹超出目标范围"}}
    }
    fun at(points:List<InputPoint>,progress:Double,curve:InputCurve):InputPoint = PreparedInputPath(points).at(progress,curve)
}

/** Immutable geometry, prepared once per unchanged gesture. Two-point paths need no lengths. */
class PreparedInputPath(points:List<InputPoint>) {
    val points:List<InputPoint> = points.toList()
    private val cumulative:DoubleArray?
    init {
        require(points.size>=2)
        cumulative=if(points.size==2)null else DoubleArray(points.size).also { lengths ->
            for(i in 1..points.lastIndex) lengths[i]=lengths[i-1]+hypot(points[i].x-points[i-1].x,points[i].y-points[i-1].y)
        }
    }
    fun at(progress:Double,curve:InputCurve):InputPoint {
        val t=progress.coerceIn(0.0,1.0)
        val f=when(curve){InputCurve.LINEAR->t;InputCurve.EASE_IN->t*t;InputCurve.EASE_OUT->1-(1-t)*(1-t);InputCurve.EASE_IN_OUT->t*t*(3-2*t)}
        val lengths=cumulative
        var segment=0
        var q=f
        if(lengths!=null) {
            val distance=f*lengths.last()
            var low=1;var high=lengths.lastIndex
            while(low<high) { val mid=(low+high) ushr 1;if(lengths[mid]>=distance)high=mid else low=mid+1 }
            segment=low-1
            val length=lengths[low]-lengths[segment]
            q=if(length==0.0)0.0 else (distance-lengths[segment])/length
        }
        val a=points[segment];val b=points[segment+1]
        return InputPoint(a.x+(b.x-a.x)*q,a.y+(b.y-a.y)*q)
    }
}
