package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class NotificationHidingRuntimeTest {
    private class Store : NotificationHidePersistence {
        var values = emptyList<NotificationHideRule>()
        var fail = false
        override fun load(user: Int) = values.filter { it.user == user }
        override fun replace(user: Int, rules: List<NotificationHideRule>) { check(!fail) { "write failure" }; values = values.filterNot { it.user == user } + rules }
    }
    private fun hide(id: String, persistent: Boolean = false, silence: Boolean = false, title: String = "") = NotificationHiding.parse(
        ScriptNode(id = "node-$id", provider = NotificationHiding.HIDE, configuration = mapOf("hideId" to JsonPrimitive(id),
            "persistent" to JsonPrimitive(persistent), "alerting" to JsonPrimitive(if (silence) "SILENCE" else "KEEP"), "title" to JsonPrimitive(title))), false)
    private fun restore(id: String) = NotificationHiding.parse(ScriptNode(provider = NotificationHiding.RESTORE,
        configuration = mapOf("hideId" to JsonPrimitive(id))), false)
    private fun data(user: Int = 0, key: String = "key", title: String = "hello") = HiddenNotificationData(user, key, "test.app", 1, null, "channel", title, "text")
    private fun update(runtime: NotificationHidingRuntime, plan: SystemControlPlan) = runtime.update(0, plan, RunToken(), {}, { _, _ -> })
    @Test fun bootExpiresTemporaryButKeepsPersistentAndSameBootSurvivesModuleRestart() {
        val store = Store(); val first = NotificationHidingRuntime(store, "boot-1")
        update(first, hide("temporary")); update(first, hide("persistent", true))
        val same = NotificationHidingRuntime(store, "boot-1"); same.load(0); assertEquals(2, same.snapshot.rules.size)
        val next = NotificationHidingRuntime(store, "boot-2"); next.load(0)
        assertEquals(listOf("persistent"), next.snapshot.rules.map { it.id }); assertEquals(next.snapshot.rules, store.values)
    }
    @Test fun persistenceOrPreparationFailureNeverPublishesMutation() {
        val store = Store(); val runtime = NotificationHidingRuntime(store, "boot")
        store.fail = true
        assertThrows(IllegalStateException::class.java) { update(runtime, hide("failed")) }
        assertTrue(runtime.snapshot.rules.isEmpty()); assertTrue(store.values.isEmpty())
        store.fail = false
        assertThrows(IllegalStateException::class.java) { runtime.update(0, hide("prepare"), RunToken(), { error("unavailable") }, { _, _ -> }) }
        assertTrue(runtime.snapshot.rules.isEmpty()); assertTrue(store.values.isEmpty())
    }
    @Test fun committedRuleRemainsAndReportsUnknownWhenReconciliationFails() {
        val store = Store(); val runtime = NotificationHidingRuntime(store, "boot")
        val result = runtime.update(0, hide("rule"), RunToken(), {}, { _, _ -> error("delivery uncertain") })
        assertEquals("UNKNOWN", result["status"]); assertEquals(1, store.values.size); assertEquals(1, runtime.snapshot.rules.size)
        assertTrue(runtime.list(0, true).failure!!.contains("delivery uncertain"))
    }
    @Test fun overlapSilenceAndSameIdentifierReplacementAreIndependentOfNodeLifetime() {
        val runtime = NotificationHidingRuntime(Store(), "boot")
        update(runtime, hide("a")); update(runtime, hide("b", silence = true))
        assertEquals(NotificationHideDecision(true, true), runtime.snapshot.decide(data()))
        update(runtime, restore("b")); assertEquals(NotificationHideDecision(true, false), runtime.snapshot.decide(data()))
        update(runtime, hide("a", title = "other")); assertEquals(1, runtime.snapshot.rules.size)
        assertFalse(runtime.snapshot.decide(data()).hidden); assertFalse(runtime.snapshot.decide(data(user = 10, title = "other")).hidden)
    }
    @Test fun ledgerKeepsUpdatedNotificationHiddenUntilMatchingOwnersAreRemovedButCancellationEndsIdentity() {
        val runtime = NotificationHidingRuntime(Store(), "boot"); val ledger = NotificationHideLedger()
        update(runtime, hide("a", title = "hello")); update(runtime, hide("b", silence = true))
        assertEquals(NotificationHideDecision(true, true), ledger.decide(data(), runtime.snapshot))
        update(runtime, restore("b"))
        assertEquals(NotificationHideDecision(true, false), ledger.decide(data(title = "changed"), runtime.snapshot))
        ledger.remove("key")
        assertFalse(ledger.decide(data(title = "changed"), runtime.snapshot).hidden)
        assertEquals(0, ledger.size)
    }
    @Test fun replacementInvalidatesPreviousMatchAndAllRemovalReleasesLedger() {
        val runtime = NotificationHidingRuntime(Store(), "boot"); val ledger = NotificationHideLedger()
        update(runtime, hide("a")); assertTrue(ledger.decide(data(), runtime.snapshot).hidden)
        update(runtime, hide("a", title = "other")); assertFalse(ledger.decide(data(), runtime.snapshot).hidden)
        assertEquals(0, ledger.size)
    }
    @Test fun boundedLedgerDoesNotSilentlyEvictAnExistingHiddenNotification() {
        val runtime = NotificationHidingRuntime(Store(), "boot"); update(runtime, hide("a"))
        val ledger = NotificationHideLedger(1)
        assertTrue(ledger.decide(data(), runtime.snapshot).hidden)
        assertThrows(IllegalArgumentException::class.java) { ledger.decide(data(key = "second"), runtime.snapshot) }
        assertTrue(ledger.decide(data(), runtime.snapshot).hidden)
    }
    @Test fun identicalReplacementStartsANewMatchLifetimeButUserReloadPreservesIt() {
        val store = Store(); val runtime = NotificationHidingRuntime(store, "boot"); val ledger = NotificationHideLedger()
        update(runtime, hide("a", title = "hello"))
        assertTrue(ledger.decide(data(), runtime.snapshot).hidden)
        runtime.unloadOtherUsers(10); runtime.load(10); runtime.unloadOtherUsers(0); runtime.load(0)
        assertTrue(ledger.decide(data(title = "changed"), runtime.snapshot).hidden)
        update(runtime, hide("a", title = "hello"))
        assertFalse(ledger.decide(data(title = "changed"), runtime.snapshot).hidden)
    }
    @Test fun committedMutationSurvivesCancellationDuringReconciliation() {
        val store = Store(); val runtime = NotificationHidingRuntime(store, "boot"); val token = RunToken()
        val result = runtime.update(0, hide("a"), token, {}, { _, _ -> token.cancelled = true; token.check() })
        assertEquals("UNKNOWN", result["status"])
        assertEquals(listOf("a"), store.values.map { it.id })
    }
    @Test fun autoIdentifierSeparatesCommandsWithTheSameNodeId() {
        val runtime = NotificationHidingRuntime(Store(), "boot")
        val plan = NotificationHiding.parse(ScriptNode(id = "same-node", provider = NotificationHiding.HIDE), false)
        for (owner in listOf("first", "second")) runtime.update(0, plan, RunToken().also { it.commandOwner = owner }, {}, { _, _ -> })
        assertEquals(setOf("first:same-node", "second:same-node"), runtime.snapshot.rules.map { it.id }.toSet())
    }
    @Test fun oneBudgetCoversAllRulesAndFailureKeepsPriorHiddenIdentity() {
        val runtime = NotificationHidingRuntime(Store(), "boot"); val ledger = NotificationHideLedger()
        update(runtime, hide("retained", title = "hello"))
        assertTrue(ledger.decide(data(), runtime.snapshot).hidden)
        for (i in 0..65) update(runtime, hide("rule-$i", title = "absent-$i"))
        assertThrows(IllegalArgumentException::class.java) { ledger.decide(data(title = "x".repeat(NotificationHiding.MAX_TEXT)), runtime.snapshot) }
        assertTrue(ledger.retained(0, "key", runtime.snapshot).hidden)
        update(runtime, restore("retained"))
        assertFalse(ledger.retained(0, "key", runtime.snapshot).hidden)
    }

    @Test fun engineCarriesCommandOwnershipIntoTheDurableRule() {
        val store = Store(); val runtime = NotificationHidingRuntime(store, "boot")
        val completed = java.util.concurrent.LinkedBlockingQueue<ExecutionRecord>()
        RuleEngine("notification-owner-test", changed = { if (it.status != RunStatus.RUNNING) completed.offer(it) }, configureHandlers = { handlers ->
            handlers.register(NotificationHiding.HIDE, ActionHandler { node, _, token ->
                runtime.update(0, NotificationHiding.parse(node, false), token, {}, { _, _ -> })
            }, ConditionHandler { false })
        }).use { engine ->
            for (owner in listOf("first-command", "second-command")) {
                val rule = RuleDefinition(id = owner, hook = null, actions = listOf(ScriptNode(id = "shared-node", provider = NotificationHiding.HIDE)))
                engine.prepareRule(rule); engine.run(rule)
                val result = requireNotNull(completed.poll(10, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(result.error, RunStatus.SUCCESS, result.status)
            }
        }
        assertEquals(setOf("first-command:shared-node", "second-command:shared-node"), store.values.map { it.id }.toSet())
        assertEquals(setOf("first-command", "second-command"), store.values.map { it.commandId }.toSet())
    }

    @Test fun customHideIdRetainsCommandSourceAcrossPersistenceAndOldRecordsRemainReadable() {
        val store = Store(); val runtime = NotificationHidingRuntime(store, "boot")
        runtime.update(0, hide("custom", persistent = true), RunToken().also { it.commandOwner = "source-command" }, {}, { _, _ -> })
        val saved = Wire.json.encodeToString(store.values.single())
        assertEquals("source-command", Wire.json.decodeFromString<NotificationHideRule>(saved).commandId)
        val restored = NotificationHidingRuntime(store, "next-boot"); restored.load(0)
        assertEquals("source-command", restored.snapshot.rules.single().commandId)
        val old = saved.replace(",\"commandId\":\"source-command\"", "")
        assertEquals("", Wire.json.decodeFromString<NotificationHideRule>(old).commandId)
    }

}
