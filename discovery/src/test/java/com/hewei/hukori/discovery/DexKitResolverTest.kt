package com.hewei.hukori.discovery

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DexKitResolverTest {
    private val method = SystemMethodDescriptor("example.Target", "call", listOf("int"), "boolean")
    private val spec = HookSpec(packageName = "example.target", processName = "example.target", matchString = "unique feature")
    private fun archive(root: File, name: String, entries: List<Pair<String, ByteArray>>): File = File(root, name).also { file ->
        ZipOutputStream(file.outputStream()).use { zip -> entries.forEach { (name, bytes) ->
            zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
        } }
    }
    private fun dex(value: Int = 1) = "dex\n039\u0000".toByteArray() + ByteArray(104) + value.toByte()
    private fun scenario(block: (File) -> Unit) {
        val root = Files.createTempDirectory("hukori-app-dex-test").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }
    private fun DexKitResolver.query(paths: List<File>, current: HookSpec = spec, version: Long = 1): HookSpec =
        Wire.json.decodeFromString(resolve(Wire.json.encodeToString(current), paths.map { it.path }.toTypedArray(), version))

    @Test fun streamPrefilterCoversChunkBoundariesAndKeepsUnknownEncodings() = scenario { root ->
        val feature = "aabaaab.unique.feature"
        val source = File(root, "input.dex")
        val bytes = ByteArray(70_000)
        "dex\n039\u0000".toByteArray().copyInto(bytes)
        java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(32, bytes.size)
        feature.toByteArray().copyInto(bytes, 112 + 65_536 - 7)
        source.writeBytes(bytes)
        assertTrue(DexInputs.capture(listOf(source), 1, feature).entries.single().mayContainFeature)
        assertFalse(DexInputs.capture(listOf(source), 1, "absent.feature").entries.single().mayContainFeature)
        assertTrue(DexInputs.capture(listOf(source), 1, "中文特征").entries.single().mayContainFeature)
        java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(32, 112)
        source.writeBytes(bytes)
        assertTrue(DexInputs.capture(listOf(source), 1, "absent.feature").entries.single().mayContainFeature)
        assertNull(DexFeatureSearch.forFeature("x\u0000y"))
    }
    @Test fun bytePrefilterAgreesWithReferenceSearchAcrossOffsetsAndOverlappingPrefixes() {
        val random = java.util.Random(42)
        repeat(200) { iteration ->
            val bytes = ByteArray(1024).also(random::nextBytes)
            val feature = if (iteration % 2 == 0) "aabaaab" else "unique.feature"
            if (iteration % 3 != 0) feature.toByteArray().copyInto(bytes, random.nextInt(990))
            assertEquals(String(bytes, Charsets.ISO_8859_1).contains(feature), DexFeatureSearch.forFeature(feature)!!.contains(bytes))
        }
    }
    @Test fun batchesRemainBoundedAndKeepOriginalSourceOrder() {
        val sizes = listOf(3L, 7L, 12L, 1L, 4L)
        val inputs = sizes.mapIndexed { index, size -> DexInputs.Entry(File("$index.dex"), "", "$index", size) }
        val batches = applicationDexBatches(inputs, 10)
        assertEquals(listOf(listOf(3L, 7L), listOf(12L), listOf(1L, 4L)), batches.map { it.map { entry -> entry.size } })
        assertEquals(inputs, batches.flatten())
    }
    @Test fun batchResultsKeepTheirExactDexEntryAndClosedResolversRejectWork() = scenario { root ->
        val source = archive(root, "base.apk", listOf("classes.dex" to dex(), "classes2.dex" to dex(2)))
        val scans = java.util.concurrent.atomic.AtomicInteger()
        val cache = File(root, "cache")
        val resolver = DexKitResolver(cache.path) { bytes, _ ->
            scans.incrementAndGet();if (bytes.last() == 2.toByte()) listOf(method) else emptyList()
        }
        try {
            resolver.query(listOf(source));resolver.query(listOf(source));assertEquals(2, scans.get())
            assertTrue(cache.listFiles()!!.single().readText().contains("classes2.dex"))
        } finally { resolver.close();assertTrue(resolver.awaitClosed(2000)) }
        assertTrue(assertThrows(IllegalStateException::class.java) { resolver.query(listOf(source)) }.message!!.contains("dex_resolver_closed"))
    }
    @Test fun resourceSplitsAreAllowedAndCachedDescriptorsNeverRestoreOldHookOptions() = scenario { root ->
        val base = archive(root, "base.apk", listOf("classes.dex" to dex()))
        val resources = archive(root, "config.apk", listOf("resources.arsc" to byteArrayOf(0)))
        var scans = 0
        val resolver = DexKitResolver(File(root, "cache").path) { _, _ -> scans++; listOf(method) }
        resolver.query(listOf(base, resources))
        val current = spec.copy(processName = "example.target:other", phase = Phase.BEFORE, mode = HookMode.MUTATE,
            callbackBudgetMs = 20, priority = 3, expressions = listOf(HookExpression("true", "value")))
        assertEquals(current.copy(className = method.owner, methodName = method.name, parameterTypes = method.parameters,
            returnType = method.result), resolver.query(listOf(resources, base), current))
        assertEquals(1, scans)
    }
    @Test fun duplicateSignaturesAcrossApksAndDexEntriesAreAmbiguous() = scenario { root ->
        val base = archive(root, "base.apk", listOf("classes.dex" to dex()))
        val split = archive(root, "split.apk", listOf("classes.dex" to dex(2)))
        val multi = archive(root, "multi.apk", listOf("classes.dex" to dex(), "classes2.dex" to dex(2)))
        val resolver = DexKitResolver(File(root, "cache").path) { _, _ -> listOf(method) }
        listOf(listOf(base, split), listOf(multi)).forEach { paths ->
            assertTrue(assertThrows(IllegalArgumentException::class.java) { resolver.query(paths) }.message!!.contains("ambiguous_method"))
        }
        val missing = DexKitResolver(File(root, "cache").path) { _, _ -> emptyList() }
        assertTrue(assertThrows(IllegalArgumentException::class.java) { missing.query(listOf(base)) }.message!!.contains("method_not_found"))
    }
    @Test fun sameSizeAndTimestampContentReplacementVersionFeatureAndInputSetInvalidateCache() = scenario { root ->
        val source = File(root, "input.dex").apply { writeBytes(dex()) }
        val modified = source.lastModified()
        var scans = 0
        val resolver = DexKitResolver(File(root, "cache").path) { _, _ -> scans++; listOf(method) }
        resolver.query(listOf(source)); resolver.query(listOf(source)); assertEquals(1, scans)
        source.writeBytes(dex(2)); check(source.setLastModified(modified))
        resolver.query(listOf(source)); assertEquals(2, scans)
        resolver.query(listOf(source), version = 2); assertEquals(3, scans)
        resolver.query(listOf(source), spec.copy(matchString = "new feature"), 2); assertEquals(4, scans)
        val resources = archive(root, "split.apk", listOf("resources.arsc" to byteArrayOf(0)))
        resolver.query(listOf(source, resources), spec.copy(matchString = "new feature"), 2); assertEquals(5, scans)
    }
    @Test fun mutationDuringScanCannotPublishAResultOrCache() = scenario { root ->
        val source = File(root, "input.dex").apply { writeBytes(dex()) }
        val cache = File(root, "cache")
        val resolver = DexKitResolver(cache.path) { _, _ -> source.appendBytes(byteArrayOf(2)); listOf(method) }
        assertTrue(assertThrows(IllegalStateException::class.java) { resolver.query(listOf(source)) }.message!!.contains("dex_changed"))
        assertTrue(cache.listFiles().isNullOrEmpty())
    }
    @Test fun optionalCacheAndDamagedEnvelopeDoNotDisableValidDiscovery() = scenario { root ->
        val source = File(root, "input.dex").apply { writeBytes(dex()) }
        val unavailable = File(root, "cache-file").apply { writeText("preserve") }
        assertEquals(method.owner, DexKitResolver(unavailable.path) { _, _ -> listOf(method) }.query(listOf(source)).className)
        assertEquals("preserve", unavailable.readText())
        val cache = File(root, "cache"); var scans = 0
        val resolver = DexKitResolver(cache.path) { _, _ -> scans++; listOf(method) }
        resolver.query(listOf(source))
        cache.listFiles()!!.single().let { it.writeText(it.readText().replace("example.Target", "example.Invalid")) }
        resolver.query(listOf(source)); assertEquals(2, scans)
    }
    @Test fun invalidOrDuplicateInputsFailBeforeScan() = scenario { root ->
        val source = File(root, "input.dex").apply { writeBytes(dex()) }
        val resolver = DexKitResolver(File(root, "cache").path) { _, _ -> error("unexpected scan") }
        val resources = archive(root, "resources.apk", listOf("resources.arsc" to byteArrayOf(0)))
        val jar = archive(root, "resources.jar", listOf("resources.arsc" to byteArrayOf(0)))
        for (paths in listOf(emptyList(), listOf(source, source), listOf(resources), listOf(source, jar))) {
            assertThrows(IllegalArgumentException::class.java) { resolver.query(paths) }
        }
        source.writeBytes(ByteArray(10))
        assertThrows(IllegalArgumentException::class.java) { resolver.query(listOf(source)) }
    }
}
