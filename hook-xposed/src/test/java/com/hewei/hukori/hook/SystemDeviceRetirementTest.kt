package com.hewei.hukori.hook

import com.hewei.hukori.model.DeviceDisplay
import com.hewei.hukori.runtime.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],manifest=Config.NONE)
class SystemDeviceRetirementTest {
    private class Port:ScreenPowerPort {
        var fail=true
        override fun displays()=emptyList<DeviceDisplay>()
        override fun apply(display:DeviceDisplay,enabled:Boolean,connected:Boolean)=emptyMap<String,String>()
        override fun close() { check(!fail) { "restore failed" } }
    }
    @Test fun coldMainPanelConditionDoesNotCreateControllerOrInstallHooks() {
        val service=SystemDeviceService(RuntimeEnvironment.getApplication(),javaClass.classLoader!!,{0},
            { _,_,_->error("read-only condition must not install hooks") },{ it() })
        assertFalse(service.mainPanelOverride(0))
        val manager=SystemDeviceService::class.java.getDeclaredField("manager").apply { isAccessible=true }
        assertNull(manager.get(service))
        assertThrows(CapabilityUnavailable::class.java) { service.mainPanelOverride(10) }
        service.close()
    }
    @Test fun failedPanelRestoreKeepsItsDependencyButIndependentTouchAndEventWorkersClose() {
        val service=SystemDeviceService(RuntimeEnvironment.getApplication(),javaClass.classLoader!!,{0},
            { _,_,_->error("test must not install a system hook") },{ it() })
        val port=Port();val manager=ScreenControlManager(port)
        val managerField=SystemDeviceService::class.java.getDeclaredField("manager").apply { isAccessible=true }
        managerField.set(service,manager)
        val transform=SystemPanelObserver.Transform { _,mode,proceed -> proceed(mode) };service.panel.transform=transform
        assertThrows(IllegalStateException::class.java) { service.close() }
        assertSame(manager,managerField.get(service));assertSame(transform,service.panel.transform);assertFalse(service.isIdle())
        val touch=SystemDeviceService::class.java.getDeclaredField("touch").apply { isAccessible=true }.get(service)
        assertEquals(true,touch.javaClass.getDeclaredField("closed").apply { isAccessible=true }.get(touch))
        val events=SystemDeviceService::class.java.getDeclaredField("events").apply { isAccessible=true }.get(service) as java.util.concurrent.ThreadPoolExecutor
        assertTrue(events.isTerminated)
        port.fail=false;service.close();service.close()
        assertNull(managerField.get(service));assertNull(service.panel.transform);assertTrue(service.isIdle())
    }
}
