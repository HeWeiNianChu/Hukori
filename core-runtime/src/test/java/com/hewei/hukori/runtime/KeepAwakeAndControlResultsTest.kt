package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class KeepAwakeAndControlResultsTest {
    @Test fun timedGlobalConfigurationRetainsItsOriginalDeadlineAcrossSleepAndWake() {
        var now=100L;val state=KeepAwakeState { now };val epoch=state.beginSource();state.initialize(epoch,true)
        state.configure(true,true,1000);state.setHeld(true);assertTrue(state.snapshot().active)
        now=400;state.event(epoch,false);state.setHeld(false);assertTrue(state.snapshot().enabled);assertFalse(state.snapshot().active)
        now=900;state.event(epoch,true);assertTrue(state.wantsLock());state.setHeld(true);assertEquals(1100L,state.deadline())
        now=1100;assertFalse(state.snapshot().enabled);assertFalse(state.wantsLock())
        now=1500;state.event(epoch,true);assertFalse(state.snapshot().enabled)
    }
    @Test fun endOnSleepAndGlobalReplacementAndOffAreIndependentOfRuleOwners() {
        var now=0L;val state=KeepAwakeState { now };val epoch=state.beginSource();state.initialize(epoch,true)
        state.configure(true,false,null);state.setHeld(true);state.event(epoch,false)
        assertFalse(state.snapshot().enabled);assertFalse(state.snapshot().active)
        state.configure(true,true,1000);now=100;state.configure(true,true,5000)
        assertEquals(5100L,state.deadline());state.disable();assertFalse(state.snapshot().enabled)
    }
    @Test fun earlyScreenEventCannotBeOverwrittenByDelayedBaselineAndOldCallbacksCannotReviveSource() {
        val state=KeepAwakeState { 0 };val epoch=state.beginSource();state.event(epoch,false)
        state.configure(true,true,null);assertFalse(state.snapshot().ready)
        state.initialize(epoch,true);assertFalse(state.wantsLock())
        state.stopSource();assertFalse(state.event(epoch,true));assertFalse(state.snapshot().ready)
    }
    @Test fun enablingWhileAsleepDoesNotClaimAnAcquiredLockOrWakeTheDisplay() {
        val state=KeepAwakeState { 0 };val epoch=state.beginSource();state.initialize(epoch,false);state.configure(true,false,null)
        assertTrue(state.snapshot().enabled);assertFalse(state.wantsLock());assertFalse(state.snapshot().active)
        state.event(epoch,true);assertTrue(state.wantsLock());assertFalse(state.snapshot().active)
        state.setHeld(true);assertTrue(state.snapshot().active)
    }
    @Test fun truncationIsNotAbsenceAndRealPositiveMatchCanStillBeConfirmed() {
        val partial=ControlPage(listOf(mapOf("body" to "code")),false,100)
        assertTrue(partial.exists { it["body"]=="code" })
        assertThrows(CapabilityUnavailable::class.java) { partial.exists { false } }
        assertFalse(ControlPage(emptyList(),true,0).exists { true })
        assertEquals(true,partial.output()["truncated"])
    }
    @Test fun notificationFiltersCombineFieldsWithoutTreatingAnEmptyFilterAsRegexFullMatch() {
        val plan=SystemControls.parse(ScriptNode(provider=SystemControls.HAS_NOTIFICATION,configuration=mapOf(
            "title" to JsonPrimitive("invoice"),"packageName" to JsonPrimitive("com.hewei.fixture"),"packageNameMode" to JsonPrimitive("EXACT"))))
        assertTrue(ControlResults.notification(plan,mapOf("packageName" to "com.hewei.fixture","title" to "new invoice")))
        assertFalse(ControlResults.notification(plan,mapOf("packageName" to "other","title" to "new invoice")))
    }
    @Test fun multipartResultsPreserveUnknownPartialFailureAndNeverClaimDelivery() {
        assertEquals("SENT",ControlResults.sent(listOf(-1,-1),1)["status"])
        assertEquals("FAILED",ControlResults.sent(listOf(2,3),1)["status"])
        assertEquals("UNKNOWN",ControlResults.sent(listOf(null,null),1)["status"])
        val partial=ControlResults.sent(listOf(-1,null,2),1)
        assertEquals("PARTIAL",partial["status"]);assertEquals(false,partial["complete"]);assertNull(partial["delivered"])
        assertEquals(1,partial["sent"])
    }
    @Test fun smsTextAcceptsTypedQueryOutputAndRejectsIncompleteNegativeOrCyclicInput() {
        val base=SystemControls.parse(ScriptNode(provider=SystemControls.SMS_TEXT,configuration=mapOf("body" to JsonPrimitive("code"))))
        assertTrue(SystemControlController.matchSmsText(base.copy(content=mapOf("items" to listOf(mapOf("body" to "code 1")),"complete" to false))))
        assertThrows(CapabilityUnavailable::class.java) { SystemControlController.matchSmsText(base.copy(content=mapOf("items" to emptyList<Any>(),"complete" to false))) }
        val cyclic=HashMap<String,Any>();cyclic["items"]=listOf(cyclic)
        assertThrows(IllegalStateException::class.java) { SystemControlController.matchSmsText(base.copy(content=cyclic)) }
    }
    @Test fun expiredConfigurationDoesNotPretendAnUnreleasedWakeLockHasAlreadyGone() {
        var now=0L;val state=KeepAwakeState { now };val epoch=state.beginSource()
        state.initialize(epoch,true);state.configure(true,true,100);state.setHeld(true)
        now=100;assertFalse(state.snapshot().enabled);assertTrue(state.snapshot().active)
        state.stopSource();assertFalse(state.snapshot().ready)
        state.setHeld(false);assertTrue(state.snapshot().ready);assertFalse(state.snapshot().active)
    }

}
