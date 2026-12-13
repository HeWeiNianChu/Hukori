package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException
import kotlin.coroutines.CoroutineContext

class QuickSettingsWifiTrackerStartupTest {
    private class Queue : CoroutineDispatcher() {
        val tasks = ArrayDeque<Runnable>()
        var main = false
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks.addLast(block) }
        fun <T> onMain(action: () -> T): T {
            check(!main); main = true
            return try { action() } finally { main = false }
        }
        fun drain() {
            repeat(100) { if (tasks.isEmpty()) return else onMain { tasks.removeFirst().run() } }
            error("startup queue did not drain")
        }
    }
    private class World(optimized: Boolean = false) {
        val loader = QuickSettingsFixtureLoader()
        val queue = Queue()
        val info = MutableStateFlow<Any>("initial")
        val states = MutableStateFlow<Any>("CREATED")
        var leases = 0
        var ownerValid = true
        val repository: Any
        val tracker: Any
        val lifecycle: Any
        val calls = QuickSettingsForeignCalls(SystemBarMembers(loader), { leases++; AutoCloseable { leases-- } })
        val startup: QuickSettingsWifiTrackerStartup
        val stateField = if (optimized) "_currentStateFlow" else "events"
        init {
            for (name in listOf("android.net.wifi.WifiManager", "com.android.wifitrackerlib.WifiPickerTracker",
                "com.android.systemui.statusbar.connectivity.WifiPickerTrackerFactory")) loader.define(name, emptyMap())
            val lifecycleName = "androidx.lifecycle.LifecycleRegistry"
            loader.define(lifecycleName, mapOf(stateField to "Lkotlinx/coroutines/flow/StateFlow;"),
                getters = if (optimized) emptyMap() else mapOf("getCurrentStateFlow()Lkotlinx/coroutines/flow/StateFlow;" to stateField))
            val repo = "com.android.systemui.statusbar.pipeline.wifi.data.repository.prod.WifiRepositoryImpl"
            loader.define(repo, mapOf(
                "wifiPickerTracker" to "Lcom/android/wifitrackerlib/WifiPickerTracker;",
                "lifecycle" to "Landroidx/lifecycle/LifecycleRegistry;",
                "wifiPickerTrackerInfo" to "Lkotlinx/coroutines/flow/StateFlow;",
                "wifiPickerTrackerFactory" to "Lcom/android/systemui/statusbar/connectivity/WifiPickerTrackerFactory;",
                "wifiManager" to "Landroid/net/wifi/WifiManager;"))
            repository = new(repo); tracker = new("com.android.wifitrackerlib.WifiPickerTracker"); lifecycle = new(lifecycleName)
            put(lifecycle, stateField, states)
            put(repository, "lifecycle", lifecycle); put(repository, "wifiPickerTrackerInfo", info)
            put(repository, "wifiPickerTrackerFactory", new("com.android.systemui.statusbar.connectivity.WifiPickerTrackerFactory"))
            put(repository, "wifiManager", new("android.net.wifi.WifiManager"))
            startup = QuickSettingsWifiTrackerStartup(SystemBarMembers(loader), calls, queue)
        }
        private fun new(name: String): Any = loader.loadClass(name).getConstructor().newInstance()
        fun put(target: Any, name: String, value: Any?) { target.javaClass.getField(name).set(target, value) }
        fun capture() = queue.onMain { startup.capture(repository) { check(queue.main); check(ownerValid) } }
        fun pending() = requireNotNull(capture())
        fun ready() { put(repository, "wifiPickerTracker", tracker) }
        fun clean() {
            assertEquals(0, leases); assertTrue(calls.idle); assertTrue(queue.tasks.isEmpty())
            assertEquals(0, info.subscriptionCount.value); assertEquals(0, states.subscriptionCount.value)
        }
    }
    @Test fun alreadyCreatedTrackerDoesNotSubscribeOrAcquireAnotherOwner() {
        val w = World(); w.ready(); assertNull(w.capture()); w.clean()
    }
    @Test fun lifecycleEventCompletesStartupEvenWhenWifiInfoRemainsEqual() {
        for (optimized in listOf(false, true)) {
            val w = World(optimized); val pending = w.pending(); val call = pending.start()
            w.queue.drain(); assertFalse(call.result.isDone)
            assertEquals(1, w.info.subscriptionCount.value); assertEquals(1, w.states.subscriptionCount.value)
            w.ready(); w.states.value = "STARTED"; w.queue.drain()
            call.result.get(); w.queue.onMain { pending.validateReady() }; w.clean()
            assertEquals("initial", w.info.value)
        }
    }
    @Test fun infoEventCanCompleteWhenLifecycleIsAlreadyStarted() {
        val w = World(); w.states.value = "STARTED"
        val pending = w.pending(); val call = pending.start(); w.queue.drain(); assertFalse(call.result.isDone)
        w.ready(); w.info.value = "published"; w.queue.drain()
        call.result.get(); w.queue.onMain { pending.validateReady() }; w.clean()
    }
    @Test fun readinessBeforeSubscriptionUsesCurrentTrackerWithoutWaitingForAnotherChange() {
        val w = World(); val pending = w.pending(); w.ready()
        val call = pending.start(); w.queue.drain(); call.result.get(); w.clean()
    }
    @Test fun sourceReplacementAndOwnerChangeRejectPendingStartup() {
        for (change in 0..5) {
            val w = World(); val pending = w.pending(); val call = pending.start(); w.queue.drain()
            w.ready()
            when (change) {
                0 -> w.ownerValid = false
                1 -> w.put(w.repository, "wifiPickerTrackerInfo", MutableStateFlow<Any>("other"))
                2 -> w.put(w.repository, "lifecycle", null)
                3 -> w.put(w.repository, "wifiPickerTrackerFactory", null)
                4 -> w.put(w.repository, "wifiManager", null)
                5 -> w.put(w.lifecycle, w.stateField, MutableStateFlow<Any>("other"))
            }
            w.info.value = "event"; w.queue.drain()
            val failure = assertThrows(ExecutionException::class.java) { call.result.get() }.cause
            assertTrue("change=$change failure=$failure", failure is CapabilityUnavailable || change == 0 && failure is IllegalStateException)
            w.clean()
        }
    }
    @Test fun cancellationAndTimeoutRemoveOnlyOwnedSubscribers() {
        val w = World(); val pending = w.pending()
        val ordinary = w.calls.collect(w.queue, w.info) {}; val call = pending.start(); w.queue.drain()
        assertEquals(2, w.info.subscriptionCount.value)
        call.cancel(); w.queue.drain(); assertTrue(call.result.isCompletedExceptionally)
        assertEquals(1, w.info.subscriptionCount.value); assertEquals(0, w.states.subscriptionCount.value)
        assertFalse(ordinary.result.isDone); ordinary.cancel(); w.queue.drain(); w.clean()
        assertThrows(TimeoutException::class.java) { pending.await(0) }
        w.queue.drain(); w.clean()
    }
    @Test fun finalBoundaryRejectsAWithdrawnTrackerEvenAfterInitializationEvent() {
        val w = World(); val pending = w.pending(); val call = pending.start(); w.queue.drain()
        w.ready(); w.states.value = "STARTED"; w.queue.drain(); call.result.get()
        w.put(w.repository, "wifiPickerTracker", null)
        assertThrows(CapabilityUnavailable::class.java) { w.queue.onMain { pending.validateReady() } }; w.clean()
    }
}
