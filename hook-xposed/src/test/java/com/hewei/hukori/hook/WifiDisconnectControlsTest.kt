package com.hewei.hukori.hook

import android.content.Context
import android.content.ContextWrapper
import android.net.wifi.WifiManager
import com.hewei.hukori.model.ScriptNode
import com.hewei.hukori.model.SystemControls
import com.hewei.hukori.model.SystemStateCapabilities
import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.RunToken
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowWifiManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, shadows = [WifiDisconnectControlsTest.RecordingWifiManager::class])
class WifiDisconnectControlsTest {
    @Implements(WifiManager::class)
    class RecordingWifiManager : ShadowWifiManager() {
        var disconnectCalls = 0
        var accepted = true
        @Implementation protected fun disconnect(): Boolean {
            disconnectCalls++
            return accepted
        }
    }

    private class ServiceContext(base: Context, private val manager: WifiManager,
        private val afterLookup: () -> Unit) : ContextWrapper(base) {
        var serviceLookups = 0
        override fun getSystemService(name: String): Any? {
            if (name != Context.WIFI_SERVICE) return super.getSystemService(name)
            serviceLookups++
            afterLookup()
            return manager
        }
    }

    private fun fixture(afterLookup: () -> Unit = {}): Triple<WifiNetworkControls, ServiceContext, RecordingWifiManager> {
        val app = RuntimeEnvironment.getApplication()
        val manager = requireNotNull(app.getSystemService(WifiManager::class.java))
        val context = ServiceContext(app, manager, afterLookup)
        val control = WifiNetworkControls(context, SystemControlAccess(javaClass.classLoader!!), { it() }, { it() })
        return Triple(control, context, Shadow.extract(manager))
    }
    private fun plan() = SystemControls.parse(ScriptNode(provider = SystemStateCapabilities.DISCONNECT))

    @Test fun cancelledDuringServiceLookupDoesNotSubmitDisconnect() {
        val token = RunToken()
        val (control, context, manager) = fixture { token.cancelled = true }
        try {
            assertThrows(CancellationException::class.java) { control.execute(plan(), token) }
            assertEquals(1, context.serviceLookups)
            assertEquals(0, manager.disconnectCalls)
            assertTrue(control.quiescent)
        } finally { control.close() }
    }

    @Test fun cancelledBeforeEntryDoesNotResolveWifiService() {
        val (control, context, manager) = fixture()
        try {
            val token = RunToken().apply { cancelled = true }
            assertThrows(CancellationException::class.java) { control.execute(plan(), token) }
            assertEquals(0, context.serviceLookups)
            assertEquals(0, manager.disconnectCalls)
        } finally { control.close() }
    }

    @Test fun rejectedDisconnectIsNotRetried() {
        val (control, context, manager) = fixture()
        manager.accepted = false
        try {
            assertThrows(CapabilityUnavailable::class.java) { control.execute(plan(), RunToken()) }
            assertEquals(1, context.serviceLookups)
            assertEquals(1, manager.disconnectCalls)
            assertTrue(control.quiescent)
        } finally { control.close() }
    }

    @Test fun acceptedDisconnectSubmitsExactlyOnce() {
        val (control, context, manager) = fixture()
        try {
            assertEquals(mapOf("status" to "SUBMITTED"), control.execute(plan(), RunToken()))
            assertEquals(1, context.serviceLookups)
            assertEquals(1, manager.disconnectCalls)
            assertTrue(control.quiescent)
        } finally { control.close() }
    }
}
