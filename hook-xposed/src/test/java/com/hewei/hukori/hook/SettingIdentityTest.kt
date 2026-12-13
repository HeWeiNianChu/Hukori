package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class SettingIdentityTest {
    @Test fun intAndLongLayoutsPreserveNamespaceAndUser() {
        for ((kind, name) in mapOf(1 to "Global", 2 to "System", 3 to "Secure")) for (user in listOf(0,10,999)) {
            val key = (kind shl 28) or user
            assertEquals(SettingIdentity(name,user), SettingIdentity.local(key))
            assertEquals(SettingIdentity(name,user), SettingIdentity.local(key.toLong()))
        }
    }
    @Test fun virtualDeviceAndNonUserSettingsDoNotChangeHostState() {
        assertNull(SettingIdentity.local((2L shl 32) or (3L shl 28)))
        assertNull(SettingIdentity.local((-1L shl 32) or (2L shl 28)))
        assertNull(SettingIdentity.local(0)); assertNull(SettingIdentity.local(4 shl 28))
    }
}
