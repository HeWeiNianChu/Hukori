// Frozen 837ca5d baseline for owned-process comparison. Names/provider registration differ; isolated tokens retain the default user scope.
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import java.util.concurrent.*
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.*
import kotlin.random.Random

/** Platform bindings live for one action; shared services remain owned by the platform. */
interface BaselineInputPort : AutoCloseable {
    fun open(spec: InputActionSpec, token: RunToken): BaselineInputSession
    override fun close() {}
}
interface BaselineInputSession : AutoCloseable {
    val target: InputNodeReference?
    val bounds: ScreenRect
    val node: ScreenNode?
    fun available(method: InputMethod): Boolean
    fun refresh(): ScreenNode
    fun nodeAction(action: Int, arguments: Map<String, Any> = emptyMap()): Boolean
    fun text(method: InputMethod, text: String, operation: InputTextOperation, cursor: InputCursor,
        editorAction: String, restoreClipboard: Boolean, selectionLength: Int): Boolean
    fun canType(text: String): Boolean
    /** True means the input dispatcher accepted this event, not that the application changed state. */
    fun motion(action: BaselineInputMotion): Boolean
    /** Wait for a real scroll/content event following the preceding action. Never polls. */
    suspend fun scrollChanged(timeoutMs: Long): Boolean
    fun armScroll()
    override fun close()
}
data class BaselineInputMotion(val phase: String, val point: InputPoint, val mouse: Boolean = false,
    val button: String = "PRIMARY", val horizontal: Double = 0.0, val vertical: Double = 0.0)
class BaselineInputActionFailure(val phase: String, val completed: Int, message: String, cause: Throwable? = null) :
    IllegalStateException("$message（阶段：$phase，已完成：$completed）", cause)

