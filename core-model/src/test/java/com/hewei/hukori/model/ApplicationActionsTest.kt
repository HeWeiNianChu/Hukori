package com.hewei.hukori.model

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ApplicationActionsTest {
    private fun node(id: String, vararg values: Pair<String, String>) = ScriptNode(provider = id, configuration = values.associate { it.first to JsonPrimitive(it.second) })
    @Test fun durationsRejectNegativeFractionalMillisecondsOverflowAndInvalidInput() {
        assertEquals(1000L, ApplicationActions.durationMillis("1", "SECONDS"))
        assertEquals(1500L, ApplicationActions.durationMillis("1.5", "SECONDS"))
        assertEquals(3_600_000L, ApplicationActions.durationMillis("1", "HOURS"))
        assertEquals(0L, ApplicationActions.durationMillis("0", "MS"))
        for(value in listOf("-1", "NaN", "Infinity", "", "1e9999", "0.0001")) {
            assertThrows(value, IllegalArgumentException::class.java) { ApplicationActions.durationMillis(value, "SECONDS") }
        }
        assertThrows(IllegalArgumentException::class.java) { ApplicationActions.durationMillis(Long.MAX_VALUE.toString(), "HOURS") }
    }
    @Test fun appTargetsAreBoundedValidatedAndDeduplicated() {
        assertEquals(listOf("a.b", "c.d"), ApplicationActions.packages("a.b\na.b\n c.d "))
        assertThrows(IllegalArgumentException::class.java) { ApplicationActions.packages("") }
        assertThrows(IllegalArgumentException::class.java) { ApplicationActions.packages("a.b, c.d") }
        assertThrows(IllegalArgumentException::class.java) { ApplicationActions.packages((1..257).joinToString("\n") { "a.b$it" }) }
        assertEquals("a.b.Main", ApplicationActions.componentClass("a.b", ".Main"))
        assertEquals("a.b.Main", ApplicationActions.componentClass("a.b", "Main"))
        SystemControls.parse(node(ApplicationActions.FINISH_ACTIVITY, "packageName" to "a.b", "activityClass" to ".Main"))
    }
    @Test fun actionTargetsCanMixExplicitPackagesAndStableApplicationSetIds() {
        val mixed=node(ApplicationActions.FORCE_STOP,"packages" to "a.one","applicationSetIds" to "work\nwork_2")
        val plan=ApplicationActions.parse(mixed)
        assertEquals("a.one",plan.text("packages"))
        assertEquals(listOf("work","work_2"),ApplicationActions.setIds(plan.text("applicationSetIds")))
        assertThrows(IllegalArgumentException::class.java) { ApplicationActions.parse(node(ApplicationActions.FORCE_STOP,"packages" to "","applicationSetIds" to "")) }
        assertThrows(IllegalArgumentException::class.java) { ApplicationActions.setIds((1..129).joinToString("\n") { "set_$it" }) }
    }
    @Test fun defaultsAndDynamicReferencesShareValidation() {
        val delay = SystemControls.parse(node(ApplicationActions.DELAY))
        assertEquals("1", delay.text("duration")); assertEquals("SECONDS", delay.text("unit")); assertEquals("NORMAL", delay.text("mode"))
        val background = SystemControls.parse(node(ApplicationActions.CLEAR_BACKGROUND))
        listOf("keepAudio", "keepCalls", "keepForegroundServices").forEach { assertEquals("YES", background.text(it)) }
        val source = object : InputReferences.Source {
            override fun names(kind: InputReferences.Kind) = if(kind == InputReferences.Kind.CONTEXT) setOf("apps", "seconds") else emptySet()
            override fun get(kind: InputReferences.Kind, name: String): InputReferences.Value? = if(kind != InputReferences.Kind.CONTEXT) null
                else when(name) { "apps" -> InputReferences.Value(listOf("a.b", "c.d")); "seconds" -> InputReferences.Value(2); else -> null }
        }
        val pending = node(ApplicationActions.CLEAR_CACHE, "packages" to "{apps}")
        SystemControls.parse(pending, deferred = true)
        assertEquals("a.b\nc.d", SystemControls.resolve(pending, source).text("packages"))
        assertEquals("2", SystemControls.resolve(node(ApplicationActions.DELAY, "duration" to "{seconds}"), source).text("duration"))
        assertThrows(IllegalArgumentException::class.java) { SystemControls.resolve(node(ApplicationActions.DELAY, "duration" to "{missing}"), source) }
    }
    @Test fun allEightProvidersKeepWireAndNestedRuntimeRequirements() {
        assertEquals(8, ApplicationActions.providers.size)
        ApplicationActions.definitions.forEach { definition ->
            CapabilityRules.validate(definition)
            assertTrue(definition.script!!.provider in SystemControls.actions)
            val node = definition.script!!
            assertEquals(ApplicationActions.MIN_RUNTIME_VERSION, TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook = null, actions = listOf(node)))) { definition })
            assertEquals("Map", NodeContextRegistry.fields(NodeFragment(CapabilityKind.ACTION, node = node)).single().type)
        }
    }
}
