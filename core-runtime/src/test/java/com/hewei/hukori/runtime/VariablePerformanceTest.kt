package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.lang.management.ManagementFactory

class VariablePerformanceTest {
    @Volatile private var sink:Any?=null
    @Test fun hotLookupDoesNotReadPersistenceOrScaleWithLibrarySize() {
        var loads=0
        val storage=object:VariablePersistence{override fun load(owner:String):Map<String,VariableValue>{loads++;return emptyMap()};override fun save(changes:List<VariableChange>) {}}
        for(size in listOf(10,1000,10000)) {
            val r=VariableRegistry(storage)
            repeat(size){r.create(r.global,"v$it",VariableKind.INT,it.toLong())};r.flush()
            val key="v${size-1}";val before=loads
            repeat(20000){r.cell(r.global,key)}
            val bean=ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
            val thread=Thread.currentThread().id
            val startAllocation=bean?.getThreadAllocatedBytes(thread) ?: 0L
            repeat(100000){sink=r.cell(r.global,key)?.value}
            val pureAllocation=(bean?.getThreadAllocatedBytes(thread) ?: startAllocation)-startAllocation
            val bytes=bean?.getThreadAllocatedBytes(thread) ?: 0L
            val samples=LongArray(10000)
            for(i in samples.indices){val start=System.nanoTime();val value=r.cell(r.global,key)!!.value; samples[i]=System.nanoTime()-start;assertEquals((size-1).toLong(),value)}
            val allocated=(bean?.getThreadAllocatedBytes(thread) ?: bytes)-bytes;samples.sort()
            assertEquals(before,loads)
            println("VARIABLE_BENCH size=$size n=${samples.size} p50ns=${samples[5000]} p95ns=${samples[9500]} p99ns=${samples[9900]} allocatedIncludingHarness=$allocated pureLookup100kBytes=$pureAllocation")
            r.close()
        }
    }
    @Test fun repeatedObjectCyclesLeaveNoRegistryReferences() {
        val r=VariableRegistry();repeat(10000){r.create(r.global,"instance",VariableKind.OBJECT,Any());r.delete(r.global,"instance")}
        assertEquals(0,r.objectCount());assertFalse(r.hasObjects());assertTrue(r.names(r.global).isEmpty());r.close()
    }
}
