package com.hewei.hukori.ui

import com.hewei.hukori.ui.icons.IconRegistry
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassIconIdentityTest {
    @Test fun correctedUpstreamNamesKeepPersistedIconIdsResolvable() {
        assertTrue(IconRegistry.entries.any { it.id == "miuix-glass:EditSelection" })
        assertTrue(IconRegistry.entries.any { it.id == "miuix-glass:XiaomiListen" })
        assertSame(IconRegistry.resolve("miuix-glass:EditSelection"), IconRegistry.resolve("miuix-glass:CeditSelection"))
        assertSame(IconRegistry.resolve("miuix-glass:XiaomiListen"), IconRegistry.resolve("miuix-glass:XiaominListen"))
    }

    @Test fun userSelectedMiuixIconKeepsItsOriginalFamily() {
        val original = IconRegistry.entries.first { it.id == "miuix-glass:WiFi" }
        assertSame(original.vector(), IconRegistry.resolve(original.id))
    }
}
