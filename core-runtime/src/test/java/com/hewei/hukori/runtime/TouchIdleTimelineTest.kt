package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class TouchIdleTimelineTest {
    private val main = DeviceDisplay("physical:1","main",0,1,true,true)
    private val external = DeviceDisplay("physical:2","external",2,2,false,false)
    private fun watch(id:String="a", duration:Long=600_000, scope:DisplayScope=DisplayScope.ALL, ids:Set<String> = emptySet()) =
        TouchIdleTimeline.Interest(id,id,TouchIdleTriggerSpec(duration,DisplaySelection(scope,ids)))
    private fun ready(vararg interests:TouchIdleTimeline.Interest, now:Long=0, displays:List<DeviceDisplay> = listOf(main)) = TouchIdleTimeline().apply {
        configure(interests.toList(),0,now);topology(displays,now)
    }
    @Test fun independentThresholdsFireOnlyOnceAndTouchRearmsTheShorterDeadline() {
        val t=ready(watch(),watch("hour",3_600_000))
        assertEquals(600_000L,t.nextDeadline)
        assertTrue(t.due(599_999).isEmpty())
        assertEquals(listOf("a"),t.due(600_000).map { it.interest.ruleId })
        assertEquals(3_600_000L,t.nextDeadline)
        assertTrue(t.due(600_001).isEmpty())
        t.touch(0,610_000,610_000,4098,0)
        assertEquals(1_210_000L,t.nextDeadline)
        assertEquals(listOf("a"),t.due(1_210_000).map { it.interest.ruleId })
        assertTrue(t.due(3_600_000).isEmpty())
        assertEquals(listOf("hour"),t.due(4_210_000).map { it.interest.ruleId })
        assertNull(t.nextDeadline);assertTrue(t.due(99_000_000).isEmpty())
    }
    @Test fun eachNativeTouchActionResetsButHoverScrollKeysDoNot() {
        for(action in 0..6) {
            val t=ready(watch(duration=1000))
            assertFalse(t.touch(0,900,900,4098,action)) // Exact touch recorded; existing notice stays queued.
            assertTrue(t.due(1000).isEmpty());assertEquals(1900L,t.nextDeadline)
            assertEquals(1,t.due(1900).size)
        }
        for(action in listOf(7,8,9,10,11,12)) {
            val t=ready(watch(duration=1000));assertFalse(t.touch(0,900,900,4098,action));assertEquals(1,t.due(1000).size)
        }
        val t=ready(watch(duration=1000));assertFalse(t.touch(0,900,900,257,0));assertEquals(1,t.due(1000).size)
    }
    @Test fun stationaryHoldAndInjectedPointerUseTheSameEventTimeContract() {
        val t=ready(watch(duration=1000));t.touch(0,100,100,4098,0)
        val event=t.due(1200).single();assertEquals(100L,event.baseline);assertEquals(1100L,event.idle);assertEquals(100L,event.lastTouch)
        assertNull(t.nextDeadline)
    }
    @Test fun sameMillisecondTouchRearmsEvenAfterFiringAndBadTimestampsAreConservative() {
        val t=ready(watch(duration=1000));assertEquals(1,t.due(1000).size)
        t.touch(0,1000,1000,4098,0);assertTrue(t.due(1000).isEmpty())
        t.touch(0,1000,1000,4098,1);assertEquals(1,t.due(2000).size)
        t.touch(0,500,2100,4098,2);assertEquals(3100L,t.nextDeadline)
        t.touch(0,999999,2200,4098,2);assertTrue(t.due(3100).isEmpty());assertEquals(3200L,t.nextDeadline)
    }
    @Test fun enableStartsNowAndUnrelatedUpdatesKeepTheExistingEpisode() {
        val first=watch(duration=1000);val t=ready(first,now=500)
        t.configure(listOf(first,watch("new",2000)),0,1000)
        assertEquals("a",t.due(1500).single().interest.ruleId)
        assertNull(t.due(3000).single().lastTouch)
        t.configure(listOf(watch(duration=2000)),0,3500);assertEquals(5500L,t.nextDeadline)
        t.configure(emptyList(),0,3600);assertNull(t.nextDeadline)
        t.configure(listOf(first),0,4000);assertEquals(5000L,t.nextDeadline)
        t.configure(listOf(first),10,4500);assertEquals(5500L,t.nextDeadline)
    }
    @Test fun reenableBetweenCoalescedUpdatesStillRestartsTheFullInterval() {
        val first=watch(duration=1000).copy(subscriptionKey="original");val t=ready(first)
        t.configure(listOf(first.copy(subscriptionKey="reenabled")),0,900)
        assertTrue(t.due(1000).isEmpty());assertEquals(1900L,t.nextDeadline)
        assertEquals(1,t.due(1900).size)
    }
    @Test fun scopesUseAnyTouchWithinTheSelectedPhysicalDisplays() {
        val t=ready(watch("all",1000),watch("main",1000,DisplayScope.MAIN),watch("external",1000,DisplayScope.EXTERNAL),
            watch("selected",1000,DisplayScope.SELECTED,setOf("physical:1")),displays=listOf(main,external))
        t.touch(2,900,900,4098,2)
        assertEquals(setOf("main","selected"),t.due(1000).map { it.interest.ruleId }.toSet())
        assertEquals(setOf("all","external"),t.due(1900).map { it.interest.ruleId }.toSet())
        assertNull(t.nextDeadline)
    }
    @Test fun brightnessRefreshPreservesTouchDuringRefreshButMembershipChangesResetOnlyAffectedScopes() {
        val t=ready(watch("all",1000),watch("main",1000,DisplayScope.MAIN),displays=listOf(main,external))
        t.pause();t.touch(0,500,500,4098,2);assertNull(t.nextDeadline);assertTrue(t.due(2000).isEmpty())
        t.topology(listOf(main.copy(systemState=1),external),600)
        assertEquals(1500L,t.nextDeadline)
        t.topology(listOf(main),700)
        assertEquals("main",t.due(1500).single().interest.ruleId)
        assertEquals("all",t.due(1700).single().interest.ruleId)
    }
    @Test fun missingSelectedScreenFailureAndLogicalIdReuseCannotReuseAnOldBaseline() {
        val w=watch(duration=1000,scope=DisplayScope.SELECTED,ids=setOf(main.id,external.id))
        val t=ready(w,displays=listOf(main,external));t.topology(listOf(main),500)
        assertEquals(setOf("a" to "a"),t.unavailable);assertTrue(t.due(9999).isEmpty())
        t.topology(listOf(main,external),10000);assertEquals(11000L,t.nextDeadline)
        t.topologyFailed(10500);assertNull(t.nextDeadline)
        t.topology(listOf(main,external.copy(logicalId=3)),12000);assertEquals(13000L,t.nextDeadline)
        assertFalse(t.touch(2,12900,12900,4098,0));assertEquals(1,t.due(13000).size)
    }
    @Test fun uptimeHasNoWallClockOrSleepInputAndClearStopsLateWork() {
        val t=ready(watch(duration=1000));assertTrue(t.due(400).isEmpty())
        // An arbitrarily long wall-clock sleep advances neither this clock nor the business deadline.
        assertTrue(t.due(400).isEmpty());assertEquals(1,t.due(1000).size)
        t.clear();assertFalse(t.touch(0,1001,1001,4098,0));assertTrue(t.due(9000).isEmpty());assertNull(t.nextDeadline)
    }
    @Test fun highFrequencyTouchesKeepOneEarliestDeadlineAndRespectBudgets() {
        val t=ready(*(0 until 3200).map { watch(it.toString(),1000) }.toTypedArray())
        repeat(10000) { t.touch(0,it.toLong(),it.toLong(),4098,2) }
        assertEquals(1000L,t.nextDeadline);assertTrue(t.due(10000).isEmpty());assertEquals(10999L,t.nextDeadline)
        assertEquals(3200,t.due(10999).size);assertNull(t.nextDeadline)
        assertThrows(IllegalArgumentException::class.java) { t.configure(listOf(watch(),watch()),0,0) }
    }
}
