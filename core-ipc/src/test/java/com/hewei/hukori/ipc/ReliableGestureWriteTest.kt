package com.hewei.hukori.ipc

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.OutputStream

class ReliableGestureWriteTest {
    private class Sink(val order: MutableList<String>, val closeFailure: IOException? = null) : OutputStream() {
        override fun write(value: Int) { order += "write" }
        override fun close() { order += "close"; closeFailure?.let { throw it } }
    }
    @Test fun successfulTransferClosesWithoutReportingFailure() {
        val order = mutableListOf<String>()
        writeReliableGesture(Sink(order), { order += "error" }) { it.write(1) }
        assertEquals(listOf("write", "close"), order)
    }
    @Test fun digestFailureAfterAllBytesIsReportedBeforeNormalClose() {
        val order = mutableListOf<String>(); val digestFailure = IOException("digest mismatch")
        val actual = assertThrows(IOException::class.java) {
            writeReliableGesture(Sink(order), { assertSame(digestFailure, it); order += "error" }) {
                it.write(1); throw digestFailure
            }
        }
        assertSame(digestFailure, actual)
        assertEquals(listOf("write", "error", "close"), order)
    }
    @Test fun failedErrorChannelAndClosePreserveTheOriginalFailure() {
        val order = mutableListOf<String>(); val original = IOException("source failure")
        val channel = IOException("channel failure"); val close = IOException("close failure")
        val actual = assertThrows(IOException::class.java) {
            writeReliableGesture(Sink(order, close), { order += "error"; throw channel }) { throw original }
        }
        assertSame(original, actual); assertArrayEquals(arrayOf(channel, close), actual.suppressed)
        assertEquals(listOf("error", "close"), order)
    }
}
