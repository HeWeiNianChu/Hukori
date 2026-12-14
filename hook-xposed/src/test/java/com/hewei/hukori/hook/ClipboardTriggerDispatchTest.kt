package com.hewei.hukori.hook

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ClipboardTriggerDispatchTest {
    private fun metadata(id: String): Map<String, JsonElement> = mapOf("historyEntryId" to JsonPrimitive(id))

    @Test fun completedMetadataIsDeliveredInCommitOrder() {
        val results = Collections.synchronizedList(ArrayList<String>())
        val delivered = CountDownLatch(2)
        val dispatch = ClipboardTriggerDispatch({ throw AssertionError(it) }, timeoutMillis = 5000)
        val first = CompletableFuture<Map<String, JsonElement>>()
        val second = CompletableFuture<Map<String, JsonElement>>()
        try {
            assertTrue(dispatch.offer(2, metadata("unknown"), first) { results.add(it.getValue("historyEntryId").toString()); delivered.countDown() })
            assertTrue(dispatch.offer(2, metadata("unknown"), second) { results.add(it.getValue("historyEntryId").toString()); delivered.countDown() })
            second.complete(metadata("second"))
            first.complete(metadata("first"))
            assertTrue(delivered.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("\"first\"", "\"second\""), results)
        } finally { dispatch.close(); assertTrue(dispatch.awaitClosed(2000)) }
    }

    @Test fun blockedEnrichmentHasOneDeadlineAndLateCompletionCannotRepeatEvent() {
        val results = Collections.synchronizedList(ArrayList<String>())
        val delivered = CountDownLatch(2)
        val dispatch = ClipboardTriggerDispatch({ throw AssertionError(it) })
        val blocked = CompletableFuture<Map<String, JsonElement>>()
        try {
            assertTrue(dispatch.offer(2, metadata("fallback"), blocked) { results.add(it.getValue("historyEntryId").toString()); delivered.countDown() })
            assertTrue(dispatch.offer(2, metadata("unused"), CompletableFuture.completedFuture(metadata("next"))) {
                results.add(it.getValue("historyEntryId").toString()); delivered.countDown()
            })
            assertTrue(delivered.await(2, TimeUnit.SECONDS))
            blocked.complete(metadata("late"))
            dispatch.close()
            assertTrue(dispatch.awaitClosed(2000))
            assertEquals(listOf("\"fallback\"", "\"next\""), results)
        } finally { dispatch.close(); assertTrue(dispatch.awaitClosed(2000)) }
    }

    @Test fun closeReleasesPendingBodiesAndCancelsDeadlinesWithoutDispatch() {
        val dispatch = ClipboardTriggerDispatch({ throw AssertionError(it) }, timeoutMillis = 60_000)
        try {
            val blocked = CompletableFuture<Map<String, JsonElement>>()
            repeat(128) { assertTrue(dispatch.offer(2, emptyMap(), blocked) { fail("Closed event was dispatched") }) }
            assertFalse(dispatch.offer(2, emptyMap(), blocked) { fail() })
            dispatch.close()
            assertTrue(dispatch.awaitClosed(2000))
            blocked.complete(emptyMap())
            assertFalse(dispatch.offer(2, emptyMap(), null) { fail() })
        } finally { dispatch.close() }
    }
}
