package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemDexResolver
import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.discovery.SystemMethodQuery
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SystemSourceLoadingTest {
    class Target { fun committed(value: Int): Boolean = value != 0 }
    private val descriptor = SystemMethodDescriptor(Target::class.java.name, "committed", listOf("int"), "boolean")
    private val query = SystemMethodQuery("source-loading", descriptor.owner, descriptor.name, descriptor.result, listOf(descriptor.parameters))
    private fun archive(root: File, name: String) = File(root, name).also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write("dex\n039\u0000".toByteArray() + ByteArray(104))
            zip.closeEntry()
        }
    }
    @Test fun realDeclaringLoaderAndInputsAdmitAnUnlabelledBuild() {
        val root = Files.createTempDirectory("hukori-source-loading").toFile()
        try {
            val source = archive(root, "any-future-module.jar")
            val expected = Target::class.java.classLoader!!
            val resolver = SystemDexResolver(File(root, "cache")) { _, _ -> listOf(descriptor) }
            val methods = SystemSourceMethods(expected, resolver, { "" }, { actual ->
                assertSame(expected, actual); listOf(source)
            })
            assertEquals(true, methods.service(query).invoke(Target(), 1))
            assertEquals(false, methods.prepare(listOf(descriptor)).getValue(descriptor).getOrThrow().invoke(Target(), 0))
            val foreign = archive(root, "foreign.jar")
            assertTrue(assertThrows(IllegalStateException::class.java) {
                methods.resolve(query, listOf(foreign), expected, expected)
            }.message!!.contains("dex_loader_mismatch"))
            val duplicate = SystemSourceMethods(expected, resolver, { "future-build" }, { listOf(source, foreign) })
            assertTrue(assertThrows(IllegalStateException::class.java) { duplicate.service(query) }.message!!.contains("ambiguous_method"))
        } finally { root.deleteRecursively() }
    }
    @Test fun optionalSourceOnlyIgnoresACompletedZeroMatchScan() {
        val root = Files.createTempDirectory("hukori-optional-source").toFile()
        try {
            val source = archive(root, "source.jar")
            val loader = Target::class.java.classLoader!!
            fun methods(results: () -> List<SystemMethodDescriptor>) = SystemSourceMethods(loader,
                SystemDexResolver(File(root, "cache")) { _, _ -> results() }, { "unknown" }, { listOf(source) })
            assertNull(methods { emptyList() }.resolveOrNull(query, listOf(source), loader, loader))
            assertTrue(assertThrows(IllegalStateException::class.java) {
                methods { listOf(descriptor, descriptor) }.resolveOrNull(query, listOf(source), loader, loader)
            }.message!!.contains("ambiguous_method"))
            val failure = IllegalStateException("scan failed")
            assertSame(failure, assertThrows(IllegalStateException::class.java) {
                methods { throw failure }.resolveOrNull(query, listOf(source), loader, loader)
            })
        } finally { root.deleteRecursively() }
    }
}
