package com.hewei.hukori.dialog

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.os.*
import android.view.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import com.hewei.hukori.ui.design.parseThemeModeOrDefault
import top.yukonga.miuix.kmp.anim.folmeSpring
import com.hewei.hukori.ui.design.HukoriIconAction
import com.hewei.hukori.ui.icons.IconRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriAppTheme
import com.hewei.hukori.ui.design.HukoriFormSwap
import com.hewei.hukori.ui.design.HukoriMotionGroup
import com.hewei.hukori.ui.design.hukoriAnimatedHeight
import kotlinx.coroutines.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

/** Typed local callback; only the editor boundary uses Binder. */
interface HukoriPickerSession {
    fun capture(id: String, complete: (Result<ScreenSnapshot>) -> Unit)
    fun complete(id: String, reply: InputPickReply)
    fun retired(id: String)
}

/** Selection touches are consumed by this overlay, never replayed into the target application. */
internal class InputPickerHost(private val ui: Handler, private val factory: HukoriWindowFactory,
    private val composeStarting: () -> Unit, private val idle: () -> Unit = {}) : AutoCloseable {
    private val requests = ConcurrentHashMap<String, Owned>()
    private val retired = LinkedHashSet<String>()
    private val closed = AtomicBoolean()
    private fun retire(id: String) = synchronized(retired) { retired.add(id); while (retired.size > 64) retired.remove(retired.first()); Unit }
    fun show(id: String, request: InputPickRequest, session: HukoriPickerSession, appearance: AppearancePreferences = AppearancePreferences()) {
        val owned = Owned(id, request, session, appearance)
        synchronized(retired) {
            check(!closed.get())
            if (id in retired) { session.complete(id, InputPickReply(cancelled = true)); session.retired(id); return }
            check(requests.isEmpty()) { "已有屏幕拾取正在进行" }
            requests[id] = owned
        }
        if (!ui.post { runCatching {
            if (!owned.done.get() && !owned.cancelled.get() && !closed.get()) owned.start() else owned.finish(InputPickReply(cancelled = true))
        }.onFailure { owned.finish(InputPickReply(cancelled = true, error = it.message.orEmpty())) } }) {
            requests.remove(id, owned); idle(); error("窗口线程不可用")
        }
    }
    fun dismiss(id: String) { retire(id); requests[id]?.cancelled?.set(true); check(ui.post { requests[id]?.finish(InputPickReply(cancelled = true)) }) { "窗口线程未能移除拾取窗口" } }
    fun isIdle() = requests.isEmpty()
    private inner class Owned(val id: String, val request: InputPickRequest, val session: HukoriPickerSession, val appearance: AppearancePreferences) {
        val done = AtomicBoolean()
        val cancelled = AtomicBoolean()
        private var dialog: HukoriComposeDialog? = null
        private var lease: HukoriWindowLease? = null
        private var view: ComposeView? = null
        private var composition: HukoriComposition? = null
        private var active by mutableStateOf(true)
        private var closingWindow = false
        private var afterWindow: (() -> Unit)? = null
        private var snapshot: ScreenSnapshot? = null
        private var capturing = false
        fun start() = showWindow(false)
        private fun clearWindow(after: () -> Unit) {
            active = false; closingWindow = true; afterWindow = after
            var failure: Throwable? = null
            fun release(block: () -> Unit) { try { block() } catch (t: Throwable) { if (failure == null) failure = t else if (failure !== t) failure!!.addSuppressed(t) } }
            release { dialog?.stopInteraction(); dialog?.removeWindow(); dialog = null }
            release { composition?.close(); view = null }
            // A cancelled Job may still own a background read. Release its context only on exit.
            failure?.let { throw it }
            windowRetired()
        }
        private fun windowRetired() {
            if (!closingWindow || dialog != null || view != null || composition?.isRetired == false) return
            try { lease?.close(); lease = null }
            catch (t: Throwable) { android.util.Log.e("HukoriPicker", "Window context cleanup failed; owner retained", t); return }
            composition = null; closingWindow = false
            val next = afterWindow; afterWindow = null
            next?.invoke()
        }
        private fun showWindow(select: Boolean, error: String = "") {
            check(dialog == null && composition == null && lease == null)
            if (done.get()) { retireIfDone(); return }
            active = true
            val acquired = factory.acquire(request.userId, request.displayId, 2038); lease = acquired
            val wrapped = object : android.content.ContextWrapper(acquired.context) {
                override fun getResources() = acquired.resources.resources
                override fun getAssets() = acquired.resources.assets
                override fun getClassLoader() = InputPickerHost::class.java.classLoader!!
            }
            composeStarting()
            val windowDialog = HukoriComposeDialog(wrapped, ui, { finish(InputPickReply(cancelled = true)) },
                failed = { finish(InputPickReply(cancelled = true, error = it.message.orEmpty())) }); dialog = windowDialog
            windowDialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            val w = requireNotNull(windowDialog.window)
            w.setType(2038); w.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT)); w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            if (!select) w.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            else { w.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN); if (Build.VERSION.SDK_INT >= 30) w.setDecorFitsSystemWindows(false) }
            windowDialog.setCanceledOnTouchOutside(false)
            windowDialog.setOnDismissListener { finish(InputPickReply(cancelled = true)) }
            val rendering = HukoriComposition(windowDialog.context, ui,
                { finish(InputPickReply(cancelled = true, error = it.message.orEmpty())) }, ::windowRetired)
            composition = rendering
            val content = rendering.view; view = content
            rendering.content {
                val themeMode = parseThemeModeOrDefault(appearance.themeMode)
                val accentColor = appearance.accentColorHex.takeIf { it.isNotBlank() }?.let { runCatching { Color(android.graphics.Color.parseColor(it)) }.getOrNull() }
                CompositionLocalProvider(com.hewei.hukori.ui.design.LocalHukoriContentActive provides active) {
                    HukoriAppTheme(themeMode = themeMode, appearance = appearance, accentColor = accentColor) {
                        if (select) {
                            PickerSurface(request, requireNotNull(snapshot), { capture() }, { if (!done.get()) finish(it) }, { !done.get() && !cancelled.get() && active })
                        } else {
                            Column(
                                Modifier
                                    .widthIn(min = 260.dp, max = 360.dp)
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                                    .shadow(8.dp, RoundedCornerShape(18.dp))
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(MiuixTheme.colorScheme.surfaceContainer)
                                    .border(1.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.22f), RoundedCornerShape(18.dp))
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Box(
                                        Modifier
                                            .size(36.dp)
                                            .pointerInput(Unit) {
                                                detectDragGestures { change, amount ->
                                                    change.consume()
                                                    if (active && !done.get()) {
                                                        runCatching {
                                                            val p = w.attributes
                                                            val dm = wrapped.resources.displayMetrics
                                                            p.x = (p.x + amount.x.roundToInt()).coerceIn(-dm.widthPixels / 2, dm.widthPixels / 2)
                                                            p.y = (p.y - amount.y.roundToInt()).coerceIn(0, (dm.heightPixels - w.decorView.height).coerceAtLeast(0))
                                                            w.attributes = p
                                                        }
                                                    }
                                                }
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(IconRegistry.resolve("material:DragIndicator"), "拖动引导栏", Modifier.size(20.dp))
                                    }
                                    Text(
                                        if (error.isEmpty()) "切到目标界面后点击开始拾取" else error,
                                        modifier = Modifier.weight(1f),
                                        color = if (error.isEmpty()) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.error,
                                    )
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    TextButton("取消", { finish(InputPickReply(cancelled = true)) }, Modifier.weight(1f))
                                    TextButton("开始拾取", { capture() }, Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                                }
                            }
                        }
                    }
                }
            }
            val frame = object : android.widget.FrameLayout(windowDialog.context) {
                fun failed(t: Throwable) { ui.post { finish(InputPickReply(cancelled = true, error = "拾取界面失败：${t.message}")) } }
                override fun onMeasure(w: Int, h: Int) { try { super.onMeasure(w, h) } catch (t: Throwable) { setMeasuredDimension(0, 0); failed(t) } }
                override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) { try { super.onLayout(changed, l, t, r, b) } catch (e: Throwable) { failed(e) } }
                override fun dispatchDraw(canvas: android.graphics.Canvas) { if (!done.get()) try { super.dispatchDraw(canvas) } catch (t: Throwable) { failed(t) } }
                override fun dispatchTouchEvent(event: MotionEvent): Boolean = if (done.get()) true else try { super.dispatchTouchEvent(event) } catch (t: Throwable) { failed(t); true }
            }
            frame.addView(content, android.widget.FrameLayout.LayoutParams(-1, -1))
            windowDialog.setContentView(frame); windowDialog.show()
            if (select) {
                w.setLayout(-1, -1)
                w.setGravity(Gravity.FILL)
            } else {
                w.setLayout(-2, -2)
                w.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                val bottomOffset = (28 * wrapped.resources.displayMetrics.density).roundToInt()
                w.attributes = w.attributes.apply { y = bottomOffset }
            }
        }
        private fun capture() {
            if (done.get() || cancelled.get() || capturing) return
            capturing = true
            try { clearWindow {
                snapshot = null
                if (done.get()) { capturing = false; retireIfDone(); return@clearWindow }
                try { session.capture(id) { result ->
                    if (!ui.post {
                        capturing = false
                        if (done.get()) retireIfDone()
                        else runCatching {
                            result.fold({ snapshot = it; showWindow(true) }, { showWindow(false, it.message ?: "屏幕读取失败") })
                        }.onFailure { finish(InputPickReply(cancelled = true, error = it.message.orEmpty())) }
                    }) android.util.Log.e("HukoriPicker", "Window Looper stopped before snapshot retirement")
                } } catch (t: Throwable) { capturing = false; finish(InputPickReply(cancelled = true, error = t.message.orEmpty())) }
            } } catch (t: Throwable) { capturing = false; finish(InputPickReply(cancelled = true, error = t.message.orEmpty())) }
        }
        private fun retireIfDone() {
            if (!done.get() || capturing || closingWindow || dialog != null || composition != null || lease != null) return
            snapshot = null
            if (requests.remove(id, this)) { session.retired(id); idle() }
        }
        fun finish(reply: InputPickReply) {
            val first = done.compareAndSet(false, true); retire(id); active = false
            // If capture has not started, retain its existing continuation so it clears the flag.
            val pending = afterWindow
            val cleanup = runCatching { clearWindow { pending?.invoke(); retireIfDone() } }.exceptionOrNull()
            if (first) session.complete(id, if (cleanup == null) reply else InputPickReply(cancelled = true, error = "拾取窗口清理失败：${cleanup.message}"))
            if (cleanup != null) android.util.Log.e("HukoriPicker", "Window cleanup failed; owner retained", cleanup)
            retireIfDone()
        }
    }

    override fun close() { closed.set(true); check(ui.post { requests.values.toList().forEach { it.finish(InputPickReply(cancelled = true)) }; idle() }) }
}

