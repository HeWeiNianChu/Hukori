package com.hewei.hukori.hook

import com.hewei.hukori.runtime.*
import com.hewei.hukori.model.*
import io.github.libxposed.api.XposedInterface
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.ArrayDeque
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class HukoriInteractiveSourceTest {
    class Target { fun committed(group: Int, state: Int) {} }
    private class Port(override val profile: HukoriWakefulnessProfile) : HukoriInteractivePort {
        val receiver = Target(); var selected: Any = receiver
        var group: Int? = 0; var wakefulness = 1; var reads = 0; var registrations = 0
        var failRegistration = false; var failClose = false; var lockHeld = true
        var beforeRead: (() -> Unit)? = null
        lateinit var topology: () -> Unit
        override fun target() = Target::class.java.getMethod("committed", Integer.TYPE, Integer.TYPE) to selected
        override fun snapshot(publish: (Int?, Boolean?) -> Unit) {
            reads++; val id = group; val on = id?.let { interactive(wakefulness) }
            beforeRead?.also { beforeRead = null }?.invoke()
            publish(id, on)
        }
        override fun singleState() = wakefulness
        override fun interactive(wakefulness: Int) = wakefulness == 1 || wakefulness == 2
        override fun commitThread() = lockHeld
        override fun subscribeTopology(changed: () -> Unit): AutoCloseable {
            topology = changed; registrations++
            val release = AutoCloseable { if (failClose) error("listener-close"); registrations-- }
            if (failRegistration) throw ControlBindingFailure(release, IllegalStateException("partial-register"))
            return release
        }
    }
    private class Host(val port: Port) {
        val queue = ArrayDeque<() -> Unit>(); val events = ArrayList<Boolean?>()
        var hooks = 0; var failUnhook = false; var proceeds = 0
        val unhooked = CountDownLatch(1)
        lateinit var hook: XposedInterface.Hooker
        val source = HukoriInteractiveSource(port, { _, _, value ->
            hook = value; hooks++
            AutoCloseable { if (failUnhook) error("unhook-failed"); hooks--; unhooked.countDown() }
        }, { queue.addLast(it) }, { events.add(it) })
        fun call(group: Int = 0, state: Int = port.wakefulness, receiver: Any = port.receiver, body: () -> Any? = { null }): Any? {
            val method = port.target().first
            val args = listOf(group, state)
            val chain = object : XposedInterface.Chain {
                override fun getExecutable(): Executable = method
                override fun getThisObject(): Any = receiver
                override fun getArgs(): List<Any> = args
                override fun getArg(index: Int): Any = args[index]
                override fun proceed(): Any? { proceeds++; return body() }
                override fun proceed(args: Array<out Any?>): Any? = error("must preserve original arguments")
                override fun proceedWith(receiver: Any): Any? = error("must preserve original receiver")
                override fun proceedWith(receiver: Any, args: Array<out Any?>): Any? = error("must preserve original invocation")
            }
            return hook.intercept(chain)
        }
        fun drain() { while (queue.isNotEmpty()) queue.removeFirst().invoke() }
    }
    @Test fun modernCommitPrecedesOriginalAndNestedChangesAreNeverReversed() {
        val p = Port(HukoriWakefulnessProfile.GROUP); val h = Host(p); h.source.start()
        h.events.clear()
        h.call(0, 0) { assertEquals(listOf(false), h.events); h.call(0, 1); null }
        assertEquals(listOf(false, true), h.events)
        h.call(8, 0); h.call(0, 0, Target())
        assertEquals(listOf(false, true), h.events)
        h.call(0, 4)
        assertEquals(false, h.source.snapshot()) // vendor extended noninteractive wakefulness
        val original = IllegalArgumentException("original")
        assertSame(original, assertThrows(IllegalArgumentException::class.java) { h.call(0, 1) { throw original } })
        assertEquals(true, h.source.snapshot()) // GROUP state was already committed
        h.source.close(); assertEquals(0, h.hooks); assertEquals(0, p.registrations)
        h.call(0, 0); assertNull(h.source.snapshot())
    }
    @Test fun mapperRequiresSuccessfulChangedReturnAndSingleReadsCommittedField() {
        val mapper = Host(Port(HukoriWakefulnessProfile.MAPPER)); mapper.source.start(); mapper.events.clear()
        mapper.call(0, 0) { assertTrue(mapper.events.isEmpty()); false }
        assertTrue(mapper.events.isEmpty())
        mapper.call(0, 0) { true }; assertEquals(listOf(false), mapper.events)
        assertThrows(IllegalStateException::class.java) { mapper.call(0, 1) { error("not-committed") } }
        assertNull(mapper.source.snapshot()); mapper.source.close()
        val p = Port(HukoriWakefulnessProfile.SINGLE); val single = Host(p); single.source.start(); single.events.clear()
        single.call(0, 3) { p.wakefulness = 0; null }
        single.call(0, 1) { null } // unchanged actual state; no duplicate
        assertEquals(listOf(false), single.events); assertEquals(0, p.registrations)
        single.source.close()
    }
    @Test fun topologyInvalidatesImmediatelyAndAnEventDuringBaselineWins() {
        val p = Port(HukoriWakefulnessProfile.GROUP); val h = Host(p)
        p.beforeRead = { p.wakefulness = 0; h.call(0, 0) }
        h.source.start(); assertNull(h.source.snapshot()); h.drain(); assertEquals(false, h.source.snapshot())
        p.group = 3; p.wakefulness = 1; p.topology()
        assertNull(h.source.snapshot()); h.drain(); assertEquals(true, h.source.snapshot())
        h.call(0, 0); assertEquals(true, h.source.snapshot())
        p.group = null; p.topology(); h.drain(); assertNull(h.source.snapshot())
        p.group = 0; p.wakefulness = 2; p.topology(); h.drain(); assertEquals(true, h.source.snapshot())
        val reads = p.reads; repeat(1000) { h.call(0, 2) }; h.drain()
        assertEquals(reads, p.reads)
        h.source.close()
    }
    @Test fun partialRegistrationAndUnhookFailuresRetainHandlesUntilExplicitClose() {
        val p = Port(HukoriWakefulnessProfile.GROUP).apply { failRegistration = true; failClose = true }
        val h = Host(p)
        assertThrows(ControlBindingFailure::class.java) { h.source.start() }
        assertEquals(0, h.hooks); assertEquals(1, p.registrations)
        p.failClose = false; h.source.close(); assertEquals(0, p.registrations)
        val next = Host(Port(HukoriWakefulnessProfile.GROUP)); next.source.start(); next.failUnhook = true
        assertThrows(IllegalStateException::class.java) { next.source.close() }
        assertEquals(1, next.hooks); assertEquals(0, next.port.registrations)
        next.call(0, 0); assertNull(next.source.snapshot())
        next.failUnhook = false; next.source.close(); assertEquals(0, next.hooks)
    }
    @Test fun recoveredPartialRegistrationDoesNotReturnAnAlreadyReleasedHandle() {
        val p = Port(HukoriWakefulnessProfile.GROUP).apply { failRegistration = true }
        val h = Host(p)
        val error = assertThrows(IllegalStateException::class.java) { h.source.start() }
        assertEquals("partial-register", error.message)
        assertEquals(0, p.registrations); assertEquals(0, h.hooks)
        h.source.close(); assertEquals(0, p.registrations)
    }
    @Test fun wrongReceiverIsRejectedBeforeInstallingAndCallbackWithoutServiceLockInvalidates() {
        val wrong = Host(Port(HukoriWakefulnessProfile.GROUP).apply { selected = Any() })
        assertThrows(IllegalStateException::class.java) { wrong.source.start() }; assertEquals(0, wrong.hooks)
        val p = Port(HukoriWakefulnessProfile.GROUP); val h = Host(p); h.source.start()
        p.lockHeld = false; h.call(0, 0); assertNull(h.source.snapshot()); h.source.close()
    }
    @Test fun closeDoesNotCompleteBeforeInFlightOriginalReturns() {
        val h = Host(Port(HukoriWakefulnessProfile.GROUP)); h.source.start()
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val call = workers.submit<Any?> { h.call(0, 0) { entered.countDown(); check(release.await(2, TimeUnit.SECONDS)); "original" } }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val close = workers.submit { h.source.close() }
            assertTrue(h.unhooked.await(2, TimeUnit.SECONDS)); assertFalse(close.isDone)
            release.countDown(); assertEquals("original", call.get(2, TimeUnit.SECONDS)); close.get(2, TimeUnit.SECONDS)
        } finally { release.countDown(); workers.shutdown(); assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS)) }
    }
    @Test fun productionSourceAndControllerReleaseLockOnUnknownAndResumeOnlyFromValidEvents() {
        val p = Port(HukoriWakefulnessProfile.GROUP)
        val queue = ArrayDeque<() -> Unit>(); var lockCount = 0; lateinit var hook: XposedInterface.Hooker
        lateinit var source: HukoriInteractiveSource
        val platform = object : KeepAwakePlatform {
            override fun subscribe(event: (Boolean?) -> Unit): AutoCloseable {
                source = HukoriInteractiveSource(p, { _, _, h -> hook = h; AutoCloseable {} }, { queue.addLast(it) }, event).start()
                return source
            }
            override fun interactive() = source.snapshot()
            override fun acquire(): AutoCloseable { lockCount++; return AutoCloseable { lockCount-- } }
            override fun deadline(at: Long, event: () -> Unit): AutoCloseable = error("indefinite")
        }
        val c = KeepAwakeController(platform, { 0 }) { queue.addLast(it) }
        val plan = SystemControls.parse(ScriptNode(provider = SystemControls.AWAKE, configuration = mapOf("afterSleep" to JsonPrimitive("RESUME"))))
        c.configure(plan, RunToken()); assertEquals(1, lockCount)
        p.group = null; p.topology(); assertFalse(c.snapshot().ready)
        while (queue.isNotEmpty()) queue.removeFirst().invoke()
        assertEquals(0, lockCount); assertTrue(c.snapshot().enabled)
        p.group = 2; p.topology()
        while (queue.isNotEmpty()) queue.removeFirst().invoke()
        assertEquals(1, lockCount); assertTrue(c.snapshot().active)
        c.close(); assertEquals(0, lockCount); assertEquals(0, p.registrations)
    }
}
