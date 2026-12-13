package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

/** Applies one app result at a time. Window visibility remains authoritative in the system snapshot. */
object ScreenSnapshotMerge {
    fun bounded(snapshot: ScreenSnapshot, query: ScreenQuery): ScreenSnapshot {
        var size = 0L
        val nodes = ArrayList<ScreenNode>()
        var reason: String? = null
        for(node in snapshot.nodes) {
            if(nodes.size >= query.maxNodes) { reason = "NODE_BUDGET"; break }
            size += ScreenContentBudget.estimate(node)
            if(size > ScreenContentBudget.MAX_RETAINED_BYTES) { reason = "MEMORY_BUDGET"; break }
            nodes += node
        }
        return if(reason == null) snapshot else snapshot.copy(nodes = nodes, complete = false,
            issues = snapshot.issues + ScreenIssue(reason, "合并后的屏幕内容达到读取预算"))
    }

    fun merge(system: ScreenSnapshot, app: ScreenSnapshot, query: ScreenQuery): ScreenSnapshot {
        require(app.userId == system.userId && app.displayId == system.displayId)
        val windows = system.windows.associateBy { it.id }
        val accepted = app.windows.filter { w -> windows[w.id]?.packageName == w.packageName && w.packageName in query.enhancedPackages }
            .map { it.id }.toSet()
        val issues = system.issues.filterNot { it.windowId in accepted && it.code in setOf("MISSING_NODE", "READ_FAILED", "MISSING_CONNECTION") }.toMutableList()
        issues += app.issues
        if(!app.complete && app.issues.isEmpty()) issues += ScreenIssue("ENHANCEMENT_INCOMPLETE", "应用返回了不完整的快照")
        if(app.windows.any { it.id !in accepted }) issues += ScreenIssue("UNVERIFIED_WINDOW", "应用窗口尚未与系统可见窗口对应")
        val nodes = system.nodes.filterNot { it.windowId in accepted } + app.nodes.filter { it.windowId in accepted }.map { node ->
            val window = windows.getValue(node.windowId)
            val bounds = node.boundsInScreen
            val regions = if(bounds == null) emptyList() else window.visibleRegions.mapNotNull { region ->
                val left = maxOf(bounds.left, region.left); val top = maxOf(bounds.top, region.top)
                val right = minOf(bounds.right, region.right); val bottom = minOf(bounds.bottom, region.bottom)
                if(left < right && top < bottom) ScreenRect(left, top, right, bottom) else null
            }
            node.copy(windowGeneration = window.generation, visibleRegions = regions,
                visible = node.visible && regions.isNotEmpty())
        }
        // App results arrive per process, in arbitrary completion order. Global ranges always
        // follow the system window order and each replacement tree's breadth-first child order.
        val grouped = nodes.groupBy { it.windowId }
        val ordered = ArrayList<ScreenNode>(nodes.size)
        system.windows.forEach { window -> ordered += ScreenSubtrees.ordered(grouped[window.id].orEmpty(), ordered.size) }
        return bounded(system.copy(nodes = ordered, issues = issues, complete = issues.isEmpty(), source = "SYSTEM_AND_APP", coverage = null), query)
    }
}
