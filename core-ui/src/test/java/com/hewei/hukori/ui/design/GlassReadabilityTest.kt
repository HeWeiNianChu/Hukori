package com.hewei.hukori.ui.design

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.GlassPreferences
import com.hewei.hukori.model.IosGlassPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import top.yukonga.miuix.kmp.material.GlassColorBlendMode
import top.yukonga.miuix.kmp.material.GlassColorLayer
import top.yukonga.miuix.kmp.material.GlassMaterial

class GlassReadabilityTest {
    @Test fun iosGlassDefaultsUseReadableBlurAndOpacity() {
        val defaults = IosGlassPreferences()
        assertTrue("Expected default blurRadiusDp in 12..16, was ${defaults.blurRadiusDp}", defaults.blurRadiusDp in 12..16)
        assertTrue("Expected default opacityPercent in 65..75, was ${defaults.opacityPercent}", defaults.opacityPercent in 65..75)
    }

    @Test fun glassMaterialEnforcesReadabilityFloorWhenBlurAndTintAreBothZero() {
        val base = GlassMaterial(
            blurRadius = 20.dp,
            first = GlassColorLayer(Color.White.copy(alpha = 0.8f), GlassColorBlendMode.SrcOver),
        )
        val zeroed = GlassPreferences(blurRadiusDp = 0, tintPercent = 0).applyTo(base)
        assertTrue("Expected blur radius floor >= 8.dp, was ${zeroed.blurRadius}", zeroed.blurRadius >= 8.dp)
        assertTrue("Expected non-zero surface alpha floor, was ${zeroed.first.color.alpha}", zeroed.first.color.alpha >= 0.25f)

        val preserved = GlassPreferences(blurRadiusDp = 16, tintPercent = 100).applyTo(base)
        assertEquals(16.dp, preserved.blurRadius)
        assertEquals(0.8f, preserved.first.color.alpha, 0.001f)
    }
}
