package com.hewei.hukori.validation

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.os.*
import android.view.FrameMetrics
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.hewei.hukori.MainActivity
import com.hewei.hukori.ui.FormDialog
import com.hewei.hukori.ui.design.*
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Identical workload on the two isolated app builds, using their real search, pager, disclosure and dialog. */
object MiuixPerformanceCheck {
    private val packages = setOf("com.hewei.hukori.miuixperfbasehewei.editorcheck", "com.hewei.hukori.miuixperfcurrenthewei.editorcheck")
    @JvmStatic @JvmOverloads fun run(runner: Instrumentation, adjacentPages: Boolean, diagnostics: Boolean = false) {
        val context = runner.targetContext
        if (context.packageName !in packages) {
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "Owned UI benchmark package required") })
            return
        }
        val dir = File(context.getExternalFilesDir(null), "miuix-perf-${System.currentTimeMillis()}")
        check(dir.mkdir())
        val result = JSONObject().put("package", context.packageName).put("pid", Process.myPid()).put("adjacentPages", adjacentPages)
            .put("diagnostics", diagnostics).put("timingComparable", !diagnostics)
        val samples = JSONArray()
        fun save() { File(dir, "metrics.json").writeText(result.put("samples", samples).toString(2)) }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, failure ->
            File(dir, "uncaught.txt").writeText(failure.stackTraceToString())
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "HUKORI_PERF uncaught dir=$dir") })
            Runtime.getRuntime().halt(2)
        }
        runner.sendStatus(0, Bundle().apply { putString("directory", dir.absolutePath) })
        fun ui(block: () -> Unit) {
            var problem: Throwable? = null
            runner.runOnMainSync { try { block() } catch (e: Throwable) { problem = e } }
            problem?.let { throw it }
        }
        val firstDraw = CountDownLatch(1)
        val firstDrawAt = AtomicLong()
        val app = context.applicationContext as Application
        val lifecycle = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, state: Bundle?) {
                if (a !is MainActivity) return
                a.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (Build.VERSION.SDK_INT >= 27) { a.setShowWhenLocked(true); a.setTurnScreenOn(true) }
                val view = a.window.decorView
                val first = object : ViewTreeObserver.OnDrawListener {
                    override fun onDraw() {
                        if (firstDrawAt.compareAndSet(0, System.nanoTime())) {
                            view.post { view.viewTreeObserver.removeOnDrawListener(this) }
                            firstDraw.countDown()
                        }
                    }
                }
                view.viewTreeObserver.addOnDrawListener(first)
            }
            override fun onActivityStarted(a: Activity) = Unit
            override fun onActivityResumed(a: Activity) = Unit
            override fun onActivityPaused(a: Activity) = Unit
            override fun onActivityStopped(a: Activity) = Unit
            override fun onActivityDestroyed(a: Activity) = Unit
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
        }
        val frameThread = HandlerThread("hukori-owned-frame-metrics").apply { start() }
        val handler = Handler(frameThread.looper)
        val phaseMetrics = linkedMapOf(
            "unknownDelay" to FrameMetrics.UNKNOWN_DELAY_DURATION,
            "input" to FrameMetrics.INPUT_HANDLING_DURATION,
            "animation" to FrameMetrics.ANIMATION_DURATION,
            "layout" to FrameMetrics.LAYOUT_MEASURE_DURATION,
            "draw" to FrameMetrics.DRAW_DURATION,
            "sync" to FrameMetrics.SYNC_DURATION,
            "commands" to FrameMetrics.COMMAND_ISSUE_DURATION,
            "swap" to FrameMetrics.SWAP_BUFFERS_DURATION,
        )
        data class Frame(val vsync: Long, val duration: Long, val dropped: Int, val phases: LongArray?)
        val frames = mutableListOf<Frame>()
        val listener = Window.OnFrameMetricsAvailableListener { _, metric, missed ->
            val phases = if (diagnostics) phaseMetrics.values.map { metric.getMetric(it) }.toLongArray() else null
            synchronized(frames) {
                frames.add(Frame(metric.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP),
                    metric.getMetric(FrameMetrics.TOTAL_DURATION), missed, phases))
            }
        }
        var tracing = false
        fun startTrace(name: String) {
            if (diagnostics) {
                Debug.startMethodTracingSampling(File(dir, "$name.trace").absolutePath, 8 * 1024 * 1024, 1000)
                tracing = true
            }
        }
        fun stopTrace() {
            if (tracing) {
                try { Debug.stopMethodTracing() } finally { tracing = false }
            }
        }
        var activity: MainActivity? = null
        var registered = false
        val disposed = CountDownLatch(1)
        app.registerActivityLifecycleCallbacks(lifecycle)
        try {
            startTrace("activity-start")
            val began = System.nanoTime()
            val a = runner.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = a
            check(firstDraw.await(10, TimeUnit.SECONDS)) { "No initial activity draw" }
            result.put("instrumentedActivityStartToFirstDrawNs", firstDrawAt.get() - began)
            stopTrace()
            val rows = List(256) { i -> "应弦 ${i.toString().padStart(3, '0')} " + if (i % 8 == 0) "Target" else "Example" }
            result.put("datasetSha256", MessageDigest.getInstance("SHA-256").digest(rows.joinToString("\n").toByteArray()).joinToString("") { "%02x".format(it) })
            var query by mutableStateOf("")
            var sectionOpen by mutableStateOf(false)
            var dialogOpen by mutableStateOf(false)
            var pager: HukoriMainPagerState? = null
            var visibleQuery: String? = null
            var sectionHeight = -1
            var fullHeight = -1
            var dialogLive = false
            var dialogDraws = 0L
            var dialogDisposals = 0
            val measures = LongArray(2)
            val draws = LongArray(2)
            val compositions = LongArray(2)
            val ready = CountDownLatch(1)
            ui {
                a.window.addOnFrameMetricsAvailableListener(listener, handler)
                registered = true
                a.setContent {
                    val density = LocalDensity.current.density
                    CompositionLocalProvider(LocalDensity provides Density(density, 1f)) {
                        HukoriAppTheme(themeMode = HukoriThemeMode.LIGHT) {
                            HukoriMotionGroup {
                                val nav = rememberHukoriMainPagerState(2)
                                SideEffect { pager = nav; fullHeight = (224f * density + .5f).toInt() }
                                DisposableEffect(Unit) { onDispose { disposed.countDown() } }
                                Column(Modifier.fillMaxSize().systemBarsPadding().padding(12.dp)) {
                                    HukoriInputSearchBar(query, { query = it }, false, {}, "搜索", {}, {})
                                    HukoriRetainedTabs(nav, retainedIndex = 0, retentionKey = "fixed", prepareAdjacent = adjacentPages, modifier = Modifier.fillMaxSize()) { page ->
                                        SideEffect { compositions[page]++ }
                                        Column(Modifier.fillMaxSize().layout { measurable, constraints ->
                                            measures[page]++
                                            val placeable = measurable.measure(constraints)
                                            layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                                        }.drawWithContent { drawContent(); draws[page]++ }) {
                                            if (page == 0) {
                                                HukoriReveal(sectionOpen, scene = HukoriDisclosureScene.FormSection,
                                                    modifier = Modifier.onSizeChanged { sectionHeight = it.height }) {
                                                    Column(Modifier.fillMaxWidth().height(224.dp)) { repeat(6) { Text(rows[it]) } }
                                                }
                                                val renderedQuery = query
                                                val filtered = remember(renderedQuery) { rows.filter { it.contains(renderedQuery) } }
                                                LazyColumn(Modifier.fillMaxSize().drawWithContent {
                                                    drawContent(); visibleQuery = renderedQuery; ready.countDown()
                                                }) { items(filtered, key = { it }) { Text(it, Modifier.padding(4.dp)) } }
                                            } else Text(rows.last())
                                        }
                                    }
                                }
                                FormDialog(show = dialogOpen, title = "应弦", onDismissRequest = { dialogOpen = false }) {
                                    DisposableEffect(Unit) { dialogLive = true; onDispose { dialogLive = false; dialogDisposals++ } }
                                    Text(rows.first(), Modifier.drawWithContent { drawContent(); dialogDraws++ })
                                }
                            }
                        }
                    }
                }
            }
            check(ready.await(15, TimeUnit.SECONDS)) { "Fixed results did not draw" }
            val view = a.window.decorView
            result.put("width", view.width).put("height", view.height).put("density", context.resources.displayMetrics.density.toDouble())
            result.put("refreshHz", a.windowManager.defaultDisplay.refreshRate.toDouble())
            fun allocated() = requireNotNull(Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull())
            fun memory(): JSONObject {
                Runtime.getRuntime().gc()
                System.runFinalization()
                Runtime.getRuntime().gc()
                val rt = Runtime.getRuntime()
                val info = Debug.MemoryInfo()
                Debug.getMemoryInfo(info)
                return JSONObject().put("javaUsedAfterRequestedGc", rt.totalMemory()-rt.freeMemory())
                    .put("pssKb", info.totalPss).put("summaryKb", JSONObject(info.memoryStats))
                    .put("nativeAllocatedBytes", Debug.getNativeHeapAllocatedSize())
            }
            // A fixed observation interval includes the full motion tail. Completion uses the
            // first vsync at which the target has actually drawn or the pager has settled.
            fun sample(id: String, iteration: Int, change: () -> Unit, finished: () -> Boolean) {
                val done = CountDownLatch(1)
                var reached = 0L
                var start = 0L
                var mark = 0L
                val heightFrames = ArrayList<Pair<Long, Int>>()
                val observeHeight = id == "expand" || id == "collapse"
                lateinit var choreographer: android.view.Choreographer
                ui { choreographer = android.view.Choreographer.getInstance() }
                val observer = object : android.view.Choreographer.FrameCallback {
                    override fun doFrame(frameTimeNanos: Long) {
                        if (observeHeight && frameTimeNanos >= start) {
                            heightFrames.add((frameTimeNanos - start) to sectionHeight)
                        }
                        if (finished()) { reached = System.nanoTime(); done.countDown() }
                        else choreographer.postFrameCallback(this)
                    }
                }
                if (iteration == 1) startTrace(id)
                ui { mark = allocated(); start = System.nanoTime(); change(); choreographer.postFrameCallback(observer) }
                try { check(done.await(6, TimeUnit.SECONDS)) { "Timed out in $id, iteration $iteration" } }
                finally { ui { choreographer.removeFrameCallback(observer) } }
                val finish = start + 1_200_000_000L
                val remaining = finish - System.nanoTime()
                if (remaining > 0) TimeUnit.NANOSECONDS.sleep(remaining)
                val end = System.nanoTime()
                val bytes = allocated() - mark
                stopTrace()
                val flushed = CountDownLatch(1)
                handler.post { flushed.countDown() }; check(flushed.await(2, TimeUnit.SECONDS))
                val interval = synchronized(frames) { frames.filter { it.vsync in start..end } }
                check(interval.isNotEmpty() && interval.all { it.duration > 0L }) { "Missing frame metrics for $id" }
                samples.put(JSONObject().put("action",id).put("iteration",iteration).put("observedNs",reached-start)
                    .put("windowNs",end-start).put("allocatedBytes",bytes).put("frameNs",JSONArray(interval.map { it.duration }))
                    .put("metricsDropped",interval.sumOf { it.dropped })
                    .apply {
                        if (observeHeight) {
                            put("fullHeightPx", fullHeight)
                            put("heightFrames", JSONArray(heightFrames.map { (time, height) ->
                                JSONObject().put("timeNs", time).put("heightPx", height)
                            }))
                        }
                        if (diagnostics) put("phaseNs", JSONObject().apply {
                            phaseMetrics.keys.forEachIndexed { index, phase ->
                                put(phase, JSONArray(interval.map { requireNotNull(it.phases)[index] }))
                            }
                        })
                    })
            }
            SystemClock.sleep(700)
            result.put("before",memory())
            repeat(6) { i ->
                sample("search",i,{query="Target"},{visibleQuery=="Target"})
                sample("search-clear",i,{query=""},{visibleQuery==""})
                sample("page-next",i,{checkNotNull(pager).selectPage(1)},{pager?.presentedPage==1 && draws[1]>0})
                sample("page-back",i,{checkNotNull(pager).selectPage(0)},{pager?.presentedPage==0})
                sample("expand",i,{sectionOpen=true},{sectionHeight==fullHeight && sectionHeight>0})
                sample("collapse",i,{sectionOpen=false},{sectionHeight==0})
                save()
            }
            ui { dialogOpen = true }
            SystemClock.sleep(900)
            ui { check(dialogLive && dialogDraws>0); dialogOpen=false }
            SystemClock.sleep(1000)
            fun idleCounts()=listOf(compositions[1],measures[1],draws[1],dialogDraws,dialogDisposals.toLong())
            var initial: List<Long> = emptyList()
            var end: List<Long> = emptyList()
            ui { check(!dialogLive && dialogDisposals==1 && draws[1]>0); initial=idleCounts() }
            val idleStart=System.nanoTime()
            SystemClock.sleep(1200)
            ui { end=idleCounts() }
            result.put("idle",JSONObject().put("durationNs",System.nanoTime()-idleStart).put("before",JSONArray(initial)).put("after",JSONArray(end)))
            check(initial==end) { "Hidden page or disposed dialog continued working: $initial -> $end" }
            result.put("after",memory()).put("passed",true)
        } catch (e:Throwable) {
            result.put("passed",false).put("error",e.stackTraceToString())
        } finally {
            runCatching { stopTrace() }.onFailure { result.put("passed", false).put("traceStopError", it.stackTraceToString()) }
            try {
                ui { activity?.let { if(registered) it.window.removeOnFrameMetricsAvailableListener(listener); it.finish() } }
                if(registered) check(disposed.await(10,TimeUnit.SECONDS)) { "Fixture composition still retained" }
            } catch(e:Throwable) { result.put("passed",false).put("cleanupError",e.stackTraceToString()) }
            app.unregisterActivityLifecycleCallbacks(lifecycle)
            frameThread.quitSafely(); frameThread.join(3000)
            if(frameThread.isAlive) result.put("passed",false).put("frameThreadAlive",true)
            save()
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
        val success=result.optBoolean("passed")
        runner.finish(if(success) Activity.RESULT_OK else Activity.RESULT_CANCELED,Bundle().apply { putString("stream","HUKORI_PERF passed=$success dir=$dir\n") })
    }
}
