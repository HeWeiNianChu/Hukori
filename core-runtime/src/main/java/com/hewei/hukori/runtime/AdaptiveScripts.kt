package com.hewei.hukori.runtime

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class ScriptOptimization { AUTO, SAFE }
enum class ScriptTier { COLD, SAFE, OPTIMIZING, OPTIMIZED, QUARANTINED }
data class ScriptPerformance(
    val digest: String, val state: ScriptTier, val mode: String, val executions: Long,
    val compileNanos: Long, val safeNanos: Long, val optimizedNanos: Long,
    val generatedBytes: Long, val reason: String?, val failures: Int,
    val safeWallNanos: Long = 0, val optimizedWallNanos: Long = 0, val pairedSamples: Long = 0
)

internal data class AdaptivePolicy(
    val hotCount: Int = 16, val samples: Int = 16, val capacity: Int = 256,
    val byteBudget: Long = 4L * 1024 * 1024, val minimumGain: Double = .10,
    val amortizationRuns: Int = 4096
)
internal interface ScriptVariant : AutoCloseable {
    val mode: String
    val bytes: Long get() = 0
    fun execute(bindings: Map<String, Any?>, token: RunToken): Any?
    override fun close() {}
}

internal interface ProfiledScript : ScriptVariant {
    fun snapshot(): ScriptPerformance
}

/** MVEL has already proven these expressions immutable and independent of bindings. */
internal class LiteralScript(source: String, private val value: Any?) : ProfiledScript {
    private val digest by lazy { scriptDigest(source) }
    private val calls = AtomicLong()
    override val mode = "reflective"
    override fun execute(bindings: Map<String, Any?>, token: RunToken): Any? {
        token.check();calls.incrementAndGet();token.check();return value
    }
    override fun snapshot() = ScriptPerformance(digest,ScriptTier.SAFE,mode,calls.get(),0,0,0,0,"literal",0)
}

/** One bounded compiler and code budget shared by all engines in this runtime class loader. */
private object AdaptiveCompilation {
    val bytes = AtomicLong()
    const val byteLimit = 4L * 1024 * 1024
    val executor = ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS, ArrayBlockingQueue(32),
        { task -> Thread(task, "hukori-script-compiler").apply {
            isDaemon = true
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, _ -> }
        } }, ThreadPoolExecutor.AbortPolicy())
}

internal class AdaptiveScheduler(val policy: AdaptivePolicy = AdaptivePolicy()) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val ownedBytes = AtomicLong()
    private inner class Job(val work: () -> Unit) : Runnable {
        val owner get() = this@AdaptiveScheduler
        override fun run() { if (!closed.get()) work() }
    }
    fun submit(job: () -> Unit): Boolean = synchronized(this) {
        if (closed.get()) return false
        try { AdaptiveCompilation.executor.execute(Job(job)); true }
        catch (_: java.util.concurrent.RejectedExecutionException) { false }
    }
    fun reserve(count: Long): Boolean = synchronized(this) {
        require(count >= 0)
        if (closed.get() || count > policy.byteBudget - ownedBytes.get()) return false
        while (true) {
            val old = AdaptiveCompilation.bytes.get()
            if (count > AdaptiveCompilation.byteLimit - old) return false
            if (AdaptiveCompilation.bytes.compareAndSet(old, old + count)) {
                ownedBytes.addAndGet(count)
                return true
            }
        }
        @Suppress("UNREACHABLE_CODE") false
    }
    fun release(count: Long) { ownedBytes.addAndGet(-count); AdaptiveCompilation.bytes.addAndGet(-count) }
    internal fun reservedBytes() = ownedBytes.get()
    override fun close(): Unit = synchronized(this) {
        closed.set(true)
        AdaptiveCompilation.executor.queue.removeIf { it is AdaptiveScheduler.Job && it.owner === this }
    }
}

