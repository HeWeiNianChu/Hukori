package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import java.time.Clock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class QuickSettingsWifiSnapshotAccessTest {
    private class World(capacity: Int = 16, sameLease: Boolean = false) {
        private val loader = QuickSettingsFixtureLoader()
        private val trackerName = "com.android.wifitrackerlib.WifiPickerTracker"
        private val injectorName = "com.android.wifitrackerlib.WifiTrackerInjector"
        private val entryName = "com.android.wifitrackerlib.WifiEntry"
        private val mergedName = "com.android.wifitrackerlib.MergedCarrierEntry"
        private val scannerName = "com.android.wifitrackerlib.BaseWifiTracker\$Scanner"
        private val updatesName = "com.android.wifitrackerlib.ScanResultUpdater"
        private val callbackName = "com.android.wifitrackerlib.BaseWifiTracker\$2"
        private val modelName = "com.android.systemui.statusbar.pipeline.wifi.shared.model.WifiNetworkModel"
        private val repositoryName = "com.android.systemui.statusbar.pipeline.wifi.data.repository.prod.WifiRepositoryImpl"
        val log: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        val leases = AtomicInteger()
        var retaining: () -> Unit = {}
        var releasing: () -> Unit = {}
        private val onMain = ThreadLocal.withInitial { true }
        var mainThread: Boolean
            get() = onMain.get()
            set(value) { onMain.set(value) }
        var rejectPost = false
        var failureAt: String? = null
        val originalFailure = SecurityException("owned init failure")
        var block: (String) -> Unit = {}
        var onMap: () -> Unit = {}
        var created: Any? = null
        val original: Any
        val repository: Any
        val manager: Any
        val connection: Any
        val network: Any
        val active: Any
        val entry: Any
        val carrier: Any
        val model: Any
        val inactive: Any
        val originalEntry: Any
        val handler: Any
        val quiet: Any
        val access: QuickSettingsWifiTrackerAccess
        private fun desc(name: String) = "L${name.replace('.', '/')};"
        private fun event(name: String) {
            assertFalse(mainThread); log += name; block(name)
            if (failureAt == name) throw originalFailure
        }
        private fun MethodVisitor.returnCallback(owner: String, signature: String) {
            val result = Type.getReturnType(signature.substring(signature.indexOf('(')))
            visitFieldInsn(GETSTATIC, owner, "operation", "Lkotlin/jvm/functions/Function2;")
            visitLdcInsn(signature.substringBefore('(')); visitVarInsn(ALOAD, 0)
            visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function2", "invoke", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true)
            when (result.sort) {
                Type.VOID -> { visitInsn(POP); visitInsn(RETURN) }
                Type.INT -> { visitTypeInsn(CHECKCAST, "java/lang/Integer"); visitMethodInsn(INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false); visitInsn(IRETURN) }
                else -> { visitTypeInsn(CHECKCAST, result.internalName); visitInsn(ARETURN) }
            }
        }
        private fun type(name: String, fields: Map<String, String> = emptyMap(), getters: Map<String, String> = emptyMap(),
            operations: List<String> = emptyList(), parent: String = "java/lang/Object"): Class<*> = loader.define(name,
            fields + ("operation" to "Lkotlin/jvm/functions/Function2;"), getters,
            operations.associateWith { signature -> { owner: String -> returnCallback(owner, signature) } },
            staticFields = setOf("operation"), superName = parent)
        init {
            type("android.os.Handler"); type("android.content.Context"); type("androidx.lifecycle.Lifecycle")
            type(injectorName); type("android.net.Network"); type("android.net.LinkProperties")
            type("android.net.TransportInfo")
            val supplicant = loader.define("android.net.wifi.SupplicantState", mapOf("COMPLETED" to desc("android.net.wifi.SupplicantState")), staticFields = setOf("COMPLETED"))
            val completed = instance("android.net.wifi.SupplicantState"); supplicant.getField("COMPLETED").set(null, completed)
            type("android.net.wifi.WifiInfo", mapOf("state" to desc("android.net.wifi.SupplicantState")),
                mapOf("getSupplicantState()${desc("android.net.wifi.SupplicantState")}" to "state"), parent = "android/net/TransportInfo")
            type("android.net.NetworkCapabilities")
            val capsBuilder = "android.net.NetworkCapabilities\$Builder"
            loader.define(capsBuilder, mapOf("caps" to desc("android.net.NetworkCapabilities")),
                mapOf("build()${desc("android.net.NetworkCapabilities")}" to "caps"), methods = mapOf(
                    "<init>(${desc("android.net.NetworkCapabilities")})V" to { owner ->
                        visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                        visitVarInsn(ALOAD, 0); visitVarInsn(ALOAD, 1); visitFieldInsn(PUTFIELD, owner, "caps", desc("android.net.NetworkCapabilities")); visitInsn(RETURN)
                    }, "setTransportInfo(${desc("android.net.TransportInfo")})${desc(capsBuilder)}" to { _ -> visitVarInsn(ALOAD, 0); visitInsn(ARETURN) }))
            type("android.net.wifi.WifiManager", mapOf("network" to desc("android.net.Network"), "info" to desc("android.net.wifi.WifiInfo")),
                mapOf("getCurrentNetwork()${desc("android.net.Network")}" to "network", "getConnectionInfo()${desc("android.net.wifi.WifiInfo")}" to "info"),
                listOf("getPasspointConfigurations()Ljava/util/List;"))
            type("android.net.ConnectivityManager", mapOf("active" to desc("android.net.Network")),
                mapOf("getActiveNetwork()${desc("android.net.Network")}" to "active"),
                listOf("getNetworkCapabilities(${desc("android.net.Network")})${desc("android.net.NetworkCapabilities")}", "getLinkProperties(${desc("android.net.Network")})${desc("android.net.LinkProperties")}"))
            loader.define("android.telephony.SubscriptionManager", emptyMap(), methods = mapOf("getDefaultDataSubscriptionId()I" to { _ -> visitIntInsn(BIPUSH, 7); visitInsn(IRETURN) }), staticMethods = setOf("getDefaultDataSubscriptionId"))
            type(updatesName, mapOf("mClock" to "Ljava/time/Clock;", "mMaxScanAgeMillis" to "J"))
            type(scannerName, mapOf("mIsStartedState" to "Z")); type(modelName)
            type(entryName, mapOf("mNetwork" to desc("android.net.Network"), "primary" to "Z", "default" to "Z"),
                mapOf("isPrimaryNetwork()Z" to "primary", "isDefaultNetwork()Z" to "default"),
                listOf("updateLinkProperties(${desc("android.net.Network")}${desc("android.net.LinkProperties")})V"))
            type(mergedName, parent = entryName.replace('.', '/'))
            type(callbackName, operations = listOf("onCapabilitiesChanged(${desc("android.net.Network")}${desc("android.net.NetworkCapabilities")})V"))
            type("$trackerName\$WifiPickerTrackerCallback")
            val fields = mapOf("mInjector" to desc(injectorName), "mContext" to desc("android.content.Context"),
                "mWifiManager" to desc("android.net.wifi.WifiManager"), "mConnectivityManager" to desc("android.net.ConnectivityManager"),
                "mMainHandler" to desc("android.os.Handler"), "mWorkerHandler" to desc("android.os.Handler"),
                "mScanResultUpdater" to desc(updatesName), "mScanIntervalMillis" to "J", "mScanner" to desc(scannerName),
                "mIsInitialized" to "Z", "mConnectedWifiEntry" to desc(entryName), "mMergedCarrierEntry" to desc(mergedName),
                "mDefaultNetworkCallback" to desc(callbackName), "event" to "Lkotlin/jvm/functions/Function1;", "operation" to "Lkotlin/jvm/functions/Function2;",
                "construct" to "Lkotlin/jvm/functions/Function1;")
            val ctor = "<init>(${desc(injectorName)}${desc("androidx.lifecycle.Lifecycle")}${desc("android.content.Context")}${desc("android.net.wifi.WifiManager")}${desc("android.net.ConnectivityManager")}${desc("android.os.Handler")}${desc("android.os.Handler")}Ljava/time/Clock;JJ${desc("$trackerName\$WifiPickerTrackerCallback")})V"
            val steps = listOf("updateWifiConfigurationsInternal()V", "updatePasspointConfigurations(Ljava/util/List;)V", "handleDefaultSubscriptionChanged(I)V",
                "handleNetworkCapabilitiesChanged(${desc("android.net.Network")}${desc("android.net.NetworkCapabilities")})V", "getAllWifiEntries()Ljava/util/List;",
                "conditionallyUpdateScanResults(ZZ)V", "updateWifiEntries(I)V")
            val stepMethods: Map<String, MethodVisitor.(String) -> Unit> = steps.associateWith { signature -> { owner -> returnCallback(owner, signature) } }
            val constructorMethod: MethodVisitor.(String) -> Unit = { owner ->
                visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                // Preserve actual constructor arguments for assertions in the callback.
                visitFieldInsn(GETSTATIC, owner, "construct", "Lkotlin/jvm/functions/Function1;")
                visitIntInsn(BIPUSH, 7); visitTypeInsn(ANEWARRAY, "java/lang/Object")
                for ((index, local) in listOf(0, 1, 2, 3, 6, 7, 13).withIndex()) {
                    visitInsn(DUP); visitIntInsn(BIPUSH, index); visitVarInsn(ALOAD, local); visitInsn(AASTORE)
                }
                visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true); visitInsn(POP); visitInsn(RETURN)
            }
            loader.define(trackerName, fields, methods = stepMethods + (ctor to constructorMethod), staticFields = setOf("event", "operation", "construct"))
            loader.define(repositoryName, mapOf("wifiManager" to desc("android.net.wifi.WifiManager"), "wifiPickerTracker" to desc(trackerName),
                "WIFI_NETWORK_DEFAULT" to desc(modelName), "operation" to "Lkotlin/jvm/functions/Function2;"),
                methods = mapOf("toWifiNetworkModel(${desc(entryName)})${desc(modelName)}" to { owner ->
                    visitFieldInsn(GETSTATIC, owner, "operation", "Lkotlin/jvm/functions/Function2;")
                    visitLdcInsn("toWifiNetworkModel"); visitVarInsn(ALOAD, 1)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function2", "invoke", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, modelName.replace('.', '/')); visitInsn(ARETURN)
                }), staticFields = setOf("WIFI_NETWORK_DEFAULT", "operation"))
            original = instance(trackerName); repository = instance(repositoryName)
            manager = instance("android.net.wifi.WifiManager"); connection = instance("android.net.ConnectivityManager")
            network = instance("android.net.Network"); active = instance("android.net.Network")
            entry = instance(entryName); originalEntry = instance(entryName); carrier = instance(mergedName)
            model = instance(modelName); inactive = instance(modelName)
            loader.loadClass(repositoryName).getField("WIFI_NETWORK_DEFAULT").set(null, inactive)
            handler = instance("android.os.Handler"); quiet = instance("android.os.Handler")
            val updater = instance(updatesName); put(updater, "mClock", Clock.systemUTC()); put(updater, "mMaxScanAgeMillis", 15000L)
            val scanner = instance(scannerName)
            for ((name, value) in mapOf("mInjector" to instance(injectorName), "mContext" to instance("android.content.Context"), "mWifiManager" to manager,
                "mConnectivityManager" to connection, "mMainHandler" to handler, "mWorkerHandler" to handler, "mScanResultUpdater" to updater,
                "mScanIntervalMillis" to 10000L, "mScanner" to scanner, "mConnectedWifiEntry" to originalEntry)) put(original, name, value)
            val info = instance("android.net.wifi.WifiInfo"); put(info, "state", completed)
            put(manager, "network", network); put(manager, "info", info); put(connection, "active", active)
            put(entry, "mNetwork", network); put(entry, "primary", true)
            put(carrier, "mNetwork", network); put(carrier, "primary", true)
            put(repository, "wifiManager", manager); put(repository, "wifiPickerTracker", original)
            operation("android.net.wifi.WifiManager") { name, _ -> event(name); emptyList<Any>() }
            operation("android.net.ConnectivityManager") { name, _ -> event(name); instance(if (name == "getLinkProperties") "android.net.LinkProperties" else "android.net.NetworkCapabilities") }
            operation(entryName) { name, _ -> event(name); Unit }
            operation(callbackName) { name, _ -> event(name); Unit }
            operation(trackerName) { name, target ->
                event(name); assertNotSame(original, target)
                if (name == "getAllWifiEntries") listOf(entry) else Unit
            }
            loader.loadClass(trackerName).getField("construct").set(null, { args: Array<*> ->
                event("construct"); val owned = requireNotNull(args[0]); created = owned
                assertSame(original.javaClass.getField("mInjector").get(original), args[1]); assertNull(args[2])
                assertSame(original.javaClass.getField("mContext").get(original), args[3])
                assertSame(quiet, args[4]); assertSame(quiet, args[5]); assertNull(args[6])
                put(owned, "mConnectedWifiEntry", entry)
                put(owned, "mDefaultNetworkCallback", instance(callbackName)); Unit
            })
            operation(repositoryName) { name, target -> event(name); assertSame(entry, target); onMap(); model }
            val sharedLease = AutoCloseable { releasing(); leases.decrementAndGet() }
            access = QuickSettingsWifiTrackerAccess(SystemBarMembers(loader), {
                retaining(); leases.incrementAndGet()
                if (sameLease) sharedLease else AutoCloseable { releasing(); leases.decrementAndGet() }
            },
                capacity, { check(mainThread) }, snapshotFactory = { members -> QuickSettingsWifiSnapshotAccess(members) { borrowed ->
                    assertFalse(mainThread); assertSame(handler, borrowed)
                    QuickSettingsWifiSnapshotAccess.QuietHandler(quiet) { if (rejectPost) throw CapabilityUnavailable("unexpected post") }
                } }, queue = { error("stopped source must not use original queue") })
        }
        private fun operation(name: String, call: (String, Any) -> Any?) { loader.loadClass(name).getField("operation").set(null, call) }
        private fun instance(name: String) = loader.loadClass(name).getConstructor().newInstance()
        fun put(target: Any, field: String, value: Any?) { target.javaClass.getField(field).set(target, value) }
        fun read(): QuickSettingsWifiTrackerAccess.Snapshot {
            mainThread = true; val read = access.capture(repository) { connection.javaClass.getField("active").get(connection) }; mainThread = false
            return read.evaluate(2000).also { mainThread = true; read.validate() }
        }
        fun released() { assertEquals(0, leases.get()); assertTrue(access.idle) }
    }

    @Test fun stoppedTrackerUsesFiniteOwnedInitializationAndOriginalMapper() {
        val w = World(); assertSame(w.model, w.read().model); w.released()
        assertNotSame(w.original, w.created)
        assertSame(w.originalEntry, w.original.javaClass.getField("mConnectedWifiEntry").get(w.original))
        assertEquals(listOf("construct", "updateWifiConfigurationsInternal", "getPasspointConfigurations", "updatePasspointConfigurations",
            "handleDefaultSubscriptionChanged", "getNetworkCapabilities", "handleNetworkCapabilitiesChanged", "getLinkProperties", "getAllWifiEntries",
            "updateLinkProperties", "conditionallyUpdateScanResults", "getNetworkCapabilities", "onCapabilitiesChanged", "updateWifiEntries", "toWifiNetworkModel"), w.log)
    }
    @Test fun partialConstructionInitializationAndMappingFailuresKeepOriginalSourceAndReleaseOwner() {
        for (step in listOf("construct", "updateWifiConfigurationsInternal", "updatePasspointConfigurations", "conditionallyUpdateScanResults", "toWifiNetworkModel")) {
            val w = World(); w.failureAt = step
            assertSame(w.originalFailure, assertThrows(SecurityException::class.java) { w.read() }); w.released()
            assertSame(w.originalEntry, w.original.javaClass.getField("mConnectedWifiEntry").get(w.original))
        }
    }
    @Test fun unexpectedSchedulingIsRejectedBeforeMapping() {
        val w = World(); w.rejectPost = true
        assertThrows(CapabilityUnavailable::class.java) { w.read() }; assertFalse(w.log.contains("toWifiNetworkModel")); w.released()
    }
    @Test fun sourceAndDefaultNetworkChangesCannotPublishTemporarySnapshot() {
        for (change in listOf<(World) -> Unit>(
            { it.put(it.repository, "wifiPickerTracker", null) },
            { it.put(it.connection, "active", null) },
            { it.put(it.manager, "network", null) },
            { it.put(it.original, "mMainHandler", it.quiet) },
            { it.put(it.original.javaClass.getField("mScanner").get(it.original), "mIsStartedState", true) },
        )) {
            val w = World(); w.onMap = { change(w) }
            assertThrows(CapabilityUnavailable::class.java) { w.read() }; w.released()
        }
    }
    @Test fun stoppedSnapshotCapacityIsBoundedWhileOriginalQueryIsBlocked() {
        val w = World(capacity = 1); val entered = CountDownLatch(1); val leave = CountDownLatch(1); val executor = Executors.newSingleThreadExecutor()
        try {
            w.block = { if (it == "updateWifiConfigurationsInternal") { entered.countDown(); leave.await() } }
            val first = executor.submit<Any> { w.read() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertThrows(java.util.concurrent.RejectedExecutionException::class.java) { w.read() }
            assertEquals(1, w.leases.get()); assertEquals(1, w.log.count { it == "construct" })
            leave.countDown(); first.get(2, TimeUnit.SECONDS); w.released()
        } finally { leave.countDown(); executor.shutdownNow(); assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS)) }
    }
    @Test fun repeatedLeaseIdentityStillCountsEveryConcurrentRead() {
        val w = World(capacity = 2, sameLease = true)
        val entered = CountDownLatch(2); val leave = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            w.block = { if (it == "updateWifiConfigurationsInternal") { entered.countDown(); leave.await() } }
            val calls = List(2) { executor.submit<Any> { w.read() } }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertEquals(2, w.leases.get()); assertFalse(w.access.idle)
            assertThrows(java.util.concurrent.RejectedExecutionException::class.java) { w.read() }
            assertEquals(2, w.leases.get()); assertEquals(2, w.log.count { it == "construct" })
            leave.countDown(); calls.forEach { it.get(2, TimeUnit.SECONDS) }; w.released()
        } finally { leave.countDown(); executor.shutdownNow(); assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS)) }
    }
    @Test fun retainingFailureReturnsReservationWithoutStartingOriginalCode() {
        val w = World(capacity = 1); val failure = IllegalStateException("retain failed")
        w.retaining = { throw failure }
        assertSame(failure, assertThrows(IllegalStateException::class.java) { w.read() })
        assertTrue(w.log.isEmpty()); w.released()
        w.retaining = {}; assertSame(w.model, w.read().model); w.released()
    }
    @Test fun blockedReleaseKeepsReservationAfterMappingHasReturned() {
        val w = World(capacity = 1); val entered = CountDownLatch(1); val leave = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            w.releasing = { entered.countDown(); leave.await() }
            val call = executor.submit<Any> { w.read() }
            assertTrue(entered.await(2, TimeUnit.SECONDS)); assertTrue(w.log.contains("toWifiNetworkModel"))
            assertEquals(1, w.leases.get()); assertFalse(w.access.idle)
            assertThrows(java.util.concurrent.RejectedExecutionException::class.java) { w.read() }
            leave.countDown(); call.get(2, TimeUnit.SECONDS); w.released()
        } finally { leave.countDown(); executor.shutdownNow(); assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS)) }
    }
    @Test fun failedReleaseKeepsOwnerAndPreservesOriginalFailure() {
        val w = World(capacity = 1); val cleanup = IllegalStateException("close failed")
        w.failureAt = "updateWifiConfigurationsInternal"; w.releasing = { throw cleanup }
        val failure = assertThrows(SecurityException::class.java) { w.read() }
        assertSame(w.originalFailure, failure); assertSame(cleanup, failure.suppressed.single())
        assertEquals(1, w.leases.get()); assertFalse(w.access.idle)
        assertThrows(java.util.concurrent.RejectedExecutionException::class.java) { w.read() }
        assertEquals(1, w.leases.get()); assertEquals(1, w.log.count { it == "construct" })
    }
    @Test fun interruptedOriginalInitializationKeepsLeaseUntilTheRealCallExits() {
        val w = World(); val entered = CountDownLatch(1); val leave = CountDownLatch(1); val executor = Executors.newSingleThreadExecutor()
        try {
            w.block = { if (it == "updateWifiConfigurationsInternal") {
                entered.countDown(); var interrupted = false
                while (true) try { leave.await(); break } catch (_: InterruptedException) { interrupted = true }
                if (interrupted) Thread.currentThread().interrupt()
            } }
            val future = executor.submit<Any> { w.read() }
            assertTrue(entered.await(2, TimeUnit.SECONDS)); future.cancel(true)
            assertEquals(1, w.leases.get()); assertFalse(w.access.idle)
            leave.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS)); w.released()
            assertFalse(w.log.contains("toWifiNetworkModel"))
        } finally { leave.countDown(); executor.shutdownNow() }
    }
}
