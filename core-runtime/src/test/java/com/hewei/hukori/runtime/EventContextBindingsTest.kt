package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class EventContextBindingsTest {
    @Test fun applicationIdentityIsTypedAndMissingMetadataIsNotInvented() {
        val event=TriggerEvent(provider=ApplicationTriggers.RUNNING,userId=10,values=mapOf("packageName" to JsonPrimitive("com.example"), "uid" to JsonPrimitive(1010123), "appId" to JsonPrimitive(10123)))
        val values=EventContextBindings.from(event)
        assertEquals("com.example",values["pkgName"])
        assertEquals(values["pkgName"],values["packageName"])
        assertEquals(10,values["userId"])
        assertEquals(1010123L,values["uid"])
        assertNull(values["appName"])
    }
    @Test fun subscriptionsApplyContentPredicatesAndBroadcastWildcard() {
        val clipboard=TriggerInstance(id="clip",spec=TriggerSpec(DeviceTriggers.CLIPBOARD,textMatchers=mapOf("text" to TextMatchSpec(listOf("yes"),TextMatchMode.EXACT))))
        val broadcast=TriggerInstance(id="broadcast",spec=TriggerSpec(Providers.BROADCAST,broadcast=BroadcastSpec(emptySet()),textMatchers=mapOf("action" to TextMatchSpec(listOf("com.example.*"),TextMatchMode.REGEX_FULL))))
        val router=TriggerRouter();router.replace(listOf(RuleDefinition(enabled=true,hook=null,triggers=listOf(clipboard,broadcast))),1)
        fun clip(text:String)=TriggerEvent(provider=DeviceTriggers.CLIPBOARD,userId=0,values=mapOf("contentChanged" to JsonPrimitive(true),"text" to JsonPrimitive(text)))
        assertTrue(router.candidates(clip("no")).isEmpty())
        assertEquals("clip",router.candidates(clip("yes")).single().trigger.id)
        assertEquals("broadcast",router.candidates(TriggerEvent(provider=Providers.BROADCAST,userId=0,values=mapOf("action" to JsonPrimitive("com.example.NEW")))).single().trigger.id)
    }
    @Test fun copiedTemplatePreservesQuotesAndNewlinesInBothScriptEngines() {
        val text = "a\"b\nline two\\path"
        val source = ContextTemplates.inflate("{text}", mapOf("text" to text), true)
        RhinoEngine().use { assertEquals(text, it.evaluate(source, emptyMap(), RunToken()).toString()) }
        MvelEngine().use { assertEquals(text, it.evaluate(source, emptyMap(), RunToken())) }
    }

    @Test fun eventAliasesAndTypedDataReachRealJavaScriptAndMvelEngines() {
        val event=TriggerEvent(provider=ApplicationTriggers.PROCESS,userId=10,values=mapOf("packageName" to JsonPrimitive("com.example"),"uid" to JsonPrimitive(1010123),"appId" to JsonPrimitive(10123),"appName" to JsonPrimitive("Example")))
        val values=EventContextBindings.from(event)
        for(language in listOf(Language.JS, Language.MVEL)) RuleEngine("context-contract").use { engine ->
            val node=ScriptNode(language=language,source="pkgName + ':' + appName + ':' + userId",outputKey="observed")
            val rule=RuleDefinition(hook=null,actions=listOf(node))
            engine.prepareRule(rule)
            val id=engine.run(rule,values)
            val deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
            var record=engine.executionRecords(listOf(id)).single()
            while(record.status==RunStatus.RUNNING) {check(System.nanoTime()<deadline);Thread.sleep(5);record=engine.executionRecords(listOf(id)).single()}
            assertEquals(record.error,RunStatus.SUCCESS,record.status)
            assertEquals("com.example:Example:10",record.steps.single().output["observed"])
        }
    }

}
