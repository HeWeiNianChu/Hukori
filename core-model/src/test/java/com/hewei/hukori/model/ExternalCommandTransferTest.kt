package com.hewei.hukori.model
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
class ExternalCommandTransferTest {
    private fun menu(id:String)=TriggerSpec(ExternalTriggers.MENU,configuration=mapOf("menuId" to JsonPrimitive(id),"menuTitle" to JsonPrimitive("菜单")))
    private fun rule(trigger:TriggerInstance)=RuleDefinition(name="菜单指令",hook=null,triggers=listOf(trigger))
    @Test fun directMenuRoundTripAllocatesNewIdentityAndRequiresNewRuntime() {
        val input=rule(TriggerInstance(spec=menu("old")))
        val text=CommandTransfer.export(listOf(input),contextMenus=listOf(ContextMenuEntry("old","正式名称")))
        assertFalse(text.contains("token"));assertFalse(text.contains("applicationOrders"))
        val copy=CommandTransfer.materialize(CommandTransfer.parse(text))
        val id=copy.contextMenus.single().id
        assertNotEquals("old",id);assertEquals("正式名称",copy.contextMenus.single().title)
        assertEquals(id,ExternalTriggers.text(copy.rules.single().triggerInstances().single().spec,"menuId"))
        assertEquals(ExternalTriggers.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(listOf(input)){error("unused")})
    }
    @Test fun parameterizedComponentDefaultsAndArgumentsAreRemappedTogether() {
        val definition=CapabilityDefinition(id="custom-menu",kind=CapabilityKind.TRIGGER,name="菜单组件",script=null,
            trigger=menu("{{menu}}"),parameters=listOf(ParameterField("menu","菜单",defaultValue=JsonPrimitive("old"))))
        val input=rule(TriggerInstance(component=CapabilityRef(definition.id,definition.version)))
        val preview=CommandTransfer.parse(CommandTransfer.export(listOf(input),components=listOf(definition),contextMenus=listOf(ContextMenuEntry("old","正式名称"))))
        val copy=CommandTransfer.materialize(preview)
        val component=copy.components.single();val id=copy.contextMenus.single().id
        assertNotEquals(definition.id,component.id)
        assertEquals(JsonPrimitive(id),component.parameters.single().defaultValue)
        val resolved=CapabilityRules.resolve(copy.rules.single()){component}
        assertEquals(id,ExternalTriggers.text(resolved.triggerInstances().single().spec,"menuId"))
        assertEquals(ExternalTriggers.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(copy.rules){component})
    }
    @Test fun componentOnlyExportKeepsItsMenuDefinition() {
        val definition=CapabilityDefinition(id="custom-menu",kind=CapabilityKind.TRIGGER,name="菜单组件",script=null,trigger=menu("old"))
        val copy=CommandTransfer.materialize(CommandTransfer.parse(CommandTransfer.export(emptyList(),components=listOf(definition),contextMenus=listOf(ContextMenuEntry("old","正式名称")))))
        assertEquals(copy.contextMenus.single().id,ExternalTriggers.text(copy.components.single().trigger!!,"menuId"))
    }
    @Test fun legacyVersionsRemainReadable() {
        for(version in 1..5)assertTrue(CommandTransfer.parse("""{"format":"hukori","version":$version,"rules":[],"collections":[{"name":"旧集合","command":true}]}""").canImport)
    }
}
