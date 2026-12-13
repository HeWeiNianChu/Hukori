package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import org.junit.Assert.*
import org.junit.Test

class ScreenSubscriptionStatusTest {
    private class Port : ScreenContentPort {
        var fail = false
        var calls = 0
        var interests = emptyList<ScreenQuery>()
        override fun setInterests(queries: List<ScreenQuery>, changed: (ScreenChange) -> Unit) {
            calls++
            check(!fail) { "连接失败" }
            interests = queries
        }
        override fun capture(query: ScreenQuery, token: RunToken): ScreenSnapshot = error("Unexpected capture")
        override fun close() = Unit
    }

    @Test fun failedSubscriptionAndRemovalRecoverOnlyAfterThePortAcceptsThePlan() {
        val port = Port()
        val tasks = object : ScreenTaskQueue {
            override fun post(delayMs: Long, task: () -> Unit) = AutoCloseable {}
            override fun close() = Unit
        }
        val errors = mutableMapOf("keys" to "按键错误")
        val owner = ScreenContentSubscriptions(ScreenContentEngine(port, tasks), errors) { _, _, _ -> error("Unexpected event") }
        val router = TriggerRouter()
        val empty = router.plan
        val rule = RuleDefinition(enabled = true, triggers = listOf(TriggerInstance(spec = TriggerSpec(ScreenContent.WATCH))))
        router.replace(listOf(rule), 1)
        val active = router.plan
        fun warning() = SystemEventAvailability.error(ScreenContent.WATCH, errors)
        try {
            port.fail = true
            owner.update(active)
            assertEquals("屏幕采集不可用：连接失败", warning())
            port.fail = false
            owner.update(active)
            assertNull(warning())
            assertTrue(port.interests.isNotEmpty())
            val activeCalls = port.calls
            owner.update(active)
            assertEquals(activeCalls, port.calls)

            port.fail = true
            owner.update(empty)
            assertTrue(port.interests.isNotEmpty())
            assertNotNull(warning())
            owner.update(empty)
            assertNotNull(warning())
            errors[ScreenContent.WATCH] = "应用屏幕通道不可用"
            port.fail = false
            owner.update(empty)
            assertTrue(port.interests.isEmpty())
            assertEquals(mapOf("keys" to "按键错误", ScreenContent.WATCH to "应用屏幕通道不可用"), errors)
            assertEquals("应用屏幕通道不可用", warning())
            val emptyCalls = port.calls
            owner.update(empty)
            assertEquals(emptyCalls, port.calls)

            port.fail = true
            owner.update(active)
            assertNotNull(errors[ScreenContent.SUBSCRIPTION_ERROR])
            port.fail = false
            owner.close()
            assertFalse(errors.containsKey(ScreenContent.SUBSCRIPTION_ERROR))
            assertEquals("应用屏幕通道不可用", warning())
        } finally {
            port.fail = false
            owner.close()
        }
    }
}
