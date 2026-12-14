package com.hewei.hukori.model

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ApplicationPackageTargetsTest {
    @Test fun allElevenMultiApplicationTargetsAcceptSetOnlyAndUnionWithoutChangingExplicitBudgets() {
        assertEquals(11, ApplicationPackageTargets.providers.size)
        for(provider in ApplicationPackageTargets.providers) {
            val key = requireNotNull(ApplicationPackageTargets.packageKey(provider))
            val definition = requireNotNull(SystemControls.definition(provider))
            assertTrue(definition.parameters.any { it.key == "applicationSetIds" })
            val base = if (provider == DeviceAppControls.REMOVE_TASKS) mapOf("scope" to JsonPrimitive("SELECTED")) else emptyMap()
            fun node(packages: String, sets: String) = ScriptNode(provider = provider, configuration = base + mapOf(
                key to JsonPrimitive(packages), "applicationSetIds" to JsonPrimitive(sets)))
            assertEquals("all", SystemControls.parse(node("", "all")).text("applicationSetIds"))
            assertEquals("explicit.app", SystemControls.parse(node("explicit.app", "all")).text(key))
            assertThrows(IllegalArgumentException::class.java) { SystemControls.parse(node("", "")) }
            assertThrows(IllegalArgumentException::class.java) { SystemControls.parse(node("", "bad id")) }
            val limit = when (provider) {
                in ApplicationCapabilities.providers -> 64
                in DeviceAppControls.batchActions -> ApplicationActions.MAX_PACKAGES
                else -> ApplicationServices.LIMIT
            }
            assertThrows(IllegalArgumentException::class.java) {
                SystemControls.parse(node((0..limit).joinToString("\n") { "test.app$it" }, "all"))
            }
            val target = node("", "all")
            val rule = if(provider in SystemControls.conditions) RuleDefinition(hook = null, conditions = listOf(target))
                else RuleDefinition(hook = null, actions = listOf(target))
            assertTrue(TriggerRuntimeRequirements.minimum(listOf(rule)) { error("No component") } >= ApplicationSetCapabilities.MIN_RUNTIME_VERSION)
            assertEquals(target, Wire.json.decodeFromString(ScriptNode.serializer(), Wire.json.encodeToString(ScriptNode.serializer(), target)))
        }
    }

    @Test fun singleAppsProcessesAndComponentsDoNotBecomeApplicationSets() {
        val providers = setOf(ApplicationCapabilities.START_PROCESS,
            ApplicationCapabilities.PROCESS_RUNNING, ApplicationServices.KILL, ApplicationServices.START_SERVICE,
            ApplicationServices.STOP_SERVICE, ApplicationServices.SERVICE_RUNNING,
            ApplicationServices.START_ACTIVITY, ApplicationServices.ACTIVITY_VISIBLE)
        for(provider in providers) {
            assertNull(ApplicationPackageTargets.packageKey(provider))
            assertFalse(requireNotNull(SystemControls.definition(provider)).parameters.any { it.key == "applicationSetIds" })
            assertThrows(IllegalArgumentException::class.java) {
                SystemControls.parse(ScriptNode(provider = provider, configuration = mapOf("applicationSetIds" to JsonPrimitive("all"))))
            }
        }
    }
}
