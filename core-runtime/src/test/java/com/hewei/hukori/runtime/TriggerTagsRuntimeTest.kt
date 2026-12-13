package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*

class TriggerTagsRuntimeTest {
    @Test fun routerMergesAllMatchedTagsOnceAndIgnoresDisabledOrSpoofedTags() {
        val a=TriggerInstance(id="a",tag="first",spec=TriggerSpec(VariableTriggers.ID))
        val b=a.copy(id="b",tag="second");val disabled=a.copy(id="c",tag="disabled",enabled=false)
        val rule=RuleDefinition(hook=null,enabled=true,triggers=listOf(a,b,disabled))
        val router=TriggerRouter();router.replace(listOf(rule),1)
        val seen=ArrayList<TriggerEvent>()
        router.dispatch(TriggerEvent(provider=VariableTriggers.ID,userId=0,triggerTags=listOf("spoof"),values=mapOf("name" to JsonPrimitive("x")))){_,event->seen+=event}
        assertEquals(1,seen.size);assertEquals(listOf("a","b"),seen.single().triggerIds);assertEquals(listOf("first","second"),seen.single().triggerTags)
    }
    @Test fun integratedFileMediaEventsRetainAllTrustedTagsWithoutDuplicateExecution() {
        val first=TriggerInstance(id="media-a",tag="first",spec=TriggerSpec(FileMediaTriggers.SCREEN_RECORD))
        val rule=RuleDefinition(hook=null,enabled=true,triggers=listOf(first,first.copy(id="media-b",tag="second")))
        val router=TriggerRouter();router.replace(listOf(rule),1)
        val seen=ArrayList<TriggerEvent>()
        val event=TriggerEvent(provider=FileMediaTriggers.SCREEN_RECORD,userId=0,triggerTags=listOf("spoof"),
            values=mapOf("uri" to JsonPrimitive("content://media/external/video/media/1")))
        router.dispatch(event){_,matched->seen+=matched}
        assertEquals(1,seen.size)
        assertEquals(listOf("media-a","media-b"),seen.single().triggerIds)
        assertEquals(listOf("first","second"),seen.single().triggerTags)
        assertEquals(seen.single(),TriggerTags.matched(rule,seen.single()))
    }
    @Test fun typedSourceIsImmutableWhileManualAndForgedBindingsHaveNoProvenanceAndInvertRunsOnce() {
        val trigger=TriggerInstance(id="a",tag="real",spec=TriggerSpec(VariableTriggers.ID))
        val condition=ScriptNode(provider=TriggerTags.CONDITION,configuration=mapOf("tag" to JsonPrimitive("real")))
        val event=TriggerEvent(provider=VariableTriggers.ID,userId=0,triggerIds=listOf("a"),triggerTags=listOf("forged"))
        val finished=LinkedBlockingQueue<ExecutionRecord>()
        RuleEngine("tags",changed={if(it.status!=RunStatus.RUNNING)finished.add(it)}).use { engine ->
            fun run(invert:Boolean,source:TriggerEvent?):RunStatus {
                val rule=RuleDefinition(hook=null,triggers=listOf(trigger),conditions=listOf(condition.copy(invert=invert)),actions=listOf(ScriptNode(source="1")))
                engine.prepareRule(rule)
                engine.run(rule,mapOf("triggerTags" to listOf("real"),"__hukori_event_json" to Wire.json.encodeToString(event)),triggerEvent=source)
                return requireNotNull(finished.poll(10,TimeUnit.SECONDS)).status
            }
            assertEquals(RunStatus.SUCCESS,run(false,event))
            assertEquals(RunStatus.NOT_MATCHED,run(false,null))
            assertEquals(RunStatus.SUCCESS,run(true,null))
        }
    }
    @Test fun trustedTagsSurviveParallelDomainsAndInlineAndSavedCallbacks() = nestedTriggerTags()

    private fun nestedTriggerTags() {
        for (trusted in listOf(false, true)) {
            val host = LocalRuntimeHost(null, ShellExecutor("/bin/sh"))
            val finished = LinkedBlockingQueue<ExecutionRecord>()
            val seen = CopyOnWriteArrayList<String>()
            fun branch(label: String): ScriptNode {
                val condition = ScriptNode(provider = TriggerTags.CONDITION, configuration = mapOf("tag" to JsonPrimitive("real")))
                val mark = ScriptNode(provider = "owned.tag-mark", configuration = mapOf("label" to JsonPrimitive(label)))
                val branch = FlowBranch(condition = FlowCondition(node = condition), block = FlowBlock(listOf(mark)))
                return ScriptNode(provider = FlowCapabilities.IF, configuration = FlowCapabilities.config(FlowSpec(branches = listOf(branch))))
            }
            fun domain(vararg nodes: ScriptNode) = ScriptNode(provider = ExecutionDomains.ACTION,
                configuration = ExecutionDomains.config(ExecutionDomainSpec(FlowExecution.PARALLEL, nodes.toList())))
            val saved = RuleDefinition(id = "owned-tag-child", hook = null, actions = listOf(branch("saved")))
            host.update { it.copy(rules = listOf(saved)) }
            val trigger = TriggerInstance(id = "origin", tag = "real", spec = TriggerSpec(VariableTriggers.ID))
            val rule = RuleDefinition(hook = null, triggers = listOf(trigger), actions = listOf(domain(
                branch("domain"), domain(branch("nested-a"), branch("nested-b")), ScriptNode(provider = "owned.tag-callback"))))
            val engine = RuleEngine("owned-nested-tags", host = host,
                changed = { if (it.status != RunStatus.RUNNING) finished.add(it) }, configureHandlers = { handlers ->
                    handlers.register("owned.tag-mark", ActionHandler { node, _, token ->
                        check(token.triggerSource?.triggerTags == listOf("real"))
                        seen += node.configuration.getValue("label").jsonPrimitive.content
                        true
                    }, ConditionHandler { it == true })
                    handlers.register("owned.tag-callback", ActionHandler { _, _, _ ->
                        DialogResult(DialogSpec(), DialogReply("confirmed"), emptyMap(), listOf(
                            DialogActionStep(node = branch("inline")), DialogActionStep(commandId = saved.id)))
                    }, ConditionHandler { false })
                })
            try {
                engine.prepareRule(rule)
                val event = TriggerEvent(provider = VariableTriggers.ID, userId = 0,
                    triggerIds = listOf(trigger.id), triggerTags = listOf("forged"))
                engine.run(rule, mapOf("triggerTags" to listOf("real"), "__hukori_event_json" to Wire.json.encodeToString(event)),
                    triggerEvent = event.takeIf { trusted })
                val result = requireNotNull(finished.poll(10, TimeUnit.SECONDS)) { "nested tags timed out" }
                check(result.status == RunStatus.SUCCESS) { result.error.orEmpty() }
                val expected = if (trusted) setOf("domain", "nested-a", "nested-b", "inline", "saved") else emptySet()
                check(seen.toSet() == expected && seen.size == expected.size) { "trusted=$trusted labels=$seen" }
            } finally {
                engine.close(); val retired = engine.awaitClosed(5000); host.close()
                check(host.variables.awaitClosed(5000) && retired)
            }
        }
    }
}
