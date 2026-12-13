package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class ContextOutputNamesRuntimeTest {
    @Test fun hookExpressionValuesRemainOwnedByTheirProducer() {
        val a=TriggerInstance(id="a",spec=TriggerSpec(provider=Providers.HOOK,hook=HookSpec(expressions=listOf(HookExpression(expressionMVEL="1",contextKey="sample")))),contextKeyOverrides=mapOf("sample" to "first"))
        val b=a.copy(id="b",
            spec=a.spec.copy(hook=a.spec.hook!!.copy(expressions=listOf(HookExpression(expressionMVEL="2",contextKey="sample")))),
            contextKeyOverrides=mapOf("sample" to "second"))
        val rule=RuleDefinition(hook=null,triggers=listOf(a,b))
        val event=TriggerEvent(provider=Providers.HOOK,userId=0,triggerIds=listOf("a","b"))
        val projected=EventContextBindings.forExecution(rule,event,mapOf("sample" to "1","__hukori_context_producers" to mapOf("a" to mapOf("sample" to "1"),"b" to mapOf("sample" to "2"))))
        assertEquals("1",projected["first"]);assertEquals("2",projected["second"]);assertFalse(projected.containsKey("sample"))
    }
    @Test fun allEventDescriptorsProjectTypesAndRemoveOnlyMatchedProducerNames() {
        for(definition in BuiltinCapabilities.definitions.filter{it.kind==CapabilityKind.TRIGGER}) {
            val trigger=TriggerInstance(spec=definition.trigger!!)
            val fields=NodeContextRegistry.rawFields(NodeFragment(CapabilityKind.TRIGGER,trigger=trigger))
            val values=fields.associate{it.key to Any()}
            val renamed=trigger.copy(contextKeyOverrides=fields.associate{it.key to "renamed_${it.key}"})
            val rule=RuleDefinition(hook=null,triggers=listOf(renamed))
            val event=TriggerEvent(provider=trigger.spec.provider,userId=0,triggerIds=listOf(trigger.id))
            val projected=EventContextBindings.forExecution(rule,event,values)
            fields.forEach {f->assertFalse(projected.containsKey(f.key));assertSame(values[f.key],projected["renamed_${f.key}"])}
            assertSame(values,EventContextBindings.forExecution(rule,event.copy(triggerIds=emptyList()),values))
        }
    }
    @Test fun oneOccurrenceWithTwoProducersPublishesBothMappingsOnce() {
        val a=TriggerInstance(id="a",spec=TriggerSpec(ApplicationTriggers.PROCESS),contextKeyOverrides=mapOf("packageName" to "first"))
        val b=a.copy(id="b",contextKeyOverrides=mapOf("packageName" to "second"))
        val event=TriggerEvent(provider=a.spec.provider,userId=0,triggerIds=listOf("a","b"),values=mapOf("packageName" to JsonPrimitive("app")))
        val result=EventContextBindings.forExecution(RuleDefinition(hook=null,triggers=listOf(a,b)),event,EventContextBindings.from(event))
        assertEquals("app",result["first"]);assertEquals("app",result["second"]);assertFalse("packageName" in result)
        val keep=EventContextBindings.forExecution(RuleDefinition(hook=null,triggers=listOf(a,b.copy(contextKeyOverrides=emptyMap()))),event,EventContextBindings.from(event))
        assertEquals("app",keep["packageName"])
    }
    @Test fun actualJavaScriptAndMvelReadNewNameWhileRoutingStillUsesOriginal() {
        val trigger=TriggerInstance(id="event",spec=TriggerSpec(ApplicationTriggers.PROCESS),contextKeyOverrides=mapOf("packageName" to "appPackage"))
        val event=TriggerEvent(provider=trigger.spec.provider,userId=0,triggerIds=listOf(trigger.id),values=mapOf("packageName" to JsonPrimitive("owned.app")))
        for(language in listOf(Language.JS,Language.MVEL))RuleEngine("renaming").use { engine ->
            val source=if(language==Language.JS)"appPackage + ':' + (typeof packageName)" else "appPackage + ':' + hook.containsKey('packageName')"
            val rule=RuleDefinition(hook=null,triggers=listOf(trigger),actions=listOf(ScriptNode(language=language,source=source,outputKey="observed")))
            val values=EventContextBindings.from(event)+mapOf("__hukori_event_json" to Wire.json.encodeToString(event))
            engine.prepareRule(rule)
            val record=await(engine,engine.run(rule,values,triggerEvent=event))
            assertEquals(record.error,RunStatus.SUCCESS,record.status)
            assertEquals(if(language==Language.JS)"owned.app:undefined" else "owned.app:false",record.steps.single().output["observed"])
            assertEquals(JsonPrimitive("owned.app"),event.values["packageName"])
        }
    }
    @Test fun shellRenameKeepsErrorClassificationAndHidesTruncationMetadata() {
        val host=object:RuntimeHost {
            override val context:Any?=null
            override val process="owned"
            override val uid=123
            override fun snapshot()=RuleSnapshot()
            override fun update(change:(RuleSnapshot)->RuleSnapshot){}
            override fun workingDirectory()="/tmp"
            override fun shell(node:ScriptNode,token:RunToken)=ShellResult(0,"out","error text",true)
        }
        RuleEngine("names",host=host).use { engine ->
            val node=ScriptNode(language=Language.SHELL,source="ignored",outputKey="stdoutText",contextKeyOverrides=mapOf("shellErr" to "stderrText","shellTruncated" to "wasTruncated"))
            val record=await(engine,engine.run(RuleDefinition(hook=null,actions=listOf(node))))
            assertEquals(RunStatus.SUCCESS,record.status)
            assertEquals(setOf("shellCode","stdoutText","stderrText","wasTruncated"),record.steps.single().output.keys)
            val detail=Wire.json.decodeFromString<ExecutionDetail>(engine.executionOutput(record.id,0).data)
            assertEquals("error",detail.sections.single{it.label=="stderrText"}.kind)
            assertTrue(detail.truncated);assertFalse(detail.sections.any{it.label=="wasTruncated"})
        }
    }
    @Test fun renamedDialogResultsKeepDismissalPasswordRedactionAndCallbackBindings() {
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            for(status in listOf("confirmed","back","outside","timeout","cancelled")) {
                RuleEngine("dialog-names",host=host,configureHandlers={handlers ->
                    DialogRuntime.register(handlers,host,DialogPort { _,_,done ->
                        done(Result.success(DialogReply(status,if(status=="confirmed")"ok" else if(status=="cancelled")"cancel" else "",fields=mapOf("password" to JsonPrimitive("owned-secret")))))
                        AutoCloseable{}
                    })
                }).use {engine->
                    val callback=ScriptNode(source="renamedDialog.status + ':' + (typeof dialogResult)",outputKey="callbackResult")
                    val spec=DialogSpec(kind=DialogKind.INPUT,timeoutMode=DialogTimeoutMode.FIXED,timeoutMs=1000,fields=listOf(DialogField(key="password",kind=DialogFieldKind.PASSWORD)),buttons=listOf(DialogButton(actions=listOf(DialogActionStep(node=callback))),DialogButton("cancel","取消",false)))
                    val node=ScriptNode(provider=DialogCapabilities.provider(DialogKind.INPUT),configuration=DialogCapabilities.config(spec),outputKey="renamedDialog")
                    val read=ScriptNode(source="renamedDialog.status + ':' + (typeof dialogResult) + ':' + (password == null)")
                    val record=await(engine,engine.run(RuleDefinition(hook=null,actions=listOf(node,read))))
                    assertEquals(record.error,RunStatus.SUCCESS,record.status)
                    assertEquals("$status:undefined:${status!="confirmed"}",record.steps.last().output["jsRet"])
                    assertFalse(record.steps.first().output.values.any{it.contains("owned-secret")})
                    assertEquals(if(status=="confirmed")3 else 2,record.steps.size)
                    if(status=="confirmed")assertEquals("confirmed:undefined",record.steps[1].output["callbackResult"])
                }
            }
        }
    }
    @Test fun catalogProjectionCostAndIdentityEvidence() {
        for(definition in BuiltinCapabilities.definitions) {
            val fragment=if(definition.kind==CapabilityKind.TRIGGER)NodeFragment(definition.kind,trigger=TriggerInstance(spec=definition.trigger!!))else NodeFragment(definition.kind,node=definition.script!!)
            val fields=NodeContextRegistry.rawFields(fragment)
            val values=fields.associate{it.key to Any()}
            val names=fields.filter{it.editor==ContextNameEditor.FIXED}.associate{it.key to "renamed_${it.key}"}
            val trigger=fragment.trigger?.copy(contextKeyOverrides=names)
            val rule=RuleDefinition(hook=null,triggers=trigger?.let(::listOf).orEmpty())
            val event=trigger?.let{TriggerEvent(provider=it.spec.provider,userId=0,triggerIds=listOf(it.id))}
            fun project()=if(trigger!=null)EventContextBindings.forExecution(rule,event,values)else ContextOutputNames.project(values,names)
            repeat(200){project()}
            val samples=LongArray(500){val begin=System.nanoTime();project();System.nanoTime()-begin}.sorted()
            val output=project()
            fields.forEach{f->assertSame(values[f.key],output[names[f.key] ?: f.key])}
            println("CONTEXT_PROJECTION " + buildJsonObject {
                put("id",definition.id);put("samples",samples.size);put("p50Ns",samples[250]);put("p95Ns",samples[475]);put("p99Ns",samples[495]);put("mappedFields",names.size)
            })
        }
    }
    private fun await(engine:RuleEngine,id:String):ExecutionRecord {
        val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10)
        while(System.nanoTime()<deadline){val r=engine.executionRecords(listOf(id)).single();if(r.status!=RunStatus.RUNNING)return r;Thread.sleep(5)}
        error("Execution timeout")
    }
}
