package com.hewei.hukori.store

import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ScreenContentCatalogTest {
    @Test fun allThreeComponentsAndConfigurationSurviveEncryptedStoreAndTransfer() {
        val store=IndexedRuleStore(MemoryKv())
        ScreenContent.definitions.forEach { d ->
            assertTrue(d.id,CapabilityCatalog.query(store,CapabilityQuery(kind=d.kind,text="屏幕")).items.any{it.id==d.id})
            val configuration=mapOf("patterns" to JsonPrimitive("你好\nworld"),"mode" to JsonPrimitive("EVERY_CHANGE"),"occurrence" to JsonPrimitive("APPEARED_OR_CHANGED"),"packages" to JsonPrimitive("com.example"),"region" to JsonPrimitive("0,0,100,200"))
            val node=d.script?.copy(configuration=configuration,outputKey="screenResult")
            val rule=RuleDefinition(id=d.id,hook=null,automatic=d.kind!=CapabilityKind.ACTION,
                triggers=d.trigger?.let{listOf(TriggerInstance(spec=it.copy(configuration=configuration)))}.orEmpty(),
                actions=if(d.kind==CapabilityKind.ACTION)listOf(node!!)else emptyList(),conditions=if(d.kind==CapabilityKind.CONDITION)listOf(node!!)else emptyList())
            store.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule)).build())
            assertEquals(rule,RuleCodec.decode(requireNotNull(store.rule(rule.id))))
            assertEquals(rule,Wire.json.decodeFromString<RuleDefinition>(Wire.json.encodeToString(RuleDefinition.serializer(),rule)))
        }
    }
}
