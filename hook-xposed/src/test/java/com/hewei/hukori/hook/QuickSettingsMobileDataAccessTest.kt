package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test
import org.objectweb.asm.Opcodes.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class QuickSettingsMobileDataAccessTest {
    private class World(capacity: Int = 16) {
        val loader = QuickSettingsFixtureLoader()
        private val switcherName = "com.android.internal.telephony.data.PhoneSwitcher"
        private val phoneName = "com.android.internal.telephony.Phone"
        private val settingsName = "com.android.internal.telephony.data.DataSettingsManager"
        private fun desc(s: String) = "L${s.replace('.', '/')};"
        val switcher: Any
        val phone: Any
        val settings: Any
        val looper: Any
        var current: Any?
        var phones: Array<*>?
        val leases = AtomicInteger()
        val queued = LinkedBlockingQueue<Runnable>()
        val inQueue = ThreadLocal<Boolean>()
        var post: (Runnable) -> Boolean = { run(it); true }
        var remove: (Runnable) -> Unit = { queued.remove(it) }
        var read: () -> Boolean = { true }
        val reader: QuickSettingsMobileDataAccess
        init {
            loader.define("android.os.Looper", emptyMap())
            loader.define("android.os.Handler", mapOf("looper" to desc("android.os.Looper")),
                getters = mapOf("getLooper()${desc("android.os.Looper")}" to "looper"))
            loader.define(switcherName, mapOf("active" to "I", "mPreferredDataPhoneId" to "I", "mPhoneSubscriptions" to "[I"),
                getters = mapOf("getActiveDataSubId()I" to "active"), superName = "android/os/Handler")
            loader.define(phoneName, mapOf("settings" to desc(settingsName)),
                getters = mapOf("getDataSettingsManager()${desc(settingsName)}" to "settings"), superName = "android/os/Handler")
            loader.define(settingsName, mapOf("mSubId" to "I", "mPhone" to desc(phoneName), "initialized" to "Z",
                "read" to "Lkotlin/jvm/functions/Function0;"), getters = mapOf("isDataInitialized()Z" to "initialized"),
                methods = mapOf("isDataEnabled()Z" to { owner ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "read", "Lkotlin/jvm/functions/Function0;")
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function0", "invoke", "()Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "java/lang/Boolean")
                    visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false); visitInsn(IRETURN)
                }), superName = "android/os/Handler")
            looper = instance("android.os.Looper"); switcher = instance(switcherName)
            phone = instance(phoneName); settings = instance(settingsName)
            for (value in listOf(switcher, phone, settings)) put(value, "looper", looper)
            put(switcher, "active", 5); put(switcher, "mPreferredDataPhoneId", 0)
            put(switcher, "mPhoneSubscriptions", intArrayOf(5)); put(phone, "settings", settings)
            put(settings, "mSubId", 5); put(settings, "mPhone", phone); put(settings, "initialized", true)
            put(settings, "read", { assertEquals(true, inQueue.get()); read() })
            current = switcher; phones = arrayOf(phone)
            reader = QuickSettingsMobileDataAccess(SystemBarMembers(loader), {
                assertNotEquals(true, inQueue.get()); current
            }, {
                assertNotEquals(true, inQueue.get()); phones
            }, { leases.incrementAndGet(); AutoCloseable { leases.decrementAndGet() } }, capacity) { selected ->
                assertSame(switcher, selected); SystemBarTasks({ post(it) }, { remove(it) }, 1)
            }
        }
        fun run(task: Runnable) { inQueue.set(true); try { task.run() } finally { inQueue.remove() } }
        fun instance(name: String) = loader.loadClass(name).getConstructor().newInstance()
        fun put(target: Any, name: String, value: Any?) = target.javaClass.getField(name).set(target, value)
        fun assertReleased() { assertEquals(0, leases.get()); assertTrue(reader.idle) }
    }

    @Test fun readsCommittedOverallStateOnOriginalQueueAndDistinguishesNoSubscription() {
        val w = World()
        for (enabled in listOf(false, true)) {
            var reads = 0; w.read = { reads++; enabled }
            assertEquals(QuickSettingsMobileDataAccess.Snapshot(5, enabled), w.reader.read())
            assertEquals(1, reads); w.assertReleased()
        }
        w.put(w.switcher, "active", -1); w.put(w.phone, "settings", null)
        w.read = { error("No active subscription must not read a manager") }
        assertEquals(QuickSettingsMobileDataAccess.Snapshot(-1, null), w.reader.read()); w.assertReleased()
    }

    @Test fun activeSubscriptionDoesNotRequirePhonesOrInitializedDataSettings() {
        val w = World(); w.phones = null; w.put(w.phone, "settings", null)
        w.read = { error("Active-only read must not query data settings") }
        assertEquals(5, w.reader.readActiveSubscription())
        w.put(w.switcher, "active", -1); assertEquals(-1, w.reader.readActiveSubscription())
        w.put(w.switcher, "active", Int.MAX_VALUE)
        assertThrows(CapabilityUnavailable::class.java) { w.reader.readActiveSubscription() }
        w.assertReleased()
    }

    @Test fun missingOrUninitializedManagerNeverBecomesDataDisabled() {
        val w = World(); w.read = { error("No initialized value may be read") }
        w.put(w.settings, "initialized", false)
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read() }
        w.put(w.settings, "initialized", true); w.put(w.phone, "settings", null)
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read() }
        w.put(w.phone, "settings", w.settings); w.phones = arrayOfNulls<Any>(1)
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read() }
        w.phones = null; assertThrows(CapabilityUnavailable::class.java) { w.reader.read() }
        w.current = null; assertThrows(CapabilityUnavailable::class.java) { w.reader.read() }; w.assertReleased()
    }

    @Test fun rejectsWrongSubscriptionMappingOwnerAndThread() {
        val w = World(); w.read = { error("Mismatched source must not be read") }
        for (sub in listOf(-2, Int.MAX_VALUE, 6)) {
            w.put(w.switcher, "active", sub)
            assertThrows(CapabilityUnavailable::class.java) { w.reader.read() }
        }
        w.put(w.switcher, "active", 5); w.put(w.switcher, "mPhoneSubscriptions", intArrayOf(5, 5))
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read() }
        w.put(w.switcher, "mPhoneSubscriptions", IntArray(65) { 5 })
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read() }
        w.put(w.switcher, "mPhoneSubscriptions", intArrayOf(5)); w.put(w.switcher, "mPreferredDataPhoneId", 1)
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read() }
        w.put(w.switcher, "mPreferredDataPhoneId", 0); w.put(w.settings, "mSubId", 6)
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read() }
        w.put(w.settings, "mSubId", 5); w.put(w.settings, "mPhone", null)
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read() }
        w.put(w.settings, "mPhone", w.phone); w.put(w.settings, "looper", w.instance("android.os.Looper"))
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read() }
        w.put(w.settings, "looper", w.looper); w.put(w.phone, "looper", w.instance("android.os.Looper"))
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read() }; w.assertReleased()
    }

    @Test fun sourceChangesAndOriginalErrorsCannotPublish() {
        val w = World(); val original = IllegalStateException("original read failed")
        w.read = { throw original }
        assertSame(original, assertThrows(IllegalStateException::class.java) { w.reader.read() })
        w.read = { w.put(w.settings, "mSubId", 6); true }
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read() }; w.put(w.settings, "mSubId", 5)
        w.read = { w.current = Any(); true }
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read() }; w.current = w.switcher
        w.read = { w.phones = arrayOf(w.phone); true }
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read() }; w.assertReleased()
    }

    @Test fun originalQueueOrderingObservesCompletedSubscriptionTransition() {
        val w = World(); w.put(w.settings, "initialized", false)
        w.post = { task ->
            w.put(w.switcher, "active", 8); w.put(w.switcher, "mPhoneSubscriptions", intArrayOf(8))
            w.put(w.settings, "mSubId", 8); w.put(w.settings, "initialized", true); w.run(task); true
        }
        assertEquals(QuickSettingsMobileDataAccess.Snapshot(8, true), w.reader.read()); w.assertReleased()
    }

    @Test fun rejectedQueueAndPendingCancellationReleaseOnlyTheirOwnWork() {
        val w = World(); w.post = { false }
        assertThrows(RejectedExecutionException::class.java) { w.reader.read() }; w.assertReleased()
        w.post = { w.queued.add(it); true }
        assertThrows(TimeoutException::class.java) { w.reader.read(0) }
        assertTrue(w.queued.isEmpty()); w.assertReleased()
    }

    @Test fun failedRemovalKeepsLeaseAndCapacityUntilCancelledCallbackExits() {
        val w = World(1); w.post = { w.queued.add(it); true }; w.remove = { error("remove failed") }
        val failure = assertThrows(TimeoutException::class.java) { w.reader.read(0) }
        assertEquals("remove failed", failure.suppressed.single().message)
        assertEquals(1, w.leases.get()); assertFalse(w.reader.idle)
        assertThrows(RejectedExecutionException::class.java) { w.reader.read(0) }
        assertEquals(1, w.queued.size); assertEquals(1, w.leases.get())
        w.run(w.queued.remove()); w.assertReleased()
    }

    @Test fun timeoutCannotRetireOwnerWhilePlatformGetterIsStillRunning() {
        val w = World(); val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1); val finish = CountDownLatch(1); val exited = CountDownLatch(1)
        w.read = { entered.countDown(); check(finish.await(5, TimeUnit.SECONDS)); false }
        w.post = { task -> executor.execute { try { w.run(task) } finally { exited.countDown() } }; check(entered.await(5, TimeUnit.SECONDS)); true }
        try {
            assertThrows(TimeoutException::class.java) { w.reader.read(0) }
            assertEquals(1, w.leases.get()); assertFalse(w.reader.idle)
            finish.countDown(); assertTrue(exited.await(5, TimeUnit.SECONDS)); w.assertReleased()
        } finally { finish.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)) }
    }
}
