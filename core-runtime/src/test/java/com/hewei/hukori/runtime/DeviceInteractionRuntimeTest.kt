package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Exercises production routing, sample ownership and failure propagation without platform effects. */
class DeviceInteractionRuntimeTest {
    private fun plan(provider: String, vararg values: Pair<String, String>) = SystemControls.parse(
        ScriptNode(provider = provider, configuration = values.associate { it.first to JsonPrimitive(it.second) }))
    private fun result(value: Any?): Any? = if(value is PendingAction) value.future.get(3, TimeUnit.SECONDS) else value

    @Test fun allInteractionActionsKeepTheirDomainUserAndStructuredOutput() {
        val plans = listOf(
            plan(DeviceInteractions.OPEN, "uri" to "geo:0,0"),
            plan(DeviceInteractions.WRITE, "text" to "fixture"), plan(DeviceInteractions.READ),
            plan(DeviceInteractions.KEY), plan(DeviceInteractions.VIBRATE),
            plan(DeviceInteractions.SPEAK, "text" to "fixture", "stream" to "ALARM"),
            plan(DeviceInteractions.MEDIA, "target" to "APP", "packageName" to "fixture.player"),
        )
        val users = mutableListOf<Int>()
        val calls = mutableListOf<Pair<ControlDomain, String>>()
        val controller = SystemControlController(SystemControlBackend { domain, user ->
            synchronized(users) { users += user }
            object : SystemControlBinding {
                override fun execute(plan: SystemControlPlan, token: RunToken): Any {
                    synchronized(calls) { calls += domain to plan.provider }
                    return mapOf("provider" to plan.provider, "values" to plan.values)
                }
                override fun read(plan: SystemControlPlan, token: RunToken): Any = error("Action reached condition reader")
                override fun matches(plan: SystemControlPlan, value: Any): Boolean = error("Action reached matcher")
            }
        }, { 10 })
        val prepared = plans.map(controller::prepare)
        try {
            plans.zip(prepared).forEach { (plan, script) ->
                assertEquals(mapOf("provider" to plan.provider, "values" to plan.values), result(script.execute(emptyMap(), RunToken())))
            }
            assertEquals(plans.map { ControlDomain.of(it.provider) to it.provider }, calls)
            assertEquals(List(6) { 10 }, users) // read/write borrow the same clipboard binding
        } finally {
            prepared.forEach { it.close() }; controller.close(); assertTrue(controller.awaitClosed(3000))
        }
    }

    @Test fun clipboardConditionsShareOneRoundButNextRoundAndReadActionUseFreshContent() {
        val reads = AtomicInteger()
        var snapshot = ClipboardSnapshot(listOf(ClipboardItem(text = "fixture 123")))
        val controller = SystemControlController(SystemControlBackend { domain, _ ->
            check(domain == ControlDomain.CLIPBOARD)
            object : SystemControlBinding {
                override fun execute(plan: SystemControlPlan, token: RunToken) = (read(plan, token) as ClipboardSnapshot).asMap()
                override fun read(plan: SystemControlPlan, token: RunToken): Any { reads.incrementAndGet(); return snapshot }
                override fun sampleKey(plan: SystemControlPlan): Any = "clipboard-snapshot"
                override fun matches(plan: SystemControlPlan, value: Any) = (value as ClipboardSnapshot).matches(plan)
            }
        }, { 0 })
        val prepared = listOf(plan(DeviceInteractions.CLIP_STATE), plan(DeviceInteractions.CLIP_TYPE),
            plan(DeviceInteractions.CLIP_TEXT, "text" to "123"), plan(DeviceInteractions.READ)).map(controller::prepare)
        try {
            val round = RunToken().apply { nativeCondition = true }
            assertEquals(true, result(prepared[0].execute(emptyMap(), round)))
            snapshot = ClipboardSnapshot()
            assertEquals(true, result(prepared[1].execute(emptyMap(), round)))
            assertEquals(true, result(prepared[2].execute(emptyMap(), round)))
            assertEquals(1, reads.get())
            val next = RunToken().apply { nativeCondition = true }
            prepared.take(3).forEach { assertEquals(false, result(it.execute(emptyMap(), next))) }
            assertEquals(2, reads.get())
            val output = result(prepared[3].execute(emptyMap(), round)) as Map<*, *>
            assertEquals(true, output["empty"]); assertNull(output["text"]); assertEquals(3, reads.get())
        } finally {
            prepared.forEach { it.close() }; controller.close(); assertTrue(controller.awaitClosed(3000))
        }
    }

    @Test fun unreadableClipboardNeverBecomesEmptyFalseOrAReusableSample() {
        val error = CapabilityUnavailable("locked clipboard fixture")
        var readable = false
        val matches = AtomicInteger()
        val controller = SystemControlController(SystemControlBackend { _, _ ->
            object : SystemControlBinding {
                override fun execute(plan: SystemControlPlan, token: RunToken) = (read(plan, token) as ClipboardSnapshot).asMap()
                override fun read(plan: SystemControlPlan, token: RunToken): Any {
                    if(!readable) throw error
                    return ClipboardSnapshot()
                }
                override fun sampleKey(plan: SystemControlPlan): Any = "clipboard-snapshot"
                override fun matches(plan: SystemControlPlan, value: Any): Boolean {
                    matches.incrementAndGet(); return (value as ClipboardSnapshot).matches(plan)
                }
            }
        }, { 0 })
        val prepared = listOf(plan(DeviceInteractions.CLIP_STATE, "state" to "EMPTY"),
            plan(DeviceInteractions.CLIP_TYPE), plan(DeviceInteractions.CLIP_TEXT), plan(DeviceInteractions.READ)).map(controller::prepare)
        try {
            val round = RunToken().apply { nativeCondition = true }
            prepared.forEach { script ->
                val failure = assertThrows(ExecutionException::class.java) { result(script.execute(emptyMap(), round)) }
                assertSame(error, failure.cause)
            }
            assertEquals(0, matches.get())
            readable = true
            assertEquals(true, result(prepared[0].execute(emptyMap(), round)))
            assertEquals(1, matches.get())
        } finally {
            prepared.forEach { it.close() }; controller.close(); assertTrue(controller.awaitClosed(3000))
        }
    }
}
