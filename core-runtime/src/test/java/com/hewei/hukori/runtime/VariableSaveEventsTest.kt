package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class VariableSaveEventsTest {
    @Test fun failedSaveStaysDirtyWithoutATimerUntilANewMutation() {
        val first=CountDownLatch(1);val second=CountDownLatch(1);val writes=AtomicInteger()
        val disk=object:VariablePersistence {
            override fun load(owner:String)=emptyMap<String,VariableValue>()
            override fun save(changes:List<VariableChange>) {
                if(writes.incrementAndGet()==1) { first.countDown();error("disk unavailable") }
                assertEquals("second",changes.single().value!!.scalar);second.countDown()
            }
        }
        val registry=VariableRegistry(disk)
        // Observe the production scheduler after its running callback returns; no sleep or retry loop.
        val writer=VariableRegistry::class.java.getDeclaredField("writer").apply { isAccessible=true }.get(registry) as ScheduledThreadPoolExecutor
        try {
            registry.create(registry.global,"value",VariableKind.STRING,"first")
            assertTrue(first.await(2,TimeUnit.SECONDS));writer.submit {}.get(2,TimeUnit.SECONDS)
            assertFalse(registry.info(registry.global,"value")!!.saved)
            assertEquals("disk unavailable",registry.saveError);assertTrue(writer.queue.isEmpty());assertEquals(1,writes.get())
            registry.set(registry.global,"value","second")
            assertTrue(second.await(2,TimeUnit.SECONDS));writer.submit {}.get(2,TimeUnit.SECONDS)
            assertTrue(registry.info(registry.global,"value")!!.saved)
            assertEquals("",registry.saveError);assertTrue(writer.queue.isEmpty());assertEquals(2,writes.get())
        } finally { registry.close() }
    }
    @Test fun mutationDuringAWriteStillSchedulesItsOwnBatch() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val saved=CountDownLatch(1)
        val writes=AtomicInteger()
        val disk=object:VariablePersistence {
            override fun load(owner:String)=emptyMap<String,VariableValue>()
            override fun save(changes:List<VariableChange>) {
                if(writes.incrementAndGet()==1) { entered.countDown();check(release.await(3,TimeUnit.SECONDS)) }
                else { assertEquals("new",changes.single().value!!.scalar);saved.countDown() }
            }
        }
        val registry=VariableRegistry(disk)
        try {
            registry.create(registry.global,"value",VariableKind.STRING,"old")
            assertTrue(entered.await(2,TimeUnit.SECONDS));registry.set(registry.global,"value","new");release.countDown()
            assertTrue(saved.await(2,TimeUnit.SECONDS));registry.flush();assertTrue(registry.info(registry.global,"value")!!.saved)
        } finally { release.countDown();registry.close() }
    }
}
