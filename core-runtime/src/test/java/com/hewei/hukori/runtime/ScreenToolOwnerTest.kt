package com.hewei.hukori.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenToolOwnerTest {
    @Test fun cancellationDuringOpenClosesReturnedOwner() {
        val owner = ScreenToolOwner()
        var closes = 0
        owner.close()
        owner.attach(AutoCloseable { closes++ })
        assertEquals(1, closes)
    }
    @Test fun synchronousRetirementDoesNotResurrectReturnedOwner() {
        val owner = ScreenToolOwner()
        var closes = 0
        owner.retired()
        owner.attach(AutoCloseable { closes++ })
        owner.close()
        assertEquals(0, closes)
    }
    @Test fun cleanupFailureKeepsHandleForExplicitRetry() {
        val owner = ScreenToolOwner()
        var closes = 0
        owner.attach(AutoCloseable { if (++closes == 1) error("remove failed") })
        runCatching { owner.close() }
        owner.close()
        assertEquals(2, closes)
        owner.retired()
        owner.close()
        assertEquals(2, closes)
    }
}
