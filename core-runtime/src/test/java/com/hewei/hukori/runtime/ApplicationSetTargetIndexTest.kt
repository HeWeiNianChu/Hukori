package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ApplicationSetTargetIndexTest {
    private fun settings(vararg packages: String) = ApplicationSetCapabilities.create(ApplicationSetsSettings(), "Work", packages.toList(), "work")
    private fun spec(provider: String = ApplicationTriggers.PROCESS, ids: List<String> = listOf("work")) = TriggerSpec(provider = provider,
        configuration = mapOf("apps" to JsonArray(listOf(JsonPrimitive("explicit.app"))),
            ApplicationTargetSelection.SET_IDS to JsonArray(ids.map(::JsonPrimitive))))
    @Test fun selectionUnionUsesLatestIndexAndMissingReferenceNeverMeansAll() {
        val selected = ApplicationTargetSelection.from(spec())
        val before = ApplicationSetTargetIndex(10, settings("old.app"))
        assertTrue(before.matches(selected, 10, listOf("explicit.app")))
        assertTrue(before.matches(selected, 10, listOf("old.app")))
        assertFalse(before.matches(selected, 11, listOf("old.app")))
        val after = ApplicationSetTargetIndex(10, settings("new.app"))
        assertFalse(after.matches(selected, 10, listOf("old.app")))
        assertTrue(after.matches(selected, 10, listOf("new.app")))
        assertTrue(before.matches(selected, 10, listOf("old.app")))
        assertFalse(ApplicationSetTargetIndex(10, ApplicationSetsSettings()).matches(selected, 10, listOf("explicit.app")))
        assertFalse(after.matches(ApplicationTargetSelection.from(spec(ids = listOf("work", "deleted"))), 10, listOf("new.app")))
    }
    @Test fun routerAppliesSetChangesWithoutReplacingTriggerSubscriptions() {
        val router = TriggerRouter()
        val rule = RuleDefinition(id = "rule", enabled = true, hook = null, triggers = listOf(TriggerInstance(id = "trigger", spec = spec())))
        router.replace(listOf(rule), 1)
        val view = router.plan
        fun event(pkg: String) = TriggerEvent(provider = ApplicationTriggers.PROCESS, userId = 10,
            values = mapOf("event" to JsonPrimitive("STARTED"), "packageName" to JsonPrimitive(pkg)))
        assertTrue(router.candidates(event("old.app")).isEmpty())
        router.updateApplicationSets(ApplicationSetTargetIndex(10, settings("old.app")))
        assertEquals(1, router.candidates(event("old.app")).size)
        router.updateApplicationSets(ApplicationSetTargetIndex(10, settings("new.app")))
        assertTrue(router.candidates(event("old.app")).isEmpty())
        assertEquals(1, router.candidates(event("new.app")).size)
        assertSame(view, router.plan)
    }
    @Test fun builtinCoverageWaitsForTheRelevantDirectoryAndScreenshotUsesTheSameUnion() {
        val apps = listOf(InstalledApplication("modern.module", "Modern", false, true, 10))
        val selected = ApplicationTargetSelection.from(spec(ScreenshotTriggers.ID, listOf("xposed")))
        assertFalse(ApplicationSetTargetIndex(10, settings(), apps, false).matches(selected, 10, listOf("modern.module")))
        val index = ApplicationSetTargetIndex(10, settings(), apps, true)
        val event = TriggerEvent(provider = ScreenshotTriggers.ID, userId = 10, values = mapOf("stage" to JsonPrimitive("SAVED"), "packageName" to JsonPrimitive("modern.module")))
        assertFalse(ScreenshotTriggers.matches(spec(ScreenshotTriggers.ID, listOf("xposed")), event))
        assertTrue(ScreenshotTriggers.matches(spec(ScreenshotTriggers.ID, listOf("xposed")), event,
            index.matches(selected, 10, listOf("modern.module"))))
    }
    @Test fun committedMembersSurviveLateDirectoryPreparationAndDirectoryFailure() {
        val router=TriggerRouter()
        fun rule(id:String,set:String)=RuleDefinition(id=id,enabled=true,hook=null,triggers=listOf(TriggerInstance(spec=spec(ids=listOf(set)))))
        fun event(pkg:String)=TriggerEvent(provider=ApplicationTriggers.PROCESS,userId=10,
            values=mapOf("event" to JsonPrimitive("STARTED"),"packageName" to JsonPrimitive(pkg)))
        router.replace(listOf(rule("custom","work"),rule("preset","all")),1)
        val apps=listOf(InstalledApplication("installed.app","Installed",false,userId=10))
        val preparation=ApplicationSetTargetIndex(10,settings("old.app"),apps,settingsRevision=1)
        router.updateApplicationSets(preparation)
        router.updateApplicationSetSettings(10,settings("new.app"),2)
        router.updateApplicationSets(preparation)
        assertEquals(listOf("custom"),router.candidates(event("new.app")).map { it.rule.id })
        assertTrue(router.candidates(event("old.app")).isEmpty())
        router.invalidateApplicationSetDirectory(10)
        assertEquals(listOf("custom"),router.candidates(event("new.app")).map { it.rule.id })
        assertTrue(router.candidates(event("installed.app")).isEmpty())
        router.updateApplicationSetSettings(10,ApplicationSetsSettings(),3)
        assertTrue(router.candidates(event("explicit.app")).isEmpty())
        router.updateApplicationSetSettings(10,settings("old.app"),1)
        assertTrue(router.candidates(event("old.app")).isEmpty())
    }
    @Test fun resetAndUserSwitchRejectAlreadyStartedPreparations() {
        val router=TriggerRouter()
        val rule=RuleDefinition(enabled=true,hook=null,triggers=listOf(TriggerInstance(spec=spec())))
        router.replace(listOf(rule),1)
        val epoch=router.applicationSetPreparationEpoch()
        router.updateApplicationSets(ApplicationSetTargetIndex.EMPTY)
        router.updateApplicationSetSettings(11,settings("other.app"),1)
        router.updateApplicationSets(ApplicationSetTargetIndex(10,settings("old.app"),settingsRevision=20),epoch)
        val event=TriggerEvent(provider=ApplicationTriggers.PROCESS,userId=11,
            values=mapOf("event" to JsonPrimitive("STARTED"),"packageName" to JsonPrimitive("other.app")))
        assertEquals(1,router.candidates(event).size)
        assertTrue(router.candidates(event.copy(userId=10)).isEmpty())
    }

    @Test fun initialCustomSettingsAndOrdinaryPresetsWorkBeforeModuleReadiness() {
        val router=TriggerRouter()
        fun rule(id:String,set:String)=RuleDefinition(id=id,enabled=true,hook=null,
            triggers=listOf(TriggerInstance(spec=spec(ids=listOf(set)))))
        fun event(pkg:String)=TriggerEvent(provider=ApplicationTriggers.PROCESS,userId=10,
            values=mapOf("event" to JsonPrimitive("STARTED"),"packageName" to JsonPrimitive(pkg)))
        router.replace(listOf(rule("custom","work"),rule("ordinary","all"),rule("module","xposed")),1)
        router.updateApplicationSetSettings(10,settings("custom.app"),1)
        router.invalidateApplicationSetDirectory(10)
        assertEquals(listOf("custom"),router.candidates(event("custom.app")).map { it.rule.id })
        assertTrue(router.candidates(event("ordinary.app")).isEmpty())
        val apps=listOf(InstalledApplication("ordinary.app","Ordinary",false,userId=10))
        router.updateApplicationSets(ApplicationSetTargetIndex(10,settings("custom.app"),apps,false,1))
        assertEquals(listOf("ordinary"),router.candidates(event("ordinary.app")).map { it.rule.id })
        assertEquals(listOf("custom"),router.candidates(event("custom.app")).map { it.rule.id })
    }

    @Test fun everyAffectedTriggerUsesTheSameFreshFailClosedUnion() {
        for(provider in ApplicationTriggers.ids+ScreenshotTriggers.ID) {
            val router=TriggerRouter()
            val specification=spec(provider)
            val rule=RuleDefinition(id="fixture",enabled=true,hook=null,
                triggers=listOf(TriggerInstance(spec=specification)))
            router.replace(listOf(rule),1)
            fun event(pkg:String)=TriggerEvent(provider=provider,userId=10,values=mapOf(
                "event" to JsonPrimitive(ApplicationTriggers.events(provider).keys.firstOrNull() ?: "SAVED"),
                "packageName" to JsonPrimitive(pkg),"operation" to JsonPrimitive("CAMERA"),
                "displayId" to JsonPrimitive(0),"displayScopes" to JsonArray(listOf(JsonPrimitive("MAIN"))),
                "stage" to JsonPrimitive("SAVED")))
            router.updateApplicationSetSettings(10,settings("before.app"),1)
            assertEquals(provider,1,router.candidates(event("before.app")).size)
            assertEquals(provider,1,router.candidates(event("explicit.app")).size)
            router.updateApplicationSetSettings(10,settings("after.app"),2)
            assertTrue(provider,router.candidates(event("before.app")).isEmpty())
            assertEquals(provider,1,router.candidates(event("after.app")).size)
            assertTrue(provider,router.candidates(event("after.app").copy(userId=11)).isEmpty())
            router.updateApplicationSetSettings(10,ApplicationSetsSettings(),3)
            assertTrue(provider,router.candidates(event("explicit.app")).isEmpty())
        }
    }

    @Test fun packageInvalidationRejectsOldPresetBeforeControlRefreshAndCustomMembersRemainUsable() {
        val started=java.util.concurrent.CountDownLatch(1)
        val release=java.util.concurrent.CountDownLatch(1)
        val app=InstalledApplication("installed.app","Installed",false,userId=10)
        val catalog=InstalledApplicationCatalog(object:InstalledApplicationCatalog.Source {
            override fun load()=listOf(InstalledApplicationCatalog.Entry(app,"installed.app"))
            override fun find(packageName:String):InstalledApplicationCatalog.Entry? {
                started.countDown();check(release.await(5,java.util.concurrent.TimeUnit.SECONDS));return null
            }
            override fun modernModule(entry:InstalledApplicationCatalog.Entry)=false
        })
        try {
            val before=catalog.snapshot()
            val index=ApplicationSetTargetIndex(10,settings("custom.app"),before.entries.map{it.application},
                before.modulesReady,1) {catalog.isCurrent(before)}
            val preset=ApplicationTargetSelection.from(spec(ids=listOf("all")))
            val custom=ApplicationTargetSelection.from(spec())
            assertTrue(index.matches(preset,10,listOf("installed.app")))
            catalog.packageChanged("installed.app")
            assertTrue(started.await(5,java.util.concurrent.TimeUnit.SECONDS))
            // No control-queue refresh has run: the existing index must already reject stale presets.
            assertFalse(index.matches(preset,10,listOf("installed.app")))
            assertFalse(index.matches(preset,10,listOf("explicit.app")))
            assertTrue(index.matches(custom,10,listOf("custom.app")))
            release.countDown()
            val after=catalog.snapshot()
            assertFalse(index.matches(preset,10,listOf("installed.app")))
            val refreshed=ApplicationSetTargetIndex(10,settings("custom.app"),after.entries.map{it.application},
                after.modulesReady,2) {catalog.isCurrent(after)}
            assertTrue(refreshed.matches(preset,10,listOf("explicit.app")))
            catalog.close()
            assertFalse(refreshed.matches(preset,10,listOf("explicit.app")))
            assertTrue(refreshed.matches(custom,10,listOf("custom.app")))
        } finally {release.countDown();catalog.close()}
    }

}
