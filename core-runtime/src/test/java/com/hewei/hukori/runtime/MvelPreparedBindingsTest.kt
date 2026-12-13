package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class MvelPreparedBindingsTest {
    private class Bindings(val data:MutableMap<String,Any?>):AbstractMap<String,Any?>() {
        var enumerations=0
        override val entries:Set<Map.Entry<String,Any?>> get() {enumerations++;return data.entries}
        override val size:Int get()=data.size
        override fun get(key:String)=data[key]
        override fun containsKey(key:String)=data.containsKey(key)
    }
    @Test fun preparedLiteralDoesNotReadIrrelevantBindings() {
        MvelEngine().use {engine ->
            val bindings=object:AbstractMap<String,Any?>() {
                override val entries:Set<Map.Entry<String,Any?>> get()=error("literal must not inspect bindings")
                override val size:Int get()=error("literal must not inspect binding size")
            }
            for((source,expected) in listOf("true" to true,"7" to 7,"'value'" to "value","null" to null)) {
                engine.prepare(source).use {script ->
                    assertEquals(expected,script.execute(bindings,RunToken()))
                    assertEquals(expected,script.execute(bindings,RunToken()))
                    assertThrows(CancellationException::class.java) {script.execute(bindings,RunToken().apply {cancelled=true})}
                }
            }
        }
    }
    @Test fun unchangedShapeIsReusedWhileValuesRemainFresh() {
        MvelEngine().use {engine ->
            engine.prepare("value").use {script ->
                val bindings=Bindings(linkedMapOf("value" to 1,"unused" to null))
                assertEquals(1,script.execute(bindings,RunToken()))
                // MVEL copies the input once; another enumeration would be the
                // unnecessary type-shape rebuild, even though values changed.
                bindings.enumerations=0;bindings.data["value"]=9
                assertEquals(9,script.execute(bindings,RunToken()))
                assertEquals(1,bindings.enumerations)
                assertEquals(1,engine.diagnostics().size)
            }
        }
    }
    @Test fun nullNamesTypeChangesAndAddedOrRemovedBindingsRebuildShape() {
        MvelEngine().use {engine ->
            engine.prepare("value").use {script ->
                val bindings=Bindings(linkedMapOf("value" to 1,"absent" to null))
                assertEquals(1,script.execute(bindings,RunToken()))
                bindings.data.remove("absent");bindings.data["different"]=null
                assertEquals(1,script.execute(bindings,RunToken()))
                assertEquals(2,engine.diagnostics().size)
                bindings.data["value"]=2L;assertEquals(2L,script.execute(bindings,RunToken()))
                bindings.data["value"]="text";assertEquals("text",script.execute(bindings,RunToken()))
                bindings.data["value"]=null;assertNull(script.execute(bindings,RunToken()))
                bindings.data["added"]=true;assertNull(script.execute(bindings,RunToken()))
                bindings.data.remove("added");assertNull(script.execute(bindings,RunToken()))
                assertEquals(6,engine.diagnostics().size)
            }
        }
    }
    @Test fun closedHandleRetainsExistingFallbackWithoutReopeningProfile() {
        MvelEngine().use {engine ->
            val script=engine.prepare("value")
            assertEquals(1,script.execute(mapOf("value" to 1),RunToken()))
            script.close();assertTrue(engine.diagnostics().isEmpty())
            assertEquals("later",script.execute(mapOf("value" to "later"),RunToken()))
            assertTrue(engine.diagnostics().isEmpty())
        }
    }
}
