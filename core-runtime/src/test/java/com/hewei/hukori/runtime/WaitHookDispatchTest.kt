package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class WaitHookDispatchTest {
    class Target { fun value(input:Int)=input }
    @Test fun waitOccurrencesStayOrderedWhileOrdinaryOwnersStillCoalesce() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val delivered=LinkedBlockingQueue<MethodEvent>()
        val failures=AtomicInteger()
        val queue=HookEventQueue<MethodEvent>(32) { event ->
            if(event.owners.single().id=="block"){entered.countDown();check(release.await(4,TimeUnit.SECONDS))}
            else delivered.offer(event)
        }
        try {
            val spec=HookSpec(phase=Phase.AFTER)
            queue.offerOccurrence { MethodEvent(listOf(HookOwner("block",1,spec)),Phase.AFTER,emptyList(),emptyList(),null,"",null,0) }
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            val ordinary=HookOwner("ordinary",1,spec);val waiting=HookOwner("wait",1,spec,commandId="hukori.wait.test")
            val owners=MethodOwners(listOf(ordinary,waiting),emptyList(),listOf(ordinary,waiting),emptyList(),emptyList())
            val callback=MethodHookCallback(Target::class.java.getMethod("value",Int::class.javaPrimitiveType),{owners},{0},queue,ThreadLocal(),{Any()},{_,_->failures.incrementAndGet()})
            repeat(5) { value -> assertEquals(value,callback.invoke(Target(),{arrayOf(value)}) { value }) }
            release.countDown()
            val events=(0..5).map { requireNotNull(delivered.poll(4,TimeUnit.SECONDS)) }
            assertEquals(1,events.count { it.owners.single().id=="ordinary" })
            assertEquals((0..4).map(Int::toString),events.filter { it.owners.single().id=="wait" }.map { it.args.single() })
            assertEquals(0,failures.get())
        } finally { release.countDown();queue.close();assertTrue(queue.awaitClosed(3000)) }
    }
    @Test fun consumerFailureAndOccurrenceOverflowAreObservable() {
        val failure=CompletableFuture<Throwable>()
        HookEventQueue<Int>(1,onFailure={_,error->failure.complete(error)}) { error("consumer") }.use { queue ->
            assertTrue(queue.offerOccurrence { 1 });assertEquals("consumer",failure.get(3,TimeUnit.SECONDS).message)
        }
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val queue=HookEventQueue<Int>(1) { entered.countDown();release.await() }
        try {
            assertTrue(queue.offerOccurrence { 1 });assertTrue(entered.await(3,TimeUnit.SECONDS))
            assertTrue(queue.offerOccurrence { 2 });assertFalse(queue.offerOccurrence { 3 });assertEquals(1,queue.dropped.get())
        } finally { release.countDown();queue.close();assertTrue(queue.awaitClosed(3000)) }
    }
}
