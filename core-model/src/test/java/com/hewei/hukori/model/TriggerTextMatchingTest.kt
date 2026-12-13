package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class TriggerTextMatchingTest {
    @Test fun blankMeansUnrestrictedEvenForMissingOrTruncatedContent() {
        assertTrue(TriggerTextMatching.matches(TextMatchSpec(listOf("", "  ")), emptyList(), true))
        assertFalse(TriggerTextMatching.matches(TextMatchSpec(listOf("a")), emptyList()))
        assertFalse(TriggerTextMatching.matches(TextMatchSpec(listOf("a")), listOf("a"), true))
    }
    @Test fun batchAnyAllAndRegularExpressionScopes() {
        val batch = TextMatchSpec(listOf("hello", "world"))
        assertTrue(TriggerTextMatching.matches(batch, listOf("hello!")))
        assertFalse(TriggerTextMatching.matches(batch.copy(combination=MatchCombination.ALL), listOf("hello!")))
        assertTrue(TriggerTextMatching.matches(batch.copy(combination=MatchCombination.ALL), listOf("hello!", "world!")))
        assertTrue(TriggerTextMatching.matches(TextMatchSpec(listOf("\\d+"), TextMatchMode.REGEX_CONTAINS), listOf("A12B")))
        assertFalse(TriggerTextMatching.matches(TextMatchSpec(listOf("\\d+"), TextMatchMode.REGEX_FULL), listOf("A12B")))
    }
    @Test fun legacyNotificationFiltersKeepIndependentDefaultsAndMigrationClearsOnlyOneField() {
        val old=TriggerSpec(ApplicationTriggers.NOTIFICATION,configuration=mapOf("title" to JsonPrimitive("abc"),"text" to JsonPrimitive("def"),"textMode" to JsonPrimitive("REGEX")))
        assertEquals(TextMatchMode.REGEX_CONTAINS, TriggerTextMatching.effective(old,"title").mode)
        val changed=TriggerTextMatching.withMatch(old,"title",TextMatchSpec(listOf("abc"),TextMatchMode.EXACT))
        assertFalse("title" in changed.configuration)
        assertEquals(JsonPrimitive("def"),changed.configuration["text"])
        assertEquals(changed,Wire.json.decodeFromString<TriggerSpec>(Wire.json.encodeToString(TriggerSpec.serializer(),changed)))
    }
    @Test fun clipboardMatchesAllCapturedItemsButNotAnOldValueOrEmptyClear() {
        val spec=TriggerSpec(DeviceTriggers.CLIPBOARD,textMatchers=mapOf("text" to TextMatchSpec(listOf("one","two"),combination=MatchCombination.ALL)))
        fun event(vararg texts:String)=TriggerEvent(provider=spec.provider,userId=0,values=mapOf("oldText" to JsonPrimitive("one two"),"items" to JsonArray(texts.map{JsonObject(mapOf("text" to JsonPrimitive(it)))})))
        assertTrue(TriggerTextMatching.matches(spec,event("one","two")))
        assertFalse(TriggerTextMatching.matches(spec,event()))
    }
    @Test fun malformedRegexAndUnknownFieldsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { CapabilityRules.validateTrigger(TriggerSpec(DeviceTriggers.CLIPBOARD,textMatchers=mapOf("text" to TextMatchSpec(listOf("["),TextMatchMode.REGEX_FULL)))) }
        assertThrows(IllegalArgumentException::class.java) { CapabilityRules.validateTrigger(TriggerSpec(DeviceTriggers.BOOT,textMatchers=mapOf("text" to TextMatchSpec()))) }
    }
    @Test fun everyBuiltinHasAnOutputContractAndKeysAreUnique() {
        // AppInfo is already counted in SystemControls.providers; only KeyChord adds one fixed entry.
        assertEquals(84+1+ScreenToolActions.providers.size+ShortcutCapabilities.providers.size+ApplicationSetCapabilities.providers.size+FileMediaTriggers.ids.size+HukoriNetworkActions.providers.size+ExternalTriggers.ids.size+TelephonyTriggers.ids.size+KeyTriggers.ids.size+InputActions.providers.size+GestureCapabilities.providers.size+SystemControls.providers.size+ConnectivityCapabilities.providers.size+DictionaryCapabilities.providers.size+DialogCapabilities.providers.size+FlowCapabilities.providers.size+ExecutionDomains.providers.size+ControlCapabilities.providers.size+WallpaperAction.definitions.size,BuiltinCapabilities.definitions.size)
        val fourActions = ScreenToolActions.providers + KeyChordAction.PROVIDER + AppInfoAction.PROVIDER
        fourActions.forEach { provider ->
            assertEquals("Native action must be registered exactly once: $provider", 1,
                BuiltinCapabilities.definitions.count { it.script?.provider == provider })
        }
        BuiltinCapabilities.definitions.forEach { d ->
            val fragment=if(d.kind==CapabilityKind.TRIGGER) NodeFragment(d.kind,trigger=TriggerInstance(spec=requireNotNull(d.trigger))) else NodeFragment(d.kind,node=requireNotNull(d.script))
            val fields=NodeContextRegistry.fields(fragment)
            assertTrue(d.name,fields.isNotEmpty())
            assertEquals(d.name,fields.size,fields.map {it.key}.distinct().size)
        }
    }
    @Test fun peripheralFiltersUseOnlyTheCapturedDeviceFields() {
        val usb=TriggerSpec(DeviceTriggers.USB,textMatchers=mapOf("manufacturerName" to TextMatchSpec(listOf("Acme"),TextMatchMode.EXACT),"vendorId" to TextMatchSpec(listOf("1234"),TextMatchMode.EXACT)))
        CapabilityRules.validateTrigger(usb)
        assertTrue(TriggerTextMatching.matches(usb,TriggerEvent(provider=usb.provider,userId=0,values=mapOf("manufacturerName" to JsonPrimitive("Acme"),"vendorId" to JsonPrimitive(1234)))))
        assertFalse(TriggerTextMatching.matches(usb,TriggerEvent(provider=usb.provider,userId=0)))
        val headset=TriggerSpec(ScreenTriggers.HEADSET,textMatchers=mapOf("address" to TextMatchSpec(listOf("aa-bb-cc-dd-ee-ff"),TextMatchMode.EXACT)))
        CapabilityRules.validateTrigger(headset)
        assertTrue(TriggerTextMatching.matches(headset,TriggerEvent(provider=headset.provider,userId=0,values=mapOf("address" to JsonPrimitive("AA:BB:CC:DD:EE:FF")))))
    }
    @Test fun variableOutputsFollowRuntimeContractsAndCustomKeys() {
        val expected=mapOf("create" to "Boolean", "set" to "Boolean", "update" to "Boolean", "clear" to "Boolean", "delete" to "Boolean", "compare" to "Boolean", "read" to "Object", "names" to "List<String>", "describe" to "Map")
        (VariableCapabilities.providers-DictionaryCapabilities.providers).forEach { provider ->
            val kind=if(provider in VariableCapabilities.conditions)CapabilityKind.CONDITION else CapabilityKind.ACTION
            val fields=NodeContextRegistry.fields(NodeFragment(kind,node=ScriptNode(provider=provider,outputKey="ownedResult")))
            assertEquals(provider,1,fields.size)
            assertEquals("{ownedResult}",fields.single().expression)
            assertEquals(provider,expected.getValue(provider.substringAfterLast('.')),fields.single().type)
            assertEquals(provider,provider.endsWith(".read") || provider.endsWith(".describe"),fields.single().nullable)
        }
    }
    @Test fun variableFormsRejectInvalidNamesAndInitialValuesWithoutRejectingLegacyData() {
        assertThrows(IllegalArgumentException::class.java) { VariableCapabilities.validateConfiguration(ScriptNode(provider="variable.global.read")) }
        val create=ScriptNode(provider="variable.command.create",configuration=mapOf("name" to JsonPrimitive("list"),"type" to JsonPrimitive("Int List"),"hasValue" to JsonPrimitive(true),"value" to JsonPrimitive("[1,2]")))
        VariableCapabilities.validateConfiguration(create)
        VariableCapabilities.validateConfiguration(create.copy(configuration=create.configuration+mapOf("type" to JsonPrimitive("Int"),"value" to JsonPrimitive(42))))
        assertThrows(IllegalArgumentException::class.java) { VariableCapabilities.validateConfiguration(create.copy(configuration=create.configuration+("value" to JsonPrimitive("bad")))) }
        val imported=ShortXVariableImport.node(buildJsonObject { put("@type","WriteLocalVar");put("varName","owned");put("valueAsString","1") },false)
        VariableCapabilities.validateConfiguration(imported)
        assertEquals("修改局部变量",NodeFragment(CapabilityKind.ACTION,node=imported).title)
        assertThrows(IllegalArgumentException::class.java) { VariableCapabilities.validateConfiguration(imported.copy(configuration=imported.configuration+("legacyOp" to JsonPrimitive(16)))) }
    }
    @Test fun legacyEmptyValueAndActivityShortNamesRemainEquivalent() {
        val setting=TriggerSpec(Providers.SETTING,setting=SettingSpec(key="example",matchOld=true,oldValue=""))
        val match=TriggerTextMatching.effective(setting,"oldValue")
        assertTrue(TriggerTextMatching.matches(match,listOf("")))
        assertFalse(TriggerTextMatching.matches(match,listOf("not empty")))
        val activity=TriggerSpec(ApplicationTriggers.ACTIVITY,textMatchers=mapOf("componentName" to TextMatchSpec(listOf("com.example/.Main"),TextMatchMode.EXACT)))
        val event=TriggerEvent(provider=activity.provider,userId=0,values=mapOf("componentName" to JsonPrimitive("com.example/com.example.Main")))
        assertTrue(TriggerTextMatching.prepare(activity)(event))
    }
    @Test fun matcherParametersBindBeforeCompilationAndSerialization() {
        val template=TriggerSpec(DeviceTriggers.CLIPBOARD,textMatchers=mapOf("text" to TextMatchSpec(listOf("{{pattern}}"),TextMatchMode.REGEX_FULL)))
        CapabilityRules.validateTrigger(template,template=true)
        val bound=CapabilityRules.bind(template,mapOf("pattern" to JsonPrimitive("[0-9]+")))
        assertTrue(TriggerTextMatching.matches(bound,TriggerEvent(provider=bound.provider,userId=0,values=mapOf("text" to JsonPrimitive("123")))))
        assertEquals(TriggerTextMatching.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook=null,triggers=listOf(TriggerInstance(spec=bound))))){error("direct")})
    }

}
