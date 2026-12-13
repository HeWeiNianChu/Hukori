package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AuthenticationCountingTest {
    private fun rule(id: String = "r", threshold: Int? = 3, methods: Set<String> = setOf("PIN", "PASSWORD")) =
        RuleDefinition(id = id, enabled = true, hook = null, triggers = listOf(TriggerInstance(id = "auth",
            spec = TriggerSpec(Providers.AUTHENTICATION, authentication = AuthenticationSpec(methods, setOf("FAILURE"), threshold)))))
    private fun failure(method: String = "PIN", user: Int = 0) = TriggerEvent(provider = Providers.AUTHENTICATION,
        userId = user, values = mapOf("method" to JsonPrimitive(method), "result" to JsonPrimitive("FAILURE")))
    private fun success(method: String = "FACE") = failure(method).let { it.copy(values = it.values + ("result" to JsonPrimitive("SUCCESS"))) }
    private fun unlock() = TriggerEvent(provider = ScreenTriggers.UNLOCK, userId = 0)
    private class Harness(rules: List<RuleDefinition>) {
        val router = TriggerRouter().apply { replace(rules, 1) }
        val runs = ArrayList<Pair<String, TriggerEvent>>()
        fun send(event: TriggerEvent) = router.dispatch(event) { rule, value -> runs += rule.id to value }
    }
    @Test fun thirdOnlyAndCandidatesNeverConsumeAnAttempt() {
        val h = Harness(listOf(rule()))
        val first = failure()
        repeat(5) { assertEquals(1, h.router.candidates(first).size) }
        h.send(first); h.send(first); h.send(failure()); assertTrue(h.runs.isEmpty())
        val third = failure(); h.send(third)
        repeat(5) { h.send(failure()) }
        assertEquals(listOf(third.id), h.runs.map { it.second.id })
    }
    @Test fun everyResultRemainsTheLegacyDefaultAndCountsAreIndependentPerTrigger() {
        val counted = rule()
        val h = Harness(listOf(counted.copy(triggers = counted.triggerInstances() + rule(threshold = null).triggerInstances().single().copy(id = "every"))))
        repeat(3) { h.send(failure()) }
        assertEquals(listOf(listOf("every"), listOf("every"), listOf("auth", "every")), h.runs.map { it.second.triggerIds })
    }
    @Test fun unselectedSuccessAndActualUnlockResetButScreenPowerDoesNot() {
        val h = Harness(listOf(rule()))
        repeat(2) { h.send(failure()) }; h.send(success())
        repeat(2) { h.send(failure()) }; assertTrue(h.runs.isEmpty())
        h.send(TriggerEvent(provider = ScreenTriggers.STATE, userId = 0, values = mapOf("enabled" to JsonPrimitive(false))))
        h.send(failure()); assertEquals(1, h.runs.size)
        h.send(unlock()); repeat(3) { h.send(failure()) }; assertEquals(2, h.runs.size)
    }
    @Test fun methodsUsersAndRulesNeverShareCounts() {
        val h = Harness(listOf(rule("three"), rule("two", 2)))
        h.send(failure()); h.send(failure("PASSWORD")); h.send(failure(user = 10))
        assertTrue(h.runs.isEmpty())
        h.send(failure()); assertEquals(listOf("two"), h.runs.map { it.first })
        h.send(failure()); assertEquals(listOf("two", "three"), h.runs.map { it.first })
        h.send(failure("PASSWORD")); assertEquals(listOf("two", "three", "two"), h.runs.map { it.first })
        h.send(failure(user = 10)); assertEquals(4, h.runs.size)
    }
    @Test fun unrelatedEditsKeepProgressButConfigurationAndDisableRetireIt() {
        val rule = rule(); val h = Harness(listOf(rule))
        h.send(failure()); h.send(failure())
        val captured = failure()
        h.router.replace(listOf(rule.copy(name = "renamed")), 2)
        h.send(captured); assertEquals(1, h.runs.size)
        h.router.replace(listOf(rule.copy(enabled = false)), 3)
        h.router.replace(listOf(rule), 4)
        h.send(captured); repeat(2) { h.send(failure()) }; assertEquals(1, h.runs.size)
        h.send(failure()); assertEquals(2, h.runs.size)
        h.router.replace(listOf(rule(threshold = 2)), 5)
        h.send(failure()); assertEquals(2, h.runs.size)
        h.send(failure()); assertEquals(3, h.runs.size)
    }
    @Test fun sourceGapsRetireQueuedCapturesAndUnavailableIntervals() {
        val h = Harness(listOf(rule()))
        repeat(2) { h.send(failure()) }; val queued = failure()
        h.router.authenticationObservation(false)
        repeat(3) { h.send(failure()) }
        h.router.authenticationObservation(true)
        h.send(queued); repeat(2) { h.send(failure()) }; assertTrue(h.runs.isEmpty())
        h.send(failure()); assertEquals(1, h.runs.size)
    }
    @Test fun duplicateSuccessAndLateUnlockCannotEraseNewerFailures() {
        val h = Harness(listOf(rule()))
        val reset = success(); h.send(reset)
        h.send(failure()); h.send(reset); h.send(failure()); h.send(failure())
        assertEquals(1, h.runs.size)
        val late = unlock()
        h.send(failure()); h.send(failure()); h.send(late)
        assertEquals(1, h.runs.size)
        h.send(failure()); assertEquals(2, h.runs.size)
    }
    @Test fun oldFailureAndMalformedEventsNeverEnterTheNewStreak() {
        val h = Harness(listOf(rule()))
        val old = failure(); h.send(success()); h.send(old)
        h.send(failure().copy(truncated = true)); h.send(failure().copy(values = emptyMap()))
        repeat(2) { h.send(failure()) }; assertTrue(h.runs.isEmpty())
        h.send(failure()); assertEquals(1, h.runs.size)
    }
    @Test fun replacedSubscriptionCannotReceiveAnOldUnlockReset() {
        val h = Harness(listOf(rule()))
        val key = h.router.plan.byKey.getValue(Providers.AUTHENTICATION).single().authenticationKey
        h.router.replace(listOf(rule(threshold = 2)), 2)
        h.send(failure())
        h.send(unlock().copy(values = mapOf("authenticationSubscriptions" to JsonArray(listOf(JsonPrimitive(key))))))
        h.send(failure()); assertEquals(1, h.runs.size)
    }
    @Test fun systemUiPayloadAcceptsOnlyCompleteCredentialResults() {
        assertTrue(SystemUiNativeEvents.validPayload(failure()))
        assertFalse(SystemUiNativeEvents.validPayload(failure().copy(truncated = true)))
        assertFalse(SystemUiNativeEvents.validPayload(failure().copy(values = mapOf("method" to JsonPrimitive("PIN")))))
        assertFalse(SystemUiNativeEvents.validPayload(failure("FINGERPRINT"))) // Biometrics originate in system_server.
    }
}
