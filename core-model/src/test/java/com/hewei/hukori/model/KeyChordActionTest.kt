package com.hewei.hukori.model

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class KeyChordActionTest {
    private fun node(spec: KeyChordActionSpec = KeyChordActionSpec()) = ScriptNode(provider = KeyChordAction.PROVIDER, configuration = KeyChordAction.configuration(spec))
    @Test fun defaultAndWireKeepOrderedKeysAndTextReferences() {
        val spec = KeyChordActionSpec()
        assertEquals(listOf(113, 31), spec.members.map { it.button.code })
        assertEquals("50", spec.holdMs); assertEquals("0", spec.displayId)
        KeyChordAction.validate(spec)
        val roundtrip = Wire.json.decodeFromString<ScriptNode>(Wire.json.encodeToString(node(spec)))
        assertEquals(spec, KeyChordAction.parse(roundtrip))
        val references = spec.copy(holdMs = "{duration}", displayId = "{screen}")
        KeyChordAction.validate(references, deferred = true)
        val source = object : InputReferences.Source {
            override fun names(kind: InputReferences.Kind) = listOf("duration", "screen")
            override fun get(kind: InputReferences.Kind, name: String) = InputReferences.Value(if(name == "duration") 20 else 2)
        }
        assertEquals(spec.copy(holdMs = "20", displayId = "2"), KeyChordAction.resolve(references, source))
    }
    @Test fun invalidKeysAndTimingsDoNotReachTheInputService() {
        val s = KeyChordActionSpec()
        val invalid = listOf(s.copy(members = emptyList()), s.copy(holdMs = "-1"), s.copy(holdMs = "60001"),
            s.copy(displayId = "-1"), s.copy(holdMs = "1.5"), s.copy(version = 2),
            s.copy(members = s.members + s.members.first()),
            s.copy(members = listOf(s.members.first().copy(button = KeyButton(code = 0)))),
            s.copy(members = listOf(s.members.first().copy(button = KeyButton(kind = KeyInputKind.MOUSE, code = 1)))))
        invalid.forEach { assertTrue(it.toString(), runCatching { KeyChordAction.validate(it) }.isFailure) }
        KeyChordAction.validateStructure(s.copy(members = emptyList())) // child collection need not complete the parent
        KeyChordAction.validate(s.copy(holdMs = "0")); KeyChordAction.validate(s.copy(holdMs = "60000"))
    }
    @Test fun nativeBuiltinAndResolvedCustomInstancesHaveTheSameContract() {
        val spec = KeyChordActionSpec(holdMs = "12")
        val component = ScriptNode(component = CapabilityRef(KeyChordAction.definition.id, 1, KeyChordAction.configuration(spec)))
        assertEquals(KeyChordAction.PROVIDER, KeyChordAction.providerOf(component)); assertEquals(spec, KeyChordAction.parse(component))
        val resolved = node().copy(component = CapabilityRef("custom.chord", 1, KeyChordAction.configuration(spec)),
            boundParameters = KeyChordAction.configuration(spec.copy(holdMs = "34")))
        assertEquals(KeyChordAction.PROVIDER, KeyChordAction.providerOf(resolved))
        assertEquals("34", KeyChordAction.parse(resolved).holdMs)
        assertEquals("56", KeyChordAction.parse(KeyChordAction.withSpec(resolved, spec.copy(holdMs = "56"))).holdMs)
        val rule = RuleDefinition(hook = null, automatic = false, actions = listOf(component))
        val bound = CapabilityRules.resolve(rule) { KeyChordAction.definition }
        assertEquals(spec, KeyChordAction.parse(bound.actions.single()))
        assertEquals(KeyChordAction.MIN_RUNTIME_VERSION, TriggerRuntimeRequirements.minimum(listOf(rule)) { KeyChordAction.definition })
    }
    @Test fun collectionCopiesHaveNewStableIdentitiesAndDoNotMutateOriginal() {
        val original = node()
        assertEquals(EditorCollections.Type.KEY_MEMBER, EditorCollections.type(original, "members"))
        val copy = NodeTree.newInstance(original)
        assertNotEquals(original.id, copy.id)
        assertTrue(KeyChordAction.parse(original).members.map { it.id }.intersect(KeyChordAction.parse(copy).members.map { it.id }.toSet()).isEmpty())
        assertEquals(KeyChordAction.parse(original).members.map { it.button }, KeyChordAction.parse(copy).members.map { it.button })
        val cleared = EditorCollections.set(original, "members", emptyList())
        EditorCollections.validateDraft(cleared, "members")
        assertTrue(runCatching { KeyChordAction.validate(KeyChordAction.parse(cleared)) }.isFailure)
        assertEquals(2, KeyChordAction.parse(original).members.size)
    }
    @Test fun actionCannotBeAConditionAndPayloadIsBounded() {
        assertTrue(runCatching { NodeTree.validateKind(node(), CapabilityKind.CONDITION) }.isFailure)
        assertTrue(runCatching { KeyChordAction.parse(node().copy(configuration = mapOf("keyChord" to JsonPrimitive("x".repeat(8193))))) }.isFailure)
        assertTrue(BuiltinCapabilities.definitions.any { it.id == KeyChordAction.definition.id })
    }
}
