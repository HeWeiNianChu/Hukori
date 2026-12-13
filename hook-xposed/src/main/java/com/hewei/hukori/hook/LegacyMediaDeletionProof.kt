package com.hewei.hukori.hook

/** A pre-SQL document notification and aggregate count do not identify the deleted rows. */
internal object LegacyMediaDeletionProof {
    fun confirmed(row:Long,affected:Int,exactRequestId:Long?,sameEnclosingTransaction:Boolean):Boolean =
        row>=0 && affected>0 && (sameEnclosingTransaction || affected==1 && exactRequestId==row)
}
