package com.hewei.hukori.runtime
import com.hewei.hukori.model.ScreenNode
import org.junit.Assert.*
import org.junit.Test
class ScreenSubtreesTest {
    private val nodes=listOf(
        ScreenNode("1",1,1,childIds=listOf("2","3"),order=0),
        ScreenNode("2",1,1,parentId="1",childIds=listOf("4"),order=1),
        ScreenNode("3",1,1,parentId="1",order=2),
        ScreenNode("4",1,1,parentId="2",order=3))
    @Test fun nestedChangesAreReadOnceAndUnchangedSiblingIsReused() {
        val plan=ScreenSubtrees.plan(nodes,setOf("2","4"))!!
        assertEquals(listOf("2"),plan.roots.map {it.id})
        assertEquals(listOf("1","3"),plan.retained.map {it.id})
        val replacement=listOf(nodes[1].copy(childIds=listOf("5")),ScreenNode("5",1,1,parentId="2",order=3))
        val result=ScreenSubtrees.ordered(plan.retained+replacement,10)
        assertEquals(listOf("1","2","3","5"),result.map {it.id})
        assertEquals(listOf(10,11,12,13),result.map {it.order})
    }
    @Test fun unknownSourceAndInvalidAncestryFallBackToWindowRead() {
        assertNull(ScreenSubtrees.plan(nodes,setOf("unknown")))
        assertNull(ScreenSubtrees.plan(nodes.map {if(it.id=="1")it.copy(parentId="4")else it},setOf("2")))
        assertEquals(emptyList<ScreenNode>(),ScreenSubtrees.plan(nodes,setOf("1"))!!.retained)
    }
}
