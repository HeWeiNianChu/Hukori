package com.hewei.hukori.hook

import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.service.notification.StatusBarNotification
import com.hewei.hukori.ipc.IHukoriPanelHost
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import io.github.libxposed.api.XposedInterface
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.concurrent.*

/** Runs the production hook callbacks and reconciliation on separate owned NMS/control queues.
 * Native helpers are controlled fixtures; this verifies ordering/ownership, not a ROM or Binder UI.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class NotificationHideServiceTest {
    private class Store : NotificationHidePersistence {
        var rules = emptyList<NotificationHideRule>()
        override fun load(user: Int) = rules.filter { it.user == user }
        override fun replace(user: Int, rules: List<NotificationHideRule>) { this.rules = this.rules.filterNot { it.user == user } + rules }
    }
    private class Host : IHukoriPanelHost.Stub() {
        override fun readTile(userId: Int, tileSpec: String): Int = error("not a tile test")
        override fun clickTile(userId: Int, tileSpec: String): Unit = error("not a tile test")
        val prepared = ConcurrentHashMap<String, Pair<String, Long>>()
        var failPreparation = false
        override fun read(userId: Int): String = error("not a panel test")
        override fun control(userId: Int, provider: String, session: Long): String = error("not a panel test")
        override fun prepareReplay(userId: Int, key: String, postTime: Long, token: String) {
            check(!failPreparation) { "visual suppression unavailable" }
            prepared[token] = key to postTime
        }
        override fun cancelReplay(token: String) { prepared.remove(token) }
    }
    private data class Record(val value: StatusBarNotification)
    private data class Delivery(val info: Any, val value: StatusBarNotification)
    private class Access : NotificationHideAccess {
        override val lock = Any()
        override val listeners: Any get() = this
        override val handler = Handler(Looper.getMainLooper())
        override var supportsSilence = true
        val ui = Any()
        val other = Any()
        val active = LinkedHashMap<String, Record>()
        val deliveries = CopyOnWriteArrayList<Delivery>()
        val removals = CopyOnWriteArrayList<Delivery>()
        val grants = CopyOnWriteArrayList<Any>()
        val installed = ConcurrentHashMap<Method, XposedInterface.Hooker>()
        val preparing = ThreadLocal<Record>()
        var beforeDeliver: (() -> Unit)? = null
        var beforeVisible: ((Any) -> Unit)? = null
        var closed = false
        var failClose = false
        var sanitized = 0
        override val hooks = mapOf("visible" to "isVisibleToListener", "services" to "getServices", "trim" to "trim",
            "posted" to "notifyPosted", "removeRecord" to "removeRecord", "listenerAdded" to "listenerAdded", "mute" to "mute")
            .mapValues { (_, name) -> javaClass.declaredMethods.single { it.name == name } }
        @Suppress("UNCHECKED_CAST")
        private fun <T> call(id: String, args: List<Any?>, original: () -> T): T {
            val method = hooks.getValue(id)
            val callback = installed[method] ?: return original()
            val chain = object : XposedInterface.Chain {
                override fun getExecutable(): Executable = method
                override fun getThisObject(): Any = this@Access
                override fun getArgs(): List<Any?> = args
                override fun getArg(index: Int): Any? = args[index]
                override fun proceed(): Any? = original()
                override fun proceed(args: Array<out Any?>): Any? = error("native arguments changed")
                override fun proceedWith(receiver: Any): Any? = error("native receiver changed")
                override fun proceedWith(receiver: Any, args: Array<out Any?>): Any? = error("native receiver changed")
            }
            return callback.intercept(chain) as T
        }
        fun getServices(): List<Any> = call("services", emptyList()) { listOf(ui, other) }
        fun isVisibleToListener(sbn: StatusBarNotification, info: Any): Boolean = call("visible", listOf(sbn, info)) { beforeVisible?.invoke(info); true }
        fun trim(info: Any): StatusBarNotification = call("trim", listOf(info)) { requireNotNull(preparing.get()).value }
        fun mute(record: Record): Boolean = call("mute", listOf(record)) { false }
        fun notifyPosted(info: Any, sbn: StatusBarNotification, ranking: Any?): Any? = call("posted", listOf(info, sbn, ranking)) {
            check(!Thread.holdsLock(lock)) { "outbound post held NMS lock" }
            deliveries += Delivery(info, sbn); null
        }
        fun removeRecord(record: Record): Boolean = synchronized(lock) {
            call("removeRecord", listOf(record)) { active.remove(record.value.key, record) }
        }
        fun listenerAdded(info: Any): Any? = call("listenerAdded", listOf(info)) { null }
        override fun ranking(info: Any): Any { check(Thread.holdsLock(lock)); return info }
        override fun remove(info: Any, sbn: StatusBarNotification, ranking: Any?) {
            check(!Thread.holdsLock(lock)) { "outbound remove held NMS lock" }
            assertSame(info, ranking); removals += Delivery(info, sbn)
        }
        override fun prepare(record: Any): List<Runnable> {
            check(Thread.holdsLock(lock)); preparing.set(record as Record)
            return try {
                getServices().filter { isVisibleToListener(record.value, it) }.map { info ->
                    grants += info
                    val payload = trim(info)
                    Runnable { beforeDeliver?.also { beforeDeliver = null }?.invoke(); notifyPosted(info, payload, info) }
                }
            } finally { preparing.remove() }
        }
        override fun lightClone(sbn: StatusBarNotification): StatusBarNotification = sbn.clone()
        override fun sanitizeBubble(sbn: StatusBarNotification) { sanitized++ }
        override fun records(): Map<*, *> { check(Thread.holdsLock(lock)); return active }
        override fun sbn(value: Any): StatusBarNotification = (value as Record).value
        override fun systemUi(info: Any) = info === ui
        override fun targets(): List<Any> = getServices().filter(::systemUi)
        override fun close() { check(!failClose) { "fixture binding close failed" }; closed = true }
    }
    private class World : AutoCloseable {
        val app = RuntimeEnvironment.getApplication()
        val store = Store()
        val access = Access()
        val host = Host()
        val link = NotificationPanelConnection {}
        private val lane = Executors.newSingleThreadExecutor { Thread(it, "HukoriHideTest-control") }
        private val nms = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, LinkedBlockingQueue(), { Thread(it, "HukoriHideTest-nms") })
        var failInstallAt: String? = null
        var failUnhookAt: String? = null
        var bindings = 0
        var bindingFailure: ControlBindingFailure? = null
        val service = NotificationHideService(app, app.classLoader, store, "fixture-boot", { 0 }, link,
            { lane.execute(it) }, { method, id, callback ->
                check(id != failInstallAt) { "fixture install failed" }
                access.installed[method] = callback
                AutoCloseable { check(id != failUnhookAt) { "fixture unhook failed" }; access.installed.remove(method, callback) }
            }, { bindingFailure?.let { throw it }; bindings++; access.closed = false; access }, { SystemBarTasks({ nms.execute(it); true }, { nms.remove(it); Unit }, 2048) })
        init { link.attach(host) }
        fun notification(title: String = "match", id: Int = 1, time: Long = 1): Record {
            val notification = Notification.Builder(app, "fixture").setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(title).build()
            notification.fullScreenIntent = PendingIntent.getActivity(app, id, Intent("com.hewei.hukori.fixture"), PendingIntent.FLAG_IMMUTABLE)
            return Record(StatusBarNotification("test.app", "test.app", id, null, 10001, 42, 0, notification,
                UserHandle.getUserHandleForUid(10001), time)).also { synchronized(access.lock) { access.active[it.value.key] = it } }
        }
        fun run(plan: SystemControlPlan): Map<*, *> = lane.submit<Any> { service.update(0, plan, RunToken()) }.get(10, TimeUnit.SECONDS) as Map<*, *>
        fun resume() = lane.submit { service.resume(0) }.get(10, TimeUnit.SECONDS)
        fun closeService() = lane.submit { service.close() }.get(10, TimeUnit.SECONDS)
        fun drain() { nms.submit {}.get(5, TimeUnit.SECONDS); lane.submit {}.get(5, TimeUnit.SECONDS); nms.submit {}.get(5, TimeUnit.SECONDS) }
        override fun close() {
            try { drain(); lane.submit { service.close() }.get(10, TimeUnit.SECONDS); assertTrue(service.awaitClosed(1000)); link.close() }
            finally { lane.shutdown(); nms.shutdown(); assertTrue(lane.awaitTermination(5, TimeUnit.SECONDS)); assertTrue(nms.awaitTermination(5, TimeUnit.SECONDS)) }
            assertTrue(access.installed.isEmpty())
        }
    }
    private fun hide(id: String = "rule", silence: Boolean = false) = NotificationHiding.parse(ScriptNode(provider = NotificationHiding.HIDE,
        configuration = mapOf("hideId" to JsonPrimitive(id), "title" to JsonPrimitive("match"),
            "alerting" to JsonPrimitive(if (silence) "SILENCE" else "KEEP"))), false)
    private fun restore(id: String = "rule") = NotificationHiding.parse(ScriptNode(provider = NotificationHiding.RESTORE,
        configuration = mapOf("hideId" to JsonPrimitive(id))), false)

    @Test fun hidesOnlySystemUiAndRestoresLatestStillActiveContentWithoutMutatingNms() = World().use { w ->
        val first = w.notification()
        assertEquals("SUBMITTED", w.run(hide())["status"]); w.drain()
        assertSame(first, w.access.active[first.value.key])
        assertTrue(w.access.removals.all { it.info === w.access.ui })
        assertTrue(w.access.isVisibleToListener(first.value, w.access.other))
        val latest = w.notification("updated after matching", time = 2)
        assertFalse(w.access.isVisibleToListener(latest.value, w.access.ui)); w.drain()
        assertFalse("active matching identity must prevent state-losing hot reload", w.service.idle)
        assertEquals("SUBMITTED", w.run(restore())["status"]); w.drain()
        val restored = w.access.deliveries.single()
        assertSame(w.access.ui, restored.info)
        assertEquals("updated after matching", restored.value.notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(2L, restored.value.postTime)
        assertNull(restored.value.notification.fullScreenIntent)
        assertNotNull(latest.value.notification.fullScreenIntent)
        assertFalse(latest.value.notification.extras.containsKey(NotificationPanelHost.REPLAY_EXTRA))
        val marker = restored.value.notification.extras.getString(NotificationPanelHost.REPLAY_EXTRA)
        assertEquals(restored.value.key to 2L, w.host.prepared[marker])
        assertEquals(listOf(w.access.ui), w.access.grants)
        assertEquals(1, w.access.sanitized)
        assertSame(latest, w.access.active[latest.value.key])
        assertTrue(w.service.idle)
    }
    @Test fun overlappingOwnersAndSilenceRemainUntilTheirOwnRestore() = World().use { w ->
        val first = w.notification(); w.run(hide("keep")); w.run(hide("silent", true))
        assertTrue(w.access.mute(first))
        w.run(restore("keep")); w.drain()
        assertTrue(w.access.deliveries.isEmpty()); assertTrue(w.access.mute(first))
        w.run(restore("silent")); w.drain()
        assertEquals(1, w.access.deliveries.size); assertFalse(w.access.mute(first))
    }
    @Test fun cancellationEndsIdentityAndNeverResurrectsTheOldRecord() = World().use { w ->
        val first = w.notification(); w.run(hide())
        assertTrue(w.access.removeRecord(first))
        val next = w.notification("different content", time = 3)
        assertTrue(w.access.isVisibleToListener(next.value, w.access.ui))
        w.run(restore()); w.drain()
        assertTrue(w.access.deliveries.isEmpty()); assertSame(next, w.access.active[next.value.key])
        assertTrue(w.service.idle)
    }
    @Test fun cancellationBetweenReplayPreparationAndDeliveryDropsReplayAndReleasesItsToken() = World().use { w ->
        val first = w.notification(); w.run(hide())
        w.access.beforeDeliver = { assertTrue(w.access.removeRecord(first)) }
        w.run(restore()); w.drain()
        assertTrue(w.access.deliveries.isEmpty()); assertTrue(w.access.active.isEmpty()); assertTrue(w.host.prepared.isEmpty())
    }
    @Test fun newerNativePostWinsOverPreparedRestoreAndGetsNoReplayMarker() = World().use { w ->
        w.notification(); w.run(hide())
        w.access.beforeDeliver = {
            val next = w.notification("latest native", time = 8)
            w.access.notifyPosted(w.access.ui, next.value, null)
        }
        w.run(restore()); w.drain()
        val only = w.access.deliveries.single().value
        assertEquals(8L, only.postTime); assertFalse(only.notification.extras.containsKey(NotificationPanelHost.REPLAY_EXTRA))
        assertTrue(w.host.prepared.isEmpty())
        assertTrue(w.service.idle)
    }
    @Test fun unavailableReplayProtectionOrSilenceNeverCommitsARule() = World().use { w ->
        w.host.failPreparation = true
        assertThrows(ExecutionException::class.java) { w.run(hide()) }
        assertTrue(w.store.rules.isEmpty()); assertTrue(w.access.deliveries.isEmpty())
        w.host.failPreparation = false; w.access.supportsSilence = false
        assertThrows(ExecutionException::class.java) { w.run(hide(silence = true)) }
        assertTrue(w.store.rules.isEmpty())
    }
    @Test fun partialHookInstallationIsRolledBackAndCanBePreparedAgain() = World().use { w ->
        w.failInstallAt = "hukori.notification.hide.trim"
        assertThrows(ExecutionException::class.java) { w.run(hide()) }
        assertTrue(w.store.rules.isEmpty()); assertTrue(w.access.installed.isEmpty())
        w.failInstallAt = null; w.notification()
        assertEquals("SUBMITTED", w.run(hide())["status"])
        w.run(restore()); w.drain()
        assertEquals(1, w.access.deliveries.size)
    }
    @Test fun lastRuleReleasesBindingAndHooksButDeliveredReplayProtectionBelongsToSystemUi() = World().use { w ->
        w.notification(); w.run(hide()); w.drain()
        assertEquals(1, w.bindings); assertFalse(w.access.closed)
        w.run(restore()); w.drain()
        assertTrue(w.access.installed.isEmpty()); assertTrue(w.access.closed)
        assertEquals(1, w.host.prepared.size) // SystemUI retains this until native update/removal.
        w.run(hide()); w.drain()
        assertEquals(2, w.bindings); assertFalse(w.access.closed); assertFalse(w.access.installed.isEmpty())
    }
    @Test fun inFlightCallbackRetainsBindingUntilItsActualExit() = World().use { w ->
        val record = w.notification(); w.run(hide()); w.drain()
        val entered = CountDownLatch(1); val finish = CountDownLatch(1)
        w.access.beforeVisible = { info -> if (info === w.access.other) {
            entered.countDown(); check(finish.await(10, TimeUnit.SECONDS))
        } }
        val worker = Executors.newSingleThreadExecutor()
        try {
            val callback = worker.submit<Boolean> { w.access.isVisibleToListener(record.value, w.access.other) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            w.run(restore()); w.drain()
            assertFalse(w.access.closed); assertFalse(w.access.installed.isEmpty()); assertFalse(w.service.idle)
            finish.countDown(); assertTrue(callback.get(5, TimeUnit.SECONDS)); w.drain()
            assertTrue(w.access.closed); assertTrue(w.access.installed.isEmpty()); assertTrue(w.service.idle)
        } finally { finish.countDown(); worker.shutdown(); assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS)) }
    }
    @Test fun unhookFailureRetainsBindingAndExplicitNextOperationCanRecover() = World().use { w ->
        w.notification(); w.run(hide()); w.drain()
        w.failUnhookAt = "hukori.notification.hide.visible"
        w.run(restore()); w.drain()
        assertFalse(w.access.closed); assertEquals(1, w.access.installed.size)
        assertTrue(w.service.list(0).failure!!.contains("释放"))
        w.failUnhookAt = null
        w.run(hide()); w.drain()
        assertEquals(2, w.bindings); assertFalse(w.access.closed)
        w.run(restore()); w.drain(); assertTrue(w.access.closed); assertTrue(w.access.installed.isEmpty())
    }

    @Test fun persistedRulesRecoverAfterPartialInstallationAndFailedRollback() = World().use { w ->
        w.store.rules = listOf(NotificationHideRule("rule", 0, "saved-node", true, "prior-boot",
            hide().values.filterKeys { it in NotificationHiding.filterKeys || it.endsWith("Mode") || it.endsWith("Combination") },
            revision = "saved-generation"))
        w.notification()
        w.failInstallAt = "hukori.notification.hide.trim"
        w.failUnhookAt = "hukori.notification.hide.visible"
        try {
            assertThrows(ExecutionException::class.java) { w.resume() }
            assertEquals(1, w.access.installed.size)
            assertEquals(1, w.store.rules.size)
            assertFalse(w.access.closed)
            w.failInstallAt = null; w.failUnhookAt = null
            w.resume(); w.drain()
            assertEquals(w.access.hooks.size, w.access.installed.size)
            assertTrue(w.access.removals.isNotEmpty())
            w.run(restore()); w.drain()
            assertEquals(1, w.access.deliveries.size)
        } finally { w.failInstallAt = null; w.failUnhookAt = null }
    }

    @Test fun failedBindingCloseDoesNotReuseItsClosedTaskQueueOnNextHide() = World().use { w ->
        w.notification(); w.run(hide()); w.drain()
        w.access.failClose = true
        try {
            w.run(restore()); w.drain()
            assertTrue(w.access.installed.isEmpty()); assertFalse(w.access.closed)
            w.access.failClose = false
            val result = w.run(hide()); w.drain()
            assertEquals("SUBMITTED", result["status"])
            assertFalse(w.access.installed.isEmpty()); assertFalse(w.access.closed)
            assertEquals(2, w.bindings)
            w.run(restore()); w.drain()
        } finally { w.access.failClose = false }
    }


    @Test fun failedConstructorRetainsItsResourceUntilExplicitRecovery() = World().use { w ->
        var refuseClose = true
        var released = false
        val retained = AutoCloseable { check(!refuseClose) { "fixture constructor cleanup failed" }; released = true }
        w.bindingFailure = ControlBindingFailure(retained, IllegalStateException("fixture construction failed"))
        try {
            assertThrows(ExecutionException::class.java) { w.run(hide()) }; w.drain()
            assertFalse(w.service.idle)
            w.bindingFailure = null
            assertThrows(ExecutionException::class.java) { w.run(hide()) }; w.drain()
            assertEquals(0, w.bindings); assertFalse(released)
            refuseClose = false
            w.notification(); assertEquals("SUBMITTED", w.run(hide())["status"]); w.drain()
            assertTrue(released); assertEquals(1, w.bindings)
            w.run(restore()); w.drain()
        } finally { refuseClose = false; w.bindingFailure = null }
    }

    @Test fun failedBindingReleaseCannotReportClosedOrIdle() = World().use { w ->
        w.run(hide()); w.drain()
        w.access.failClose = true
        try {
            assertThrows(ExecutionException::class.java) { w.closeService() }
            assertFalse(w.service.awaitClosed(1))
            assertFalse(w.service.idle)
            w.access.failClose = false
            w.closeService()
            assertTrue(w.service.awaitClosed(1000)); assertTrue(w.service.idle)
        } finally { w.access.failClose = false }
    }

}
