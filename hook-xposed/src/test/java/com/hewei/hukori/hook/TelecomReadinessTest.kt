package com.hewei.hukori.hook

import com.hewei.hukori.discovery.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TelecomReadinessTest {
    private fun scenario(block: (File, File) -> Unit) {
        val root = Files.createTempDirectory("hukori-ready-test-").toFile()
        try {
            val input = File(root, "services.dex").apply { writeBytes("dex\n039\u0000".toByteArray() + ByteArray(104)) }
            block(root, input)
        } finally { root.deleteRecursively() }
    }
    private fun loader(visible: Set<String>) = object : ClassLoader(javaClass.classLoader) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (name.startsWith("com.android.server.telecom.TelecomLoaderService$") && name !in visible)
                throw ClassNotFoundException(name)
            return super.loadClass(name, resolve)
        }
    }
    @Test fun bothRealNamesUseExactAnchoredQueryAndActualDeclaringLoader() = scenario { root, input ->
        TelecomReadiness.variants.forEachIndexed { index, spec ->
            val queries = ArrayList<SystemMethodQuery>()
            val resolver = SystemDexResolver(File(root, "cache$index")) { _, q -> queries += q; listOf(spec) }
            val methods = SystemSourceMethods(loader(setOf(spec.owner)), resolver, { "unknown-build" }) { actual ->
                assertSame(javaClass.classLoader, actual); listOf(input)
            }
            val method = TelecomReadiness.resolve(methods)
            assertEquals(spec.owner, method.declaringClass.name)
            val query = queries.single()
            assertEquals("telecom.ready/2", query.id)
            assertEquals(listOf("telecom"), query.strings)
            assertEquals(listOf(listOf("android.content.ComponentName", "android.os.IBinder")), query.parameters)
            assertEquals("void", query.returnType)
            TelecomReadiness.resolve(methods)
            assertEquals(1, queries.size)
            input.appendBytes(byteArrayOf(index.toByte()))
            TelecomReadiness.resolve(methods)
            assertEquals(2, queries.size)
        }
    }
    @Test fun absentAndAmbiguousOwnersNeverScanOrPickFirst() = scenario { root, input ->
        for (visible in listOf(emptySet(), TelecomReadiness.variants.map { it.owner }.toSet())) {
            val methods = SystemSourceMethods(loader(visible), SystemDexResolver(File(root, "cache")) { _, _ ->
                error("must not scan unresolved owners")
            }, { "fixture" }) { listOf(input) }
            val failure = assertThrows(IllegalStateException::class.java) { TelecomReadiness.resolve(methods) }
            assertTrue(failure.message!!.startsWith(if (visible.isEmpty()) "method_not_found" else "ambiguous_method"))
        }
    }
    @Test fun duplicateDexDefinitionsAndMissingBodyDoNotBecomeAReadyMethod() = scenario { root, input ->
        val spec = TelecomReadiness.variants.last()
        for (count in listOf(0, 2)) {
            val methods = SystemSourceMethods(loader(setOf(spec.owner)), SystemDexResolver(File(root, "cache$count")) { _, _ ->
                List(count) { spec }
            }, { "fixture" }) { listOf(input) }
            assertThrows(IllegalStateException::class.java) { TelecomReadiness.resolve(methods) }
        }
    }
}
