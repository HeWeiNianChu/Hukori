package com.hewei.hukori.store

import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import org.junit.Assert.*
import org.junit.Test

class SavedRuleStatesTest {
    private fun mutation(rule:RuleDefinition,request:String="")=P.Mutation.newBuilder().setRequestId(request).addUpserts(RuleCodec.encode(rule)).build()
    @Test fun observesOnlyDurableChangesAndReplaysDoNotDuplicateTransitions() {
        val kv=MemoryKv();val store=IndexedRuleStore(kv);val states=mutableListOf<SavedRuleSnapshot>()
        val rule=Samples.screen().copy(id="watched",enabled=false)
        store.observeRuleStates(setOf(rule.id),states::add).use {
            assertNull(states.single().states[rule.id])
            store.commit(mutation(rule));kv.fail=true
            assertThrows(IllegalStateException::class.java) { store.commit(mutation(rule.copy(enabled=true))) }
            assertEquals(2,states.size);kv.fail=false
            val enable=mutation(rule.copy(enabled=true),"enable")
            store.commit(enable);store.commit(enable);store.commit(mutation(rule))
            assertEquals(listOf(null,false,true,false),states.map { it.states[rule.id]?.enabled })
            assertTrue(states.zipWithNext().all { (a,b) -> a.revision<b.revision })
        }
        store.commit(mutation(rule.copy(enabled=true)));assertEquals(4,states.size);store.close()
    }
    @Test fun deletionAndConversionToACommandStayDistinctFromOff() {
        val store=IndexedRuleStore(MemoryKv());val rule=Samples.screen().copy(id="watched")
        store.commit(mutation(rule));val seen=mutableListOf<SavedRuleSnapshot>()
        store.observeRuleStates(setOf(rule.id),seen::add).use {
            store.commit(mutation(rule.copy(hook=null,automatic=false)))
            store.commit(P.Mutation.newBuilder().addDeletes(rule.id).build())
            assertEquals(SavedRuleState(true,false),seen[0].states[rule.id])
            assertEquals(SavedRuleState(false,false),seen[1].states[rule.id]);assertNull(seen[2].states[rule.id])
        };store.close()
    }
    @Test fun restoreInvalidatesSubscribersAndOldLeasesCannotRemoveNewOwners() {
        val store=IndexedRuleStore(MemoryKv());val old=mutableListOf<SavedRuleSnapshot>();val next=mutableListOf<SavedRuleSnapshot>()
        val lease=store.observeRuleStates(setOf("a"),old::add)
        store.afterRestore();assertNotNull(old.last().failure)
        store.observeRuleStates(setOf("a"),next::add).use {
            lease.close();store.commit(mutation(Samples.screen().copy(id="a")))
            assertEquals(2,next.size);assertEquals(2,old.size)
        };store.close()
    }
}
