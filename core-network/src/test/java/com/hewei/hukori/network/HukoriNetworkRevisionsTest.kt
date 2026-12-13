package com.hewei.hukori.network

import org.junit.Assert.*
import org.junit.Test

class HukoriNetworkRevisionsTest {
    @Test fun initialCallbacksDoNotCreateAnAutomaticRecoveryLoop() {
        repeat(3) {
            val revisions=HukoriNetworkRevisions(mapOf(1L to ("internet" to "dns-a")))
            assertFalse(revisions.available(1));assertFalse(revisions.capabilities(1,"internet"))
            assertFalse(revisions.links(1,"dns-a"));assertEquals(0L,revisions.revision(1));revisions.close()
        }
    }
    @Test fun realChangesInvalidateTheRouteAndLateCallbacksCannotReviveIt() {
        val revisions=HukoriNetworkRevisions(mapOf(1L to ("internet" to "dns-a")))
        assertTrue(revisions.links(1,"dns-b"));val revision=revisions.revision(1);assertTrue(revision>0)
        assertFalse(revisions.links(1,"dns-b"));assertTrue(revisions.capabilities(1,"internet-vpn"))
        assertTrue(revisions.revision(1)>revision);assertTrue(revisions.lost(1));assertFalse(revisions.lost(1))
        assertTrue(revisions.available(2));assertFalse(revisions.capabilities(2,"internet"));assertFalse(revisions.links(2,"dns-c"))
        assertTrue(revisions.available(1));assertTrue(revisions.revision(1)>revision)
        revisions.close();assertFalse(revisions.available(3));assertFalse(revisions.links(2,"late"));assertEquals(0L,revisions.revision(2))
    }
}
