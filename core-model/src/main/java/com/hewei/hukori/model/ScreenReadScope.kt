package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import java.security.MessageDigest

@Serializable enum class ScreenReadMode { ALL, RANGE, UNTIL_TARGET }
@Serializable enum class ScreenNodeCountMode { VISITED, FILTERED }
@Serializable enum class ScreenTargetField { TEXT, VIEW_ID, CLASS_NAME }
@Serializable enum class ScreenTargetOutput { TARGET, PREFIX }
/** Internal projection: only FULL snapshots may escape through structured public outputs. */
@Serializable enum class ScreenProjection { FULL, TEXT, MATCH }
@Serializable enum class ScreenReadEnd { EXHAUSTED, RANGE_END, TARGET_FOUND, MATCH_DECIDED, INCOMPLETE }

@Serializable data class ScreenReadScope(
    val mode: ScreenReadMode = ScreenReadMode.ALL,
    val start: Int = 1,
    val end: Int = 200,
    val count: ScreenNodeCountMode = ScreenNodeCountMode.VISITED,
    val targetField: ScreenTargetField = ScreenTargetField.TEXT,
    val target: String = "",
    val targetTextMode: TextMatchMode = TextMatchMode.CONTAINS,
    val targetOutput: ScreenTargetOutput = ScreenTargetOutput.TARGET,
) {
    fun validate(maxNodes: Int) {
        if(mode == ScreenReadMode.RANGE) require(start in 1..maxNodes && end in start..maxNodes) {
            "节点范围须从 1 开始，终点不小于起点且不超过节点预算"
        }
        if(mode == ScreenReadMode.UNTIL_TARGET) {
            require(target.isNotBlank() && target.length <= 4096) { "停止目标不能为空或超过 4096 字符" }
            if(targetField == ScreenTargetField.TEXT && targetTextMode in setOf(TextMatchMode.REGEX_CONTAINS, TextMatchMode.REGEX_FULL)) Regex(target)
        }
    }
}

@Serializable data class ScreenReadCoverage(
    val queryKey: String,
    val scope: ScreenReadScope,
    val visitedNodes: Int,
    val countedNodes: Int,
    val queryComplete: Boolean,
    val end: ScreenReadEnd,
    val targetKey: String? = null,
    val projection: ScreenProjection = ScreenProjection.FULL,
    val decisionOnly: Boolean = false,
)

/** Binds a scoped negative to its selectors, bounds, budget and source requirements. */
fun ScreenQuery.coverageKey(): String {
    val canonical = copy(packages = packages.sorted().toSet(), windowTypes = windowTypes.sorted().toSet(),
        enhancedPackages = enhancedPackages.sorted().toSet(), eventMode = ScreenCaptureMode.POWER_SAVE)
    val bytes = MessageDigest.getInstance("SHA-256").digest(Wire.json.encodeToString(ScreenQuery.serializer(), canonical).toByteArray())
    return buildString(bytes.size * 2) { bytes.forEach { byte ->
        val value = byte.toInt() and 255
        append("0123456789abcdef"[value ushr 4]); append("0123456789abcdef"[value and 15])
    } }
}

fun ScreenSnapshot.completeFor(query: ScreenQuery): Boolean = issues.isEmpty() &&
    (complete || coverage?.let { it.queryComplete && it.queryKey == query.coverageKey() } == true)

/** One traversal cursor. It holds immutable values, never Android nodes or source handles. */
class ScreenReadCursor(val query: ScreenQuery, windows: List<ScreenWindow>) {
    private val queryKey = query.coverageKey()
    private val windows = windows.associateBy { it.id }
    private val selector = ScreenSelector(query)
    private val target = query.readScope.takeIf { it.mode == ScreenReadMode.UNTIL_TARGET }?.let { scope ->
        ScreenSelector(query.copy(region = null, text = if(scope.targetField == ScreenTargetField.TEXT)
            TextMatchSpec(listOf(scope.target), scope.targetTextMode) else TextMatchSpec(),
            viewId = if(scope.targetField == ScreenTargetField.VIEW_ID) scope.target else "",
            className = if(scope.targetField == ScreenTargetField.CLASS_NAME) scope.target else ""))
    }
    private val hits = BooleanArray(query.text.patterns.size)
    private var anyHit = false
    private val values = ArrayList<ScreenNode>()
    private var reason: ScreenReadEnd? = null
    private var targetKey: String? = null
    private val sampledWindows = HashSet<Int>()
    private val seen = HashSet<String>()
    var visitedNodes = 0; private set
    var countedNodes = 0; private set
    val done: Boolean get() = reason != null
    val stoppedNormally: Boolean get() = reason == ScreenReadEnd.RANGE_END ||
        reason == ScreenReadEnd.TARGET_FOUND || reason == ScreenReadEnd.MATCH_DECIDED
    val remainingVisits: Int get() {
        val budget = (query.maxNodes - visitedNodes).coerceAtLeast(0)
        val scope = query.readScope
        return if(scope.mode == ScreenReadMode.RANGE && scope.count == ScreenNodeCountMode.VISITED)
            minOf(budget, (scope.end - countedNodes).coerceAtLeast(0)) else budget
    }

