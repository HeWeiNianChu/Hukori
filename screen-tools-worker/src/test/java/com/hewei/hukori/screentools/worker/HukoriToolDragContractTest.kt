package com.hewei.hukori.screentools.worker

import java.lang.reflect.InvocationTargetException
import org.junit.Assert.*
import org.junit.Test

class HukoriToolDragContractTest {
    @Test fun onlyTheLegacyServerAbsenceResponsesProveThatPreparedTokenHasGone() {
        // These two replies are sent before touching any remaining/new drag in AOSP 8 Session.
        for (message in listOf("cancelDragAndDrop() without prepareDrag()", "cancelDragAndDrop() does not match prepareDrag()")) {
            assertTrue(hukoriLegacyDragTokenAbsent(InvocationTargetException(IllegalStateException(message))))
            assertFalse(hukoriLegacyDragTokenAbsent(IllegalStateException(message)))
            assertFalse(hukoriLegacyDragTokenAbsent(InvocationTargetException(SecurityException(message))))
        }
        assertFalse(hukoriLegacyDragTokenAbsent(InvocationTargetException(IllegalStateException("remote died"))))
        assertFalse(hukoriLegacyDragTokenAbsent(InvocationTargetException(IllegalStateException("cancelDragAndDrop() without prepareDrag() extra"))))
        assertFalse(hukoriLegacyDragTokenAbsent(InvocationTargetException(RuntimeException("unknown submission"))))
    }
}
