package com.hewei.hukori.screentools.worker.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class OcrRequestTest {
    @Test
    fun cancelInvokesRegisteredHooksOnceAndBlocksEnsureActive() {
        var calls = 0
        OcrRequest().use { request ->
            assertFalse(request.isCancelled)
            request.onCancel { calls++ }
            request.ensureActive()
            request.cancel()
            request.cancel()
            assertTrue(request.isCancelled)
            assertEquals(1, calls)
            var cancelled = false
            try {
                request.ensureActive()
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
        }
    }

    @Test
    fun hookRegisteredAfterCancelRunsImmediately() {
        var ran = false
        OcrRequest().use { request ->
            request.cancel()
            request.onCancel { ran = true }
            assertTrue(ran)
        }
    }

    @Test
    fun unavailableExceptionCarriesActionableMessage() {
        val error = OcrExtensionUnavailableException()
        assertTrue(error.message!!.contains("OCR"))
        assertTrue(error.message!!.contains("扩展包"))
    }
}
