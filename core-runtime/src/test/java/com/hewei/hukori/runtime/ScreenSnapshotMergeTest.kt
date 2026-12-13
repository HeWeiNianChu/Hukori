package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class ScreenSnapshotMergeTest {
    private val window=ScreenWindow(1,0,9,"app",bounds=ScreenRect(0,0,200,200),visibleRegions=listOf(ScreenRect(0,0,100,100)))
    private fun snapshot(nodes:List<ScreenNode>,windows:List<ScreenWindow> = listOf(window),issues:List<ScreenIssue> = emptyList()) =
        ScreenSnapshot(capturedAt=1,capturedNanos=1,durationNanos=1,userId=0,displayId=0,generation=1,windows=windows,nodes=nodes,complete=issues.isEmpty(),issues=issues)
    private fun node(id:String,rect:ScreenRect=ScreenRect(0,0,200,200))=ScreenNode(id,1,9,packageName="app",text=id,boundsInScreen=rect)
    private val query=ScreenQuery(enhancedPackages=setOf("app"))
    @Test fun mergedNodesUseSystemOcclusionAndGeneration() {
        val merged=ScreenSnapshotMerge.merge(snapshot(listOf(node("system"))),snapshot(listOf(node("shown"),node("hidden",ScreenRect(120,120,150,150))),listOf(window.copy(generation=20))),query)
        assertEquals(listOf("shown","hidden"),merged.nodes.map {it.id})
        assertEquals(listOf(ScreenRect(0,0,100,100)),merged.nodes.first().visibleRegions)
        assertEquals(9L,merged.nodes.first().windowGeneration)
        assertFalse(merged.nodes.last().visible)
    }
    @Test fun mergingKeepsBudgetAcrossSourcesAndDoesNotTreatUnknownWindowsAsVisible() {
        val unknown=window.copy(id=7)
        val result=ScreenSnapshotMerge.merge(snapshot(listOf(node("old"))),snapshot(listOf(node("new").copy(windowId=7)),listOf(unknown)),query)
        assertEquals(listOf("old"),result.nodes.map {it.id});assertFalse(result.complete)
        val bounded=ScreenSnapshotMerge.merge(snapshot(emptyList()),snapshot((1..6).map {node("$it")}),query.copy(maxNodes=3))
        assertEquals(3,bounded.nodes.size);assertFalse(bounded.complete);assertTrue(bounded.issues.any {it.code=="NODE_BUDGET"})
    }
    @Test fun enhancementDoesNotEraseWindowRaceAndCannotManufactureCompleteness() {
        val system=snapshot(emptyList(),issues=listOf(ScreenIssue("MISSING_NODE","missing",1),ScreenIssue("WINDOW_CHANGED","race",1)))
        val merged=ScreenSnapshotMerge.merge(system,snapshot(listOf(node("new"))).copy(complete=false),query)
        assertFalse(merged.complete);assertTrue(merged.issues.any {it.code=="WINDOW_CHANGED"})
        assertTrue(merged.issues.any {it.code=="ENHANCEMENT_INCOMPLETE"});assertFalse(merged.issues.any {it.code=="MISSING_NODE"})
    }
    @Test fun rejectsCrossUserOrDisplaySnapshots() {
        assertThrows(IllegalArgumentException::class.java) {ScreenSnapshotMerge.merge(snapshot(emptyList()),snapshot(emptyList()).copy(userId=10),query)}
        assertThrows(IllegalArgumentException::class.java) {ScreenSnapshotMerge.merge(snapshot(emptyList()),snapshot(emptyList()).copy(displayId=1),query)}
    }
    @Test fun globalRangeFollowsWindowThenBreadthFirstOrderAfterReplacement() {
        val second=window.copy(id=2,packageName="other")
        val system=snapshot(listOf(node("old"),node("second").copy(windowId=2,packageName="other")),listOf(window,second))
        val app=snapshot(listOf(node("root").copy(childIds=listOf("first","next")),
            node("next").copy(parentId="root",order=2),node("first").copy(parentId="root",order=1)))
        val scoped=query.copy(readScope=ScreenReadScope(ScreenReadMode.RANGE,start=2,end=3))
        val merged=ScreenSnapshotMerge.merge(system,app,query).withReadScope(scoped)
        assertEquals(listOf("first","next"),merged.nodes.map {it.id});assertTrue(merged.completeFor(scoped))
        assertFalse(merged.complete)
    }
}
