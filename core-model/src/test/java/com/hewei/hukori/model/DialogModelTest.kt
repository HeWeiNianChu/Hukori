package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class DialogModelTest {
    private val source=object:InputReferences.Source {
        override fun names(kind:InputReferences.Kind)=emptyList<String>()
        override fun get(kind:InputReferences.Kind,name:String):InputReferences.Value?=if(name=="rows")InputReferences.Value(listOf(mapOf("name" to "Android","version" to 16,"__value" to "android","selected" to true)))else null
    }
    @Test fun exampleAndStructuredReferencePreserveTypesAndInitialSelection() {
        for(input in listOf(DialogSource(DialogSourceKind.REFERENCE,"{rows}"),DialogSource(DialogSourceKind.JSON,"""[{"name":"Android","version":16,"__value":"android","__icon":"android-fill","selected":true}]"""))) {
            val spec=DialogCapabilities.resolve(DialogSpec(kind=DialogKind.LIST,source=input,multiple=true),source)
            assertEquals(listOf(0),DialogCapabilities.initialIndices(spec));assertEquals("Android",spec.items[0].title)
            val result=DialogCapabilities.result(spec,DialogReply("confirmed","ok",listOf(0)))
            assertEquals(listOf("android"),result.data["values"])
            assertEquals(16L,((result.data["items"] as List<*>)[0] as Map<*,*>)["version"])
            assertEquals("android",ReferencePaths.binding(result.outputs(""),"selectedItems[0]")?.value)
            assertEquals(16L,ReferencePaths.binding(result.outputs(""),"dialogResult.items[0].version")?.value)
        }
    }
    @Test fun onlyExplicitConfirmationSubmitsAndCancelClearsAliases() {
        val spec=DialogSpec(kind=DialogKind.INPUT,timeoutMode=DialogTimeoutMode.FIXED,timeoutMs=100,fields=listOf(DialogField(key="name",initial=JsonPrimitive("old"))))
        for(reason in listOf("back","outside","timeout","cancelled")) {
            val result=DialogCapabilities.result(spec,DialogReply(reason,if(reason=="cancelled")"cancel" else "",fields=mapOf("name" to JsonPrimitive("draft"))))
            assertTrue((result.data["fields"] as Map<*,*>).isEmpty());assertNull(result.outputs("")["name"])
        }
        assertThrows(IllegalArgumentException::class.java) { DialogCapabilities.result(spec,DialogReply("confirmed",fields=mapOf("name" to JsonPrimitive("draft")))) }
    }
    @Test fun defaultsValidationAndPasswordsAreTypedAndRedacted() {
        val spec=DialogSpec(kind=DialogKind.INPUT,fields=listOf(DialogField("count",kind=DialogFieldKind.INTEGER,initial=JsonPrimitive("42"),required=true),DialogField("enabled",kind=DialogFieldKind.SWITCH),DialogField("password",kind=DialogFieldKind.PASSWORD,required=true)))
        assertThrows(IllegalArgumentException::class.java) { DialogCapabilities.result(spec,DialogReply("confirmed","ok")) }
        val result=DialogCapabilities.result(spec,DialogReply("confirmed","ok",fields=mapOf("password" to JsonPrimitive("secret"))))
        assertEquals(42L,result.outputs("")["count"]);assertEquals(false,result.outputs("")["enabled"])
        assertFalse(result.redacted(result.outputs("")).toString().contains("secret"))
        assertThrows(IllegalArgumentException::class.java) { DialogCapabilities.validate(spec.copy(fields=spec.fields+spec.fields[0])) }
    }
    @Test fun selectionKeepsDataOrderAndDisabledItemsCannotBeSubmitted() {
        val spec=DialogSpec(kind=DialogKind.LIST,multiple=true,items=listOf(DialogItem("a","A",value=JsonPrimitive(1)),DialogItem("b","B",value=JsonPrimitive(2)),DialogItem("c","C",enabled=false)))
        assertEquals(listOf(1L,2L),DialogCapabilities.result(spec,DialogReply("confirmed","ok",listOf(1,0,1))).data["values"])
        assertThrows(IllegalArgumentException::class.java) {DialogCapabilities.result(spec,DialogReply("confirmed","ok",listOf(2)))}
    }
    @Test fun literalDelimiterAndFullSpecRoundTrip() {
        val spec=DialogCapabilities.resolve(DialogSpec(kind=DialogKind.LIST,source=DialogSource(DialogSourceKind.TEXT,"a||b|",delimiter="|")),source)
        assertEquals(listOf("a","","b",""),spec.items.map {it.title})
        DialogKind.entries.forEach { kind->val original=DialogCapabilities.default(kind);val node=ScriptNode(provider=DialogCapabilities.provider(kind),configuration=DialogCapabilities.config(original));assertEquals(original,DialogCapabilities.parse(node)) }
    }
    @Test fun nestedActionsAreResolvedAndReferencesAreRetained() {
        val child=ScriptNode(component=CapabilityRef("demo",1))
        val spec=DialogSpec(buttons=listOf(DialogButton(actions=listOf(DialogActionStep(node=child)))))
        val rule=RuleDefinition(hook=null,actions=listOf(ScriptNode(provider=DialogCapabilities.provider(DialogKind.ALERT),configuration=DialogCapabilities.config(spec))))
        assertEquals(listOf(CapabilityRef("demo",1)),rule.componentRefs())
        val resolved=CapabilityRules.resolve(rule){CapabilityDefinition(id="demo",script=ScriptNode(source="41+1"))}
        assertEquals("41+1",DialogCapabilities.actions(DialogCapabilities.parse(resolved.actions.single())).single().node!!.source)
    }
    @Test fun importRemapsBoundCommandsAndNestedNodeIds() {
        val child=RuleDefinition(id="child",name="Child",hook=null,actions=listOf(ScriptNode(source="42")))
        val spec=DialogSpec(buttons=listOf(DialogButton(actions=listOf(DialogActionStep(commandId="child"),DialogActionStep(node=ScriptNode(id="nested",source="1"))))))
        val parent=RuleDefinition(id="parent",name="Parent",hook=null,actions=listOf(ScriptNode(provider=DialogCapabilities.provider(DialogKind.ALERT),configuration=DialogCapabilities.config(spec))))
        val imported=CommandTransfer.materialize(CommandTransfer.parse(CommandTransfer.export(listOf(parent,child))))
        val copiedParent=imported.rules.first{it.name=="Parent"};val copiedChild=imported.rules.first{it.name=="Child"}
        val actions=DialogCapabilities.actions(DialogCapabilities.parse(copiedParent.actions.single()))
        assertEquals(copiedChild.id,actions[0].commandId);assertNotEquals("nested",actions[1].node!!.id)
    }

    @Test fun explicitFontSizeIsBoundedAndSurvivesSerialization() {
        val spec=DialogSpec(style=DialogStyle(fontSizeSp=22f,fontScale=1.2f))
        DialogCapabilities.validate(spec)
        val node=ScriptNode(provider=DialogCapabilities.provider(DialogKind.ALERT),configuration=DialogCapabilities.config(spec))
        assertEquals(spec,DialogCapabilities.parse(node))
        listOf(Float.NaN,Float.POSITIVE_INFINITY,-1f,3f,97f).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { DialogCapabilities.validate(spec.copy(style=spec.style.copy(fontSizeSp=invalid))) }
        }
    }

    @Test fun jsonPreviewAndComponentContextDescribeConfiguredFields() {
        val spec=DialogSpec(kind=DialogKind.INPUT,source=DialogSource(DialogSourceKind.JSON,"""{"fields":[{"key":"account","label":"账号","kind":"TEXT"}]}"""))
        assertEquals("account",DialogCapabilities.preview(spec).fields.single().key)
        val definition=CapabilityDefinition(id="dialog-form",script=ScriptNode(provider=DialogCapabilities.provider(DialogKind.INPUT)))
        val fragment=NodeFragment(CapabilityKind.ACTION,node=ScriptNode(component=CapabilityRef(definition.id,1,DialogCapabilities.config(spec))))
        assertTrue(NodeContextRegistry.fields(fragment,definition).any { it.key=="account" })
    }

}
