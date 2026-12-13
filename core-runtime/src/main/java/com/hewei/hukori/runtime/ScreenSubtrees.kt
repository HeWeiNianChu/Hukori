package com.hewei.hukori.runtime

import com.hewei.hukori.model.ScreenNode

/** An unknown source or broken ancestry deliberately falls back to a complete window read. */
object ScreenSubtrees {
    data class Plan(val roots:List<ScreenNode>,val retained:List<ScreenNode>)
    fun plan(nodes:List<ScreenNode>,dirty:Set<String>):Plan? {
        if(dirty.isEmpty() || dirty.size>64) return null
        val index=nodes.associateBy {it.id}
        if(index.size!=nodes.size || dirty.any {it !in index})return null
        val roots=ArrayList<ScreenNode>()
        for(id in dirty) {
            val seen=hashSetOf(id);var parent=index.getValue(id).parentId;var covered=false
            while(parent!=null) {
                if(!seen.add(parent) || parent !in index)return null
                if(parent in dirty){covered=true;break}
                parent=index.getValue(parent).parentId
            }
            if(!covered)roots+=index.getValue(id)
        }
        val children=nodes.groupBy {it.parentId}
        val removed=HashSet<String>();val pending=java.util.ArrayDeque(roots.map {it.id})
        while(pending.isNotEmpty()) {
            val id=pending.removeFirst()
            if(removed.add(id))children[id].orEmpty().forEach {pending.add(it.id)}
        }
        return Plan(roots.sortedBy {it.order},nodes.filter {it.id !in removed})
    }
    fun ordered(nodes:List<ScreenNode>,offset:Int):List<ScreenNode> {
        val index=nodes.associateBy {it.id};val children=nodes.groupBy {it.parentId}
        val pending=java.util.ArrayDeque(nodes.filter {it.parentId !in index}.sortedBy {it.order})
        val result=ArrayList<ScreenNode>();val seen=HashSet<String>()
        while(pending.isNotEmpty()) {
            val node=pending.removeFirst()
            if(!seen.add(node.id))continue
            result+=node.copy(order=offset+result.size)
            val known=node.childIds.mapNotNull(index::get)
            (known+children[node.id].orEmpty().filter {it.id !in node.childIds}).forEach(pending::add)
        }
        nodes.filter {it.id !in seen}.forEach {result+=it.copy(order=offset+result.size)}
        return result
    }
}
