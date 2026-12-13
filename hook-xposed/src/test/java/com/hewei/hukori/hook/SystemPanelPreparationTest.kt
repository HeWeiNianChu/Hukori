package com.hewei.hukori.hook

import android.os.Handler
import android.os.Looper
import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],manifest=Config.NONE)
class SystemPanelPreparationTest {
    class Target { fun power() {} }
    private class Access:PanelDisplayPort {
        override val setPower=Target::class.java.getDeclaredMethod("power")
        override val uiHandler=Handler(Looper.getMainLooper())
        override fun main():PanelDisplayAccess.Main?=throw CapabilityUnavailable("main mapping unavailable")
    }
    @Test fun secondaryPanelWriterCanPrepareWhileTheMainTimelineStaysUnavailable() {
        var installs=0;var closes=0;var unavailable=0
        val panel=SystemPanelObserver(RuntimeEnvironment.getApplication(),Access()) { _,_,_->installs++;AutoCloseable { closes++ } }
        panel.observe={ mode,_->assertNull(mode);unavailable++ }
        panel.start(requireMain=false)
        assertEquals(1,installs);assertTrue(unavailable>0)
        panel.start(requireMain=false);assertEquals(1,installs)
        panel.close();assertEquals(1,closes)
    }
    @Test fun ordinaryScreenObservationStillRequiresItsMainIdentityBeforeInstalling() {
        var installs=0
        val panel=SystemPanelObserver(RuntimeEnvironment.getApplication(),Access()) { _,_,_->installs++;AutoCloseable {} }
        assertThrows(CapabilityUnavailable::class.java) { panel.start() }
        assertEquals(0,installs);panel.close()
    }
}
