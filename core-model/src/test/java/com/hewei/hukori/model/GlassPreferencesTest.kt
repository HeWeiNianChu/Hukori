package com.hewei.hukori.model

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class GlassPreferencesTest {
    @Test fun upgradeDefaultsToGlassWithoutReinterpretingLegacyOptics() {
        val old = Json.decodeFromString<AppearancePreferences>("""{"themeMode":"DARK","scalePercent":106,"bottomBar":{"style":"LIQUID","labels":"SELECTED","lensRadius":38,"opacity":63,"refractionAmount":7}}""")
        assertEquals(UiAppearance.GLASS, old.uiAppearance)
        assertTrue(old.glassEffectsEnabled)
        assertEquals(GlassPreferences(), old.bottomBar.glass)
        assertEquals("DARK", old.themeMode)
        assertEquals(106, old.scalePercent)
        assertEquals(BottomBarLabels.SELECTED, old.bottomBar.labels)
        assertEquals(38, old.bottomBar.lensRadius)
        assertEquals(7, old.bottomBar.refractionAmount)
        assertEquals(63, old.bottomBar.opacity)
    }

    @Test fun freshInstallUsesOfficialRecipeAndExistingModeSurvivesRoundTrip() {
        assertTrue(AppearancePreferences().usesGlass)
        val ordinary = AppearancePreferences(uiAppearance = UiAppearance.ORDINARY, blurEnabled = true,
            paletteStyle = PaletteStyle.CMF, bottomBar = BottomBarPreferences(
                glass = GlassPreferences(blurRadiusDp = 40, edgeWidthPercent = 75, refractionPercent = 160, tintPercent = 80)))
        val restored = Json.decodeFromString<AppearancePreferences>(Json.encodeToString(ordinary))
        assertEquals(ordinary, restored)
        assertFalse(restored.usesGlass)
        assertTrue(restored.samplesBackdrop)
    }

    @Test fun effectsAndOrdinaryBlurHaveIndependentSavedSwitches() {
        val glass = AppearancePreferences(blurEnabled = true, glassEffectsEnabled = false)
        assertFalse(glass.samplesBackdrop)
        assertTrue(glass.copy(uiAppearance = UiAppearance.ORDINARY).samplesBackdrop)
        assertFalse(glass.copy(uiAppearance = UiAppearance.ORDINARY, blurEnabled = false).samplesBackdrop)
        assertTrue(glass.copy(glassEffectsEnabled = true, blurEnabled = false).samplesBackdrop)
    }

    @Test fun normalizationBoundsNewOpticsAndRetainsOfficialDefaultSentinels() {
        assertEquals(GlassPreferences(), GlassPreferences().normalized())
        val imported = AppearancePreferences(bottomBar = BottomBarPreferences(
            glass = GlassPreferences(900, -8, -1, 999))).normalized()
        assertEquals(GlassPreferences(100, 25, 0, 200), imported.bottomBar.glass)
        assertEquals(GlassPreferences(0, 200, 200, 0), GlassPreferences(-1, 999, 999, -1).normalized())
    }

    @Test fun resetRecipeLeavesThemeAndNavigationChoicesIntact() {
        val initial = AppearancePreferences(themeMode = "LIGHT", paletteStyle = PaletteStyle.CMF,
            bottomBar = BottomBarPreferences(labels = BottomBarLabels.NONE, glass = GlassPreferences(55, 80, 140, 40)))
        val reset = initial.copy(bottomBar = initial.bottomBar.copy(glass = GlassPreferences()))
        assertEquals("LIGHT", reset.themeMode)
        assertEquals(PaletteStyle.CMF, reset.paletteStyle)
        assertEquals(BottomBarLabels.NONE, reset.bottomBar.labels)
        assertEquals(GlassPreferences(), Json.decodeFromString<AppearancePreferences>(Json.encodeToString(reset)).bottomBar.glass)
    }
}
