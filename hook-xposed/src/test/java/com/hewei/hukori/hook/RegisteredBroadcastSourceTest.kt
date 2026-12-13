package com.hewei.hukori.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Handler
import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.TriggerRouter
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class RegisteredBroadcastSourceTest {
    internal class Platform : ContextWrapper(RuntimeEnvironment.getApplication()) {
        val calls = ArrayList<Pair<BroadcastReceiver, IntentFilter>>()
        var closes = 0
        var rejectClose = false
        var rejectRegister = false
        var duringRegister: ((BroadcastReceiver, IntentFilter) -> Unit)? = null
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, permission: String?, scheduler: Handler?, flags: Int): Intent? {
            calls += requireNotNull(receiver) to filter
            duringRegister?.invoke(receiver, filter)
            if (rejectRegister) error("register failure")
            return null
        }
        override fun unregisterReceiver(receiver: BroadcastReceiver) {
            closes++
            if (rejectClose) error("unregister failure")
        }
    }
    private fun spec(action: String, schemes: Set<String> = emptySet()) = BroadcastTriggers.newSpec().let {
        it.copy(broadcast = it.broadcast.copy(receiverActions = listOf(action), schemes = schemes))
    }
    private fun rule(id: String, spec: TriggerSpec) = RuleDefinition(id = id, enabled = true, hook = null,
        triggers = listOf(TriggerInstance(id = "t", spec = spec)))
    @Test fun oneIdentityMergesActionsReusesExtrasUpdatesAndRetiresLateCallbacks() {
        val platform = Platform()
        val router = TriggerRouter()
        val events = ArrayList<TriggerEvent>()
        val errors = HashMap<String, String>()
        val source = RegisteredBroadcastSource(platform, { 0 }, { router.plan }, { e, _ -> events += e },
            { key, value -> if (value == null) errors.remove(key) else errors[key] = value }, GenerationGate())
        source.update(); assertTrue(platform.calls.isEmpty())
        val a = rule("a", spec("owned.a"))
        val b = rule("b", spec("owned.b"))
        val data = rule("data", spec("owned.data", setOf("package")))
        router.replace(listOf(a, b, data), 1); source.update()
        assertEquals(2, platform.calls.size)
        assertSame(platform.calls[0].first, platform.calls[1].first)
        assertTrue(platform.calls.any { it.second.countActions() == 2 })
        val receiver = platform.calls.first().first
        receiver.onReceive(platform, Intent("owned.a"))
        assertEquals(1, events.size)
        receiver.onReceive(platform, Intent("unrelated"))
        receiver.onReceive(platform, Intent("owned.data"))
        assertEquals(1, events.size)
        receiver.onReceive(platform, Intent("owned.data", Uri.parse("package:owned")))
        assertEquals(2, events.size)
        val original = a.triggers!!.single()
        val changedExtras = original.copy(spec = original.spec.copy(
            broadcast = original.spec.broadcast.copy(extras = mapOf("k" to "v"))))
        router.replace(listOf(a.copy(triggers = listOf(changedExtras)), b, data), 2)
        source.update()
        assertEquals(2, platform.calls.size); assertEquals(0, platform.closes)
        router.replace(emptyList(), 3); source.update()
        assertEquals(1, platform.closes)
        receiver.onReceive(platform, Intent("owned.a")); assertEquals(2, events.size)
        source.close(); assertTrue(errors.toString(), errors.isEmpty())
    }
    @Test fun failedUnregisterRetainsItsHandleAndBlocksReplacementUntilLifecycleRetry() {
        val platform = Platform(); val router = TriggerRouter(); val errors = HashMap<String, String>()
        val source = RegisteredBroadcastSource(platform, { 0 }, { router.plan }, { _, _ -> },
            { k, v -> if (v == null) errors.remove(k) else errors[k] = v }, GenerationGate())
        router.replace(listOf(rule("a", spec("a"))), 1); source.update()
        platform.rejectClose = true
        router.replace(listOf(rule("b", spec("b"))), 2); source.update()
        assertEquals(1, platform.calls.size)
        assertTrue(errors.containsKey(BroadcastTriggers.sourceKey(BroadcastMode.RECEIVER)))
        assertThrows(IllegalStateException::class.java) { source.close() }
        platform.rejectClose = false
        source.update(); assertEquals(2, platform.calls.size)
        source.close()
    }
    @Test fun missingSenderApiOnlyRejectsTheSubscriptionRequiringIt() {
        val platform = Platform(); val router = TriggerRouter(); val errors = HashMap<String, String>()
        val sender = spec("a").let { it.copy(broadcast = it.broadcast.copy(senderPackage = "owned.sender")) }
        router.replace(listOf(rule("identity", sender), rule("ordinary", spec("b"))), 1)
        val source = RegisteredBroadcastSource(platform, { 0 }, { router.plan }, { _, _ -> },
            { k, v -> if (v == null) errors.remove(k) else errors[k] = v }, GenerationGate())
        try {
            source.update()
            assertEquals(setOf("identity:t"), errors.keys)
            assertEquals(1, platform.calls.size)
            assertTrue(platform.calls.single().second.hasAction("b"))
            assertFalse(platform.calls.single().second.hasAction("a"))
        } finally { source.close() }
    }
    @Test fun partialRegistrationNeverPublishesAndCleansTheSharedIdentity() {
        val platform = Platform()
        val router = TriggerRouter()
        val events = ArrayList<TriggerEvent>()
        val errors = HashMap<String, String>()
        router.replace(listOf(rule("a", spec("a")), rule("b", spec("b", setOf("package")))), 1)
        val source = RegisteredBroadcastSource(platform, { 0 }, { router.plan }, { e, _ -> events += e },
            { k, v -> if (v == null) errors.remove(k) else errors[k] = v }, GenerationGate())
        platform.duringRegister = { receiver, _ ->
            receiver.onReceive(platform, Intent("a"))
            assertTrue(events.isEmpty())
            if (platform.calls.size == 2) error("second filter failed")
        }
        source.update()
        assertTrue(events.isEmpty())
        assertEquals(1, platform.closes)
        assertTrue(errors.getValue(BroadcastTriggers.sourceKey(BroadcastMode.RECEIVER)).contains("second filter failed"))
        platform.calls.first().first.onReceive(platform, Intent("a"))
        assertTrue(events.isEmpty())
        platform.duringRegister = null
        source.update()
        platform.calls.last().first.onReceive(platform, Intent("a"))
        assertEquals(1, events.size)
        source.close()
    }
    @Test fun initializationEventsPublishOnlyAfterAllFiltersAreReady() {
        val platform = Platform()
        val router = TriggerRouter()
        val events = ArrayList<TriggerEvent>()
        router.replace(listOf(rule("a", spec("a")), rule("b", spec("b", setOf("package")))), 1)
        val source = RegisteredBroadcastSource(platform, { 0 }, { router.plan }, { e, _ -> events += e },
            { _, _ -> }, GenerationGate())
        platform.duringRegister = { receiver, _ ->
            receiver.onReceive(platform, Intent("a"))
            assertTrue(events.isEmpty())
        }
        source.update()
        assertEquals(2, events.size)
        assertEquals(2, events.map { it.id }.toSet().size)
        source.close()
    }

    @Test fun stickyReplayIsIgnoredAndOrderedResultIsUntouched() {
        val platform = Platform()
        val router = TriggerRouter()
        val events = ArrayList<TriggerEvent>()
        router.replace(listOf(rule("a", spec("a"))), 1)
        val source = RegisteredBroadcastSource(platform, { 0 }, { router.plan }, { e, _ -> events += e },
            { _, _ -> }, GenerationGate())
        try {
            source.update()
            val receiver = platform.calls.single().first
            val shadows = org.robolectric.shadows.ShadowBroadcastPendingResult::class.java
            val assign = BroadcastReceiver::class.java.getMethod("setPendingResult", BroadcastReceiver.PendingResult::class.java)
            val sticky = shadows.getDeclaredMethod("createSticky", Intent::class.java).apply { isAccessible = true }
            assign.invoke(receiver, sticky.invoke(null, Intent("a")))
            receiver.onReceive(platform, Intent("a"))
            assertTrue(events.isEmpty())
            val extras = android.os.Bundle().apply { putString("owned", "unchanged") }
            val ordered = shadows.getDeclaredMethod("create", Int::class.javaPrimitiveType,
                String::class.java, android.os.Bundle::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            assign.invoke(receiver, ordered.invoke(null, 17, "unchanged", extras, true))
            receiver.onReceive(platform, Intent("a"))
            assertEquals(1, events.size)
            assertEquals(17, receiver.resultCode)
            assertEquals("unchanged", receiver.resultData)
            assertEquals("unchanged", receiver.getResultExtras(false).getString("owned"))
            assertFalse(receiver.abortBroadcast)
        } finally { source.close() }
    }

}
