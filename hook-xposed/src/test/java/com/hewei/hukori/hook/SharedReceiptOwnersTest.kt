package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class SharedReceiptOwnersTest {
    @Test fun interleavedOwnersShareReceiverAndLateCallbackHasNoOwner() {
        var registered=0;var released=0
        val owners=SharedReceiptOwners<Any>({registered++},{released++})
        val one=Any();val two=Any()
        owners.acquire("one",one);owners.acquire("two",two)
        assertEquals(1,registered);assertSame(two,owners["two"])
        owners.release("one",one);assertEquals(0,released);assertNull(owners["one"])
        owners.release("two",two);assertEquals(1,released);assertNull(owners["two"])
        owners.release("two",two);assertEquals(1,released)
        owners.acquire("new",one);assertEquals(2,registered)
    }
    @Test fun partialRegistrationAndUnregisterFailureRetainCleanupResponsibility() {
        var attempts=0;var releases=0;var failRelease=true
        val owners=SharedReceiptOwners<Any>({attempts++;if(attempts==1)error("registration failed")},{releases++;if(failRelease)error("release failed")})
        val one=Any()
        assertThrows(IllegalStateException::class.java) { owners.acquire("one",one) }
        assertSame(one,owners["one"])
        assertThrows(IllegalStateException::class.java) { owners.release("one",one) }
        assertSame(one,owners["one"])
        failRelease=false;owners.release("one",one);assertNull(owners["one"])
        owners.acquire("two",one);assertEquals(2,attempts);assertSame(one,owners["two"])
        owners.release("two",one);assertEquals(3,releases)
    }
}
