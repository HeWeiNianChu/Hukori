package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import com.hewei.hukori.model.ApplicationTriggers as A

class ApplicationTriggersTest {
    private fun spec(id:String,vararg fields:Pair<String,JsonElement>)=TriggerSpec(id,configuration=mapOf(*fields))
    private fun array(vararg values:String)=JsonArray(values.map(::JsonPrimitive))
    private fun event(id:String,kind:String,vararg fields:Pair<String,JsonElement>)=TriggerEvent(provider=id,userId=0,values=mapOf("packageName" to JsonPrimitive("test.app"),"event" to JsonPrimitive(kind),*fields))
    @Test fun allProvidersAndEveryEventHaveValidSerializableDefinitions() {
        assertEquals(11,A.definitions.size);assertEquals(A.ids,A.definitions.map {it.trigger!!.provider}.toSet())
        A.definitions.forEach {d -> CapabilityRules.validate(d);assertTrue(d.outputs.isNotBlank());A.events(d.trigger!!.provider).keys.forEach {event ->
            val s=spec(d.trigger.provider,"events" to array(event),"apps" to array("test.app"))
            CapabilityRules.validateTrigger(s);assertEquals(s,Wire.json.decodeFromString<TriggerSpec>(Wire.json.encodeToString(TriggerSpec.serializer(),s)))
            val rule=RuleDefinition(hook=null,triggers=listOf(TriggerInstance(spec=s)))
            val parsed=CommandTransfer.parse(CommandTransfer.export(listOf(rule)))
            assertTrue(parsed.issues.toString(),parsed.canImport)
            assertEquals(s,CommandTransfer.materialize(parsed).rules.single().triggerInstances().single().spec)
        } }
    }
    @Test fun emptyExplicitEventsAndInvalidFiltersAreRejected() {
        listOf(spec(A.PROCESS,"events" to array()),spec(A.PROCESS,"events" to array("CREATED")),spec(A.RUNNING,"apps" to array("bad/pkg")),
            spec(A.PROCESS,"processMode" to JsonPrimitive("REGEX"),"processName" to JsonPrimitive("[")),
            spec(A.NOTIFICATION,"notificationId" to JsonPrimitive("1.5")),spec(A.VISIBILITY,"display" to JsonPrimitive("OTHER")),
            spec(A.TASK,"unrecognized" to JsonPrimitive("x"))).forEach {s -> assertThrows(IllegalArgumentException::class.java){CapabilityRules.validateTrigger(s)} }
    }
    @Test fun wholeValueArrayPlaceholdersBindBeforeMatching() {
        val template=spec(A.PROCESS,"apps" to JsonPrimitive("{{apps}}"),"events" to JsonPrimitive("{{events}}"))
        CapabilityRules.validateTrigger(template,true)
        val bound=CapabilityRules.bind(template,mapOf("apps" to array("test.app"),"events" to array("STARTED")))
        assertTrue(A.matches(bound,event(A.PROCESS,"STARTED")));assertFalse(A.matches(bound,event(A.PROCESS,"STOPPED")))
    }
    @Test fun eventsWithoutAnAppIdentityNeverMatchAnyApp() {
        assertFalse(A.matches(spec(A.AUDIO_FOCUS),event(A.AUDIO_FOCUS,"GAIN","packageName" to JsonPrimitive(""))))
        assertFalse(A.matches(spec(A.PROCESS),event(A.PROCESS,"STARTED","packageName" to JsonNull)))
    }
    @Test fun processPatternsAreWholeNameAndAppsAreConjunctive() {
        val s=spec(A.PROCESS,"apps" to array("test.app"),"processMode" to JsonPrimitive("REGEX"),"processName" to JsonPrimitive("test\\.app(:.*)?"))
        assertTrue(A.matches(s,event(A.PROCESS,"STARTED","processName" to JsonPrimitive("test.app:worker"))))
        assertFalse(A.matches(s,event(A.PROCESS,"STARTED","processName" to JsonPrimitive("other.test.app"))))
        assertFalse(A.matches(s,event(A.PROCESS,"STARTED","packageName" to JsonPrimitive("other.app"),"processName" to JsonPrimitive("test.app"))))
    }
    @Test fun mainDisplayAndVisibilityScopesMatchIndependently() {
        val external=event(A.ACTIVITY,"RESUMED","displayId" to JsonPrimitive(2))
        assertFalse(A.matches(spec(A.ACTIVITY),external));assertTrue(A.matches(spec(A.ACTIVITY,"display" to JsonPrimitive("ALL")),external))
        val visible=event(A.VISIBILITY,"FOREGROUND","displayScopes" to array("ALL"))
        assertFalse(A.matches(spec(A.VISIBILITY),visible));assertTrue(A.matches(spec(A.VISIBILITY,"display" to JsonPrimitive("ALL")),visible))
    }
    @Test fun notificationFiltersCombineAndDoNotUseOldContentForUpdates() {
        val s=spec(A.NOTIFICATION,"title" to JsonPrimitive("ready"),"text" to JsonPrimitive("complete"),"notificationId" to JsonPrimitive("7"),"channelId" to JsonPrimitive("jobs"))
        val good=event(A.NOTIFICATION,"UPDATED","title" to JsonPrimitive("Job ready"),"text" to JsonPrimitive("complete"),"notificationId" to JsonPrimitive(7),"channelId" to JsonPrimitive("jobs"))
        assertTrue(A.matches(s,good));assertFalse(A.matches(s,good.copy(truncated=true)))
        assertFalse(A.matches(s,good.copy(values=good.values+("title" to JsonPrimitive("pending"))+("oldNotification" to JsonObject(mapOf("title" to JsonPrimitive("ready")))))))
        val user=s.copy(configuration=s.configuration+("reason" to JsonPrimitive("USER")))
        assertFalse(A.matches(user,good));assertTrue(A.matches(user,good.copy(values=good.values+mapOf("event" to JsonPrimitive("REMOVED"),"reasonGroup" to JsonPrimitive("USER")))))
    }
    @Test fun runtimeRequirementIncludesReferencedComponents() {
        val direct=RuleDefinition(hook=null,triggers=listOf(TriggerInstance(spec=spec(A.PLAYBACK))))
        assertEquals(13,TriggerRuntimeRequirements.minimum(listOf(direct)){error("direct")})
        val ref=direct.copy(triggers=listOf(TriggerInstance(component=CapabilityRef(A.definitions.single { it.trigger!!.provider == A.PLAYBACK }.id,1))))
        assertEquals(13,TriggerRuntimeRequirements.minimum(listOf(ref)){BuiltinCapabilities.find(it.id)!!})
    }
}
