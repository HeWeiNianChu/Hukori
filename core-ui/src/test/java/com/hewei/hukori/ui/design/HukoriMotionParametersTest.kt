package com.hewei.hukori.ui.design

import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import kotlin.math.roundToInt
import org.junit.Test

class HukoriMotionParametersTest {
    @Test fun longFormHasASubstantialMainHeightInterval() {
        // Source-level timing guard; device tests still require seven actually drawn frames.
        for (height in listOf(300f, 800f, 1600f)) {
            val motion = TargetBasedAnimation(HukoriMotionScene.Section.heightAnimationSpec(2f),
                Float.VectorConverter, 0f, height)
            val samples = (0L..800L).map { it to motion.getValueFromNanos(it * 1_000_000L) / height }
            val start = samples.first { it.second >= .1f }.first
            val end = samples.first { it.second >= .9f }.first
            assertTrue("$height px unfolds in ${end-start}ms", end - start >= 140)
        }
    }

    @Test fun changingDensityPreservesTheFormTrajectoryAndSettlingTime() {
        // Equal dp geometry must not acquire a longer tail solely from more physical pixels.
        val durationMs = mutableListOf<Long>()
        for (density in listOf(2f, 3.60625f, 4f)) {
            val height = (224f * density).roundToInt()
            val motion = TargetBasedAnimation(HukoriMotionScene.Section.sizeAnimationSpec(density),
                IntSize.VectorConverter, IntSize.Zero, IntSize(0, height))
            durationMs += motion.durationNanos / 1_000_000L
            val middle = motion.getValueFromNanos(300_000_000L).height.toFloat() / height
            assertTrue("$density density changed the main motion: $middle", middle in .93f.. .94f)
            assertEquals(IntSize(0, height), motion.getValueFromNanos(motion.durationNanos))
        }
        assertTrue("Density prolonged settling: $durationMs", durationMs.max() - durationMs.min() <= 16L)
        val base = TargetBasedAnimation(HukoriMotionScene.Panel.heightAnimationSpec(1f),
            Float.VectorConverter, 0f, 224f)
        val dense = TargetBasedAnimation(HukoriMotionScene.Panel.heightAnimationSpec(4f),
            Float.VectorConverter, 0f, 896f)
        assertEquals(base.durationNanos, dense.durationNanos)
    }
}
