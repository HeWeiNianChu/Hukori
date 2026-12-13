package com.hewei.hukori.store

import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import org.junit.Assert.*
import org.junit.Test

class ScreenTriggerCatalogTest {
    @Test fun naturalSearchTermsAndPinnedReferencesSurviveStoreRoundtrip() {
        val store = IndexedRuleStore(MemoryKv())
        mapOf("屏幕旋转" to ScreenTriggers.ORIENTATION, "亮屏时间" to ScreenTriggers.DURATION,
            "启动时首次屏幕解锁" to ScreenTriggers.UNLOCK, "有线耳机" to ScreenTriggers.HEADSET, "息屏" to ScreenTriggers.STATE
        ).forEach { (word, provider) -> assertTrue(word, CapabilityCatalog.query(store, CapabilityQuery(kind = CapabilityKind.TRIGGER, text = word)).items.any { it.provider == provider }) }
        ScreenTriggers.definitions.forEach { definition ->
            val rule = RuleDefinition(id = definition.id, hook = null, automatic = true,
                triggers = listOf(TriggerInstance(component = CapabilityRef(definition.id, definition.version))))
            store.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule)).build())
            val stored = RuleCodec.decode(requireNotNull(store.rule(rule.id)))
            assertEquals(rule, stored)
            assertEquals(definition.trigger, CapabilityRules.resolve(stored) { CapabilityCatalog.definition(store, it) }.triggerInstances().single().spec)
        }
    }
}
