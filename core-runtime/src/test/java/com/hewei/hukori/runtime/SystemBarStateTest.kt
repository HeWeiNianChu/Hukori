package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class SystemBarStateTest {
    @Test fun visibilityAndSystemReservationAreIndependent() {
        for (visible in listOf(false,true)) for (reserved in listOf(false,true)) {
            val value=SystemBarObservation(visible,reserved)
            assertEquals(visible,value.matches(SystemBarMode.SHOW))
            assertEquals(!visible && !reserved,value.matches(SystemBarMode.HIDE))
        }
        for (value in listOf(SystemBarObservation(null,false),SystemBarObservation(false,false,"disconnected"))) {
            for (mode in SystemBarMode.entries) assertThrows(CapabilityUnavailable::class.java) { value.matches(mode) }
        }
        assertFalse(SystemBarObservation(false,null).matches(SystemBarMode.SHOW))
        assertTrue(SystemBarObservation(true,null).matches(SystemBarMode.SHOW))
        assertThrows(CapabilityUnavailable::class.java) { SystemBarObservation(false,null).matches(SystemBarMode.HIDE) }
    }
    @Test fun forcedShowIgnoresScenesAndHiddenRequestReturnsToAndroidTemporarily() {
        val scenes=SystemBarScenes(true,true,true)
        assertEquals(SystemBarMode.SHOW,SystemBarRequest(SystemBarMode.SHOW,SystemBarSpec()).effective(scenes))
        assertNull(SystemBarRequest(SystemBarMode.HIDE,SystemBarSpec()).effective(scenes))
        assertEquals(SystemBarMode.HIDE,SystemBarRequest(SystemBarMode.HIDE,SystemBarSpec()).effective(SystemBarScenes()))
        assertEquals(SystemBarMode.HIDE,SystemBarRequest(SystemBarMode.HIDE,SystemBarSpec(hideWithKeyboard=true,hideOnLockscreen=true,hideWithNotifications=true)).effective(scenes))
    }
    @Test fun latestActionReplacesModeAndEveryOptionWithoutClearingOtherBarsOrDisplays() {
        val requests=SystemBarRequests(3)
        requests.put(0,0,SystemBar.STATUS,SystemBarMode.HIDE,SystemBarSpec(hideOnLockscreen=true,cutout=SystemBarCutout.EXTEND))
        requests.put(0,0,SystemBar.NAVIGATION,SystemBarMode.HIDE,SystemBarSpec())
        requests.put(0,1,SystemBar.STATUS,SystemBarMode.SHOW,SystemBarSpec(displayId="1"))
        val replacement=requests.put(0,0,SystemBar.STATUS,SystemBarMode.HIDE,SystemBarSpec(cutout=SystemBarCutout.PRESERVE))
        assertEquals(SystemBarCutout.PRESERVE,replacement.request.spec.cutout)
        assertFalse(replacement.request.spec.hideOnLockscreen)
        assertNotNull(requests.get(0,0,SystemBar.NAVIGATION));assertNotNull(requests.get(0,1,SystemBar.STATUS))
        assertThrows(IllegalArgumentException::class.java) { requests.put(1,0,SystemBar.STATUS,SystemBarMode.SHOW,SystemBarSpec()) }
        requests.removeDisplay(0)
        assertNull(requests.get(0,0,SystemBar.STATUS));assertNull(requests.get(0,0,SystemBar.NAVIGATION))
        assertNotNull(requests.get(0,1,SystemBar.STATUS))
        requests.clear();assertTrue(requests.empty)
    }
}
