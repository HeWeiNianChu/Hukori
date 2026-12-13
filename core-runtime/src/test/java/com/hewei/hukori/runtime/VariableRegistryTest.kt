package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class VariableRegistryTest {
    private class MemoryDisk:VariablePersistence {
        val data=ConcurrentHashMap<String,MutableMap<String,VariableValue>>()
        @Volatile var fail=false
        override fun load(owner:String)=data[owner]?.toMap()
        override fun save(changes:List<VariableChange>){check(!fail){"disk_failure"};changes.forEach{c->val map=data.computeIfAbsent(c.owner){ConcurrentHashMap()};if(c.value==null)map.remove(c.name)else map[c.name]=c.value}}
    }
    @Test fun invalidationsObserveCommittedValues() {
        VariableRegistry().use { registry ->
            val space=registry.global
            registry.define(space,"watched",VariableValue("initial"))
            val seen=LinkedBlockingQueue<Pair<Long,VariableRegistry.Cell?>>()
            val checkedRevision=AtomicLong()
            registry.subscribe("",setOf("watched")) { revision ->
                // These invalidate a view, not one business event per write. A publication
                // racing the previous worker's reschedule may repeat an already checked revision.
                // Still inspect the first callback for each new revision: early publication
                // must continue to fail the committed-cell assertion below.
                if(revision>checkedRevision.getAndAccumulate(revision,::maxOf))
                    seen.add(revision to registry.cell(space,"watched"))
            }.use {
                repeat(10_000) { index ->
                    val committed=registry.set(space,"watched",index.toString())
                    val event=requireNotNull(seen.poll(3,TimeUnit.SECONDS)) { "Missing invalidation $index" }
                    assertEquals(committed.revision,event.first)
                    assertEquals("Invalidation preceded commit at $index",committed,event.second)
                }
                registry.clear(space,"watched")
                assertNull(requireNotNull(seen.poll(3,TimeUnit.SECONDS)).second!!.value)
                registry.delete(space,"watched")
                assertNull(requireNotNull(seen.poll(3,TimeUnit.SECONDS)).second)
            }
        }
    }

    @Test fun subscriberFlushIncludesTheCommittedRevision() {
        val disk=MemoryDisk()
        VariableRegistry(disk).use { registry ->
            registry.define(registry.global,"watched",VariableValue("initial"));registry.flush()
            val seen=LinkedBlockingQueue<Pair<Long,String?>>()
            val checkedRevision=AtomicLong()
            registry.subscribe("",setOf("watched")) { revision ->
                // Repeated invalidations must not stand in for the next committed write.
                if(revision>checkedRevision.getAndAccumulate(revision,::maxOf)) {
                    registry.flush()
                    seen.add(revision to disk.data.getValue("").getValue("watched").scalar)
                }
            }.use {
                repeat(1000) { index ->
                    val committed=registry.set(registry.global,"watched",index.toString())
                    val event=requireNotNull(seen.poll(3,TimeUnit.SECONDS)) { "Missing persisted invalidation $index" }
                    assertEquals(committed.revision,event.first)
                    assertEquals(index.toString(),event.second)
                }
            }
        }
    }

    @Test fun persistenceKeepsTypesAndObjectDeclarationsOnly() {
        val disk=MemoryDisk();val r=VariableRegistry(disk);val s=r.command(RuleDefinition(id="a"))
        r.create(s,"整数",VariableKind.INT,Long.MAX_VALUE)
        r.create(s,"空列表",VariableKind.BOOLEAN_LIST,emptyList<Boolean>())
        val instance=Any();r.create(s,"实例",VariableKind.OBJECT,instance)
        r.flush()
        assertFalse(disk.data.getValue("a").getValue("实例").isSet)
        val restored=VariableRegistry(disk);val p=restored.command(RuleDefinition(id="a"))
        assertEquals(Long.MAX_VALUE,restored.cell(p,"整数")!!.value)
        assertTrue(restored.compare(p,"空列表","HasBeenSet",null));assertTrue(restored.compare(p,"空列表","IsEmpty",null))
        assertNotNull(restored.cell(p,"实例"));assertNull(restored.cell(p,"实例")!!.value)
        r.delete(s,"实例");r.close();restored.close()
    }
    @Test fun scopeDeletionCannotBeResurrectedByOldHandle() {
        val r=VariableRegistry();val rule=RuleDefinition(id="a",parameters=mapOf("seed" to "original"));val a=r.command(rule);val b=r.command(RuleDefinition(id="b"))
        r.set(a,"seed","new");assertNull(r.cell(b,"seed"));assertSame(a,r.command(rule));assertEquals("new",r.cell(a,"seed")!!.value)
        r.retireCommand("a")
        assertThrows(IllegalStateException::class.java){r.set(a,"seed","stale")}
        assertThrows(IllegalStateException::class.java){r.command(rule)}
        val fresh=r.registerNew(rule);assertNotSame(a,fresh);assertEquals("original",r.cell(fresh,"seed")!!.value);r.close()
    }
    @Test fun sharedObjectsCloseOnceAfterLastSlotAndNotOnSameIdentityWrite() {
        val closed=AtomicInteger();val objectValue=AutoCloseable{closed.incrementAndGet()};val r=VariableRegistry();val s=r.command(RuleDefinition(id="a"))
        r.create(r.global,"shared",VariableKind.OBJECT,objectValue);r.create(s,"private",VariableKind.OBJECT,objectValue)
        r.set(s,"private",objectValue);assertEquals(2,r.info(s,"private")!!.references)
        r.delete(s,"private");assertTrue(r.awaitCleanup());assertEquals(0,closed.get())
        r.delete(r.global,"shared");assertTrue(r.awaitCleanup());assertEquals(1,closed.get());assertFalse(r.hasObjects());r.close()
    }
    @Test fun borrowedObjectAndReentrantCleanup() {
        val closed=AtomicInteger();val r=VariableRegistry();val o=AutoCloseable{closed.incrementAndGet()}
        r.create(r.global,"borrowed",VariableKind.OBJECT,o,true);r.delete(r.global,"borrowed");assertEquals(0,closed.get())
        r.create(r.global,"count",VariableKind.INT,0L)
        r.create(r.global,"managed",VariableKind.OBJECT,Any(),cleanup={r.modify(r.global,"count","Plus1",null)})
        r.clear(r.global,"managed");assertTrue(r.awaitCleanup());assertEquals(1L,r.cell(r.global,"count")!!.value);r.close()
    }
    @Test fun concurrentUpdatesAreAtomicAndOverflowDoesNotReplaceValue() {
        val r=VariableRegistry();r.create(r.global,"n",VariableKind.INT,0L)
        val workers=Executors.newFixedThreadPool(4)
        try{val tasks=(0 until 4).map{workers.submit{repeat(1000){r.modify(r.global,"n","Plus1",null)}}};tasks.forEach{it.get(10,TimeUnit.SECONDS)}}finally{workers.shutdown()}
        assertEquals(4000L,r.cell(r.global,"n")!!.value)
        r.set(r.global,"n",Long.MAX_VALUE)
        assertThrows(ArithmeticException::class.java){r.modify(r.global,"n","Plus1",null)}
        assertEquals(Long.MAX_VALUE,r.cell(r.global,"n")!!.value);r.close()
    }
    @Test fun failedFlushKeepsMemoryAndDeletionTombstone() {
        val disk=MemoryDisk();val r=VariableRegistry(disk);r.create(r.global,"value",VariableKind.STRING,"first");r.flush()
        disk.fail=true;r.set(r.global,"value","second")
        assertThrows(IllegalStateException::class.java){r.flush()};assertEquals("second",r.cell(r.global,"value")!!.value);assertFalse(r.info(r.global,"value")!!.saved)
        r.delete(r.global,"value");disk.fail=false;r.flush();assertFalse(disk.data.getValue("").containsKey("value"));r.close()
    }
    @Test fun allComparisonsAndTypedListOperations() {
        val r=VariableRegistry();val g=r.global;r.create(g,"n",VariableKind.INT,9007199254740993L)
        listOf("GreaterThan","GreaterThanOrEQ").forEach{assertTrue(r.compare(g,"n",it,9007199254740992L))}
        listOf("LessThan","LessThanOrEQ").forEach{assertTrue(r.compare(g,"n",it,9007199254740994L))}
        assertTrue(r.compare(g,"n","EqualTo",9007199254740993L));assertTrue(r.compare(g,"n","NotEqualTo",1L))
        r.create(g,"list",VariableKind.INT_LIST,listOf(1L,2L,2L));r.modify(g,"list","DeleteValue",2L)
        assertEquals(listOf(1L,2L),r.cell(g,"list")!!.value);r.modify(g,"list","Reverse",null)
        assertTrue(r.compare(g,"list","Contains",listOf(1L)));assertTrue(r.compare(g,"list","DoesNotContain",listOf(3L)))
        r.clear(g,"list");assertTrue(r.compare(g,"list","NotSet",null));assertTrue(r.compare(g,"list","IsExists",null))
        assertTrue(r.compare(g,"missing","IsNotExists",null));r.close()
    }
    @Test fun resetFlushesOldWritesRevokesHandlesAndDoesNotResurrectOldData() {
        val disk=MemoryDisk();val r=VariableRegistry(disk);val old=r.global
        r.create(old,"before",VariableKind.STRING,"dirty")
        r.reset {disk.data[""]=ConcurrentHashMap(mapOf("after" to VariableValue("restored")))}
        assertThrows(IllegalStateException::class.java){r.set(old,"before","stale")}
        assertEquals(listOf("after"),r.names(r.global));r.flush()
        assertEquals(setOf("after"),disk.data.getValue("").keys)
        val instance=Any();r.create(r.global,"instance",VariableKind.OBJECT,instance)
        assertThrows(IllegalStateException::class.java){r.reset{fail("must not start restore")}}
        r.delete(r.global,"instance");r.close()
    }
    @Test fun delayedMutationChecksDeadlineUnderTheWriteLock() {
        val r=VariableRegistry();r.create(r.global,"n",VariableKind.INT,1L)
        assertThrows(IllegalStateException::class.java){r.withDeadline(System.nanoTime()-1){r.set(r.global,"n",2L)}}
        assertEquals(1L,r.cell(r.global,"n")!!.value);r.close()
    }
    @Test fun sameObjectCanRegisterCleanupAndFailuresRemainVisibleAfterDeletion() {
        val r=VariableRegistry();val value=Any();val calls=AtomicInteger()
        r.create(r.global,"instance",VariableKind.OBJECT,value,true)
        r.set(r.global,"instance",value,cleanup={calls.incrementAndGet();error("cleanup_failure")})
        r.delete(r.global,"instance");assertTrue(r.awaitCleanup());assertEquals(1,calls.get())
        assertEquals("cleanup_failure",r.status(r.global).cleanupErrors["instance"]);assertFalse(r.hasObjects());r.close()
    }
    @Test fun deletingLargeCommandUsesBoundedWorkersWithoutPartialRetirement() {
        val r=VariableRegistry();val s=r.command(RuleDefinition(id="many"));val calls=AtomicInteger()
        val release=CountDownLatch(1)
        repeat(1024){r.create(s,"v$it",VariableKind.OBJECT,Any(),cleanup={release.await(5,TimeUnit.SECONDS);calls.incrementAndGet()})}
        r.retireCommand("many");assertTrue(r.hasObjects());release.countDown()
        assertTrue(r.awaitCleanup());assertEquals(1024,calls.get());assertFalse(r.hasObjects());r.close()
    }
    @Test fun secretMetadataSurvivesWritesRenameAndPersistence() {
        val disk=MemoryDisk();val r=VariableRegistry(disk)
        r.define(r.global,"secret",VariableValue("first",secret=true));r.set(r.global,"secret","second")
        r.rename(r.global,"secret","renamed");r.flush();assertTrue(disk.data.getValue("").getValue("renamed").secret)
        r.clear(r.global,"renamed");assertTrue(r.cell(r.global,"renamed")!!.definition.secret);r.close()
    }

    @Test fun editValidatesNameCollisionBeforeReplacingOrReleasingContent() {
        val r=VariableRegistry();val instance=Any()
        r.create(r.global,"object",VariableKind.OBJECT,instance);r.create(r.global,"taken",VariableKind.STRING,"kept")
        assertThrows(IllegalStateException::class.java){r.edit(r.global,"object","taken",VariableValue("replacement"))}
        assertSame(instance,r.cell(r.global,"object")!!.value)
        r.edit(r.global,"object","renamed",VariableKind.OBJECT.empty());assertSame(instance,r.cell(r.global,"renamed")!!.value)
        r.delete(r.global,"renamed");r.close()
    }
    @Test fun indexedPagesHaveNoGapsAndFollowRenameDeletion() {
        val r=VariableRegistry();repeat(1001){r.create(r.global,"v${it.toString().padStart(4,'0')}",VariableKind.INT,it.toLong())}
        r.rename(r.global,"v0005","newName");r.delete(r.global,"v0009")
        val rows=mutableListOf<String>();var after=""
        do{val (page,next)=r.page(r.global,after,31);rows+=page.keys;after=next}while(after.isNotEmpty())
        assertEquals(r.names(r.global),rows);assertEquals(1000,rows.size);r.close()
    }

    @Test fun assigningSameBorrowedObjectAsOwnedRegistersDefaultClose() {
        val r=VariableRegistry();val count=AtomicInteger();val value=AutoCloseable{count.incrementAndGet()}
        r.create(r.global,"object",VariableKind.OBJECT,value,true)
        r.set(r.global,"object",value);r.delete(r.global,"object")
        assertTrue(r.awaitCleanup());assertEquals(1,count.get());r.close()
    }

    @Test fun javascriptIntViewsAreCachedPerCellAndReplacedAfterWrites() {
        val r=VariableRegistry();r.create(r.global,"ints",VariableKind.INT_LIST,listOf(Long.MAX_VALUE,Long.MIN_VALUE))
        val cell=r.cell(r.global,"ints")!!;val first=cell.javascriptValue()
        repeat(10000){assertSame(first,cell.javascriptValue())}
        assertEquals(listOf(java.math.BigInteger.valueOf(Long.MAX_VALUE),java.math.BigInteger.valueOf(Long.MIN_VALUE)),first)
        @Suppress("UNCHECKED_CAST")
        assertThrows(UnsupportedOperationException::class.java){(first as MutableList<Any>).clear()}
        r.set(r.global,"ints",listOf(3L));val next=r.cell(r.global,"ints")!!.javascriptValue()
        assertNotSame(first,next);assertEquals(listOf(java.math.BigInteger.valueOf(3)),next)
        r.create(r.global,"scalar",VariableKind.INT,Long.MAX_VALUE)
        val scalar=r.cell(r.global,"scalar")!!;assertSame(scalar.javascriptValue(),scalar.javascriptValue());r.close()
    }

}