/** Samples separate real invocations; never executes a script twice to compare tiers. */
internal class AdaptiveScript(
    private val source: String, private val safe: ScriptVariant,
    private val scheduler: AdaptiveScheduler,
    private val compile: (() -> ScriptVariant?)?,
    private val clock: () -> Long = System::nanoTime,
    private val ready: () -> Boolean = { true },
    cpuClock: (() -> Long)? = null
) : ProfiledScript {
    // Compare work performed by this caller, excluding scheduler/GC pauses and AST-lock waits.
    private val measure: () -> Long = cpuClock ?: if(isAndroidRuntime()) { { android.os.Debug.threadCpuTimeNanos() } } else clock
    private val digest by lazy { scriptDigest(source) }
    private var tier = ScriptTier.COLD
    private var candidate: ScriptVariant? = null
    private var closed = false
    private var calls = 0L
    private var safeTotal = 0L
    private var safeSamples = 0L
    private var fastTotal = 0L
    private var fastSamples = 0L
    private var safeWallTotal = 0L
    private var fastWallTotal = 0L
    private val wallRatios by lazy { DoubleArray(scheduler.policy.samples) }
    private var wallPairs = 0L
    private var compileTime = 0L
    private var failures = 0
    private var retryAt = 0L
    private var lastRun = 0L
    private var reason: String? = if (compile == null) "safe_only" else null
    private var active = 0
    private val retired = ArrayList<ScriptVariant>()
    private val users by lazy { java.util.IdentityHashMap<ScriptVariant, Int>() }
    private var warmup = 0
    private var safeDisposed = false
    private class SamplingLane(warmup: Int, val generation: Long) {
        var calls = 0L
        var inFlight = 0
        var safeWarmup = warmup
        var fastWarmup = warmup
        var pendingSafe = 0L
        var pendingWall = 0L
    }
    private var samplingGeneration = 0L
    private val threadCalls = LinkedHashMap<Long, SamplingLane>(16,.75f,true)
    override val mode: String get() = synchronized(this) {
        if (closed || tier == ScriptTier.QUARANTINED) safe.mode else candidate?.mode ?: safe.mode
    }

    override fun execute(bindings: Map<String, Any?>, token: RunToken): Any? {
        token.check()
        val began = clock()
        val selected: ScriptVariant
        val measuring: Boolean
        val lane: SamplingLane?
        synchronized(this) {
            active++
            calls++
            val hot = lastRun != 0L && began - lastRun < TimeUnit.SECONDS.toNanos(10)
            lastRun = began
            if (tier == ScriptTier.COLD) tier = ScriptTier.SAFE
            if (!closed && compile != null && candidate == null && tier != ScriptTier.OPTIMIZING &&
                calls >= scheduler.policy.hotCount && calls >= retryAt && hot && ready()) schedule()
            if (!closed && candidate != null && tier == ScriptTier.QUARANTINED &&
                (reason == "insufficient_gain" || reason == "latency_regression") && calls >= retryAt && hot) {
                tier = ScriptTier.OPTIMIZING
                safeTotal = 0; safeSamples = 0; fastTotal = 0; fastSamples = 0
                threadCalls.clear(); samplingGeneration++
                safeWallTotal = 0; fastWallTotal = 0; wallPairs = 0
                warmup = 0 // Reuse the already warmed code; never recompile a merely slower variant.
            }
            // Pair real calls on the same thread. Fast-core and slow-core samples
            // must contribute equally to both variants, even when callers finish at
            // different rates. Both ASTs warm independently on each caller.
            lane = if (candidate == null) null else {
                val thread = Thread.currentThread().id
                val samples = threadCalls.getOrPut(thread) { SamplingLane(warmup, samplingGeneration) }
                samples.calls++; samples.inFlight++
                if (threadCalls.size > 64) threadCalls.entries.iterator().run { next(); remove() }
                samples
            }
            val calibrating = tier == ScriptTier.OPTIMIZING || lane != null &&
                (lane.safeWarmup > 0 || lane.fastWarmup > 0)
            measuring = lane != null && lane.inFlight == 1 && (tier == ScriptTier.OPTIMIZING || tier == ScriptTier.OPTIMIZED &&
                (calibrating || lane.calls % 32L <= 1L))
            selected = candidate?.takeIf {
                (tier == ScriptTier.OPTIMIZED || tier == ScriptTier.OPTIMIZING) &&
                    if (calibrating) lane!!.calls % 2L == 0L else lane!!.calls % 32L != 0L
            } ?: safe
            if (selected !== safe) users[selected] = (users[selected] ?: 0) + 1
        }
        val wallBegan = if (measuring) clock() else 0L
        val measureBegan = if (measuring || lane == null) measure() else 0L
        var success = false
        try {
            return selected.execute(bindings, token).also { success = true }
        } catch (failure: Throwable) {
            if (selected !== safe && failure !is java.util.concurrent.CancellationException && failure !is DeadlineExceeded) {
                synchronized(this) { if (selected === candidate) quarantine("execution:" + failure.javaClass.simpleName) }
            }
            // A failed invocation may already have side effects. Only future calls fall back.
            throw failure
        } finally {
            val elapsed = if (measuring || lane == null) (measure() - measureBegan).coerceAtLeast(1) else 0L
            val wallElapsed = if (measuring) (clock() - wallBegan).coerceAtLeast(1) else 0L
            synchronized(this) {
                if (success && !closed) {
                    if (lane == null) {
                        if (candidate == null && selected === safe) { safeTotal += elapsed; safeSamples++ }
                    } else if (lane.generation != samplingGeneration) {
                        // A retry started while this invocation was still using the old window.
                    } else if (selected === safe) {
                        if (lane.safeWarmup > 0) lane.safeWarmup--
                        else if (measuring) { lane.pendingSafe = elapsed; lane.pendingWall = wallElapsed }
                    } else if (selected === candidate) {
                        if (lane.fastWarmup > 0) { lane.fastWarmup--; lane.pendingSafe = 0 }
                        else if (measuring && lane.pendingSafe > 0) {
                            safeTotal += lane.pendingSafe; safeSamples++
                            fastTotal += elapsed; fastSamples++
                            safeWallTotal += lane.pendingWall; fastWallTotal += wallElapsed
                            wallRatios[(wallPairs++ % wallRatios.size).toInt()] = wallElapsed.toDouble() / lane.pendingWall
                            lane.pendingSafe = 0
                            assess()
                        }
                    }
                } else if (lane != null) lane.pendingSafe = 0
                if (lane != null) lane.inFlight--
                active--
                if (selected !== safe) {
                    val count = users.getValue(selected) - 1
                    if (count == 0) users.remove(selected) else users[selected] = count
                }
                disposeRetired()
                if (active == 0 && closed) disposeSafe()
            }
        }
    }

    private fun schedule() {
        tier = ScriptTier.OPTIMIZING
        if (!scheduler.submit {
            val start = clock()
            var built: ScriptVariant? = null
            try {
                built = compile!!.invoke()
                synchronized(this) {
                    compileTime = (clock() - start).coerceAtLeast(1)
                    if (closed) { built?.close(); return@submit }
                    if (built == null) { quarantine("unsupported"); retryAt = Long.MAX_VALUE }
                    else if (!scheduler.reserve(built.bytes)) { built.close(); quarantine("code_budget") }
                    else {
                        threadCalls.clear(); samplingGeneration++
                        candidate = built; warmup = minOf(4, scheduler.policy.samples); safeTotal = 0; safeSamples = 0; fastTotal = 0; fastSamples = 0
                        safeWallTotal = 0; fastWallTotal = 0; wallPairs = 0
                        reason = null
                    }
                }
            } catch (error: Throwable) {
                built?.close()
                synchronized(this) { if (!closed) quarantine("compile:" + error.javaClass.simpleName) }
                if (error is VirtualMachineError || error is ThreadDeath) throw error
            }
        }) { tier = ScriptTier.SAFE; retryAt = calls + scheduler.policy.hotCount; reason = "compiler_busy" }
    }

    private fun assess() {
        if (candidate == null || safeSamples < scheduler.policy.samples || fastSamples < scheduler.policy.samples) return
        val baseline = safeTotal / safeSamples
        val fast = fastTotal / fastSamples
        val amortized = fast + compileTime / scheduler.policy.amortizationRuns
        // A single scheduler pause should not veto a useful tier, but a sustained
        // latency regression must not be hidden by a CPU-only win.
        val latencyRatio = wallRatios.sortedArray()[wallRatios.size / 2]
        if (amortized <= baseline * (1 - scheduler.policy.minimumGain) && latencyRatio <= 1.0) {
            tier = ScriptTier.OPTIMIZED
            reason = null
            // Keep a moving window so later regressions can demote a variant.
            if (fastSamples > 64) {
                fastTotal /= 2; fastSamples /= 2; safeTotal /= 2; safeSamples /= 2
                safeWallTotal /= 2; fastWallTotal /= 2
            }
        } else if (tier == ScriptTier.OPTIMIZING || fastSamples >= 64) quarantine(if (latencyRatio > 1.0) "latency_regression" else "insufficient_gain",retainCode=true)
    }

    private fun quarantine(why: String, retainCode:Boolean=false) {
        if (!retainCode) candidate?.let { retired.add(it); candidate = null }
        tier = ScriptTier.QUARANTINED; reason = why; failures++
        retryAt = calls + maxOf(256L, scheduler.policy.hotCount.toLong() shl failures.coerceAtMost(12))
        disposeRetired()
    }
    private fun disposeRetired() {
        if (retired.isEmpty()) return
        val iterator = retired.iterator()
        while (iterator.hasNext()) {
            val variant = iterator.next()
            if (!users.containsKey(variant)) {
                iterator.remove(); scheduler.release(variant.bytes); variant.close()
            }
        }
    }
    private fun disposeSafe() { if (!safeDisposed) { safeDisposed = true; safe.close() } }
    override fun snapshot(): ScriptPerformance = synchronized(this) {
        ScriptPerformance(digest,tier,mode,calls,compileTime,
            if(safeSamples==0L)0 else safeTotal/safeSamples,if(fastSamples==0L)0 else fastTotal/fastSamples,
            candidate?.bytes ?: 0,reason,failures,
            if(safeSamples==0L)0 else safeWallTotal/safeSamples,
            if(fastSamples==0L)0 else fastWallTotal/fastSamples,wallPairs)
    }
    override fun close() = synchronized(this) {
        if (!closed) {
            closed = true
            candidate?.let { retired.add(it); candidate = null }
            disposeRetired(); if (active == 0) disposeSafe()
        }
    }
}

