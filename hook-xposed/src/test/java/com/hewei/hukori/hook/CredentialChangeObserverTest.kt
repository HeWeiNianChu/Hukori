package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class CredentialChangeObserverTest {
    private class Fixture {
        var user = 0
        var revision = 1L
        var time = 100L
        val scope = SourceEventScope({ user }, { revision }, { time++ })
        val history = CredentialHistory()
        val changes = ArrayList<Pair<CredentialHistory.Change, SourceEventScope.Stamp>>()
        val tracker = CredentialCommitObserver(history, scope) { change, _, stamp -> changes += change to stamp }
        val entry = scope.observer(tracker.entry(0) { it[1] as? String })
        val notify = scope.observer(tracker.notification)
        val service = Any()
        init { history.initialize(history.baselineVersion(), "NONE") }
        fun notify(target: Any = service, userId: Int = user, error: Throwable? = null) {
            val args = arrayOf<Any?>(userId)
            val capture = notify.before(target, args)
            notify.after(target, args, capture, null, error)
        }
    }
    @Test fun publishesOnlyOneMatchingSuccessfulNotificationAndReleasesTheEntry() {
        val f = Fixture()
        val args = arrayOf<Any?>(0, "PIN")
        val capture = f.entry.before(f.service, args)
        f.notify(Any()); f.notify(userId = 10); f.notify(error = IllegalStateException("failed notify"))
        assertTrue(f.changes.isEmpty())
        f.notify(); f.notify()
        assertEquals(listOf(CredentialHistory.Change("SET", "NONE", "PIN")), f.changes.map { it.first })
        assertEquals(100L, f.changes.single().second.nanos)
        f.entry.after(f.service, args, capture, true, null)
        f.notify()
        assertEquals(1, f.changes.size)
    }
    @Test fun failedEntryAndUnknownNestedTypeNeverBorrowAParentsIdentity() {
        val f = Fixture()
        val outer = arrayOf<Any?>(0, "PASSWORD")
        val capture = f.entry.before(f.service, outer)
        val nested = arrayOf<Any?>(0, null)
        val inner = f.entry.before(f.service, nested)
        f.notify()
        assertTrue(f.changes.isEmpty())
        f.entry.after(f.service, nested, inner, false, IllegalStateException("entry failed"))
        f.notify()
        assertEquals("PASSWORD", f.changes.single().first.next)
        f.entry.cancelled(capture)
        f.notify()
        assertEquals(1, f.changes.size)
    }
    @Test fun revisionChangeKeepsHistoryWithoutPublishingAnOldOperation() {
        val f = Fixture()
        val args = arrayOf<Any?>(0, "PIN")
        val capture = f.entry.before(f.service, args)
        f.revision++
        f.notify()
        assertTrue(f.changes.isEmpty())
        f.entry.after(f.service, args, capture, true, null)
        val nextArgs = arrayOf<Any?>(0, "PASSWORD")
        val next = f.entry.before(f.service, nextArgs)
        f.notify()
        assertEquals(CredentialHistory.Change("CHANGE", "PIN", "PASSWORD"), f.changes.single().first)
        assertEquals(2L, f.changes.single().second.revision)
        f.entry.after(f.service, nextArgs, next, true, null)
    }
    @Test fun userSwitchRetirementAndCancelledEntrySuppressLateNotifications() {
        val f = Fixture()
        val args = arrayOf<Any?>(0, "PIN")
        val capture = f.entry.before(f.service, args)
        f.user = 10
        f.scope.invalidate()
        f.notify(userId = 0)
        f.entry.after(f.service, args, capture, true, null)
        f.user = 0
        f.notify()
        assertTrue(f.changes.isEmpty())
        val retired = f.entry.before(f.service, args)
        f.history.close()
        f.notify()
        f.entry.cancelled(retired)
        assertTrue(f.changes.isEmpty())
    }
    @Test fun lateBaselineCannotOverwriteARealCommitOrReviveClosedHistory() {
        val h = CredentialHistory()
        val baseline = h.baselineVersion()
        assertNull(h.commit("PIN"))
        h.initialize(baseline, "NONE")
        assertEquals(CredentialHistory.Change("CHANGE", "PIN", "PATTERN"), h.commit("PATTERN"))
        val last = h.baselineVersion()
        h.close()
        h.initialize(last, "NONE")
        assertNull(h.commit("PASSWORD"))
    }
    @Test fun oldPasswordTypeRequiresItsQualityAndLongTokenOccupiesOneArgument() {
        assertEquals("PIN", CredentialHistory.legacyType(2, 0x20000))
        assertEquals("PASSWORD", CredentialHistory.legacyType(2, 0x50000))
        assertNull(CredentialHistory.legacyType(2, 0))
        assertEquals("PATTERN", CredentialHistory.legacyType(1, 0x10000))
        assertEquals("NONE", CredentialHistory.legacyType(-1, 0))
        val old = SystemAuthenticationContracts.credentialEntries.single { it.quality != null && it.method.name.endsWith("WithToken") }
        val args = arrayOf<Any?>(byteArrayOf(), 2, 123L, byteArrayOf(), 0x30000, 10)
        assertEquals(10, args[old.user])
        assertEquals("PIN", CredentialHistory.legacyType(args[1] as Int, args[old.quality!!] as Int))
    }
}
