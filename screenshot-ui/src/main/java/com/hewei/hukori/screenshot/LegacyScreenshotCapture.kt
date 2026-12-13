package com.hewei.hukori.screenshot

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.Rect
import android.os.IBinder
import android.os.Parcelable
import android.os.Process
import android.view.Surface
import android.view.SurfaceControl
import com.hewei.hukori.model.*
import java.lang.reflect.Modifier

/** Prepared O/P/Q/R buffer contracts; system_server captures, SystemUI reads/encodes pixels. */
class LegacyScreenshotCapture private constructor(loader: ClassLoader) {
    private val integer=Int::class.javaPrimitiveType!!
    private val api=Class.forName("android.view.SurfaceControl",false,loader)
    private val signature=arrayOf(IBinder::class.java,Rect::class.java,integer,integer,Boolean::class.javaPrimitiveType!!,integer)
    private val normal=runCatching { api.getMethod("screenshotToBuffer",*signature) }.getOrNull()
    // This older JNI entry preserves the requested display and the allLayers flag. The public
    // Rect overload always substitutes BUILT_IN_DISPLAY_ID_MAIN, so cannot serve other displays.
    private val raw=if(normal==null)api.getDeclaredMethod("nativeScreenshotToBuffer",IBinder::class.java,
        Rect::class.java,integer,integer,integer,integer,Boolean::class.javaPrimitiveType,
        Boolean::class.javaPrimitiveType,integer).apply { isAccessible=true } else null
    private val secure=if(normal!=null)runCatching { api.getMethod("screenshotToBufferWithSecureLayersUnsafe",*signature) }.getOrNull() else null
    private val graphic=normal?.returnType?.getMethod("getGraphicBuffer")
    private val bufferType=graphic?.returnType ?: requireNotNull(raw).returnType
    private val color=normal?.returnType?.getMethod("getColorSpace")
    private val rawPie=raw!=null && Parcelable::class.java.isAssignableFrom(api) && runCatching {
        api.getMethod("captureLayers",IBinder::class.java,Rect::class.java,Float::class.javaPrimitiveType).returnType==bufferType
    }.getOrDefault(false)
    private val layer11=runCatching { api.getMethod("captureLayersExcluding",api,Rect::class.java,
        Float::class.javaPrimitiveType,integer,Array<SurfaceControl>::class.java) }.getOrNull()
    private val layer10=runCatching { api.getMethod("captureLayersExcluding",IBinder::class.java,Rect::class.java,
        Float::class.javaPrimitiveType,Array<IBinder>::class.java) }.getOrNull()
    private val handle=if(layer10!=null)api.getMethod("getHandle") else null
    val capabilities=ScreenshotCapabilities(
        features=buildSet { if(secure!=null || rawPie)add(ScreenshotFeature.SECURE_CAPTURE)
            if(raw!=null && !rawPie)add(ScreenshotFeature.SECURE_THROW)
            add(ScreenshotFeature.FRAME_SCALE)
            if(layer10!=null || layer11!=null) { add(ScreenshotFeature.EXCLUDE_LAYERS);add(ScreenshotFeature.LAYER_CAPTURE) } },
        reasons=mapOf(ScreenshotFeature.PROTECTED_CAPTURE to "此同步接口没有独立的硬件受保护内容捕获参数，硬件保护仍然生效",
            ScreenshotFeature.SECURE_CAPTURE to "此旧接口遇到安全图层会拒绝截图，没有请求捕获安全图层的参数",
            ScreenshotFeature.EXCLUDE_LAYERS to "此旧接口没有任意图层排除参数；最小 / 最大 Z 层级不是等价的排除列表",
            ScreenshotFeature.SECURE_THROW to "此接口没有独立的遇到安全图层即失败参数",ScreenshotFeature.PROTECTED_THROW to "此接口没有遇到硬件受保护内容即失败的策略"),
        legacyGraphicBuffer=true,exclusionRequiresRedaction=true,
        unsupportedSecurePolicies=if(raw==null)emptyMap() else listOf(ScreenshotProtection.REDACT,ScreenshotProtection.DEFAULT).associateWith {
            if(rawPie)"此旧显示捕获由系统身份请求安全图层，缺少独立遮蔽参数；图层捕获会遗漏显示覆盖层，不能替代完整截图"
            else "此旧接口遇到安全图层直接失败，无法单独遮蔽；可选择遇到即失败"
        })
    init {
        check(bufferType.name=="android.graphics.GraphicBuffer" && Parcelable::class.java.isAssignableFrom(bufferType)) { "GraphicBuffer 不支持已核对的句柄传输" }
        val capture=normal ?: requireNotNull(raw)
        check(Modifier.isStatic(capture.modifiers)) { "未知截图调用归属" }
        bufferType.getMethod("destroy")
        if(secure!=null)check(secure.returnType==normal?.returnType) { "安全截图缓冲类型不匹配" }
        decoder // Resolve readback before publishing the backend, not after capturing a buffer.
    }
    /** Must be called on a bounded system worker, outside the WMS lock. */
    fun capture(target: ScreenshotCaptureTarget, rect: ScreenshotRect, spec: ScreenshotSpec): ScreenshotCaptureTarget {
        check(Process.myUid()==Process.SYSTEM_UID) { "旧版特权捕获必须由 system_server 执行" }
        capabilities.validate(spec)
        val output=ScreenshotAction.outputSize(spec,rect)
        val crop=Rect(rect.left,rect.top,rect.right,rect.bottom)
        val captured=if(spec.excludeLayers.isNotEmpty()) {
            require(spec.displayId=="0") { "此旧版图层接口使用默认显示屏的色彩环境，仅支持显示屏 0" }
            require(spec.scaleX.toFloat()==spec.scaleY.toFloat()) { "此旧版图层排除接口仅支持等比例缩放" }
            val root=requireNotNull(target.root) { "目标显示屏根图层不可用" }
            if(layer11!=null)layer11.invoke(null,root,crop,spec.scaleX.toFloat(),1,target.excluded.toTypedArray())
            else requireNotNull(layer10).invoke(null,handle!!.invoke(root),crop,spec.scaleX.toFloat(),target.excluded.map { handle.invoke(it) as IBinder }.toTypedArray())
        } else {
            val rotation=when(target.rotation) { Surface.ROTATION_90->Surface.ROTATION_270;Surface.ROTATION_270->Surface.ROTATION_90;else->target.rotation }
            // O/O MR1 expect a crop in physical screen coordinates (DisplayContent's
            // convertCropForSurfaceFlinger). P's all-layer wrapper instead swaps the axes.
            val rotated=if(raw!=null && !rawPie)when(rotation) {
                Surface.ROTATION_90->Rect(rect.top,target.sourceWidth-rect.right,rect.bottom,target.sourceWidth-rect.left)
                Surface.ROTATION_180->Rect(target.sourceWidth-rect.right,target.sourceHeight-rect.bottom,
                    target.sourceWidth-rect.left,target.sourceHeight-rect.top)
                Surface.ROTATION_270->Rect(target.sourceHeight-rect.bottom,rect.left,target.sourceHeight-rect.top,rect.right)
                else->crop
            } else if(rotation==Surface.ROTATION_90 || rotation==Surface.ROTATION_270)Rect(rect.top,rect.left,rect.bottom,rect.right) else crop
            if(raw!=null)raw.invoke(null,requireNotNull(target.token),rotated,output.first,output.second,0,0,true,false,rotation)
            else requireNotNull(if(spec.secureContent==ScreenshotProtection.CAPTURE)secure else normal).invoke(null,requireNotNull(target.token),
                rotated,output.first,output.second,false,rotation)
        } ?: error("系统未返回截图缓冲")
        val buffer=if(graphic==null)captured else graphic.invoke(captured) ?: error("系统未返回 GraphicBuffer")
        try {
            val space=if(color==null)ColorSpace.get(ColorSpace.Named.SRGB) else color.invoke(captured) as ColorSpace
            require(space.id in ColorSpace.Named.entries.indices) { "此旧版色彩空间不能可靠传输" }
            return ScreenshotCaptureTarget(null,graphicBuffer=buffer as Parcelable,colorSpaceId=space.id,
                width=output.first,height=output.second,rotation=target.rotation,sourceWidth=target.sourceWidth,sourceHeight=target.sourceHeight)
        } catch(t:Throwable) { throw ScreenshotCaptureTarget.AcquisitionException(
            ScreenshotCaptureTarget(null,graphicBuffer=buffer as Parcelable),t) }
    }
    companion object {
        private class Decoder {
            private val buffer=Class.forName("android.graphics.GraphicBuffer")
            val width=buffer.getMethod("getWidth");val height=buffer.getMethod("getHeight")
            val usage=buffer.getMethod("getUsage")
            val wrap=runCatching { Bitmap::class.java.getDeclaredMethod("wrapHardwareBuffer",buffer,ColorSpace::class.java) }
                .getOrElse { Bitmap::class.java.getDeclaredMethod("createHardwareBitmap",buffer) }.apply { isAccessible=true }
            init { check(wrap.returnType==Bitmap::class.java && Modifier.isStatic(wrap.modifiers)) }
        }
        private val decoder by lazy { Decoder() }
        fun prepare(loader: ClassLoader)=LegacyScreenshotCapture(loader)
        fun decode(target: ScreenshotCaptureTarget): Bitmap {
            val buffer=requireNotNull(target.graphicBuffer)
            val read=decoder
            check(read.width.invoke(buffer)==target.width && read.height.invoke(buffer)==target.height) { "旧版截图缓冲尺寸不一致" }
            val usage=read.usage.invoke(buffer) as Int
            check(usage.toLong() and android.hardware.HardwareBuffer.USAGE_PROTECTED_CONTENT==0L) { "硬件受保护缓冲不能读回或编码" }
            val space=ColorSpace.get(ColorSpace.Named.entries[target.colorSpaceId])
            if(read.wrap.parameterCount==1)check(space==ColorSpace.get(ColorSpace.Named.SRGB)) { "旧硬件位图入口只支持 sRGB 色彩契约" }
            val bitmap=(if(read.wrap.parameterCount==1)read.wrap.invoke(null,buffer) else read.wrap.invoke(null,buffer,space)) as? Bitmap ?: error("无法读取截图缓冲")
            try { return bitmap.copy(Bitmap.Config.ARGB_8888,false) ?: error("截图缓冲不能读回或编码") }
            finally { bitmap.recycle() }
        }
    }
}
