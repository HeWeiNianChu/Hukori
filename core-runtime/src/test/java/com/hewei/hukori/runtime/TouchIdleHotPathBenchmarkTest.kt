package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.fixtures.TouchIdleTimelineBaseline
import com.sun.management.ThreadMXBean
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.lang.management.ManagementFactory

/** Paired JVM measurements; opt in with HUKORI_TOUCH_IDLE_BENCHMARK=1. Not an ART/power benchmark. */
class TouchIdleHotPathBenchmarkTest {
    @Volatile private var consumed = 0L
    private val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
    private val thread = Thread.currentThread().threadId()
    private fun interests(count: Int) = List(count) {
        TouchIdleTimeline.Interest("rule:$it", "trigger:$it", TouchIdleTriggerSpec(600_000L + it * 1000,
            DisplaySelection(DisplayScope.ALL)))
    }
    private val secondDisplay = System.getenv("HUKORI_TOUCH_IDLE_SECOND_DISPLAY")?.toInt() ?: 4096
    private val displays = listOf(DeviceDisplay("physical:1", "main", 0, 1, true, true),
        DeviceDisplay("physical:2", "external", secondDisplay, 2, false, false))

    private fun sample(count: Int, alternating: Boolean, candidate: Boolean, events: Int, round: Int) {
        val interests = interests(count)
        val current = TouchIdleTimeline().apply { configure(interests, 0, 10000); topology(displays, 10000) }
        val legacy = TouchIdleTimelineBaseline().apply {
            configure(interests.map { TouchIdleTimelineBaseline.Interest(it.ruleId, it.triggerId, it.config) }, 0, 10000)
            topology(displays, 10000)
        }
        var scheduled = 610_000L
        var checks = 0L
        val bytesBefore = bean.getThreadAllocatedBytes(thread)
        val cpuStarted = bean.currentThreadCpuTime
        val started = System.nanoTime()
        if (candidate) {
            repeat(events) { i ->
                if (current.touch(if (alternating && i and 1 == 1) secondDisplay else 0, 10000L+i, 10000L+i, 4098, 2)) {
                    checks++
                    val next = current.nextDeadline
                    if (next != null && next != scheduled) scheduled = next
                }
            }
        } else {
            repeat(events) { i ->
                if (legacy.touch(if (alternating && i and 1 == 1) secondDisplay else 0, 10000L+i, 10000L+i, 4098, 2)) {
                    checks++
                    val next = legacy.nextDeadline
                    if (next != null && next != scheduled) scheduled = next
                }
            }
        }
        val duration = System.nanoTime() - started
        val cpuDuration = bean.currentThreadCpuTime - cpuStarted
        val bytes = bean.getThreadAllocatedBytes(thread) - bytesBefore
        consumed = scheduled + checks + if (candidate) current.due(10_000_000).size else legacy.due(10_000_000).size
        println("HUKORI_TOUCH_IDLE_BENCH {\"rules\":$count,\"alternating\":$alternating," +
            "\"secondDisplay\":$secondDisplay,\"variant\":\"${if (candidate) "candidate" else "baseline"}\",\"round\":$round," +
            "\"events\":$events,\"nanos\":$duration,\"cpuNanos\":$cpuDuration,\"allocatedBytes\":$bytes,\"scheduleChecks\":$checks}")
    }

    @Test fun pairedSteadyTouchWorkloads() {
        assumeTrue(System.getenv("HUKORI_TOUCH_IDLE_BENCHMARK") == "1")
        bean.isThreadAllocatedMemoryEnabled = true
        // Warm both lookup shapes and reporting before any measurement. Keep negative-round
        // records too: first enabling logging must not deoptimize the initial measured scenario.
        repeat(120) {
            sample(1, false, false, 250_000, -1); sample(1, false, true, 250_000, -1)
            sample(1, true, true, 250_000, -1); sample(1, true, false, 250_000, -1)
        }
        for (count in listOf(1, 64, 3200)) for (alternating in listOf(false, true)) {
            repeat(6) { sample(count, alternating, false, 100_000, -1); sample(count, alternating, true, 100_000, -1) }
            repeat(12) { round ->
                val first = round % 2 == 0
                sample(count, alternating, first, 250_000, round)
                sample(count, alternating, !first, 250_000, round)
            }
        }
    }
}
