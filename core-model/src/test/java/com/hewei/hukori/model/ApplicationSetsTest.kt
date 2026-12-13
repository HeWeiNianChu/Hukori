package com.hewei.hukori.model

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ApplicationSetsTest {
    @Test fun descriptionSurvivesWireRoundTripAndIndependentConcurrentRename() {
        val baseline = ApplicationSetCapabilities.create(ApplicationSetsSettings(), "Work", listOf("missing.app"), "work", "Original")
        val working = baseline.copy(sets = baseline.sets.map { it.copy(description = "New description") })
        val remote = ApplicationSetCapabilities.rename(baseline, "work", "Office")
        val merged = ApplicationSetCapabilities.mergeDraft(baseline, working, remote)
        assertEquals("Office", merged.find("work")!!.name)
        assertEquals("New description", merged.find("work")!!.description)
        assertEquals(listOf("missing.app"), merged.find("work")!!.packages)
        assertEquals(merged, Wire.json.decodeFromString<ApplicationSetsSettings>(Wire.json.encodeToString(ApplicationSetsSettings.serializer(), merged)))
        val conflict = baseline.copy(sets = baseline.sets.map { it.copy(description = "Remote description") })
        assertThrows(IllegalStateException::class.java) { ApplicationSetCapabilities.mergeDraft(baseline, working, conflict) }
    }

    @Test fun applicationAndScreenshotTriggersRetainSetReferencesAndRequireTheNewRuntime() {
        for (provider in ApplicationTriggers.ids + ScreenshotTriggers.ID) {
            val spec = TriggerSpec(provider = provider, configuration = mapOf(
                "apps" to kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("explicit.app"))),
                ApplicationTargetSelection.SET_IDS to kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("work")))))
            if (provider == ScreenshotTriggers.ID) ScreenshotTriggers.validate(spec) else ApplicationTriggers.validate(spec)
            val rule = RuleDefinition(hook = null, triggers = listOf(TriggerInstance(spec = spec)))
            assertTrue(TriggerRuntimeRequirements.minimum(listOf(rule)) { error("No components") } >= ApplicationSetCapabilities.MIN_RUNTIME_VERSION)
            assertEquals(setOf("work"), ApplicationTargetSelection.from(spec).setIds)
            val duplicate = spec.copy(configuration = spec.configuration + (ApplicationTargetSelection.SET_IDS to
                kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("work"), JsonPrimitive("work")))))
            assertThrows(IllegalArgumentException::class.java) { ApplicationTargetSelection.validate(duplicate) }
        }
    }

    @Test fun nativeSetNodesExposeCapabilityNamesAndDescriptions() {
        for(definition in ApplicationSetCapabilities.definitions) {
            val node=requireNotNull(definition.script)
            val fragment=NodeFragment(definition.kind,node=node)
            assertEquals(definition.name,fragment.title)
            assertEquals(definition.description,fragment.preview)
            assertEquals(definition.name,fragment.copy(node=node.copy(language=Language.MVEL)).title)
        }
        assertEquals(Language.JS.displayName(),NodeFragment(CapabilityKind.ACTION,node=ScriptNode(source="1")).title)
    }

    @Test fun identitiesNamesAndMembersAreValidated() {
        val first=ApplicationSetCapabilities.create(ApplicationSetsSettings()," Work ",listOf("a.one","b.two"),"work")
        assertEquals("Work",first.find("work")!!.name)
        assertThrows(IllegalArgumentException::class.java) { ApplicationSetCapabilities.create(first,"work","".lines(),"other") }
        assertThrows(IllegalArgumentException::class.java) { ApplicationSetCapabilities.create(first,"WORK",id="next") }
        assertThrows(IllegalArgumentException::class.java) { ApplicationSetCapabilities.create(first,"Invalid",listOf("not a package"),"invalid") }
        assertThrows(IllegalArgumentException::class.java) { ApplicationSetCapabilities.create(first,"Builtin",id=ApplicationSetCapabilities.ALL) }
    }

    @Test fun memberChangesAreStableIdempotentAndBuiltinsAreReadOnly() {
        var settings=ApplicationSetCapabilities.create(ApplicationSetsSettings(),"Work",listOf("a.one"),"work")
        val unchanged=settings.find("work")!!
        assertSame(settings,ApplicationSetCapabilities.add(settings,"work",listOf("a.one")))
        assertSame(settings,ApplicationSetCapabilities.remove(settings,"work",setOf("missing.pkg")))
        assertSame(settings,ApplicationSetCapabilities.rename(settings,"work"," Work "))
        assertEquals(unchanged.updatedAt,ApplicationSetCapabilities.add(settings,"work",listOf("a.one")).find("work")!!.updatedAt)
        settings=ApplicationSetCapabilities.add(settings,"work",listOf("a.one","b.two"))
        assertEquals(listOf("a.one","b.two"),settings.find("work")!!.packages)
        settings=ApplicationSetCapabilities.remove(settings,"work",setOf("a.one"))
        assertEquals(listOf("b.two"),settings.find("work")!!.packages)
        assertThrows(IllegalArgumentException::class.java) { ApplicationSetCapabilities.add(settings,ApplicationSetCapabilities.ALL,listOf("c.three")) }
        assertThrows(IllegalStateException::class.java) { ApplicationSetCapabilities.delete(settings,"missing") }
        assertEquals(emptyList<ApplicationSet>(),ApplicationSetCapabilities.delete(settings,"work").sets)
    }

    @Test fun builtinAndCustomMembersResolveAgainstOneInstalledSnapshot() {
        val apps=listOf(
            InstalledApplication("android","Android",true,userId=10),
            InstalledApplication("a.one","One",false,userId=10),
            InstalledApplication("b.two","Two",true,userId=10,isXposedModule=true),
        )
        val settings=ApplicationSetCapabilities.create(ApplicationSetsSettings(),"Work",listOf("b.two","a.one","missing.pkg"),"work")
        assertEquals(listOf("android","a.one","b.two"),ApplicationSetCapabilities.packageNames(settings,ApplicationSetCapabilities.ALL,apps))
        assertEquals(listOf("android","b.two"),ApplicationSetCapabilities.packageNames(settings,ApplicationSetCapabilities.SYSTEM,apps))
        assertEquals(listOf("a.one"),ApplicationSetCapabilities.packageNames(settings,ApplicationSetCapabilities.USER,apps))
        assertEquals(listOf("b.two"),ApplicationSetCapabilities.packageNames(settings,ApplicationSetCapabilities.XPOSED,apps))
        val members=ApplicationSetCapabilities.members(settings,"work",apps)
        assertEquals(listOf("b.two","a.one","missing.pkg"),members.map { it.packageName })
        assertFalse(members.last().isInstalled)
        assertTrue(ApplicationSetCapabilities.contains(settings,"work","missing.pkg",apps))
        assertFalse(ApplicationSetCapabilities.contains(settings,"missing","a.one",apps))
    }

    @Test fun packageDraftAllowsIncompleteNamesButEnforcesBudgets() {
        assertEquals(listOf("com.example", "com."), ApplicationSetCapabilities.parsePackageDraft("com.example\ncom."))
        assertThrows(IllegalArgumentException::class.java) {
            ApplicationSetCapabilities.parsePackageDraft("x".repeat(ApplicationSetCapabilities.MAX_PACKAGE_INPUT_LENGTH + 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ApplicationSetCapabilities.validatePackageDraft(listOf("x".repeat(ApplicationSetCapabilities.MAX_PACKAGE_NAME_LENGTH + 1)))
        }
    }

    @Test fun capabilitiesAreRegisteredAndLoopRequiresOneSequentialBody() {
        val providers=ApplicationSetCapabilities.definitions.mapNotNull { it.script?.provider }.toSet()
        assertEquals(ApplicationSetCapabilities.actions+ApplicationSetCapabilities.conditions,providers)
        assertTrue(BuiltinCapabilities.definitions.map { it.script?.provider }.containsAll(providers))
        val loop=FlowCapabilities.definitions.single { it.script?.provider==FlowCapabilities.APPLICATION_SET }.script!!
        val configured=FlowCapabilities.withSpec(loop,FlowCapabilities.parse(loop).copy(applicationSetId="work"))
        FlowCapabilities.validate(configured)
        for (provider in listOf(FlowCapabilities.IF,FlowCapabilities.SWITCH)) {
            assertThrows(IllegalArgumentException::class.java) { FlowCapabilities.validate(configured.copy(provider=provider)) }
        }
        val spec=FlowCapabilities.parse(configured)
        assertThrows(IllegalArgumentException::class.java) {
            FlowCapabilities.validate(FlowCapabilities.withSpec(configured,spec.copy(branches=listOf(spec.branches.single().copy(
                condition=FlowCondition(node=ScriptNode(source="true")))))))
        }
        assertEquals(FlowCapabilities.APPLICATION_SET,FlowCapabilities.providerOf(loop))
        assertThrows(IllegalArgumentException::class.java) {
            FlowCapabilities.validate(FlowCapabilities.withSpec(loop,FlowSpec(mode=FlowMode.APPLICATION_SET,applicationSetId="work",
                branches=listOf(FlowBranch(id="applications",block=FlowBlock(execution=FlowExecution.PARALLEL))))))
        }
        val newLoop=FlowEditorLists.newEditorScript(FlowCapabilities.definitions.single {it.script?.provider==FlowCapabilities.APPLICATION_SET})
        assertThrows(IllegalArgumentException::class.java) { Wire.validateRule(RuleDefinition(hook=null,actions=listOf(newLoop))) }
        assertEquals(ApplicationSetCapabilities.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook=null,actions=listOf(configured)))) { ApplicationSetCapabilities.definitions.first { it.script?.provider==ApplicationSetCapabilities.CREATE } })
    }

    @Test fun setActionParametersRejectInvalidProviders() {
        val add=ScriptNode(provider=ApplicationSetCapabilities.ADD,configuration=mapOf(
            "setId" to JsonPrimitive("all"),"packageNames" to JsonPrimitive("a.one")))
        assertThrows(IllegalArgumentException::class.java) { ApplicationSetCapabilities.validate(add) }
    }

    @Test fun managementDraftMergePreservesIndependentChangesAndDetectsConflicts() {
        val baseline=ApplicationSetCapabilities.create(ApplicationSetsSettings(),"Work",listOf("a.one"),"work")
        val working=ApplicationSetCapabilities.add(baseline,"work",listOf("b.two"))
        val concurrent=ApplicationSetCapabilities.create(baseline,"Other",id="other")
        val merged=ApplicationSetCapabilities.mergeDraft(baseline,working,concurrent)
        assertEquals(listOf("work","other"),merged.sets.map { it.id })
        assertEquals(listOf("a.one","b.two"),merged.find("work")!!.packages)

        val conflicting=ApplicationSetCapabilities.rename(baseline,"work","Remote")
        val independent=ApplicationSetCapabilities.mergeDraft(baseline,working,conflicting)
        assertEquals("Remote",independent.find("work")!!.name)
        assertEquals(listOf("a.one","b.two"),independent.find("work")!!.packages)
        assertThrows(IllegalStateException::class.java) {
            ApplicationSetCapabilities.mergeDraft(baseline,working,ApplicationSetCapabilities.add(baseline,"work",listOf("c.three")))
        }
        assertEquals(conflicting,ApplicationSetCapabilities.mergeDraft(baseline,conflicting,conflicting))

        val localRename=ApplicationSetCapabilities.rename(baseline,"work","Local")
        val remoteMembers=ApplicationSetCapabilities.add(baseline,"work",listOf("c.three"))
        val combined=ApplicationSetCapabilities.mergeDraft(baseline,localRename,remoteMembers)
        assertEquals("Local",combined.find("work")!!.name)
        assertEquals(listOf("a.one","c.three"),combined.find("work")!!.packages)
    }
    @Test fun applicationSetFeaturesRejectThePreSetRuntimeEvenWhenOtherCapabilitiesAdvanced() {
        val priorMainRuntime=60
        val action=ScriptNode(provider=ApplicationSetCapabilities.CREATE,configuration=mapOf("name" to JsonPrimitive("Work")))
        val target=ScriptNode(provider=ApplicationActions.FORCE_STOP,configuration=mapOf("applicationSetIds" to JsonPrimitive("all")))
        val loop=ScriptNode(provider=FlowCapabilities.APPLICATION_SET,configuration=FlowCapabilities.config(FlowSpec(
            mode=FlowMode.APPLICATION_SET,applicationSetId="all",branches=listOf(FlowBranch(id="applications")))))
        val rules=listOf(action,target,loop).map {RuleDefinition(hook=null,actions=listOf(it))}+
            RuleDefinition(hook=null,triggers=listOf(TriggerInstance(spec=TriggerSpec(provider=ApplicationTriggers.PROCESS,
                configuration=mapOf(ApplicationTargetSelection.SET_IDS to kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("all"))))))))
        rules.forEach {rule->
            assertTrue(TriggerRuntimeRequirements.minimum(listOf(rule)){error("no component")} > priorMainRuntime)
        }
        // A simultaneously integrated feature already shipped protocol 60 without application sets.
        val shortcutOnly=RuleDefinition(hook=null,actions=listOf(requireNotNull(ShortcutCapabilities.definitions.first().script)))
        assertEquals(priorMainRuntime,TriggerRuntimeRequirements.minimum(listOf(shortcutOnly)){error("no component")})
        assertEquals(ApplicationSetCapabilities.MIN_RUNTIME_VERSION,
            TriggerRuntimeRequirements.minimum(rules+shortcutOnly){error("no component")})
    }

    @Test fun catalogueTemplatesAllowMissingInputsButSavedNodesRemainStrict() {
        ApplicationSetCapabilities.definitions.forEach { definition ->
            CapabilityRules.validate(definition)
            val node=requireNotNull(definition.script)
            val rule=RuleDefinition(hook=null,conditions=if(definition.kind==CapabilityKind.CONDITION)listOf(node)else emptyList(),
                actions=if(definition.kind==CapabilityKind.ACTION)listOf(node)else emptyList())
            assertThrows(definition.id,IllegalArgumentException::class.java) {Wire.validateRule(rule)}
            assertThrows(definition.id,IllegalArgumentException::class.java) {ApplicationSetCapabilities.validate(node)}
        }
        val deletion=ApplicationSetCapabilities.definitions.single {it.script?.provider==ApplicationSetCapabilities.DELETE}
        assertThrows(IllegalArgumentException::class.java) {CapabilityRules.validate(deletion.copy(script=deletion.script!!.copy(
            configuration=mapOf("setId" to JsonPrimitive("all")))))}
    }

}
