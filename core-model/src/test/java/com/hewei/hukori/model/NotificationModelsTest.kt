package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class NotificationModelsTest {
    @Test fun legacyPublicationAndExactButtonsRemainCompatible() {
        val old=ScriptNode(provider=SystemControls.POST,configuration=mapOf("title" to JsonPrimitive("old"),"ongoing" to JsonPrimitive("ON")))
        val spec=NotificationSpecs.parse(old)
        assertEquals("old",spec.title);assertTrue(spec.ongoing);assertEquals(NotificationPublisher.APP,spec.publisher)
        val button=SystemControls.parse(ScriptNode(provider=SystemControls.BUTTON,configuration=mapOf("buttonLabel" to JsonPrimitive("回复"))))
        assertTrue(button.matches("buttonLabel","回复"));assertFalse(button.matches("buttonLabel","回复 (2)"))
        for((mode,value) in listOf("CONTAINS" to "回复 (2)","REGEX_CONTAINS" to "回复 (2)","REGEX_FULL" to "回复")) {
            val plan=SystemControls.parse(ScriptNode(provider=SystemControls.BUTTON,configuration=mapOf("buttonLabel" to JsonPrimitive("回复"),"buttonLabelMode" to JsonPrimitive(mode))))
            assertTrue(plan.matches("buttonLabel",value))
        }
    }
    @Test fun publicationIsTypedAndNestedActionsAreValidatedAndMapped() {
        val inline=ScriptNode(source="42")
        val s=NotificationSpec(buttons=listOf(NotificationButton(actions=listOf(DialogActionStep(node=inline)))),extras=mapOf("fixture.count" to JsonPrimitive(3),"fixture.ok" to JsonPrimitive(true)))
        val n=ScriptNode(provider=SystemControls.POST,configuration=NotificationSpecs.config(s))
        assertEquals(s,NotificationSpecs.parse(n));assertEquals(2,NodeTree.walk(listOf(n)).size)
        assertEquals("new",NotificationSpecs.actions(NotificationSpecs.parse(NodeTree.mapChildren(n){node,_->node.copy(source="new")})).single().node!!.source)
        assertThrows(IllegalArgumentException::class.java) { NotificationSpecs.validate(s.copy(extras=mapOf("android.title" to JsonPrimitive("overwrite")))) }
        assertThrows(IllegalArgumentException::class.java) { NodeTree.walk(listOf(n.copy(configuration=NotificationSpecs.config(s.copy(bodyActions=listOf(DialogActionStep())))))) }
    }
    @Test fun runtimeGatesIncludeComponentArgumentsAndNewAudioModes() {
        val definition=SystemControls.definition(SystemControls.POST)!!
        val node=ScriptNode(component=CapabilityRef(definition.id,definition.version,NotificationSpecs.config(NotificationSpec(live=true))))
        assertEquals(31,TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook=null,actions=listOf(node)))){definition})
        val adjust=SystemControls.parse(ScriptNode(provider=SystemControls.ADJUST,configuration=mapOf("stream" to JsonPrimitive("FOLLOW_SYSTEM"))))
        assertEquals("FOLLOW_SYSTEM",adjust.text("stream"))
        assertThrows(IllegalArgumentException::class.java) { SystemControls.parse(ScriptNode(provider=SystemControls.VOLUME,configuration=mapOf("stream" to JsonPrimitive("FOLLOW_SYSTEM")))) }
        assertEquals(listOf(1,0,2),listOf(2,1,0).map { ControlCycles.ringer(it,true) })
        assertEquals(0,ControlCycles.ringer(2,false));assertThrows(IllegalStateException::class.java) { ControlCycles.ringer(-1,true) }
    }
    @Test fun alertPresetsAreBoundedStableAndVersionGated() {
        val ids=mutableSetOf<String>()
        for(channel in listOf("NORMAL","SILENT","IMPORTANT"))for(sound in NotificationAlert.entries)for(vibration in NotificationAlert.entries) {
            val spec=NotificationSpec(channel=channel,sound=sound,vibration=vibration)
            NotificationSpecs.validate(spec)
            assertTrue(ids.add(NotificationSpecs.channelId(spec)))
            assertEquals(NotificationSpecs.channelId(spec),NotificationSpecs.channelId(spec.copy(title="unrelated",publisherName="name")))
            assertEquals(spec,NotificationSpecs.parse(ScriptNode(configuration=NotificationSpecs.config(spec))))
            val advanced=sound!=NotificationAlert.CHANNEL_DEFAULT || vibration!=NotificationAlert.CHANNEL_DEFAULT
            assertEquals(if(advanced)2 else 1,NotificationSpecs.forHost(spec).version)
            val node=ScriptNode(provider=SystemControls.POST,configuration=NotificationSpecs.config(spec))
            assertEquals(if(advanced)33 else 31,TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook=null,actions=listOf(node)))){error("No component expected")})
        }
        assertEquals(27,ids.size)
        assertEquals("hukori.automation.normal",NotificationSpecs.channelId(NotificationSpec()))
        val name=NotificationSpec(publisher=NotificationPublisher.SYSTEM_UI,publisherName="我的任务")
        assertEquals(33,NotificationSpecs.minimumRuntime(name))
        assertEquals("替换",NotificationSpecs.mapText(name){"替换"}.publisherName)
        assertThrows(IllegalArgumentException::class.java) { NotificationSpecs.validate(name.copy(publisherName="名".repeat(129))) }
        val definition=SystemControls.definition(SystemControls.POST)!!
        val component=ScriptNode(component=CapabilityRef(definition.id,definition.version,NotificationSpecs.config(name)))
        assertEquals(33,TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook=null,actions=listOf(component)))){definition})
    }

    @Test fun dependencyParserDoesNotConfusePrefixesOrReparseInsertedValues() {
        val source=object:InputReferences.Source {
            override fun names(kind:InputReferences.Kind)=if(kind==InputReferences.Kind.GLOBAL)listOf("job","job2") else emptyList()
            override fun get(kind:InputReferences.Kind,name:String)=InputReferences.Value("globalVarOf\$unexpected")
        }
        assertEquals(setOf(InputReferences.Kind.GLOBAL to "job2"),InputReferences.dependencies("任务 globalVarOf\$job2",source))
        assertTrue(InputReferences.dependencies("globalVarOf\$job3",source).isEmpty())
    }
    @org.junit.Test fun invalidDraftCannotBeConfirmedAndSurvivesSerialization() {
        val spec=NotificationSpec(invalidInputs=mapOf("扩展字段" to "{broken"))
        val node=ScriptNode(provider=SystemControls.POST,configuration=NotificationSpecs.config(spec))
        org.junit.Assert.assertEquals(spec,NotificationSpecs.parse(node))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { NotificationSpecs.validate(spec) }
    }

    @Test fun notificationComponentChildrenRetainEditsAndGetDistinctInstanceIds() {
        val definition=SystemControls.definition(SystemControls.POST)!!
        val spec=NotificationSpec(bodyActions=listOf(DialogActionStep(node=ScriptNode(id="child",source="1"))))
        val node=ScriptNode(id="first",component=CapabilityRef(definition.id,definition.version,NotificationSpecs.config(spec)))
        assertEquals(1,NodeTree.children(node).size)
        val mapped=NodeTree.mapChildren(node) { child,_->child.copy(source="2") }
        assertEquals("2",NotificationSpecs.parse(mapped).bodyActions.single().node!!.source)
        val resolved=CapabilityRules.resolve(RuleDefinition(hook=null,actions=listOf(mapped,node.copy(id="second")))) { definition }
        val first=NotificationSpecs.parse(resolved.actions[0]).bodyActions.single().node!!
        val second=NotificationSpecs.parse(resolved.actions[1]).bodyActions.single().node!!
        assertEquals("2",first.source);assertNotEquals(first.id,second.id)
        Wire.validateRule(resolved)
    }
    @Test fun literalProgressAndTimerErrorsAreRejectedBeforeSaving() {
        assertThrows(IllegalStateException::class.java) { NotificationSpecs.validate(NotificationSpec(template=NotificationTemplate.PROGRESS,progress="abc")) }
        assertThrows(IllegalArgumentException::class.java) { NotificationSpecs.validate(NotificationSpec(template=NotificationTemplate.PROGRESS,progress="101")) }
        assertThrows(IllegalStateException::class.java) { NotificationSpecs.validate(NotificationSpec(template=NotificationTemplate.TIMER)) }
        NotificationSpecs.validate(NotificationSpec(template=NotificationTemplate.PROGRESS,progress="globalVarOf\$job"))
    }

}
