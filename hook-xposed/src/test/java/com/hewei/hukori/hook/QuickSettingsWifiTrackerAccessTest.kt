package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test
import org.objectweb.asm.Opcodes.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class QuickSettingsWifiTrackerAccessTest {
    private class World(private val primaryMapper: Boolean = false, capacity: Int = 16) {
        val loader = QuickSettingsFixtureLoader()
        private val repoName = "com.android.systemui.statusbar.pipeline.wifi.data.repository.prod.WifiRepositoryImpl"
        private val trackerName = "com.android.wifitrackerlib.WifiPickerTracker"
        private val entryName = "com.android.wifitrackerlib.WifiEntry"
        private val mergedName = "com.android.wifitrackerlib.MergedCarrierEntry"
        private val modelName = "com.android.systemui.statusbar.pipeline.wifi.shared.model.WifiNetworkModel"
        private val scannerName = "com.android.wifitrackerlib.BaseWifiTracker\$Scanner"
        val repository: Any
        val tracker: Any
        val scanner: Any
        val entry: Any
        val carrier: Any
        val model: Any
        val inactive: Any
        val worker: Any
        val leases = AtomicInteger()
        var releasing: () -> Unit = {}
        var isMain = true
        val inQueue = ThreadLocal<Boolean>()
        val queued = LinkedBlockingQueue<Runnable>()
        var post: (Runnable) -> Boolean = { run(it); true }
        var remove: (Runnable) -> Unit = { queued.remove(it) }
        lateinit var mapping: (Any?) -> Any?
        var defaults: () -> Boolean = { false }
        var primary: () -> Boolean = { true }
        val access: QuickSettingsWifiTrackerAccess
        private fun desc(name: String) = "L${name.replace('.', '/')};"
        init {
            loader.define("android.os.Handler", emptyMap())
            loader.define("android.net.Network", emptyMap())
            loader.define("android.net.wifi.WifiManager", emptyMap())
            loader.define(modelName, mapOf("level" to "I"))
            loader.define(scannerName, mapOf("mIsStartedState" to "Z"))
            loader.define(entryName, mapOf("mNetwork" to desc("android.net.Network"), "primary" to "Lkotlin/jvm/functions/Function0;", "default" to "Lkotlin/jvm/functions/Function0;", "historyLevel" to "I"),
                methods = mapOf("isPrimaryNetwork()Z" to { owner ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "primary", "Lkotlin/jvm/functions/Function0;")
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function0", "invoke", "()Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "java/lang/Boolean"); visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false); visitInsn(IRETURN)
                }, "isDefaultNetwork()Z" to { owner ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "default", "Lkotlin/jvm/functions/Function0;")
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function0", "invoke", "()Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "java/lang/Boolean"); visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false); visitInsn(IRETURN)
                }))
            loader.define(mergedName, emptyMap(), superName = entryName.replace('.', '/'))
            loader.define(trackerName, mapOf("mWifiManager" to desc("android.net.wifi.WifiManager"), "mWorkerHandler" to desc("android.os.Handler"),
                "mIsInitialized" to "Z", "mScanner" to desc(scannerName), "mConnectedWifiEntry" to desc(entryName), "mMergedCarrierEntry" to desc(mergedName)))
            val mapperName = if (primaryMapper) "toPrimaryWifiNetworkModel" else "toWifiNetworkModel"
            loader.define(repoName, mapOf("wifiManager" to desc("android.net.wifi.WifiManager"), "wifiPickerTracker" to desc(trackerName),
                "WIFI_NETWORK_DEFAULT" to desc(modelName), "mapping" to "Lkotlin/jvm/functions/Function1;"),
                staticFields = setOf("WIFI_NETWORK_DEFAULT"), methods = mapOf("$mapperName(${desc(entryName)})${desc(modelName)}" to { owner ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "mapping", "Lkotlin/jvm/functions/Function1;")
                    visitVarInsn(ALOAD, 1); visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, modelName.replace('.', '/')); visitInsn(ARETURN)
                }))
            repository = instance(repoName); tracker = instance(trackerName); scanner = instance(scannerName)
            entry = instance(entryName); carrier = instance(mergedName); model = instance(modelName); inactive = instance(modelName)
            worker = instance("android.os.Handler")
            loader.loadClass(repoName).getField("WIFI_NETWORK_DEFAULT").set(null, inactive)
            put(repository, "wifiPickerTracker", tracker); put(repository, "wifiManager", instance("android.net.wifi.WifiManager"))
            // Multi-user tracker and repository may legitimately borrow distinct manager objects.
            put(tracker, "mWifiManager", instance("android.net.wifi.WifiManager")); put(tracker, "mWorkerHandler", worker)
            put(tracker, "mScanner", scanner); put(scanner, "mIsStartedState", true); put(tracker, "mIsInitialized", true)
            put(tracker, "mConnectedWifiEntry", entry)
            for (value in listOf(entry, carrier)) {
                put(value, "primary", { assertOffQueues(); primary() })
                put(value, "default", { assertOffQueues(); defaults() })
            }
            mapping = { model }
            put(repository, "mapping", { value: Any? -> assertOffQueues(); mapping(value) })
            access = QuickSettingsWifiTrackerAccess(SystemBarMembers(loader), {
                leases.incrementAndGet(); AutoCloseable { releasing(); leases.decrementAndGet() }
            }, capacity, { check(isMain) }) { value ->
                assertSame(worker, value); check(!isMain); SystemBarTasks({ post(it) }, { remove(it) }, 2)
            }
        }
        private fun assertOffQueues() { assertFalse(isMain); assertNotEquals(true, inQueue.get()) }
        fun run(task: Runnable) { inQueue.set(true); try { task.run() } finally { inQueue.remove() } }
        fun instance(name: String) = loader.loadClass(name).getConstructor().newInstance()
        fun put(target: Any, name: String, value: Any?) = target.javaClass.getField(name).set(target, value)
        fun capture(): QuickSettingsWifiTrackerAccess.Read { isMain = true; return access.capture(repository).also { isMain = false } }
        fun read(timeout: Long = 2000): Any = capture().let { it.evaluate(timeout).model.also { _ -> isMain = true; it.validate() } }
        fun released() { assertEquals(0, leases.get()); assertTrue(access.idle) }
    }

    @Test fun originalMappingKeepsTrackerHistoryWithoutManufacturingSignalLevels() {
        val w = World(); w.put(w.entry, "historyLevel", 4)
        w.mapping = { value -> assertSame(w.entry, value); w.put(w.model, "level", value!!.javaClass.getField("historyLevel").getInt(value)); w.model }
        assertSame(w.model, w.read()); assertEquals(4, w.model.javaClass.getField("level").getInt(w.model)); w.released()
    }
    @Test fun defaultMergedEntryWinsOtherwiseTheConnectedEntryIsUsed() {
        val w = World(); w.put(w.tracker, "mMergedCarrierEntry", w.carrier)
        w.mapping = { value -> assertSame(w.entry, value); w.model }; assertSame(w.model, w.read())
        w.defaults = { true }; w.mapping = { value -> assertSame(w.carrier, value); w.model }; assertSame(w.model, w.read()); w.released()
    }
    @Test fun noConnectionAndNonPrimaryUseTheOriginalInactiveModel() {
        val w = World(); w.mapping = { error("must not map an absent/nonprimary entry") }
        w.primary = { false }; assertSame(w.inactive, w.read())
        w.put(w.tracker, "mConnectedWifiEntry", null); assertSame(w.inactive, w.read()); w.released()
    }
    @Test fun originalPrimaryMapperOwnsPrimarySelectionWhenPresent() {
        val w = World(primaryMapper = true); w.primary = { error("primary mapper owns this") }
        w.mapping = { w.inactive }; assertSame(w.inactive, w.read()); w.released()
    }
    @Test fun initializedButStoppedAndUninitializedSourcesAreUnavailable() {
        val w = World(); w.put(w.scanner, "mIsStartedState", false)
        assertThrows(CapabilityUnavailable::class.java) { w.read() }
        w.put(w.scanner, "mIsStartedState", true); w.put(w.tracker, "mIsInitialized", false)
        assertThrows(CapabilityUnavailable::class.java) { w.read() }; w.released()
    }
    @Test fun initializationAheadOfTheBorrowedQueueBarrierIsObserved() {
        val w = World(); w.put(w.tracker, "mIsInitialized", false)
        w.post = { w.put(w.tracker, "mIsInitialized", true); w.run(it); true }
        assertSame(w.model, w.read()); w.released()
    }
    @Test fun replacingEntriesOrStoppingDuringMappingPreventsPublishing() {
        val w = World(); w.mapping = { w.put(w.tracker, "mConnectedWifiEntry", null); w.model }
        assertThrows(CapabilityUnavailable::class.java) { w.read() }
        w.put(w.tracker, "mConnectedWifiEntry", w.entry); w.mapping = { w.put(w.scanner, "mIsStartedState", false); w.model }
        assertThrows(CapabilityUnavailable::class.java) { w.read() }; w.released()
    }
    @Test fun finalMainValidationRejectsReplacingTheRepositoryTracker() {
        val w = World(); val read = w.capture(); assertSame(w.model, read.evaluate(2000).model)
        w.put(w.repository, "wifiPickerTracker", null); w.isMain = true
        assertThrows(CapabilityUnavailable::class.java) { read.validate() }; w.released()
    }
    @Test fun originalMappingFailuresAndRejectedPostsPreserveCleanup() {
        val w = World(); val original = SecurityException("network access failed"); w.mapping = { throw original }
        assertSame(original, assertThrows(SecurityException::class.java) { w.read() }); w.released()
        w.post = { false }; assertThrows(RejectedExecutionException::class.java) { w.read() }; w.released()
    }
    @Test fun timeoutWithFailedRemovalKeepsCapacityUntilRealQueuedExit() {
        val w = World(capacity = 1); w.post = { w.queued.add(it); true }; w.remove = { error("remove failed") }
        val failure = assertThrows(TimeoutException::class.java) { w.read(0) }
        assertEquals("remove failed", failure.suppressed.single().message); assertEquals(1, w.leases.get()); assertFalse(w.access.idle)
        assertThrows(RejectedExecutionException::class.java) { w.read(0) }; assertEquals(1, w.leases.get())
        w.run(w.queued.remove()); w.released()
    }
    @Test fun completedQueueKeepsCapacityUntilLeaseReleaseReallyReturns() {
        val w = World(capacity = 1); val read = w.capture()
        val entered = CountDownLatch(1); val leave = CountDownLatch(1); val executor = Executors.newSingleThreadExecutor()
        try {
            w.releasing = { entered.countDown(); leave.await() }
            val result = executor.submit<Any> { read.evaluate(2000) }
            assertTrue(entered.await(2, TimeUnit.SECONDS)); assertEquals(1, w.leases.get()); assertFalse(w.access.idle)
            assertThrows(RejectedExecutionException::class.java) { read.evaluate(2000) }
            leave.countDown(); assertSame(w.model, (result.get(2, TimeUnit.SECONDS) as QuickSettingsWifiTrackerAccess.Snapshot).model)
            w.released()
        } finally { leave.countDown(); executor.shutdownNow(); assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS)) }
    }
    @Test fun completedQueueWithFailedReleaseKeepsOwnerAndCapacity() {
        val w = World(capacity = 1); w.releasing = { error("release failed") }
        // The mapped state is valid; a completed queue must not report the owner as retired.
        assertSame(w.model, w.read()); assertEquals(1, w.leases.get()); assertFalse(w.access.idle)
        assertThrows(RejectedExecutionException::class.java) { w.read() }; assertEquals(1, w.leases.get())
    }
    @Test fun cancellationCannotReleaseTheLeaseWhileOriginalMapperStillRuns() {
        val w = World(); val read = w.capture(); val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            w.mapping = { entered.countDown(); var interrupted = false
                while (true) try { release.await(); break } catch (_: InterruptedException) { interrupted = true }
                if (interrupted) Thread.currentThread().interrupt(); w.model
            }
            val result = executor.submit<Any> { read.evaluate(2000) }
            assertTrue(entered.await(2, TimeUnit.SECONDS)); result.cancel(true)
            assertEquals(1, w.leases.get()); assertFalse(w.access.idle)
            release.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS)); w.released()
        } finally { release.countDown(); executor.shutdownNow() }
    }
}
