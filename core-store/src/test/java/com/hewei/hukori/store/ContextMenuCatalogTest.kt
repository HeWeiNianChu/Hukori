package com.hewei.hukori.store
import com.google.protobuf.ByteString
import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
class ContextMenuCatalogTest {
    private val menu=ContextMenuEntry("menu","文本操作")
    private fun settings(entries:List<ContextMenuEntry>)=entry("settings","context-menus",Wire.json.encodeToString(ContextMenuSettings(entries)))
    private fun entry(domain:String,key:String,value:String)=P.Entry.newBuilder().setDomain(domain).setKey(key).setValue(ByteString.copyFromUtf8(value)).build()
    private fun rule()=RuleDefinition(name="菜单",hook=null,triggers=listOf(TriggerInstance(spec=TriggerSpec(ExternalTriggers.MENU,configuration=mapOf("menuId" to JsonPrimitive(menu.id))))))
    @Test fun ruleMenuAndLocalCredentialPublishTogetherOrNotAtAll() {
        val store=IndexedRuleStore(MemoryKv());val rule=rule()
        val mutation=P.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule)).addPuts(settings(listOf(menu)))
        assertThrows(IllegalArgumentException::class.java) { store.commit(mutation.build()) }
        assertNull(store.rule(rule.id));assertNull(store.entry("settings","context-menus"));assertEquals(0L,store.generation())
        store.commit(mutation.addPuts(entry("external-menu-tokens",menu.id,"local-secret")).build())
        assertNotNull(store.rule(rule.id));assertNotNull(store.entry("settings","context-menus"))
        assertThrows(IllegalArgumentException::class.java) { store.commit(P.Mutation.newBuilder().addPuts(settings(emptyList())).build()) }
        assertNotNull(store.rule(rule.id))
        store.commit(P.Mutation.newBuilder().addDeletes(rule.id).addPuts(settings(emptyList())).addRemoves(entry("external-menu-tokens",menu.id,"")).build())
        assertNull(store.rule(rule.id))
    }
    @Test fun staleSettingsCannotOverwriteAnotherTransaction() {
        val store=IndexedRuleStore(MemoryKv())
        store.commit(P.Mutation.newBuilder().addPuts(settings(listOf(menu))).addPuts(entry("external-menu-tokens",menu.id,"token")).build())
        val baseline=store.generation()
        store.commit(P.Mutation.newBuilder().addPuts(entry("settings","other","x")).build())
        assertThrows(StoreException::class.java) { store.commit(P.Mutation.newBuilder().setExpectedGeneration(baseline).addPuts(settings(emptyList())).build()) }
        assertTrue(store.entry("settings","context-menus")!!.value.toStringUtf8().contains("文本操作"))
    }
    @Test fun nestedDisabledQuitEventsStillProtectTheirSavedMenuReferences() {
        val store=IndexedRuleStore(MemoryKv())
        val event=rule().triggerInstances().single().copy(enabled=false)
        val wait=ControlCapabilities.withWait(ScriptNode(provider=ControlCapabilities.WAIT,enabled=false),WaitUntilSpec(quitEvents=listOf(event)))
        val parent=FlowCapabilities.withSpec(ScriptNode(provider=FlowCapabilities.IF),FlowSpec(branches=listOf(
            FlowBranch(condition=FlowCondition(node=ScriptNode(language=Language.MVEL,source="true")),block=FlowBlock(actions=listOf(wait))))))
        val command=RuleDefinition(hook=null,automatic=false,actions=listOf(parent))
        val mutation=P.Mutation.newBuilder().addUpserts(RuleCodec.encode(command))
        assertThrows(IllegalArgumentException::class.java) { store.commit(mutation.build()) }
        assertNull(store.rule(command.id))
        store.commit(mutation.addPuts(settings(listOf(menu))).addPuts(entry("external-menu-tokens",menu.id,"token")).build())
        assertThrows(IllegalArgumentException::class.java) { store.commit(P.Mutation.newBuilder().addPuts(settings(emptyList())).build()) }
        store.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(command.copy(actions=emptyList())))
            .addPuts(settings(emptyList())).addRemoves(entry("external-menu-tokens",menu.id,"")).build())
        assertTrue(RuleCodec.decode(store.rule(command.id)!!).actions.isEmpty())
    }
}
