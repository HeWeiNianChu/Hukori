package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PreparedRuntimeTest {
    @Test fun preparedRhinoScopeDoesNotLeakBetweenCalls() {
        val script=RhinoEngine().prepare("var privateState = typeof privateState === 'undefined' ? 1 : privateState + 1; privateState;")
        assertEquals("1",script.execute(emptyMap(),RunToken()));assertEquals("1",script.execute(emptyMap(),RunToken()))
    }
    @Test fun preparedMvelKeepsTypedResults() {
        val script=MvelEngine().prepare("value + 1")
        assertEquals(4,script.execute(mapOf("value" to 3),RunToken()));assertEquals(5,script.execute(mapOf("value" to 4),RunToken()))
    }
    @Test fun publishReportsSyntaxErrorWithoutDiscardingPreviousRule() {
        RuleEngine("owned-test").use { engine ->
            val valid=Samples.command().copy(actions=listOf(ScriptNode(source="7")))
            engine.prepareRule(valid)
            assertThrows(Exception::class.java){engine.prepareRule(valid.copy(actions=listOf(ScriptNode(source="var = ;"))))}
            val id=engine.run(valid);val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3)
            while(engine.executionRecords(listOf(id)).single().status==RunStatus.RUNNING && System.nanoTime()<until)Thread.yield()
            assertEquals(RunStatus.SUCCESS,engine.executionRecords(listOf(id)).single().status)
        }
    }
    @Test fun nullReturningPreparedMvelDoesNotExecuteTwice() {
        val key="hukori.test.prepared.null";System.setProperty(key,"0")
        try {RuleEngine("owned-test").use { engine->
            val node=ScriptNode(language=Language.MVEL,source="System.setProperty('$key', Integer.toString(Integer.parseInt(System.getProperty('$key')) + 1)); null;")
            val rule=Samples.command().copy(conditions=emptyList(),actions=listOf(node));engine.prepareRule(rule)
            val id=engine.run(rule);val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3)
            while(engine.executionRecords(listOf(id)).single().status==RunStatus.RUNNING && System.nanoTime()<until)Thread.yield()
            assertEquals(RunStatus.SUCCESS,engine.executionRecords(listOf(id)).single().status)
            assertEquals("1",System.getProperty(key))
        }}finally{System.clearProperty(key)}
    }
    @Test fun boundedQueueDoesNotWaitForConsumer() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        HookEventQueue<Int>(2){entered.countDown();release.await(2,TimeUnit.SECONDS)}.use { q->
            assertTrue(q.offer("a"){1});assertTrue(entered.await(1,TimeUnit.SECONDS))
            assertTrue(q.offer("b"){2});assertFalse(q.offer("b"){error("duplicate must not capture")})
            assertTrue(q.offer("c"){3});assertFalse(q.offer("d"){error("full must not capture")})
            assertEquals(2,q.dropped.get());release.countDown()
        }
    }
    @Test fun hostileObjectIsNeverStringified() {
        val obj=object {override fun toString():String=error("must not run")}
        assertEquals("<${obj.javaClass.name}>",HookScalars.capture(obj))
        assertEquals(2048,HookScalars.capture("x".repeat(3000))!!.length)
    }
    @Test fun concurrentProducersWakeSleepingConsumerWithoutLostNotifications(){
        val received=java.util.concurrent.atomic.AtomicInteger();val attempts=8000;val done=CountDownLatch(attempts)
        HookEventQueue<Int>(64){received.incrementAndGet();done.countDown()}.use{q->
            val workers=(0..7).map{i->Thread{repeat(1000){j->if(!q.offer("$i-$j"){j})done.countDown();if(j%31==0)Thread.yield()}}.apply{start()}}
            workers.forEach{it.join(5000)};assertTrue(done.await(5,TimeUnit.SECONDS));assertEquals(attempts.toLong(),received.get()+q.dropped.get())
        }
    }
}
