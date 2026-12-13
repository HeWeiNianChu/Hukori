package com.hewei.hukori.hook

import android.os.IBinder
import android.util.SparseArray
import android.view.SurfaceControl
import android.view.WindowManager
import com.hewei.hukori.ipc.HukoriSurfaceHandles
import com.hewei.hukori.model.*
import com.hewei.hukori.screenshot.ScreenshotCaptureTarget
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.function.Consumer

/** Bound contracts only: ordinary calls, no Hook, SDK whitelist or Binder transaction guesses. */
internal class ScreenshotPlatformAccess(private val loader: ClassLoader) {
    private fun type(name:String)=Class.forName(name,false,loader)
    private val integer=Int::class.javaPrimitiveType!!
    private fun field(type:Class<*>,name:String):Field {
        var current:Class<*>?=type
        while(current!=null) {
            try { return current.getDeclaredField(name).apply { isAccessible=true } }
            catch(_:NoSuchFieldException) { current=current.superclass }
        }
        throw NoSuchFieldException("${type.name}.$name")
    }
    private val local=type("com.android.server.LocalServices").getMethod("getService",Class::class.java)
    private val displayType=type("android.hardware.display.DisplayManagerInternal")
    private val displays=local.invoke(null,displayType) ?: error("显示管理服务不可用")
    private val displayInfo=displayType.getMethod("getDisplayInfo",integer)
    private val infoType=type("android.view.DisplayInfo")
    private val width=infoType.getField("logicalWidth");private val height=infoType.getField("logicalHeight")
    private val rotation=infoType.getField("rotation")
    private interface DisplayTokens { fun token(displayId:Int,info:Any):IBinder }
    private inner class PhysicalTokens:DisplayTokens {
        private val address=infoType.getField("address")
        private val ids=listOf("android.view.DisplayAddress\$StablePhysical","android.view.DisplayAddress\$Physical").mapNotNull { name ->
            runCatching {
                val owner=type(name)
                val method=runCatching { owner.getMethod("getPhysicalDisplayId").takeIf { it.returnType==Long::class.javaPrimitiveType } }.getOrNull()
                val idField=if(method==null)field(owner,"mPhysicalDisplayId").also { check(it.type==Long::class.javaPrimitiveType) } else null
                Triple(owner,method,idField)
            }.getOrNull()
        }.also { check(it.isNotEmpty()) { "缺少物理显示屏地址契约" } }
        private val physicalToken=listOf("com.android.server.display.DisplayControl","android.view.SurfaceControl").firstNotNullOfOrNull { name ->
            runCatching { type(name).getMethod("getPhysicalDisplayToken",Long::class.javaPrimitiveType).takeIf {
                it.returnType==IBinder::class.java && Modifier.isStatic(it.modifiers)
            } }.getOrNull()
        } ?: throw NoSuchMethodException("缺少物理显示屏令牌契约")
        override fun token(displayId:Int,info:Any):IBinder {
            val value=address.get(info) ?: error("显示屏没有物理地址")
            val provider=ids.firstOrNull { it.first.isInstance(value) } ?: error("此截图后端需要物理显示屏地址")
            val id=provider.second?.invoke(value) ?: provider.third!!.getLong(value)
            return physicalToken.invoke(null,id) as? IBinder ?: error("目标显示屏已断开")
        }
    }
    /** O/P: use the selected logical display's device, never substitute the built-in main token. */
    private inner class LegacyTokens:DisplayTokens {
        private val service=type("com.android.server.display.DisplayManagerService")
        private val owner=field(displays.javaClass,"this\$0").get(displays).also { check(service.isInstance(it)) }
        private val lock=field(service,"mSyncRoot").get(owner) ?: error("显示管理锁不可用")
        private val logical=field(service,"mLogicalDisplays").also { check(it.type==SparseArray::class.java) }
        private val logicalType=type("com.android.server.display.LogicalDisplay")
        private val deviceType=type("com.android.server.display.DisplayDevice")
        private val device=logicalType.getDeclaredMethod("getPrimaryDisplayDeviceLocked").apply { isAccessible=true }
            .also { check(it.returnType==deviceType && !Modifier.isStatic(it.modifiers)) }
        private val token=deviceType.getDeclaredMethod("getDisplayTokenLocked").apply { isAccessible=true }
            .also { check(it.returnType==IBinder::class.java && !Modifier.isStatic(it.modifiers)) }
        override fun token(displayId:Int,info:Any):IBinder = synchronized(lock) {
            val display=(logical.get(owner) as SparseArray<*>).get(displayId) ?: error("目标显示屏已断开")
            check(logicalType.isInstance(display)) { "未知的逻辑显示屏对象" }
            val primary=device.invoke(display) ?: error("目标显示屏没有主设备")
            token.invoke(primary) as? IBinder ?: error("目标显示屏不由 SurfaceFlinger 管理")
        }
    }
    private val tokens:DisplayTokens=runCatching<DisplayTokens> { PhysicalTokens() }.getOrElse { first ->
        try { LegacyTokens() }
        catch(last:Throwable) { throw IllegalStateException("显示屏令牌契约不可用：${last.message}",last).also { it.addSuppressed(first) } }
    }
    fun token(displayId:Int)=tokens.token(displayId,displayInfo.invoke(displays,displayId) ?: error("目标显示屏不存在"))

