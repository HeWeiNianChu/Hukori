package com.hewei.hukori.model

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class BottomBarMigrationTest {
    @Test fun freshDefaultsAndSavedAppearanceAreIndependent() {
        val fresh = Json.decodeFromString<AppearancePreferences>("{}")
        assertEquals("SYSTEM", fresh.themeMode)
        assertEquals(UiAppearance.GLASS, fresh.uiAppearance)
        assertEquals(BottomBarStyle.LIQUID, fresh.bottomBar.style)
        assertEquals(BottomBarWidth.IOS, fresh.bottomBar.width)
        val old = Json.decodeFromString<AppearancePreferences>("""{"themeMode":"MONET_DARK","bottomBar":{"style":"FLOATING","labels":"NONE"}}""")
        assertEquals("MONET_DARK", old.themeMode)
        assertEquals(BottomBarStyle.FLOATING, old.normalized().bottomBar.style)
        assertFalse(old.bottomBarUsesGlass)
    }

    @Test fun legacyOpticsMigrateOnceIntoIosWithoutChangingOfficialRecipe() {
        val migrated = Json.decodeFromString<AppearancePreferences>("""{"bottomBar":{"blurRadius":9,"lensRadius":38,"refractionAmount":7,"opacity":63}}""").normalized()
        assertEquals(IosGlassPreferences(9,38,7,63), migrated.bottomBar.effectiveIosGlass)
        assertEquals(GlassPreferences(), migrated.bottomBar.glass)
        assertEquals(migrated, migrated.normalized())
        val reset = migrated.copy(bottomBar = migrated.bottomBar.copy(iosGlass = IosGlassPreferences()))
        val restored = Json.decodeFromString<AppearancePreferences>(Json.encodeToString(reset)).normalized()
        assertEquals(IosGlassPreferences(), restored.bottomBar.effectiveIosGlass)
        assertEquals(GlassPreferences(), restored.bottomBar.glass)
    }

    @Test fun menuAndBottomOverridesControlTheirOwnSampling() {
        val ordinary = AppearancePreferences(uiAppearance = UiAppearance.ORDINARY)
        assertFalse(ordinary.samplesBackdrop)
        assertTrue(ordinary.copy(menuAppearance = AppearanceOverride.GLASS).samplesBackdrop)
        assertTrue(ordinary.copy(bottomBarAppearance = AppearanceOverride.GLASS).bottomBarUsesGlass)
        assertFalse(ordinary.copy(bottomBarAppearance = AppearanceOverride.GLASS,
            bottomBar = BottomBarPreferences(style = BottomBarStyle.FLOATING)).bottomBarUsesGlass)
        assertFalse(ordinary.copy(menuAppearance = AppearanceOverride.GLASS, glassEffectsEnabled = false).samplesBackdrop)
    }

    @Test fun allRenderersUseTheSameWidthAndPreserveTouchSpace() {
        for (width in BottomBarWidth.entries) for (available in listOf(220f, 260f, 320f, 412f, 600f)) {
            val insets = BottomBarStyle.entries.map { BottomBarPreferences(style = it, width = width, widthPercent = 40).horizontalInsetDp(available, 4) }
            assertEquals(1, insets.distinct().size)
            val barWidth = available - 2 * insets.first()
            if (available >= 4 * 62f + 16f) {
                assertTrue((barWidth - 16f) / 4 - 10f >= 48f)
            } else {
                assertEquals("A narrower-than-minimum window must use all available width", 0f, insets.first(), 0f)
            }
        }
        assertEquals(0f, BottomBarPreferences().horizontalInsetDp(160f, 4), 0f)
    }

    @Test fun customMinimumKeepsEndTabTouchCornersInsideNativeCapsule() {
        // Geometry of the official 54dp capsule; this checks the physical target,
        // independently of the smaller semantics box after native item padding.
        val radius = 27f
        for (count in 2..5) for (available in listOf(360f, 412f, 600f)) {
            val prefs = BottomBarPreferences(width = BottomBarWidth.CUSTOM, widthPercent = 40)
            val width = available - 2 * prefs.horizontalInsetDp(available, count)
            val firstCenter = 8f + (width - 16f) / count / 2f
            for (x in listOf(firstCenter - 24f, width - firstCenter + 24f)) {
                val dx = when {
                    x < radius -> x - radius
                    x > width - radius -> x - (width - radius)
                    else -> 0f
                }
                val dy = 24f
                assertTrue("48dp outer touch corner escapes the capsule: count=$count width=$width x=$x",
                    dx * dx + dy * dy <= radius * radius)
            }
        }
    }
}
