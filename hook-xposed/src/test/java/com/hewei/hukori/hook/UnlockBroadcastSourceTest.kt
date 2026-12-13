package com.hewei.hukori.hook

import android.content.Intent
import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.TriggerRouter
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class UnlockBroadcastSourceTest {
    @get:Rule val directory = TemporaryFolder()
    private val boot = "12345678-1234-1234-1234-123456789abc"
    private fun rule(mode: String) = RuleDefinition(id = "r", enabled = true, hook = null,
        triggers = listOf(TriggerInstance(id = "t", spec = TriggerSpec(ScreenTriggers.UNLOCK, configuration = mapOf("mode" to JsonPrimitive(mode))))))
    @Test fun noDemandCreatesNeitherReceiverNorHistoryAndLateFirstIsUnavailable() {
        val platform = RegisteredBroadcastSourceTest.Platform()
        val router = TriggerRouter(); val errors = HashMap<String, String>()
        val file = directory.root.resolve("state")
        val source = UnlockBroadcastSource(platform, boot, true, { 0 }, { router.plan }, { _, _ -> fail("no event") },
            { k, v -> if (v == null) errors.remove(k) else errors[k] = v }, {}, GenerationGate(), file)
        source.update()
        assertFalse(file.exists()); assertTrue(platform.calls.isEmpty())
        router.replace(listOf(rule("FIRST_BOOT")), 1); source.update()
        assertEquals(setOf("r:t"), errors.keys); assertTrue(platform.calls.isEmpty())
        source.close()
    }
    @Test fun timelySavedDemandBuffersFirstUnlockThenRetiresConsumedOwner() {
        val platform = RegisteredBroadcastSourceTest.Platform(); val router = TriggerRouter()
        router.replace(listOf(rule("FIRST_BOOT")), 1)
        val events = ArrayList<TriggerEvent>(); val captured = CountDownLatch(1)
        val source = UnlockBroadcastSource(platform, boot, true, { 0 }, { router.plan }, { event, _ -> events += event },
            { _, message -> if (message != null) fail(message) }, { captured.countDown() }, GenerationGate(), directory.root.resolve("state"))
        try {
            source.update(router.plan, early = true, beforeApps = { true })
            assertEquals(1, platform.calls.size)
            val receiver = platform.calls.single().first
            receiver.onReceive(platform, Intent(Intent.ACTION_USER_PRESENT))
            assertTrue(captured.await(5, TimeUnit.SECONDS))
            assertTrue(events.isEmpty()) // No execution before the system engine is ready.
            source.update()
            assertEquals(JsonPrimitive(true), events.single().values["firstInBoot"])
            assertEquals(1, platform.closes)
            receiver.onReceive(platform, Intent(Intent.ACTION_USER_PRESENT))
            assertEquals(1, events.size)
        } finally { source.close() }
    }
    @Test fun unavailableFirstDoesNotDisableEveryUnlock() {
        val platform = RegisteredBroadcastSourceTest.Platform(); val router = TriggerRouter()
        val every = rule("EVERY")
        router.replace(listOf(every, rule("FIRST_BOOT").copy(id = "first")), 1)
        val events = ArrayList<TriggerEvent>(); val delivered = CountDownLatch(1); val errors = HashMap<String, String>()
        val source = UnlockBroadcastSource(platform, boot, false, { 0 }, { router.plan }, { event, _ -> events += event; delivered.countDown() },
            { k, v -> if (v == null) errors.remove(k) else errors[k] = v }, {}, GenerationGate(), directory.root.resolve("state"))
        try {
            source.update()
            assertEquals(setOf("first:t"), errors.keys)
            platform.calls.single().first.onReceive(platform, Intent(Intent.ACTION_USER_PRESENT))
            assertTrue(delivered.await(5, TimeUnit.SECONDS))
            assertEquals(JsonPrimitive(false), events.single().values["firstInBoot"])
            assertEquals(listOf("r"), router.candidates(events.single()).map { it.rule.id })
        } finally { source.close() }
    }    @Test fun lostStartupWindowBeforeRegistrationCompletesIsUnavailableAndRetired() {
        val platform = RegisteredBroadcastSourceTest.Platform()
        val router = TriggerRouter().apply { replace(listOf(rule("FIRST_BOOT")), 1) }
        val errors = HashMap<String, String>()
        var early = true
        platform.duringRegister = { _, _ -> early = false }
        val source = UnlockBroadcastSource(platform, boot, true, { 0 }, { router.plan }, { _, _ -> fail("late first") },
            { key, value -> if (value == null) errors.remove(key) else errors[key] = value }, {}, GenerationGate(), directory.root.resolve("state"))
        try {
            source.update(router.plan, early = true, beforeApps = { early })
            assertEquals(setOf("r:t"), errors.keys)
            assertEquals(1, platform.closes)
            assertTrue(source.idle())
        } finally { source.close() }
    }

    @Test fun countingAloneOwnsReceiverAndResetsWithoutPublicUnlockOrHistory() {
        val platform = RegisteredBroadcastSourceTest.Platform()
        val router = TriggerRouter()
        val auth = RuleDefinition(id = "auth", enabled = true, hook = null, triggers = listOf(TriggerInstance(
            spec = TriggerSpec(Providers.AUTHENTICATION, authentication = AuthenticationSpec(failureThreshold = 3)))))
        router.replace(listOf(auth), 1)
        val events = java.util.concurrent.CopyOnWriteArrayList<TriggerEvent>()
        val file = directory.root.resolve("auth-only-history")
        val source = UnlockBroadcastSource(platform, boot, false, { 0 }, { router.plan }, { event, _ -> events += event },
            { _, message -> if (message != null) fail(message) }, {}, GenerationGate(), file)
        try {
            source.update()
            assertEquals(1, platform.calls.size)
            platform.calls.single().first.onReceive(platform, Intent(Intent.ACTION_USER_PRESENT))
            val reset = events.single() // Reset publishes synchronously, before any history queue.
            assertTrue(router.candidates(reset).isEmpty())
            assertEquals(JsonPrimitive(true), reset.values["authenticationResetOnly"])
            assertFalse(file.exists())
            router.replace(emptyList(), 2); source.update()
            assertEquals(1, platform.closes)
        } finally { source.close() }
    }
}
