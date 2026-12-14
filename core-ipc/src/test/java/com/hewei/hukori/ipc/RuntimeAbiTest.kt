package com.hewei.hukori.ipc

import org.junit.Assert.*
import org.junit.Test

class RuntimeAbiTest {
    @Test fun deviceStateAppendsAfterEveryExistingRuntimeTransaction() {
        // Verify generated Binder numbers, rather than only checking method order in source text.
        val names=listOf("getState","getRecords","updateRules","run","cancel","submit","getSnapshot","executeDraft","attachShell","systemUiHeartbeat",
            "attachInjectedShell","getProtocolVersion","getExecutionRecords","registerExecutionListener","unregisterExecutionListener","getHookPage","submitBatch",
            "executeStoredDraft","registerHookListener","unregisterHookListener","connectHookPeer","registerLifecycleListener","unregisterLifecycleListener",
            "detachInjectedShell","getExecutionOutput","getDeviceCapabilityState","attachDialogHost","detachDialogHost","getDialogHostState","attachNotificationHost","detachNotificationHost","notificationAppReady","notificationCallback","startInputPick","cancelInputPick","attachScreenshotHost","detachScreenshotHost","getScreenshotHostState","selectScreenshotArea","cancelScreenshotSelection","openScreenshotArtifact","getRuntimeWindowState","attachSystemBarHost","detachSystemBarHost","submitExternal","getActiveExternalOccurrences","attachPanelHost","detachPanelHost","getNotificationHideRules","restoreNotificationHideRules","getSavedWifiNetworks","gestureControl","attachNetworkPeer","detachNetworkPeer","getNetworkPeer","networkBackendChanged","queryShortcuts","startCapabilityCapture","cancelCapabilityCapture","getTileDefaultNetwork","getTileSensorBlocked","getTileColorActivated","getTileMobileData","getTileActiveSubscription")
        names.forEachIndexed { i,name ->
            val field=IHukoriRuntime.Stub::class.java.getDeclaredField("TRANSACTION_$name").apply { isAccessible=true }
            assertEquals(name,i+1,field.getInt(null))
        }
        assertTrue(Protocol.RUNTIME_VERSION >= Protocol.TILE_NETWORK_VERSION)
        assertTrue(Protocol.TILE_NETWORK_VERSION > 62)
        assertTrue(Protocol.RUNTIME_VERSION >= Protocol.TILE_ACTIVE_SUBSCRIPTION_VERSION)
        assertTrue(Protocol.TILE_ACTIVE_SUBSCRIPTION_VERSION > Protocol.TILE_MOBILE_VERSION)
        assertTrue(Protocol.RUNTIME_VERSION >= Protocol.TILE_MOBILE_VERSION)
        assertTrue(Protocol.TILE_MOBILE_VERSION > Protocol.TILE_COLOR_VERSION)
        assertTrue(Protocol.RUNTIME_VERSION >= Protocol.TILE_COLOR_VERSION)
        assertTrue(Protocol.TILE_COLOR_VERSION > Protocol.TILE_SENSOR_VERSION)
        assertTrue(Protocol.TILE_SENSOR_VERSION > Protocol.TILE_NETWORK_VERSION)
        assertTrue(Protocol.RUNTIME_VERSION >= com.hewei.hukori.model.NotificationPanels.MIN_RUNTIME_VERSION)
        // Protocol 46 already shipped external ingress before the appended notification transactions.
        assertTrue(com.hewei.hukori.model.NotificationPanels.MIN_RUNTIME_VERSION > 46)
        assertTrue(com.hewei.hukori.model.NotificationHiding.MIN_RUNTIME_VERSION > 46)
        assertTrue(Protocol.RUNTIME_VERSION >= com.hewei.hukori.model.NotificationHiding.MIN_RUNTIME_VERSION)
        assertTrue(Protocol.RUNTIME_VERSION >= com.hewei.hukori.model.ApplicationTriggers.MIN_RUNTIME_VERSION)
        val peerNames=listOf("getPlan","registerListener","submit","reportErrors","getProtocolVersion","close","registerLifecycleListener","variables","attachScreen","screenChanged","reserved11","reserved12","reserved13","getContextMenuPlan","reportSources","reportContextMenuFailure","attachTileTelephony")
        peerNames.forEachIndexed { i,name ->
            val field=IHukoriHookPeer.Stub::class.java.getDeclaredField("TRANSACTION_$name").apply{isAccessible=true}
            assertEquals(name,i+1,field.getInt(null))
        }
        assertTrue(Protocol.RUNTIME_VERSION>=com.hewei.hukori.model.SystemBars.MIN_RUNTIME_VERSION)
        assertTrue(Protocol.RUNTIME_VERSION>=com.hewei.hukori.model.TriggerTextMatching.MIN_RUNTIME_VERSION)
        assertTrue(Protocol.RUNTIME_VERSION>=com.hewei.hukori.model.InputActions.MIN_RUNTIME_VERSION)
        assertTrue(Protocol.RUNTIME_VERSION>=com.hewei.hukori.model.NotificationSpecs.ALERT_RUNTIME_VERSION)
        assertTrue(Protocol.RUNTIME_VERSION>=com.hewei.hukori.model.ScreenshotAction.MIN_RUNTIME_VERSION)
        assertTrue(Protocol.RUNTIME_VERSION>=com.hewei.hukori.model.RuntimeWindows.MIN_RUNTIME_VERSION)
        assertTrue(Protocol.RUNTIME_VERSION>=com.hewei.hukori.model.ExternalTriggers.MIN_RUNTIME_VERSION)
        assertTrue(com.hewei.hukori.model.ExternalTriggers.MIN_RUNTIME_VERSION>45)
        assertTrue(Protocol.RUNTIME_VERSION>=com.hewei.hukori.model.GestureCapabilities.MIN_RUNTIME_VERSION)
        // Prerelease 56/57 peers have conflicting additions; combined clients require 58.
        assertTrue(com.hewei.hukori.model.GestureCapabilities.MIN_RUNTIME_VERSION > 57)
        assertTrue(com.hewei.hukori.model.HukoriNetworkActions.MIN_RUNTIME_VERSION > 57)
        assertTrue(Protocol.RUNTIME_VERSION >= com.hewei.hukori.model.HukoriNetworkActions.MIN_RUNTIME_VERSION)
        listOf(IHukoriTileTelephonyPeer.Stub::class.java to listOf("read","readActiveSubscription"),
            IHukoriStore.Stub::class.java to listOf("request","registerListener","unregisterListener","getTransportVersion","openRule","openGesture","commitGesture","registerClipboardListener","unregisterClipboardListener","openClipboard"),
            IHukoriScreenshotHost.Stub::class.java to listOf("getState","capture","cancel","open","release","captureHeadless","captureConfigured"),
            IHukoriScreenshotCaptureResult.Stub::class.java to listOf("complete","retired"),
            IHukoriDialogHost.Stub::class.java to listOf("getState","show","dismiss","pick","dismissPick"),
            IHukoriScreenPeer.Stub::class.java to listOf("configure","capture","read","release","input","getInputPeer"),
            IHukoriInputPeer.Stub::class.java to listOf("execute","cancel"),
            IHukoriInputResult.Stub::class.java to listOf("complete","retired","finished")).forEach { (type,methods) ->
            methods.forEachIndexed {index,name->assertEquals(name,index+1,type.getDeclaredField("TRANSACTION_$name").apply{isAccessible=true}.getInt(null))}
        }
    }
}
