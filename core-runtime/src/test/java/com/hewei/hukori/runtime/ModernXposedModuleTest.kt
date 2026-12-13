package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ModernXposedModuleTest {
    private fun inspect(path: String, content: String): Boolean {
        val file = Files.createTempFile("hukori-module-", ".apk").toFile()
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry(path)); zip.write(content.toByteArray()); zip.closeEntry()
            }
            return ModernXposedModule.contains(file)
        } finally { check(file.delete()) }
    }
    @Test fun acceptsOfficialMetadataWithoutExecutingCode() {
        assertTrue(inspect("META-INF/xposed/module.prop", "minApiVersion=100\ntargetApiVersion=102\nstaticScope=false\n"))
        assertFalse(inspect("assets/xposed_init", "malicious.Class"))
        assertFalse(inspect("META-INF/xposed/module.prop", "minApiVersion=100\ntargetApiVersion=102\nbad=\\uZZZZ"))
        assertFalse(inspect("META-INF/xposed/module.prop", "minApiVersion=no\ntargetApiVersion=102"))
        assertFalse(inspect("META-INF/xposed/module.prop", "minApiVersion=102\ntargetApiVersion=100"))
        assertFalse(inspect("META-INF/xposed/module.prop", "#".repeat(20000)))
    }
}
