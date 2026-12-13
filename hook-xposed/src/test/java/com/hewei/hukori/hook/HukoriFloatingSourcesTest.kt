package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HukoriFloatingSourcesTest {
    private fun scenario(block: (File) -> Unit) {
        val root = Files.createTempDirectory("hukori-floating-sources").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }
    private fun archive(root: File, name: String, vararg entries: String) = File(root, name).apply {
        ZipOutputStream(outputStream()).use { zip ->
            entries.forEach { entry -> zip.putNextEntry(ZipEntry(entry)); zip.write(byteArrayOf(1)); zip.closeEntry() }
        }
    }
    @Test fun resourceSplitsRemainInInputIdentityWithoutInventingCodeLoading() = scenario { root ->
        val base = archive(root, "base.apk", "classes.dex")
        val resource = archive(root, "split.config.apk", "resources.arsc")
        val code = archive(root, "feature.apk", "classes2.dex")
        val library = archive(root, "shared.jar", "classes.dex")
        assertEquals(listOf(base, code, library, resource), HukoriFloatingSources.inputs(
            listOf(base.path, code.path, library.path), listOf(base.path, resource.path, code.path)))
        assertThrows(IllegalArgumentException::class.java) {
            HukoriFloatingSources.inputs(listOf(base.path), listOf(base.path, code.path))
        }
    }
    @Test fun duplicateMissingUnreadableOrUnrelatedInstalledSourcesAreRejected() = scenario { root ->
        val base = archive(root, "base.apk", "classes.dex")
        val resource = archive(root, "resource.apk", "resources.arsc")
        val broken = File(root, "broken.apk").apply { writeText("not a zip") }
        for (paths in listOf(listOf(base.path, File(root, "./base.apk").path),
            listOf(base.path, File(root, "missing.apk").path), listOf(resource.path))) {
            assertThrows(IllegalArgumentException::class.java) { HukoriFloatingSources.inputs(listOf(base.path), paths) }
        }
        assertThrows(java.util.zip.ZipException::class.java) {
            HukoriFloatingSources.inputs(listOf(base.path), listOf(base.path, broken.path))
        }
    }
}
