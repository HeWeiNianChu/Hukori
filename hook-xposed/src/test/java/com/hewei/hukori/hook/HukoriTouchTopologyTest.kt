package com.hewei.hukori.hook

import com.hewei.hukori.model.DeviceDisplay
import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test

class HukoriTouchTopologyTest {
    private val display=DeviceDisplay("physical:1","main",0,1,true,true)
    @Test fun cachesByScopeUntilAnActualEventAndClosesTheSingleOwnedListener() {
        var updates:(()->Unit)?=null;var reads=0;var starts=0;var stops=0
        val cache=HukoriTouchTopology({ reads++;listOf(display) },{ starts++;updates=it },{ stops++ })
        val first=cache.read(true);repeat(10000) { assertSame(first,cache.read(true)) }
        assertEquals(1,reads);cache.read(false);assertEquals(2,reads);assertEquals(1,starts)
        updates!!();assertFalse(cache.valid(first));val next=cache.read(true);assertEquals(3,reads);assertTrue(cache.valid(next))
        cache.close();cache.close();assertEquals(1,stops);assertFalse(cache.valid(next));assertThrows(IllegalStateException::class.java) { cache.read(true) }
    }
    @Test fun unrelatedTopologyFailureDoesNotInvalidateMainAndLateReadsCannotHideEvents() {
        var updates:(()->Unit)?=null;var during=false
        val cache=HukoriTouchTopology({ main ->
            if(!main)throw CapabilityUnavailable("full enumeration unavailable")
            if(during)updates!!()
            listOf(display)
        },{ updates=it },{})
        val main=cache.read(true)
        assertThrows(CapabilityUnavailable::class.java) { cache.read(false) };assertSame(main,cache.read(true))
        updates!!();during=true
        assertThrows(CapabilityUnavailable::class.java) { cache.read(true) };during=false;assertTrue(cache.valid(cache.read(true)));cache.close()
    }
    @Test fun failedRegistrationAndFailedUnregisterRetainTheOwnedHandleForExplicitCleanup() {
        var failStart=true;var failStop=true;var starts=0;var stops=0
        val cache=HukoriTouchTopology({ listOf(display) },{ starts++;check(!failStart) { "register failed" } },{ stops++;check(!failStop) { "unregister failed" } })
        val error=assertThrows(IllegalStateException::class.java) { cache.read(true) }
        assertEquals(1,error.suppressed.size);assertEquals(1,starts);assertEquals(1,stops)
        failStart=false;failStop=false;assertTrue(cache.valid(cache.read(true)))
        assertEquals(2,starts);assertEquals(2,stops);cache.close();assertEquals(3,stops)
    }
}