internal class ScriptProfiles<K>(private val capacity: Int) : AutoCloseable {
    private val entries = LinkedHashMap<K, ProfiledScript>(16,.75f,true)
    private var closed = false
    @Synchronized fun obtain(key: K, create: () -> ProfiledScript): ProfiledScript {
        check(!closed) { "Script engine is closed" }
        return entries[key] ?: create().also {
        entries[key] = it
        if (entries.size > capacity) { val eldest=entries.entries.iterator();val old=eldest.next();eldest.remove();old.value.close() }
    }
    }
    @Synchronized fun snapshots() = entries.values.map { it.snapshot() }
    @Synchronized fun remove(predicate:(K)->Boolean) {
        val iterator=entries.iterator()
        while(iterator.hasNext()){val entry=iterator.next();if(predicate(entry.key)){iterator.remove();entry.value.close()}}
    }
    @Synchronized override fun close() { closed = true; entries.values.forEach { it.close() };entries.clear() }
}

internal fun bindingShape(bindings: Map<String, Any?>): List<Pair<String, Class<*>?>> =
    bindings.entries.map { it.key to it.value?.javaClass }.sortedBy { it.first }

internal data class ScriptProfileKey(val source:String,val shape:List<Pair<String,Class<*>?>>,val owner:Any?=null,val sharedBuiltins:Boolean=false)
