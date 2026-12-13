package com.hewei.hukori.runtime

import com.hewei.hukori.model.Language
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ScriptDiagnosticsTest {
    @Test fun javascriptUsesRuntimeSyntaxAndReportsCoordinates() {
        assertTrue(ScriptDiagnostics.check(Language.JS, "var n = 2;\nconsole.log(n);").none { !it.warning })
        val failure=ScriptDiagnostics.check(Language.JS, "var n = 2;\nvar = ;")
        assertTrue(failure.any { !it.warning && it.line == 2 })
    }
    @Test fun diagnosticsNeverExecuteCode() {
        val key="hukori.diagnostics.test"
        System.clearProperty(key)
        ScriptDiagnostics.check(Language.JS,"java.lang.System.setProperty('$key', 'executed');")
        ScriptDiagnostics.check(Language.MVEL,"java.lang.System.setProperty('$key', 'executed')")
        assertNull(System.getProperty(key))
        val output=File.createTempFile("hukori-diagnostics-", ".sentinel").apply{delete()}
        try {
            assertTrue(ScriptDiagnostics.check(Language.SHELL,"printf executed > '${output.path}'").isEmpty())
            assertFalse(output.exists())
        }finally{output.delete()}
    }
    @Test fun mvelTargetTypesAreInformationalAndMalformedSyntaxIsAnError() {
        assertTrue(ScriptDiagnostics.check(Language.MVEL,"1 + 2").none{!it.warning})
        val unknown=ScriptDiagnostics.check(Language.MVEL,"import unavailable.target.Type; Type.value()")
        assertTrue(unknown.toString(),unknown.all{it.warning})
        assertTrue(ScriptDiagnostics.check(Language.MVEL,"if (true) {").any{!it.warning})
    }
    @Test fun shellChecksSyntaxAndLongTextIsPreserved() {
        assertTrue(ScriptDiagnostics.check(Language.SHELL,"if true; then\necho yes\nfi").isEmpty())
        assertTrue(ScriptDiagnostics.check(Language.SHELL,"if true; then\necho yes").any{!it.warning})
        val source="x".repeat(32769)
        assertTrue(ScriptDiagnostics.check(Language.JS,source).single().message.contains("32,768"))
        assertEquals(32769,source.length)
        assertNotEquals(ScriptDiagnostics.fingerprint("a"),ScriptDiagnostics.fingerprint("b"))
    }
    @Test fun fingerprintsRetainUtf8AndLeadingZeroHexBytes() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", ScriptDiagnostics.fingerprint(""))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", ScriptDiagnostics.fingerprint("abc"))
        assertEquals("923aa39edfe83a8353f512f4d70e37cd246b0e470fd7ce0c722f7549fc1b160e", ScriptDiagnostics.fingerprint("应弦\u0000\nHukori🔔"))
    }

}
