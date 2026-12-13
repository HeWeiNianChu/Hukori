package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class MediaTransactionEventsTest {
    @Test fun rollbackAndCommitExceptionNeverReplayProvisionalRows() {
        val pending=MediaTransactionEvents<String>();val rollback=Any();val commit=Any()
        pending.append(rollback,listOf("insert-pending","publish","delete"))
        pending.append(commit,listOf("other-volume"))
        assertTrue(pending.finish(rollback,false).isEmpty())
        assertEquals(listOf("other-volume"),pending.finish(commit,true))
        assertTrue(pending.finish(rollback,true).isEmpty())
        assertEquals(0,pending.retainedTransactions())
    }
    @Test fun equalTransactionsFromDifferentConnectionsCannotShareEvents() {
        data class Transaction(val id:Int)
        val a=Transaction(1);val b=Transaction(1);val pending=MediaTransactionEvents<Int>()
        pending.append(a,listOf(7));pending.append(b,listOf(8))
        assertEquals(listOf(8),pending.finish(b,true));assertEquals(listOf(7),pending.finish(a,true))
    }
    @Test fun overflowingOneBatchDropsItCompletelyWithoutPoisoningOtherTransaction() {
        val pending=MediaTransactionEvents<Int>(2,2);val a=Any();val b=Any()
        assertTrue(pending.append(a,listOf(1,2)));assertTrue(pending.append(b,listOf(3)))
        assertFalse(pending.append(a,listOf(5)))
        assertFalse(pending.append(a,listOf(6)));assertFalse(pending.capacityExhausted())
        assertTrue(pending.finish(a,true).isEmpty());assertEquals(listOf(3),pending.finish(b,true))
    }
    @Test fun transactionCapacityStopsGenerationInsteadOfPublishingPartialLaterBatches() {
        val pending=MediaTransactionEvents<Int>(1,2);val a=Any();val b=Any()
        assertFalse(pending.capacityExhausted())
        assertTrue(pending.append(a,listOf(1)));assertFalse(pending.append(b,listOf(2)))
        assertTrue(pending.capacityExhausted())
        assertTrue(pending.finish(a,true).isEmpty());assertFalse(pending.append(b,listOf(3)))
        assertTrue(pending.finish(b,true).isEmpty());pending.clear();assertFalse(pending.capacityExhausted())
        assertTrue(pending.append(b,listOf(4)));assertEquals(listOf(4),pending.finish(b,true))
    }
    @Test fun sourceRetirementClearsBorrowedTransactionsWithoutClosingThem() {
        var closed=false;val tx=AutoCloseable { closed=true };val pending=MediaTransactionEvents<Int>()
        pending.append(tx,listOf(1));pending.clear()
        assertFalse(closed);assertEquals(0,pending.retainedTransactions());assertTrue(pending.finish(tx,true).isEmpty())
    }
}
