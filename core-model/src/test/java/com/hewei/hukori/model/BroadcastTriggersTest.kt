package com.hewei.hukori.model

import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class BroadcastTriggersTest {
    @Test fun oldRulesRemainPrivilegedAndNewCatalogNodesAreReceivers() {
        val old = Wire.json.decodeFromString<TriggerSpec>("""{"provider":"system.broadcast","broadcast":{"actions":["a"]}}""")
        assertEquals(BroadcastMode.PRIVILEGED, old.broadcast.mode)
        val new = BroadcastTriggers.newSpec()
        assertEquals(BroadcastMode.RECEIVER, new.broadcast.mode)
        assertEquals(new, Wire.json.decodeFromString<TriggerSpec>(Wire.json.encodeToString(new)))
        assertEquals(BroadcastMode.RECEIVER, BuiltinCapabilities.definitions.single { it.trigger?.provider == Providers.BROADCAST }.trigger!!.broadcast.mode)
    }
    @Test fun switchingModesKeepsTheirIndependentActionDraftsAndComponentBinding() {
        val high = TriggerTextMatching.withMatch(TriggerSpec(Providers.BROADCAST), "action", TextMatchSpec(listOf("owned.*"), TextMatchMode.REGEX_FULL))
        val receiver = high.copy(broadcast = high.broadcast.copy(mode = BroadcastMode.RECEIVER))
        val edited = TriggerTextMatching.withMatch(receiver, "action", TextMatchSpec(listOf("{{action}}"), TextMatchMode.EXACT))
        val bound = CapabilityRules.bind(edited, mapOf("action" to JsonPrimitive("owned.actual")))
        assertEquals(listOf("owned.actual"), TriggerTextMatching.effective(bound, "action").patterns)
        val restored = bound.copy(broadcast = bound.broadcast.copy(mode = BroadcastMode.PRIVILEGED))
        assertEquals(TriggerTextMatching.effective(high, "action"), TriggerTextMatching.effective(restored, "action"))
    }
    @Test fun receiverRequiresNonemptyFixedActionAndValidScheme() {
        val empty = BroadcastTriggers.newSpec()
        assertThrows(IllegalArgumentException::class.java) { BroadcastTriggers.validate(empty) }
        val valid = empty.copy(broadcast = empty.broadcast.copy(receiverActions = listOf("owned.action"), schemes = setOf("package")))
        BroadcastTriggers.validate(valid)
        assertThrows(IllegalArgumentException::class.java) { BroadcastTriggers.validate(valid.copy(broadcast = valid.broadcast.copy(receiverActions = listOf("globalVarOf\$action")))) }
        assertThrows(IllegalArgumentException::class.java) { BroadcastTriggers.validate(valid.copy(broadcast = valid.broadcast.copy(schemes = setOf("package:")))) }
    }
    @Test fun inactiveReceiverDraftDoesNotBlockHighModeButRemainsBounded() {
        val high = TriggerSpec(Providers.BROADCAST, broadcast = BroadcastSpec(
            actions = setOf("owned.a"), schemes = setOf("package:"), categories = setOf(""),
            receiverActions = listOf("globalVarOf$" + "action")))
        BroadcastTriggers.validate(high)
        assertThrows(IllegalArgumentException::class.java) {
            BroadcastTriggers.validate(high.copy(broadcast = high.broadcast.copy(mode = BroadcastMode.RECEIVER)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BroadcastTriggers.validate(high.copy(broadcast = high.broadcast.copy(receiverActions = listOf("a".repeat(257)))))
        }
    }
    @Test fun inactiveHighRegexIsNotCompiledButStillHasAnInputBudget() {
        val receiver = BroadcastTriggers.newSpec().let {
            it.copy(broadcast = it.broadcast.copy(receiverActions = listOf("owned.a")),
                textMatchers = mapOf("action" to TextMatchSpec(listOf("["), TextMatchMode.REGEX_FULL)))
        }
        TriggerTextMatching.validate(receiver)
        assertThrows(IllegalArgumentException::class.java) {
            TriggerTextMatching.validate(receiver.copy(textMatchers = mapOf("action" to
                TextMatchSpec(List(65) { "owned.a" }, TextMatchMode.REGEX_FULL))))
        }
    }
}

