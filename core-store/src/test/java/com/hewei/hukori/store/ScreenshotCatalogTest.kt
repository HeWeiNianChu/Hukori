package com.hewei.hukori.store

import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ScreenshotCatalogTest {
    @Test fun catalogAndBothStagesSurviveStorageAndShareRoundtrip() {
        val store=IndexedRuleStore(MemoryKv())
        assertTrue(CapabilityCatalog.query(store,CapabilityQuery(kind=CapabilityKind.TRIGGER,text="截图")).items.any{it.id==ScreenshotTriggers.definition.id})
        for(stage in ScreenshotTriggers.stages.keys) {
            val rule=RuleDefinition(id="screenshot-$stage",hook=null,automatic=true,actions=emptyList(),triggers=listOf(TriggerInstance(spec=TriggerSpec(ScreenshotTriggers.ID,
                configuration=mapOf("stage" to JsonPrimitive(stage),"apps" to JsonArray(listOf(JsonPrimitive("com.example"))))))))
            store.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule)).build())
            assertEquals(rule,RuleCodec.decode(requireNotNull(store.rule(rule.id))))
            assertEquals(rule,Wire.json.decodeFromString<RuleDefinition>(Wire.json.encodeToString(RuleDefinition.serializer(),rule)))
        }
    }
}
