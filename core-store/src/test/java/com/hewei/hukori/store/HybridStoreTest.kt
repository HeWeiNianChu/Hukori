package com.hewei.hukori.store

import com.google.protobuf.ByteString
import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

class HybridStoreTest {
    private class Fixture {
        val durable=MemoryKv()
        var index=MemoryKv()
        var failOpen=false
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        fun open()=HybridRuleStore(IndexedRuleStore(durable,SecretCodec {key},compact=true),{ reset->
            if(failOpen)error("index unavailable")
            if(reset)index=MemoryKv()
            index
        },automatic=false)
    }
    private fun rule(i:Int)=Samples.command().copy(id="r-$i",name="规则 $i",description="Abc Σ 中文",order=i.toLong(),updatedAt=i.toLong(),group="g${i%2}")
    private fun update(vararg rules:RuleDefinition)=P.Mutation.newBuilder().addAllUpserts(rules.map(RuleCodec::encode)).build()
    @Test fun commitIsDurableWithReadYourWriteBeforeTheIndexCatchesUp() {
        val f=Fixture();f.open().use { s->
            val saved=s.commit(update(rule(1),rule(2)));assertTrue(saved.durable)
            assertEquals(2L,s.query(P.Query.getDefaultInstance()).total)
            assertEquals(rule(1).name,s.rule("r-1")!!.card.name)
            assertFalse(s.readIndexStatus().state=="ready")
            s.synchronizeIndex();assertEquals("ready",s.readIndexStatus().state)
            s.commit(update(rule(1).copy(name="Changed")))
            assertEquals("Changed",s.rule("r-1")!!.card.name)
            assertEquals(listOf("r-1"),s.query(P.Query.newBuilder().setText("changed").build()).cardsList.map {it.id})
            s.commit(P.Mutation.newBuilder().addDeletes("r-2").build())
            assertNull(s.rule("r-2"));s.synchronizeIndex();assertEquals(1L,s.query(P.Query.getDefaultInstance()).total)
            assertEquals(0,s.readIndexStatus().pendingRules)
        }
    }
    @Test fun sqliteFailureCannotPublishAPhantomIndexValue() {
        val f=Fixture();f.open().use {s->
            s.commit(update(rule(1)));s.synchronizeIndex();val gen=s.generation();f.durable.fail=true
            assertThrows(IllegalStateException::class.java){s.commit(update(rule(2)))}
            assertEquals(gen,s.generation());assertNull(s.rule("r-2"));assertEquals(1L,s.query(P.Query.getDefaultInstance()).total)
        }
    }
    @Test fun lostOrUnavailableIndexDoesNotAffectSavedDataAndCanRebuild() {
        val f=Fixture();f.failOpen=true
        f.open().use {s->
            s.commit(update(rule(1)));assertThrows(IllegalStateException::class.java){s.synchronizeIndex()}
            assertEquals("fallback",s.readIndexStatus().state);assertEquals(1L,s.query(P.Query.getDefaultInstance()).total)
            f.failOpen=false;s.synchronizeIndex();assertEquals("ready",s.readIndexStatus().state)
        }
        f.index=MemoryKv() // simulate removing the cache after process exit
        f.open().use{s->assertEquals(1L,s.query(P.Query.getDefaultInstance()).total);s.synchronizeIndex();assertNotNull(s.rule("r-1"))}
    }
    @Test fun restartAfterCacheCommitButBeforeAcknowledgementReplaysTheDirtySet() {
        val f=Fixture();f.open().use{s->s.commit(update(rule(1)));s.synchronizeIndex()}
        f.open().use {s->
            s.commit(update(rule(1).copy(name="new")))
            f.durable.fail=true
            assertThrows(IllegalStateException::class.java){s.synchronizeIndex()}
            f.durable.fail=false
        }
        f.open().use{s->assertEquals("new",s.rule("r-1")!!.card.name);s.synchronizeIndex();assertEquals("ready",s.readIndexStatus().state);assertEquals(1L,s.query(P.Query.getDefaultInstance()).total)}
    }
    @Test fun cursorHasSameMeaningAcrossFallbackAndAcceleratedReads() {
        val f=Fixture();f.open().use{s->
            s.commit(update(*(0..20).map(::rule).toTypedArray()))
            val q=P.Query.newBuilder().setLimit(7).setSort(1).build();val first=s.query(q)
            val fallback=s.query(q.toBuilder().setCursor(first.nextCursor).build())
            s.synchronizeIndex();assertEquals(fallback,s.query(q.toBuilder().setCursor(first.nextCursor).build()))
            val generation=s.generation();s.rebuildReadIndex();assertEquals(generation,s.generation())
            assertEquals(fallback,s.query(q.toBuilder().setCursor(first.nextCursor).build()))
            s.synchronizeIndex();s.commit(update(rule(25)))
            assertThrows(StoreException::class.java){s.query(q.toBuilder().setCursor(first.nextCursor).build())}
        }
    }
    @Test fun settingsCredentialsAndIdempotencyStayOnlyInTheAuthority() {
        val f=Fixture();f.open().use{s->
            val request=update(rule(1)).toBuilder().setRequestId("one").addPuts(P.Entry.newBuilder().setDomain("credentials").setKey("token").setSecret(true).setValue(ByteString.copyFromUtf8("secret"))).build()
            val saved=s.commit(request);s.synchronizeIndex();assertEquals(saved,s.commit(request))
            assertEquals("secret",s.entry("credentials","token")!!.value.toStringUtf8())
            assertTrue(f.index.read {it.scan("e/").isEmpty() && it.scan("m/request/").isEmpty()})
            val revision=s.readIndexStatus().sourceRevision
            s.commit(P.Mutation.newBuilder().addPuts(P.Entry.newBuilder().setDomain("settings").setKey("theme").setValue(ByteString.copyFromUtf8("dark"))).build())
            assertEquals(revision,s.readIndexStatus().sourceRevision);assertEquals("ready",s.readIndexStatus().state)
        }
    }
    @Test fun editDuringIndexingCannotBeAcknowledgedAsAnOlderRevision() {
        val primary=MemoryKv();val cache=MemoryKv();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        var intercept=false
        val blocking=object:KeyValueStore by cache {
            override fun <T> write(block:(KeyValueStore.Writer)->T):T {
                if(intercept){intercept=false;entered.countDown();check(release.await(5,TimeUnit.SECONDS))}
                return cache.write(block)
            }
        }
        HybridRuleStore(IndexedRuleStore(primary,compact=true),{blocking},automatic=false).use{s->
            s.commit(update(rule(1)));s.synchronizeIndex();s.commit(update(rule(1).copy(name="first")));intercept=true
            var failure:Throwable?=null
            val worker=Thread {try{s.synchronizeIndex()}catch(e:Throwable){failure=e}}.apply{start()}
            assertTrue(entered.await(3,TimeUnit.SECONDS));s.commit(update(rule(1).copy(name="second")))
            release.countDown();worker.join(5000);assertFalse(worker.isAlive);failure?.let{throw it}
            assertEquals("second",s.rule("r-1")!!.card.name);assertEquals("ready",s.readIndexStatus().state)
        }
    }
    @Test fun editsAndInsertionsBehindTheRebuildCursorAreNotLost() {
        val primary=MemoryKv();val cache=MemoryKv();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val intercept=java.util.concurrent.atomic.AtomicBoolean(true)
        val blocking=object:KeyValueStore by cache {
            override fun <T> write(block:(KeyValueStore.Writer)->T):T {
                if(intercept.compareAndSet(true,false)){entered.countDown();check(release.await(5,TimeUnit.SECONDS))}
                return cache.write(block)
            }
        }
        HybridRuleStore(IndexedRuleStore(primary,compact=true),{blocking},automatic=false).use {s->
            s.commit(update(*(1..250).map(::rule).toTypedArray()))
            var failure:Throwable?=null
            val worker=Thread{try{s.synchronizeIndex()}catch(e:Throwable){failure=e}}.apply{start()}
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            val inserted=rule(0).copy(id="a-before-cursor",name="new insertion")
            s.commit(update(inserted,rule(2).copy(name="new edit")).toBuilder().addDeletes("r-1").build())
            release.countDown();worker.join(5000);assertFalse(worker.isAlive);failure?.let{throw it}
            assertNull(s.rule("r-1"));assertEquals("new edit",s.rule("r-2")!!.card.name)
            assertEquals(inserted.name,s.rule(inserted.id)!!.card.name)
            assertEquals(250L,s.query(P.Query.getDefaultInstance()).total)
            assertEquals(2L,s.query(P.Query.newBuilder().setText("new").build()).total)
            assertEquals(0,s.readIndexStatus().pendingRules)
        }
    }

}
