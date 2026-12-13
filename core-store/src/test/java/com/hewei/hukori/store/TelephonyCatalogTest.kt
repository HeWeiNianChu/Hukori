package com.hewei.hukori.store

import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import org.junit.Assert.*
import org.junit.Test

class TelephonyCatalogTest {
    @Test fun allSevenReferencesResolveAfterPersistenceAndAreSearchable() {
        val store = IndexedRuleStore(MemoryKv())
        TelephonyTriggers.definitions.forEach { definition ->
            assertTrue(definition.name, CapabilityCatalog.query(store, CapabilityQuery(kind = CapabilityKind.TRIGGER,
                text = definition.name)).items.any { it.provider == definition.trigger!!.provider })
            val rule = RuleDefinition(id = definition.id, hook = null, automatic = true,
                triggers = listOf(TriggerInstance(component = CapabilityRef(definition.id, definition.version))))
            store.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule)).build())
            val restored = RuleCodec.decode(requireNotNull(store.rule(rule.id)))
            assertEquals(rule, restored)
            assertEquals(definition.trigger, CapabilityRules.resolve(restored) { CapabilityCatalog.definition(store, it) }.triggerInstances().single().spec)
        }
    }
    @Test fun phonePlanFlagsRoundtripWithoutChangingMethodOwners() {
        val base = P.Owner.newBuilder().setId("sms").setProvider(TelephonyTriggers.SMS).setRevision(7).setSmsNormal(true).setSmsBlocked(true).build()
        val restored = P.Owner.parseFrom(base.toByteArray())
        assertTrue(restored.smsNormal); assertTrue(restored.smsBlocked); assertEquals(7L, restored.revision)
        val ordinary = P.Owner.parseFrom(P.Owner.newBuilder().setId("method").build().toByteArray())
        assertFalse(ordinary.smsNormal); assertFalse(ordinary.smsBlocked)
    }
}