@Composable fun PickerSurface(request:InputPickRequest,snapshot:ScreenSnapshot,again:()->Unit,finish:(InputPickReply)->Unit,active:()->Boolean={true}){
    val alive=remember { AtomicBoolean(true) }
    val contentActive=rememberUpdatedState(com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
    DisposableEffect(alive) { onDispose { alive.set(false) } }
    fun canInteract()=alive.get() && contentActive.value && active()

    var points by remember{mutableStateOf(emptyList<InputPoint>())}
    var candidate by remember{mutableIntStateOf(0)}
    var error by remember{mutableStateOf("")}
    var top by remember{mutableStateOf(false)}
    val candidates=remember(points){points.lastOrNull()?.let{InputPicker.candidates(snapshot,it)}.orEmpty()}
    val node=candidates.getOrNull(candidate)
    val view=LocalView.current
    val accent=MiuixTheme.colorScheme.primary
    val placement by animateFloatAsState(if(top)0f else 1f,folmeSpring(damping=1f,response=.30f),label="pickerPanelPlacement")
    HukoriMotionGroup {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha=.10f))){
            Canvas(Modifier.fillMaxSize().pointerInput(request){awaitEachGesture{
                val first=awaitFirstDown(requireUnconsumed=false);first.consume();if(!canInteract())return@awaitEachGesture
                val location=IntArray(2);view.getLocationOnScreen(location)
                fun point(position:Offset)=InputPoint((position.x+location[0]).toDouble(),(position.y+location[1]).toDouble())
                val start=point(first.position);points=listOf(start);candidate=0;error=""
                var last=start
                do{val event=awaitPointerEvent();event.changes.forEach{it.consume()};val change=event.changes.firstOrNull{it.id==first.id} ?: break
                    if(!canInteract())break
                    last=point(change.position)
                    points=if(request.mode in setOf(InputPickMode.REGION,InputPickMode.SWIPE))listOf(start,last)else listOf(last)
                }while(event.changes.any{it.pressed})
            }}){
                val location=IntArray(2);view.getLocationOnScreen(location)
                fun offset(p:InputPoint)=Offset(p.x.toFloat()-location[0],p.y.toFloat()-location[1])
                val haloColor = Color.Black.copy(alpha = 0.65f)
                val outerStroke = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val innerStroke = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                points.forEach {
                    val c = offset(it)
                    drawCircle(haloColor, 9.dp.toPx(), c, style = outerStroke)
                    drawCircle(accent, 9.dp.toPx(), c, style = innerStroke)
                }
                if (points.size == 2) {
                    val a = offset(points.first()); val b = offset(points.last())
                    if (request.mode == InputPickMode.REGION) {
                        val tl = Offset(minOf(a.x, b.x), minOf(a.y, b.y))
                        val sz = Size(kotlin.math.abs(a.x - b.x), kotlin.math.abs(a.y - b.y))
                        drawRect(haloColor, tl, sz, style = outerStroke)
                        drawRect(accent, tl, sz, style = innerStroke)
                    } else {
                        drawLine(haloColor, a, b, strokeWidth = 6.dp.toPx(), cap = StrokeCap.Round)
                        drawLine(accent, a, b, strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
                        val dx = b.x - a.x; val dy = b.y - a.y
                        if (dx * dx + dy * dy > 16f) {
                            val angle = atan2(dy.toDouble(), dx.toDouble())
                            val headLen = 14.dp.toPx()
                            val spread = Math.toRadians(28.0)
                            val left = Offset((b.x - headLen * cos(angle - spread)).toFloat(), (b.y - headLen * sin(angle - spread)).toFloat())
                            val right = Offset((b.x - headLen * cos(angle + spread)).toFloat(), (b.y - headLen * sin(angle + spread)).toFloat())
                            drawLine(haloColor, b, left, strokeWidth = 6.dp.toPx(), cap = StrokeCap.Round)
                            drawLine(haloColor, b, right, strokeWidth = 6.dp.toPx(), cap = StrokeCap.Round)
                            drawLine(accent, b, left, strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
                            drawLine(accent, b, right, strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
                        }
                    }
                }
                node?.boundsInScreen?.takeIf { request.mode == InputPickMode.NODE }?.let {
                    val tl = Offset((it.left - location[0]).toFloat(), (it.top - location[1]).toFloat())
                    val sz = Size(it.width.toFloat(), it.height.toFloat())
                    drawRect(haloColor, tl, sz, style = outerStroke)
                    drawRect(accent, tl, sz, style = innerStroke)
                }
            }
            Layout(modifier=Modifier.fillMaxSize(),content={
                Column(
                    Modifier
                        .fillMaxWidth()
                        .systemBarsPadding()
                        .padding(12.dp)
                        .shadow(8.dp, RoundedCornerShape(16.dp))
                        .clip(RoundedCornerShape(16.dp))
                        .background(MiuixTheme.colorScheme.surfaceContainer)
                        .border(1.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.2f), RoundedCornerShape(16.dp))
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false).consume()
                                do {
                                    val event = awaitPointerEvent()
                                    event.changes.forEach { it.consume() }
                                } while (event.changes.any { it.pressed })
                            }
                        }
                        .testTag("input_picker_panel")
                        .hukoriAnimatedHeight(Triple(request.mode, node?.key, error.isNotEmpty()), enabled = request.mode == InputPickMode.NODE)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Layout(content={
                        Text(when(request.mode){InputPickMode.NODE->"轻触控件，可切换同位置的候选节点";InputPickMode.POINT->"轻触目标位置";InputPickMode.REGION->"拖动选择目标区域";InputPickMode.SWIPE->"拖动选择滑动起点和终点"})
                        if(request.mode==InputPickMode.NODE)HukoriFormSwap(node,contentKey={it?.key},animateHeight=false){shown->
                            if(shown!=null)Text(listOfNotNull(shown.viewId,shown.text,shown.contentDescription,shown.className).joinToString(" / ").take(200))
                        }
                    }) {measurables,available->
                        val children=measurables.map{it.measure(available.copy(minHeight=0))}
                        val heading=children.first();val info=children.getOrNull(1)
                        val gap=if(info!=null && info.height>0)12.dp.roundToPx()else 0
                        layout(children.maxOf{it.width},heading.height+gap+(info?.height ?: 0)){
                            heading.placeRelative(0,0);info?.placeRelative(0,heading.height+gap)
                        }
                    }
                    if(error.isNotEmpty())Text(error,color=MiuixTheme.colorScheme.error)
                    FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End,itemVerticalAlignment=Alignment.CenterVertically) {
                        HukoriIconAction(IconRegistry.resolve("material:Refresh"),"重选界面",onClick={if(canInteract())again()})
                        HukoriIconAction(IconRegistry.resolve(if(top)"material:ArrowDownward" else "material:ArrowUpward"),if(top)"面板移到底部" else "面板移到顶部"){if(canInteract())top=!top}
                        if(request.mode==InputPickMode.NODE&&candidates.size>1) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Box(
                                    Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(MiuixTheme.colorScheme.primaryContainer)
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                ) {
                                    Text(
                                        text = "${candidate + 1}/${candidates.size}",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MiuixTheme.colorScheme.onPrimaryContainer,
                                    )
                                }
                                HukoriIconAction(IconRegistry.resolve("material:NavigateNext"), "下一个控件（${candidate + 1}/${candidates.size}）") {
                                    if (canInteract()) candidate = (candidate + 1) % candidates.size
                                }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        TextButton("取消",{if(canInteract())finish(InputPickReply(cancelled=true))},Modifier.weight(1f))
                        TextButton("确定",{if(canInteract())runCatching{InputPicker.selection(request,snapshot,points,node)}.onSuccess(finish).onFailure{error=it.message ?: "请选择目标"}},Modifier.weight(1f),enabled=points.isNotEmpty(),colors=ButtonDefaults.textButtonColorsPrimary())
                    }
                }
            }) {measurables,available->
                val panel=measurables.single().measure(available.copy(minHeight=0))
                layout(available.maxWidth,available.maxHeight){
                    panel.placeRelative(0,((available.maxHeight-panel.height).coerceAtLeast(0)*placement).roundToInt())
                }
            }
        }
    }
}
