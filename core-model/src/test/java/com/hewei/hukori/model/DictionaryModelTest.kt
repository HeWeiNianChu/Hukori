package com.hewei.hukori.model

import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger

class DictionaryModelTest {
    @Test fun existingOrdinalsStayStableAndNestedValuesRoundTrip() {
        assertEquals(listOf("STRING","INT64","BOOLEAN","OBJECT"),VariableType.entries.take(4).map{it.name})
        assertEquals(7,VariableKind.DICTIONARY.ordinal)
        val source=mapOf("text" to "你好", "large" to Long.MAX_VALUE, "mixed" to listOf("a",9L,true,null,mapOf("child" to false)))
        val value=VariableValues.encode(VariableKind.DICTIONARY,source)
        val restored=Wire.json.decodeFromString<VariableValue>(Wire.json.encodeToString(value))
        assertEquals(source,VariableValues.decode(restored))
        val js=DictionaryValues.decode(restored.dictionary!!,true) as Map<*,*>
        assertEquals(BigInteger.valueOf(Long.MAX_VALUE),js["large"])
        assertEquals(BigInteger.valueOf(9),(js["mixed"] as List<*>)[1])
    }
    @Test fun nullMissingEmptyAndUnsetHaveDifferentConditions() {
        val root=DictionaryValues.encode(mapOf("null" to null,"object" to DictionaryValues.objectValue(null),"empty" to emptyMap<String,Any>()))
        assertTrue(DictionaryValues.compare(root.entries["null"],"HasBeenSet",null))
        assertTrue(DictionaryValues.compare(root.entries["null"],"IsEmpty",null))
        assertTrue(DictionaryValues.compare(root.entries["object"],"NotSet",null))
        assertTrue(DictionaryValues.compare(null,"IsNotExists",null))
        assertFalse(DictionaryValues.compare(null,"NotSet",null))
        assertTrue(DictionaryValues.compare(root.entries["empty"],"IsEmpty",null))
        assertTrue(VariableOperations.compare(VariableKind.DICTIONARY.empty(),null,"NotSet",null))
        assertTrue(VariableOperations.compare(VariableKind.DICTIONARY.empty(),null,"IsExists",null))
    }
    @Test fun snapshotsRejectMutationAndReuseUntouchedNodes() {
        val root=DictionaryValues.encode(mapOf("a" to listOf(1L),"b" to true))
        val next=DictionaryValues.put(root,"b",DictionaryValues.encode(false))
        assertSame(root.entries["a"],next.entries["a"])
        assertSame(DictionaryValues.decode(root),DictionaryValues.decode(root))
        @Suppress("UNCHECKED_CAST") val map=DictionaryValues.decode(root) as java.util.Map<String,Any?>
        assertThrows(UnsupportedOperationException::class.java){map.put("bad",1)}
        @Suppress("UNCHECKED_CAST") val list=map.get("a") as java.util.List<Any?>
        assertThrows(UnsupportedOperationException::class.java){list.add(2)}
        assertEquals(true,map.get("b"))
    }
    @Test fun objectInstancesBecomeUnsetDeclarationsOnShareDuplicateAndReload() {
        val instance=Any();val value=VariableValues.encode(VariableKind.DICTIONARY,mapOf("objects" to listOf(instance,instance)))
        assertEquals(2,DictionaryValues.objects(value.dictionary))
        val durable=VariableValues.durable(value)
        assertEquals(0,DictionaryValues.objects(durable.dictionary))
        assertFalse(durable.dictionary!!.entries.getValue("objects").items[0].isSet)
        val rule=RuleDefinition(hook=null,commandParameters=mapOf("dict" to value))
        for(copy in listOf(rule.duplicate(),CommandTransfer.parse(CommandTransfer.export(listOf(rule))).rules.single())) {
            val node=copy.commandParameters.getValue("dict").dictionary!!.entries.getValue("objects").items[0]
            assertEquals(DictionaryKind.OBJECT,node.kind);assertFalse(node.isSet);assertNull(node.instance)
        }
    }
    @Test fun strictInputValidationRejectsCyclesOverflowAndMalformedDeclarations() {
        for(input in listOf(1.5,Double.NaN,9007199254740992.0,BigInteger.ONE.shiftLeft(63),mapOf(1 to "a")))assertThrows(Exception::class.java){DictionaryValues.encode(input)}
        assertThrows(IllegalArgumentException::class.java){CommandTransfer.parse("[".repeat(129)+"0"+"]".repeat(129))}
        val cycle=mutableMapOf<String,Any?>();cycle["self"]=cycle
        assertThrows(IllegalArgumentException::class.java){DictionaryValues.encode(cycle)}
        assertThrows(IllegalArgumentException::class.java){DictionaryValues.fromJson("[".repeat(33)+"0"+"]".repeat(33))}
        assertThrows(IllegalArgumentException::class.java){DictionaryValues.encode(mapOf("bad\n" to 1))}
        assertThrows(IllegalArgumentException::class.java){DictionaryValues.freeze(DictionaryValue(DictionaryKind.STRING,items=listOf(DictionaryValue(DictionaryKind.NULL))))}
    }
    @Test fun deepEqualityAndContainsPreserveStrictTypesAndIdentity() {
        val root=DictionaryValues.encode(mapOf("a" to listOf(1L,true)))
        assertTrue(DictionaryValues.compare(root,"EqualTo",mapOf("a" to listOf(1L,true))))
        assertFalse(DictionaryValues.compare(root,"EqualTo",mapOf("a" to listOf("1",true))))
        assertTrue(DictionaryValues.compare(root,"Contains","a"))
        assertTrue(DictionaryValues.compare(root.entries["a"],"Contains",listOf(1L,true)))
        assertFalse(DictionaryValues.compare(root.entries["a"],"DoesNotContain",listOf(1L,"missing")))
        val one=java.util.concurrent.atomic.AtomicInteger(1);val two=java.util.concurrent.atomic.AtomicInteger(1)
        assertTrue(DictionaryValues.compare(DictionaryValues.objectValue(one),"SameInstance",one))
        assertFalse(DictionaryValues.compare(DictionaryValues.objectValue(one),"SameInstance",two))
        assertTrue(DictionaryValues.compare(DictionaryValues.encode(Long.MAX_VALUE),"GreaterThan",DictionaryValues.encode(Long.MAX_VALUE-1)))
    }
    @Test fun allDictionaryCapabilitiesHaveAccurateOutputsAndValidation() {
        for(d in DictionaryCapabilities.definitions) {
            CapabilityRules.validate(d)
            val op=d.script!!.provider.substringAfterLast('.')
            val fields=NodeContextRegistry.fields(NodeFragment(d.kind,node=d.script!!))
            assertEquals(when(op){"get"->"Map";"getEntry"->"Object";"listKeys"->"List<String>";"size"->"Long";else->"Boolean"},fields.single().type)
        }
    }
}
