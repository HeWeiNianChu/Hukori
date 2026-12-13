package com.hewei.hukori.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class CanonicalDirtyStateTest {
    @Test
    fun addingThenRemovingActionOrTriggerLeavesCanonicalEditContentUnchanged() {
        val initialCommand = RuleDefinition(
            id = "cmd-1",
            name = "测试一键指令",
            actions = listOf(ScriptNode(id = "a-1", source = "log('keep')")),
            automatic = false,
        )
        val addedAction = initialCommand.insertNode(
            InsertionTarget(CapabilityKind.ACTION),
            NodeFragment(CapabilityKind.ACTION, node = ScriptNode(id = "a-2", source = "log('temp')")),
        )
        assertNotEquals(initialCommand.canonicalEditContent(), addedAction.canonicalEditContent())

        val insertedActionId = addedAction.actions.last().id
        val revertedCommand = addedAction.removeNode(CapabilityKind.ACTION, insertedActionId)
        assertEquals(initialCommand.canonicalEditContent(), revertedCommand.canonicalEditContent())

        // Automatic rule starting with triggers = null and automatic = null
        val initialAuto = RuleDefinition(
            id = "auto-1",
            name = "测试自动指令",
            triggers = null,
            automatic = null,
        )
        val addedTrigger = initialAuto.insertNode(
            InsertionTarget(CapabilityKind.TRIGGER),
            NodeFragment(CapabilityKind.TRIGGER, trigger = TriggerInstance(id = "t-1", spec = TriggerSpec(provider = Providers.SETTING))),
        )
        assertNotEquals(initialAuto.canonicalEditContent(), addedTrigger.canonicalEditContent())

        val insertedTriggerId = addedTrigger.triggerInstances().last().id
        val revertedAuto = addedTrigger.removeNode(CapabilityKind.TRIGGER, insertedTriggerId)
        assertEquals(initialAuto.canonicalEditContent(), revertedAuto.canonicalEditContent())
    }

    @Test
    fun blankEditorCollectionMetadataNormalizesToPristineState() {
        val base = RuleDefinition(
            id = "cmd-blank-meta",
            name = "空白分组名",
            actions = listOf(ScriptNode(id = "a-1", source = "1 + 1")),
            automatic = false,
        )
        val withBlankCollections = base.copy(
            editor = EditorMetadata(collections = mapOf("ACTION" to "", "parameters" to "   ")),
        )
        assertEquals(base.canonicalEditContent(), withBlankCollections.canonicalEditContent())

        val withNamedCollection = base.copy(
            editor = EditorMetadata(collections = mapOf("ACTION" to "主流程")),
        )
        assertNotEquals(base.canonicalEditContent(), withNamedCollection.canonicalEditContent())
    }

    @Test
    fun addingThenRemovingBranchNodeRestoresCanonicalFlowNode() {
        val initialFlow = FlowEditorLists.newEditorScript(
            FlowCapabilities.definitions.single { it.script?.provider == FlowCapabilities.IF },
        ).copy(id = "flow-1")
        val branchId = FlowCapabilities.parse(initialFlow).branches.single().id
        val target = InsertionTarget(CapabilityKind.ACTION, containerId = initialFlow.id, branchId = branchId)

        val withTempAction = FlowEditorLists.insert(
            initialFlow,
            target,
            ScriptNode(id = "branch-action-1", source = "log('temp')"),
        )
        assertNotEquals(initialFlow.canonical(), withTempAction.canonical())

        val revertedFlow = FlowEditorLists.remove(withTempAction, target, "branch-action-1")
        assertEquals(initialFlow.canonical(), revertedFlow.canonical())
    }
}
