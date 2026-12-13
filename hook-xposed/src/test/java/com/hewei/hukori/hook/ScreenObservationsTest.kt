package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScreenObservationsTest {
    @get:Rule val directory = TemporaryFolder()
    private fun watch(mode: String = "CONTINUOUS", threshold: Long = 1000, identity: String = "rule-v1", id: String = "trigger") =
        ScreenTimeline.Subscription("rule", id, mode, threshold, identity)
    private fun timeline(on: Boolean = false) = ScreenTimeline().apply { baseline(on, 0); bootReady(0, 0) }
    @Test fun aodAndScreenOffOverrideAreNotNormalIllumination() {
        assertTrue(ScreenObservations.illuminated(2)!!); assertTrue(ScreenObservations.illuminated(4)!!)
        listOf(0, 1, 3).forEach { assertFalse(ScreenObservations.illuminated(it)!!) }
        assertNull(ScreenObservations.illuminated(-1)); assertNull(ScreenObservations.illuminated(5))
    }
    @Test fun orientationRejectsUnknownInitialAndRepeatedCallbacks() {
        assertNull(ScreenObservations.orientation(null, 0)); assertNull(ScreenObservations.orientation(-1, 0))
        assertNull(ScreenObservations.orientation(0, -1)); assertNull(ScreenObservations.orientation(1, 1))
        assertEquals(0 to 270, ScreenObservations.orientation(0, 3))
    }
    @Test fun delayedDeadlineFiresOnceAndRetainsActualCrossingTime() {
        val t = timeline(); t.configure(listOf(watch()), 10); t.panel(true, 100)
        assertEquals(1100L, t.deadline(100)); assertTrue(t.due(1099).isEmpty())
        val hit = t.due(1300).single(); assertEquals(1100L, hit.at); assertEquals(1200L, hit.elapsed)
        assertNull(t.deadline(1400)); assertTrue(t.due(1500).isEmpty())
    }
    @Test fun offAtThresholdStillEmitsAndNewIntervalRearms() {
        val t = timeline(); t.configure(listOf(watch()), 0); t.panel(true, 100)
        assertEquals(1, t.panel(false, 1100).second.size)
        assertNull(t.deadline(5000)); t.panel(true, 6000)
        assertEquals(1, t.due(7000).size); assertTrue(t.due(7001).isEmpty())
    }
    @Test fun offBeforeThresholdDoesNotFireOrCountSleep() {
        val t = timeline(); t.configure(listOf(watch()), 0); t.panel(true, 100)
        assertTrue(t.panel(false, 1099).second.isEmpty()); t.panel(true, 9000)
        assertEquals(10000L, t.deadline(9000)); assertTrue(t.due(9999).isEmpty())
    }
    @Test fun cumulativeUsesVerifiedBootPrefixAndSurvivesDisabledRules() {
        val t = ScreenTimeline(); t.baseline(true, 10); t.bootReady(100, 0)
        t.panel(false, 500); t.configure(listOf(watch("BOOT_TOTAL")), 1000); t.panel(true, 2000)
        assertEquals(2600L, t.deadline(2000)); assertEquals(1, t.panel(false, 2600).second.size)
        t.panel(true, 9000); assertNull(t.deadline(9000))
    }
    @Test fun enablingAfterThresholdNeverBackfills() {
        val t = timeline(); t.panel(true, 100); t.configure(listOf(watch(), watch("BOOT_TOTAL", id = "total")), 2000)
        assertNull(t.deadline(2000)); assertTrue(t.due(2001).isEmpty())
        t.panel(false, 2100); t.panel(true, 2200)
        assertEquals(listOf("CONTINUOUS"), t.due(3200).map { it.subscription.mode })
    }
    @Test fun editingAndDeletingInvalidateOldDeadlinesWithoutResettingHistory() {
        val t = timeline(); t.configure(listOf(watch()), 0); t.panel(true, 100)
        t.configure(listOf(watch(threshold = 2000, identity = "v2")), 500)
        assertEquals(2100L, t.deadline(500)); assertTrue(t.due(1100).isEmpty())
        t.configure(emptyList(), 1200); assertNull(t.deadline(1200)); assertTrue(t.due(4000).isEmpty())
    }
    @Test fun unrelatedPlanRevisionCannotRepeatConsumedThreshold() {
        val t = timeline(); t.configure(listOf(watch()), 0); t.panel(true, 100); t.due(1100)
        t.configure(listOf(watch()), 1200); assertNull(t.deadline(1200)); assertTrue(t.due(1300).isEmpty())
    }
    @Test fun changedRuleAlreadyPastThresholdDoesNotBackfill() {
        val t = timeline(); t.configure(listOf(watch(threshold = 5000)), 0); t.panel(true, 100)
        t.configure(listOf(watch(identity = "v2")), 2000); assertTrue(t.due(2001).isEmpty())
    }
    @Test fun userSwitchCancelsOldRulesButRetainsPhysicalBootTime() {
        val t = timeline(); t.configure(listOf(watch("BOOT_TOTAL")), 0); t.panel(true, 100)
        t.configure(emptyList(), 500); t.configure(listOf(watch("BOOT_TOTAL", identity = "user10")), 600)
        assertEquals(1100L, t.deadline(600)); assertEquals("user10", t.due(1100).single().subscription.identity)
    }
    @Test fun unknownInitialContinuousStartDoesNotInventAnInterval() {
        val t = timeline(true); t.configure(listOf(watch(), watch("BOOT_TOTAL", id = "total")), 0)
        assertFalse(t.continuousAvailable()); assertTrue(t.totalAvailable())
        assertEquals(listOf("BOOT_TOTAL"), t.due(1000).map { it.subscription.mode })
        t.panel(false, 1100); t.panel(true, 2000); assertEquals(listOf("CONTINUOUS"), t.due(3000).map { it.subscription.mode })
    }
    @Test fun reloadTransfersKnownPrefixButFailsClosedAcrossUnknownGap() {
        val old = timeline(); old.panel(true, 100); old.panel(false, 500); old.panel(true, 600)
        old.gap(800)
        val replacement = ScreenTimeline(); replacement.restore(old.snapshot(), 1000); replacement.baseline(true, 1000)
        replacement.configure(listOf(watch(), watch("BOOT_TOTAL", id = "total")), 1000)
        assertEquals(600L, replacement.snapshot().total)
        assertFalse(replacement.totalAvailable()); assertFalse(replacement.continuousAvailable()); assertNull(replacement.deadline(1000))
        replacement.panel(false, 1100); replacement.panel(true, 1200)
        assertEquals(listOf("CONTINUOUS"), replacement.due(2200).map { it.subscription.mode })
        assertFalse(replacement.totalAvailable())
    }
    @Test fun invalidModeNeverCreatesAnOffEventOrFalseCrossing() {
        val t = timeline(); t.configure(listOf(watch()), 0); t.panel(true, 100)
        assertNull(t.panel(null, 1100).first); assertNull(t.deadline(1200))
        assertNull(t.panel(true, 1300).first); assertNull(t.deadline(1400))
    }
    @Test fun duplicatePanelModesDoNotRestartTheTimer() {
        val t = timeline(); t.configure(listOf(watch()), 0); t.panel(true, 100)
        assertNull(t.panel(true, 700).first); assertEquals(1100L, t.deadline(700))
    }
    @Test fun headsetIgnoresFailuresTestsInputsAndRepeatedReports() {
        val device = ScreenObservations.Headset(0x4000000, "card=1;device=0", "USB headset")
        assertEquals(device to true, ScreenObservations.headset(null, device, false, false))
        assertEquals(device to false, ScreenObservations.headset(device, null, false, false))
        assertNull(ScreenObservations.headset(null, device, false, true)); assertNull(ScreenObservations.headset(null, device, true, false))
        assertNull(ScreenObservations.headset(device, device, false, false)); assertNull(ScreenObservations.headset(null, null, false, false))
        assertNull(ScreenObservations.headset(null, device.copy(type = 0x82000000.toInt()), false, false))
        assertNull(ScreenObservations.headsetKind(0x4000)) // A generic USB audio device isn't necessarily a headset.
        assertEquals("ANALOG", ScreenObservations.headsetKind(4)); assertEquals("ANALOG", ScreenObservations.headsetKind(8))
    }
    @Test fun screenOffOverridePublishesFinalModeAndInvokesVoidMethodOnlyOnce() {
        val submitted = arrayListOf<Int>(); val observed = arrayListOf<Int>()
        val result = PanelModeSubmission.run(2, { _, proceed -> proceed(0) }, { submitted += it; null }, { observed += it })
        assertNull(result); assertEquals(listOf(0), submitted); assertEquals(listOf(0), observed)
    }
    @Test fun ordinaryAndExplicitPowerCallsUseTheSameSuccessfulBoundary() {
        val observed = arrayListOf<Int>(); var calls = 0
        PanelModeSubmission.run(2, null, { calls++; null }, { observed += it })
        PanelModeSubmission.run(0, null, { calls++; null }, { observed += it })
        assertEquals(2, calls); assertEquals(listOf(2, 0), observed)
    }
    @Test fun failedNativeSubmissionCannotPublishPhysicalState() {
        val observed = arrayListOf<Int>()
        val original = IllegalStateException("native-failed")
        val actual = assertThrows(IllegalStateException::class.java) {
            PanelModeSubmission.run(2, null, { throw original }, { observed += it })
        }
        assertSame(original, actual); assertTrue(observed.isEmpty())
    }
    private val boot = "12345678-1234-1234-1234-123456789abc"
    @Test fun firstUnlockConsumedWithoutSubscriptionsAndSeparatelyForEachUser() {
        val gate = FirstScreenUnlockGate(directory.root.resolve("unlock/state"), boot, true)
        assertTrue(gate.startedAtBoot)
        assertTrue(gate.claim(0)); assertFalse(gate.claim(0)); assertTrue(gate.claim(10)); assertFalse(gate.claim(10)); assertFalse(gate.claim(0))
    }
    @Test fun moduleReloadAndLateBootstrapCannotPretendToBeFirstUnlock() {
        val file = directory.root.resolve("unlock/state")
        assertTrue(FirstScreenUnlockGate(file, boot, true).claim(0))
        val replacement = FirstScreenUnlockGate(file, boot, true)
        assertFalse(replacement.claim(0)); assertFalse(replacement.claim(11)); assertFalse(replacement.available())
        assertFalse(replacement.startedAtBoot)
        assertFalse(FirstScreenUnlockGate(directory.root.resolve("late/state"), boot, false).claim(0))
    }
    @Test fun nextKernelBootRearmsFirstUnlock() {
        val file = directory.root.resolve("unlock/state")
        FirstScreenUnlockGate(file, boot, true).claim(0)
        val next = FirstScreenUnlockGate(file, boot.dropLast(1) + "d", true)
        assertTrue(next.startedAtBoot); assertTrue(next.claim(0))
    }
    @Test fun malformedBootIdCannotCreateRecords() {
        val file = directory.root.resolve("unlock/state")
        assertThrows(IllegalArgumentException::class.java) { FirstScreenUnlockGate(file, "", true) }; assertFalse(file.exists())
    }
}
