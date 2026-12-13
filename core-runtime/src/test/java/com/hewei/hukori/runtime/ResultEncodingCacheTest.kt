package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class ResultEncodingCacheTest {
    @Test fun concurrentPagesShareOneSerializationAndReleaseEvictedData() {
        val cache = ResultEncodingCache(16)
        val calls = AtomicInteger()
        val pool = Executors.newFixedThreadPool(4)
        try {
            val pages = (1..20).map { pool.submit<String> { cache.get("one") { calls.incrementAndGet(); "😀one" } } }
            pages.forEach { assertEquals("😀one", it.get()) }
            assertEquals(1, calls.get())
            cache.get("two") { "123456" }
            cache.get("one") { calls.incrementAndGet(); "😀one" }
            assertEquals(2, calls.get())
            cache.remove("one")
            cache.get("one") { calls.incrementAndGet(); "😀one" }
            assertEquals(3, calls.get())
        } finally { pool.shutdownNow() }
    }
    @Test fun failuresAndOversizeDocumentsAreNotRetained() {
        val cache = ResultEncodingCache(2)
        assertThrows(IllegalStateException::class.java) { cache.get("failed") { error("encode") } }
        assertEquals("a", cache.get("failed") { "a" })
        var calls = 0
        repeat(2) { assertEquals("larger", cache.get("large") { calls++; "larger" }) }
        assertEquals(2, calls)
    }
}
