package com.hewei.hukori.data

import com.hewei.hukori.model.*

data class GestureShareRequest(val rules:List<RuleDefinition>,val collections:List<CommandCollection>,
    val components:List<CapabilityDefinition>,val dependencies:GestureDependencies)
data class GesturePreviewPath(val geometry:GestureGeometry,val points:List<Pair<Float,Float>>)

/** Pure trajectory preview, bounded independently of the recorder. Never invokes any input API. */
fun gesturePreview(input:java.io.InputStream,metadata:GestureMetadata):List<GesturePreviewPath> {
    val paths=ArrayList<GesturePreviewPath>();val current=HashMap<Int,MutableList<Pair<Float,Float>>>()
    var geometry=metadata.geometry;var sample=0;var budget=8192
    val stride=(metadata.samples/2048).coerceAtLeast(1)
    fun finish(id:Int){current.remove(id)?.takeIf{it.isNotEmpty()}?.let{if(paths.size<512)paths+=GesturePreviewPath(geometry,it.toList())}}
    GestureCodec.Reader(input).use {reader->while(true)when(val p=reader.next() ?: break) {
        is GesturePacket.Geometry->{current.keys.toList().forEach(::finish);geometry=p.value}
        is GesturePacket.Motion->{val m=p.value
            if(m.phase==0 || m.phase==5)if(paths.size+current.size<512)current[m.pointers[m.index].id]=ArrayList()
            m.samples.forEach{s->val include=sample++%stride==0 || m.phase!=2
                if(include && budget>0)m.pointers.forEachIndexed{i,pointer->current[pointer.id]?.let{points->
                    if(budget>0){points+=s.coords[i].let{it.x to it.y};budget--}
                }}
            }
            if(m.phase==1 || m.phase==6)finish(m.pointers[m.index].id)
            if(m.phase==3)current.keys.toList().forEach(::finish)
        }
        is GesturePacket.End->current.keys.toList().forEach(::finish)
    } }
    return paths
}

/** A preview owns its files; an import borrows them until the synchronous store commit really exits. */
class GestureImportResources(private val preview: ImportPreview?) : AutoCloseable {
    private val lock = Any()
    private var ownerClosed = false
    private var borrowers = 0
    fun acquire(): AutoCloseable {
        synchronized(lock) { check(!ownerClosed); borrowers++ }
        val released = java.util.concurrent.atomic.AtomicBoolean()
        return AutoCloseable {
            if (released.compareAndSet(false, true)) {
                val discard = synchronized(lock) { borrowers--; ownerClosed && borrowers == 0 }
                if (discard) GesturePackage.discard(preview)
            }
        }
    }
    override fun close() {
        val discard = synchronized(lock) {
            if (ownerClosed) false else { ownerClosed = true; borrowers == 0 }
        }
        if (discard) GesturePackage.discard(preview)
    }
}

/** Handles withContext's prompt-cancellation gap after files have been created but before publication. */
suspend fun loadGesturePreview(load: () -> ImportPreview): ImportPreview {
    var candidate: ImportPreview? = null
    try {
        val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { load().also { candidate = it } }
        candidate = null
        return result
    } finally { GesturePackage.discard(candidate) }
}
