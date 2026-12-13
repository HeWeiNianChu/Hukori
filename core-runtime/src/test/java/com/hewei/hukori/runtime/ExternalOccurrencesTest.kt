package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*

class ExternalOccurrencesTest {
    @Test fun completionRequiresEveryPhysicalExitAndOnlySuccessfulRunsContinue() {
        val receipts=mutableListOf<ExternalReceipt>();val occurrences=ExternalOccurrences(receipts::add)
        occurrences.begin("event",0)
        val a=occurrences.execution("event","a",listOf("ta"),listOf("browser.a"))
        val b=occurrences.execution("event","b",listOf("tb"),listOf("browser.b"))
        a.bind("ea",null);b.bind("eb",null);occurrences.seal("event")
        occurrences.changed(record("ea","a",RunStatus.SUCCESS));a.close()
        occurrences.changed(record("eb","b",RunStatus.CANCELLED))
        assertFalse(receipts.last().complete);assertEquals(listOf("event"),occurrences.active(0))
        b.close()
        assertTrue(receipts.last().complete);assertEquals(setOf("browser.a"),receipts.last().browsers)
        assertTrue(occurrences.active(0).isEmpty())
        assertTrue(receipts.zipWithNext().all { (a,b)->a.revision<b.revision })
    }
    @Test fun immediateRetirementAndTerminalNotificationBeforeBindingCannotBeLost() {
        val receipts=mutableListOf<ExternalReceipt>();val occurrences=ExternalOccurrences(receipts::add)
        occurrences.begin("event",0)
        val ticket=occurrences.execution("event","a",listOf("ta"),emptyList())
        ticket.close();occurrences.changed(record("ea","a",RunStatus.SKIPPED))
        ticket.bind("ea",record("ea","a",RunStatus.RUNNING));occurrences.seal("event")
        assertTrue(receipts.last().complete);assertEquals(RunStatus.SKIPPED,receipts.last().executions.single().status)
        val count=receipts.size;ticket.close();occurrences.changed(record("ea","a",RunStatus.SUCCESS))
        assertEquals(count,receipts.size)
    }
    @Test fun capacityDuplicateAndNoMatchesHaveDeterministicRetirement() {
        val receipts=mutableListOf<ExternalReceipt>();val occurrences=ExternalOccurrences(receipts::add,1)
        occurrences.begin("event",0)
        assertThrows(IllegalStateException::class.java){occurrences.begin("event",0)}
        assertThrows(IllegalStateException::class.java){occurrences.begin("other",0)}
        occurrences.seal("event");assertTrue(receipts.single().complete)
        occurrences.begin("other",10);assertTrue(occurrences.active(0).isEmpty())
        assertEquals(listOf("other"),occurrences.active(10))
        val ticket=occurrences.execution("other","a",emptyList(),emptyList());ticket.failed();occurrences.seal("other","failed")
        assertTrue(receipts.last().complete);assertTrue(receipts.last().browsers.isEmpty())
    }
    @Test fun engineCancellationKeepsRetirementLeaseUntilUninterruptibleHandlerExits() {
        val entered=CountDownLatch(1);val release=CompletableFuture<Unit>();val retired=CountDownLatch(1)
        val terminal=LinkedBlockingQueue<ExecutionRecord>()
        val engine=RuleEngine("external-test",changed={ if(it.status!=RunStatus.RUNNING)terminal.offer(it) },configureHandlers={ handlers ->
            handlers.registerPrepared("external.test", { object:PreparedScript {
                override fun execute(bindings:Map<String,Any?>,token:RunToken):Any { entered.countDown();release.join();return true }
                override fun close()=Unit
            } },ConditionHandler { it as Boolean })
        })
        try {
            val rule=Samples.command().copy(conditions=emptyList(),actions=listOf(ScriptNode(provider="external.test")))
            val id=engine.run(rule,retirementLease=AutoCloseable { retired.countDown() })
            assertTrue(entered.await(3,TimeUnit.SECONDS));engine.cancel(id)
            assertEquals(RunStatus.CANCELLED,terminal.poll(3,TimeUnit.SECONDS)?.status)
            assertEquals(1L,retired.count)
            release.complete(Unit);assertTrue(retired.await(3,TimeUnit.SECONDS))
        } finally { release.complete(Unit);engine.close();assertTrue(engine.awaitClosed(3000)) }
    }
    private fun record(id:String,rule:String,status:RunStatus)=ExecutionRecord(id=id,ruleId=rule,ruleName=rule,environment="test",status=status,
        triggerEvent=TriggerEvent(id="event",provider=ExternalTriggers.BROWSER,userId=0))
}
