package com.hewei.hukori.discovery

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SystemDexResolverTest {
    class Target { fun event(value: Int): Boolean = value > 0 }
    private val descriptor = SystemMethodDescriptor(Target::class.java.name, "event", listOf("int"), "boolean")
    private val query = SystemMethodQuery("test", descriptor.owner, descriptor.name, descriptor.result, listOf(descriptor.parameters))
    private fun dex(value: Int = 1) = "dex\n039\u0000".toByteArray() + ByteArray(104) + byteArrayOf(value.toByte())
    private fun archive(root: File, name: String, entries: List<Pair<String, ByteArray>>): File = File(root, name).also { file ->
        ZipOutputStream(file.outputStream()).use { zip -> entries.forEach { (path, bytes) -> zip.putNextEntry(ZipEntry(path)); zip.write(bytes); zip.closeEntry() } }
    }
    private fun scenario(block: (File) -> Unit) {
        val root = Files.createTempDirectory("hukori-system-dex-test").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }
    @Test fun uniqueMethodKeepsOriginAndRevalidatesRealLoader() = scenario { root ->
        val source = archive(root, "services.jar", listOf("classes.dex" to dex()))
        val resolver = SystemDexResolver(File(root, "cache")) { _, _ -> listOf(descriptor) }
        val found = resolver.locate(query, listOf(source), "rom")
        assertEquals(source.canonicalPath, found.path); assertEquals("classes.dex", found.entry)
        assertEquals(Target::class.java.getDeclaredMethod("event", Int::class.javaPrimitiveType),
            found.descriptor.resolve(javaClass.classLoader!!, Target::class.java.classLoader))
        assertThrows(IllegalStateException::class.java) { found.descriptor.resolve(javaClass.classLoader!!, null) }
        assertThrows(IllegalStateException::class.java) { descriptor.copy(result = "void").resolve(javaClass.classLoader!!, Target::class.java.classLoader) }
    }
    @Test fun identicalDescriptorsInDifferentInputsAreAmbiguous() = scenario { root ->
        val a = archive(root, "a.jar", listOf("classes.dex" to dex()))
        val b = archive(root, "b.jar", listOf("classes.dex" to dex()))
        val resolver = SystemDexResolver(File(root, "cache")) { _, _ -> listOf(descriptor) }
        assertTrue(assertThrows(IllegalStateException::class.java) { resolver.locate(query, listOf(a, b), "rom") }.message!!.contains("ambiguous_method"))
        val multi = archive(root, "multi.jar", listOf("classes.dex" to dex(), "classes2.dex" to dex(2)))
        assertThrows(IllegalStateException::class.java) { resolver.locate(query, listOf(multi), "rom") }
    }
    @Test fun missingDexZeroMatchesAndUnknownSignatureFailIndividually() = scenario { root ->
        val missing = archive(root, "resources.jar", listOf("resources.arsc" to byteArrayOf(1)))
        val source = archive(root, "services.jar", listOf("classes.dex" to dex()))
        val resolver = SystemDexResolver(File(root, "cache")) { _, _ -> emptyList() }
        assertThrows(IllegalArgumentException::class.java) { resolver.locate(query, listOf(missing), "rom") }
        assertTrue(assertThrows(IllegalStateException::class.java) { resolver.locate(query, listOf(source), "rom") }.message!!.contains("method_not_found"))
        val wrong = SystemDexResolver(File(root, "cache")) { _, _ -> listOf(descriptor.copy(parameters = listOf("long"))) }
        assertThrows(IllegalStateException::class.java) { wrong.locate(query, listOf(source), "rom") }
        assertEquals(descriptor, SystemDexResolver(File(root, "cache")) { _, _ -> listOf(descriptor) }.locate(query, listOf(source), "rom").descriptor)
    }
    @Test fun contentBuildQueryAndInputSetInvalidateCache() = scenario { root ->
        val source = archive(root, "services.jar", listOf("classes.dex" to dex()))
        var scans = 0
        val resolver = SystemDexResolver(File(root, "cache")) { _, _ -> scans++; listOf(descriptor) }
        resolver.locate(query, listOf(source), "a"); resolver.locate(query, listOf(source), "a"); assertEquals(1, scans)
        resolver.locate(query, listOf(source), "b"); assertEquals(2, scans)
        resolver.locate(query.copy(revision = 2), listOf(source), "b"); assertEquals(3, scans)
        archive(root, "services.jar", listOf("classes.dex" to dex(3)))
        resolver.locate(query.copy(revision = 2), listOf(source), "b"); assertEquals(4, scans)
        val another = archive(root, "split.apk", listOf("classes.dex" to dex(4)))
        assertThrows(IllegalStateException::class.java) { resolver.locate(query, listOf(source, another), "b") }
        assertEquals(6, scans)
    }
    @Test fun brokenCacheIsRebuiltAndUnwritableCacheDoesNotDisableDiscovery() = scenario { root ->
        val source = archive(root, "services.jar", listOf("classes.dex" to dex()))
        val cache = File(root, "cache")
        var scans = 0
        val resolver = SystemDexResolver(cache) { _, _ -> scans++; listOf(descriptor) }
        resolver.locate(query, listOf(source), "rom")
        cache.listFiles()!!.single().writeText("{partial")
        resolver.locate(query, listOf(source), "rom"); assertEquals(2, scans)
        val nonDirectory = File(root, "not-directory").apply { writeText("owned fixture") }
        assertEquals(descriptor, SystemDexResolver(nonDirectory) { _, _ -> listOf(descriptor) }.locate(query, listOf(source), "rom").descriptor)
        assertEquals("owned fixture", nonDirectory.readText())
    }
    @Test fun cachedDescriptorIsRecheckedInEveryLoadingContext() = scenario { root ->
        val source = archive(root, "services.jar", listOf("classes.dex" to dex()))
        var scans = 0
        val resolver = SystemDexResolver(File(root, "cache")) { _, _ -> scans++; listOf(descriptor) }
        resolver.locate(query, listOf(source), "rom")
        var validations = 0
        resolver.locate(query, listOf(source), "rom") {
            validations++
            if (validations == 1) error("cached member no longer resolves")
        }
        assertEquals(2, scans); assertEquals(2, validations)
        val name = Target::class.java.name
        val bytes = Target::class.java.getResourceAsStream("/" + name.replace('.', '/') + ".class")!!.use { it.readBytes() }
        val child = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(className: String, resolve: Boolean): Class<*> {
                if (className != name) return super.loadClass(className, resolve)
                return findLoadedClass(className) ?: defineClass(className, bytes, 0, bytes.size)
            }
        }
        assertThrows(IllegalStateException::class.java) { descriptor.resolve(child, Target::class.java.classLoader) }
        assertSame(child, descriptor.resolve(child, child).declaringClass.classLoader)
    }
    @Test fun duplicateInputAndInvalidBytesAreRejectedWithoutScanning() = scenario { root ->
        val source = archive(root, "services.jar", listOf("classes.dex" to dex()))
        val resolver = SystemDexResolver(File(root, "cache")) { _, _ -> error("should not scan") }
        assertThrows(IllegalArgumentException::class.java) { resolver.locate(query, listOf(source, source), "rom") }
        val invalid = archive(root, "invalid.jar", listOf("classes.dex" to ByteArray(16)))
        assertThrows(IllegalArgumentException::class.java) { resolver.locate(query, listOf(invalid), "rom") }
    }
    class ConstructorTarget(val value: Int)
    @Test fun constructorResolutionChecksTheExactSignatureAndLoader() {
        val target = ConstructorTarget::class.java
        val descriptor = SystemMethodDescriptor(target.name, "<init>", listOf("int"), "void")
        assertEquals(7, (descriptor.resolveConstructor(target.classLoader, target.classLoader).newInstance(7) as ConstructorTarget).value)
        assertThrows(IllegalStateException::class.java) { descriptor.resolve(target.classLoader, target.classLoader) }
        assertThrows(IllegalStateException::class.java) { descriptor.copy(result = "int").resolveConstructor(target.classLoader, target.classLoader) }
        assertThrows(NoSuchMethodException::class.java) { descriptor.copy(parameters = listOf("long")).resolveConstructor(target.classLoader, target.classLoader) }
    }

    @Test fun batchOpensEachInputOnceAndKeepsQueryFailuresIndependent() = scenario { root ->
        val source=archive(root,"services.jar",listOf("classes.dex" to dex(),"classes2.dex" to dex(2)))
        val missing=query.copy(id="missing",name="missing")
        var batches=0
        val scanner=object:SystemDexScanner {
            override fun scan(bytes:ByteArray,query:SystemMethodQuery):List<SystemMethodDescriptor> = error("must batch")
            override fun scanBatch(bytes:ByteArray,queries:List<SystemMethodQuery>):Map<SystemMethodQuery,Result<List<SystemMethodDescriptor>>> {
                batches++
                return queries.associateWith { q -> runCatching {
                    if(q==missing) error("query failed")
                    if(bytes.last()==1.toByte())listOf(descriptor) else emptyList()
                } }
            }
        }
        val resolver=SystemDexResolver(File(root,"cache"),scanner)
        val results=resolver.locateAll(listOf(query,missing),listOf(source),"rom")
        assertEquals(2,batches);assertEquals(descriptor,results.getValue(query).getOrThrow().descriptor)
        assertTrue(results.getValue(missing).isFailure)
        resolver.locate(query,listOf(source),"rom");assertEquals(2,batches)
    }
    @Test fun invalidLoaderInBatchDoesNotDisableAnotherVerifiedQuery() = scenario { root ->
        val source=archive(root,"services.jar",listOf("classes.dex" to dex()))
        val other=query.copy(id="second",name="other")
        val resolver=SystemDexResolver(File(root,"cache")) { _,q -> listOf(descriptor.copy(name=q.name)) }
        val results=resolver.locateAll(listOf(query,other),listOf(source),"rom") { if(it.descriptor.name=="other")error("wrong loader") }
        assertTrue(results.getValue(query).isSuccess);assertTrue(results.getValue(other).isFailure)
    }
    @Test fun prefixAndInvokedSignaturesAreOptInAndInvalidateCachedQueries() = scenario { root ->
        val source=archive(root,"services.jar",listOf("classes.dex" to dex()))
        val lambda=descriptor.copy(name="lambda\$sendStateToClients\$26")
        val prefix=query.copy(name="lambda\$sendStateToClients\$",namePrefix=true)
        assertFalse(prefix.copy(namePrefix=false).accepts(lambda));assertTrue(prefix.accepts(lambda))
        assertFalse(prefix.accepts(lambda.copy(owner="other")))
        assertFalse(prefix.accepts(lambda.copy(parameters=listOf("long"))))
        val invoke=SystemMethodDescriptor("Client","setState",listOf("int"),"void")
        var scans=0
        val resolver=SystemDexResolver(File(root,"cache")){_,_->scans++;listOf(lambda)}
        resolver.locate(prefix,listOf(source),"rom");resolver.locate(prefix,listOf(source),"rom");assertEquals(1,scans)
        resolver.locate(prefix.copy(invokes=listOf(invoke)),listOf(source),"rom");assertEquals(2,scans)
        resolver.locate(prefix.copy(invokes=listOf(invoke.copy(parameters=listOf("long")))),listOf(source),"rom");assertEquals(3,scans)
        assertThrows(IllegalStateException::class.java){resolver.locate(prefix.copy(namePrefix=false),listOf(source),"rom")}
        assertThrows(IllegalArgumentException::class.java){prefix.copy(invokes=listOf(invoke,invoke))}
    }

    @Test fun preparationReusesIdentityAndCannotEscapeOrPublishChangedInputs() = scenario { root ->
        val source = File(root, "source.dex").apply { writeBytes(dex()) }
        val cache = File(root, "cache")
        var scans = 0
        val resolver = SystemDexResolver(cache) { _, _ -> scans++; listOf(descriptor) }
        var escaped: SystemDexResolver.Preparation? = null
        assertThrows(IllegalStateException::class.java) {
            resolver.prepare(listOf(source), "rom") { session ->
                escaped = session
                session.locate(query)
                session.locate(query); assertEquals(1, scans)
                source.appendBytes(byteArrayOf(3))
            }
        }
        assertTrue(cache.listFiles().isNullOrEmpty())
        assertThrows(IllegalStateException::class.java) { escaped!!.locate(query) }
    }
    @Test fun validatorMutationOnWarmCacheInvalidatesThePreparation() = scenario { root ->
        val source = File(root, "source.dex").apply { writeBytes(dex()) }
        val resolver = SystemDexResolver(File(root, "cache")) { _, _ -> listOf(descriptor) }
        resolver.locate(query, listOf(source), "rom")
        assertThrows(IllegalStateException::class.java) {
            resolver.locate(query, listOf(source), "rom") { source.appendBytes(byteArrayOf(3)) }
        }
    }
    @Test fun resourceOnlySplitIsAcceptedButOversizedDexIsRejectedBeforeAllocation() = scenario { root ->
        val source = archive(root, "base.apk", listOf("classes.dex" to dex()))
        val resources = archive(root, "split.apk", listOf("resources.arsc" to byteArrayOf(1)))
        val resolver = SystemDexResolver(File(root, "cache")) { _, _ -> listOf(descriptor) }
        assertEquals(descriptor, resolver.locate(query, listOf(source, resources), "rom").descriptor)
        val oversized = File(root, "large.dex")
        java.io.RandomAccessFile(oversized, "rw").use { it.setLength(128L * 1024 * 1024 + 1) }
        assertThrows(IllegalArgumentException::class.java) { resolver.locate(query, listOf(oversized), "rom") }
    }

    @Test fun completeClasspathAllowsMoreThan32PathsAndEmptyJarsWithoutWeakeningExplicitInputs() = scenario { root ->
        val source=archive(root,"services.jar",listOf("classes.dex" to dex()))
        val stubs=(1..40).map {archive(root,"resource-$it.jar",listOf("META-INF/MANIFEST.MF" to byteArrayOf(1)))}
        var scans=0
        val resolver=SystemDexResolver(File(root,"cache")){_,_->scans++;listOf(descriptor)}
        val match=resolver.prepareClasspath(stubs+source,"rom"){it.locate(query)}
        assertEquals(source.canonicalPath,match.path);assertEquals(1,scans)
        resolver.prepareClasspath(stubs+source,"rom"){it.locate(query)};assertEquals(1,scans)
        assertThrows(IllegalArgumentException::class.java){resolver.prepare(listOf(source,stubs[0]),"rom"){it.locate(query)}}
        assertThrows(IllegalArgumentException::class.java){resolver.prepare(stubs+source,"rom"){it.locate(query)}}
        assertThrows(IllegalArgumentException::class.java){resolver.prepareClasspath(stubs,"rom"){it.locate(query)}}
        val tooMany=(1..128).map {File(root,"missing-$it.jar")}
        assertThrows(IllegalArgumentException::class.java){resolver.prepareClasspath(tooMany+source,"rom"){it.locate(query)}}
    }
    @Test fun addedClasspathInputAndNewCodeInAStubInvalidateWarmCacheAndPreserveAmbiguity() = scenario { root ->
        val source=archive(root,"services.jar",listOf("classes.dex" to dex()))
        val stub=archive(root,"resources.jar",listOf("asset" to byteArrayOf(1)))
        var scans=0
        val resolver=SystemDexResolver(File(root,"cache")){_,_->scans++;listOf(descriptor)}
        resolver.prepareClasspath(listOf(source),"rom"){it.locate(query)}
        resolver.prepareClasspath(listOf(source,stub),"rom"){it.locate(query)};assertEquals(2,scans)
        archive(root,"resources.jar",listOf("classes.dex" to dex(2)))
        val failure=assertThrows(IllegalStateException::class.java){resolver.prepareClasspath(listOf(source,stub),"rom"){it.locate(query)}}
        assertTrue(failure.message!!.contains("ambiguous_method"));assertEquals(4,scans)
    }
    @Test fun classpathMutationBeforePublicationDoesNotLeaveAValidCache() = scenario { root ->
        val source=archive(root,"services.jar",listOf("classes.dex" to dex()))
        val stub=archive(root,"resources.jar",listOf("asset" to byteArrayOf(1)))
        val cache=File(root,"cache")
        val resolver=SystemDexResolver(cache){_,_->listOf(descriptor)}
        assertThrows(IllegalStateException::class.java){resolver.prepareClasspath(listOf(source,stub),"rom") {
            it.locate(query);stub.appendBytes(byteArrayOf(1))
        }}
        assertTrue(cache.listFiles().isNullOrEmpty())
    }

    @Test fun installedClasspathKeepsEmptyJarsAndStillRejectsDuplicateDefinitions() = scenario { root ->
        val source = archive(root, "renamed-module.jar", listOf("classes.dex" to dex()))
        val empty = archive(root, "boot-stub.jar", listOf("META-INF/MANIFEST.MF" to byteArrayOf(1)))
        val resolver = SystemDexResolver(File(root, "cache")) { _, _ -> listOf(descriptor) }
        val paths = listOf(empty, source)
        assertThrows(IllegalArgumentException::class.java) { resolver.locate(query, paths, "rom") }
        assertEquals(source.canonicalPath, resolver.prepareClasspath(paths, "rom") { it.locate(query) }.path)
        assertThrows(IllegalArgumentException::class.java) { resolver.prepareClasspath(listOf(empty), "rom") { it.locate(query) } }
        // An empty path becoming code changes the input identity even for an already cached query.
        archive(root, "boot-stub.jar", listOf("classes.dex" to dex(2)))
        assertTrue(assertThrows(IllegalStateException::class.java) {
            resolver.prepareClasspath(paths, "rom") { it.locate(query) }
        }.message!!.contains("ambiguous_method"))
        assertThrows(IllegalArgumentException::class.java) {
            resolver.prepareClasspath(List(129) { source }, "rom") { it.locate(query) }
        }
    }

}
