package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.fixtures.TouchIdleTimelineBaseline
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

class TouchIdleEquivalenceTest {
    private val main = DeviceDisplay("physical:1", "main", 0, 1, true, true)
    private val external = DeviceDisplay("physical:2", "external", 4096, 2, false, false)
    private fun interest(id: String = "a", duration: Long = 1000) =
        TouchIdleTimeline.Interest(id, id, TouchIdleTriggerSpec(duration, DisplaySelection(DisplayScope.ALL)))
    private fun ready() = TouchIdleTimeline().apply {
        configure(listOf(interest()), 0, 10000)
        topology(listOf(main, external), 10000)
    }

    @Test fun everyMoveUpdatesTheExactBaselineWithoutRequestingAnotherNotification() {
        val timeline = ready()
        repeat(999) { offset -> assertFalse(timeline.touch(4096, 10001L + offset, 10001L + offset, 4098, 2)) }
        assertTrue(timeline.due(11000).isEmpty())
        assertEquals(11999L, timeline.nextDeadline)
        assertTrue(timeline.due(11998).isEmpty())
        val event = timeline.due(11999).single()
        assertEquals(10999L, event.lastTouch)
        assertEquals(1000L, event.idle)
        assertNull(timeline.nextDeadline)
        assertTrue(timeline.touch(4096, 11999, 11999, 4098, 3))
        assertEquals(12999L, timeline.nextDeadline)
    }

    @Test fun cachedDisplayIsInvalidatedOnRemapRemovalAndClear() {
        val timeline = ready()
        timeline.touch(4096, 10500, 10500, 4098, 2)
        timeline.topology(listOf(main, external.copy(logicalId = 8192)), 10600)
        assertFalse(timeline.touch(4096, 11000, 11000, 4098, 2))
        timeline.touch(8192, 11200, 11200, 4098, 2)
        assertTrue(timeline.due(11600).isEmpty())
        assertEquals(11200L, timeline.due(12200).single().lastTouch)
        timeline.clear()
        timeline.configure(listOf(interest()), 0, 13000)
        timeline.topology(listOf(main), 13000)
        assertFalse(timeline.touch(8192, 13999, 13999, 4098, 2))
        assertNull(timeline.due(14000).single().lastTouch)
    }

    @Test fun earlierRearmIsReportedWhileUnchangedAndPausedNoticesAreNot() {
        val timeline = TouchIdleTimeline().apply {
            configure(listOf(interest(), interest("hour", 3_600_000)), 0, 10000)
            topology(listOf(main, external), 10000)
        }
        assertEquals("a", timeline.due(11000).single().interest.ruleId)
        assertTrue(timeline.touch(4096, 11500, 11500, 4098, 1))
        assertEquals(12500L, timeline.nextDeadline)
        assertFalse(timeline.touch(0, 12000, 12000, 4098, 6))
        timeline.pause()
        assertFalse(timeline.touch(4096, 12200, 12200, 4098, 5))
        assertNull(timeline.nextDeadline)
        timeline.topology(listOf(main, external), 12300)
        assertEquals(13200L, timeline.nextDeadline)
        assertEquals(12200L, timeline.due(13200).single().lastTouch)
    }

    @Test fun seededEventStreamsMatchThePreviousReleaseIncludingLifecycleAndInvalidTimes() {
        repeat(32) { seed ->
            val random = Random(seed.toLong())
            val actual = TouchIdleTimeline()
            val previous = TouchIdleTimelineBaseline()
            var now = 10000L
            var user = 0
            var generation = 0
            var screens = listOf(main, external)
            var interests = listOf(interest(), interest("long", 600_000))
            fun configure() {
                actual.configure(interests, user, now)
                previous.configure(interests.map {
                    TouchIdleTimelineBaseline.Interest(it.ruleId, it.triggerId, it.config, it.subscriptionKey)
                }, user, now)
            }
            fun topology() { actual.topology(screens, now); previous.topology(screens, now) }
            fun due() {
                val expected = previous.due(now).map {
                    listOf(it.interest.ruleId, it.interest.triggerId, it.interest.subscriptionKey,
                        it.baseline, it.lastTouch, it.idle, it.displays)
                }
                val found = actual.due(now).map {
                    listOf(it.interest.ruleId, it.interest.triggerId, it.interest.subscriptionKey,
                        it.baseline, it.lastTouch, it.idle, it.displays)
                }
                assertEquals("seed=$seed at=$now", expected, found)
            }
            configure(); topology()
            repeat(2000) { step ->
                now += random.nextInt(31)
                when (random.nextInt(100)) {
                    in 0..59 -> {
                        val id = listOf(0, 4096, 8192, Int.MAX_VALUE)[random.nextInt(4)]
                        val time = when (random.nextInt(12)) {
                            0 -> -1L
                            1 -> now + 10000
                            2 -> now - 1000
                            else -> now - random.nextInt(4)
                        }
                        val source = if (random.nextInt(10) == 0) 257 else 4098
                        val action = random.nextInt(13)
                        val before = actual.nextDeadline
                        previous.touch(id, time, now, source, action)
                        assertEquals("notification change seed=$seed step=$step", before != previous.nextDeadline,
                            actual.touch(id, time, now, source, action))
                    }
                    in 60..76 -> { now += random.nextInt(2000); due() }
                    in 77..82 -> {
                        val scope = DisplayScope.entries[random.nextInt(DisplayScope.entries.size)]
                        interests = listOf(interest(), interest("long", 600_000),
                            interest("scope", 1000L * (1 + random.nextInt(3))).copy(config =
                                TouchIdleTriggerSpec(1000, DisplaySelection(scope, setOf("physical:2")))))
                        configure()
                    }
                    in 83..87 -> {
                        screens = when (random.nextInt(4)) {
                            0 -> listOf(main)
                            1 -> listOf(main, external)
                            2 -> listOf(main.copy(systemState = 1), external.copy(logicalId = 8192))
                            else -> listOf(main, external.copy(id = "physical:3"))
                        }
                        topology()
                    }
                    88, 89 -> { actual.pause(); previous.pause() }
                    90 -> { actual.topologyFailed(now); previous.topologyFailed(now) }
                    91 -> { actual.clear(); previous.clear(); configure(); topology() }
                    92 -> { user = if (user == 0) 1024 else 0; configure() }
                    93 -> { interests = interests.map { it.copy(subscriptionKey = "generation:${++generation}") }; configure() }
                    else -> configure()
                }
                assertEquals("deadline seed=$seed step=$step", previous.nextDeadline, actual.nextDeadline)
                assertEquals(previous.unavailable, actual.unavailable)
            }
            topology(); now += 4_000_000; due(); now++; due()
        }
    }
}
