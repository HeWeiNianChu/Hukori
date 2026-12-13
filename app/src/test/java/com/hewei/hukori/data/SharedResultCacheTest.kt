package com.hewei.hukori.data

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SharedResultCacheTest {
    @Test fun closingOneViewerDoesNotCancelAnotherViewerOrDuplicateTheRead() = runBlocking {
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cache = SharedResultCache<String, String>(owner, 20) { it.length.toLong() }
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            var reads = 0
            val first = async { cache.get("result") { reads++; entered.complete(Unit); release.await(); "完整结果" } }
            entered.await()
            val second = async(start = CoroutineStart.UNDISPATCHED) { cache.get("result") { error("Duplicate read") } }
            first.cancelAndJoin(); release.complete(Unit)
            assertEquals("完整结果", second.await())
            assertEquals("完整结果", cache.get("result") { error("Should be cached") })
            assertEquals(1, reads)
        } finally { owner.cancel() }
    }
    @Test fun failuresCanRetryAndUnavailableResultsAreNotCached() = runBlocking {
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cache = SharedResultCache<String, String>(owner, 20) { it.length.toLong() }
            assertTrue(runCatching { cache.get("a") { error("Disconnected") } }.isFailure)
            assertNull(cache.get("a") { null })
            assertEquals("reconnected", cache.get("a") { "reconnected" })
        } finally { owner.cancel() }
    }
    @Test fun byteBudgetEvictsOldDocumentsAndDoesNotRetainOversizedOnes() = runBlocking {
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cache = SharedResultCache<String, String>(owner, 6) { it.length.toLong() }
            cache.get("a") { "aaaa" }; cache.get("b") { "bbbb" }
            assertNull(cache.peek("a")); assertEquals("bbbb", cache.peek("b"))
            assertEquals("oversized", cache.get("c") { "oversized" })
            assertNull(cache.peek("c")); assertEquals("bbbb", cache.peek("b"))
        } finally { owner.cancel() }
    }
}
