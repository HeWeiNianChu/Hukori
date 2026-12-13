package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class BroadcastRoutingTest {
    private fun rule(id: String, vararg specs: TriggerSpec) = RuleDefinition(id = id, enabled = true, hook = null,
        triggers = specs.mapIndexed { index, spec -> TriggerInstance(id = "t$index", spec = spec) })
    private fun high(vararg actions: String) = TriggerTextMatching.withMatch(TriggerSpec(Providers.BROADCAST), "action", TextMatchSpec(actions.toList(), TextMatchMode.EXACT))
    private fun receiver(vararg actions: String) = BroadcastTriggers.newSpec().let { it.copy(broadcast = it.broadcast.copy(receiverActions = actions.toList())) }
    private fun event(action: String, mode: BroadcastMode = BroadcastMode.PRIVILEGED, keys: List<String> = emptyList()) = TriggerEvent(provider = Providers.BROADCAST, userId = 0,
        values = mapOf("action" to JsonPrimitive(action), "broadcastMode" to JsonPrimitive(mode.name),
            "eligibleSubscriptions" to JsonArray(keys.map(::JsonPrimitive))))

    @Test fun effectiveExactMatchersUseAnActionIndexAndPrecomputedExtras() {
        val router = TriggerRouter()
        val rules = (0 until 100).map { n -> rule("r$n", high("owned.$n").let { it.copy(broadcast = it.broadcast.copy(extras = mapOf("key$n" to "v"))) }) }
        router.replace(rules, 1)
        assertNull(router.plan.broadcasts.highKeys("unrelated"))
        assertEquals(setOf("key42"), router.plan.broadcasts.highKeys("owned.42"))
        assertNull(router.plan.wildcardBroadcastExtras)
        assertEquals(100, router.plan.byKey.size)
        val capture = event("owned.42").let { it.copy(values = it.values + ("extras" to JsonObject(mapOf("key42" to JsonPrimitive("v"))))) }
        assertEquals(listOf("r42"), router.candidates(capture).map { it.rule.id })
    }
    @Test fun wildcardExtrasAreUnionedAtPreparationAndExactAllRemainsImpossible() {
        val router = TriggerRouter()
        val wildcard = TriggerSpec(Providers.BROADCAST, broadcast = BroadcastSpec(extras = mapOf("wild" to "v")))
        val impossible = TriggerTextMatching.withMatch(high("a", "b"), "action", TextMatchSpec(listOf("a", "b"), TextMatchMode.EXACT, MatchCombination.ALL))
        router.replace(listOf(rule("exact", high("a")), rule("wild", wildcard), rule("none", impossible)), 1)
        assertEquals(setOf("wild"), router.plan.broadcasts.highKeys("a"))
        assertSame(router.plan.broadcasts.wildcardExtras, router.plan.broadcasts.highKeys("other"))
        assertFalse(router.candidates(event("a")).any { it.rule.id == "none" })
    }
    @Test fun modesAreDistinctAndCapturedWaitViewsCannotReintroduceFilteredRules() {
        val router = TriggerRouter()
        router.replace(listOf(rule("both", receiver("a"), receiver("a"), high("a")), rule("other", high("a"))), 1)
        val result = ArrayList<TriggerEvent>()
        router.dispatch(event("a", BroadcastMode.RECEIVER, listOf("both:t0", "both:t1"))) { _, e -> result += e }
        assertEquals(listOf("t0", "t1"), result.single().triggerIds)
        val waitView = router.plan.copy(byKey = router.plan.byKey.mapValues { (_, rows) -> rows.filter { it.rule.id == "both" } })
        router.dispatch(event("a"), waitView) { _, e -> result += e }
        assertEquals(2, result.size)
        assertEquals(listOf("t2"), result.last().triggerIds)
        router.replace(emptyList(), 2)
        assertFalse(router.plan.broadcasts.needsHighSource)
        assertTrue(router.plan.broadcasts.filters.isEmpty())
        assertEquals(1, router.candidates(event("a"), waitView).size)
    }
    @Test fun derivedActionIndexPreservesColonActionsAndCopiedSourceRemoval() {
        val router = TriggerRouter()
        val action = "owned.action:part"
        router.replace(listOf(rule("both", receiver(action), high(action))), 1)
        val original = router.plan
        val receiverOnly = original.copy(byKey = original.byKey.filterKeys {
            it.startsWith(BroadcastTriggers.sourceKey(BroadcastMode.RECEIVER) + ":")
        })
        assertTrue(router.candidates(event(action), receiverOnly).isEmpty())
        assertEquals(listOf("t0"), router.candidates(event(action, BroadcastMode.RECEIVER,
            listOf("both:t0")), receiverOnly).map { it.trigger.id })
        assertTrue(router.candidates(event(action), original.copy(byKey = emptyMap())).isEmpty())
        assertEquals(listOf("t1"), router.candidates(event(action), original).map { it.trigger.id })
    }
    @Test fun ordinaryFiltersMergeBySchemeAndCategoryWithoutInstallingHighSource() {
        val router = TriggerRouter()
        val packageFilter = receiver("package.a").let { it.copy(broadcast = it.broadcast.copy(schemes = setOf("package"))) }
        router.replace(listOf(rule("one", receiver("a")), rule("two", receiver("b")), rule("data", packageFilter)), 1)
        assertEquals(2, router.plan.broadcasts.filters.size)
        assertEquals(setOf("a", "b"), router.plan.broadcasts.filters[BroadcastRoutingPlan.Filter(emptySet(), emptySet())])
        assertFalse(router.plan.broadcasts.needsHighSource)
        val before = router.plan.broadcasts.filters
        router.replace(listOf(rule("one", receiver("a").let { it.copy(broadcast = it.broadcast.copy(extras = mapOf("x" to "v"))) }), rule("two", receiver("b")), rule("data", packageFilter)), 2)
        assertEquals(before, router.plan.broadcasts.filters)
    }
    @Test fun unavailableOrdinaryActionDoesNotDisableHighModeOrOtherReceiver() {
        val router = TriggerRouter()
        router.replace(listOf(rule("bad", receiver("{eventAction}")), rule("good", receiver("a")), rule("high", high("a"))), 1)
        assertEquals(setOf("bad:t0"), router.plan.broadcasts.problems.keys)
        assertEquals(listOf("good:t0"), router.plan.broadcasts.receiverRows.map { it.key })
        assertEquals(listOf("high"), router.candidates(event("a")).map { it.rule.id })
    }
    @Test fun senderUnknownNeverSatisfiesAReceiverSenderCondition() {
        val router = TriggerRouter()
        val spec = TriggerTextMatching.withMatch(receiver("a"), "senderPackage", TextMatchSpec(listOf(".*"), TextMatchMode.REGEX_FULL))
        router.replace(listOf(rule("r", spec)), 1)
        assertTrue(router.plan.broadcasts.receiverRows.single().needsSender)
        assertTrue(router.candidates(event("a", BroadcastMode.RECEIVER, listOf("r:t0"))).isEmpty())
    }
    @Test fun largeOrdinaryGroupsKeepOnlyTheCapturedEligibleSubscriptions() {
        val router = TriggerRouter()
        router.replace((0 until 100).map { rule("r$it", receiver("a")) }, 1)
        val keys = (0 until 100 step 2).map { "r$it:t0" }
        assertEquals((0 until 100 step 2).map { "r$it" },
            router.candidates(event("a", BroadcastMode.RECEIVER, keys)).map { it.rule.id })
    }

}
