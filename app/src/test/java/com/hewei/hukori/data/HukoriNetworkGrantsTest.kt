package com.hewei.hukori.data

import org.junit.Assert.*
import org.junit.Test

class HukoriNetworkGrantsTest {
    @Test fun cancelledSaveRollsBackAndReleasesExactlyOnce() {
        var rollback=0;var release=0
        val grant=HukoriNetworkGrants.Prepared({ rollback++ }) { release++ }
        grant.close();grant.close()
        assertEquals(1,rollback);assertEquals(1,release)
    }
    @Test fun committedSaveRetainsAuthorizationButStillReleasesTheTransaction() {
        var rollback=0;var release=0
        val grant=HukoriNetworkGrants.Prepared({ rollback++ }) { release++ }
        grant.committed();grant.close();grant.close()
        assertEquals(0,rollback);assertEquals(1,release)
        assertThrows(IllegalStateException::class.java) { grant.committed() }
    }
    @Test fun rollbackFailureDoesNotLeakTheTransactionPermit() {
        var release=0
        val grant=HukoriNetworkGrants.Prepared({ throw IllegalStateException("fixture") }) { release++ }
        assertThrows(IllegalStateException::class.java) { grant.close() };grant.close()
        assertEquals(1,release)
    }
}
