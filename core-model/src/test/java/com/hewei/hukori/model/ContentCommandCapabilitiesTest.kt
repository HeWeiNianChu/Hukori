package com.hewei.hukori.model

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ContentCommandCapabilitiesTest {
    private fun node(id: String, vararg values: Pair<String,String>) = ScriptNode(provider=id,configuration=values.associate { it.first to JsonPrimitive(it.second) })
    @Test fun originalElevenActionsAndThreeConditionsAreRegistered() {
        val actions = TextCapabilities.actions + CommandControls.providers + ScreenTimeControls.actions + QuickSettingsTiles.actions + InputActions.editors + ShareContent.ID
        val conditions = TextCapabilities.conditions + ScreenTimeControls.conditions + QuickSettingsTiles.conditions
        assertEquals(11,actions.size); assertEquals(3,conditions.size)
        assertEquals(actions+conditions,ContentCommandCapabilities.providers)
        assertTrue(SystemControls.actions.containsAll(actions-InputActions.editors))
        assertTrue(SystemControls.conditions.containsAll(conditions))
        assertEquals(14,(SystemControls.definitions + InputActions.definitions).count { it.script?.provider in ContentCommandCapabilities.providers })
    }
    @Test fun originalBatchCannotBeAdmittedByPreIntegrationMainProtocol() {
        // Main protocol 59 does not implement this branch's content/command batch.
        assertEquals(60,ContentCommandCapabilities.MIN_RUNTIME_VERSION)
        val definitions=(SystemControls.definitions+InputActions.definitions)
            .filter { it.script?.provider in ContentCommandCapabilities.providers }
        assertEquals(14, definitions.size)
        val requiredInputs = mapOf("ruleId" to JsonPrimitive("owned-command"), "tileSpec" to JsonPrimitive("wifi"))
        for (definition in definitions) for (component in listOf(false,true)) {
            val arguments = definition.parameters.filter { it.required }.associate { it.key to requiredInputs.getValue(it.key) }
            val body=if(component) ScriptNode(component=CapabilityRef(definition.id,definition.version,arguments))
                else definition.script!!.copy(configuration=arguments)
            val rule=RuleDefinition(hook=null,
                conditions=if(definition.kind==CapabilityKind.CONDITION)listOf(body)else emptyList(),
                actions=if(definition.kind==CapabilityKind.ACTION)listOf(body)else emptyList())
            assertEquals(definition.id,60,TriggerRuntimeRequirements.minimum(listOf(rule)){ definition })
        }
    }
    @Test fun allFourteenPreserveTypedCustomOutputsInNativeAndComponentInstances() {
        val definitions=(SystemControls.definitions+InputActions.definitions).filter { it.script?.provider in ContentCommandCapabilities.providers }
        for(definition in definitions) {
            val provider=definition.script!!.provider
            val type=when(provider) {
                in TextCapabilities.conditions, in ScreenTimeControls.conditions, in QuickSettingsTiles.conditions -> "Boolean"
                TextCapabilities.PROCESS, TextCapabilities.REGEX_REPLACE -> "String"
                ScreenTimeControls.READ -> "Long"
                else -> "Map"
            }
            val native=NodeFragment(definition.kind,node=definition.script.copy(outputKey="ownResult"))
            val component=NodeFragment(definition.kind,node=ScriptNode(component=CapabilityRef(definition.id,definition.version),outputKey="ownResult"))
            for(field in listOf(NodeContextRegistry.fields(native).single(),NodeContextRegistry.fields(component,definition).single())) {
                assertEquals(provider,type,field.type);assertEquals("ownResult",field.key)
                assertFalse(field.nullable);assertEquals(ContextNameEditor.PRIMARY,field.editor)
            }
        }
    }
    @Test fun shareAcceptsTextAttachmentsAndExplicitMimeWithoutDroppingInputs() {
        val p=ShareContent.parse(node(ShareContent.ID,"text" to "hello","attachments" to "/tmp/a.pdf\ncontent://example/a\nfile:///tmp/b.jpg","mimeType" to "*/*","title" to "发送给"))
        assertEquals(3,ShareContent.attachments(p.text("attachments")).size)
        assertEquals("hello",p.text("text"));assertEquals("发送给",p.text("title"))
        assertThrows(IllegalArgumentException::class.java) { ShareContent.parse(node(ShareContent.ID)) }
        assertThrows(IllegalArgumentException::class.java) { ShareContent.attachments("relative/file") }
    }
    @Test fun editTargetsAreSeparateAndExposeAllNineOperations() {
        assertEquals(9,InputActions.editOperations.size)
        InputActions.editOperations.forEach { op ->
            val focused=InputActions.parse(node(InputActions.EDIT_FOCUSED,"editAction" to op))
            val target=InputActions.parse(node(InputActions.EDIT_NODE,"editAction" to op))
            assertEquals(InputTargetKind.FOCUSED,focused.target.kind)
            assertEquals(InputTargetKind.NODE,target.target.kind)
            assertEquals(op,focused.editAction);assertEquals(op,target.editAction)
        }
        assertThrows(IllegalArgumentException::class.java) { InputActions.parse(node(InputActions.EDIT_NODE,"target" to "POINT")) }
    }
    @Test fun screenRangesAndTileStatesRemainExplicit() {
        assertEquals("BOOT_TOTAL",ScreenTimeControls.parse(node(ScreenTimeControls.READ,"mode" to "BOOT_TOTAL")).text("mode"))
        assertThrows(IllegalArgumentException::class.java) { ScreenTimeControls.parse(node(ScreenTimeControls.MATCH,"seconds" to "-1")) }
        for(state in listOf("ACTIVE","INACTIVE","UNAVAILABLE")) assertEquals(state,QuickSettingsTiles.parse(node(QuickSettingsTiles.STATE,"tileSpec" to "wifi","state" to state)).text("state"))
        assertThrows(IllegalArgumentException::class.java) { QuickSettingsTiles.parse(node(QuickSettingsTiles.STATE,"tileSpec" to "wifi","state" to "UNKNOWN")) }
    }
}
