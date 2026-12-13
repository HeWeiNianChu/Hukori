package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class NotificationBatchTest {
    private data class Record(val key:String,val time:Long=1,val revision:Any=Any())
    @Test fun batchOneTwentyAndHundredReadOnceThenCheckOnlyEachKey() {
        for(size in listOf(1,20,100)) {
            var initialReads=0;var rechecks=0;var submissions=0
            val active=(1..size).map { Record("key$it") }.associateBy { it.key }
            fun initial():List<Record> { initialReads++;return active.values.toList() }
            val result=NotificationBatch.run(initial(),{ it.key },{}, { rechecks++;active[it.key] }, { a,b->a.revision===b.revision }, { submissions++ }, { false })
            assertEquals(1,initialReads);assertEquals(size,rechecks);assertEquals(size,submissions)
            assertTrue(result.all { it["status"]=="SUBMITTED" })
        }
    }
    @Test fun equalTimestampReplacementIsSkippedAndRecheckFailurePreservesPartialResults() {
        val initial=(1..4).map { Record("$it") }
        val results=NotificationBatch.run(initial,{ it.key },{}, { row->when(row.key) {
            "2"->row.copy(revision=Any());"3"->throw IllegalStateException("read failed");else->row
        } }, { a,b->a.revision===b.revision }, {}, { false })
        assertEquals(listOf("SUBMITTED","GONE_OR_CHANGED","UNKNOWN","SUBMITTED"),results.map { it["status"] })
    }
}
