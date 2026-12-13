package com.hewei.hukori.ipc

import com.hewei.hukori.model.AppInfoAction
import com.hewei.hukori.model.KeyChordAction
import com.hewei.hukori.model.ScreenToolActions
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenToolsRuntimeAbiTest {
    @Test fun mainlinePeersWithoutTheFourActionsCannotClaimSupport() {
        // Mainline protocols 60/61 already existed without these actions.
        // Do not advertise them on those peers merely because the APK was updated.
        listOf(ScreenToolActions.MIN_RUNTIME_VERSION, KeyChordAction.MIN_RUNTIME_VERSION,
            AppInfoAction.MIN_RUNTIME_VERSION).forEach { minimum ->
            assertTrue("Old mainline must remain unsupported", minimum > 61)
            assertTrue("The combined runtime must support all four actions", Protocol.RUNTIME_VERSION >= minimum)
        }
    }
}
