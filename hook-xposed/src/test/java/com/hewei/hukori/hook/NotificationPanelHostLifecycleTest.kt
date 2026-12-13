package com.hewei.hukori.hook

import com.hewei.hukori.ipc.GenerationGate
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Production retirement and token ownership with controlled Hook handles; no system process. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class NotificationPanelHostLifecycleTest {
    private fun field(target: Any, name: String) = target.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun call(target: Any, name: String) = target.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(target)
    private class Fixture : AutoCloseable {
        val queue = LinkedBlockingQueue<Runnable>()
        val tasks = SystemBarTasks({ queue.add(it) }, { queue.remove(it) }, 2)
        val host = NotificationPanelHost(RuntimeEnvironment.getApplication(), javaClass.classLoader!!, GenerationGate(), tasks, networkRead = { error("Network query is outside this fixture") },
            mobileRead = { error("No phone read expected in this host fixture") },
            subscriptionRead = { error("No subscription read expected in this host fixture") },
            colorRead = { error("No color read expected in this host fixture") }, sensorRead = { error("Sensor query is outside this fixture") }) { _, _, _ -> error("no real hooks") }
        override fun close() { host.close(); assertTrue(host.awaitClosed(1000)) }
    }
    @Suppress("UNCHECKED_CAST") private fun hooks(f: Fixture) = field(f.host, "hooks").get(f.host) as MutableList<AutoCloseable>
    @Suppress("UNCHECKED_CAST") private fun tokens(f: Fixture) = field(f.host, "replays").get(f.host) as MutableMap<String, Any>
    private fun token(): Any = Class.forName("com.hewei.hukori.hook.NotificationPanelHost\$Replay").declaredConstructors
        .single { it.parameterCount == 4 }.apply { isAccessible = true }.newInstance(0, "key", 1L, true)
    @Test fun deliveredReplayKeepsProtectionAndLastTokenTriggersRetirement() = Fixture().use { f ->
        var released = 0; hooks(f) += AutoCloseable { released++ }
        tokens(f)["owned"] = token()
        call(f.host, "queueSuppressionRetirement"); assertTrue(f.queue.isEmpty()); assertFalse(f.host.idle)
        tokens(f).clear(); call(f.host, "queueSuppressionRetirement")
        assertFalse(f.host.idle); requireNotNull(f.queue.poll(1, TimeUnit.SECONDS)).run()
        assertEquals(1, released); assertTrue(hooks(f).isEmpty()); assertTrue(f.host.idle)
    }
    @Test fun tokenPreparedBeforeQueuedCleanupKeepsHooksAndFailureKeepsOwner() = Fixture().use { f ->
        var fail = true
        hooks(f) += AutoCloseable { check(!fail) { "injected unhook failure" } }
        call(f.host, "queueSuppressionRetirement"); tokens(f)["new"] = token()
        requireNotNull(f.queue.poll(1, TimeUnit.SECONDS)).run(); assertEquals(1, hooks(f).size)
        tokens(f).clear(); call(f.host, "queueSuppressionRetirement")
        requireNotNull(f.queue.poll(1, TimeUnit.SECONDS)).run(); assertEquals(1, hooks(f).size)
        fail = false; call(f.host, "queueSuppressionRetirement")
        requireNotNull(f.queue.poll(1, TimeUnit.SECONDS)).run(); assertTrue(hooks(f).isEmpty())
    }
    @Test fun closeCancelsOnlyOwnedQueuedCleanupAndTracksPhysicalExit() = Fixture().use { f ->
        var released = 0; hooks(f) += AutoCloseable { released++ }
        val unrelated = Runnable {}; f.queue.add(unrelated)
        call(f.host, "queueSuppressionRetirement"); assertEquals(2, f.queue.size)
        f.host.close(); assertTrue(f.host.awaitClosed(1000)); assertEquals(1, released)
        assertEquals(listOf(unrelated), f.queue.toList())
    }
}
