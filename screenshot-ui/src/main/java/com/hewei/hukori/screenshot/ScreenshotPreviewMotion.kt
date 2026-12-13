package com.hewei.hukori.screenshot

import com.hewei.hukori.model.ScreenshotCorner
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/** Pure geometry/critical damping shared by FULL, SELECT and RECTANGLE previews. */
internal object ScreenshotPreviewMotion {
    data class Box(val left:Float,val top:Float,val width:Float,val height:Float)
    data class Insets(val left:Float=0f,val top:Float=0f,val right:Float=0f,val bottom:Float=0f)
    fun destination(width:Float,height:Float,imageWidth:Int,imageHeight:Int,density:Float,
        insets:Insets,corner:ScreenshotCorner,marginX:Float,marginY:Float):Box {
        require(width>0 && height>0 && imageWidth>0 && imageHeight>0 && density>0)
        val areaWidth=(width-insets.left-insets.right).coerceAtLeast(1f)
        val areaHeight=(height-insets.top-insets.bottom).coerceAtLeast(1f)
        val minimumWidth=minOf(areaWidth,24f*density)
        val minimumHeight=minOf(areaHeight,24f*density)
        val horizontal=(marginX*density).coerceIn(0f,(areaWidth-minimumWidth)/2)
        val vertical=(marginY*density).coerceIn(0f,(areaHeight-minimumHeight)/2)
        val scale=minOf(144f*density/imageWidth,224f*density/imageHeight,
            (areaWidth-2*horizontal)/imageWidth,(areaHeight-2*vertical)/imageHeight)
        val w=imageWidth*scale;val h=imageHeight*scale
        val right=corner==ScreenshotCorner.TOP_RIGHT || corner==ScreenshotCorner.BOTTOM_RIGHT
        val bottom=corner==ScreenshotCorner.BOTTOM_LEFT || corner==ScreenshotCorner.BOTTOM_RIGHT
        return Box(if(right)width-insets.right-horizontal-w else insets.left+horizontal,
            if(bottom)height-insets.bottom-vertical-h else insets.top+vertical,w,h)
    }
    class Axis(start:Float, private val stiffness:Float) {
        var position=start;private set
        var velocity=0f;private set
        var target=start
        fun jumpTo(value:Float) { position=value;target=value;velocity=0f }
        fun animateTo(value:Float, initialVelocity:Float) { target=value;velocity=initialVelocity }
        fun step(seconds:Float):Boolean {
            val omega=sqrt(stiffness)
            val delta=position-target
            val coefficient=velocity+omega*delta
            val decay=exp(-omega*seconds)
            position=target+(delta+coefficient*seconds)*decay
            velocity=(velocity-omega*coefficient*seconds)*decay
            if(abs(position-target)<.25f && abs(velocity)<.25f) { position=target;velocity=0f;return true }
            return false
        }
    }
}
