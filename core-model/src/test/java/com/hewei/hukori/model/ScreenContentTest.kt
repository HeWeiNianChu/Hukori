package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ScreenContentTest {
    private fun snapshot(nodes:List<ScreenNode>,complete:Boolean=true)=ScreenSnapshot(capturedAt=1,capturedNanos=2,durationNanos=3,userId=0,displayId=0,generation=1,
        windows=listOf(ScreenWindow(1,0,4,"sample",bounds=ScreenRect(0,0,1080,2400))),nodes=nodes,complete=complete)
    private fun node(id:String,text:String?=null)=ScreenNode(id,1,4,packageName="sample",text=text,boundsInScreen=ScreenRect(12,20,120,50))
    @Test fun richJsonPreservesLongIdsGeometryHierarchyAndUnicode() {
        val original=snapshot(listOf(node("9223372036854775807","你好\n\"world\"").copy(childIds=listOf("3"),stateDescription="状态")))
        val json=original.json();val encoded=json.toString()
        val decoded=Wire.json.decodeFromString<ScreenSnapshot>(encoded)
        assertEquals(original,decoded)
        val item=json["nodes"]!!.jsonArray[0].jsonObject
        assertTrue(item["id"]!!.jsonPrimitive.isString)
        val b=item["boundsInScreen"]!!.jsonObject
        assertEquals(108,b["width"]!!.jsonPrimitive.int)
        assertEquals(50,b["bottomRight"]!!.jsonObject["y"]!!.jsonPrimitive.int)
        assertEquals("你好\n\"world\"",decoded.nodes.single().text)
    }
    @Test fun allPatternsCanSpanNodesAndSelectorsAreAppliedBeforeMatching() {
        val q=ScreenQuery(text=TextMatchSpec(listOf("甲","乙"),combination=MatchCombination.ALL))
        val source=snapshot(listOf(node("1","甲"),node("2","乙")))
        assertTrue(ScreenSelector(q).match(source).matched)
        assertFalse(ScreenSelector(q.copy(viewId="missing")).match(source).matched)
        assertFalse(ScreenSelector(q.copy(packages=setOf("other"))).match(source).matched)
        assertFalse(ScreenSelector(q.copy(region=ScreenRect(500,500,600,600))).match(source).matched)
    }
    @Test fun failedOrPartialNegativeIsUnknownButObservedPositiveIsKnown() {
        val selector=ScreenSelector(ScreenQuery(text=TextMatchSpec(listOf("目标"))))
        assertFalse(selector.match(snapshot(emptyList(),false)).known)
        assertTrue(selector.match(snapshot(emptyList(),true)).known)
        assertTrue(selector.match(snapshot(listOf(node("1","目标")),false)).known)
    }
    @Test fun moreThan200NodesAndDescriptionsRemainAvailable() {
        val source=snapshot((0..300).map {node(it.toString(),"值$it")}.plus(node("400").copy(contentDescription="语义文本")))
        assertEquals(302,ScreenSelector(ScreenQuery()).select(source).nodes.size)
        assertTrue(ScreenSelector(ScreenQuery(text=TextMatchSpec(listOf("值300")))).match(source).matched)
        assertTrue(ScreenSelector(ScreenQuery(text=TextMatchSpec(listOf("语义文本")))).match(source).matched)
        assertFalse(ScreenSelector(ScreenQuery(text=TextMatchSpec(listOf("语义文本")),includeDescriptions=false)).match(source).matched)
    }
    @Test fun malformedConfigurationFailsAndVersionGateIncludesActions() {
        assertThrows(IllegalArgumentException::class.java){ScreenContent.query(mapOf("region" to JsonPrimitive("1,2,0,4")))}
        assertThrows(IllegalArgumentException::class.java){ScreenContent.query(mapOf("patterns" to JsonPrimitive("["),"textMode" to JsonPrimitive("REGEX_FULL")))}
        assertThrows(IllegalArgumentException::class.java){ScreenContent.query(mapOf("surprise" to JsonPrimitive("x")))}
        assertEquals(20,TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook=null,actions=listOf(ScriptNode(provider=ScreenContent.READ))))){error("no component")})
        assertEquals(20,TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook=null,triggers=listOf(TriggerInstance(spec=TriggerSpec(ScreenContent.WATCH)))))){error("no component")})
    }
    @Test fun configurationIdentityIsStableAcrossJsonObjectKeyOrdering() {
        val a=linkedMapOf("patterns" to JsonPrimitive("target"),"packages" to JsonPrimitive("app"))
        val b=a.entries.reversed().associate {it.toPair()}
        assertEquals(ScreenContent.configurationKey(a),ScreenContent.configurationKey(b))
        assertNotEquals(ScreenContent.configurationKey(a),ScreenContent.configurationKey(a+("patterns" to JsonPrimitive("changed"))))
    }

    @Test fun combinedOccurrenceRoundTripsAndRequiresANewRuntimeWithoutChangingLegacyDefaults() {
        val spec=TriggerSpec(ScreenContent.WATCH,configuration=mapOf("occurrence" to JsonPrimitive("APPEARED_OR_CHANGED")))
        val decoded=Wire.json.decodeFromString<TriggerSpec>(Wire.json.encodeToString(TriggerSpec.serializer(),spec))
        assertEquals(ScreenOccurrence.APPEARED_OR_CHANGED,ScreenContent.watch(decoded).occurrence)
        assertEquals(23,TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook=null,triggers=listOf(TriggerInstance(spec=decoded))))){error("no component")})
        assertEquals(ScreenOccurrence.APPEARED,ScreenContent.watch(TriggerSpec(ScreenContent.WATCH)).occurrence)
        assertEquals(ScreenOccurrence.APPEARED_OR_CHANGED,ScreenContent.watch(ScreenContent.definitions.single { it.kind==CapabilityKind.TRIGGER }.trigger!!).occurrence)
        assertTrue(ScreenOccurrence.APPEARED_OR_CHANGED.accepts(ScreenOccurrence.APPEARED))
        assertTrue(ScreenOccurrence.APPEARED_OR_CHANGED.accepts(ScreenOccurrence.CHANGED))
        assertFalse(ScreenOccurrence.APPEARED_OR_CHANGED.accepts(ScreenOccurrence.DISAPPEARED))
        assertFalse(ScreenOccurrence.CHANGED.accepts(ScreenOccurrence.APPEARED))
    }

    @Test fun combinedOccurrenceVersionGateIncludesReferencedComponents() {
        val definition=CapabilityDefinition(id="custom.screen",kind=CapabilityKind.TRIGGER,name="Screen",category="Test",script=null,
            trigger=TriggerSpec(ScreenContent.WATCH,configuration=mapOf("occurrence" to JsonPrimitive("APPEARED_OR_CHANGED"))))
        val ref=CapabilityRef(definition.id,definition.version)
        val rule=RuleDefinition(hook=null,triggers=listOf(TriggerInstance(component=ref)))
        assertEquals(23,TriggerRuntimeRequirements.minimum(listOf(rule)){definition})
        assertEquals(20,TriggerRuntimeRequirements.minimum(listOf(rule)){definition.copy(trigger=TriggerSpec(ScreenContent.WATCH))})
    }

}
