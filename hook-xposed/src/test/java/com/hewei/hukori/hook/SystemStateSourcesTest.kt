package com.hewei.hukori.hook

import com.hewei.hukori.model.StateTriggers as S
import com.hewei.hukori.runtime.OccurrenceQueue
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Production registration ownership, forwarding, queue, readiness and tracker; Android is a port. */
class SystemStateSourcesTest {
    private data class Event(val id: String, val values: Map<String, JsonElement>, val nanos: Long, val revision: Long, val user: Int)
    private class Registration(val receive: (Boolean, () -> StateBroadcastValue?) -> Unit, var value: StateBroadcastValue?) : StateBroadcastRegistration {
        var reads = 0
        var closes = 0
        var start: () -> Unit = {}
        var initialRead: () -> StateBroadcastValue? = { value }
        var closeFailure = false
        override fun register() = start()
        override fun initial(): StateBroadcastValue? { reads++; return initialRead() }
        override fun close() { closes++; check(!closeFailure) { "unregister_failed" } }
        fun send(next: StateBroadcastValue?, initial: Boolean = false) { receive(initial) { reads++; value = next; next } }
    }
    private class Fixture : AutoCloseable {
        @Volatile var user = 0
        @Volatile var revision = 1L
        val events = ArrayList<Event>()
        val problems = ArrayList<String>()
        val registrations = HashMap<String, Registration>()
        val handles = HashMap<String, SourceResources>()
        var prepare: (String, Registration) -> Unit = { _, _ -> }
        val source = SystemStateSources(null, javaClass.classLoader!!, { user }, { revision },
            { id, values, nanos, rev, uid -> events += Event(id, values, nanos, rev, uid) },
            { _, text -> if (text != null) problems += text },
            StateBroadcastBackend { id, _, callback ->
                Registration(callback, when(id) { S.DND -> dnd(1); S.LOCATION -> StateBroadcastValue(false); else -> null })
                    .also { prepare(id, it); registrations[id] = it }
            })
        fun ready(ids: Set<String>) {
            source.configure(ids)
            (handles.keys - ids).toList().forEach { handles.remove(it)!!.close() }
            (ids.intersect(SystemStateSources.directBroadcasts) - handles.keys).forEach { id ->
                val resources = SourceResources()
                try {
                    source.install(id, resources.handles) { _, _ -> error("Broadcast installed a Hook") }
                    handles[id] = resources
                } catch (error: Throwable) { resources.close(); throw error }
            }
            val direct = ids.intersect(SystemStateSources.directBroadcasts)
            source.initialize(direct, handles.keys)
            if (ids != direct) onWorker {
                source.javaClass.getDeclaredField("ready").apply { isAccessible = true }.set(source, ids)
            }
            drain()
        }
        fun send(id: String, value: StateBroadcastValue?) = registrations.getValue(id).send(value)
        @Suppress("UNCHECKED_CAST")
        fun worker() = source.javaClass.getDeclaredField("work").apply { isAccessible = true }.get(source) as OccurrenceQueue<() -> Unit>
        fun onWorker(action: () -> Unit = {}) {
            val done = CountDownLatch(1)
            assertTrue(worker().offer { try { action() } finally { done.countDown() } })
            assertTrue("source worker did not finish", done.await(3, TimeUnit.SECONDS))
        }
        fun drain() { repeat(3) { onWorker() } } // Initialization enqueues an ordered seed on the same worker.
        fun whileWorkerBlocked(action: () -> Unit) {
            val entered = CountDownLatch(1); val release = CountDownLatch(1)
            assertTrue(worker().offer { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)) })
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            try { action() } finally { release.countDown() }
            drain()
        }
        override fun close() {
            handles.values.forEach { it.close() }; handles.clear(); source.close()
        }
    }
    companion object { private fun dnd(filter: Int) = StateBroadcastValue.interruptionFilter(filter) }

    @Test fun capturedBroadcastMaintainsItsOriginalRevisionThroughTheSourceQueue() = Fixture().use { f ->
        f.ready(setOf(S.DND))
        f.whileWorkerBlocked { f.send(S.DND, dnd(2)); f.revision = 2 }
        assertEquals(1, f.events.size)
        assertEquals(1L, f.events.single().revision)
        assertEquals(JsonPrimitive(true), f.events.single().values["enabled"])
        f.events.clear()
        f.send(S.DND, dnd(2)); f.send(S.DND, dnd(1)); f.drain()
        assertEquals(1, f.events.size)
        assertEquals(2L, f.events.single().revision)
        assertEquals(JsonPrimitive(false), f.events.single().values["enabled"])
        assertTrue(f.problems.isEmpty())
    }
    @Test fun retiredReceiverNeitherReadsNorSeedsAReenabledSource() = Fixture().use { f ->
        f.ready(setOf(S.DND, S.AIRPLANE))
        val old = f.registrations.getValue(S.DND)
        f.ready(setOf(S.AIRPLANE)); f.ready(setOf(S.DND, S.AIRPLANE))
        val reads = old.reads
        old.send(dnd(2)); f.send(S.DND, dnd(2)); f.drain()
        assertEquals(reads, old.reads)
        assertEquals(1, old.closes)
        assertEquals(1, f.events.size)
    }
    @Test fun sharedBroadcastPreservesEntranceIdentityThroughTheActualQueue() = Fixture().use { f ->
        f.ready(setOf(S.WIFI))
        fun value(stamp: SourceEventScope.Stamp, next: Int, previous: Int) = SystemStateSources.Broadcast(
            stamp, "android.net.wifi.WIFI_STATE_CHANGED", next, previous, null, null, 0, null, -1, -1)
        val old = f.source.capture().copy(nanos = 100)
        f.revision = 2
        f.source.broadcast(value(old, 3, 1))
        f.source.broadcast(value(f.source.capture().copy(nanos = 200), 3, 1))
        f.source.broadcast(value(f.source.capture().copy(nanos = 300), 1, 3))
        f.drain()
        assertEquals(listOf(100L,300L), f.events.map { it.nanos })
        assertEquals(listOf(1L,2L), f.events.map { it.revision })
    }
    @Test fun oldUserReceiverDoesNotReadAndRebindingGetsANewBaseline() = Fixture().use { f ->
        f.ready(setOf(S.LOCATION, S.AIRPLANE))
        val old = f.registrations.getValue(S.LOCATION)
        f.user = 10
        val reads = old.reads
        old.send(StateBroadcastValue(true)); f.drain()
        assertEquals(reads, old.reads); assertTrue(f.events.isEmpty())
        f.ready(setOf(S.AIRPLANE)); f.ready(setOf(S.LOCATION, S.AIRPLANE))
        f.send(S.LOCATION, StateBroadcastValue(true)); f.drain()
        assertEquals(10, f.events.single().user)
    }
    @Test fun rapidRemoveAndReaddMustApplyTheIntermediateBaselineReset() = Fixture().use { f ->
        val both = setOf(S.DND, S.AIRPLANE)
        f.ready(both); f.send(S.DND, dnd(2)); f.drain(); f.events.clear()
        f.whileWorkerBlocked {
            f.source.configure(setOf(S.AIRPLANE))
            f.handles.remove(S.DND)!!.close()
            f.source.configure(both)
        }
        f.ready(both); f.send(S.DND, dnd(2)); f.drain()
        assertEquals(1, f.events.size)
    }
    @Test fun failedConfigurationCannotReuseAnUnresetWorkerOnRetry() = Fixture().use { f ->
        f.ready(setOf(S.DND, S.AIRPLANE))
        val retired = f.worker(); retired.close(); assertTrue(retired.awaitClosed(1000))
        assertThrows(IllegalStateException::class.java) { f.source.configure(setOf(S.DND)) }
        f.ready(setOf(S.DND))
        assertNotSame(retired, f.worker())
        f.send(S.DND, dnd(2)); f.drain()
        assertEquals(1, f.events.size)
    }
    @Test fun closingStopsAndReleasesTheOwnedQueueAndReceiver() {
        val f = Fixture(); f.ready(setOf(S.DND)); val queue = f.worker()
        val registration = f.registrations.getValue(S.DND); val reads = registration.reads
        f.close()
        assertTrue(queue.awaitClosed(100))
        assertFalse(queue.offer { fail("retired queue executed") })
        registration.send(dnd(2))
        assertEquals(reads, registration.reads); assertEquals(1, registration.closes)
        assertTrue(f.events.isEmpty()); f.close()
    }
    @Test fun airplaneFirstValidNotificationOnlySeedsAndDuplicatesDoNotTrigger() = Fixture().use { f ->
        f.ready(setOf(S.AIRPLANE))
        f.send(S.AIRPLANE, null); f.send(S.AIRPLANE, StateBroadcastValue(true)); f.send(S.AIRPLANE, StateBroadcastValue(true)); f.drain()
        assertTrue(f.events.isEmpty())
        f.send(S.AIRPLANE, StateBroadcastValue(false)); f.drain()
        assertEquals(JsonPrimitive(true), f.events.single().values["oldState"])
        assertEquals(JsonPrimitive(false), f.events.single().values["newState"])
    }
    @Test fun dndModesKeepLegacyStringsWithoutTreatingUnknownAsEnabled() = Fixture().use { f ->
        f.ready(setOf(S.DND))
        f.send(S.DND, dnd(0)); f.send(S.DND, dnd(2)); f.send(S.DND, dnd(3)); f.send(S.DND, dnd(4)); f.send(S.DND, dnd(1)); f.drain()
        assertEquals(listOf("1", "0"), f.events.map { (it.values["mode"] as JsonPrimitive).content })
        assertEquals(StateBroadcastValue(true, "2"), dnd(3))
        assertEquals(StateBroadcastValue(true, "3"), dnd(4))
        assertNull(dnd(0)); assertNull(dnd(-1)); assertNull(dnd(5))
    }
    @Test fun initialReadCannotOverwriteEarlierCallback() = Fixture().use { f ->
        f.prepare = { id, reg -> if (id == S.LOCATION) {
            reg.initialRead = { reg.send(StateBroadcastValue(true)); StateBroadcastValue(false) }
        } }
        f.ready(setOf(S.LOCATION))
        assertTrue(f.events.isEmpty())
        f.send(S.LOCATION, StateBroadcastValue(false)); f.drain()
        assertEquals(1, f.events.size)
        assertEquals(JsonPrimitive(true), f.events.single().values["oldState"])
    }
    @Test fun unknownInitialStateRecoversOnEventWithoutPolling() = Fixture().use { f ->
        f.prepare = { _, reg -> reg.initialRead = { null } }
        f.ready(setOf(S.DND))
        assertTrue(f.problems.isNotEmpty())
        val reg = f.registrations.getValue(S.DND); assertEquals(1, reg.reads)
        f.send(S.DND, dnd(2)); f.drain(); assertTrue(f.events.isEmpty())
        f.send(S.DND, dnd(1)); f.drain(); assertEquals(1, f.events.size)
        assertEquals(3, reg.reads)
    }
    @Test fun receiverReadFailureDoesNotEscapeAndNextValidNotificationRecovers() = Fixture().use { f ->
        f.ready(setOf(S.LOCATION))
        f.registrations.getValue(S.LOCATION).receive(false) { error("service unavailable") }
        f.send(S.LOCATION, StateBroadcastValue(true)); f.drain()
        assertEquals(1, f.events.size); assertTrue(f.problems.isNotEmpty())
    }
    @Test fun partialRegistrationFailureClosesOnlyItsOwnReceiver() = Fixture().use { f ->
        f.ready(setOf(S.AIRPLANE))
        f.prepare = { id, reg -> if (id == S.DND) reg.start = { reg.send(dnd(1)); reg.send(dnd(2)); error("register failed after allocation") } }
        assertThrows(IllegalStateException::class.java) { f.ready(setOf(S.DND, S.AIRPLANE)) }
        assertEquals(1, f.registrations.getValue(S.DND).closes)
        assertEquals(0, f.registrations.getValue(S.AIRPLANE).closes)
        f.drain(); assertTrue(f.events.isEmpty())
        assertEquals(0, f.registrations.getValue(S.DND).reads)
    }
    @Test fun failedUnregisterRejectsLateCallbacksAndCanBeRetried() = Fixture().use { f ->
        f.ready(setOf(S.DND))
        val reg = f.registrations.getValue(S.DND); reg.closeFailure = true
        val resources = f.handles.getValue(S.DND)
        assertThrows(IllegalStateException::class.java) { resources.close() }
        val reads = reg.reads; reg.send(dnd(2)); f.drain()
        assertEquals(reads, reg.reads); assertTrue(f.events.isEmpty())
        reg.closeFailure = false; resources.close()
        assertEquals(2, reg.closes)
    }
    @Test fun initialStickyDeliveryOnlySeedsAndCannotOverwriteANewerBaseline() = Fixture().use { f ->
        f.ready(setOf(S.LOCATION, S.AIRPLANE))
        f.registrations.getValue(S.AIRPLANE).send(StateBroadcastValue(true), initial = true)
        f.send(S.LOCATION, StateBroadcastValue(true)); f.drain()
        f.registrations.getValue(S.LOCATION).send(StateBroadcastValue(false), initial = true)
        f.drain(); assertEquals(1, f.events.size)
        f.send(S.LOCATION, StateBroadcastValue(false)); f.send(S.AIRPLANE, StateBroadcastValue(false)); f.drain()
        assertEquals(3, f.events.size)
    }
    @Test fun sameSubscriptionsShareRegistration() = Fixture().use { f ->
        val ids = setOf(S.LOCATION, S.DND, S.AIRPLANE)
        f.ready(ids); val old = f.registrations.toMap()
        f.ready(ids)
        ids.forEach { assertSame(old[it], f.registrations[it]); assertEquals(0, old.getValue(it).closes) }
    }
    @Test fun queuedOldNotificationCannotAffectTheReenabledSource() = Fixture().use { f ->
        val ids = setOf(S.DND, S.AIRPLANE)
        f.ready(ids)
        f.whileWorkerBlocked {
            f.send(S.DND, dnd(2))
            f.source.configure(setOf(S.AIRPLANE))
            f.handles.remove(S.DND)!!.close()
            f.source.configure(ids)
        }
        f.ready(ids); assertTrue(f.events.isEmpty())
        f.send(S.DND, dnd(2)); f.drain()
        assertEquals(1, f.events.size)
    }
    @Test fun closingDuringReadRejectsTheResult() = Fixture().use { f ->
        f.ready(setOf(S.DND))
        val reg = f.registrations.getValue(S.DND)
        reg.receive(false) { f.handles.getValue(S.DND).close(); dnd(2) }
        f.drain(); assertTrue(f.events.isEmpty())
    }
    @Test fun repeatedEnableDisableReturnsToOneRegistrationAndOneClosePerOwner() = Fixture().use { f ->
        f.ready(setOf(S.AIRPLANE))
        repeat(50) {
            f.ready(setOf(S.AIRPLANE, S.DND))
            val reg = f.registrations.getValue(S.DND)
            f.send(S.DND, dnd(2)); f.drain()
            f.ready(setOf(S.AIRPLANE))
            assertEquals(1, reg.closes)
            val reads = reg.reads; reg.send(dnd(1)); assertEquals(reads, reg.reads)
        }
        assertEquals(50, f.events.size)
        assertEquals(0, f.registrations.getValue(S.AIRPLANE).closes)
    }
    @Test fun booleanPayloadRequiresAnActualBoolean() {
        assertNull(StateBroadcastValue.booleanExtra(null))
        assertNull(StateBroadcastValue.booleanExtra("true"))
        assertNull(StateBroadcastValue.booleanExtra(1))
        assertEquals(StateBroadcastValue(false), StateBroadcastValue.booleanExtra(false))
        assertEquals(StateBroadcastValue(true), StateBroadcastValue.booleanExtra(true))
    }
    @Test fun unrelatedProviderChangesDoNotDiscardAnExistingReceiversQueuedTransitions() = Fixture().use { f ->
        f.ready(setOf(S.DND,S.AIRPLANE))
        f.whileWorkerBlocked {
            f.send(S.DND,dnd(2)); f.send(S.DND,dnd(1))
            f.source.configure(setOf(S.DND))
            f.source.configure(setOf(S.DND,S.AIRPLANE))
            f.revision++
        }
        assertEquals(listOf(true,false),f.events.map { (it.values.getValue("enabled") as JsonPrimitive).content.toBoolean() })
        assertEquals(listOf(1L,1L),f.events.map { it.revision })
        assertTrue(f.problems.isEmpty())
    }
    @Test fun removedSharedBroadcastIdentityCannotSeedTheReaddedProvider() = Fixture().use { f ->
        f.ready(setOf(S.WIFI,S.AIRPLANE))
        val old=f.source.capture()
        f.source.configure(setOf(S.AIRPLANE))
        f.ready(setOf(S.WIFI,S.AIRPLANE))
        fun sample(stamp:SourceEventScope.Stamp,next:Int,previous:Int)=SystemStateSources.Broadcast(
            stamp,"android.net.wifi.WIFI_STATE_CHANGED",next,previous,null,null,0,null,-1,-1)
        f.source.broadcast(sample(old,3,1))
        f.source.broadcast(sample(f.source.capture(),3,1))
        f.drain()
        assertEquals(1,f.events.size)
        assertEquals(JsonPrimitive(true),f.events.single().values["enabled"])
    }

}
