package com.hewei.hukori.hook

import android.content.Context
import android.os.IBinder
import android.view.View
import com.hewei.hukori.ipc.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.*

/** Production observer removal and Hook ownership; no SystemUI or Hook runtime is started. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class SystemBarUiHostLifecycleTest {
    private fun field(target: Any, name: String) = target.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun get(target: Any, name: String) = field(target, name).get(target)
    private fun call(target: Any, name: String, vararg args: Any?): Any? = target.javaClass.declaredMethods
        .single { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(target, *args)
    private val access = object : SystemBarViewAccess {
        override val qsClass: Class<*>? = null
        override val qsPanel = null
        override val qsScroll = null
        override val quickClass: Class<*>? = null
        override val legacyQuickTiles = null
        override val quickRows = emptyList<java.lang.reflect.Field>()
        override fun id(context: Context, name: String) = 0
    }
    private inner class Fixture : AutoCloseable {
        val host = SystemBarUiHost(RuntimeEnvironment.getApplication(), javaClass.classLoader!!, GenerationGate()) { _, _, _ -> error("no real hooks") }
        val queue = LinkedBlockingQueue<Runnable>()
        val tasks = SystemBarTasks({ queue.add(it) }, { queue.remove(it) })
        @Suppress("UNCHECKED_CAST") val hooks = get(host, "hooks") as MutableList<AutoCloseable>
        @Suppress("UNCHECKED_CAST") val slots = get(host, "slots") as MutableMap<Int, Any>
        init { field(host, "tasks").set(host, tasks); field(host, "hooksReady").setBoolean(host, true) }
        fun slot(display: Int): Any {
            val observer = object : IHukoriSystemBarObserver.Stub() { override fun changed(state: String) {} }
            val type = Class.forName("com.hewei.hukori.hook.SystemBarUiHost\$Slot")
            return type.declaredConstructors.single().apply { isAccessible = true }.newInstance(0, display, 1L,
                SystemBarUiViews(access, display), null, observer, IBinder.DeathRecipient {}).also { slots[display] = it }
        }
        override fun close() { host.close(); assertTrue(host.awaitClosed(2000)) }
    }
    @Test fun lastObserverReleasesHooksButOneRemainingObserverKeepsThem() = Fixture().use { f ->
        val first = f.slot(0); val second = f.slot(1)
        val unhooked = CountDownLatch(1)
        f.hooks += AutoCloseable { unhooked.countDown() }
        call(f.host, "releaseSlot", first)
        assertEquals(1, f.slots.size); assertEquals(1, f.hooks.size)
        assertTrue(f.queue.isEmpty())
        call(f.host, "releaseSlot", second)
        // Last-slot cleanup is posted off main and asks main for a serialized emptiness check.
        requireNotNull(f.queue.poll(2, TimeUnit.SECONDS)).run()
        assertTrue(unhooked.await(2, TimeUnit.SECONDS))
        val reports = get(f.host, "reports") as ThreadPoolExecutor
        reports.submit {}.get(2, TimeUnit.SECONDS)
        assertTrue(f.hooks.isEmpty()); assertFalse(get(f.host, "hooksReady") as Boolean)
    }
    @Test fun failedUnhookRemainsOwnedForExplicitCleanup() = Fixture().use { f ->
        var fail = true
        f.hooks += AutoCloseable { if (fail) error("owned unhook failure") }
        val cleanup = CompletableFuture.runAsync { call(f.host, "releaseUnusedHooks") }
        requireNotNull(f.queue.poll(2, TimeUnit.SECONDS)).run()
        assertThrows(ExecutionException::class.java) { cleanup.get(2, TimeUnit.SECONDS) }
        assertEquals(1, f.hooks.size); assertNotNull(get(f.host, "hookCleanupFailure"))
        fail = false
        val retry = CompletableFuture.runAsync { call(f.host, "releaseUnusedHooks") }
        requireNotNull(f.queue.poll(2, TimeUnit.SECONDS)).run()
        retry.get(2, TimeUnit.SECONDS)
        assertTrue(f.hooks.isEmpty()); assertNull(get(f.host, "hookCleanupFailure"))
    }
    @Test fun preparationBeforeCleanupCheckPreventsUnhook() = Fixture().use { f ->
        var unhooked = false
        f.hooks += AutoCloseable { unhooked = true }
        val cleanup = CompletableFuture.runAsync { call(f.host, "releaseUnusedHooks") }
        val checkEmpty = requireNotNull(f.queue.poll(2, TimeUnit.SECONDS))
        f.slot(0)
        checkEmpty.run(); cleanup.get(2, TimeUnit.SECONDS)
        assertFalse(unhooked); assertEquals(1, f.hooks.size)
    }
}
