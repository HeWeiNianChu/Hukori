package com.hewei.hukori.network

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class HukoriHttpCacheDirectoryTest {
    private fun key(n:Int)=n.toString(16).padStart(64,'0')
    @Test fun crashLeftoversAreBoundedAndLeasedDirectoriesAreNotEvicted() {
        val root=Files.createTempDirectory("hukori-cache-budget").toFile()
        try {
            repeat(20) { n -> File(root,key(n)).apply { mkdirs();File(this,"fixture.0").writeText("owned");setLastModified(n.toLong()+1) } }
            HukoriHttpCacheDirectory(root).use { owner ->
                val live=owner.reserve(key(0));assertTrue(File(live,"fixture.0").isFile)
                for(n in 20..35) { owner.reserve(key(n));owner.release(key(n)) }
                assertTrue(File(live,"fixture.0").isFile)
                assertEquals(8,root.listFiles()!!.count { it.isDirectory })
                assertThrows(IllegalStateException::class.java) { owner.close() }
                owner.release(key(0))
            }
            // A new generation can reuse the most recently retained persistent cache.
            HukoriHttpCacheDirectory(root).use { owner -> assertTrue(owner.reserve(key(35)).isDirectory);owner.release(key(35)) }
        } finally { root.deleteRecursively() }
    }
    @Test fun anotherGenerationCannotAcquireOrTrimAnActiveCacheRoot() {
        val root=Files.createTempDirectory("hukori-cache-owner").toFile()
        try {
            HukoriHttpCacheDirectory(root).use { owner ->
                val live=owner.reserve(key(1));File(live,"fixture.0").writeText("must retain")
                assertEquals("CACHE_IN_USE",assertThrows(HukoriNetworkException::class.java) { HukoriHttpCacheDirectory(root) }.code)
                assertEquals("must retain",File(live,"fixture.0").readText());owner.release(key(1))
            }
        } finally { root.deleteRecursively() }
    }
    @Test fun unrelatedNamesAndSymlinkTargetsAreNeverDeleted() {
        val root=Files.createTempDirectory("hukori-cache-safety").toFile()
        val unrelated=Files.createTempDirectory("hukori-cache-other").toFile()
        try {
            val evidence=File(unrelated,"keep").apply { writeText("fixture") }
            File(root,"user-note").writeText("keep")
            Files.createSymbolicLink(File(root,key(1)).toPath(),unrelated.toPath())
            HukoriHttpCacheDirectory(root).use { owner -> assertThrows(IllegalArgumentException::class.java) { owner.reserve(key(2)) } }
            assertEquals("fixture",evidence.readText());assertEquals("keep",File(root,"user-note").readText())
        } finally { Files.deleteIfExists(File(root,key(1)).toPath());root.deleteRecursively();unrelated.deleteRecursively() }
    }
}
