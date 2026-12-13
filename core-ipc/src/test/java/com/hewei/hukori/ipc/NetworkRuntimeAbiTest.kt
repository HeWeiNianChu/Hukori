package com.hewei.hukori.ipc

import com.hewei.hukori.model.HukoriNetworkActions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkRuntimeAbiTest {
    @Test fun networkTransactionsPreserveTheirWireNumbers() {
        // These numbers must change together with the capability admission version when
        // an unpublished branch is integrated after another append-only runtime extension.
        assertTransactions(IHukoriRuntime.Stub::class.java, 51, "getSavedWifiNetworks")
        assertTransactions(IHukoriRuntime.Stub::class.java, 52, "gestureControl")
        assertTransactions(IHukoriRuntime.Stub::class.java, 53,
            "attachNetworkPeer", "detachNetworkPeer", "getNetworkPeer", "networkBackendChanged")
        assertTrue(HukoriNetworkActions.MIN_RUNTIME_VERSION > 56)
        assertTrue(Protocol.RUNTIME_VERSION >= HukoriNetworkActions.MIN_RUNTIME_VERSION)
    }

    @Test fun hostAndCallbackTransactionsStayCompatible() {
        assertTransactions(IHukoriNetworkHost.Stub::class.java, 1, "getVersion", "invoke", "cancel")
        assertTransactions(IHukoriNetworkCallback.Stub::class.java, 1, "event")
    }

    private fun assertTransactions(type: Class<*>, first: Int, vararg names: String) {
        names.forEachIndexed { index, name ->
            val field = type.getDeclaredField("TRANSACTION_$name").apply { isAccessible = true }
            assertEquals("${type.simpleName}.$name", first + index, field.getInt(null))
        }
    }
}
