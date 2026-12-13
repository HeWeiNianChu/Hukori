package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import com.hewei.hukori.model.TelephonyTriggers as T
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class TelephonyRoutingTest {
    private fun spec(provider: String, vararg values: Pair<String, String>) = TriggerSpec(provider,
        configuration = values.associate { it.first to JsonPrimitive(it.second) })
    private fun rule(id: String, vararg specs: TriggerSpec) = RuleDefinition(id = id, enabled = true, hook = null,
        triggers = specs.mapIndexed { index, value -> TriggerInstance(id = "trigger-$index", spec = value) })
    private class Fixture(val controller: CallEventController = CallEventController()) {
        val router = TriggerRouter()
        var revision = 0L
        val delivered = ArrayList<Pair<String, TriggerEvent>>()
        fun plan(vararg rules: RuleDefinition, user: Int = 0) {
            router.replace(rules.toList(), ++revision); controller.update(user, router.plan)
        }
        fun accept(effects: CallEventController.Effects) {
            effects.events.forEach { emission -> router.dispatch(emission.event) { rule, event -> delivered += rule.id to event } }
        }
        fun newCall(id: String = "call", direction: String? = "OUTGOING"): CallEventController.Snapshot {
            val snapshot = CallEventController.Snapshot(id, 0, direction, "10086", 1_000, null, null, 1_000, 11_000)
            controller.created(controller.fence(), snapshot)
            return snapshot
        }
    }
    @Test fun dialingThenAbortNeverConnectsOrStartsDurationOrDefaultEnd() {
        val f = Fixture()
        f.plan(rule("dial", spec(T.DIALING)), rule("connected", spec(T.CONNECTED)), rule("duration", spec(T.DURATION)),
            rule("ended", spec(T.ENDED)), rule("attempt", spec(T.ENDED, "endScope" to "ALL_ATTEMPTS")))
        val call = f.newCall()
        listOf(1, 3, 3, 11, 8).forEachIndexed { index, state -> f.accept(f.controller.changed(call.copy(state = state, elapsed = 1_100L + index))) }
        assertNull(f.controller.deadline())
        f.accept(f.controller.reached(600_000, 999_999))
        assertEquals(listOf("dial", "attempt"), f.delivered.map { it.first })
        assertFalse(f.delivered.last().second.values.getValue("connected").jsonPrimitive.boolean)
        assertEquals(JsonNull, f.delivered.last().second.values["durationMillis"])
    }
    @Test fun onlyCommittedActiveWithRealTimesConnectsAndHoldingDoesNotRepeat() {
        val f = Fixture(); f.plan(rule("connected", spec(T.CONNECTED)))
        val call = f.newCall()
        f.accept(f.controller.changed(call.copy(state = 11, connectedAt = 12_000, connectedElapsed = 1_500, elapsed = 2_000)))
        f.accept(f.controller.changed(call.copy(state = 5, elapsed = 2_000)))
        val active = call.copy(state = 5, connectedAt = 12_000, connectedElapsed = 2_000, elapsed = 2_000)
        f.accept(f.controller.changed(active, committed = false))
        f.accept(f.controller.changed(active.copy(connectedElapsed = 3_000)))
        assertTrue(f.delivered.isEmpty())
        f.accept(f.controller.changed(active))
        f.accept(f.controller.changed(active.copy(state = 6, elapsed = 3_000)))
        f.accept(f.controller.changed(active.copy(elapsed = 4_000)))
        assertEquals(listOf("connected"), f.delivered.map { it.first })
    }
    @Test fun durationIsOneShotFromConnectionIncludesHoldAndStopsAtActualDisconnect() {
        val f = Fixture(); f.plan(rule("first", spec(T.DURATION, "duration" to "1", "unit" to "SECONDS")),
            rule("second", spec(T.DURATION, "duration" to "3", "unit" to "SECONDS")), rule("end", spec(T.ENDED)))
        val call = f.newCall().copy(state = 5, connectedAt = 12_000, connectedElapsed = 2_000, elapsed = 2_000)
        f.accept(f.controller.changed(call))
        assertEquals(3_000L, f.controller.deadline())
        f.accept(f.controller.reached(2_999, 12_999)); assertTrue(f.delivered.isEmpty())
        f.accept(f.controller.changed(call.copy(state = 6, elapsed = 2_999)))
        f.accept(f.controller.reached(3_000, 13_000))
        f.accept(f.controller.reached(3_000, 13_000))
        assertEquals(listOf("first"), f.delivered.map { it.first })
        assertEquals(5_000L, f.controller.deadline())
        f.controller.disconnected("call", 3_500, 13_500)
        assertNull(f.controller.deadline()); f.accept(f.controller.reached(6_000, 16_000))
        f.accept(f.controller.changed(call.copy(state = 7, elapsed = 6_100, wall = 16_100)))
        assertEquals(listOf("first", "end"), f.delivered.map { it.first })
        assertEquals(1_500L, f.delivered.last().second.values.getValue("durationMillis").jsonPrimitive.long)
        assertEquals(13_500L, f.delivered.last().second.values.getValue("endedAt").jsonPrimitive.long)
    }
    @Test fun committedLiveStateAfterCancelledDisconnectRestoresFutureDeadline() {
        val f = Fixture(); f.plan(rule("duration", spec(T.DURATION, "duration" to "1", "unit" to "SECONDS")))
        val active = f.newCall().copy(state = 5, connectedAt = 12_000, connectedElapsed = 2_000, elapsed = 2_000)
        f.controller.changed(active); f.controller.disconnected("call", 2_100, 12_100)
        assertNull(f.controller.deadline())
        f.controller.changed(active.copy(elapsed = 2_200), committed = false); assertNull(f.controller.deadline())
        f.controller.changed(active.copy(elapsed = 2_300)); assertEquals(3_000L, f.controller.deadline())
        f.accept(f.controller.reached(3_000, 13_000)); assertEquals(1, f.delivered.size)
    }
    @Test fun incomingRingingRequiresAdmissionAndOnlyExplicitMissedClassificationCounts() {
        val f = Fixture(); f.plan(rule("ring", spec(T.RINGING)), rule("miss", spec(T.MISSED)))
        val call = f.newCall(direction = "INCOMING").copy(state = 4)
        f.accept(f.controller.changed(call)); assertTrue(f.delivered.isEmpty())
        f.accept(f.controller.changed(call, admitted = true)); f.accept(f.controller.changed(call))
        f.accept(f.controller.changed(call.copy(state = 7, disconnectCause = 2)))
        assertEquals(listOf("ring"), f.delivered.map { it.first })
        f.accept(f.controller.classified(call.copy(state = 7, disconnectCause = 5), 3))
        f.accept(f.controller.classified(call.copy(state = 7, disconnectCause = 5), 3))
        f.accept(f.controller.remove("call", completed = true))
        assertEquals(listOf("ring", "miss"), f.delivered.map { it.first })
    }
    @Test fun blockedAndRejectedWinOverMissedCauseAndAutoMissDoesNotRequireRinging() {
        val f = Fixture(); f.plan(rule("miss", spec(T.MISSED)))
        listOf(5, 6).forEach { type ->
            val call = f.newCall("rejected-$type", "INCOMING").copy(state = 7, disconnectCause = 5)
            f.accept(f.controller.changed(call)); f.accept(f.controller.classified(call, type))
            f.accept(f.controller.classified(call, 3)); f.accept(f.controller.remove(call.id, true))
        }
        val reject = f.newCall("rejected-cause", "INCOMING").copy(state = 7, disconnectCause = 6)
        f.accept(f.controller.changed(reject)); f.accept(f.controller.classified(reject, 3))
        assertTrue(f.delivered.isEmpty())
        val auto = f.newCall("auto", "INCOMING").copy(disconnectCause = 5)
        f.accept(f.controller.classified(auto, 3))
        assertEquals("auto", f.delivered.single().second.values["callId"]?.jsonPrimitive?.content)
    }
    @Test fun noLogMissedCauseIsConsumedOnlyAtCompletedRemoval() {
        val f = Fixture(); f.plan(rule("miss", spec(T.MISSED)))
        val call = f.newCall(direction = "INCOMING").copy(state = 7, disconnectCause = 5)
        f.accept(f.controller.changed(call)); assertTrue(f.delivered.isEmpty())
        f.accept(f.controller.remove(call.id, true)); assertEquals(1, f.delivered.size)
        assertEquals(0, f.controller.size())
    }
    @Test fun stableSubscriptionsSurviveUnrelatedPlansButAddedAndChangedOnesWaitForNextCall() {
        val f = Fixture()
        val original = rule("keep", spec(T.CONNECTED))
        f.plan(original)
        val call = f.newCall().copy(state = 5, connectedAt = 12_000, connectedElapsed = 2_000, elapsed = 2_000)
        val key = f.router.plan.byKey.getValue(T.CONNECTED).single().telephonyKey
        f.plan(original.copy(name = "renamed"), rule("new", spec(T.CONNECTED)))
        assertEquals(key, f.router.plan.byKey.getValue(T.CONNECTED).first().telephonyKey)
        val queued = f.controller.changed(call)
        f.plan(original, rule("new", spec(T.CONNECTED)), rule("unrelated", TriggerSpec(DeviceTriggers.BOOT)))
        f.accept(queued); assertEquals(listOf("keep"), f.delivered.map { it.first })
        f.plan(rule("keep", spec(T.CONNECTED, "direction" to "INCOMING")))
        f.accept(queued); assertEquals(1, f.delivered.size)
        assertEquals(0, f.controller.size())
    }
    @Test fun newEpochAndRestoredCallsNeverBackfillAndCallsAreBounded() {
        val f = Fixture(CallEventController(1)); f.plan(rule("connected", spec(T.CONNECTED)))
        val fence = f.controller.fence(); val snapshot = f.newCall()
        f.controller.created(fence, snapshot.copy(id = "overflow"))
        assertEquals(1L, f.controller.overflow); assertEquals(1, f.controller.size())
        f.plan(rule("connected", spec(T.CONNECTED)), user = 10)
        f.controller.created(fence, snapshot); assertEquals(0, f.controller.size())
        f.controller.created(f.controller.fence(), snapshot, restored = true); assertEquals(0, f.controller.size())
        assertTrue(f.controller.changed(snapshot.copy(state = 5, connectedElapsed = 2_000, connectedAt = 12_000, elapsed = 2_000)).events.isEmpty())
    }
    @Test fun overlappingCallsKeepIdentityDirectionAndSeparateDeadlines() {
        val f = Fixture(); f.plan(rule("duration", spec(T.DURATION, "duration" to "1", "unit" to "SECONDS")))
        val outgoing = f.newCall("a").copy(state = 5, connectedElapsed = 2_000, connectedAt = 12_000, elapsed = 2_000)
        val incoming = f.newCall("b", "INCOMING").copy(state = 6, connectedElapsed = 2_500, connectedAt = 12_500, elapsed = 2_500)
        f.controller.changed(outgoing); f.controller.changed(incoming)
        f.accept(f.controller.reached(3_000, 13_000)); assertEquals(3_500L, f.controller.deadline())
        f.accept(f.controller.reached(3_500, 13_500)); assertNull(f.controller.deadline())
        assertEquals(listOf("a", "b"), f.delivered.map { it.second.values["callId"]!!.jsonPrimitive.content })
        assertEquals(listOf("OUTGOING", "INCOMING"), f.delivered.map { it.second.values["direction"]!!.jsonPrimitive.content })
    }
    @Test fun smsTwoPhasesRunOneRuleOnceButIdenticalIndependentMessagesAreNotCollapsed() {
        val f = Fixture(); f.plan(rule("both", spec(T.SMS), spec(T.SMS, "receptionScope" to "INCLUDE_BLOCKED")), rule("normal", spec(T.SMS)))
        fun event(id: String, phase: String) = TriggerEvent(provider = T.SMS, userId = 0, values = mapOf(
            "smsId" to JsonPrimitive(id), "phase" to JsonPrimitive(phase), "body" to JsonPrimitive("same")))
        val seen = ArrayList<Pair<String, List<String>>>()
        fun send(id: String, phase: String) = f.router.dispatch(event(id, phase)) { rule, e -> seen += rule.id to e.triggerIds }
        send("one", "PREFILTER"); send("one", "DELIVERY"); send("one", "DELIVERY")
        assertEquals(listOf("both" to listOf("trigger-1"), "normal" to listOf("trigger-0")), seen)
        send("two", "PREFILTER"); send("two", "DELIVERY"); assertEquals(4, seen.size)
    }
    @Test fun telephonyGateRejectsOldSourceUserAndNonTelephonyButAcceptsNewPlan() {
        var user = 0; var current = true
        val router = TriggerRouter(); val gate = TriggerDeliveryGate(Any(), { user }, { router.plan })
        router.replace(emptyList(), 4)
        val event = TriggerEvent(provider = T.CONNECTED, userId = 0)
        assertTrue(gate.telephony(event, { current }) { assertEquals(4L, it.revision) })
        current = false; assertFalse(gate.telephony(event, { current }) { fail() })
        user = 10; current = true; assertFalse(gate.telephony(event, { current }) { fail() })
        assertFalse(gate.telephony(event.copy(provider = Providers.AUTHENTICATION, userId = 10), { current }) { fail() })
    }
}
