package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test
import org.mozilla.javascript.Context
import java.math.BigInteger

class SqlInputsTest {
    @Test fun jsObjectsArraysNullAndBigIntegersKeepTheirTypes() {
        Context.enter().use { cx ->
            val scope=cx.initStandardObjects()
            val raw=cx.evaluateString(scope,"({key:'密钥', args:[null, 42, 1.25, 9007199254740993n]})","sql-input",1,null)
            val map=SqlInputs.normalize(raw) as Map<*,*>
            assertEquals("密钥",map["key"])
            assertEquals(listOf(null,42L,1.25,9007199254740993L),map["args"])
        }
    }
    @Test fun unsafeJsNumbersAreRejectedBeforeTheyReachSql() {
        assertThrows(IllegalArgumentException::class.java){SqlInputs.normalize(9007199254740992.0)}
        assertThrows(IllegalArgumentException::class.java){SqlInputs.normalize(Double.NaN)}
        assertEquals(9007199254740993L,SqlInputs.normalize(9007199254740993L))
    }
    @Test fun cyclicScriptConfigurationFailsWithoutStackOverflow() {
        val map=mutableMapOf<String,Any?>();map["self"]=map
        assertThrows(IllegalArgumentException::class.java){SqlInputs.normalize(map)}
    }
    @Test fun binaryParametersDoNotBecomeStringsOrNumberLists() {
        val bytes=byteArrayOf(0,1,-1);assertSame(bytes,SqlInputs.normalize(bytes))
        assertEquals(mapOf("access" to "readWrite"),SqlInputs.normalize(mapOf("access" to "readWrite")))
    }
}