    /** Call in canonical BFS order, before issuing the next platform request. */
    fun offer(node: ScreenNode) {
        if(done) return
        val window = windows[node.windowId] ?: return
        if(window.displayId != query.displayId || query.windowTypes.isNotEmpty() && window.type !in query.windowTypes ||
            query.packages.isNotEmpty() && window.packageName.isNotEmpty() && window.packageName !in query.packages) return
        if(!seen.add(node.key)) return
        if(visitedNodes >= query.maxNodes) { reason = ScreenReadEnd.INCOMPLETE; return }
        visitedNodes++
        sampledWindows += node.windowId
        val scope = query.readScope
        // Plain extraction applies its output selector once, after acquisition. A visited
        // range does not need text matching at every traversal step unless it is deciding.
        val matches = (query.decisionOnly || scope.count == ScreenNodeCountMode.FILTERED) &&
            selector.matchesNode(node, windows)
        val targetFound = target?.matchesNode(node, windows) == true
        if(targetFound) targetKey = node.key
        val counted = scope.count == ScreenNodeCountMode.VISITED || matches
        if(counted) countedNodes++
        val included = when(scope.mode) {
            ScreenReadMode.ALL -> true
            ScreenReadMode.RANGE -> counted && countedNodes in scope.start..scope.end
            ScreenReadMode.UNTIL_TARGET -> scope.targetOutput == ScreenTargetOutput.PREFIX || targetFound
        }
        if(included) {
            if(!query.decisionOnly || matches) values += node
            if(matches) {
                anyHit = true
                if(query.decisionOnly && query.text.combination == MatchCombination.ALL)
                    hits.indices.forEach { index -> if(!hits[index] && selector.pattern(index, node)) hits[index] = true }
            }
        }
        reason = when {
            scope.mode == ScreenReadMode.RANGE && countedNodes >= scope.end -> ScreenReadEnd.RANGE_END
            targetFound -> ScreenReadEnd.TARGET_FOUND
            query.decisionOnly && anyHit && (query.text.combination == MatchCombination.ANY || hits.all { it }) -> ScreenReadEnd.MATCH_DECIDED
            else -> null
        }
    }

    fun finish(snapshot: ScreenSnapshot): ScreenSnapshot {
        // Final deadline/source/transport failures still invalidate a scoped result. Only a
        // content change in a window we never visited is irrelevant after an intentional stop.
        val scopedIssues = if(stoppedNormally) snapshot.issues.filterNot {
            it.code == "WINDOW_CHANGED" && it.windowId !in sampledWindows
        } else snapshot.issues
        val stoppedNormally = reason == ScreenReadEnd.RANGE_END || reason == ScreenReadEnd.TARGET_FOUND
        val queryComplete = scopedIssues.isEmpty() && (stoppedNormally || reason == null && snapshot.complete)
        val full = snapshot.complete && reason == null && query.readScope.mode == ScreenReadMode.ALL &&
            !query.decisionOnly && query.projection == ScreenProjection.FULL
        val end = reason ?: if(queryComplete) ScreenReadEnd.EXHAUSTED else ScreenReadEnd.INCOMPLETE
        val issues = if(reason == ScreenReadEnd.INCOMPLETE && scopedIssues.none { it.code == "NODE_BUDGET" })
            scopedIssues + ScreenIssue("NODE_BUDGET", "达到此查询的实际节点访问预算") else scopedIssues
        return snapshot.copy(nodes = values.toList(), complete = full, issues = issues,
            coverage = ScreenReadCoverage(queryKey, query.readScope, visitedNodes, countedNodes,
                queryComplete && issues.isEmpty(), end, targetKey, query.projection, query.decisionOnly))
    }
}

/** Project an already available snapshot; platform collectors use the cursor during traversal. */
fun ScreenSnapshot.withReadScope(query: ScreenQuery): ScreenSnapshot {
    // A full source already satisfies an unbounded acquisition. Its output selector runs at
    // the caller; rebuilding the same list and joined text would penalize existing reads.
    if(coverage == null && query.readScope.mode == ScreenReadMode.ALL && !query.decisionOnly &&
        query.projection == ScreenProjection.FULL && nodes.size <= query.maxNodes &&
        (complete || issues.isNotEmpty())) return this
    if(coverage?.queryKey == query.coverageKey()) return this
    require(coverage == null || coverage.scope.mode == ScreenReadMode.ALL && !coverage.decisionOnly && coverage.projection == ScreenProjection.FULL) {
        "不能将另一节点范围或简化字段的快照当作完整输入"
    }
    val cursor = ScreenReadCursor(query, windows)
    for(node in nodes) { cursor.offer(node); if(cursor.done) break }
    // A raw partial result may have skipped nodes anywhere in the tree. Reaching N values
    // cannot prove these are the first N; only the live collector owns that proof.
    val source = if(!complete && issues.isEmpty()) copy(issues = listOf(
        ScreenIssue("INCOMPLETE_SOURCE", "来源未确认节点覆盖完整且未提供具体原因，不能据此判断范围内不存在")
    )) else this
    return cursor.finish(source)
}
