package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class ScreenControlManagerTest {
    private class Port : ScreenPowerPort {
        var screens = listOf(DeviceDisplay("physical:1","main",0,1,true,true), DeviceDisplay("physical:2","external",2,2,false,false,1))
        var enumerations = 0; var applications = 0; var observations = 0; var closes = 0
        var desired = emptySet<String>(); var issues = emptyMap<String,String>(); var liveIssues = emptyMap<String,String>()
        var sleepingIds = emptySet<String>(); var badList = false; var badApply = false; var badClose = false
        override fun observeDisplays() { observations++ }
        override fun displays(): List<DeviceDisplay> { enumerations++; check(!badList); return screens }
        override fun apply(display: DeviceDisplay, enabled: Boolean, connected: Boolean): Map<String,String> {
            applications++; check(!badApply); desired = if(enabled) desired + display.id else desired - display.id; return issues
        }
        override fun failure(id: String) = liveIssues[id]
        override fun failures() = liveIssues
        override fun sleeping(id: String) = id in sleepingIds
        override fun close() { closes++; check(!badClose); desired = emptySet() }
    }
    private val main = DisplaySelection()
    private val all = DisplaySelection(DisplayScope.ALL)
    private val external = DisplaySelection(DisplayScope.EXTERNAL)
    private fun ScreenControlManager.on(selection: DisplaySelection = main) = control(selection,ScreenOperation.ENABLE)
    private fun ScreenControlManager.off(selection: DisplaySelection = main) = control(selection,ScreenOperation.DISABLE)
    private fun ScreenControlManager.isOn(selection: DisplaySelection = main, mode: ScreenMatchMode = ScreenMatchMode.ALL) = matches(selection,ScreenRunState.ON,mode)
    private fun ScreenControlManager.isOff(selection: DisplaySelection = main, mode: ScreenMatchMode = ScreenMatchMode.ALL) = matches(selection,ScreenRunState.OFF,mode)

    @Test fun readOnlyMainOverrideDoesNotPrepareTopologyAndKeepsOtherDisplaysIndependent() {
        val port=Port();val manager=ScreenControlManager(port)
        assertFalse(manager.mainPanelOverride());assertEquals(0,port.enumerations)
        manager.on(external);assertFalse(manager.mainPanelOverride())
        manager.on(main);assertTrue(manager.mainPanelOverride())
        val reads=port.enumerations
        repeat(10) { assertTrue(manager.mainPanelOverride()) }
        assertEquals(reads,port.enumerations)
        port.sleepingIds=setOf("physical:1");assertFalse(manager.mainPanelOverride())
        port.sleepingIds=emptySet();port.liveIssues=mapOf("physical:1" to "panel restore unknown")
        assertThrows(CapabilityUnavailable::class.java) { manager.mainPanelOverride() }
        port.liveIssues=emptyMap();manager.off(main);assertFalse(manager.mainPanelOverride());manager.close()
        assertThrows(IllegalStateException::class.java) { manager.mainPanelOverride() }
    }
    @Test fun preparedActionsUseTheSameControllerAndRetiredNodesNeverTouchIt() {
        val port = Port(); val manager = ScreenControlManager(port)
        var accesses = 0
        val handlers = CapabilityHandlers()
        DeviceRuntime({ _, op -> accesses++; op(manager) }, TouchIdleReader { _, _ -> error("unexpected touch") }).register(handlers)
        val enable = ScriptNode(provider=DeviceCapabilities.SCREEN_CONTROL)
        val disable = enable.copy(configuration=mapOf("operation" to kotlinx.serialization.json.JsonPrimitive("DISABLE")))
        val match = ScriptNode(provider=DeviceCapabilities.SCREEN_MATCH)
        handlers.prepare(enable)!!.execute(emptyMap(),RunToken())
        assertEquals(true,handlers.prepare(match)!!.execute(emptyMap(),RunToken()))
        handlers.prepare(disable)!!.execute(emptyMap(),RunToken())
        assertEquals(false,handlers.prepare(match)!!.execute(emptyMap(),RunToken()))
        val before = accesses
        LegacyScreenCapabilities.providers.forEach { provider ->
            assertThrows(CapabilityUnavailable::class.java) { handlers.prepare(ScriptNode(provider=provider))!!.execute(emptyMap(),RunToken()) }
        }
        assertEquals(before,accesses)
    }
    @Test fun globalSwitchIsIdempotentAndConditionsDoNoDeviceWork() {
        val port = Port(); val manager = ScreenControlManager(port)
        assertEquals(1,port.observations); assertEquals(0,port.applications); assertTrue(manager.isOff())
        manager.on(); manager.on() // a different rule can repeat enable without acquiring ownership
        assertEquals(1,port.applications)
        repeat(10000) { assertTrue(manager.isOn()); assertFalse(manager.isOff()) }
        assertEquals(1,port.enumerations); assertEquals(1,port.applications)
        manager.off(); manager.off() // one disable releases it, independent of who enabled it
        assertTrue(manager.isOff()); assertTrue(port.desired.isEmpty()); assertEquals(2,port.applications)
    }
    @Test fun lostTopologyEventInvalidatesCachedStateUntilARealRefresh() {
        val port=Port();val manager=ScreenControlManager(port);manager.on()
        manager.invalidateTopology("event queue full")
        assertThrows(CapabilityUnavailable::class.java) { manager.isOn() }
        assertTrue(manager.states().isEmpty())
        manager.off(all);assertTrue(port.desired.isEmpty())
        manager.refresh();assertTrue(manager.isOff())
    }
    @Test fun scopesAndAllAnyUseEachPhysicalDisplay() {
        val port = Port(); val manager = ScreenControlManager(port)
        manager.on(); assertFalse(manager.isOn(all)); assertTrue(manager.isOn(all,ScreenMatchMode.ANY))
        assertTrue(manager.isOff(all,ScreenMatchMode.ANY)); assertFalse(manager.isOff(all))
        manager.on(external); assertTrue(manager.isOn(all))
        manager.off(main); assertTrue(manager.isOn(external)); assertTrue(manager.isOff(main))
        manager.off(all); assertTrue(manager.isOff(all))
    }
    @Test fun missingDisplaysNeverMatchEitherStateOrApplyPartialSelections() {
        val port = Port(); val manager = ScreenControlManager(port)
        val missing = DisplaySelection(DisplayScope.SELECTED,setOf("physical:1","physical:999"))
        assertThrows(CapabilityUnavailable::class.java) { manager.on(missing) }
        assertTrue(port.desired.isEmpty()); assertEquals(0,port.applications)
        assertThrows(CapabilityUnavailable::class.java) { manager.isOff(missing,ScreenMatchMode.ANY) }
        port.screens = emptyList(); manager.refresh()
        assertThrows(CapabilityUnavailable::class.java) { manager.isOff(all) }
        manager.off(all) // emergency stop is still valid
    }
    @Test fun disconnectDropsControlAndReconnectionDoesNotSilentlyEnableIt() {
        val port = Port(); val manager = ScreenControlManager(port); val second = port.screens[1]
        manager.on(all); port.screens = port.screens.take(1); manager.refresh()
        assertEquals(setOf("physical:1"),port.desired)
        assertThrows(CapabilityUnavailable::class.java) { manager.isOn(external) }
        port.screens = port.screens + second; manager.refresh()
        assertTrue(manager.isOn(main)); assertTrue(manager.isOff(external))
    }
    @Test fun systemSleepIsVisibleBeforeQueuedCleanupAndOnlyReleasesItsGroup() {
        val port = Port(); val manager = ScreenControlManager(port); manager.on(all)
        port.sleepingIds = setOf("physical:1")
        assertTrue(manager.isOff(main)); assertTrue(manager.isOn(external))
        assertThrows(CapabilityUnavailable::class.java) { manager.on(main) }
        manager.systemSleep(0); port.sleepingIds = emptySet()
        assertEquals(setOf("physical:2"),port.desired); assertTrue(manager.isOff(main))
        manager.on(main); assertTrue(manager.isOn(all))
    }
    @Test fun failureIsUnavailableForOnAndOffAndCanBeRetried() {
        val port = Port(); val manager = ScreenControlManager(port)
        port.issues = mapOf("physical:1" to "native failure")
        assertThrows(CapabilityUnavailable::class.java) { manager.on() }
        assertThrows(CapabilityUnavailable::class.java) { manager.isOn() }
        assertThrows(CapabilityUnavailable::class.java) { manager.isOff() }
        assertFalse(manager.states().containsKey("physical:1"))
        port.issues = emptyMap(); manager.on(); assertTrue(manager.isOn())
        port.liveIssues = mapOf("physical:1" to "later system request failed")
        assertThrows(CapabilityUnavailable::class.java) { manager.isOn() }
        port.liveIssues = emptyMap(); manager.off(); assertTrue(manager.isOff())
    }
    @Test fun failedRestoreRetainsFailureUntilSuccessfulCleanup() {
        val port = Port(); val manager = ScreenControlManager(port); manager.on()
        port.issues = mapOf("restore" to "restore failed")
        assertThrows(CapabilityUnavailable::class.java) { manager.off() }
        assertThrows(CapabilityUnavailable::class.java) { manager.isOff() }
        port.issues = emptyMap(); manager.off(); assertTrue(manager.isOff())
    }
    @Test fun topologyFailureReleasesExistingControlAndDoesNotReenableAfterRecovery() {
        val port = Port(); val manager = ScreenControlManager(port); manager.on(all)
        port.badList = true; manager.refresh(); assertTrue(port.desired.isEmpty())
        assertThrows(CapabilityUnavailable::class.java) { manager.isOff(all) }
        manager.off(all)
        port.badList = false; manager.refresh(); assertTrue(manager.isOff(all))
    }
    @Test fun thrownApplyAndCloseRemainRetryable() {
        val port = Port(); val manager = ScreenControlManager(port); port.badApply = true
        assertThrows(CapabilityUnavailable::class.java) { manager.on() }
        assertThrows(CapabilityUnavailable::class.java) { manager.isOn() }
        port.badApply = false; manager.on(); assertTrue(manager.isOn())
        port.badClose = true
        assertThrows(IllegalStateException::class.java) { manager.close() }
        assertThrows(CapabilityUnavailable::class.java) { manager.isOff() }
        port.badClose = false; manager.close(); manager.close(); assertEquals(2,port.closes)
        assertThrows(IllegalStateException::class.java) { manager.on() }
    }
    @Test fun concurrentRepeatedEnablesDoNotCreateOwnersAndNewControllersStartOff() {
        val port = Port(); val manager = ScreenControlManager(port)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        try { val workers = List(8) { pool.submit { repeat(100) { manager.on() } } }; workers.forEach { it.get() } }
        finally { pool.shutdownNow() }
        assertEquals(1,port.applications); manager.off(); assertTrue(port.desired.isEmpty())
        manager.close(); val next = ScreenControlManager(Port()); assertTrue(next.isOff(all))
    }
}
