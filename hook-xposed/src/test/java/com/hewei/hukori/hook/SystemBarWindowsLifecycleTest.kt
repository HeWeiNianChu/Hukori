package com.hewei.hukori.hook

import android.os.Handler
import android.os.Looper
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.SystemBarRequests
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicLong

/** Real callback/queue/retirement methods with an inert DisplayContent. No WMS is started. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class SystemBarWindowsLifecycleTest {
    private val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
    private fun allocate(type: Class<*>) = unsafe.allocateInstance(type)
    private fun field(target: Any, name: String) = target.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun set(target: Any, name: String, value: Any?) { field(target, name).set(target, value) }
    private fun get(target: Any, name: String) = field(target, name).get(target)
    private fun call(target: Any, name: String, vararg args: Any?): Any? = target.javaClass.declaredMethods
        .single { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(target, *args)
    private inner class Fixture : AutoCloseable {
        val loader = javaClass.classLoader!!
        val windows = allocate(SystemBarWindows::class.java)
        val queue = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        val cleanup = ArrayDeque<() -> Unit>()
        val tasks = SystemBarTasks({ queue += it; true }, { queue.remove(it) })
        val connection = SystemBarUiConnection({}, {})
        val bindings = SystemBarWindowBindings(SystemBarMembers(loader, { it }))
        val slots = HashMap<Int, Any>()
        init {
            set(windows, "b", bindings); set(windows, "lock", Any()); set(windows, "user", { 0 })
            set(windows, "tasks", tasks); set(windows, "ui", connection); set(windows, "slots", slots)
            set(windows, "cleanup", { work: () -> Unit -> cleanup.add(work); Unit })
            set(windows, "requests", SystemBarRequests()); set(windows, "hooks", ArrayList<AutoCloseable>())
            set(windows, "epoch", AtomicLong()); set(windows, "animationOwners", emptyList<Any>())
        }
        fun slot(): Any {
            val display = allocate(Class.forName(SystemBarWindowBindings.DC, true, loader))
            set(display, "mDisplayId", 7)
            val type = Class.forName("com.hewei.hukori.hook.SystemBarWindows\$Slot", true, loader)
            return type.declaredConstructors.single().apply { isAccessible = true }
                .newInstance(0, display, SystemBarUiState(0, 7, 0, 0, false, false, false, false, false, session = 1))
        }
        fun target(slot: Any): Any {
            val target = requireNotNull(call(windows, "hiddenTarget", slot, SystemBar.STATUS))
            @Suppress("UNCHECKED_CAST") val targets = get(slot, "targets") as MutableMap<SystemBar, Any>
            targets[SystemBar.STATUS] = target
            return target
        }
        fun notify(target: Any) { target.javaClass.getMethod("notifyInsetsControlChanged", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(target, 7) }
        override fun close() { tasks.close(); connection.close(); assertTrue(connection.awaitClosed(1000)) }
    }
    @Test fun replacedDisplayAndRetiringSlotRejectOldControlCallbacks() = Fixture().use { f ->
        val old = f.slot(); f.slots[7] = old; val target = f.target(old)
        f.notify(target)
        assertEquals(1, f.queue.size)
        val replacement = f.slot(); f.slots[7] = replacement
        f.queue.remove().run()
        assertTrue(f.tasks.idle)
        assertNull(get(replacement, "failure"))
        f.notify(target)
        assertTrue(f.queue.isEmpty())
        f.slots[7] = old; set(old, "retiring", true)
        f.notify(target)
        assertTrue(f.queue.isEmpty())
    }
    @Test fun replacedTargetAndClosingModuleDoNotConsumeQueuedLeashes() = Fixture().use { f ->
        val slot = f.slot(); f.slots[7] = slot; val old = f.target(slot)
        f.notify(old)
        f.target(slot)
        f.queue.remove().run()
        assertNull(get(slot, "failure"))
        f.notify(old)
        assertTrue(f.queue.isEmpty())
        val latest = f.target(slot)
        f.notify(latest); set(f.windows, "closing", true)
        f.queue.remove().run()
        f.notify(latest)
        assertTrue(f.queue.isEmpty() && f.tasks.idle)
    }
    @Test fun cancelledBeforeSubmissionRetiresPreparedNativeControllerAndHooks() = Fixture().use { f ->
        val slot = f.slot(); f.slots[7] = slot; f.target(slot); set(slot, "uses", 1)
        val handler = Handler(Looper.getMainLooper())
        val hostType = Class.forName("android.view.InsetsController\$Host", true, f.loader)
        val host = java.lang.reflect.Proxy.newProxyInstance(f.loader, arrayOf(hostType)) { _, method, _ ->
            when (method.name) { "getHandler" -> handler; "getRootViewTitle" -> "HukoriRetirementTest"
                else -> when (method.returnType) { Int::class.javaPrimitiveType -> 0; Boolean::class.javaPrimitiveType -> false; else -> null } }
        }
        val engine = Class.forName("android.view.InsetsController", true, f.loader).getConstructor(hostType).newInstance(host)
        val native = SystemBarNativeTarget.Instance(Any(), engine)
        set(slot, "nativeTarget", native)
        var unhooked = false
        @Suppress("UNCHECKED_CAST") (get(f.windows, "hooks") as MutableList<AutoCloseable>) += AutoCloseable { unhooked = true }
        call(f.windows, "releaseUse", slot)
        assertEquals(1, f.cleanup.size)
        val work = f.cleanup.removeFirst()
        val retire = CompletableFuture.runAsync { work() }
        // Blocking queue notification witnesses the real BARS -> WMS post, without polling.
        requireNotNull(f.queue.poll(3, java.util.concurrent.TimeUnit.SECONDS)).run()
        shadowOf(Looper.getMainLooper()).idle()
        retire.get(3, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue(native.closing && native.retirement!!.isDone)
        assertTrue(f.slots.isEmpty() && unhooked)
        assertNull(get(slot, "nativeTarget"))
    }
    @Test fun timedOutReadRetainsItsUseUntilTheRealResultArrives() = Fixture().use { f ->
        val slot = f.slot(); f.slots[7] = slot; set(slot, "uses", 1)
        val result = CompletableFuture<Any>()
        call(f.windows, "releaseAfter", slot, result)
        assertThrows(java.util.concurrent.TimeoutException::class.java) {
            result.get(1, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        assertEquals(1, get(slot, "uses"))
        assertTrue(f.cleanup.isEmpty())
        result.completeExceptionally(IllegalStateException("owned read failure"))
        assertEquals(0, get(slot, "uses"))
        assertEquals(1, f.cleanup.size)
    }
    @Test fun removedDisplayDropsOnlyItsRequestsAndDoesNotCallDetachedWindows() = Fixture().use { f ->
        val slot = f.slot(); f.slots[7] = slot
        val requests = get(f.windows, "requests") as SystemBarRequests
        requests.put(0, 7, SystemBar.STATUS, SystemBarMode.HIDE, SystemBarSpec())
        requests.put(0, 8, SystemBar.NAVIGATION, SystemBarMode.SHOW, SystemBarSpec())
        @Suppress("UNCHECKED_CAST") val originals = get(slot, "originalWindows") as MutableMap<Any, Boolean>
        originals[Any()] = true // Would fail any WindowState call: already detached, Java ownership only.
        var restored = false
        (get(slot, "restorations") as SystemBarRestorations).remember { restored = true }
        call(f.windows, "removedDisplay", slot)
        assertTrue(restored && originals.isEmpty())
        assertNull(requests.get(0, 7, SystemBar.STATUS))
        assertNotNull(requests.get(0, 8, SystemBar.NAVIGATION))
        f.cleanup.removeFirst()()
        assertTrue(f.slots.isEmpty() && f.tasks.idle)
    }
}
