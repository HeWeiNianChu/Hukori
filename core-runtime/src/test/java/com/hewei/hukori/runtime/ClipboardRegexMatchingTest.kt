package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ClipboardRegexMatchingTest {
    private fun plan(mode: String, combination: String, patterns: String) = SystemControlPlan(
        GlobalClipboardCapabilities.CONTAINS, "clipboard-test",
        mapOf("textMode" to mode, "textCombination" to combination, "text" to patterns),
    )

    private fun evaluator() = ClipboardRegexMatching { user, payload, token ->
        assertEquals(10, user)
        token.check()
        val response = InputTargetMatchProtocol.evaluate(payload, HashMap())
        PendingAction(CompletableFuture.completedFuture(mapOf(
            "evaluated" to response.getValue("evaluated").jsonPrimitive.int,
            "matches" to response.getValue("matches").jsonArray.map { it.jsonPrimitive.int },
        ))) {}
    }

    @Test fun isolatedProtocolPreservesFullContainsLookaheadAndCombination() {
        val matcher = evaluator()
        val texts = listOf("alpha42", "prefix alpha42 suffix", "beta7", "alpha")
        assertEquals(setOf(0, 2), matcher.match(plan("REGEX_FULL", "ANY", "alpha\\d+\nbeta\\d+"), texts, RunToken.forScope(10)))
        assertEquals(setOf(0, 1), matcher.match(plan("REGEX_CONTAINS", "ALL", "alpha(?=42)\n42"), texts, RunToken.forScope(10)))
    }

    @Test fun completeLongTextIsMatchedIncludingItsTail() {
        val text = "x".repeat(GlobalClipboardLimits.TEXT_CHARS - 4) + "tail"
        assertEquals(setOf(0), evaluator().match(plan("REGEX_CONTAINS", "ANY", "tail$"), listOf(text), RunToken.forScope(10)))
    }

    @Test fun malformedAndPartialResponsesAreRejected() {
        val replies = listOf(
            mapOf("evaluated" to 1.5, "matches" to emptyList<Int>()),
            mapOf("evaluated" to 0, "matches" to emptyList<Int>()),
            mapOf("evaluated" to 1, "matches" to listOf(0, 0)),
            mapOf("evaluated" to 1, "matches" to listOf(1)),
            mapOf("evaluated" to 1, "matches" to listOf(0.5)),
        )
        replies.forEach { response ->
            val matcher = ClipboardRegexMatching { _, _, _ -> PendingAction(CompletableFuture.completedFuture(response)) {} }
            assertThrows(IllegalArgumentException::class.java) {
                matcher.match(plan("REGEX_FULL", "ANY", ".*"), listOf("text"), RunToken.forScope(10))
            }
        }
    }

    @Test fun cancellationReachesTheOwnedEvaluationAndReleasesTheWaiter() {
        val entered = CountDownLatch(1)
        val retired = CountDownLatch(1)
        val parent = RunToken.forScope(10)
        val matcher = ClipboardRegexMatching { _, _, token ->
            token.onCancellation { retired.countDown() }
            entered.countDown()
            PendingAction(CompletableFuture()) {}
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val pending = executor.submit<Set<Int>> { matcher.match(plan("REGEX_FULL", "ANY", ".*"), listOf("text"), parent) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            parent.cancelled = true
            assertTrue(retired.await(2, TimeUnit.SECONDS))
            val failure = assertThrows(ExecutionException::class.java) { pending.get(2, TimeUnit.SECONDS) }
            assertTrue(failure.cause is CancellationException)
        } finally { executor.shutdownNow() }
    }

    @Test fun expiredParentDoesNotStartAWorkerAndItsEarlierDeadlineIsPreserved() {
        val expired = RunToken.forScope(10).apply { deadlineNanos = System.nanoTime() - 1 }
        val rejecting = ClipboardRegexMatching { _, _, _ -> error("must not start") }
        assertThrows(DeadlineExceeded::class.java) { rejecting.match(plan("REGEX_FULL", "ANY", ".*"), listOf("text"), expired) }
        val parent = RunToken.forScope(10).apply { deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(1) }
        val matcher = ClipboardRegexMatching { _, _, token ->
            assertEquals(parent.deadlineNanos, token.deadlineNanos)
            PendingAction(CompletableFuture.completedFuture(mapOf("evaluated" to 1, "matches" to listOf(0)))) {}
        }
        assertEquals(setOf(0), matcher.match(plan("REGEX_FULL", "ANY", ".*"), listOf("text"), parent))
    }
}
