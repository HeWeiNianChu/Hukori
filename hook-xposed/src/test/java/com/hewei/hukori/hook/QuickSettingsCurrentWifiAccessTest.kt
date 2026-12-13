package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test
import org.objectweb.asm.Opcodes.*

class QuickSettingsCurrentWifiAccessTest {
    private class World {
        val loader = QuickSettingsFixtureLoader()
        val wifi: Any
        val connectivity: Any
        val network: Any
        val caps: Any
        val info: Any
        var calculateCount = 0
        var maxCount = 0
        var capsCount = 0
        lateinit var query: (Any?) -> Any?
        val source: QuickSettingsCurrentWifiAccess
        private fun desc(name: String) = "L${name.replace('.', '/')};"
        init {
            loader.define("android.net.Network", emptyMap())
            loader.define("android.net.TransportInfo", emptyMap())
            loader.define("android.net.wifi.WifiInfo", mapOf("primary" to "Z", "merged" to "Z", "sub" to "I", "rssi" to "I"),
                getters = mapOf("isPrimary()Z" to "primary", "isCarrierMerged()Z" to "merged", "getSubscriptionId()I" to "sub", "getRssi()I" to "rssi"),
                superName = "android/net/TransportInfo")
            loader.define("android.net.NetworkCapabilities", mapOf("info" to desc("android.net.TransportInfo")),
                getters = mapOf("getTransportInfo()${desc("android.net.TransportInfo")}" to "info"))
            loader.define("android.net.wifi.WifiManager", mapOf("state" to "I", "network" to desc("android.net.Network"),
                "calculate" to "Lkotlin/jvm/functions/Function1;", "maximum" to "Lkotlin/jvm/functions/Function0;"),
                getters = mapOf("getWifiState()I" to "state", "getCurrentNetwork()${desc("android.net.Network")}" to "network"),
                methods = mapOf("calculateSignalLevel(I)I" to { owner ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "calculate", "Lkotlin/jvm/functions/Function1;")
                    visitVarInsn(ILOAD, 1); visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "java/lang/Integer"); visitMethodInsn(INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false); visitInsn(IRETURN)
                }, "getMaxSignalLevel()I" to { owner ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "maximum", "Lkotlin/jvm/functions/Function0;")
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function0", "invoke", "()Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "java/lang/Integer"); visitMethodInsn(INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false); visitInsn(IRETURN)
                }))
            loader.define("android.net.ConnectivityManager", mapOf("query" to "Lkotlin/jvm/functions/Function1;"),
                methods = mapOf("getNetworkCapabilities(${desc("android.net.Network")})${desc("android.net.NetworkCapabilities")}" to { owner ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "query", "Lkotlin/jvm/functions/Function1;")
                    visitVarInsn(ALOAD, 1); visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "android/net/NetworkCapabilities"); visitInsn(ARETURN)
                }))
            network = instance("android.net.Network"); caps = instance("android.net.NetworkCapabilities")
            query = { caps }
            info = instance("android.net.wifi.WifiInfo"); wifi = instance("android.net.wifi.WifiManager")
            connectivity = instance("android.net.ConnectivityManager")
            put(wifi, "state", 3); put(wifi, "network", network)
            put(wifi, "calculate", { input: Int -> assertEquals(-61, input); calculateCount++; 3 })
            put(wifi, "maximum", { maxCount++; 4 })
            put(connectivity, "query", { input: Any? -> assertSame(network, input); capsCount++; query(input) })
            put(caps, "info", info); put(info, "primary", true); put(info, "rssi", -61); put(info, "sub", -1)
            source = QuickSettingsCurrentWifiAccess(SystemBarMembers(loader))
        }
        fun instance(name: String) = loader.loadClass(name).getConstructor().newInstance()
        fun put(value: Any, name: String, input: Any?) = value.javaClass.getField(name).set(value, input)
        fun read() = source.read(wifi, connectivity)
    }

    @Test fun readsExactPrimaryNetworkAndRetainsOrdinaryOrCarrierFacts() {
        val w = World()
        assertEquals(QuickSettingsCurrentWifiAccess.Snapshot(true,
            QuickSettingsCurrentWifiAccess.Connection(w.network, true, false, -1, 3, null)), w.read())
        assertEquals(0, w.maxCount)
        w.put(w.info, "merged", true); w.put(w.info, "sub", 8)
        assertEquals(QuickSettingsCurrentWifiAccess.Connection(w.network, true, true, 8, 3, 5), w.read().connection)
        assertEquals(2, w.capsCount); assertEquals(2, w.calculateCount); assertEquals(1, w.maxCount)
    }

    @Test fun noNetworkIsARealEmptySnapshotWithoutCapabilityOrSignalQueries() {
        val w = World(); w.put(w.wifi, "network", null); w.query = { error("no network") }
        for (state in 0..3) {
            w.put(w.wifi, "state", state)
            assertEquals(QuickSettingsCurrentWifiAccess.Snapshot(state == 3, null), w.read())
        }
        assertEquals(0, w.capsCount); assertEquals(0, w.calculateCount); assertEquals(0, w.maxCount)
    }

    @Test fun unknownWifiOrMissingCapabilitiesNeverBecomesDisabledOrDisconnected() {
        val w = World()
        for (state in listOf(-1, 4, 20)) {
            w.put(w.wifi, "state", state)
            assertThrows(CapabilityUnavailable::class.java) { w.read() }
        }
        w.put(w.wifi, "state", 3); w.query = { null }
        assertThrows(CapabilityUnavailable::class.java) { w.read() }
        w.query = { w.caps }; w.put(w.caps, "info", null)
        assertThrows(CapabilityUnavailable::class.java) { w.read() }
        w.put(w.caps, "info", w.instance("android.net.TransportInfo"))
        assertThrows(CapabilityUnavailable::class.java) { w.read() }
    }

    @Test fun invalidRssiRemainsUnknownWithoutInventingZeroOrReplacingTrackerHistory() {
        val w = World(); w.put(w.info, "rssi", -127); w.put(w.info, "merged", true)
        val value = requireNotNull(w.read().connection)
        assertNull(value.level); assertNull(value.numberOfLevels)
        assertEquals(0, w.calculateCount); assertEquals(0, w.maxCount)
    }

    @Test fun networkOrWifiStateChangesDuringReadCannotPublish() {
        val w = World(); w.query = { w.put(w.wifi, "network", w.instance("android.net.Network")); w.caps }
        assertThrows(CapabilityUnavailable::class.java) { w.read() }
        w.put(w.wifi, "network", w.network); w.query = { w.put(w.wifi, "state", 0); w.caps }
        assertThrows(CapabilityUnavailable::class.java) { w.read() }
    }

    @Test fun platformFailuresAndWrongManagerTypesRemainExceptional() {
        val w = World(); val original = SecurityException("missing network permission")
        w.query = { throw original }
        assertSame(original, assertThrows(SecurityException::class.java) { w.read() })
        assertThrows(CapabilityUnavailable::class.java) { w.source.read(Any(), w.connectivity) }
        assertThrows(CapabilityUnavailable::class.java) { w.source.read(w.wifi, Any()) }
    }

    @Test fun primaryFlagAndModelLimitsRemainAvailableToTheOriginalConsumer() {
        val w = World(); w.put(w.info, "primary", false); w.put(w.info, "merged", true)
        w.put(w.wifi, "calculate", { _: Int -> 7 })
        val value = requireNotNull(w.read().connection)
        assertFalse(value.primary); assertEquals(7, value.level); assertEquals(5, value.numberOfLevels)
        w.put(w.wifi, "maximum", { Int.MAX_VALUE })
        assertThrows(CapabilityUnavailable::class.java) { w.read() }
    }
}
