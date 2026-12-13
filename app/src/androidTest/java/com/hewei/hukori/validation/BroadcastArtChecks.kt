package com.hewei.hukori.validation

import android.os.Debug
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.BaselineBroadcastRouter
import com.hewei.hukori.runtime.TriggerRouter
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject

/** Pure routers in the owned instrumented manager process; no hooks or device state changes. */
internal object BroadcastArtChecks {
    @Volatile private var sink = 0L
    private fun stat(key: String): Long? = runCatching { Debug.getRuntimeStat(key)?.toLongOrNull() }.getOrNull()
    private fun measure(label: String, count: Int, same: Boolean, hit: Boolean, round: Int,
        legacy: Boolean, action: () -> Int): JSONObject {
        repeat(4000) { sink += action() }
        val samples = LongArray(4000)
        val bytes = stat("art.gc.bytes-allocated")
        val gc = stat("art.gc.gc-count")
        val cpu = Debug.threadCpuTimeNanos()
        var matches = 0L
        for (index in samples.indices) {
            val began = System.nanoTime()
            matches += action()
            samples[index] = System.nanoTime() - began
        }
        val usedCpu = Debug.threadCpuTimeNanos() - cpu
        val afterBytes = stat("art.gc.bytes-allocated")
        val afterGc = stat("art.gc.gc-count")
        val expected = if (hit && count > 0) (if (same) count else 1) * samples.size.toLong() else 0L
        check(matches == expected) { "Router benchmark changed matching semantics" }
        sink += matches
        samples.sort()
        return JSONObject().put("candidate", label).put("subscriptions", count).put("sameAction", same)
            .put("hit", hit).put("round", round).put("input", if (legacy) "legacy" else "textMatchers")
            .put("samples", samples.size).put("cpuNanosPerEvent", usedCpu / samples.size)
            .put("processBytesPerEvent", if (bytes != null && afterBytes != null && afterBytes >= bytes)
                (afterBytes - bytes) / samples.size else JSONObject.NULL)
            .put("processGcCount", if (gc != null && afterGc != null && afterGc >= gc) afterGc - gc else JSONObject.NULL)
            .put("p50Nanos", samples[samples.size / 2]).put("p95Nanos", samples[(samples.size * .95).toInt()])
            .put("p99Nanos", samples[(samples.size * .99).toInt()]).put("matches", matches)
    }
    @JvmStatic fun run(): JSONObject {
        val rows = JSONArray()
        for (legacy in listOf(false, true)) for (count in listOf(0, 1, 10, 100)) for (same in listOf(false, true)) {
            val rules = (0 until count).map { index ->
                val action = if (same) "owned.a" else "owned.$index"
                val spec = if (legacy) TriggerSpec(Providers.BROADCAST, broadcast = BroadcastSpec(actions = setOf(action)))
                    else TriggerTextMatching.withMatch(TriggerSpec(Providers.BROADCAST), "action",
                        TextMatchSpec(listOf(action), TextMatchMode.EXACT))
                RuleDefinition(id = "r$index", enabled = true, hook = null,
                    triggers = listOf(TriggerInstance(id = "t", spec = spec)))
            }
            val baseline = BaselineBroadcastRouter().apply { replace(rules, 1) }
            val current = TriggerRouter().apply { replace(rules, 1) }
            for (hit in listOf(false, true)) {
                val event = TriggerEvent(id = "owned-measurement", provider = Providers.BROADCAST, userId = 0,
                    values = mapOf("action" to JsonPrimitive(if (hit) (if (same) "owned.a" else "owned.0") else "unrelated")))
                repeat(5) { round ->
                    val candidates = listOf("baseline" to { baseline.candidates(event).size }, "current" to { current.candidates(event).size })
                    for ((label, action) in if (round % 2 == 0) candidates else candidates.reversed())
                        rows.put(measure(label, count, same, hit, round, legacy, action))
                }
            }
        }
        check(rows.length() == 320)
        return JSONObject().put("boundary", "Owned manager ART routers only; allocation/GC counters are process-wide, CPU is benchmark-thread-only. No system callback, transport or battery measurement.")
            .put("baseline", "bb5a5831ec8142eb2c265bb5a9118fa77a861b2e").put("warmup", 4000).put("rounds", 5).put("rows", rows)
    }
}
