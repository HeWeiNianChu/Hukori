package com.hewei.hukori.store

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class VariableCodecTest {
    @Test fun oldContextSelectorsMigrateBeforeValidationAndNewSavesDoNotEmitThem() {
        val original=RuleDefinition(hook=null,actions=listOf(ScriptNode(provider="variable.global.set",configuration=mapOf(
            "name" to kotlinx.serialization.json.JsonPrimitive("target"),"source" to kotlinx.serialization.json.JsonPrimitive("context"),"value" to kotlinx.serialization.json.JsonPrimitive("result")))))
        val encoded=RuleCodec.encode(original)
        val restored=RuleCodec.decode(encoded)
        assertEquals(kotlinx.serialization.json.JsonPrimitive("{result}"),restored.actions.single().configuration["value"])
        assertFalse("source" in restored.actions.single().configuration)
        assertEquals(restored,RuleCodec.decode(RuleCodec.encode(restored)))
        val shared=CommandTransfer.parse(CommandTransfer.export(listOf(original)))
        assertTrue(shared.canImport)
        assertEquals(restored.actions.single().configuration,shared.rules.single().actions.single().configuration)
    }

    @Test fun newParametersRoundTripAndOldSchemasKeepLegacySeeds() {
        val old=RuleDefinition(id="legacy",parameters=mapOf("seed" to "old"))
        for(schema in 1..2) {
            val restored=RuleCodec.decode(RuleCodec.encode(old).toBuilder().setSchema(schema).build())
            assertEquals(old,restored);assertTrue(restored.commandParameters.isEmpty())
        }
        val rule=old.copy(commandParameters=mapOf(
            "int" to VariableValue(Long.MAX_VALUE.toString(),type=VariableType.INT64),
            "list" to VariableValue(items=listOf("true","false"),type=VariableType.BOOLEAN),
            "object" to VariableValue(type=VariableType.OBJECT,isSet=false),
            "secret" to VariableValue("kept",secret=true)))
        val encoded=RuleCodec.encode(rule);assertEquals(3,encoded.schema);assertEquals(rule,RuleCodec.decode(encoded))
    }
    @Test fun ruleDeletionAtomicallyRemovesEvenUnloadedParameterData() {
        val kv=MemoryKv();val store=IndexedRuleStore(kv);val owner=java.util.UUID.randomUUID().toString()
        assertTrue(CommandParameterStorage.domain(owner).length<=64)
        val rule=RuleDefinition(id=owner,hook=null)
        val entry=com.hewei.hukori.store.proto.StoreProto.Entry.newBuilder().setDomain(CommandParameterStorage.domain(owner)).setKey("retained").setValue(com.google.protobuf.ByteString.copyFromUtf8("value"))
        val marker=entry.clone().setDomain(CommandParameterStorage.INITIALIZED).setKey(owner)
        store.commit(com.hewei.hukori.store.proto.StoreProto.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule)).addPuts(entry).addPuts(marker).build())
        val delete=com.hewei.hukori.store.proto.StoreProto.Mutation.newBuilder().addDeletes(owner).build()
        kv.fail=true;assertThrows(IllegalStateException::class.java){store.commit(delete)};kv.fail=false
        assertNotNull(store.rule(owner));assertNotNull(store.entry(CommandParameterStorage.domain(owner),"retained"))
        store.commit(delete);assertNull(store.rule(owner));assertTrue(store.entries(CommandParameterStorage.domain(owner)).isEmpty())
        assertNull(store.entry(CommandParameterStorage.INITIALIZED,owner));store.close()
    }
    @Test fun dictionarySchemaAppendsAndRetainedInstancesAreOnlyDeclarations() {
        val value=VariableValues.encode(VariableKind.DICTIONARY,mapOf("n" to Long.MAX_VALUE,"nested" to listOf(null,Any())))
        val rule=RuleDefinition(commandParameters=mapOf("dictionary" to value))
        val encoded=RuleCodec.encode(rule);assertEquals(4,encoded.schema)
        val restored=RuleCodec.decode(encoded).commandParameters.getValue("dictionary")
        assertEquals(Long.MAX_VALUE,(VariableValues.decode(restored) as Map<*,*>)["n"])
        val node=restored.dictionary!!.entries.getValue("nested").items[1]
        assertEquals(DictionaryKind.OBJECT,node.kind);assertFalse(node.isSet);assertNull(node.instance)
        assertTrue(encoded.commandParametersMap.getValue("dictionary").dictionaryJson.size()>0)
    }

}
