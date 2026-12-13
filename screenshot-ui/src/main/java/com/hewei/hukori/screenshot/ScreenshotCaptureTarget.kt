package com.hewei.hukori.screenshot

import android.os.Bundle
import android.os.IBinder
import android.os.Parcelable
import android.view.SurfaceControl
import com.hewei.hukori.ipc.HukoriSurfaceHandles

/** Owns only copied/received handles. No WMS-owned SurfaceControl is released here. */
class ScreenshotCaptureTarget(val token: IBinder?, val root: SurfaceControl? = null,
    val excluded: List<SurfaceControl> = emptyList(), val graphicBuffer: Parcelable? = null,
    val colorSpaceId: Int = 0, val width: Int = 0, val height: Int = 0, val rotation: Int = 0,
    val sourceWidth: Int = 0, val sourceHeight: Int = 0) : AutoCloseable {
    private var closed=false
    private val remaining=excluded.toMutableList().apply { root?.let { add(it) } }
    private var graphicReleased=graphicBuffer==null
    /** Transfers partial acquisition to the caller; cleanup failure must keep an owner. */
    class AcquisitionException(val owned: ScreenshotCaptureTarget, cause: Throwable) :
        IllegalArgumentException(cause.message ?: "截图句柄无效", cause)
    fun bundle() = Bundle().apply {
        putBinder("token",token)
        root?.let { putParcelable("root",HukoriSurfaceHandles.parcelable(it)) }
        if(excluded.isNotEmpty())putParcelableArrayList("excluded",ArrayList(excluded.map(HukoriSurfaceHandles::parcelable)))
        putParcelable("graphicBuffer",graphicBuffer);putInt("colorSpaceId",colorSpaceId)
        putInt("width",width);putInt("height",height);putInt("rotation",rotation)
        putInt("sourceWidth",sourceWidth);putInt("sourceHeight",sourceHeight)
    }
    @Synchronized override fun close() {
        if(closed)return
        var failure: Throwable?=null
        fun release(block:()->Unit) { try { block() } catch(t:Throwable) {
            if(failure==null)failure=t else failure!!.addSuppressed(t)
        } }
        remaining.toList().forEach { release {
            HukoriSurfaceHandles.release(it)
            remaining.remove(it)
        } }
        if(!graphicReleased)graphicBuffer?.let { release { it.javaClass.getMethod("destroy").invoke(it);graphicReleased=true } }
        failure?.let { throw it }
        closed=true
    }
    companion object {
        @Suppress("DEPRECATION")
        fun from(bundle: Bundle, loader: ClassLoader): ScreenshotCaptureTarget {
            bundle.classLoader=loader
            var root:SurfaceControl?=null
            var excluded:List<SurfaceControl> = emptyList()
            var graphic:Parcelable?=null
            try {
                root=bundle.getParcelable("root")
                excluded=bundle.getParcelableArrayList<SurfaceControl>("excluded").orEmpty()
                graphic=bundle.getParcelable("graphicBuffer")
                require(excluded.size<=64) { "排除图层超过 64 个句柄预算" }
                require(bundle.getInt("rotation") in 0..3) { "截图方向无效" }
                return ScreenshotCaptureTarget(bundle.getBinder("token"),root,excluded,graphic,
                    bundle.getInt("colorSpaceId"),bundle.getInt("width"),bundle.getInt("height"),bundle.getInt("rotation"),
                    bundle.getInt("sourceWidth"),bundle.getInt("sourceHeight"))
            } catch(t:Throwable) {
                throw AcquisitionException(ScreenshotCaptureTarget(null,root,excluded,graphic),t)
            }
        }
    }
}
