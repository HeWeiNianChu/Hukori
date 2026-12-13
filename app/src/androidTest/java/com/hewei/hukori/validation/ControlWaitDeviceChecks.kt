package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.hewei.hukori.data.ImageAssetStore
import com.hewei.hukori.data.WallpaperImages
import com.hewei.hukori.ipc.IHukoriWallpaperImageResult
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import com.hewei.hukori.store.*
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Actual ART engine, variable commits, private persistent store and Android image pipeline.
 * Platform transitions are explicit controlled inputs; this does not install system Hooks. */
object ControlWaitDeviceChecks {
    val PACKAGE = com.hewei.hukori.BuildConfig.APPLICATION_ID.also {
        check(it in setOf("com.hewei.hukori.controlwait.editorcheck", "com.hewei.hukori.controlwaithewei.editorcheck")) {
            "Control/wait checks require an owned review package"
        }
    }
    private fun mark(id: String) = ScriptNode(id = id, language = Language.MVEL, source = "true")
    private fun stop(scope: StopScope) = ScriptNode(provider = ControlCapabilities.STOP,
        configuration = mapOf("scope" to JsonPrimitive(scope.name)))
    private fun group(vararg nodes: ScriptNode, parallel: Boolean = false) = ScriptNode(provider = FlowCapabilities.IF,
        configuration = FlowCapabilities.config(FlowSpec(branches = listOf(FlowBranch(
            condition = FlowCondition(node = mark("predicate-${UUID.randomUUID()}")),
            block = FlowBlock(nodes.toList(), if (parallel) FlowExecution.PARALLEL else FlowExecution.SEQUENTIAL))))))
    private fun execute(nodes: List<ScriptNode>, configure: (CapabilityHandlers) -> Unit = {}): ExecutionRecord {
        val result = CompletableFuture<ExecutionRecord>()
        val engine = RuleEngine("owned-control", configureHandlers = configure,
            changed = { if (it.status != RunStatus.RUNNING) result.complete(it) })
        try { engine.run(RuleDefinition(hook = null, actions = nodes)); return result.get(15, TimeUnit.SECONDS) }
        finally { engine.close(); check(engine.awaitClosed(5000)) { "Engine did not retire" } }
    }
    private class Clock : WaitClock, AutoCloseable {
        val scheduled = AtomicInteger()
        val held = AtomicInteger()
        private val executor = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
        override fun elapsedMillis() = SystemClock.elapsedRealtime()
        override fun at(elapsedMillis: Long, callback: () -> Unit): AutoCloseable {
            scheduled.incrementAndGet()
            val future = executor.schedule(callback, maxOf(0L, elapsedMillis - SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS)
            return AutoCloseable { future.cancel(false) }
        }
        override fun deliveryLease(): AutoCloseable {
            held.incrementAndGet(); return AutoCloseable { check(held.decrementAndGet() >= 0) }
        }
        override fun close() { executor.shutdownNow(); check(executor.awaitTermination(5, TimeUnit.SECONDS)) }
    }
    private class Port : ConditionObservationPort {
        val request = CompletableFuture<WaitObservationRequest>()
        val seed = CompletableFuture<WaitUpdate>()
        val evaluated = CountDownLatch(1)
        val reads = AtomicInteger()
        val closes = AtomicInteger()
        lateinit var publish: (WaitUpdate) -> Unit
        override fun supports(provider: String) = provider == StateConditions.SCREEN_ON
        override fun subscribe(request: WaitObservationRequest, publish: (WaitUpdate) -> Unit): WaitObservationLease {
            this.publish = publish; this.request.complete(request)
            return object : WaitObservationLease {
                override val initial = seed
                override fun close() { closes.incrementAndGet() }
            }
        }
        fun update(value: Boolean) = WaitUpdate(samples = request.get(5, TimeUnit.SECONDS).conditions.associate {
            it.id to ObservedCondition { _, _ -> reads.incrementAndGet(); evaluated.countDown(); value }
        })
    }
    private fun waiting(context: android.content.Context, variable: Boolean = false, timeout: Boolean = false,
        cancel: Boolean = false, rapid: Boolean = false): JSONObject {
        LocalRuntimeHost(context, ShellExecutor()).use { local ->
            Clock().use { clock ->
                val port = Port()
                if (variable) local.variables.create(local.variables.global, "flag", VariableKind.BOOLEAN, false)
                val host = object : RuntimeHost by local {
                    override val conditionObservations = port
                    override val waitClock = clock
                }
                val result = CompletableFuture<ExecutionRecord>()
                val engine = RuleEngine("owned-wait", host = host, changed = { if (it.status != RunStatus.RUNNING) result.complete(it) },
                    configureHandlers = { it.register(StateConditions.SCREEN_ON,
                        ActionHandler { _, _, _ -> error("Observed samples must bypass the platform getter") }, ConditionHandler { it == true }) })
                val platform = FlowCondition(node = ScriptNode(provider = StateConditions.SCREEN_ON))
                val condition = if (!variable) platform else FlowCondition(mode = ConditionMode.ANY, children = listOf(
                    FlowCondition(node = ScriptNode(provider = "variable.global.compare", configuration = mapOf(
                        "name" to JsonPrimitive("flag"), "operation" to JsonPrimitive("EqualTo"), "value" to JsonPrimitive("true")))), platform))
                val wait = ControlCapabilities.withWait(ScriptNode(provider = ControlCapabilities.WAIT, continueOnError = true),
                    WaitUntilSpec(condition = condition, timeoutMs = if (timeout) "1500" else ""))
                var latency = 0L
                val beforeCpu = android.os.Process.getElapsedCpuTime()
                try {
                    val id = engine.run(RuleDefinition(hook = null, actions = listOf(wait, mark("tail"))))
                    port.request.get(5, TimeUnit.SECONDS)
                    if (rapid) { port.publish(port.update(true)); port.publish(port.update(false)) }
                    port.seed.complete(port.update(false))
                    check(port.evaluated.await(5, TimeUnit.SECONDS))
                    if (!rapid && !timeout) {
                        // A single bounded observation window. No status-query loop or periodic task.
                        check(!CountDownLatch(1).await(300, TimeUnit.MILLISECONDS))
                        check(port.reads.get() == 1 && clock.scheduled.get() == 0 && clock.held.get() == 0)
                        check(!result.isDone)
                        val start = System.nanoTime()
                        if (cancel) engine.cancel(id)
                        else if (variable) {
                            local.variables.set(local.variables.global, "flag", true)
                            local.variables.set(local.variables.global, "flag", false)
                        } else port.publish(port.update(true))
                        result.get(5, TimeUnit.SECONDS); latency = System.nanoTime() - start
                    }
                    val record = result.get(5, TimeUnit.SECONDS)
                    val expected = if (timeout) RunStatus.TIMED_OUT else if (cancel) RunStatus.CANCELLED else RunStatus.SUCCESS
                    check(record.status == expected) { "Expected $expected: ${record.status} / ${record.error}" }
                    check(record.steps.any { it.nodeId == "tail" } == (!timeout && !cancel))
                    if (timeout) check(clock.scheduled.get() == 1)
                } finally { engine.close(); check(engine.awaitClosed(5000)) }
                check(port.closes.get() == 1 && local.variables.stateSubscriptionCount == 0 && clock.held.get() == 0)
                return JSONObject().put("latencyNs", latency).put("predicateReads", port.reads.get())
                    .put("businessTimers", clock.scheduled.get()).put("remainingSubscriptions", local.variables.stateSubscriptionCount)
                    .put("remainingDeliveryLeases", clock.held.get()).put("processCpuMs", android.os.Process.getElapsedCpuTime() - beforeCpu)
            }
        }
    }
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName == PACKAGE)
        val context = runner.targetContext
        val dir = File(context.getExternalFilesDir(null), "control-wait-runtime-${System.currentTimeMillis()}").apply { mkdirs() }
        val checks = JSONArray()
        var failure: Throwable? = null
        fun test(name: String, action: () -> JSONObject = { JSONObject() }) {
            val row = action().put("case", name); checks.put(row)
            File(dir, "progress.json").writeText(checks.toString(2))
            runner.sendStatus(0, Bundle().apply { putString("stream", "CONTROL_WAIT PASS $name\n") })
        }
        try {
            for (scope in StopScope.entries) test("stop-$scope") {
                val record = execute(listOf(group(group(stop(scope), mark("inner-skip")), mark("parent-tail")), mark("root-tail")))
                check(record.status == RunStatus.SUCCESS) { record.error.orEmpty() }
                check(record.steps.none { it.nodeId == "inner-skip" })
                check(record.steps.any { it.nodeId == "parent-tail" } == (scope == StopScope.CURRENT))
                check(record.steps.any { it.nodeId == "root-tail" } == (scope != StopScope.ROOT))
                JSONObject()
            }
            test("root-parent-stop") {
                val record = execute(listOf(stop(StopScope.PARENT), mark("skip")))
                check(record.status == RunStatus.SUCCESS && record.steps.none { it.nodeId == "skip" }); JSONObject()
            }
            test("parallel-stop-cancels-owned-sibling") {
                val started = CountDownLatch(1); val cancelled = AtomicInteger()
                val record = execute(listOf(group(ScriptNode(provider = "owned.pending"),
                    group(ScriptNode(provider = "owned.entered"), stop(StopScope.PARENT)), parallel = true), mark("tail"))) { handlers ->
                    handlers.register("owned.pending", ActionHandler { _, _, _ -> started.countDown(); PendingAction(CompletableFuture()) { cancelled.incrementAndGet() } }, ConditionHandler { false })
                    handlers.register("owned.entered", ActionHandler { _, _, _ -> check(started.await(5, TimeUnit.SECONDS)); true }, ConditionHandler { false })
                }
                check(record.status == RunStatus.SUCCESS && cancelled.get() == 1 && record.steps.any { it.nodeId == "tail" }); JSONObject()
            }
            test("wait-event-idle-resume") { waiting(context) }
            test("wait-variable-commit-transient") { waiting(context, variable = true) }
            test("wait-registration-transient") { waiting(context, rapid = true) }
            test("wait-timeout-ignores-continue-on-error") { waiting(context, timeout = true) }
            test("wait-cancel-cleans-subscriptions") { waiting(context, cancel = true) }
            test("repeat-waits-retire-resources") {
                val before = File("/proc/self/fd").list()?.size ?: -1
                val latencies = LongArray(16) { waiting(context, rapid = it % 2 == 0).getLong("latencyNs") }
                val after = File("/proc/self/fd").list()?.size ?: -1
                JSONObject().put("cycles", latencies.size).put("fdBefore", before).put("fdAfter", after)
                    .put("scope", "Every engine, subscription, timer executor and delivery lease checked retired; FD count is observational")
            }
            test("saved-rule-commit-state-and-unsubscribe") {
                val stores = UserStores(File(context.cacheDir, "owned-rule-state-${UUID.randomUUID()}"))
                try {
                    val store = stores.get(0).store
                    // Reuse a valid automatic rule; this isolated store never installs its trigger.
                    val rule = Samples.screen().copy(id = "owned-rule", enabled = false, actions = emptyList())
                    val seen = ArrayList<SavedRuleSnapshot>()
                    store.observeRuleStates(setOf(rule.id), seen::add).use {
                        for (value in listOf(false, true, false)) store.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule.copy(enabled = value))).build())
                        check(seen.map { it.states[rule.id]?.enabled } == listOf(null, false, true, false))
                        store.commit(P.Mutation.newBuilder().addDeletes(rule.id).build())
                        check(seen.last().states[rule.id] == null)
                    }
                    val size = seen.size
                    store.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule)).build()); check(seen.size == size)
                    check(RuleStateConditions.match(RuleSwitchState(true, false), false))
                    check(runCatching { RuleStateConditions.match(null, false) }.exceptionOrNull() is CapabilityUnavailable)
                    check(runCatching { RuleStateConditions.match(RuleSwitchState(false, false), false) }.exceptionOrNull() is CapabilityUnavailable)
                    JSONObject().put("snapshots", size)
                } finally { stores.close() }
            }
            test("wallpaper-android-decode-crop-fd-and-asset-leases") {
                val file = File(dir, "owned-original.png")
                val original = Bitmap.createBitmap(120, 60, Bitmap.Config.ARGB_8888)
                try {
                    for (y in 0 until 60) for (x in 0 until 120) original.setPixel(x, y, when { x < 30 -> Color.RED; x < 90 -> Color.GREEN; else -> Color.BLUE })
                    file.outputStream().use { check(original.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally { original.recycle() }
                val store = ImageAssetStore.get(context)
                val (hash, lease) = file.inputStream().use(store::import)
                val owner = "owned-device-draft-${UUID.randomUUID()}"
                val requestId = UUID.randomUUID().toString()
                var endpoint: WallpaperImages? = null
                var bodyFailure: Throwable? = null
                val cleanup = JSONArray()
                try {
                    store.working(owner, setOf(hash)); lease.close()
                    store.collectUnused(); store.acquire(hash).close()
                    val done = CompletableFuture<ByteArray>(); val calls = AtomicInteger()
                    val ownedEndpoint = WallpaperImages(context); endpoint = ownedEndpoint
                    ownedEndpoint.prepare(requestId, file.absolutePath, null, 60, 60,
                        object : IHukoriWallpaperImageResult.Stub() {
                            override fun complete(image: ParcelFileDescriptor?, error: String) {
                                calls.incrementAndGet()
                                try {
                                    check(error.isEmpty() && image != null) { error }
                                    ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(image.fileDescriptor)).use { done.complete(it.readBytes()) }
                                } catch (t: Throwable) { done.completeExceptionally(t) }
                            }
                        })
                    val bytes = done.get(15, TimeUnit.SECONDS)
                    val image = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                    try { check(image.width == 60 && image.height == 60 && image.getPixel(5, 30) == Color.GREEN && image.getPixel(54, 30) == Color.GREEN) }
                    finally { image.recycle() }
                    check(calls.get() == 1)
                } catch (error: Throwable) { bodyFailure = error; throw error }
                finally {
                    var cleanupFailure: Throwable? = null
                    fun retire(name: String, action: () -> Unit) {
                        val row = JSONObject().put("resource", name)
                        try { action(); row.put("passed", true) }
                        catch (error: Throwable) {
                            row.put("passed", false).put("error", error.stackTraceToString())
                            val previous = cleanupFailure
                            if (previous == null) cleanupFailure = error else if (previous !== error) previous.addSuppressed(error)
                        }
                        cleanup.put(row)
                    }
                    endpoint?.let { owned ->
                        retire("owned request cancellation") { owned.cancel(requestId) }
                        // This instance is created only by this test. Do not close the app's
                        // BridgeProvider service or the shared ImageAssetStore executor.
                        val executors = ArrayList<Pair<String, ExecutorService>>()
                        for (name in listOf("workers", "cancellations", "deadlines")) retire("$name shutdown") {
                            val executor = WallpaperImages::class.java.getDeclaredField(name).apply { isAccessible = true }
                                .get(owned) as ExecutorService
                            executors += name to executor
                            executor.shutdown()
                        }
                        for ((name, executor) in executors) retire("$name terminated") {
                            check(executor.awaitTermination(10, TimeUnit.SECONDS)) { "Owned $name did not terminate" }
                        }
                        retire("request ledger") {
                            val requests = WallpaperImages::class.java.getDeclaredField("requests").apply { isAccessible = true }
                                .get(owned) as Map<*, *>
                            check(requests.isEmpty()) { "Owned wallpaper request is still retained" }
                        }
                    }
                    retire("import lease") { lease.close() }
                    retire("draft image root") { store.working(owner, emptySet()) }
                    retire("unused asset") {
                        store.collectUnused()
                        check(runCatching { store.acquire(hash).use { } }.isFailure)
                    }
                    File(dir, "wallpaper-cleanup.json").writeText(cleanup.toString(2))
                    cleanupFailure?.let { error ->
                        val primary = bodyFailure
                        if (primary == null) throw error else if (primary !== error) primary.addSuppressed(error)
                    }
                }
                JSONObject().put("scope", "Owned image preparation, worker termination and original resource retirement; no system wallpaper write")
                    .put("cleanup", cleanup)
            }
        } catch (t: Throwable) { failure = t; File(dir, "failure.txt").writeText(t.stackTraceToString()) }
        File(dir, "result.json").writeText(JSONObject().put("passed", failure == null).put("package", PACKAGE).put("checks", checks)
            .put("scope", "Owned ART engine / store / image processing; controlled platform inputs; no system Hook or wallpaper mutation")
            .put("failure", failure?.stackTraceToString()).toString(2))
        runner.finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("directory", dir.absolutePath)
            putString("stream", "HUKORI_CONTROL_WAIT runtime passed=${failure == null} checks=${checks.length()}\n${failure?.stackTraceToString().orEmpty()}")
        })
    }
}
