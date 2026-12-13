package com.hewei.hukori.screenshot

import com.hewei.hukori.model.ScreenshotCorner
import org.junit.Assert.*
import org.junit.Test

class ScreenshotPreviewMotionTest {
    @Test fun everyCornerKeepsRatioAndInsetsAtDifferentDensitiesAndSizes() {
        for(density in listOf(1f,2.75f,3.5f))for(size in listOf(1080f to 2400f,2400f to 1080f,240f to 180f))
            for(corner in ScreenshotCorner.entries)for(image in listOf(1080 to 2400,2400 to 1080,100 to 100)) {
                val safe=ScreenshotPreviewMotion.Insets(12f,48f,24f,60f)
                val box=ScreenshotPreviewMotion.destination(size.first,size.second,image.first,image.second,density,safe,corner,16f,32f)
                assertTrue(box.left>=safe.left && box.top>=safe.top)
                assertTrue(box.left+box.width<=size.first-safe.right+.01f && box.top+box.height<=size.second-safe.bottom+.01f)
                assertEquals(image.first.toFloat()/image.second,box.width/box.height,.001f)
                assertTrue(box.width<=144*density+.001f && box.height<=224*density+.001f)
            }
    }
    @Test fun dampingStartsAtSourceHasIntermediateFramesAndSettlesWithoutOvershoot() {
        for(rate in listOf(60,90,120))for(stiffness in listOf(600f,350f)) {
            val axis=ScreenshotPreviewMotion.Axis(1800f,stiffness).apply { target=32f }
            val samples=ArrayList<Float>()
            var converged=false
            for(frame in 0 until rate*3) {
                converged=axis.step(1f/rate);samples+=axis.position
                if(converged)break
            }
            assertTrue(converged);assertEquals(32f,axis.position,0f)
            assertTrue(samples.size>rate/4)
            assertTrue(samples.zipWithNext().all { (a,b)->a>=b && b>=32f })
            assertTrue(samples.any { it in 300f..1200f })
        }
    }
    @Test fun changingTargetPreservesIndependentPositionAndVelocity() {
        val x=ScreenshotPreviewMotion.Axis(0f,600f).apply { target=1000f }
        val y=ScreenshotPreviewMotion.Axis(0f,350f).apply { target=2000f }
        repeat(8) { x.step(1f/60);y.step(1f/60) }
        val position=x.position;val velocity=x.velocity
        val yBefore=y.position
        x.target=-100f
        assertEquals(position,x.position,0f);assertEquals(velocity,x.velocity,0f)
        y.step(1f/60);assertTrue(y.position>yBefore)
        repeat(120) { x.step(1f/60) }
        assertEquals(-100f,x.position,0f)
    }
}
