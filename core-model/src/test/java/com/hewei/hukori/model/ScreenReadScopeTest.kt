package com.hewei.hukori.model

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ScreenReadScopeTest {
    private val window = ScreenWindow(1, 0, 1, "sample", bounds = ScreenRect(0, 0, 100, 100))
    private fun node(index: Int, text: String? = "value$index") = ScreenNode(index.toString(), 1, 1,
        packageName = "sample", text = text, viewId = "sample:id/n$index", className = "View", boundsInScreen = window.bounds)
    private fun snapshot(nodes: List<ScreenNode>, complete: Boolean = true) = ScreenSnapshot(capturedAt = 1,
        capturedNanos = 2, durationNanos = 3, userId = 0, displayId = 0, generation = 1,
        windows = listOf(window), nodes = nodes, complete = complete)
    private fun stream(query: ScreenQuery, input: List<ScreenNode>): Pair<Int, ScreenSnapshot> {
        val cursor = ScreenReadCursor(query, listOf(window)); var calls = 0
        for(node in input) { calls++; cursor.offer(node); if(cursor.done) break }
        return calls to cursor.finish(snapshot(input.take(calls), calls == input.size))
    }
    @Test fun visitedRangeIncludesContainersAndStopsBeforeTheNextRead() {
        val query = ScreenQuery(readScope = ScreenReadScope(ScreenReadMode.RANGE, end = 200))
        val (calls, result) = stream(query, (1..500).map { node(it, if(it % 2 == 0) null else "v$it") })
        assertEquals(200, calls); assertEquals(200, result.nodes.size)
        assertFalse(result.complete); assertTrue(result.completeFor(query)); assertTrue(result.issues.isEmpty())
        assertEquals(ScreenReadEnd.RANGE_END, result.coverage!!.end)
    }
    @Test fun filteredRangeCountsMatchesButReportsActualWork() {
        val query = ScreenQuery(text = TextMatchSpec(listOf("hit")), readScope =
            ScreenReadScope(ScreenReadMode.RANGE, start = 2, end = 3, count = ScreenNodeCountMode.FILTERED))
        val (calls, result) = stream(query, (1..100).map { node(it, if(it % 3 == 0) "hit" else null) })
        assertEquals(9, calls); assertEquals(listOf("6", "9"), result.nodes.map { it.id })
        assertEquals(9, result.coverage!!.visitedNodes); assertEquals(3, result.coverage!!.countedNodes)
    }
    @Test fun exactNodeAndExhaustedShortRangeAreSuccessfulQueries() {
        val query = ScreenQuery(readScope = ScreenReadScope(ScreenReadMode.RANGE, 3, 3))
        assertEquals(listOf("3"), stream(query, (1..9).map { node(it) }).second.nodes.map { it.id })
        val missing = stream(query, listOf(node(1))).second
        assertTrue(missing.nodes.isEmpty()); assertTrue(missing.completeFor(query)); assertFalse(missing.complete)
        assertEquals(ScreenReadEnd.EXHAUSTED, missing.coverage!!.end)
    }
    @Test fun targetIsIndependentOfOutputFilterAndIncludesTheTargetInPrefix() {
        val query = ScreenQuery(readScope = ScreenReadScope(mode = ScreenReadMode.UNTIL_TARGET, target = "value3"))
        val (calls, result) = stream(query, (1..100).map { node(it) })
        assertEquals(3, calls); assertEquals(listOf("3"), ScreenSelector(query).select(result).nodes.map { it.id })
        val prefix = query.copy(readScope = query.readScope.copy(targetOutput = ScreenTargetOutput.PREFIX))
        assertEquals(listOf("1", "2", "3"), ScreenSelector(prefix).select(stream(prefix, (1..100).map { node(it) }).second).nodes.map { it.id })
        val filtered = prefix.copy(text = TextMatchSpec(listOf("value1")))
        assertEquals(listOf("1"), ScreenSelector(filtered).select(stream(filtered, (1..100).map { node(it) }).second).nodes.map { it.id })
    }
    @Test fun idAndClassTargetsUseTheSameMatchingRules() {
        for((field, value) in listOf(ScreenTargetField.VIEW_ID to "n2", ScreenTargetField.CLASS_NAME to "Target")) {
            val query = ScreenQuery(readScope = ScreenReadScope(mode = ScreenReadMode.UNTIL_TARGET, targetField = field, target = value))
            assertEquals(2, stream(query, listOf(node(1), node(2).copy(className = "Target"), node(3))).first)
        }
    }
    @Test fun missingTargetReturnsEmptyOrPrefixWithoutClaimingTargetWasFound() {
        val query = ScreenQuery(readScope = ScreenReadScope(mode = ScreenReadMode.UNTIL_TARGET, target = "missing"))
        val result = stream(query, (1..3).map { node(it) }).second
        assertTrue(result.completeFor(query)); assertNull(result.coverage!!.targetKey)
        assertTrue(ScreenSelector(query).select(result).nodes.isEmpty())
        val prefix = query.copy(readScope = query.readScope.copy(targetOutput = ScreenTargetOutput.PREFIX))
        assertEquals(3, ScreenSelector(prefix).select(stream(prefix, (1..3).map { node(it) }).second).nodes.size)
    }
    @Test fun anyAndAllDecisionsStopAtTheFirstConclusivePositive() {
        val input = listOf(node(1, "alpha"), node(2, null), node(3, "beta"), node(4))
        val any = ScreenQuery(text = TextMatchSpec(listOf("alpha", "beta")), decisionOnly = true)
        assertEquals(1, stream(any, input).first)
        val all = any.copy(text = any.text.copy(combination = MatchCombination.ALL))
        val result = stream(all, input)
        assertEquals(3, result.first); assertTrue(ScreenSelector(all).match(result.second).matched)
        assertFalse(result.second.complete); assertFalse(result.second.coverage!!.queryComplete)
    }
    @Test fun scopedAbsenceIsNotFullScreenAbsenceOrAnotherQueriesEvidence() {
        val query = ScreenQuery(text = TextMatchSpec(listOf("missing")), readScope = ScreenReadScope(ScreenReadMode.RANGE, end = 2))
        val result = stream(query, (1..10).map { node(it) }).second
        assertTrue(ScreenSelector(query).match(result).known)
        assertFalse(ScreenSelector(query.copy(readScope = ScreenReadScope())).match(result).known)
        assertFalse(ScreenSelector(query.copy(text = TextMatchSpec(listOf("another")))).match(result).known)
        val failed = result.copy(coverage = result.coverage!!.copy(queryComplete = false), issues = listOf(ScreenIssue("TIMEOUT", "timeout")))
        assertFalse(ScreenSelector(query).match(failed).known)
    }
    @Test fun schemaAndVersionRequirementsIncludeActionsAndConditions() {
        val values = mapOf("readMode" to JsonPrimitive("RANGE"), "nodeStart" to JsonPrimitive("10"), "nodeEnd" to JsonPrimitive("200"))
        val query = ScreenContent.query(values)
        assertEquals(query, Wire.json.decodeFromString<ScreenQuery>(Wire.json.encodeToString(ScreenQuery.serializer(), query)))
        val action = ScriptNode(provider = ScreenContent.READ, configuration = values)
        assertEquals(36, TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook = null, actions = listOf(action)))) { error("component") })
        assertEquals(36, TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook = null, conditions = listOf(action.copy(provider = ScreenContent.MATCH))))) { error("component") })
        assertEquals(36, ScreenContent.minimumRuntime(TriggerSpec(ScreenContent.WATCH, configuration = values)))
        assertThrows(IllegalArgumentException::class.java) { ScreenContent.query(values + ("nodeEnd" to JsonPrimitive("2"))) }
    }
    @Test fun finalFailuresAreKeptAfterAnIntentionalStop() {
        val query = ScreenQuery(readScope = ScreenReadScope(ScreenReadMode.RANGE, end = 1))
        val cursor = ScreenReadCursor(query, listOf(window)); cursor.offer(node(1))
        for(code in listOf("TIMEOUT", "SOURCE_CHANGED", "WINDOWS_CHANGED", "MEMORY_BUDGET", "READ_FAILED")) {
            val result = cursor.finish(snapshot(listOf(node(1))).copy(issues = listOf(ScreenIssue(code, "late failure"))))
            assertFalse(code, result.completeFor(query)); assertEquals(code, result.issues.single().code)
        }
    }
    @Test fun targetOnlyDecisionCannotStopAtAnEarlierOutputMatch() {
        val query = ScreenQuery(text = TextMatchSpec(listOf("value1")), decisionOnly = true,
            readScope = ScreenReadScope(mode = ScreenReadMode.UNTIL_TARGET, target = "value3"))
        val (calls, result) = stream(query, (1..9).map { node(it) })
        assertEquals(3, calls); assertFalse(ScreenSelector(query).match(result).matched)
        assertTrue(ScreenSelector(query).match(result).known)
    }
    @Test fun partialAndMinimalResultsCannotBeReusedAsFullFieldAcquisitions() {
        val input = (1..4).map { node(it) }
        for(query in listOf(ScreenQuery(decisionOnly = true), ScreenQuery(projection = ScreenProjection.TEXT),
            ScreenQuery(readScope = ScreenReadScope(ScreenReadMode.RANGE, end = 2)))) {
            val result = stream(query, input).second
            assertFalse(result.complete)
            assertThrows(IllegalArgumentException::class.java) { result.withReadScope(ScreenQuery()) }
        }
        val incomplete = snapshot(input, false).withReadScope(ScreenQuery())
        val missing = ScreenQuery(text = TextMatchSpec(listOf("missing")), decisionOnly = true)
        assertFalse(ScreenSelector(missing).match(incomplete.withReadScope(missing)).known)
    }
    @Test fun creationDefaultsChangeButExistingOmissionsKeepTheirMeaning() {
        val created = ScreenContent.watch(ScreenContent.definitions.single { it.kind == CapabilityKind.TRIGGER }.trigger!!)
        assertEquals(ScreenOccurrence.APPEARED_OR_CHANGED, created.occurrence)
        assertEquals(ScreenCaptureMode.EVERY_CHANGE, created.mode)
        val legacy = ScreenContent.watch(TriggerSpec(ScreenContent.WATCH))
        assertEquals(ScreenOccurrence.APPEARED, legacy.occurrence)
        assertEquals(ScreenCaptureMode.POWER_SAVE, legacy.mode)
        assertEquals(ScreenReadMode.ALL, ScreenContent.query(mapOf("nodeEnd" to JsonPrimitive("draft"))).readScope.mode)
        assertTrue(snapshot(listOf(node(1))).json().containsKey("text"))
    }
    @Test fun unprovenPartialInputCannotProveAnExactRangeNegative() {
        val query = ScreenQuery(text = TextMatchSpec(listOf("missing")),
            readScope = ScreenReadScope(ScreenReadMode.RANGE, end = 2))
        val partial = snapshot((1..5).map { node(it) }, false)
        for(input in listOf(partial, partial.withReadScope(ScreenQuery()))) {
            val result = input.withReadScope(query)
            assertFalse(result.completeFor(query)); assertFalse(ScreenSelector(query).match(result).known)
            assertEquals("INCOMPLETE_SOURCE", result.issues.single().code)
        }
    }
    @Test fun duplicateNodeIdentitiesDoNotAdvanceTheRange() {
        val query = ScreenQuery(readScope = ScreenReadScope(ScreenReadMode.RANGE, end = 2))
        val (calls, result) = stream(query, listOf(node(1), node(1), node(2), node(3)))
        assertEquals(3, calls); assertEquals(listOf("1", "2"), result.nodes.map { it.id })
        assertEquals(2, result.coverage!!.visitedNodes)
    }
    @Test fun changesOutsideTheVisitedWindowsDoNotInvalidateAnIntentionalStop() {
        val query = ScreenQuery(readScope = ScreenReadScope(ScreenReadMode.RANGE, end = 1))
        val cursor = ScreenReadCursor(query, listOf(window)); cursor.offer(node(1))
        assertTrue(cursor.finish(snapshot(listOf(node(1))).copy(complete = false,
            issues = listOf(ScreenIssue("WINDOW_CHANGED", "later window", 2)))).completeFor(query))
        assertFalse(cursor.finish(snapshot(listOf(node(1))).copy(complete = false,
            issues = listOf(ScreenIssue("WINDOW_CHANGED", "sampled window", 1)))).completeFor(query))
    }
    @Test fun prefetchBudgetEndsAtTheRequestedVisitedRange() {
        val query = ScreenQuery(readScope = ScreenReadScope(ScreenReadMode.RANGE, end = 2))
        val cursor = ScreenReadCursor(query, listOf(window))
        assertEquals(2, cursor.remainingVisits)
        cursor.offer(node(1)); assertEquals(1, cursor.remainingVisits)
        cursor.offer(node(2)); assertEquals(0, cursor.remainingVisits)
        val filtered = ScreenReadCursor(query.copy(readScope = query.readScope.copy(count = ScreenNodeCountMode.FILTERED)), listOf(window))
        assertEquals(query.maxNodes, filtered.remainingVisits)
    }
    @Test fun unboundedFullAcquisitionKeepsTheSourceValuesAndFailures() {
        val input=snapshot((1..4).map {node(it)})
        val query=ScreenQuery(text=TextMatchSpec(listOf("value2")))
        assertSame(input,input.withReadScope(query))
        assertEquals(listOf("2"),ScreenSelector(query).select(input).nodes.map {it.id})
        val bounded=input.withReadScope(query.copy(maxNodes=1))
        assertEquals(1,bounded.nodes.size)
        assertFalse(ScreenSelector(query.copy(maxNodes=1)).match(bounded).known)
        val failed=input.copy(complete=false,issues=listOf(ScreenIssue("TIMEOUT","source deadline")))
        assertSame(failed,failed.withReadScope(query))
        assertFalse(failed.completeFor(query))
        assertFalse(input.copy(complete=false).withReadScope(query).completeFor(query))
    }
}
