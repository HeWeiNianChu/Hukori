package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SystemBarsTest {
    @Test fun allEightNodesUseTheSharedCatalogAndStrictTypedDefaults() {
        assertEquals(8, SystemBars.definitions.size)
        SystemBars.definitions.forEach { d ->
            CapabilityRules.validate(d)
            val node = requireNotNull(d.script)
            val spec = SystemBars.spec(SystemControls.parse(node))
            assertEquals(0, spec.display())
            assertFalse(spec.hideWithKeyboard); assertFalse(spec.hideOnLockscreen); assertFalse(spec.hideWithNotifications)
            assertEquals(SystemBarCutout.EXTEND, spec.cutout)
            assertEquals(d, BuiltinCapabilities.find(d.id))
            assertEquals(if (node.provider in SystemBars.conditions) CapabilityKind.CONDITION else CapabilityKind.ACTION, d.kind)
            val rule = RuleDefinition(hook=null, conditions=if(d.kind==CapabilityKind.CONDITION)listOf(node)else emptyList(), actions=if(d.kind==CapabilityKind.ACTION)listOf(node)else emptyList())
            assertEquals(SystemBars.MIN_RUNTIME_VERSION, TriggerRuntimeRequirements.minimum(listOf(rule)) { d })
            assertEquals(node, Wire.json.decodeFromString<ScriptNode>(Wire.json.encodeToString(node)))
        }
    }
    @Test fun displayReferencesDeferOnlyUntilResolutionAndNeverAcceptUnknownInput() {
        val node = ScriptNode(provider=SystemBars.STATUS_HIDE, configuration=mapOf("displayId" to JsonPrimitive("{display}")))
        SystemControls.parse(node, deferred=true)
        assertThrows(IllegalArgumentException::class.java) { SystemControls.parse(node) }
        for (value in listOf("", "-1", "1.2", "2147483648", "NaN")) {
            assertThrows(value, IllegalArgumentException::class.java) { SystemControls.parse(node.copy(configuration=mapOf("displayId" to JsonPrimitive(value)))) }
        }
        assertEquals(12, SystemBars.spec(SystemControls.parse(node.copy(configuration=mapOf("displayId" to JsonPrimitive("12"))))).display())
        assertThrows(IllegalArgumentException::class.java) { SystemControls.parse(node.copy(configuration=mapOf("displayId" to JsonPrimitive(12)))) }
    }
    @Test fun booleanStringsNullNumbersAndUnknownOptionsCannotSilentlyDisableSceneControl() {
        for (key in listOf("hideWithKeyboard", "hideOnLockscreen", "hideWithNotifications")) {
            for (value in listOf(JsonPrimitive("true"), JsonPrimitive("false"), JsonPrimitive(1), JsonNull)) {
                assertThrows("$key=$value", IllegalArgumentException::class.java) {
                    SystemControls.parse(ScriptNode(provider=SystemBars.STATUS_HIDE, configuration=mapOf(key to value)))
                }
            }
            val spec = SystemBars.spec(SystemControls.parse(ScriptNode(provider=SystemBars.STATUS_HIDE, configuration=mapOf(key to JsonPrimitive(true)))))
            assertTrue(spec.hideWithKeyboard || spec.hideOnLockscreen || spec.hideWithNotifications)
        }
        assertThrows(IllegalArgumentException::class.java) { SystemControls.parse(ScriptNode(provider=SystemBars.STATUS_SHOW, configuration=mapOf("hideOnLockscreen" to JsonPrimitive(true)))) }
        assertThrows(IllegalArgumentException::class.java) { SystemControls.parse(ScriptNode(provider=SystemBars.NAVIGATION_HIDE, configuration=mapOf("cutout" to JsonPrimitive("EXTEND")))) }
    }
    @Test fun simultaneousScenesRequireEverySelectedOption() {
        for (enabled in 0..7) for (active in 0..7) {
            val spec = SystemBarSpec(hideWithKeyboard=enabled and 1 != 0, hideOnLockscreen=enabled and 2 != 0, hideWithNotifications=enabled and 4 != 0)
            assertEquals("enabled=$enabled active=$active", active and enabled == active,
                spec.keepsHidden(active and 1 != 0, active and 2 != 0, active and 4 != 0))
        }
    }
}
