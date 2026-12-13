package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PrivacyObservationsTest {
    private fun key(op: Int = 27, tag: String? = null, device: String = "default:0", uid: Int = 10001, pkg: String = "test.app") =
        PrivacyObservations.Key(uid, pkg, op, device, tag)
    private fun active(key: PrivacyObservations.Key, active: Boolean = true) = PrivacyObservations.Snapshot(key, active)
    @Test fun categoriesAreIndependentAndOnlyTheirLastSessionEnds() {
        val m = PrivacyObservations(36)
        val camera = key(26); val mic = key(); val secondMic = key(100, "call", "virtual:1")
        assertEquals("CAMERA", m.update(active(camera))!!.operation)
        assertEquals("MICROPHONE", m.update(active(mic))!!.operation)
        assertNull(m.update(active(secondMic)))
        assertFalse(m.update(active(camera, false))!!.started)
        assertNull(m.update(active(mic, false)))
        assertFalse(m.update(active(secondMic, false))!!.started)
    }
    @Test fun locationsAndSandboxesAggregateWithoutDuplicateEdges() {
        for (ops in listOf(listOf(0, 1, 2, 41, 42, 108, 109, 147), listOf(26, 101, 134), listOf(27, 100, 102, 135))) {
            val m = PrivacyObservations(36)
            ops.forEachIndexed { index, op -> assertEquals(index == 0, m.update(active(key(op))) != null) }
            ops.forEach { op -> assertNull(m.update(active(key(op)))) }
            ops.forEachIndexed { index, op -> assertEquals(index == ops.lastIndex, m.update(active(key(op), false)) != null) }
            assertNull(m.update(active(key(ops.last()), false)))
        }
    }
    @Test fun baselineProducesNoStartButSupportsAnEndOnlyRule() {
        val m = PrivacyObservations(33)
        m.seed(listOf(active(key()), active(key(27, "other"))))
        assertNull(m.update(active(key(), false)))
        assertEquals(false, m.update(active(key(27, "other"), false))!!.started)
        m.seed(listOf(active(key(26))))
        assertFalse(m.update(active(key(26), false))!!.started)
    }
    @Test fun appsUidsAndUsersNeverShareAnActiveCount() {
        val m = PrivacyObservations(36)
        val keys = listOf(key(), key(pkg = "other.app"), key(uid = 1010001), key(uid = 10002))
        keys.forEach { assertTrue(m.update(active(it))!!.started) }
        keys.forEach { assertFalse(m.update(active(it, false))!!.started) }
    }
    @Test fun pauseResumeAndClientDeathRespectOtherActiveClients() {
        val m = PrivacyObservations(36); val first = key(); val other = key(tag = "second")
        m.seed(listOf(active(first), active(other)))
        assertNull(m.update(active(first, false)))
        assertFalse(m.update(active(other, false))!!.started)
        assertTrue(m.update(active(first))!!.started)
        assertNull(m.update(active(other)))
        assertNull(m.update(active(first, false)))
        assertFalse(m.update(active(other, false))!!.started)
    }
    @Test fun nonActiveOperationsAndUncommittedStartsDoNotProduceLifetimes() {
        val m = PrivacyObservations(33)
        listOf(10, 12, 28, 44, 58, 90, 106, 115, 120, 134, 135, 147, -1, 999).forEach { assertNull(m.update(active(key(it)))) }
        assertNull(m.update(active(key(), false)))
    }
    @Test fun saturationIsReportedAndCanBeRebaselined() {
        val m = PrivacyObservations(36, 1)
        m.update(active(key()))
        assertThrows(IllegalStateException::class.java) { m.update(active(key(tag = "other"))) }
        m.seed(emptyList())
        assertTrue(m.update(active(key(tag = "other")))!!.started)
    }
    @Test fun nestedUidRebuildIsCapturedOnlyAtTheOuterBoundary() {
        val t = PrivacyTransactions(); val receiver = Any(); var snapshots = 0
        val outer = t.enter(receiver) { snapshots++; active(key()) }
        val finish = t.enter(receiver) { error("nested capture must not read partial state") }
        assertFalse(t.leave(finish))
        val start = t.enter(receiver) { error("nested capture must not read partial state") }
        assertFalse(t.leave(start))
        assertTrue(t.leave(outer)); assertEquals(1, snapshots)
        val fresh = t.enter(receiver) { active(key(), false) }
        assertFalse(fresh.before.active); assertTrue(t.leave(fresh))
    }
    @Test fun failedCaptureAndSeparateAttributionsDoNotPoisonLaterTransactions() {
        val t = PrivacyTransactions(); val first = Any(); val second = Any()
        assertThrows(IllegalArgumentException::class.java) { t.enter(first) { throw IllegalArgumentException() } }
        val a = t.enter(first) { active(key()) }; val b = t.enter(second) { active(key(tag = "second")) }
        assertTrue(t.leave(b)); assertTrue(t.leave(a))
    }
    @Test fun transactionDepthIsThreadLocal() {
        val t = PrivacyTransactions(); val receiver = Any(); val entered = CountDownLatch(2); val done = CountDownLatch(2)
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val workers = Executors.newFixedThreadPool(2)
        try {
            repeat(2) { workers.execute { try {
                val ticket = t.enter(receiver) { active(key()) }; entered.countDown()
                check(entered.await(5, TimeUnit.SECONDS)); check(t.leave(ticket))
            } catch (error: Throwable) { failures += error } finally { done.countDown() } } }
            assertTrue(done.await(10, TimeUnit.SECONDS)); assertTrue(failures.toString(), failures.isEmpty())
        } finally { workers.shutdownNow() }
    }
    @Test fun rapidTransitionsAreNeverDebounced() {
        val m = PrivacyObservations(36); val key = key()
        repeat(10000) { assertTrue(m.update(active(key))!!.started); assertFalse(m.update(active(key, false))!!.started) }
    }
    @Test fun legacyDurationSplitAndNestedFinishPreserveOneContinuousUsage() {
        val profile=PrivacyHookProfile.layouts.single {it.opLevel}
        // The old Op.finished method is also called by updateUidProcState. Only the actual
        // finishOperationLocked boundary is eligible to publish a stop in this layout.
        assertFalse(profile.methods.any {it.name=="finished"})
        assertTrue(profile.methods.any {it.name=="finishOperationLocked" && it.owner.endsWith("AppOpsService")})
        val state=PrivacyObservations(0,operations=mapOf(27 to "MICROPHONE"))
        val row=active(key());state.seed(listOf(row))
        val transactions=PrivacyTransactions();val op=Any()
        // UID accounting calls an unobserved finish, then the observed started method.
        val restart=transactions.enter(op){row.copy(active=false)}
        assertTrue(transactions.leave(restart));assertNull(state.update(row))
        // A nested client finish returns while another start is still active.
        val nested=transactions.enter(op){row};assertTrue(transactions.leave(nested))
        assertNull(state.update(row))
        // Only the final successful finish changes running to false.
        val finish=transactions.enter(op){row};assertTrue(transactions.leave(finish))
        assertFalse(state.update(row.copy(active=false))!!.started)
        assertNull(state.update(row.copy(active=false)))
    }
}
