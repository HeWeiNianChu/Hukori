package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

class VariableTriggerQueueTest {
    @Test fun waitsForPhysicalReleaseAndPreservesEveryOccurrence() {
        val busy=ConcurrentHashMap<String,String>();busy["a"]="old"
        val started=LinkedBlockingQueue<String>()
        val queue=VariableTriggerQueue({rule->"reserved".takeIf{busy.putIfAbsent(rule,it)==null}},
            {_,event,_,_->started.add(event.id)},{rule,id->busy.remove(rule,id)})
        try {
            val rule=RuleDefinition(id="a")
            repeat(3){assertTrue(queue.offer(rule,TriggerEvent(id="$it",provider=VariableTriggers.ID,userId=0),VariableFeedback()){true})}
            assertNull(started.poll());busy.remove("a");queue.wake()
            repeat(3){assertEquals("$it",started.poll(3,TimeUnit.SECONDS));busy.remove("a");queue.wake()}
        } finally { queue.close();assertTrue(queue.awaitClosed(3000)) }
    }
    @Test fun cancellationOwnsTheHandoffBetweenReservationAndActiveRegistration() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val returned=CountDownLatch(1)
        val cause=VariableFeedback()
        val queue=VariableTriggerQueue({"reservation"},{_,_,c,_->entered.countDown();release.await();assertTrue(c.cancelled);returned.countDown()},{_,_->})
        try {
            assertTrue(queue.offer(RuleDefinition(id="a"),TriggerEvent(provider=VariableTriggers.ID,userId=0),cause){true})
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            val causes=queue.causes("a");assertTrue(cause in causes);causes.forEach{it.cancel()};queue.discard(causes)
            release.countDown();assertTrue(returned.await(3,TimeUnit.SECONDS))
        } finally {release.countDown();queue.close();assertTrue(queue.awaitClosed(3000))}
    }
    @Test fun boundedOverflowAndStalePlansAreExplicitAndCloseCannotCreateAWorker() {
        val valid=AtomicBoolean(true)
        val queue=VariableTriggerQueue({null},{_,_,_,_->fail("must not run")},{_,_->})
        val rule=RuleDefinition(id="a");val event=TriggerEvent(provider=VariableTriggers.ID,userId=0)
        repeat(256){assertTrue(queue.offer(rule,event,VariableFeedback()){valid.get()})}
        assertFalse(queue.offer(rule,event,VariableFeedback()){true});assertEquals(1L,queue.overflow.get())
        valid.set(false);queue.wake();queue.close();queue.wake();assertTrue(queue.awaitClosed(3000))
        assertFalse(queue.offer(rule,event,VariableFeedback()){true})
    }
}
