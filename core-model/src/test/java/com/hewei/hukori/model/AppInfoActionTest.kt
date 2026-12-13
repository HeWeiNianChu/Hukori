package com.hewei.hukori.model

import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class AppInfoActionTest {
    private fun node(spec: AppInfoSpec) = ScriptNode(provider = AppInfoAction.PROVIDER, configuration = AppInfoAction.configuration(spec))
    @Test fun defaultsAreCheapAndEmptyTemplateIsNotAnExecutableQuery() {
        val spec = AppInfoSpec()
        assertEquals(setOf(AppInfoFieldGroup.BASIC), spec.groups)
        assertEquals(AppInfoTarget.PACKAGE_NAME, spec.target)
        AppInfoAction.validate(spec, template = true)
        assertTrue(runCatching { AppInfoAction.validate(spec) }.isFailure)
        AppInfoAction.validate(spec.copy(target = AppInfoTarget.FOREGROUND))
        assertTrue(runCatching { AppInfoAction.validate(spec.copy(query = "a bad name")) }.isFailure)
        assertTrue(runCatching { AppInfoAction.validate(spec.copy(query = "test.app", groups = emptySet())) }.isFailure)
    }
    @Test fun nativeBuiltinAndResolvedCustomArgumentsUseThePreparedValue() {
        val spec = AppInfoSpec(query = "test.app", groups = AppInfoFieldGroup.entries.toSet())
        assertEquals(spec, AppInfoAction.parse(Wire.json.decodeFromString(Wire.json.encodeToString(node(spec)))))
        val raw = ScriptNode(component = CapabilityRef(AppInfoAction.definition.id, 1, AppInfoAction.configuration(spec)))
        val rule = RuleDefinition(hook = null, automatic = false, actions = listOf(raw))
        val resolved = CapabilityRules.resolve(rule) { AppInfoAction.definition }.actions.single()
        assertEquals(spec, AppInfoAction.parse(resolved))
        assertEquals(AppInfoAction.MIN_RUNTIME_VERSION, TriggerRuntimeRequirements.minimum(listOf(rule)) { AppInfoAction.definition })
        val custom = resolved.copy(component = CapabilityRef("custom.info", 1, AppInfoAction.configuration(spec)),
            boundParameters = AppInfoAction.configuration(spec.copy(query = "prepared.app")))
        assertEquals(AppInfoAction.PROVIDER, AppInfoAction.providerOf(custom))
        assertEquals("prepared.app", AppInfoAction.parse(custom).query)
        assertEquals("edited.app", AppInfoAction.parse(AppInfoAction.withSpec(custom, spec.copy(query = "edited.app"))).query)
    }
    @Test fun pickerSelectionBindsItsActualUserRatherThanRetainingAnotherQueryUser() {
        val before = AppInfoSpec(target = AppInfoTarget.APP_NAME, query = "name", userId = "10", displayId = "3")
        val selected = AppInfoAction.selectedApplication(before, "test.app", 0)
        assertEquals(AppInfoTarget.PACKAGE_NAME, selected.target)
        assertEquals("test.app", selected.query); assertEquals("0", selected.userId); assertEquals("3", selected.displayId)
        assertEquals("10", before.userId)
        assertThrows(IllegalArgumentException::class.java) { AppInfoAction.selectedApplication(before, "bad name", 0) }
        assertThrows(IllegalArgumentException::class.java) { AppInfoAction.selectedApplication(before, "test.app", -1) }
    }
    @Test fun referenceResolutionNeverRestoresUnresolvedComponentArguments() {
        val spec = AppInfoSpec(query = "{package}")
        val raw = node(spec).copy(component = CapabilityRef(AppInfoAction.definition.id, 1, AppInfoAction.configuration(spec)))
        val source = object : InputReferences.Source {
            override fun names(kind: InputReferences.Kind) = listOf("package")
            override fun get(kind: InputReferences.Kind, name: String) = InputReferences.Value("resolved.app")
        }
        val plan = SystemControls.resolve(raw, source)
        assertEquals("resolved.app", AppInfoAction.spec(plan).query)
        assertTrue(runCatching { NodeTree.validateKind(node(AppInfoSpec(query = "test.app")), CapabilityKind.CONDITION) }.isFailure)
    }
}
