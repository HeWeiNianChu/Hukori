package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Opt-in paired measurements; the baseline router is frozen from bb5a5831. */
class BroadcastRoutingBenchmarkTest {
    @Volatile private var sink = 0L
    private val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val thread = Thread.currentThread().id
    private fun allocated() = bean.getThreadAllocatedBytes(thread)
    private fun event(action: String) = TriggerEvent(id = "owned-measurement", provider = Providers.BROADCAST, userId = 0,
        values = mapOf("action" to JsonPrimitive(action)))
    private fun report(values: Map<String, Any>) = println("BROADCAST_BENCHMARK " + JsonObject(values.mapValues { (_, value) ->
        when (value) { is Number -> JsonPrimitive(value); is Boolean -> JsonPrimitive(value); else -> JsonPrimitive(value.toString()) }
    }))
    private fun measure(label: String, count: Int, same: Boolean, hit: Boolean, round: Int, legacy: Boolean, action: () -> Int) {
        repeat(4000) { sink += action() }
        val times = LongArray(4000)
        val gc = ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0) }
        val before = allocated(); val cpu = bean.currentThreadCpuTime
        var matches = 0L
        times.indices.forEach { index -> val start = System.nanoTime(); matches += action(); times[index] = System.nanoTime() - start }
        val usedCpu = bean.currentThreadCpuTime - cpu; val bytes = allocated() - before
        val collected = ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0) } - gc
        sink += matches
        times.sort()
        val expected = if (hit && count > 0) (if (same) count else 1) * times.size.toLong() else 0L
        assertEquals(expected, matches)
        report(mapOf("stage" to "router", "input" to if (legacy) "legacy" else "textMatchers", "candidate" to label, "subscriptions" to count, "sameAction" to same,
            "hit" to hit, "round" to round, "samples" to times.size, "cpuNanosPerEvent" to usedCpu / times.size,
            "bytesPerEvent" to bytes / times.size, "gcCount" to collected,
            "p50Nanos" to times[times.size / 2], "p95Nanos" to times[(times.size * .95).toInt()], "p99Nanos" to times[(times.size * .99).toInt()], "matches" to matches))
    }
    @Test fun pairedRouterMeasurements() {
        org.junit.Assume.assumeTrue(System.getenv("HUKORI_BROADCAST_BENCHMARK") == "true")
        for (legacy in listOf(false, true)) for (count in listOf(0, 1, 10, 100)) for (same in listOf(false, true)) {
            val rules = (0 until count).map { index ->
                val action = if (same) "owned.a" else "owned.$index"
                val spec = if (legacy) TriggerSpec(Providers.BROADCAST, broadcast = BroadcastSpec(actions = setOf(action)))
                    else TriggerTextMatching.withMatch(TriggerSpec(Providers.BROADCAST), "action",
                        TextMatchSpec(listOf(action), TextMatchMode.EXACT))
                RuleDefinition(id = "r$index", enabled = true, hook = null, triggers = listOf(TriggerInstance(id = "t", spec = spec)))
            }
            val old = BaselineBroadcastRouter().apply { replace(rules, 1) }
            val current = TriggerRouter().apply { replace(rules, 1) }
            for (hit in listOf(false, true)) {
                val captured = event(if (hit) (if (same) "owned.a" else "owned.0") else "unrelated")
                repeat(5) { round ->
                    val actions = listOf("baseline" to { old.candidates(captured).size }, "current" to { current.candidates(captured).size })
                    (if (round % 2 == 0) actions else actions.reversed()).forEach { (label, action) -> measure(label, count, same, hit, round, legacy, action) }
                }
            }
        }
    }
    @Test fun pairedBurstQueueMeasurements() {
        org.junit.Assume.assumeTrue(System.getenv("HUKORI_BROADCAST_BENCHMARK") == "true")
        for (count in listOf(1, 10, 100)) {
            val rules = (0 until count).map { index -> RuleDefinition(id = "r$index", enabled = true, hook = null,
                triggers = listOf(TriggerInstance(id = "t", spec = TriggerTextMatching.withMatch(TriggerSpec(Providers.BROADCAST), "action",
                    TextMatchSpec(listOf("owned.$index"), TextMatchMode.EXACT))))) }
            val old = BaselineBroadcastRouter().apply { replace(rules, 1) }
            val current = TriggerRouter().apply { replace(rules, 1) }
            val captured = event("owned.0")
            repeat(5) { round ->
                val actions = listOf("baseline" to { old.candidates(captured).size }, "current" to { current.candidates(captured).size })
                (if (round % 2 == 0) actions else actions.reversed()).forEach { (label, action) ->
                    val samples = 2000; val times = LongArray(samples); val matches = AtomicLong(); val depth = AtomicLong(); val maximum = AtomicLong()
                    var completed = CountDownLatch(100)
                    val queue = OccurrenceQueue<Pair<Int, Long>>(256) { (index, nanos) ->
                        matches.addAndGet(action().toLong()); times[index] = System.nanoTime() - nanos
                        depth.decrementAndGet(); completed.countDown()
                    }
                    try {
                        repeat(samples / 100) { burst ->
                            completed = CountDownLatch(100)
                            repeat(100) { item ->
                                val pending = depth.incrementAndGet(); maximum.accumulateAndGet(pending, ::maxOf)
                                assertTrue(queue.offer((burst * 100 + item) to System.nanoTime()))
                            }
                            assertTrue(completed.await(10, TimeUnit.SECONDS))
                        }
                        assertEquals(samples.toLong(), matches.get()); assertEquals(0L, queue.overflow.get()); assertEquals(0L, queue.failed.get())
                        times.sort()
                        report(mapOf("stage" to "queue-and-router", "candidate" to label, "subscriptions" to count, "round" to round,
                            "samples" to samples, "p50Nanos" to times[samples / 2], "p95Nanos" to times[(samples * .95).toInt()],
                            "p99Nanos" to times[(samples * .99).toInt()], "maxPending" to maximum.get(), "misses" to 0, "duplicates" to 0))
                    } finally { queue.close(); assertTrue(queue.awaitClosed(2000)) }
                }
            }
        }
    }
}
