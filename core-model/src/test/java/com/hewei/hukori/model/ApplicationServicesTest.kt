package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ApplicationServicesTest {
    private fun node(id: String, vararg values: Pair<String, String>) = ScriptNode(provider = id, configuration = values.associate { it.first to JsonPrimitive(it.second) })
    @Test fun allThirteenHaveCorrectKindAndVersionAndIntentPages() {
        assertEquals(13, ApplicationServices.definitions.size)
        assertEquals(9, ApplicationServices.actions.size)
        assertEquals(4, ApplicationServices.conditions.size)
        ApplicationServices.definitions.forEach {
            assertTrue(it.script!!.provider in SystemControls.providers)
            assertEquals(it.kind == CapabilityKind.CONDITION, it.script!!.provider in SystemControls.conditions)
            CapabilityRules.validate(it)
            ApplicationServices.parse(it.script!!, template = true)
        }
        assertEquals(setOf(ApplicationServices.START_ACTIVITY, ApplicationServices.START_SERVICE), ApplicationServices.pages)
    }
    @Test fun componentsNormalizeRelativeNamesAndRejectAmbiguousTargets() {
        assertEquals(ApplicationComponent("com.test.app", "com.test.app.Screen"), ApplicationServices.component("com.test.app/.Screen"))
        assertEquals("com.test.app/com.other.Screen", ApplicationServices.component("com.test.app/com.other.Screen").flattened)
        listOf("", "com.test.app", "com.test.app/", "a/.Main/other").forEach { assertThrows(IllegalArgumentException::class.java) { ApplicationServices.component(it) } }
    }
    @Test fun intentSupportsAllTwelveTypedExtrasAndIntegerLimits() {
        val cases = listOf(
            IntentExtraType.STRING to "abc", IntentExtraType.BOOLEAN to "false", IntentExtraType.INT to Int.MIN_VALUE.toString(),
            IntentExtraType.LONG to Long.MAX_VALUE.toString(), IntentExtraType.FLOAT to "1.25", IntentExtraType.DOUBLE to "-2.5",
            IntentExtraType.STRING_ARRAY to "[\"a\",\"b\"]", IntentExtraType.BOOLEAN_ARRAY to "[true,false]", IntentExtraType.INT_ARRAY to "[1,-2]",
            IntentExtraType.LONG_ARRAY to "[9223372036854775807]", IntentExtraType.FLOAT_ARRAY to "[1.5]", IntentExtraType.DOUBLE_ARRAY to "[2.5]"
        )
        cases.forEach { (type, text) -> assertNotNull(ApplicationServices.extraValue(IntentExtra(key="key",type=type,value=text))) }
        assertEquals(Long.MAX_VALUE, ApplicationServices.extraValue(IntentExtra(type=IntentExtraType.LONG,value=Long.MAX_VALUE.toString())))
        assertArrayEquals(intArrayOf(1,-2), ApplicationServices.extraValue(IntentExtra(type=IntentExtraType.INT_ARRAY,value="[1,-2]")) as IntArray)
        for((type,text) in listOf(IntentExtraType.INT to "2147483648",IntentExtraType.FLOAT to "Infinity",IntentExtraType.DOUBLE to "NaN",IntentExtraType.BOOLEAN to "1",IntentExtraType.INT_ARRAY to "[null]"))
            assertThrows(Exception::class.java) { ApplicationServices.extraValue(IntentExtra(type=type,value=text)) }
        assertEquals(-1, ApplicationServices.flags("0xffffffff"))
        assertThrows(IllegalArgumentException::class.java) { ApplicationServices.flags("0x100000000") }
    }
    @Test fun arraysKeepReferenceTypesAndNeverExpandInsertedStringsAgain() {
        val extra=IntentExtra(type=IntentExtraType.LONG_ARRAY,value="{items}")
        assertArrayEquals(longArrayOf(Long.MAX_VALUE),ApplicationServices.extraValue(extra) { listOf(Long.MAX_VALUE) } as LongArray)
        assertEquals("{next}",ApplicationServices.extraValue(IntentExtra(value="{first}")) { "{next}" })
        assertThrows(IllegalArgumentException::class.java) { ApplicationServices.extraValue(extra) { List(1025) { 1L } } }
    }
    @Test fun extrasCollectionUsesStableIdsAndIndependentCopies() {
        val initial = node(ApplicationServices.START_ACTIVITY,"component" to "com.test.app/.Screen")
        val extra = IntentExtra(id="stable",key="count",type=IntentExtraType.INT,value="12",editor=EditorMetadata(name="计数"))
        val with = ApplicationServices.withExtras(initial,IntentExtras(listOf(extra)))
        assertEquals("stable",EditorCollections.entries(with,"extras").single().id)
        val copy = EditorCollections.copyEntry(with,"extras","stable")
        val entries = ApplicationServices.extras(copy).extras
        assertEquals(2,entries.size); assertNotEquals(entries[0].id,entries[1].id); assertNotEquals(entries[0].key,entries[1].key)
        assertEquals("12",entries[1].value)
        assertEquals(1,ApplicationServices.extras(with).extras.size)
        assertNotEquals("stable",ApplicationServices.extras(NodeTree.newInstance(with)).extras.single().id)
        EditorCollections.validateDraft(copy,"extras")
        val incomplete=ApplicationServices.withExtras(node(ApplicationServices.START_SERVICE),IntentExtras(listOf(extra)))
        EditorCollections.validateDraft(incomplete,"extras") // Child draft can save before parent component is filled.
        assertThrows(IllegalArgumentException::class.java) { ApplicationServices.parse(incomplete) }
    }
    @Test fun strictTargetsMemoryAndDuplicateExtrasRejectBeforeSubmission() {
        assertThrows(IllegalArgumentException::class.java) { ApplicationServices.parse(node(ApplicationServices.SIM,"target" to "-1")) }
        assertThrows(IllegalArgumentException::class.java) { ApplicationServices.parse(node(ApplicationServices.KILL,"processes" to "com.test.*")) }
        assertEquals(0,ApplicationServices.memoryBytes("1.5","MIB").compareTo(java.math.BigDecimal(1572864)))
        assertThrows(IllegalArgumentException::class.java) { ApplicationServices.memoryBytes("NaN","GIB") }
        assertThrows(IllegalArgumentException::class.java) { ApplicationServices.validateExtras(IntentExtras(listOf(IntentExtra(key="same"),IntentExtra(key="same")))) }
        assertThrows(IllegalArgumentException::class.java) { ApplicationServices.parse(node(ApplicationServices.START_SERVICE,"action" to "a.b.ACTION")) }
    }
    @Test fun encodedExtrasPassComponentContractAndExpandedPayloadHasOneBudget() {
        val def = ApplicationServices.definitions.single { it.script!!.provider == ApplicationServices.START_ACTIVITY }
        val source = object : InputReferences.Source {
            override fun names(kind: InputReferences.Kind) = listOf("values", "literal")
            override fun get(kind: InputReferences.Kind, name: String) = when(name) {
                "values" -> InputReferences.Value(List(40) { "x".repeat(1000) })
                "literal" -> InputReferences.Value("{unresolved}")
                else -> null
            }
        }
        val initial = node(ApplicationServices.START_ACTIVITY, "action" to "test.ACTION")
        val stored = ApplicationServices.withExtras(initial, IntentExtras(listOf(IntentExtra(key="key", value="{literal}"))))
        CapabilityRules.arguments(def, stored.configuration)
        val resolved = ApplicationServices.resolve(stored, source).content as ApplicationIntent
        assertEquals("{unresolved}", resolved.extras["key"])
        val tooLarge = ApplicationServices.withExtras(initial, IntentExtras(listOf(IntentExtra(key="key", type=IntentExtraType.STRING_ARRAY, value="{values}"))))
        assertThrows(IllegalArgumentException::class.java) { ApplicationServices.resolve(tooLarge, source) }
        assertThrows(IllegalArgumentException::class.java) { ApplicationServices.extraValue(IntentExtra()) { "x".repeat(16385) } }
        assertEquals(stored, Wire.json.decodeFromString(ScriptNode.serializer(), Wire.json.encodeToString(ScriptNode.serializer(), stored)))
    }
    @Test fun copiedExtrasRemapStableEditorPathsWithoutChangingValues() {
        val node = ApplicationServices.withExtras(node(ApplicationServices.START_ACTIVITY, "action" to "test.ACTION"), IntentExtras(listOf(IntentExtra(id="old", key="name", value="value"))))
            .copy(editor=EditorMetadata(collections=mapOf("extras" to "参数", "extras/old" to "名称")))
        val copy = NodeTree.newInstance(node)
        val extra = ApplicationServices.extras(copy).extras.single()
        assertNotEquals("old", extra.id)
        assertEquals("value", extra.value)
        assertEquals("名称", copy.editor.collections["extras/${extra.id}"])
        assertFalse("extras/old" in copy.editor.collections)
    }

    @Test fun resolvedParametersOverrideRawComponentArgumentsAndExtraEditsClearOldBinding() {
        val provider = ApplicationServices.START_ACTIVITY
        val definition = ApplicationServices.definitions.single { it.script!!.provider == provider }
        val input = ScriptNode(component=CapabilityRef(definition.id, definition.version, mapOf("action" to JsonPrimitive("raw.ACTION"))))
        val resolved = CapabilityRules.resolve(RuleDefinition(hook=null, actions=listOf(input))) { definition }.actions.single()
        val bound = resolved.copy(boundParameters=resolved.boundParameters + ("action" to JsonPrimitive("bound.ACTION")))
        assertEquals("bound.ACTION", ApplicationServices.parse(bound).text("action"))
        val extra = IntentExtra(key="name", value="new")
        val edited = ApplicationServices.withExtras(bound, IntentExtras(listOf(extra)))
        assertEquals(listOf(extra), ApplicationServices.extras(edited).extras)
        assertFalse("spec" in edited.boundParameters)
    }

    @Test fun copiedFlowKeepsIntentAndWaitCollectionsIndependent() {
        val intent=ApplicationServices.withExtras(node(ApplicationServices.START_SERVICE,"component" to "com.test.app/.Worker"),
            IntentExtras(listOf(IntentExtra(id="extra",key="count",type=IntentExtraType.INT,value="4"))))
        val wait=ControlCapabilities.withWait(ScriptNode(provider=ControlCapabilities.WAIT),WaitUntilSpec(
            condition=FlowCondition(id="group",node=ScriptNode(provider=ControlCapabilities.RULE_ENABLED,
                configuration=mapOf("ruleId" to JsonPrimitive("target"),"state" to JsonPrimitive("ON"))))))
        val branch=FlowBranch(condition=FlowCondition(node=ScriptNode(language=Language.MVEL,source="true")),block=FlowBlock(listOf(intent,wait)))
        val original=ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=listOf(branch))))
        val copy=NodeTree.newInstance(original)
        val copiedActions=FlowCapabilities.parse(copy).branches.single().block.actions
        assertNotEquals(intent.id,copiedActions[0].id)
        assertNotEquals("extra",ApplicationServices.extras(copiedActions[0]).extras.single().id)
        assertEquals("4",ApplicationServices.extras(copiedActions[0]).extras.single().value)
        assertNotEquals("group",ControlCapabilities.parseWait(copiedActions[1]).condition.id)
        assertNotEquals(wait.id,copiedActions[1].id)
        assertEquals("extra",ApplicationServices.extras(intent).extras.single().id)
        assertEquals("group",ControlCapabilities.parseWait(wait).condition.id)
        assertEquals(ApplicationServices.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook=null,actions=listOf(copy)))) { error("No component expected") })
    }

    @Test fun scopedComponentsAndProcessesPreserveIdentityAndRequireTheDirectoryProtocol() {
        val profile = ApplicationProfileKey("a".repeat(32), 42)
        val component = ApplicationServices.component(profile.qualify("com.test.app/.Screen"))
        assertEquals("com.test.app/com.test.app.Screen", component.flattened)
        assertEquals(profile, component.profile)
        assertEquals(profile.qualify(component.flattened), component.reference)
        assertEquals(ApplicationReference("com.test.app:remote", profile), ApplicationReference.process(profile.qualify("com.test.app:remote")))
        assertNull(ApplicationReference.process("x".repeat(256)))
        assertNull(ApplicationReference.process(profile.qualify("com.test.app/bad")))
        assertThrows(IllegalArgumentException::class.java) { ApplicationServices.component("com.test.app/.Screen@invalid") }
        assertThrows(IllegalArgumentException::class.java) { ApplicationServices.component("com.test.app/.Screen@${profile.encoded}@${profile.encoded}") }
        val inputs = listOf(
            node(ApplicationServices.START_ACTIVITY, "component" to component.reference),
            node(ApplicationServices.START_SERVICE, "component" to component.reference),
            node(ApplicationServices.STOP_SERVICE, "components" to component.reference),
            node(ApplicationServices.SERVICE_RUNNING, "components" to component.reference),
            node(ApplicationServices.ACTIVITY_VISIBLE, "components" to component.reference),
            node(ApplicationServices.KILL, "processes" to profile.qualify("com.test.app:remote")),
            node(ApplicationActions.FINISH_ACTIVITY, "packageName" to profile.qualify("com.test.app"), "activityClass" to ".Screen"),
        )
        inputs.forEach { input ->
            SystemControls.parse(input)
            val rule = RuleDefinition(hook = null, actions = listOf(input))
            assertEquals(input.provider, ApplicationSetCapabilities.PROFILE_RUNTIME_VERSION,
                TriggerRuntimeRequirements.minimum(listOf(rule)) { error("No custom component") })
        }
    }

}
