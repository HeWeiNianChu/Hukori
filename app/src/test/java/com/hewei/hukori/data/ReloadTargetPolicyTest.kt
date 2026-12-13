package com.hewei.hukori.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReloadTargetPolicyTest {
    @Test fun `framework system alias requires confirmation`() {
        assertTrue(requiresSystemReloadConfirmation("system"))
    }

    @Test fun `system server name requires confirmation`() {
        assertTrue(requiresSystemReloadConfirmation("system_server"))
    }

    @Test fun `SystemUI and its secondary processes require confirmation`() {
        assertTrue(requiresSystemReloadConfirmation("com.android.systemui"))
        assertTrue(requiresSystemReloadConfirmation("com.android.systemui:screenshot"))
    }

    @Test fun `ordinary apps and similar names keep direct reload`() {
        listOf("com.hewei.hukori.testtarget", "com.hewei.hukori.testtarget:worker",
            "system_tools", "com.android.systemuihelper", "com.android.systemui.test").forEach {
            assertFalse(it, requiresSystemReloadConfirmation(it))
        }
    }
}
