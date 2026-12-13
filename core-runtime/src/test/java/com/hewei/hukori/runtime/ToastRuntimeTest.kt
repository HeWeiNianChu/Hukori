package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ToastRuntimeTest {
    @Test fun expandsTextAndPreservesSourceAndDuration() {
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val handlers=CapabilityHandlers();var observed:ToastConfiguration?=null
            ToastRuntime.register(handlers,host,ToastPort { config,_->observed=config;"SUBMITTED" })
            val node=ScriptNode(provider=ToastCapability.SHOW,configuration=mapOf("message" to JsonPrimitive("到点 {hour}"),"source" to JsonPrimitive("APP"),"duration" to JsonPrimitive("LONG")))
            val token=RunToken().apply{executionScope=0}
            assertEquals("SUBMITTED",handlers.execute(ToastCapability.SHOW,node,mapOf("hour" to 9),token))
            assertEquals(ToastConfiguration("APP","到点 9","LONG"),observed)
            observed=null;token.cancelled=true
            assertThrows(java.util.concurrent.CancellationException::class.java){handlers.execute(ToastCapability.SHOW,node,emptyMap(),token)}
            assertNull(observed)
        }
    }
    @Test fun unavailableSourceFailsWithoutChangingAttribution() {
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val handlers=CapabilityHandlers();val calls=AtomicInteger()
            ToastRuntime.register(handlers,host,ToastPort { _,_->calls.incrementAndGet();throw CapabilityUnavailable("missing bridge") })
            val node=ScriptNode(provider=ToastCapability.SHOW,configuration=mapOf("message" to JsonPrimitive("x"),"source" to JsonPrimitive("APP")))
            assertThrows(CapabilityUnavailable::class.java){handlers.execute(ToastCapability.SHOW,node,emptyMap(),RunToken().apply{executionScope=0})}
            assertEquals(1,calls.get())
        }
    }
    @Test fun wakeLeaseReleasedOnSkipCancellationAndSuccess() {
        val entered=CountDownLatch(1);val unblock=CountDownLatch(1)
        val first=AtomicInteger();val second=AtomicInteger();val success=AtomicInteger()
        RuleEngine("test",configureHandlers={ h->h.register("test.wait",ActionHandler { _,_,_->entered.countDown();unblock.await();true },ConditionHandler{true}) }).use { engine ->
            val rule=RuleDefinition(id="lease",hook=null,actions=listOf(ScriptNode(provider="test.wait")))
            val id=engine.run(rule,executionLease=AutoCloseable { first.incrementAndGet() })
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            engine.run(rule,executionLease=AutoCloseable { second.incrementAndGet() })
            assertEquals(1,second.get());assertEquals(0,first.get())
            engine.cancel(id);assertEquals(1,first.get());unblock.countDown()
            val record=engine.records().single { it.id==id }
            assertNotNull(record.firstActionStartedAt)
            assertTrue(record.firstActionStartedAt!! >= record.startedAt)
            val completed=engine.run(RuleDefinition(id="success",hook=null,actions=emptyList()),executionLease=AutoCloseable { success.incrementAndGet() })
            val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
            while(success.get()==0 && System.nanoTime()<until)Thread.yield()
            assertEquals(1,success.get())
        }
        assertEquals(1,first.get());assertEquals(1,second.get())
    }
}
