package com.hewei.hukori.model

import kotlinx.serialization.json.JsonElement
import org.junit.Assert.*
import org.junit.Test

class ScreenToolsIntegrationTest {
    private data class Case(val definition: CapabilityDefinition, val defaults: Map<String, JsonElement>,
        val changed: Map<String, JsonElement>)
    private fun cases() = listOf(
        Case(KeyChordAction.definition, KeyChordAction.configuration(KeyChordActionSpec(holdMs = "7")),
            KeyChordAction.configuration(KeyChordActionSpec(holdMs = "23", displayId = "2"))),
        Case(AppInfoAction.definition, AppInfoAction.configuration(AppInfoSpec(query = "default.app", userId = "10")),
            AppInfoAction.configuration(AppInfoSpec(query = "changed.app", groups = setOf(AppInfoFieldGroup.BASIC, AppInfoFieldGroup.ICON)))),
    ) + ScreenToolActions.definitions.map { definition ->
        Case(definition, ScreenToolActions.configuration(ScreenToolSpec(host = ScreenToolHost.APPLICATION, windowType = 2038,
            completion = ScreenToolCompletion.SHOWN, displayId = "3")),
            ScreenToolActions.configuration(ScreenToolSpec(canvas = ScreenToolCanvas.FROZEN, timeoutMs = "2000")))
    }
    private fun spec(node: ScriptNode): Any = when (node.provider) {
        KeyChordAction.PROVIDER -> KeyChordAction.parse(node)
        AppInfoAction.PROVIDER -> AppInfoAction.parse(node)
        else -> ScreenToolActions.parse(node)
    }
    private fun rule(node: ScriptNode) = RuleDefinition(hook = null, automatic = false, actions = listOf(node))
    private fun flow(condition: ScriptNode = ScriptNode(language = Language.MVEL, source = "true"), actions: List<ScriptNode> = emptyList()) =
        ScriptNode(provider = FlowCapabilities.IF, configuration = FlowCapabilities.config(FlowSpec(branches = listOf(
            FlowBranch(condition = FlowCondition(children = listOf(FlowCondition(node = condition))), block = FlowBlock(actions))
        ))))

    @Test fun everyNativeActionHasOneCatalogEntryRenamableMapOutputAndNestedRuntimeGate() {
        cases().forEach { case ->
            val node = case.definition.script!!.copy(configuration = case.defaults)
            assertEquals(case.definition, BuiltinCapabilities.definitions.single { it.id == case.definition.id })
            Wire.validateRule(rule(node))
            val fragment = NodeFragment(CapabilityKind.ACTION, node = node)
            val output = NodeContextRegistry.fields(fragment).single()
            assertEquals("Map", output.type)
            val renamed = ContextOutputNames.rename(fragment, output, "toolResult")
            assertEquals("toolResult", renamed.node!!.outputKey)
            assertEquals("toolResult", NodeContextRegistry.fields(renamed).single().key)
            assertEquals(output.key, NodeContextRegistry.fields(ContextOutputNames.rename(renamed,
                NodeContextRegistry.fields(renamed).single(), "")).single().key)
            val nested = rule(flow(actions = listOf(node)))
            assertEquals(ScreenToolActions.MIN_RUNTIME_VERSION, TriggerRuntimeRequirements.minimum(listOf(nested)) { error("native") })
            assertThrows(IllegalArgumentException::class.java) { Wire.validateRule(rule(node).copy(conditions = listOf(node), actions = emptyList())) }
            assertThrows(IllegalArgumentException::class.java) { Wire.validateRule(rule(flow(condition = node))) }
        }
    }

    @Test fun componentEditorUsesTheSameDefaultsAndOverridesAsExecutionAndSharing() {
        cases().forEachIndexed { index, case ->
            val field = case.definition.parameters.single().key
            val definition = case.definition.copy(id = "custom.screen_tools.$index",
                script = case.definition.script!!.copy(configuration = case.defaults),
                parameters = case.definition.parameters.map { it.copy(defaultValue = case.defaults.getValue(field)) })
            for (arguments in listOf(emptyMap(), case.changed)) {
                // Stale resolved fields and the template body must not override the pinned parameter contract.
                val raw = ScriptNode(component = CapabilityRef(definition.id, definition.version, arguments),
                    configuration = case.changed, boundParameters = case.changed)
                val edited = CapabilityRules.editorBody(raw, definition)
                val resolved = CapabilityRules.resolve(rule(raw)) { definition }.actions.single()
                assertEquals(spec(resolved), spec(edited))
                assertEquals(spec(case.definition.script!!.copy(configuration = arguments.ifEmpty { case.defaults })), spec(edited))
                val next = when (edited.provider) {
                    KeyChordAction.PROVIDER -> KeyChordAction.withSpec(raw, KeyChordAction.parse(edited).copy(displayId = "5"))
                    AppInfoAction.PROVIDER -> AppInfoAction.withSpec(raw, AppInfoAction.parse(edited).copy(displayId = "5"))
                    else -> ScreenToolActions.withSpec(raw, ScreenToolActions.parse(edited).copy(displayId = "5"))
                }
                assertFalse(next.boundParameters.containsKey(field))
                assertEquals(spec(CapabilityRules.editorBody(next, definition)), spec(CapabilityRules.resolve(rule(next)) { definition }.actions.single()))
                val transferred = CommandTransfer.parse(CommandTransfer.export(listOf(rule(next)), components = listOf(definition)))
                assertTrue(transferred.canImport)
                assertEquals(next.component, transferred.rules.single().actions.single().component)
                assertEquals(spec(CapabilityRules.editorBody(next, definition)), spec(CapabilityRules.resolve(transferred.rules.single()) {
                    transferred.components.single()
                }.actions.single()))
                assertEquals(ScreenToolActions.MIN_RUNTIME_VERSION, TriggerRuntimeRequirements.minimum(listOf(rule(flow(actions = listOf(next))))) { definition })
            }
        }
    }

    @Test fun aChordChildCollectionRetainsTemplateFieldsAndChangesOnlyItsOwnDraft() {
        val defaults = KeyChordActionSpec(holdMs = "27", displayId = "4")
        val definition = KeyChordAction.definition.copy(id = "custom.screen_tools.collection",
            parameters = KeyChordAction.definition.parameters.map { it.copy(defaultValue = KeyChordAction.configuration(defaults).getValue(it.key)) })
        val original = ScriptNode(component = CapabilityRef(definition.id, definition.version))
        val body = CapabilityRules.editorBody(original, definition)
        val draft = EditorCollections.set(body, "members", emptyList())
        EditorCollections.validateDraft(draft, "members")
        assertTrue(KeyChordAction.parse(draft).members.isEmpty())
        assertEquals("27", KeyChordAction.parse(draft).holdMs)
        assertEquals("4", KeyChordAction.parse(draft).displayId)
        assertEquals(defaults, KeyChordAction.parse(CapabilityRules.editorBody(original, definition)))
        assertThrows(IllegalArgumentException::class.java) { KeyChordAction.validate(KeyChordAction.parse(draft)) }
    }
}
