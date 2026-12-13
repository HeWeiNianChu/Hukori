package com.hewei.hukori.model

import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.JsonPrimitive

class ContextOutputNamesTest {
    @Test fun pinnedComponentsValidateMappingsAfterResolution() {
        val definition=CapabilityDefinition(id="custom.shell",name="Shell",script=ScriptNode(language=Language.SHELL))
        val node=ScriptNode(component=CapabilityRef(definition.id,definition.version),contextKeyOverrides=mapOf("shellErr" to "err"))
        val rule=RuleDefinition(hook=null,actions=listOf(node))
        val resolved=CapabilityRules.resolve(rule){definition}
        assertEquals(mapOf("shellErr" to "err"),resolved.actions.single().contextKeyOverrides)
        assertThrows(IllegalArgumentException::class.java){CapabilityRules.resolve(rule.copy(actions=listOf(node.copy(contextKeyOverrides=mapOf("unknown" to "err"))))){definition}}
        assertEquals(22,TriggerRuntimeRequirements.minimum(listOf(rule)){definition})
    }
    @Test fun blankDictionaryOperandsKeepOmittedMeaning() {
        for(provider in DictionaryCapabilities.providers) {
            val op=provider.substringAfterLast('.')
            if(op !in setOf("create","set","setEntry","compareEntry"))continue
            val config=mapOf("name" to JsonPrimitive("dict"),"key" to JsonPrimitive("entry"),"value" to JsonPrimitive(""),"operation" to JsonPrimitive("EqualTo"))
            DictionaryCapabilities.validate(ScriptNode(provider=provider,configuration=config))
            assertEquals(if(op in setOf("create","set"))DictionaryKind.DICTIONARY else DictionaryKind.NULL,DictionaryCapabilities.literal(JsonPrimitive(""),op in setOf("create","set")).kind)
        }
        assertEquals(DictionaryKind.STRING,DictionaryCapabilities.literal(JsonPrimitive("\"null\""),false).kind)
        assertEquals(DictionaryKind.NULL,DictionaryCapabilities.literal(JsonPrimitive("null"),false).kind)
    }
    @Test fun everyCatalogProducerCanRenameEachEditableOutputAndRestoreItsContract() {
        for(definition in BuiltinCapabilities.definitions) {
            val fragment=if(definition.kind==CapabilityKind.TRIGGER)NodeFragment(definition.kind,trigger=TriggerInstance(spec=definition.trigger!!))
                else NodeFragment(definition.kind,node=definition.script!!)
            for(field in NodeContextRegistry.fields(fragment)) {
                if(field.editor==ContextNameEditor.INLINE)continue
                val changed=ContextOutputNames.rename(fragment,field,"renamed_${field.key}")
                val fields=NodeContextRegistry.fields(changed)
                assertTrue("${definition.id}:${field.key}",fields.any{it.key=="renamed_${field.key}" && it.type==field.type && it.nullable==field.nullable})
                assertFalse(fields.any{it.key==field.key})
                val restored=ContextOutputNames.rename(changed,fields.first{it.key=="renamed_${field.key}"},"")
                assertEquals(NodeContextRegistry.fields(fragment),NodeContextRegistry.fields(restored))
            }
        }
    }
    @Test fun namesAreSimultaneousAndRetainNullAndObjectIdentity() {
        val objectValue=Any()
        val original=mapOf("left" to objectValue,"right" to null)
        val mapped=ContextOutputNames.project(original,mapOf("left" to "right","right" to "left"))
        assertSame(objectValue,mapped["right"]);assertTrue(mapped.containsKey("left"));assertNull(mapped["left"])
        assertSame(original,ContextOutputNames.project(original,emptyMap()))
    }
    @Test fun collisionsReservedAndUnknownKeysAreRejected() {
        val fragment=NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(spec=TriggerSpec(ApplicationTriggers.PROCESS)))
        val field=NodeContextRegistry.fields(fragment).first{it.key=="packageName"}
        for(name in listOf("uid","context","__hukori_test","with space"))assertThrows(IllegalArgumentException::class.java){ContextOutputNames.rename(fragment,field,name)}
        assertThrows(IllegalArgumentException::class.java){ContextOutputNames.validate(fragment.copy(trigger=fragment.trigger!!.copy(contextKeyOverrides=mapOf("unknown" to "newKey"))))}
    }
    @Test fun multiTriggerValidationRejectsNewAmbiguityWithoutChangingOldRules() {
        val a=TriggerInstance(spec=TriggerSpec(ApplicationTriggers.PROCESS),contextKeyOverrides=mapOf("packageName" to "shared"))
        val b=a.copy(id="second",contextKeyOverrides=mapOf("uid" to "shared"))
        assertThrows(IllegalArgumentException::class.java){ContextOutputNames.validateRule(RuleDefinition(hook=null,triggers=listOf(a,b)))}
        ContextOutputNames.validateRule(RuleDefinition(hook=null,triggers=listOf(a,b.copy(contextKeyOverrides=a.contextKeyOverrides))))
    }
    @Test fun dialogFieldNamesRemainInTheirFieldEditorAndRuntimeRequirementsCoverNestedNodes() {
        val spec=DialogCapabilities.default(DialogKind.INPUT)
        val node=ScriptNode(provider=DialogCapabilities.provider(DialogKind.INPUT),configuration=DialogCapabilities.config(spec))
        assertEquals(ContextNameEditor.INLINE,NodeContextRegistry.fields(NodeFragment(CapabilityKind.ACTION,node=node)).first{it.key=="input1"}.editor)
        val shell=ScriptNode(language=Language.SHELL,contextKeyOverrides=mapOf("shellErr" to "errors"))
        val parent=node.copy(configuration=DialogCapabilities.config(spec.copy(buttons=listOf(DialogButton(actions=listOf(DialogActionStep(node=shell)))))))
        assertEquals(22,TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook=null,actions=listOf(parent)))){error("No component")})
    }
    @Test fun editIdentitiesSurviveChangingLabelsKeysAndListOrder() {
        val initial=DialogCapabilities.editorIds(DialogCapabilities.default(DialogKind.INPUT))
        val legacy=DialogSpec(items=listOf(DialogItem(title="Old")))
        assertEquals("",DialogCapabilities.editorIds(legacy).items.single().id)
        val field=initial.fields.single()
        val changed=initial.copy(fields=listOf(field.copy(key="renamed",label="Label")))
        assertEquals(field.editorId,DialogCapabilities.editorIds(changed).fields.single().editorId)
    }
}
