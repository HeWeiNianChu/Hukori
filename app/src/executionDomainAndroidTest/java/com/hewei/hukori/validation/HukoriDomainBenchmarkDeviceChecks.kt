package com.hewei.hukori.validation

import android.content.Context
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Pure owned-process scheduler measurement. No system action, hook, or remote execution. */
internal object HukoriDomainBenchmarkDeviceChecks {
    fun measure(context: Context): JSONObject {
        check(context.packageName == HukoriDomainDeviceChecks.PACKAGE)
        check(android.os.Build.MODEL == "GM1910" && android.os.Build.DEVICE == "guacamoleb")
        val rows = JSONArray()
        val timer = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
        val active = AtomicInteger()
        val peak = AtomicInteger()
        fun bytes() = Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()
        fun scope(actions: List<ScriptNode>, execution: FlowExecution) = ScriptNode(
            provider = ExecutionDomains.ACTION,
            configuration = ExecutionDomains.config(ExecutionDomainSpec(execution = execution, actions = actions)))
        try {
            LocalRuntimeHost(context, ShellExecutor()).use { host ->
                val done = LinkedBlockingQueue<ExecutionRecord>()
                RuleEngine("owned-domain-benchmark", context = context, host = host,
                    changed = { if (it.status != RunStatus.RUNNING) done.offer(it) },
                    configureHandlers = { handlers ->
                        handlers.register("bench.domain.wait", ActionHandler { _, _, _ ->
                            peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                            val future = CompletableFuture<Any?>()
                            val ended = java.util.concurrent.atomic.AtomicBoolean()
                            fun finishWait() { if (ended.compareAndSet(false, true)) active.decrementAndGet() }
                            val ticket = timer.schedule({ finishWait(); future.complete(true) }, 2, TimeUnit.MILLISECONDS)
                            PendingAction(future) { if (ticket.cancel(false)) finishWait() }
                        }, ConditionHandler { it == true })
                    }).use { engine ->
                    for (workload in listOf("wait", "script", "mixed", "nested")) {
                        for (count in listOf(1, 4, 16, 64)) for (mode in FlowExecution.entries) {
                            val leaves = List(count) { index ->
                                if (workload == "script" || workload == "mixed" && index % 2 == 0)
                                    ScriptNode(language = Language.MVEL, source = "total=0; for(i=0;i<500;i++){total+=i;} total")
                                else ScriptNode(provider = "bench.domain.wait")
                            }
                            val children = if (workload == "nested") leaves.chunked(4).map { scope(it, FlowExecution.PARALLEL) } else leaves
                            val rule = RuleDefinition(hook = null, actions = listOf(scope(children, mode)))
                            engine.prepareRule(rule)
                            val raw = JSONArray()
                            val samples = ArrayList<Long>()
                            val preparations = ArrayList<Long>()
                            val totals = ArrayList<Long>()
                            val leafIds = leaves.map { it.id }.toSet()
                            peak.set(0)
                            repeat(25) { round ->
                                val retired = CountDownLatch(1)
                                val sample = rule.copy(id = java.util.UUID.randomUUID().toString())
                                val prepareBegan = SystemClock.elapsedRealtimeNanos()
                                engine.prepareRule(sample)
                                val preparation = SystemClock.elapsedRealtimeNanos() - prepareBegan
                                val beforeBytes = bytes()
                                val beforeCpu = Process.getElapsedCpuTime()
                                val began = SystemClock.elapsedRealtimeNanos()
                                engine.run(sample, retirementLease = AutoCloseable { retired.countDown() })
                                val record = requireNotNull(done.poll(15, TimeUnit.SECONDS)) { "Owned domain benchmark timed out" }
                                val elapsed = SystemClock.elapsedRealtimeNanos() - began
                                check(record.status == RunStatus.SUCCESS) { record.error.orEmpty() }
                                check(record.steps.count { it.nodeId in leafIds } == count)
                                check(retired.await(15, TimeUnit.SECONDS)) { "Owned run did not retire" }
                                val usedCpu = Process.getElapsedCpuTime() - beforeCpu
                                val afterBytes = bytes()
                                if (round >= 5) {
                                    samples += elapsed
                                    preparations += preparation
                                    totals += preparation + elapsed
                                    raw.put(JSONObject().put("elapsedNs", elapsed).put("preparationNs", preparation).put("prepareAndRunNs", preparation + elapsed)
                                        .put("queueNs", record.queueDurationNs ?: 0L).put("processCpuMs", usedCpu)
                                        .put("allocatedBytes", if (beforeBytes != null && afterBytes != null) afterBytes - beforeBytes else JSONObject.NULL))
                                }
                                engine.forgetRule(sample.id)
                            }
                            engine.forgetRule(rule.id)
                            samples.sort(); preparations.sort(); totals.sort()
                            check(active.get() == 0 && peak.get() <= 4)
                            rows.put(JSONObject().put("workload", workload).put("children", count).put("strategy", mode.name)
                                .put("samples", samples.size).put("p50Ns", samples[10]).put("p95Ns", samples[18])
                                .put("p99Ns", samples[19]).put("prepareP50Ns", preparations[10]).put("prepareP95Ns", preparations[18])
                                .put("prepareAndRunP50Ns", totals[10]).put("prepareAndRunP95Ns", totals[18])
                                .put("pendingWaitPeak", peak.get()).put("raw", raw))
                        }
                    }
                    engine.close()
                    check(engine.awaitClosed(5000)) { "Owned benchmark engine did not close" }
                }
            }
        } finally {
            timer.shutdownNow()
            check(timer.awaitTermination(5, TimeUnit.SECONDS))
        }
        return JSONObject().put("boundary", "Owned ART execution-domain scheduling; 2ms one-shot waits and pure MVEL; no platform action")
            .put("warmups", 5).put("samplesPerCase", 20).put("p99IsSampleMaximum", true).put("results", rows)
    }
}
