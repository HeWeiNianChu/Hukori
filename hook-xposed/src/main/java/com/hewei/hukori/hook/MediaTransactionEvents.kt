package com.hewei.hukori.hook

import java.util.IdentityHashMap

/** Owns only immutable event snapshots; database transactions are borrowed identity keys. */
internal class MediaTransactionEvents<T>(private val transactionsLimit:Int=64,private val rowsLimit:Int=1024) {
    internal class Batch<T> { val rows=ArrayList<T>();var invalid=false }
    private var overflowed=false
    private val transactions=IdentityHashMap<Any,Batch<T>>()
    fun append(batch:Batch<T>,rows:List<T>):Boolean {
        if(batch.invalid)return false
        if(rows.size>rowsLimit-batch.rows.size){batch.rows.clear();batch.invalid=true;return false}
        batch.rows.addAll(rows);return true
    }
    @Synchronized fun append(transaction:Any,rows:List<T>):Boolean {
        if(overflowed)return false
        if(transaction !in transactions && transactions.size>=transactionsLimit){
            // Without room for a rejection marker, later callbacks cannot be attributed safely.
            // Stop transaction collection until the source lifecycle actually resets this ledger.
            overflowed=true;transactions.clear();return false
        }
        return append(transactions.getOrPut(transaction){Batch()},rows)
    }
    /** Remove before dispatch. A failed commit, rollback or cancellation can never replay rows. */
    @Synchronized fun finish(transaction:Any,committed:Boolean):List<T> {
        val batch=transactions.remove(transaction) ?: return emptyList()
        return if(committed && !batch.invalid)batch.rows.toList()else emptyList()
    }
    @Synchronized fun capacityExhausted()=overflowed
    @Synchronized fun clear(){transactions.clear();overflowed=false}
    @Synchronized fun retainedTransactions()=transactions.size
}
