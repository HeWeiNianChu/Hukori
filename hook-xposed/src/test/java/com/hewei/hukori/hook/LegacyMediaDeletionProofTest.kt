package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class LegacyMediaDeletionProofTest {
    @Test fun collectionCountDoesNotProveWhichRowsWereDeleted() {
        assertFalse(LegacyMediaDeletionProof.confirmed(42,1,null,false))
        assertFalse(LegacyMediaDeletionProof.confirmed(42,3,null,false))
        assertFalse(LegacyMediaDeletionProof.confirmed(42,1,43,false))
        assertTrue(LegacyMediaDeletionProof.confirmed(42,1,42,false))
    }
    @Test fun enclosingTransactionPreservesIdentityButZeroResultIsStillNotDeletion() {
        assertTrue(LegacyMediaDeletionProof.confirmed(42,3,null,true))
        assertFalse(LegacyMediaDeletionProof.confirmed(42,0,42,true))
        assertFalse(LegacyMediaDeletionProof.confirmed(-1,1,null,true))
    }
}