/** Bounded input work, display ordering, independent cancellation and explicit business timing. */
class BaselineInputRuntime(private val port: BaselineInputPort, private val guard: (RunToken) -> Unit = {}) : AutoCloseable {
    private val executor = ThreadPoolExecutor(0, 4, 10, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>(64),
        { r -> Thread(r, "hukori-input").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
    // Core workers may time out; coroutine delays release their worker.
    private val dispatcher = executor.apply { corePoolSize = 4; allowCoreThreadTimeOut(true) }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val deadlines = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "hukori-input-deadline").apply { isDaemon=true } }.apply {
        removeOnCancelPolicy=true;setKeepAliveTime(10,TimeUnit.SECONDS);allowCoreThreadTimeOut(true)
    }
    private val lock=Any()
    private data class Lane(var tail:CompletableDeferred<Unit> = CompletableDeferred(Unit),var owners:Int=0)
    private val lanes=HashMap<Int,Lane>()
    private val tokens=HashSet<RunToken>()
    @Volatile private var closed=false
    private val disposed=java.util.concurrent.atomic.AtomicBoolean()
    fun isIdle()=synchronized(lock){tokens.isEmpty()}
    fun execute(spec: InputActionSpec, parent: RunToken): PendingAction {
        parent.check();guard(parent)
        val token=RunToken().apply { deadlineNanos=parent.deadlineNanos }
        val result=CompletableFuture<Any?>()
        val turn=CompletableDeferred<Unit>()
        val (lane,previous)=synchronized(lock) { check(!closed);check(tokens.size<32){"输入动作队列已满"};tokens+=token
            val lane=lanes.getOrPut(spec.target.displayId){Lane()};val previous=lane.tail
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
                val output=port.open(spec,token).use { session -> perform(spec,session,token) }
                result.complete(output)
            } catch(t:Throwable) {result.completeExceptionally(t)}
        }
        running.set(job)
        job.invokeOnCompletion { error ->
            if(error!=null)result.completeExceptionally(error)
            cancellation.close();localCancellation.close();deadline?.cancel(false)
            // A cancelled queued request cannot let its successor overtake a still-running predecessor.
            previous.invokeOnCompletion {
                turn.complete(Unit)
                synchronized(lock){tokens.remove(token);if(--lane.owners==0)lanes.remove(spec.target.displayId,lane)}
                disposeIfIdle()
            }
        }
        if(token.cancelled)job.cancel() else job.start()
        return PendingAction(result) {token.cancelled=true;result.completeExceptionally(CancellationException("输入动作已取消"));job.cancel()}
    }
    private suspend fun perform(spec:InputActionSpec,s:BaselineInputSession,token:RunToken):Any {
        var completed=0;var submitted=false;var stopReason="COMPLETED"
        fun check(){token.check();guard(token)}
        fun accepted(value:Boolean){if(!value)throw BaselineInputActionFailure(if(submitted)"PARTIAL" else "REJECTED",completed,"目标拒绝了输入操作");submitted=true}
        suspend fun interval(){check();val ms=if(spec.intervalMinMs==spec.intervalMaxMs)spec.intervalMinMs else Random.nextLong(spec.intervalMinMs,spec.intervalMaxMs+1);if(ms>0)delay(ms);check()}
        val method=if(spec.method!=InputMethod.AUTO)spec.method else when(spec.provider){
            InputActions.TEXT -> listOf(InputMethod.CONNECTION,InputMethod.SET_TEXT).firstOrNull(s::available)
            else -> listOf(InputMethod.NODE,InputMethod.TOUCH).firstOrNull(s::available)
        } ?: error("当前目标没有可用的输入方式")
        check(s.available(method)){"当前目标不支持 ${method.name}，尚未提交操作"}
        var pressed=false;var hovering=false
        var last=spec.target.point
        fun move(phase:String,p:InputPoint=last,h:Double=0.0,v:Double=0.0){check();last=p
            // Mark ownership before the call: a lost reply can still have delivered DOWN/HOVER_ENTER.
            if(phase=="DOWN")pressed=true
            if(phase=="HOVER_ENTER")hovering=true
            accepted(s.motion(BaselineInputMotion(phase,p,method in setOf(InputMethod.MOUSE,InputMethod.WHEEL),spec.mouseButton,h,v)))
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
                InputActions.TEXT -> {
                    if(method==InputMethod.KEYBOARD)check(s.canType(spec.text)){"键盘无法表示这些字符，请使用文本或输入连接方式"}
                    val parts=InputTextSegments.split(spec.text,spec.chunks,spec.chunkSize)
                    require(parts.size<=10000 && parts.all{it.length<=65536}){"输入分段超过预算：每段最多 65536 字符、最多 10000 段"}
                    require((parts.size-1).toLong()*spec.intervalMaxMs<=86_400_000){"输入间隔总时间超过一天"}
                    parts.forEachIndexed { index,text ->
                        check()
                        accepted(s.text(method,text,if(index==0)spec.operation else InputTextOperation.INSERT,
                            if(index==parts.lastIndex)spec.cursor else InputCursor.AFTER,
                            if(index==parts.lastIndex)spec.editorAction else "NONE",spec.restoreClipboard,if(index==parts.lastIndex)spec.text.length else text.length))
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
                        repeat(spec.count){index ->
                            if(s.target!=null)s.refresh()
                            val points=BaselineInputPaths.resolve(spec,s.bounds,s.node)
                            move("DOWN",points.first());val start=System.nanoTime()
                            val samples=ceil(spec.durationMs*spec.sampleHz/1000.0).toInt().coerceAtLeast(1)
                            for(i in 1..samples){
                                val target=start+TimeUnit.MILLISECONDS.toNanos(spec.durationMs)*i/samples
                                val wait=(target-System.nanoTime())/1_000_000;if(wait>0)delay(wait)
                                move("MOVE",BaselineInputPaths.at(points,i.toDouble()/samples,spec.curve))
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
                            check();if(System.nanoTime()>=until)throw BaselineInputActionFailure("PARTIAL",completed,"滚动截止时间已到")
                            s.armScroll();val ok=s.nodeAction(action,args)
                            if(!ok){if(edge){boundary=true;stopReason="NO_FURTHER_SCROLL_ACCEPTED";break}else accepted(false)}
                            submitted=true;completed++
                            if(edge || index<spec.count-1){
                                val remaining=TimeUnit.NANOSECONDS.toMillis(until-System.nanoTime()).coerceAtLeast(1)
                                if(!s.scrollChanged(minOf(remaining,3000)))throw BaselineInputActionFailure("UNKNOWN",completed,"滚动已提交，未收到目标变化事件")
                                s.refresh()
                                if(!edge)interval()
                            }
                        }
                        if(edge && !boundary)throw BaselineInputActionFailure("PARTIAL",completed,"达到滚动次数上限，尚未确认边界")
                    }
                    else -> error("不支持的滑动方式")
                }
            }
            check()
            return mapOf("method" to method.name,"target" to (s.target?.let {CapabilityRules.plain(Wire.json.encodeToJsonElement(InputNodeReference.serializer(),it))} ?: mapOf("displayId" to spec.target.displayId,"x" to last.x,"y" to last.y)),
                "completed" to completed,"stopReason" to stopReason,"status" to if(method in setOf(InputMethod.TOUCH,InputMethod.MOUSE,InputMethod.WHEEL,InputMethod.KEYBOARD))"DISPATCHED" else "CONFIRMED")
        } catch(t:Throwable){
            if(t is BaselineInputActionFailure || t is CancellationException || t is DeadlineExceeded)throw t
            throw BaselineInputActionFailure(if(submitted)"PARTIAL_OR_UNKNOWN" else "NOT_SUBMITTED_OR_UNKNOWN",completed,t.message ?: "输入失败",t)
        } finally {
            // Cleanup ignores the cancelled execution token and never triggers a new gesture.
            var cleanup:Throwable?=null
            if(pressed)runCatching {check(s.motion(BaselineInputMotion("CANCEL",last,method==InputMethod.MOUSE,spec.mouseButton))){"取消按压被拒绝"}}.onFailure{cleanup=it}
            if(hovering)runCatching {check(s.motion(BaselineInputMotion("HOVER_EXIT",last,true,spec.mouseButton))){"结束悬停被拒绝"}}.onFailure{if(cleanup==null)cleanup=it else cleanup!!.addSuppressed(it)}
            cleanup?.let {throw BaselineInputActionFailure("CLEANUP_UNKNOWN",completed,it.message.orEmpty(),it)}
        }
    }
    fun cancelAll(){synchronized(lock){tokens.toList()}.forEach{it.cancelled=true}}
    private fun disposeIfIdle(){if(closed && isIdle() && disposed.compareAndSet(false,true)){deadlines.shutdown();executor.shutdown();port.close()}}
    override fun close(){synchronized(lock){closed=true};cancelAll();scope.cancel();disposeIfIdle()}
}

object BaselineInputPaths {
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
    fun at(points:List<InputPoint>,progress:Double,curve:InputCurve):InputPoint{
        val t=progress.coerceIn(0.0,1.0);val f=when(curve){InputCurve.LINEAR->t;InputCurve.EASE_IN->t*t;InputCurve.EASE_OUT->1-(1-t)*(1-t);InputCurve.EASE_IN_OUT->t*t*(3-2*t)}
        val lengths=points.zipWithNext{a,b->hypot(b.x-a.x,b.y-a.y)};var remaining=f*lengths.sum()
        for(i in lengths.indices){val length=lengths[i];if(remaining<=length || i==lengths.lastIndex){val q=if(length==0.0)0.0 else remaining/length;return InputPoint(points[i].x+(points[i+1].x-points[i].x)*q,points[i].y+(points[i+1].y-points[i].y)*q)};remaining-=length}
        return points.last()
    }
}
