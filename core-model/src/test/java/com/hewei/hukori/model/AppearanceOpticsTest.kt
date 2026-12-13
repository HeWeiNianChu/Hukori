package com.hewei.hukori.model

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class AppearanceOpticsTest {
    @Test fun legacyGlassSettingsKeepTheirCustomizedRefraction() {
        val old = Json.decodeFromString<AppearancePreferences>("""{"bottomBar":{"lensRadius":38,"opacity":63}}""")
        assertEquals(TopBarBlurStyle.GAUSSIAN, old.topBarBlurStyle)
        assertEquals(38, old.bottomBar.effectiveRefractionAmount)
        assertEquals(63, old.bottomBar.opacity)
        val changedRange = old.bottomBar.copy(lensRadius = 29)
        assertEquals(29, changedRange.effectiveRefractionAmount)
    }

    @Test fun independentOpticsAndProgressiveStyleSurviveRoundTripAndReset() {
        val appearance = AppearancePreferences(topBarBlurStyle = TopBarBlurStyle.PROGRESSIVE,
            bottomBar = BottomBarPreferences(lensRadius = 30, refractionAmount = 12))
        val restored = Json.decodeFromString<AppearancePreferences>(Json.encodeToString(appearance))
        assertEquals(appearance, restored)
        assertEquals(12, restored.bottomBar.copy(lensRadius = 40).effectiveRefractionAmount)
        assertEquals(50, restored.bottomBar.copy(refractionAmount = 80).normalized().effectiveRefractionAmount)
        assertEquals(0, restored.bottomBar.copy(refractionAmount = -1).normalized().effectiveRefractionAmount)
        assertEquals(24, BottomBarPreferences().effectiveRefractionAmount)
    }
}
