package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class ExecutionHistoryTest {
    @Test fun terminalLookupSurvivesVisibleHistoryEviction() {
        val results = LinkedBlockingQueue<ExecutionRecord>()
        RuleEngine("test",changed = { if(it.status != RunStatus.RUNNING) results.offer(it) }).use { engine ->
            var first = ""
            repeat(65) { index ->
                val id = engine.run(RuleDefinition(id = "job:$index",name = "job $index",hook = null,actions = emptyList()))
                if(index == 0) first = id
                assertNotNull(results.poll(3,TimeUnit.SECONDS))
            }
            assertFalse(engine.records().any { it.id == first })
            assertEquals(RunStatus.SUCCESS,engine.executionRecords(listOf(first)).single().status)
        }
    }
    @Test fun activeJobIsNeverEvictedAndContinuedFailureIsNotTerminalEarly() {
        val results = LinkedBlockingQueue<ExecutionRecord>()
        RuleEngine("test",changed = { results.offer(it) }).use { engine ->
            val slow = RuleDefinition(id="long",name="long",hook=null,actions=listOf(
                ScriptNode(source="throw Error('expected')",continueOnError=true),
                ScriptNode(source="java.lang.Thread.sleep(1500); 42;")))
            val id = engine.run(slow)
            repeat(55) { i ->
                val fast = engine.run(RuleDefinition(id="fast:$i",name="fast",hook=null,actions=emptyList()))
                val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3)
                while(engine.executionRecords(listOf(fast)).single().status==RunStatus.RUNNING && System.nanoTime()<until) Thread.sleep(2)
            }
            assertEquals(RunStatus.RUNNING,engine.executionRecords(listOf(id)).single().status)
            engine.cancel(id)
            assertEquals(RunStatus.CANCELLED,engine.executionRecords(listOf(id)).single().status)
        }
    }
}
