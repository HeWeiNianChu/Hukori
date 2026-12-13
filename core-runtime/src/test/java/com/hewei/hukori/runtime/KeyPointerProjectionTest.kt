package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test

class KeyPointerProjectionTest {
    @Test fun interceptedPrimaryPreservesUnrelatedSecondaryAndBalancedContact() {
        val p=KeyPointerProjection()
        assertNull(p.project(1,0,0,1,0,1,0))
        assertNull(p.project(1,0,11,1,1,1,0))
        assertEquals(KeyPointerProjection.Result(0,2,0),p.project(1,0,2,3,0,1,1))
        assertEquals(KeyPointerProjection.Result(11,2,2),p.project(1,0,11,3,2,1,1))
        assertNull(p.project(1,0,12,2,1,1,3))
        assertEquals(2,p.project(1,0,2,2,0,1,3)!!.action)
        assertEquals(12,p.project(1,0,12,0,2,1,2)!!.action)
        assertEquals(1,p.project(1,0,1,0,0,1,0)!!.action)
    }
    @Test fun sideButtonsRemainHoverAndDisplaysAreIndependent() {
        val p=KeyPointerProjection()
        assertEquals(7,p.project(1,0,7,8,0,0,0)!!.action)
        assertEquals(0,p.project(1,1,0,1,0,0,0)!!.action)
        assertNull(p.project(1,0,0,1,0,1,0))
        assertEquals(1,p.project(1,1,1,0,0,0,1)!!.action)
    }
}
