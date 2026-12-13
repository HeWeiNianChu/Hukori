package com.hewei.hukori.discovery

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DexResultCacheTest {
    @Test fun competingWritersAndReadersOnlySeeWholeValidatedEntries() {
        val directory = Files.createTempDirectory("hukori-cache-publish-test").toFile()
        val pool = Executors.newFixedThreadPool(6)
        val start = CountDownLatch(1)
        val key = dexHash("shared".toByteArray())
        try {
            val futures = (0..5).map { index -> pool.submit {
                val cache = DexResultCache(directory, 32)
                check(start.await(5, TimeUnit.SECONDS))
                repeat(25) {
                    if (index < 4) cache.write(key, buildJsonObject { put("writer", index); put("body", "a".repeat(1024)) })
                    cache.read(key)?.let { body ->
                        assertTrue(body.getValue("writer").jsonPrimitive.int in 0..3)
                        assertEquals("a".repeat(1024), body.getValue("body").jsonPrimitive.content)
                    }
                }
            } }
            start.countDown(); futures.forEach { it.get(20, TimeUnit.SECONDS) }
            assertNotNull(DexResultCache(directory, 32).read(key))
            assertEquals(listOf("$key.json"), directory.list()!!.toList())
        } finally { start.countDown(); pool.shutdownNow(); directory.deleteRecursively() }
    }
}
