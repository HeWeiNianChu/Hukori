package com.hewei.hukori.dialog

import android.content.Context
import android.graphics.*
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.view.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import com.hewei.hukori.ui.icons.IconRegistry
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/** A small touchable control window and an optional non-touchable trace. Neither owns system input. */
class HukoriGestureOverlay(private val ui:Handler,private val factory:HukoriWindowFactory,
    private val composeStarting:()->Unit,private val user:Int,private val spec:GestureSpec,armed:Boolean,
    private val begin:()->Unit,private val stop:(Boolean)->Unit,private val lost:(Throwable)->Unit,
    private val appearance: AppearancePreferences = AppearancePreferences()) {
    val ready=CompletableFuture<Unit>()
    private var retirement=CompletableFuture<Unit>()
    private var lease:HukoriWindowLease?=null
    private var dialog:HukoriComposeDialog?=null
    private var composition:HukoriComposition?=null
    @Volatile private var trace:Trace?=null
    private var traceManager:WindowManager?=null
    private var closing=false
    private var active by mutableStateOf(true)
    private var recording by mutableStateOf(!armed)
    private var strokeCount by mutableIntStateOf(0)
    private var confirmDiscard by mutableStateOf(false)
    @Volatile private var hit:Rect?=null
    fun excludes(x:Float,y:Float):Boolean = hit?.contains(x.toInt(),y.toInt())==true
    fun trace(m:GestureMotion){
        trace?.offer(m)
        if (m.phase == 0) ui.post { if (!closing && recording) { strokeCount++; confirmDiscard = false } }
    }
    fun recording(){check(ui.post{if(!closing){ recording=true; confirmDiscard=false }})}
    fun show():CompletableFuture<Unit> {
        if(!ui.post { try { if(!closing)start() } catch(t:Throwable) { ready.completeExceptionally(t);report(t) } })ready.completeExceptionally(IllegalStateException("窗口线程不可用"))
        return ready
    }
    private fun report(t:Throwable){runCatching{lost(t)}}
    private fun start() {
        val acquired=factory.acquire(user,spec.displayId,2038);lease=acquired
        val wrapped=object:android.content.ContextWrapper(acquired.context) {
            override fun getResources()=acquired.resources.resources
            override fun getAssets()=acquired.resources.assets
            override fun getClassLoader()=HukoriGestureOverlay::class.java.classLoader!!
        }
        composeStarting()
        val d=HukoriComposeDialog(wrapped,ui,{stop(false)},failed=::report);dialog=d
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);d.setCanceledOnTouchOutside(false)
        d.setOnDismissListener{if(!closing)report(IllegalStateException("录制控制条宿主已退出"))}
        val w=requireNotNull(d.window)
        w.setType(2038);w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT));w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        w.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        val statusBarHeight = runCatching {
            val resId = wrapped.resources.getIdentifier("status_bar_height", "dimen", "android")
            if (resId > 0) wrapped.resources.getDimensionPixelSize(resId) else (32 * wrapped.resources.displayMetrics.density).roundToInt()
        }.getOrDefault((32 * wrapped.resources.displayMetrics.density).roundToInt())
        val navBarHeight = runCatching {
            val resId = wrapped.resources.getIdentifier("navigation_bar_height", "dimen", "android")
            if (resId > 0) wrapped.resources.getDimensionPixelSize(resId) else (24 * wrapped.resources.displayMetrics.density).roundToInt()
        }.getOrDefault((24 * wrapped.resources.displayMetrics.density).roundToInt())
        val marginPx = (12 * wrapped.resources.displayMetrics.density).roundToInt()
        fun horizontalCutoutInsets(): Pair<Int, Int> {
            if (android.os.Build.VERSION.SDK_INT < 28) return 0 to 0
            val cutout = runCatching {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    wrapped.getSystemService(WindowManager::class.java)?.currentWindowMetrics?.windowInsets?.displayCutout
                } else {
                    w.decorView.rootWindowInsets?.displayCutout
                }
            }.getOrNull()
            return (cutout?.safeInsetLeft ?: 0) to (cutout?.safeInsetRight ?: 0)
        }
        val render=HukoriComposition(d.context,ui,::report,::retired);composition=render
        render.content {
            val themeMode = parseThemeModeOrDefault(appearance.themeMode)
            val accentColor = appearance.accentColorHex.takeIf { it.isNotBlank() }?.let { runCatching { ComposeColor(Color.parseColor(it)) }.getOrNull() }
            CompositionLocalProvider(LocalHukoriContentActive provides active) {
                HukoriAppTheme(themeMode = themeMode, appearance = appearance, accentColor = accentColor) {
                    Row(
                        Modifier
                            .widthIn(max = 360.dp)
                            .shadow(8.dp, RoundedCornerShape(16.dp))
                            .clip(RoundedCornerShape(16.dp))
                            .background(MiuixTheme.colorScheme.surfaceContainer)
                            .border(1.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.25f), RoundedCornerShape(16.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(48.dp)
                                .pointerInput(Unit) {
                                    detectDragGestures { change, amount ->
                                        change.consume()
                                        if (active && !closing) runCatching {
                                            val p = w.attributes; val dm = wrapped.resources.displayMetrics
                                            val oldX = p.x; val oldY = p.y
                                            val (cutoutLeft, cutoutRight) = horizontalCutoutInsets()
                                            val minX = cutoutLeft + marginPx
                                            val maxX = (dm.widthPixels - w.decorView.width - cutoutRight - marginPx).coerceAtLeast(minX)
                                            val minY = statusBarHeight + marginPx
                                            val maxY = (dm.heightPixels - w.decorView.height - navBarHeight - marginPx).coerceAtLeast(minY)
                                            p.x = (p.x + amount.x.roundToInt()).coerceIn(minX, maxX)
                                            p.y = (p.y + amount.y.roundToInt()).coerceIn(minY, maxY)
                                            hit = hit?.let { Rect(it).apply { offset(p.x - oldX, p.y - oldY) } }; w.attributes = p
                                        }.onFailure(::report)
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) { Icon(IconRegistry.resolve("material:DragIndicator"), "移动录制控制条") }
                        if (confirmDiscard) {
                            Text("放弃录制？", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = MiuixTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 6.dp))
                            HukoriIconAction(IconRegistry.resolve("material:Check"), "确认放弃") { if (active && !closing) stop(false) }
                            HukoriIconAction(IconRegistry.resolve("material:Close"), "继续录制") { if (active && !closing) confirmDiscard = false }
                        } else {
                            HukoriFormSwap(recording, animateHeight = false) { shownRecording ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (shownRecording) {
                                        Box(Modifier.padding(start = 4.dp).size(8.dp).clip(CircleShape).background(ComposeColor(0xFFE53935)))
                                    }
                                    Text(
                                        text = if (shownRecording) {
                                            if (strokeCount > 0) "录制中 / $strokeCount 笔" else "录制中"
                                        } else {
                                            "待命"
                                        },
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.padding(horizontal = 6.dp),
                                    )
                                    HukoriIconAction(
                                        IconRegistry.resolve(if (shownRecording) "material:Stop" else "material:PlayArrow"),
                                        if (shownRecording) "停止并保存手势" else "开始录制",
                                    ) {
                                        if (active && !closing) { if (shownRecording) stop(true) else begin() }
                                    }
                                }
                            }
                            Spacer(Modifier.width(10.dp))
                            HukoriIconAction(IconRegistry.resolve("material:Close"), "取消并丢弃手势") {
                                if (active && !closing) {
                                    if (recording && strokeCount > 0) confirmDiscard = true else stop(false)
                                }
                            }
                        }
                    }
                }
            }
        }
        val frame=object:android.widget.FrameLayout(wrapped) {
            private fun fail(t:Throwable){ui.post{report(t)}}
            override fun onMeasure(w:Int,h:Int){try{super.onMeasure(w,h)}catch(t:Throwable){setMeasuredDimension(0,0);fail(t)}}
            override fun onLayout(c:Boolean,l:Int,t:Int,r:Int,b:Int){try{super.onLayout(c,l,t,r,b)}catch(e:Throwable){fail(e)}}
            override fun dispatchDraw(c:Canvas){try{super.dispatchDraw(c)}catch(t:Throwable){fail(t)}}
            override fun dispatchTouchEvent(e:MotionEvent):Boolean=if(closing)true else try{super.dispatchTouchEvent(e)}catch(t:Throwable){fail(t);true}
        }
        frame.viewTreeObserver.addOnPreDrawListener {
            val v=frame
            try {
                if(v.width>0 && v.height>0 && v.isAttachedToWindow && !closing) {
                    val position=IntArray(2);v.getLocationOnScreen(position);hit=Rect(position[0],position[1],position[0]+v.width,position[1]+v.height)
                    ready.complete(Unit)
                }
            } catch(t:Throwable) { ready.completeExceptionally(t); report(t) }
            true
        }
        frame.addView(render.view,android.widget.FrameLayout.LayoutParams(-2,-2));d.setContentView(frame)
        if(spec.showTrace)runCatching {
            val manager=wrapped.getSystemService(WindowManager::class.java);traceManager=manager
            val view=Trace(wrapped,ui);trace=view
            val p=WindowManager.LayoutParams(-1,-1,2038,WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,PixelFormat.TRANSLUCENT)
            p.gravity=Gravity.TOP or Gravity.LEFT
            manager.addView(view,p)
        }.onFailure { visualFailure ->
            // An optional visual may fail without losing data, but a failed removal keeps its owner.
            try {
                removeTrace()
            } catch(cleanup:Throwable) { cleanup.addSuppressed(visualFailure); report(cleanup) }
        }
        val (initialCutoutLeft, _) = horizontalCutoutInsets()
        d.show();w.setLayout(-2,-2);w.setGravity(Gravity.TOP or Gravity.LEFT)
        w.attributes=w.attributes.apply{x=initialCutoutLeft+marginPx;y=statusBarHeight+marginPx}
    }
    private fun removeTrace() {
        trace?.let { view ->
            view.stop()
            try { traceManager?.removeViewImmediate(view) }
            catch (notAdded: IllegalArgumentException) {
                // WindowManagerGlobal also throws for a failed add that never acquired a root.
                // Only a detached, parentless view can be retired in that case.
                if (view.isAttachedToWindow || view.parent != null) throw notAdded
            }
        }
        trace=null;traceManager=null
    }
    /** Cleanup completion includes the composition jobs and lease, not merely dismiss(). */
    fun close():CompletableFuture<Unit> {
        synchronized(this){if(retirement.isCompletedExceptionally)retirement=CompletableFuture()}
        if(!ui.post {
            closing=true;active=false;hit=null
            ready.completeExceptionally(java.util.concurrent.CancellationException("录制控制条已关闭"))
            var failure:Throwable?=null
            fun attempt(block:()->Unit) { try { block() } catch(t:Throwable) {
                if(failure==null)failure=t else failure!!.addSuppressed(t)
            } }
            attempt { dialog?.removeWindow();dialog=null }
            attempt { removeTrace() }
            attempt { composition?.close() }
            if(failure!=null) { retirement.completeExceptionally(failure!!);report(failure!!) }
            else retired()
        })retirement.completeExceptionally(IllegalStateException("窗口线程未能清理控制条"))
        return retirement
    }
    private fun retired() {
        if(!closing || dialog!=null || trace!=null || composition?.isRetired==false)return
        try {lease?.close();lease=null;composition=null;retirement.complete(Unit)}catch(t:Throwable){retirement.completeExceptionally(t);report(t)}
    }
    private class Trace(context:Context,private val ui:Handler):View(context) {
        private val next=AtomicReference<GestureMotion?>();private val scheduled=java.util.concurrent.atomic.AtomicBoolean()
        private val stopped=java.util.concurrent.atomic.AtomicBoolean()
        private val strokes=ArrayDeque<MutableList<Pair<Float,Float>>>()
        private val density = context.resources.displayMetrics.density
        private val outerPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply{
            color=Color.argb(170, 0, 0, 0)
            style=Paint.Style.STROKE
            strokeWidth=7f * density
            strokeCap=Paint.Cap.ROUND
            strokeJoin=Paint.Join.ROUND
        }
        private val innerPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply{
            color=Color.rgb(0x00, 0xE5, 0xFF)
            style=Paint.Style.STROKE
            strokeWidth=4f * density
            strokeCap=Paint.Cap.ROUND
            strokeJoin=Paint.Join.ROUND
        }
        private val dotPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply{
            color=Color.rgb(0x00, 0xE5, 0xFF)
            style=Paint.Style.FILL
        }
        private val path=Path()
        private val drawNext=Runnable {
            scheduled.set(false);val m=next.getAndSet(null)
            if(!stopped.get() && m!=null)runCatching {
                if(m.phase==0) {
                    if (strokes.size >= 8) strokes.removeFirst()
                    strokes.addLast(ArrayList())
                }
                val current = strokes.lastOrNull() ?: ArrayList<Pair<Float,Float>>().also { strokes.addLast(it) }
                val count=m.pointers.size.coerceAtLeast(1)
                val first=(m.samples.size-(256+count-1)/count).coerceAtLeast(0)
                for(index in first until m.samples.size) {
                    val coord = m.samples[index].coords.firstOrNull() ?: continue
                    if(current.size >= 512) current.removeAt(0)
                    current.add(coord.x to coord.y)
                }
                postInvalidateOnAnimation()
            }.onFailure{strokes.clear()} // Visual failure never invalidates recorded data.
        }
        fun offer(m:GestureMotion){if(stopped.get())return;next.set(m);if(stopped.get()){next.set(null);return};if(scheduled.compareAndSet(false,true) && !ui.post(drawNext)){scheduled.set(false);next.set(null)}}
        fun stop(){stopped.set(true);ui.removeCallbacks(drawNext);next.set(null);strokes.clear()}
        override fun onDraw(canvas:Canvas){
            runCatching {
                strokes.forEach { pts ->
                    if (pts.isEmpty()) return@forEach
                    if (pts.size == 1) {
                        val (x, y) = pts[0]
                        canvas.drawCircle(x, y, 5f * density, outerPaint)
                        canvas.drawCircle(x, y, 3.5f * density, dotPaint)
                    } else {
                        path.reset()
                        path.moveTo(pts[0].first, pts[0].second)
                        for (i in 1 until pts.size) {
                            val prev = pts[i - 1]
                            val cur = pts[i]
                            val midX = (prev.first + cur.first) * 0.5f
                            val midY = (prev.second + cur.second) * 0.5f
                            path.quadTo(prev.first, prev.second, midX, midY)
                        }
                        path.lineTo(pts.last().first, pts.last().second)
                        canvas.drawPath(path, outerPaint)
                        canvas.drawPath(path, innerPaint)
                    }
                }
            }
        }
    }
}
