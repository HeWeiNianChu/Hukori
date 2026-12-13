package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*

class VariableOccurrencesTest {
    @Test fun orderedCommittedSnapshotsSkipSameValueAndStartupButIncludeDeleteAndAtomicEdit() {
        val disk=object:VariablePersistence {
            override fun load(owner:String)=if(owner.isEmpty())mapOf("seed" to VariableValue("loaded"))else emptyMap()
            override fun save(changes:List<VariableChange>) {}
        }
        VariableRegistry(disk).use { r ->
            val seen=LinkedBlockingQueue<VariableOccurrence>()
            r.occurrences.subscribe(seen::add).use {
                r.set(r.global,"seed","loaded")
                r.create(r.global,"count",VariableKind.INT,1L)
                r.set(r.global,"count",1L)
                r.edit(r.global,"count","renamed",VariableValue(type=VariableType.INT64,scalar="2"))
                r.delete(r.global,"renamed")
                r.create(r.command(RuleDefinition(id="local")),"private",VariableKind.STRING,"not global")
                r.set(r.global,"seed","sentinel")
                val rows=List(4){requireNotNull(seen.poll(3,TimeUnit.SECONDS))}
                assertEquals(listOf("ADD","RENAME","DELETE","UPDATE"),rows.map{it.values.getValue("operation").jsonPrimitive.content})
                assertEquals(JsonPrimitive(1L),rows[1].values["oldValue"])
                assertEquals(JsonPrimitive(2L),rows[1].values["newValue"])
                assertEquals(JsonPrimitive("count"),rows[1].values["oldName"])
                assertEquals(JsonPrimitive("MISSING"),rows[2].values["newValueStatus"])
                assertTrue(rows.zipWithNext().all{it.first.revision<it.second.revision})
                assertEquals(rows[0].timestamp,rows[0].event(12).timestamp)
                assertNull(seen.poll())
            }
        }
    }
    @Test fun failingSubscriberDoesNotBlockOtherOwnersAndSecretOrObjectNeverEscapes() {
        VariableRegistry().use { r ->
            val seen=LinkedBlockingQueue<VariableOccurrence>()
            r.occurrences.subscribe{error("owned failure")}.use {
                r.occurrences.subscribe(seen::add).use {
                    r.define(r.global,"secret",VariableValue("hidden",secret=true))
                    r.create(r.global,"object",VariableKind.OBJECT,Any(),borrowed=true)
                    val secret=requireNotNull(seen.poll(3,TimeUnit.SECONDS));val obj=requireNotNull(seen.poll(3,TimeUnit.SECONDS))
                    assertEquals(JsonNull,secret.values["newValue"]);assertEquals(JsonPrimitive("SECRET"),secret.values["newValueStatus"])
                    assertEquals(JsonNull,obj.values["newValue"]);assertEquals(JsonPrimitive("OBJECT"),obj.values["newValueStatus"])
                    assertEquals(2L,r.occurrences.failures.get());assertEquals("owned failure",r.occurrences.lastError)
                }
            }
            r.delete(r.global,"object")
        }
    }
    @Test fun concurrentMutationsPublishOnceInCommitOrderWithoutConflation() {
        VariableRegistry().use { r ->
            r.create(r.global,"counter",VariableKind.INT,0L)
            val rows=CopyOnWriteArrayList<VariableOccurrence>();val done=CountDownLatch(160)
            r.occurrences.subscribe{rows+=it;done.countDown()}.use {
                val workers=Executors.newFixedThreadPool(4)
                try { val tasks=List(4){workers.submit{repeat(40){r.modify(r.global,"counter","Plus1",null)}}};tasks.forEach{it.get(3,TimeUnit.SECONDS)} }
                finally {workers.shutdown();assertTrue(workers.awaitTermination(3,TimeUnit.SECONDS))}
                assertTrue(done.await(3,TimeUnit.SECONDS))
                assertEquals((1L..160L).toList(),rows.map{it.values.getValue("newValue").jsonPrimitive.long})
                assertEquals(0L,r.occurrences.overflow)
            }
        }
    }
    @Test fun cancellationGenerationSurvivesTransitAndDoesNotSuppressReentry() {
        val epoch=java.util.concurrent.atomic.AtomicLong()
        val cause=VariableFeedback();cause.join("a",epoch);repeat(100){cause.join("a",epoch);assertFalse(cause.cancelled)}
        epoch.incrementAndGet();assertTrue(cause.cancelled)
        assertFalse(VariableFeedback().also{it.join("a",epoch)}.cancelled)
    }
    @Test fun atomicRenameAndValueEditPublishesOneFinalCellMapAndOneOccurrence() {
        val registry=VariableRegistry()
        registry.create(registry.global,"before",VariableKind.INT,1L)
        val cells=CopyOnWriteArrayList<Map<String,VariableRegistry.Cell?>>()
        val occurrences=LinkedBlockingQueue<VariableOccurrence>()
        try {
            registry.observeCells(registry.global,setOf("before","after")) { values,_,error ->
                check(error==null);cells+=values
            }.use {
                registry.occurrences.subscribe(occurrences::add).use {
                    registry.edit(registry.global,"before","after",VariableValue(type=VariableType.INT64,scalar="2"))
                    val event=requireNotNull(occurrences.poll(3,TimeUnit.SECONDS))
                    assertEquals(JsonPrimitive("RENAME"),event.values["operation"])
                    assertEquals(JsonPrimitive(1L),event.values["oldValue"])
                    assertEquals(JsonPrimitive(2L),event.values["newValue"])
                    assertEquals("one seed and one final atomic notification",2,cells.size)
                    assertEquals(1L,cells[0]["before"]?.value);assertNull(cells[0]["after"])
                    assertEquals(setOf("before","after"),cells[1].keys)
                    assertNull(cells[1]["before"]);assertEquals(2L,cells[1]["after"]?.value)
                    assertEquals(event.revision,cells[1]["after"]?.revision)
                }
            }
        } finally { registry.close();assertTrue(registry.awaitClosed(3000)) }
        assertNull(occurrences.poll())
        assertEquals(0,registry.stateSubscriptionCount)
    }

}
