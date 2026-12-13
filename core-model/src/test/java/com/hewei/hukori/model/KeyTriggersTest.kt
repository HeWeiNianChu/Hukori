package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class KeyTriggersTest {
    @Test fun allCatalogEntriesValidateAndRoundtripThroughCommandSharing() {
        assertEquals(3,KeyTriggers.definitions.size)
        KeyTriggers.definitions.forEach(CapabilityRules::validate)
        val rules=KeyTriggers.definitions.map {definition->RuleDefinition(hook=null,enabled=true,triggers=listOf(TriggerInstance(spec=definition.trigger!!)),actions=listOf(ScriptNode(source="1")))}
        val parsed=CommandTransfer.parse(CommandTransfer.export(rules));assertTrue(parsed.issues.toString(),parsed.canImport)
        val restored=CommandTransfer.materialize(parsed).rules
        assertEquals(rules.map{it.triggerInstances().single().spec},restored.map{it.triggerInstances().single().spec})
        assertTrue(restored.none{it.enabled})
    }
    @Test fun invalidDurationsDuplicateButtonsAndMixedDevicesAreRejected() {
        val base=TriggerSpec(KeyTriggers.CHORD)
        val config=KeyTriggers.defaults(base.provider)
        fun rejects(c:KeyTriggerConfiguration)=assertThrows(IllegalArgumentException::class.java){KeyTriggers.validate(KeyTriggers.write(base,c))}
        rejects(config.copy(gesture=KeyGesture.DOUBLE,doubleMs=99));rejects(config.copy(gesture=KeyGesture.LONG,longMs=-1))
        rejects(config.copy(intercept=true,prefixWaitMs=5001,steps=config.steps.map{it.copy(mode=KeyChordMode.HELD_PREFIX)}))
        rejects(config.copy(steps=config.steps.map{it.copy(members=listOf(KeyMember(),KeyMember()))}))
        val mixed=config.copy(steps=config.steps.map{it.copy(members=listOf(KeyMember(),KeyMember(button=KeyButton(KeyInputKind.MOUSE,1))))})
        rejects(mixed);KeyTriggers.validate(KeyTriggers.write(base,mixed.copy(deviceMode=KeyDeviceMode.KEYBOARD_MOUSE)))
        assertThrows(IllegalArgumentException::class.java){KeyTriggers.validate(base.copy(configuration=mapOf("unexpected" to JsonPrimitive(1))))}
    }
    @Test fun collectionAddressesSurviveReorderAndCopiesGetNewNestedIdentities() {
        var trigger=TriggerInstance(spec=KeyTriggers.write(TriggerSpec(KeyTriggers.SEQUENCE),KeyTriggers.defaults(KeyTriggers.SEQUENCE)))
        val rows=EditorCollections.entries(trigger,"steps");val original=rows.first()
        trigger=EditorCollections.set(trigger,"steps",rows.reversed().map{it.value})
        assertEquals(1,EditorCollections.entries(trigger,"steps/${original.id}/members").size)
        trigger=trigger.copy(editor=trigger.editor.copy(collections=mapOf("steps/${original.id}/members" to "前缀键")))
        trigger=EditorCollections.copyEntry(trigger,"steps",original.id)
        val copy=EditorCollections.entries(trigger,"steps").last()
        assertNotEquals(original.id,copy.id)
        assertNotEquals(EditorCollections.entries(trigger,"steps/${original.id}/members").single().id,EditorCollections.entries(trigger,"steps/${copy.id}/members").single().id)
        assertEquals("前缀键",trigger.editor.collections["steps/${copy.id}/members"])
        trigger=EditorCollections.set(trigger,"steps",EditorCollections.entries(trigger,"steps").filterNot{it.id==original.id}.map{it.value})
        assertFalse(trigger.editor.collections.containsKey("steps/${original.id}/members"))
    }
    @Test fun emptyCollectionDraftDoesNotRelaxFinalTriggerValidation() {
        val trigger=TriggerInstance(spec=TriggerSpec(KeyTriggers.SEQUENCE))
        val empty=EditorCollections.set(trigger,"steps",emptyList())
        EditorCollections.validateDraft(empty,"steps")
        assertThrows(IllegalArgumentException::class.java){KeyTriggers.validate(empty.spec)}
    }
    @Test fun protocolAndOutputTypesAreExplicit() {
        val rule=RuleDefinition(hook=null,triggers=listOf(TriggerInstance(spec=TriggerSpec(KeyTriggers.SINGLE))))
        assertEquals(KeyTriggers.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(listOf(rule)){error("native")})
        val fields=NodeContextRegistry.eventFields(KeyTriggers.CHORD).associateBy{it.key}
        assertEquals("Boolean",fields.getValue("intercepted").type);assertEquals("List<Map>",fields.getValue("members").type)
    }
    @Test fun componentInstancesEditTheirOwnKeySpecAndResolveTheSameConfiguration() {
        val d=KeyTriggers.definitions.first{it.trigger?.provider==KeyTriggers.CHORD}
        var t=TriggerInstance(component=CapabilityRef(d.id,d.version))
        val c=KeyTriggers.defaults(KeyTriggers.CHORD).copy(gesture=KeyGesture.DOUBLE,intercept=true)
        t=KeyTriggers.write(t,c)
        val rule=CapabilityRules.resolve(RuleDefinition(hook=null,triggers=listOf(t))){d}
        assertEquals(c,KeyTriggers.parse(rule.triggerInstances().single().spec))
        assertEquals(2,EditorCollections.entries(t,"steps/chord/members").size)
    }
    @Test fun invalidInputSurvivesDraftRoundtripAndBlocksOnlyFinalConfirmation() {
        val c=KeyTriggers.defaults(KeyTriggers.CHORD).copy(gesture=KeyGesture.LONG,invalidInputs=mapOf("长按时长（毫秒）" to "12x"))
        val t=TriggerInstance(spec=KeyTriggers.write(TriggerSpec(KeyTriggers.CHORD),c))
        EditorCollections.validateDraft(t,"steps/chord/members")
        assertEquals("12x",KeyTriggers.parse(t.spec).invalidInputs["长按时长（毫秒）"])
        assertThrows(IllegalArgumentException::class.java){KeyTriggers.validate(t.spec)}
        val hidden=c.copy(gesture=KeyGesture.SINGLE,longMs=-1)
        KeyTriggers.validate(KeyTriggers.write(t.spec,hidden))
        assertEquals(KeyTriggers.fingerprint(KeyTriggers.defaults(KeyTriggers.CHORD)),KeyTriggers.fingerprint(hidden))
    }
}
