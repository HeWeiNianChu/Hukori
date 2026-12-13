package com.hewei.hukori.model

import org.junit.Assert.*
import org.junit.Test

class CommandWorkbenchTest {
    @Test fun newCommandsAreEmptyAndConversionKeepsActionConfiguration() {
        for(command in listOf(true,false)) {
            val r=newCommandDefinition(command)
            assertEquals(command,r.isCommand);assertTrue(r.actions.isEmpty());assertTrue(r.conditions.isEmpty());assertTrue(r.triggerInstances().isEmpty())
        }
        val action=ScriptNode(source="42",note="保留",continueOnError=true,enabled=false)
        val auto=RuleDefinition(automatic=true,conditions=listOf(ScriptNode(source="true")),actions=listOf(action),group="自动集合")
        val copy=auto.duplicate(true)
        assertTrue(copy.isCommand);assertTrue(copy.conditions.isEmpty());assertNull(copy.hook);assertTrue(copy.triggerInstances().isEmpty())
        assertEquals(action.copy(id=copy.actions.single().id),copy.actions.single());assertNotEquals(action.id,copy.actions.single().id)
        assertEquals("",copy.group);assertEquals(1,auto.conditions.size)
    }
    @Test fun clipboardKeepsSnapshotsAndUsesTypedInsertionWithFreshIds() {
        val history=NodeClipboard()
        val original=ScriptNode(source="return 42",note="备注",outputKey="answer")
        val copy=history.copy(NodeFragment(CapabilityKind.ACTION,node=original))
        history.copy(NodeFragment(CapabilityKind.CONDITION,node=ScriptNode(source="true",invert=true)))
        val r=newCommandDefinition(true).copy(actions=listOf(ScriptNode(id="anchor",source="1")))
        val before=r.insertNode(InsertionTarget(CapabilityKind.ACTION,"anchor",false),copy.fragment)
        val after=before.insertNode(InsertionTarget(CapabilityKind.ACTION,"anchor",true),copy.fragment)
        assertEquals(listOf("return 42","1","return 42"),after.actions.map{it.source})
        assertEquals(3,after.actions.map{it.id}.distinct().size);assertFalse(after.actions.any{it.id==original.id})
        assertEquals(1,history.entries(CapabilityKind.ACTION).size)
        assertThrows(IllegalArgumentException::class.java) {r.insertNode(InsertionTarget(CapabilityKind.CONDITION),history.entries(CapabilityKind.CONDITION).single().fragment)}
        assertThrows(IllegalArgumentException::class.java) {r.insertNode(InsertionTarget(CapabilityKind.ACTION,"missing"),copy.fragment)}
        assertThrows(IllegalArgumentException::class.java) {r.insertNode(InsertionTarget(CapabilityKind.ACTION),history.entries(CapabilityKind.CONDITION).single().fragment)}
        history.remove(copy.id);assertEquals(1,history.entries().size);assertTrue(NodeClipboard().entries().isEmpty())
    }
    @Test fun triggerAnnotationsAndDisabledStateSurviveCopyAndShare() {
        val trigger=TriggerInstance(spec=TriggerSpec(provider=Providers.BROADCAST,hook=null,broadcast=BroadcastSpec(actions=setOf("owned.event"))),note="来源",tag="a",enabled=false)
        val value=newCommandDefinition(false).copy(name="示例").insertNode(InsertionTarget(CapabilityKind.TRIGGER),NodeFragment(CapabilityKind.TRIGGER,trigger=trigger))
        val stored=CommandTransfer.parse(CommandTransfer.export(listOf(value))).rules.single()
        assertEquals(value,stored);assertNotEquals(trigger.id,value.triggerInstances().single().id)
        val stripped=value.actionSnapshot();assertTrue(stripped.conditions.isEmpty());assertTrue(stripped.triggerInstances().isEmpty());assertTrue(stripped.isCommand)
    }
    @Test fun oldDirectImportsDoNotResolveDiscardedConditionComponents() {
        val legacy=newCommandDefinition(true).copy(name="旧的一键指令",conditions=listOf(
            ScriptNode(component=CapabilityRef("removed-condition",1))),actions=listOf(ScriptNode(source="42")))
        val preview=CommandTransfer.parse(Wire.json.encodeToString(CommandShare.serializer(),CommandShare(version=2,rules=listOf(legacy))))
        assertTrue(preview.canImport)
        assertTrue(preview.rules.single().conditions.isEmpty())
        assertEquals("42",preview.rules.single().actions.single().source)
    }
    @Test fun oldPreferencesPreserveEffectiveUpdateOrderAndDisableFlattening() {
        assertEquals("CREATED",decodeListPreferences("{\"sort\":\"CUSTOM\"}").sort)
        assertTrue(decodeListPreferences("{\"sort\":\"UPDATED\"}").reverse)
        assertFalse(decodeListPreferences("{\"sort\":\"UPDATED\",\"libraryVersion\":3}").reverse)
        assertFalse(decodeListPreferences("{\"flattened\":true}").flattened)
    }
}