    // SurfaceControl already exists (hidden) in AOSP API26; actual copy/owner contracts are checked below.
    @android.annotation.SuppressLint("NewApi")
    private inner class Layers {
        private val wm=local.invoke(null,type("com.android.server.wm.WindowManagerInternal")) ?: error("窗口服务不可用")
        private val owner=field(wm.javaClass,"this\$0").get(wm)
        private val lock=runCatching { field(owner.javaClass,"mGlobalLock") }
            .getOrElse { field(owner.javaClass,"mWindowMap") }.get(owner) ?: error("窗口管理锁不可用")
        private val root=field(owner.javaClass,"mRoot").get(owner)
        private val display=type("com.android.server.wm.RootWindowContainer").getDeclaredMethod("getDisplayContent",integer).apply { isAccessible=true }
        private val container=type("com.android.server.wm.WindowContainer")
        private val surface=container.getDeclaredMethod("getSurfaceControl").apply { isAccessible=true }
        private val all=container.getDeclaredMethod("forAllWindows",Consumer::class.java,Boolean::class.javaPrimitiveType).apply { isAccessible=true }
        private val attrs=field(type("com.android.server.wm.WindowState"),"mAttrs")
        init { HukoriSurfaceHandles.requireCopyContract();check(surface.returnType==SurfaceControl::class.java) }
        fun snapshot(displayId:Int,selected:Set<ScreenshotLayer>):Pair<SurfaceControl,List<SurfaceControl>> {
            var rootCopy:SurfaceControl?=null
            val excluded=ArrayList<SurfaceControl>()
            try {
                synchronized(lock) {
                    val content=display.invoke(root,displayId) ?: error("目标显示屏已移除")
                    rootCopy=HukoriSurfaceHandles.copy(surface.invoke(content) as? SurfaceControl ?: error("显示屏根图层不可用"))
                    if(selected.isNotEmpty()) {
                        var visited=0
                        val visitor=Consumer<Any> { window ->
                            check(++visited<=1024) { "目标显示屏窗口超过本次有界快照预算" }
                            val attributes=attrs.get(window) as WindowManager.LayoutParams
                            val t=attributes.type
                            val screenshot=attributes.title?.toString()?.let { it.startsWith("HukoriScreenshot") || it.startsWith("Screenshot") }==true
                            val exclude=(ScreenshotLayer.STATUS_BAR in selected && t in setOf(2000,2014,2017,2040)) ||
                                (ScreenshotLayer.NAVIGATION_BAR in selected && t in setOf(2019,2024)) ||
                                (ScreenshotLayer.INPUT_METHOD in selected && t in setOf(2011,2012)) ||
                                (ScreenshotLayer.SCREENSHOT_UI in selected && screenshot) ||
                                (ScreenshotLayer.SYSTEM_OVERLAYS in selected && t in setOf(2002,2003,2006,2007,2010,2015,2020,2027,2032,2036,2038))
                            if(exclude) {
                                val layer=surface.invoke(window) as? SurfaceControl
                                if(layer!=null && HukoriSurfaceHandles.isValid(layer)) {
                                    check(excluded.size<64) { "排除窗口超过 64 个图层句柄预算" }
                                    excluded+=HukoriSurfaceHandles.copy(layer)
                                }
                            }
                        }
                        all.invoke(content,visitor,true)
                    }
                }
                return requireNotNull(rootCopy) to excluded
            } catch(t:Throwable) { throw ScreenshotCaptureTarget.AcquisitionException(ScreenshotCaptureTarget(null,rootCopy,excluded),t) }
        }
    }
    private val layerPreparation=runCatching { Layers() }
    fun capabilities(value:ScreenshotCapabilities):ScreenshotCapabilities {
        if(layerPreparation.isSuccess)return value
        val removed=setOf(ScreenshotFeature.EXCLUDE_LAYERS,ScreenshotFeature.LAYER_CAPTURE,ScreenshotFeature.EXCLUSION_MASK)+
            value.layerRequired
        return value.copy(features=value.features-removed,reasons=value.reasons+removed.associateWith {
            "窗口图层契约不可用：${layerPreparation.exceptionOrNull()?.message}"
        })
    }
    /** Copy bounded handles under WMS lock; capture/Binder/encoding always happen after unlocking. */
    fun target(spec:ScreenshotSpec,caps:ScreenshotCapabilities):ScreenshotCaptureTarget {
        val info=displayInfo.invoke(displays,spec.displayId.toInt()) ?: error("目标显示屏不存在")
        val needsRoot=spec.excludeLayers.isNotEmpty() || spec.exclusionMask.isNotEmpty() ||
            (ScreenshotFeature.UID_FILTER in caps.layerRequired && spec.uidMode!=ScreenshotUidMode.ALL)
        val pair=if(needsRoot) {
            layerPreparation.getOrThrow().snapshot(spec.displayId.toInt(),spec.excludeLayers)
        } else null
        try { return ScreenshotCaptureTarget(tokens.token(spec.displayId.toInt(),info),pair?.first,pair?.second.orEmpty(),rotation=rotation.getInt(info),
            sourceWidth=width.getInt(info),sourceHeight=height.getInt(info)) }
        catch(t:Throwable) { throw ScreenshotCaptureTarget.AcquisitionException(ScreenshotCaptureTarget(null,pair?.first,pair?.second.orEmpty()),t) }
    }
    fun levels():List<DialogWindowLevel> = runCatching {
        val wm=local.invoke(null,type("com.android.server.wm.WindowManagerInternal")) ?: error("窗口服务不可用")
        val owner=field(wm.javaClass,"this\$0").get(wm)
        val policy=field(owner.javaClass,"mPolicy").get(owner)
        val policyType=runCatching { type("com.android.server.policy.WindowManagerPolicy") }
            .getOrElse { type("android.view.WindowManagerPolicy") }
        val method=runCatching { policyType.getMethod("getWindowLayerFromTypeLw",integer,Boolean::class.javaPrimitiveType,Boolean::class.javaPrimitiveType) }
            .getOrElse { policyType.getMethod("getWindowLayerFromTypeLw",integer,Boolean::class.javaPrimitiveType) }
        check(method.returnType==integer)
        ScreenshotAction.windowTypes.map { (t,n)->
            val layer=(if(method.parameterCount==2)method.invoke(policy,t,true) else method.invoke(policy,t,true,false)) as Int
            DialogWindowLevel(t,n,layer,t!=2035,if(t==2035)"需要无障碍服务专属 token" else "")
        }
    }.getOrElse { failure->ScreenshotAction.windowTypes.map { (t,n)->DialogWindowLevel(t,n,-1,false,failure.message ?: "无法读取实际窗口层级") } }
}
