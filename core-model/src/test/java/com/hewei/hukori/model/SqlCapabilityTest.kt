package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SqlCapabilityTest {
    private fun node(vararg values:Pair<String,String>)=ScriptNode(provider=SqlCapability.PROVIDER,configuration=mapOf("path" to JsonPrimitive("/owned/test.db"))+values.map{it.first to JsonPrimitive(it.second)})
    @Test fun writeAndLiveTransformationBoundariesAreExplicit() {
        assertThrows(IllegalArgumentException::class.java){SqlCapability.validate(node("operation" to "execute"))}
        SqlCapability.validate(node("operation" to "execute","access" to "readWrite","live" to "true"))
        assertThrows(IllegalArgumentException::class.java){SqlCapability.validate(node("operation" to "rekey","access" to "readWrite","live" to "true"))}
        SqlCapability.validate(node("operation" to "convert","live" to "true","file" to "/owned/copy.db"))
    }
    @Test fun everyOperationHasTheRequiredEditorInputs() {
        for(operation in SqlCapability.operations){
            val fields=SqlCapability.fields(mapOf("operation" to JsonPrimitive(operation),"profile" to JsonPrimitive("sqlcipher1"),"targetProfile" to JsonPrimitive("sqlcipher4"))).map{it.key}
            assertTrue(operation,fields.containsAll(listOf("operation","path","profile","secret","cipher","root","live")))
            if(operation in setOf("backup","convert"))assertTrue(fields.containsAll(listOf("file","targetProfile","targetSecret","targetCipher")))
            if(operation=="batch")assertTrue(fields.containsAll(listOf("sql","rows")))
        }
    }
    @Test fun catalogAndOutputsDoNotChangeScriptContracts() {
        assertEquals(1,BuiltinCapabilities.definitions.count{it.script?.provider==SqlCapability.PROVIDER})
        assertEquals("SQL 数据库",NodeFragment(CapabilityKind.ACTION,node=node()).title)
    }
}
