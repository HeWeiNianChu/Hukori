package com.hewei.hukori.ui

import com.hewei.hukori.model.VariableValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** Metadata only. Each opening refreshes; typing never starts queries or loads object/dictionary bodies. */
internal class InputVariableCatalog(private val read:(String)->Map<String,VariableValue>) {
    private data class Snapshot(val generation:Long,val values:Map<String,VariableValue>)
    private val cache=ConcurrentHashMap<String,Snapshot>()
    private val locks=ConcurrentHashMap<String,Mutex>()
    fun cached(owner:String,generation:Long)=cache[owner]?.takeIf{it.generation==generation}?.values.orEmpty()
    suspend fun load(owner:String,generation:Long):Map<String,VariableValue> = locks.getOrPut(owner){Mutex()}.withLock {
        withContext(Dispatchers.IO){read(owner)}.also { cache[owner]=Snapshot(generation,it) }
    }
}
