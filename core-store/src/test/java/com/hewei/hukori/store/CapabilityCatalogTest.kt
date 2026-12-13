package com.hewei.hukori.store

import com.google.protobuf.ByteString
import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.JsonPrimitive

class CapabilityCatalogTest {
    @Test fun screenCatalogHidesLegacyButPreservesOldRuleDataAndResolution() {
        val store=IndexedRuleStore(MemoryKv())
        val screen=CapabilityCatalog.query(store,CapabilityQuery(text="息屏运行")).items
        val ids=screen.map { it.id }.toSet()
        // Other current capabilities may mention this term in their description.
        assertTrue(ids.containsAll(setOf("builtin.${DeviceCapabilities.SCREEN_CONTROL}","builtin.${DeviceCapabilities.SCREEN_MATCH}")))
        assertTrue(LegacyScreenCapabilities.definitions.none { it.id in ids })
        LegacyScreenCapabilities.definitions.forEach { d ->
            val node=ScriptNode(component=CapabilityRef(d.id,d.version))
            val rule=RuleDefinition(hook=null,automatic=true,triggers=listOf(TriggerInstance(spec=TriggerSpec(Providers.AUTHENTICATION))),actions=if(d.kind==CapabilityKind.ACTION)listOf(node)else emptyList(),conditions=if(d.kind==CapabilityKind.CONDITION)listOf(node)else emptyList())
            store.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule)).build())
            assertEquals(rule,RuleCodec.decode(requireNotNull(store.rule(rule.id))))
            val resolved=CapabilityRules.resolve(rule) { CapabilityCatalog.definition(store,it) }
            assertEquals(DevicePlan.RetiredScreen,DeviceCapabilities.parse((resolved.actions+resolved.conditions).single()))
        }
    }

    @Test fun stateCatalogSearchAndStoredConfigurationsPreserveAllFourteenProviders() {
        val store = IndexedRuleStore(MemoryKv())
        val rows = CapabilityCatalog.query(store, CapabilityQuery(kind = CapabilityKind.TRIGGER, origin = "BUILTIN", limit = 100)).items
        assertEquals(StateTriggers.ids, rows.map { it.provider }.filter { it in StateTriggers.ids }.toSet())
        mapOf("WiFi设置" to StateTriggers.WIFI, "VPN断开连接" to StateTriggers.VPN, "免打扰设置" to StateTriggers.DND).forEach { (word, provider) ->
            assertEquals(provider, CapabilityCatalog.query(store, CapabilityQuery(kind = CapabilityKind.TRIGGER, text = word)).items.single().provider)
        }
        StateTriggers.definitions.forEach { definition ->
            val spec = requireNotNull(definition.trigger).let { if (it.provider == StateTriggers.WIFI_SIGNAL) it else it.copy(configuration = mapOf("state" to JsonPrimitive("OFF"))) }
            val rule = RuleDefinition(id = definition.id, hook = null, automatic = true, enabled = false, triggers = listOf(TriggerInstance(spec = spec)))
            store.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule)).build())
            assertEquals(spec, RuleCodec.decode(requireNotNull(store.rule(rule.id))).triggerInstances().single().spec)
        }
    }

    @Test fun deviceCatalogSearchAndConfigurationsRemainAvailableAfterStoreRoundtrip() {
        val store = IndexedRuleStore(MemoryKv())
        mapOf("电池用量" to DeviceTriggers.BATTERY_LEVEL, "充电器拔出" to DeviceTriggers.POWER,
            "USB拔出" to DeviceTriggers.USB, "输入法可见性" to DeviceTriggers.IME, "数据开关" to StateTriggers.MOBILE_DATA).forEach { (term, provider) ->
            assertEquals(provider, CapabilityCatalog.query(store, CapabilityQuery(kind = CapabilityKind.TRIGGER, text = term)).items.single().provider)
        }
        DeviceTriggers.definitions.forEach { definition ->
            val spec = definition.trigger!!
            val rule = RuleDefinition(id = definition.id, hook = null, automatic = true, enabled = false, triggers = listOf(TriggerInstance(spec = spec)))
            store.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule)).build())
            assertEquals(spec, RuleCodec.decode(requireNotNull(store.rule(rule.id))).triggerInstances().single().spec)
        }
    }

    @Test fun textMatchersAndLongParameterMetadataSurviveActualStoreCodec() {
        val store=IndexedRuleStore(MemoryKv())
        val match=TextMatchSpec(listOf("a.*", "b.*"),TextMatchMode.REGEX_FULL,MatchCombination.ALL)
        val rule=RuleDefinition(hook=null,triggers=listOf(TriggerInstance(spec=TriggerSpec(DeviceTriggers.CLIPBOARD,textMatchers=mapOf("text" to match)))),
            actions=listOf(ScriptNode(source="true",continueOnError=true,outputKey="custom",singleShot=true)))
        store.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule)).build())
        assertEquals(rule,RuleCodec.decode(requireNotNull(store.rule(rule.id))))
        val component=CapabilityDefinition(id="custom.longtext",parameters=listOf(ParameterField("source","内容",multiline=true)))
        publish(store,component)
        assertEquals(component,CapabilityCatalog.definition(store,CapabilityRef(component.id,component.version)))
    }

    @Test fun inputSelectorRegexIsDeferredAcrossNativeAndBuiltinStoreTransactions() {
        val store=IndexedRuleStore(MemoryKv())
        val config=mapOf("target" to JsonPrimitive("NODE"),"editAction" to JsonPrimitive("COPY"),
            "matchText" to JsonPrimitive("["),"matchTextMode" to JsonPrimitive("REGEX_FULL"))
        val nodes=listOf(ScriptNode(provider=InputActions.EDIT_NODE,configuration=config),
            ScriptNode(component=CapabilityRef("builtin.${InputActions.EDIT_NODE}",1,config)))
        nodes.forEach { node ->
            val rule=RuleDefinition(hook=null,automatic=false,actions=listOf(node))
            store.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule)).build())
            val restored=RuleCodec.decode(requireNotNull(store.rule(rule.id)))
            assertEquals(rule,restored)
            val resolved=CapabilityRules.resolveForRuntime(restored) { CapabilityCatalog.definition(store,it) }
            Wire.validateRuleForRuntime(resolved)
            assertEquals("[",InputActions.parse(resolved.actions.single(),validatePatterns=false).target.text.patterns.single())
        }
        val before=store.generation()
        val invalid=RuleDefinition(hook=null,automatic=false,actions=listOf(ScriptNode(provider=InputActions.EDIT_NODE,
            configuration=config+("waitMs" to JsonPrimitive("-1")))))
        assertThrows(IllegalArgumentException::class.java) { store.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(invalid)).build()) }
        assertEquals(before,store.generation())
    }

    private fun definition(i:Int)=CapabilityDefinition(id="custom.$i",name="组件 $i",description="参数化脚本",category=if(i%2==0)"网络" else "工具",script=ScriptNode(id="body-$i",source="1+2"))
    private fun publish(store:RuleStore,vararg definitions:CapabilityDefinition)=store.commit(P.Mutation.newBuilder().addAllPuts(definitions.map{CapabilityCatalog.entry(it,false)}).build())
    @Test fun immutablePublicationAndPinnedUsageAreAtomic() {
        val kv=MemoryKv();val store=IndexedRuleStore(kv);val v1=definition(1);publish(store,v1)
        val rule=RuleDefinition(id="rule",hook=null,actions=listOf(ScriptNode(id="instance",component=CapabilityRef(v1.id,1))))
        store.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule)).build())
        publish(store,v1.copy(version=2,script=ScriptNode(source="3+4")))
        assertEquals(1,RuleCodec.decode(store.rule("rule")!!).actions.single().component!!.version)
        assertEquals(listOf("instance"),CapabilityCatalog.usage(store,CapabilityRef(v1.id,1)).single().instances)
        val before=store.generation()
        assertThrows(IllegalArgumentException::class.java){publish(store,v1.copy(name="改写已发布版本"))}
        assertEquals(before,store.generation())
        assertEquals(v1,CapabilityCatalog.definition(store,CapabilityRef(v1.id,1)))
        store.commit(P.Mutation.newBuilder().addDeletes("rule").build())
        assertTrue(CapabilityCatalog.usage(store,CapabilityRef(v1.id,1)).isEmpty())
    }
    @Test fun publicationAndRuleCommitCanShareTransactionAndRollback() {
        val kv=MemoryKv();val store=IndexedRuleStore(kv);val d=definition(1)
        val rule=RuleDefinition(hook=null,actions=listOf(ScriptNode(component=CapabilityRef(d.id,1))))
        val m=P.Mutation.newBuilder().addPuts(CapabilityCatalog.entry(d,false)).addUpserts(RuleCodec.encode(rule)).build()
        kv.fail=true
        assertThrows(IllegalStateException::class.java){store.commit(m)}
        assertTrue(CapabilityCatalog.query(store,CapabilityQuery(origin="CUSTOM")).items.isEmpty())
        kv.fail=false;store.commit(m)
        assertEquals(d,CapabilityCatalog.definition(store,CapabilityRef(d.id,1)))
    }
    @Test fun metadataPagesSearchAndArchivePreserveVersions() {
        val store=IndexedRuleStore(MemoryKv());publish(store,*(0 until 203).map(::definition).toTypedArray())
        var q=CapabilityQuery(origin="CUSTOM",limit=17);val ids=ArrayList<String>()
        do{val p=CapabilityCatalog.query(store,q);ids+=p.items.map{it.id};q=q.copy(cursor=p.next)}while(q.cursor.isNotEmpty())
        assertEquals(203,ids.size);assertEquals(203,ids.distinct().size)
        assertEquals(102,buildList {var query=CapabilityQuery(origin="CUSTOM",text="网络",limit=100);do{val p=CapabilityCatalog.query(store,query);addAll(p.items);query=query.copy(cursor=p.next)}while(query.cursor.isNotBlank())}.size)
        val cursor=CapabilityCatalog.query(store,CapabilityQuery(origin="CUSTOM",limit=1)).next
        store.commit(P.Mutation.newBuilder().addPuts(P.Entry.newBuilder().setDomain(CapabilityCatalog.ARCHIVE_DOMAIN).setKey("custom.0").setValue(ByteString.copyFromUtf8("true"))).build())
        assertThrows(StoreException::class.java){CapabilityCatalog.query(store,CapabilityQuery(origin="CUSTOM",limit=1,cursor=cursor))}
        assertEquals(listOf("custom.0"),CapabilityCatalog.query(store,CapabilityQuery(archived=true,origin="CUSTOM")).items.map{it.id})
        assertEquals("custom.0",CapabilityCatalog.definition(store,CapabilityRef("custom.0",1)).id)
    }
    @Test fun newRuleCodecPreservesInstancesAndExplicitKind() {
        val rule=RuleDefinition(hook=null,automatic=true,triggers=listOf(TriggerInstance(spec=TriggerSpec(Providers.AUTHENTICATION))),actions=emptyList())
        assertEquals(rule,RuleCodec.decode(RuleCodec.encode(rule)))
        assertFalse(RuleCodec.card(rule).command)
        val legacy=Samples.screen();assertEquals(legacy,RuleCodec.decode(RuleCodec.encode(legacy)))
    }
    @Test fun catalogIndexIsIndependentFromRuleCardQueries() {
        val store=IndexedRuleStore(MemoryKv());publish(store,definition(1))
        assertEquals(0,store.query(P.Query.getDefaultInstance()).cardsCount)
        assertEquals(1,CapabilityCatalog.query(store,CapabilityQuery(origin="CUSTOM")).items.size)
    }
}
