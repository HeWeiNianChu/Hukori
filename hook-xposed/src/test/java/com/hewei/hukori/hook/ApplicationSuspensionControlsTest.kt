package com.hewei.hukori.hook

import com.hewei.hukori.runtime.RunToken
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class ApplicationSuspensionControlsTest {
    private fun owner(name: String) = SuspensionSources.Owner(name, 10, false)
    private fun statuses(result: Map<String, Any?>) = (result["sourceResults"] as List<*>).map { (it as Map<*,*>)["status"] }

    @Test fun rejectedAndUnknownSourcesDoNotPreventIndependentRemovalOrFinalRead() {
        val denied = owner("denied"); val uncertain = owner("uncertain"); val allowed = owner("allowed"); val policy = owner("policy")
        val calls = ArrayList<String>(); var finalReads = 0
        val result = applicationUnsuspendSources(listOf(denied, uncertain, allowed, policy), RunToken(),
            protection = { if(it == policy) "device policy" else null },
            remove = { calls += it.packageName; when(it) { denied -> false; uncertain -> error("reply lost"); else -> true } },
            finalRead = { finalReads++; listOf(denied, uncertain, policy) })
        assertEquals(listOf("denied", "uncertain", "allowed"), calls)
        assertEquals(calls, result["attemptedSources"])
        assertEquals(listOf("REJECTED", "UNKNOWN", "SUBMITTED", "REJECTED"), statuses(result))
        assertEquals(1, finalReads); assertEquals(true, result["partial"])
        assertEquals("REJECTED", result["status"]); assertEquals(true, result["finalStateKnown"])
        assertEquals("allowed", ((result["removedSources"] as List<*>).single() as Map<*,*>)["packageName"])
        assertEquals("device policy", ((result["sourceResults"] as List<*>).last() as Map<*,*>)["reason"])
    }

    @Test fun unreadablePolicyProtectsOnlyThatSourceAndFinalReadKeepsConcurrentSources() {
        val unknown = owner("unknown-policy"); val allowed = owner("allowed"); val newSource = owner("new-source")
        val checked = ArrayList<String>(); val removed = ArrayList<String>()
        val result = applicationUnsuspendSources(listOf(unknown, allowed), RunToken(),
            protection = { checked += it.packageName; if(it == unknown) error("policy unavailable"); null },
            remove = { assertEquals(2, checked.size); removed += it.packageName; true },
            finalRead = { listOf(unknown, newSource) })
        assertEquals(listOf("allowed"), removed); assertEquals(listOf("FAILED", "SUBMITTED"), statuses(result))
        assertEquals(true, result["partial"])
        assertEquals(listOf("unknown-policy", "new-source"), (result["remainingSources"] as List<*>).map { (it as Map<*,*>)["packageName"] })
    }

    @Test fun unreadableFinalStateRetainsAllAttemptResultsWithoutRetry() {
        var removes = 0; var reads = 0
        val result = applicationUnsuspendSources(listOf(owner("one"), owner("two")), RunToken(), { null },
            remove = { removes++; true }, finalRead = { reads++; error("snapshot unavailable") })
        assertEquals(2, removes); assertEquals(1, reads)
        assertEquals("UNKNOWN", result["status"]); assertEquals(false, result["finalStateKnown"])
        assertEquals(listOf("SUBMITTED", "SUBMITTED"), statuses(result))
        assertFalse(result.containsKey("remainingSources"))
    }

    @Test fun cancellationStopsBeforeAnotherSourceAndNoOwnerIsRetried() {
        val token = RunToken(); var removes = 0; var reads = 0
        assertThrows(CancellationException::class.java) {
            applicationUnsuspendSources(listOf(owner("one"), owner("two")), token, { null },
                remove = { removes++; token.cancelled = true; true }, finalRead = { reads++; emptyList() })
        }
        assertEquals(1, removes); assertEquals(0, reads)
    }

    @Test fun emptyStateIsNoOpButNewConcurrentRestrictionIsNot() {
        var writes = 0
        val empty = applicationUnsuspendSources(emptyList(), RunToken(), { null }, { writes++; true }, { emptyList() })
        assertEquals("NO_OP", empty["status"]); assertEquals(0, writes)
        val changed = applicationUnsuspendSources(emptyList(), RunToken(), { null }, { writes++; true }, { listOf(owner("new")) })
        assertEquals("REJECTED", changed["status"]); assertEquals(false, changed["partial"]); assertEquals(0, writes)
    }
}
