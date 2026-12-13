package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], manifest=Config.NONE)
class ApplicationServiceControlsTest {
    @Test fun fullIntentPreservesComponentDataMimeFlagsAndAllTypedExtras() {
        val values=mapOf<String,Any>("s" to "text", "b" to true, "i" to Int.MIN_VALUE, "l" to Long.MAX_VALUE,
            "f" to 1.5f, "d" to 2.5, "ss" to arrayOf("a","b"), "bs" to booleanArrayOf(false,true),
            "is" to intArrayOf(-1,2), "ls" to longArrayOf(Long.MAX_VALUE), "fs" to floatArrayOf(1.25f), "ds" to doubleArrayOf(2.25))
        val intent=ApplicationIntentControls.createIntent(ApplicationIntent(ApplicationServices.component("com.test.app/.Service"),
            "test.ACTION","content://test/path","text/plain",listOf("test.CATEGORY"),0x10000000,values))
        assertEquals("com.test.app.Service",intent.component!!.className)
        assertEquals("content://test/path",intent.data.toString());assertEquals("text/plain",intent.type)
        assertEquals("test.ACTION",intent.action);assertEquals(setOf("test.CATEGORY"),intent.categories);assertEquals(0x10000000,intent.flags)
        assertEquals("text",intent.getStringExtra("s"));assertTrue(intent.getBooleanExtra("b",false))
        assertEquals(Int.MIN_VALUE,intent.getIntExtra("i",0));assertEquals(Long.MAX_VALUE,intent.getLongExtra("l",0))
        assertEquals(1.5f,intent.getFloatExtra("f",0f),0f);assertEquals(2.5,intent.getDoubleExtra("d",0.0),0.0)
        assertArrayEquals(arrayOf("a","b"),intent.getStringArrayExtra("ss"));assertArrayEquals(booleanArrayOf(false,true),intent.getBooleanArrayExtra("bs"))
        assertArrayEquals(intArrayOf(-1,2),intent.getIntArrayExtra("is"));assertArrayEquals(longArrayOf(Long.MAX_VALUE),intent.getLongArrayExtra("ls"))
        assertArrayEquals(floatArrayOf(1.25f),intent.getFloatArrayExtra("fs"),0f);assertArrayEquals(doubleArrayOf(2.25),intent.getDoubleArrayExtra("ds"),0.0)
    }
    @Test fun aggregateNoOpAndPartialResultsKeepSubmissionCertainty() {
        val none=applicationServiceBatch(10,listOf("a","b"),RunToken()) { _,_->mapOf("status" to "NO_OP") } as Map<*,*>
        assertEquals("NO_OP",none["status"])
        val failure=assertThrows(ApplicationActionFailure::class.java) {
            applicationServiceBatch(10,listOf("a","b","c"),RunToken()) { name,submitted ->
                when(name) { "a" -> { submitted();mapOf("status" to "SUBMITTED") }
                    "b" -> { submitted();throw SecurityException("denied") }
                    else -> { submitted();error("reply lost") } }
            }
        }
        val items=failure.output["items"] as List<*>
        assertEquals(listOf("SUBMITTED","REJECTED","UNKNOWN"),items.map { (it as Map<*,*>)["status"] })
        assertEquals(10,failure.output["userId"])
    }
    @Test fun focusResultKeepsItemsAndRepeatedRequestIsNoOp() {
        val resources = ExecutionResources()
        val token = RunToken(executionResources=resources)
        val focus = ApplicationAudioFocus(org.robolectric.RuntimeEnvironment.getApplication(), 0, { _, work -> work() }, { null })
        fun execute(operation: String): Map<*, *> = focus.execute(ApplicationServices.parse(ScriptNode(
            provider=ApplicationServices.FOCUS,
            configuration=mapOf("operation" to kotlinx.serialization.json.JsonPrimitive(operation))
        )), token) as Map<*, *>
        try {
            val first = execute("REQUEST")
            assertEquals("COMPLETED", first["status"])
            assertEquals("COMPLETED", ((first["items"] as List<*>).single() as Map<*, *>)["status"])
            assertEquals("NO_OP", execute("REQUEST")["status"])
            assertEquals("COMPLETED", execute("RELEASE")["status"])
            assertEquals("NO_OP", execute("RELEASE")["status"])
            assertTrue(focus.empty)
            repeat(150) { assertEquals("COMPLETED", execute("REQUEST")["status"]); execute("RELEASE") }
            execute("REQUEST"); resources.close(); assertTrue(focus.empty)
        } finally { resources.close(); focus.close() }
    }

}
