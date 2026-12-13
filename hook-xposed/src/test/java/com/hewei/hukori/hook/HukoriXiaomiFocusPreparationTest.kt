package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class HukoriXiaomiFocusPreparationTest {
    private val identity=HukoriXiaomiFocus.Identity(1000,1,2,listOf("/owned/plugin.apk"))
    @Test fun failedScanIsNotRepeatedByUpdatesAndExplicitPostCanRecover() {
        var calls=0
        val focus=HukoriXiaomiFocus { _,_ -> calls++;if(calls==1)error("temporary input failure");true }
        assertThrows(IllegalStateException::class.java) { focus.prepare(identity,true,{},{true}) }
        repeat(100) { assertFalse(focus.prepare(identity,false,{},{true})) }
        assertEquals(1,calls)
        assertTrue(focus.prepare(identity,true,{},{true}));assertEquals(2,calls)
        repeat(100) { assertTrue(focus.prepare(identity,true,{},{true})) }
        assertEquals(2,calls)
        focus.clear();assertTrue(focus.prepare(identity,false,{},{true}));assertEquals(3,calls)
    }
    @Test fun unsupportedContractIsCachedButIdentityReplacementRechecksIt() {
        var calls=0
        val focus=HukoriXiaomiFocus { _,_ -> calls++;false }
        repeat(100) { assertFalse(focus.prepare(identity,true,{},{true})) };assertEquals(1,calls)
        assertFalse(focus.prepare(identity.copy(updated=3),false,{},{true}));assertEquals(2,calls)
    }
    @Test fun cancelledOrReplacedPreparationCannotPublishACacheEntry() {
        var calls=0;var checks=0
        val focus=HukoriXiaomiFocus { _,_ -> calls++;true }
        assertThrows(IllegalStateException::class.java) {
            focus.prepare(identity,false,{ checks++;if(checks==2)error("cancelled") },{true})
        }
        assertEquals(1,calls)
        assertThrows(IllegalStateException::class.java) { focus.prepare(identity,false,{},{false}) }
        assertEquals(2,calls)
        assertTrue(focus.prepare(identity,false,{},{true}));assertEquals(3,calls)
    }
}
