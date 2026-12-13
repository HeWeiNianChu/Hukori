package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test

class SmsReceptionTest {
    @Test fun blockedVendorDeliveryCannotBecomeNormalAndSameRawReceptionKeepsClassification() {
        val ledger = SmsReceptionLedger()
        val token = ledger.reception(Any(), "sim0:row42")
        assertTrue(ledger.mark(token, "PREFILTER"))
        ledger.blocked(token)
        assertFalse(ledger.mark(token, "DELIVERY"))
        val replay = ledger.reception(Any(), "sim0:row42")
        assertSame(token, replay)
        assertFalse(ledger.mark(replay, "DELIVERY"))
        ledger.deleted(token)
        val next = ledger.reception(Any(), "sim0:row42")
        assertTrue(ledger.mark(next, "DELIVERY"))
    }
    @Test fun all255ReorderedPartsPreserveOriginalTextAndFirstSegmentTimestamp() {
        val parts = (1..255).map { index -> SmsParts.Part("sender", "第$index 段\r\n ", index.toLong(), SmsParts.Concat(65535, 255, index, false)) }
        val actual = SmsParts.assemble(parts.reversed())
        assertEquals(parts.joinToString("") { it.body!! }, actual.body)
        assertEquals(255, actual.count); assertEquals(1L, actual.sentAt)
        assertEquals("sender", actual.sender)
    }
    @Test fun singleTextAllowsEmptyBodyButNeverDataPortsOrMissingText() {
        assertEquals("", SmsParts.assemble(listOf(SmsParts.Part(null, "", null))).body)
        listOf(SmsParts.Part("x", null, null), SmsParts.Part("x", "body", null, dataPort = true)).forEach {
            assertThrows(IllegalArgumentException::class.java) { SmsParts.assemble(listOf(it)) }
        }
    }
    @Test fun partialDuplicateAndMixedMessagesNeverPublishPartialBody() {
        val one = SmsParts.Part("sender", "a", 100, SmsParts.Concat(9, 2, 1, true))
        val two = one.copy(body = "b", concat = one.concat!!.copy(sequence = 2))
        listOf(listOf(one), listOf(one, one), listOf(one, two.copy(sender = "other")),
            listOf(one, two.copy(concat = two.concat!!.copy(reference = 10))),
            listOf(one, two.copy(concat = null)), listOf(one.copy(concat = null), two),
            listOf(one, two.copy(concat = two.concat!!.copy(sequence = 3)))).forEach { parts ->
            assertThrows(parts.toString(), IllegalArgumentException::class.java) { SmsParts.assemble(parts) }
        }
    }
    @Test fun boundedCopiesNeverBorrowMutablePdusOrTruncateOverflow() {
        val original = byteArrayOf(1, 2, 3)
        val result = SmsParts.copy(arrayOf(original))
        original[0] = 9; assertArrayEquals(byteArrayOf(1, 2, 3), result.single())
        assertThrows(IllegalArgumentException::class.java) { SmsParts.copy(Array(256) { byteArrayOf(1) }) }
        assertThrows(IllegalArgumentException::class.java) { SmsParts.copy(arrayOf(ByteArray(256 * 1024), byteArrayOf(1))) }
        assertThrows(IllegalStateException::class.java) { SmsParts.copy(arrayOf(byteArrayOf(1), null)) }
    }
    @Test fun legacyAssemblyUsesTheLastDatabaseRowForEachSegmentWithoutChangingModernValidation() {
        val first = SmsParts.Part("sender", "old", 100, SmsParts.Concat(9, 2, 1, true))
        val second = first.copy(body = "tail", concat = first.concat!!.copy(sequence = 2))
        val replacement = first.copy(body = "new ")
        val rows = listOf(first, second, replacement)
        assertEquals("new tail", SmsParts.assembleLegacyRows(rows, 2).body)
        assertEquals(2, SmsParts.assembleLegacyRows(rows, 2).count)
        assertThrows(IllegalArgumentException::class.java) { SmsParts.assemble(rows) }
        assertThrows(IllegalArgumentException::class.java) { SmsParts.assembleLegacyRows(listOf(first, replacement), 2) }
    }
    @Test fun replayUsesRawLifecycleNotTimeOrBodyAndCompletedDeletionAllowsIdenticalNextSms() {
        val ledger = SmsReceptionLedger()
        val receiver1 = Any(); val receiver2 = Any()
        val first = ledger.reception(receiver1, "row-42", 1_000, 7)
        assertTrue(ledger.mark(first, "PREFILTER"))
        val replay = ledger.reception(receiver2, "row-42", 90_000, 8)
        assertSame(first, replay); assertEquals(1_000, replay.receivedAt); assertEquals(7, replay.generation)
        assertFalse(ledger.mark(replay, "PREFILTER")); assertTrue(ledger.mark(replay, "DELIVERY"))
        assertFalse(ledger.mark(first, "DELIVERY"))
        ledger.deleted(first)
        assertFalse(ledger.mark(first, "DELIVERY")); assertEquals(0, ledger.pendingCount())
        val next = ledger.reception(Any(), "row-42", 1_000, 7)
        assertNotEquals(first.id, next.id); assertTrue(ledger.mark(next, "PREFILTER"))
        ledger.deleted(first) // a late deletion completion must not remove the next generation
        assertSame(next, ledger.pending("row-42"))
    }
    @Test fun independentEqualMessagesAndRejectedAdmissionHaveIndependentTokens() {
        val ledger = SmsReceptionLedger()
        val one = ledger.reception(Any(), "raw-a", 1_000, 1)
        val two = ledger.reception(Any(), "raw-b", 1_000, 1)
        assertNotEquals(one.id, two.id)
        assertTrue(ledger.mark(one, "PREFILTER")); ledger.unmark(one, "PREFILTER")
        assertTrue(ledger.mark(one, "PREFILTER")); assertTrue(ledger.mark(two, "PREFILTER"))
    }
    @Test fun ledgerOverflowDoesNotEvictPendingReceptionOrReuseItsIdentity() {
        val ledger = SmsReceptionLedger(limit = 1)
        val receiver = Any(); val first = ledger.reception(receiver, "a")
        assertThrows(IllegalStateException::class.java) { ledger.reception(Any(), "b") }
        assertSame(first, ledger.find(receiver)); assertEquals(1, ledger.pendingCount())
        ledger.clear(); assertEquals(0, ledger.pendingCount()); assertNull(ledger.find(receiver))
        assertTrue(ledger.mark(ledger.reception(Any(), "b"), "DELIVERY"))
    }
    @Test fun weakIdentityNeverInvokesSystemEqualsAndRespectsRetention() {
        class Borrowed { override fun hashCode(): Int = error("borrowed hash")
            override fun equals(other: Any?): Boolean = error("borrowed equals") }
        val first = Borrowed(); val second = Borrowed(); val ledger = BoundedIdentityLedger<String>(2)
        ledger.put(first, "first"); ledger.put(second, "second")
        assertEquals("first", ledger[first]); assertEquals("second", ledger[second])
        ledger.retainValues(setOf("second")); assertNull(ledger[first]); assertEquals(1, ledger.size())
        assertEquals("second", ledger.remove(second)); assertEquals(0, ledger.size())
    }
}
