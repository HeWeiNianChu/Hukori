package com.hewei.hukori.data

import org.junit.Assert.*
import org.junit.Test

class HukoriNetworkJobOwnersTest {
    private class Parameters(val jobId: Int)

    @Test fun aSeparatelyUnparcelledStopFindsTheRunningOwner() {
        val runs = HukoriNetworkJobOwners()
        val start = Parameters(7)
        val stop = Parameters(7)
        assertNotSame(start, stop)
        val owner = runs.start(start.jobId)
        assertSame(owner, runs.stop(stop.jobId))
        assertFalse(runs.finish(start.jobId, owner))
    }

    @Test fun oldCompletionCannotFinishTheReplacementJob() {
        val runs = HukoriNetworkJobOwners()
        val first = runs.start(7)
        assertSame(first, runs.stop(7))
        val second = runs.start(7)
        assertNotEquals(first.token, second.token)
        assertFalse(runs.finish(7, first))
        assertTrue(runs.finish(7, second))
        assertFalse(runs.finish(7, second))
    }

    @Test fun stoppingOneJobDoesNotAffectAnother() {
        val runs = HukoriNetworkJobOwners()
        val first = runs.start(7)
        val second = runs.start(8)
        assertSame(first, runs.stop(7))
        assertNull(runs.stop(7))
        assertTrue(runs.finish(8, second))
    }

    @Test fun serviceDestructionRejectsLateCompletion() {
        val runs = HukoriNetworkJobOwners()
        val owner = runs.start(7)
        runs.clear()
        assertFalse(runs.finish(7, owner))
        assertNull(runs.stop(7))
    }
}
