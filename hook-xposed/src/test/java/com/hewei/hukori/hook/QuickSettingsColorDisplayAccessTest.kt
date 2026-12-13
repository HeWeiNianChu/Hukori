package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test
import org.objectweb.asm.Opcodes.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class QuickSettingsColorDisplayAccessTest {
    private class World(capacity: Int = 16) {
        val loader = QuickSettingsFixtureLoader()
        private val name = "com.android.server.display.color.ColorDisplayService"
        private val tint = "com.android.server.display.color.TintController"
        private fun desc(s: String) = "L${s.replace('.', '/')};"
        val service: Any
        val binder: Any
        val night: Any
        val reduced: Any
        var current: Any? = null
        var expected = 10
        val leases = AtomicInteger()
        val queued = LinkedBlockingQueue<Runnable>()
        val inQueue = ThreadLocal<Boolean>()
        var post: (Runnable) -> Boolean = { run(it); true }
        var remove: (Runnable) -> Unit = { queued.remove(it) }
        var lookup: () -> Any? = { current }
        var read: (Any) -> Boolean = { it === night }
        val reader: QuickSettingsColorDisplayAccess
        init {
            loader.define("android.os.Handler", emptyMap())
            loader.define("android.database.ContentObserver", emptyMap())
            loader.define(tint, mapOf("unset" to "Z", "read" to "Lkotlin/jvm/functions/Function0;"),
                getters = mapOf("isActivatedStateNotSet()Z" to "unset"),
                methods = mapOf("isActivated()Z" to { owner ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "read", "Lkotlin/jvm/functions/Function0;")
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function0", "invoke", "()Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "java/lang/Boolean"); visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false); visitInsn(IRETURN)
                }))
            loader.define("$name\$NightDisplayTintController", emptyMap(), superName = tint.replace('.', '/'))
            loader.define("com.android.server.display.color.ReduceBrightColorsTintController", emptyMap(), superName = tint.replace('.', '/'))
            loader.define(name, mapOf("mHandler" to desc("android.os.Handler"), "mCurrentUser" to "I", "mBootCompleted" to "Z",
                "mUserSetupObserver" to desc("android.database.ContentObserver"), "mNightDisplayTintController" to desc("$name\$NightDisplayTintController"),
                "mReduceBrightColorsTintController" to desc("com.android.server.display.color.ReduceBrightColorsTintController")))
            loader.define("$name\$BinderService", mapOf("this\$0" to desc(name)))
            service = instance(name); binder = instance("$name\$BinderService"); put(binder, "this\$0", service); current = binder
            put(service, "mHandler", instance("android.os.Handler")); put(service, "mCurrentUser", 10); put(service, "mBootCompleted", true)
            night = instance("$name\$NightDisplayTintController"); reduced = instance("com.android.server.display.color.ReduceBrightColorsTintController")
            put(service, "mNightDisplayTintController", night); put(service, "mReduceBrightColorsTintController", reduced)
            for (controller in listOf(night, reduced)) put(controller, "read", {
                assertEquals(true, inQueue.get()); read(controller)
            })
            reader = QuickSettingsColorDisplayAccess(SystemBarMembers(loader), {
                assertNotEquals(true, inQueue.get()); lookup()
            }, { user -> assertNotEquals(true, inQueue.get()); check(user == expected) { "wrong active user" } }, {
                leases.incrementAndGet(); AutoCloseable { leases.decrementAndGet() }
            }, capacity) { selected ->
                assertSame(service.javaClass.getField("mHandler").get(service), selected)
                SystemBarTasks({ post(it) }, { remove(it) }, 1)
            }
        }
        fun run(task: Runnable) { inQueue.set(true); try { task.run() } finally { inQueue.remove() } }
        fun instance(name: String) = loader.loadClass(name).getConstructor().newInstance()
        fun put(target: Any, name: String, value: Any?) = target.javaClass.getField(name).set(target, value)
        fun assertReleased() { assertEquals(0, leases.get()); assertTrue(reader.idle) }
    }
    @Test fun readsSelectedInitializedControllerOnlyOnOriginalQueueAndPreservesFalse() {
        val w = World()
        for (user in listOf(0, 10)) for (reduce in listOf(false, true)) for (enabled in listOf(false, true)) {
            w.expected = user; w.put(w.service, "mCurrentUser", user)
            var reads = 0
            w.read = { assertSame(if (reduce) w.reduced else w.night, it); reads++; enabled }
            assertEquals(enabled, w.reader.read(user, reduce)); assertEquals(1, reads); w.assertReleased()
        }
    }
    @Test fun switchingBootSetupAndUninitializedStatesNeverBecomeInactive() {
        val w = World(); w.read = { error("incomplete source must not read activation") }
        w.put(w.service, "mCurrentUser", 11)
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read(10, false) }
        w.put(w.service, "mCurrentUser", 10); w.put(w.service, "mBootCompleted", false)
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read(10, false) }
        w.put(w.service, "mBootCompleted", true); w.put(w.service, "mUserSetupObserver", w.instance("android.database.ContentObserver"))
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read(10, false) }
        w.put(w.service, "mUserSetupObserver", null); w.put(w.night, "unset", true)
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read(10, false) }; w.assertReleased()
    }
    @Test fun queueOrderingSeesCompletedUserSetupInsteadOfEarlyTrackerUpdate() {
        val w = World(); w.put(w.service, "mCurrentUser", 0)
        w.post = { w.put(w.service, "mCurrentUser", 10); w.run(it); true }
        assertTrue(w.reader.read(10, false)); w.assertReleased()
        w.post = { w.put(w.service, "mCurrentUser", 11); w.run(it); true }
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read(10, false) }; w.assertReleased()
    }
    @Test fun changedServiceControllerOrUserAndOriginalFailureCannotPublish() {
        val w = World(); val failure = IllegalArgumentException("original activation failed")
        w.read = { throw failure }; assertSame(failure, assertThrows(IllegalArgumentException::class.java) { w.reader.read(10, false) })
        w.read = { w.current = Any(); true }; assertThrows(CapabilityUnavailable::class.java) { w.reader.read(10, false) }
        w.current = w.binder; w.read = { w.put(w.service, "mNightDisplayTintController", null); true }
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read(10, false) }
        w.put(w.service, "mNightDisplayTintController", w.night); w.read = { w.expected = 11; true }
        assertThrows(IllegalStateException::class.java) { w.reader.read(10, false) }; w.assertReleased()
    }
    @Test fun queuedTimeoutRemovesExactlyItsWorkAndRejectedPostReleases() {
        val w = World(); w.post = { w.queued.add(it); true }
        assertThrows(TimeoutException::class.java) { w.reader.read(10, false, 0) }
        assertTrue(w.queued.isEmpty()); w.assertReleased()
        w.post = { false }; assertThrows(RejectedExecutionException::class.java) { w.reader.read(10, false) }; w.assertReleased()
    }
    @Test fun failedRemovalKeepsLeaseAndCapacityUntilActualCancelledCallbackExits() {
        val w = World(2); w.post = { w.queued.add(it); true }; w.remove = { error("remove failed") }
        repeat(2) {
            val failure = assertThrows(TimeoutException::class.java) { w.reader.read(10, false, 0) }
            assertEquals("remove failed", failure.suppressed.single().message)
        }
        assertEquals(2, w.leases.get()); assertFalse(w.reader.idle)
        assertThrows(RejectedExecutionException::class.java) { w.reader.read(10, false, 0) }
        assertEquals(2, w.leases.get()); assertEquals(2, w.queued.size)
        repeat(2) { w.run(w.queued.remove()) }; w.assertReleased()
    }
    @Test fun timeoutCannotReleaseGenerationWhileOriginalReadIsStillRunning() {
        val w = World(); val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1); val finish = CountDownLatch(1); val exited = CountDownLatch(1)
        w.read = { entered.countDown(); check(finish.await(5, TimeUnit.SECONDS)); true }
        w.post = { task -> executor.execute { try { w.run(task) } finally { exited.countDown() } }; check(entered.await(5, TimeUnit.SECONDS)); true }
        try {
            assertThrows(TimeoutException::class.java) { w.reader.read(10, false, 0) }
            assertEquals(1, w.leases.get()); assertFalse(w.reader.idle)
            finish.countDown(); assertTrue(exited.await(5, TimeUnit.SECONDS)); w.assertReleased()
        } finally { finish.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)) }
    }
}
