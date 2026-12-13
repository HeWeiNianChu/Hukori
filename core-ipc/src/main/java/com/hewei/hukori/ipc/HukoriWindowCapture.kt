package com.hewei.hukori.ipc

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.view.View
import android.view.WindowManager
import java.lang.reflect.Modifier

/** Exact AOSP window contracts, chosen before attaching an owned window; no SDK/ROM whitelist. */
@SuppressLint("BlockedPrivateApi", "SoonBlockedPrivateApi")
object HukoriWindowCapture {
    private class RootSurface {
        val type = Class.forName("android.view.ViewRootImpl")
        val surface = Class.forName("android.view.SurfaceControl")
        val root = View::class.java.getDeclaredMethod("getViewRootImpl").apply { isAccessible = true }
        val control = type.getMethod("getSurfaceControl").also { check(it.returnType == surface) }
        val valid = surface.getMethod("isValid").also { check(it.returnType == Boolean::class.javaPrimitiveType) }
        init { check(HukoriSurfaceCommit.available) { "缺少独立 Surface 事务的完成契约" } }
    }
    private class DirectDialog(val root: RootSurface) {
        val transaction = Class.forName("android.view.SurfaceControl\$Transaction")
        val skip = transaction.getMethod("setSkipScreenshot", root.surface, Boolean::class.javaPrimitiveType)
        val callback = Class.forName("android.view.ViewRootImpl\$SurfaceChangedCallback")
        init {
            check(callback.isInterface)
            check(skip.returnType == transaction && !Modifier.isStatic(skip.modifiers))
            root.type.getMethod("addSurfaceChangedCallback", callback)
            root.type.getMethod("removeSurfaceChangedCallback", callback)
        }
    }
    private class LegacyMetadata {
        private val params = WindowManager.LayoutParams::class.java
        private val flags = params.getDeclaredField("privateFlags").apply { isAccessible = true }
        private val bit = params.getDeclaredField("PRIVATE_FLAG_IS_ROUNDED_CORNERS_OVERLAY").apply { isAccessible = true }.getInt(null)
        init {
            check(flags.type == Integer.TYPE && bit != 0)
            // WMS maps this flag to the SF metadata value; never set LayoutParams.type to it.
            val surface = Class.forName("android.view.SurfaceControl")
            check(surface.getField("WINDOW_TYPE_DONT_SCREENSHOT").getInt(null) == 441731)
            // Confirm the creation-time windowType/ownerUid metadata layout, not only a flag name.
            val create = surface.getDeclaredMethod("nativeCreate", Class.forName("android.view.SurfaceSession"),
                String::class.java, Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE,
                java.lang.Long.TYPE, Integer.TYPE, Integer.TYPE)
            check(create.returnType == java.lang.Long.TYPE && Modifier.isStatic(create.modifiers))
        }
        fun apply(params: WindowManager.LayoutParams) { flags.setInt(params, flags.getInt(params) or bit) }
        fun contains(params: WindowManager.LayoutParams) = flags.getInt(params) and bit != 0
    }
    private val root by lazy { runCatching { RootSurface() } }
    private val dialog by lazy { runCatching { DirectDialog(root.getOrThrow()) } }
    private val legacy by lazy { runCatching { LegacyMetadata() } }
    val directSurfaceAvailable: Boolean get() = root.isSuccess
    val dialogSurfaceAvailable: Boolean get() = dialog.isSuccess || legacy.isSuccess

    fun requireScreenshotWindow(displayId: Int, application: Boolean) {
        if (directSurfaceAvailable) return
        check(legacy.isSuccess) { "当前平台缺少窗口截图排除参数与独立 Surface 完成契约" }
        check(!application) { "旧窗口截图排除参数需要系统窗口权限，应用框选宿主不能使用" }
        check(displayId == 0) { "此窗口截图排除参数只在主显示屏显示窗口" }
    }
    @Suppress("DEPRECATION")
    private fun requireLegacyHost(context: Context) {
        check(context.checkSelfPermission("android.permission.INTERNAL_SYSTEM_WINDOW") == PackageManager.PERMISSION_GRANTED) {
            "窗口截图排除参数需要系统窗口权限"
        }
        check(context.getSystemService(WindowManager::class.java).defaultDisplay.displayId == 0) {
            "此窗口截图排除参数只在主显示屏显示窗口"
        }
    }
    /** Returns whether the caller must install the direct Surface replacement listener. */
    fun prepareDialog(context: Context, params: WindowManager.LayoutParams): Boolean {
        if (dialog.isSuccess) return true
        val contract = legacy.getOrElse { error("当前平台没有已核对的窗口截图排除参数") }
        requireLegacyHost(context)
        contract.apply(params)
        return false
    }
    fun prepareScreenshotWindow(context: Context, params: WindowManager.LayoutParams) {
        if (directSurfaceAvailable) return
        val contract = legacy.getOrElse { error("当前平台缺少窗口截图排除参数与独立 Surface 完成契约") }
        requireLegacyHost(context)
        contract.apply(params)
    }
    fun hasCreationExclusion(view: View): Boolean {
        val params = view.layoutParams as? WindowManager.LayoutParams ?: return false
        return legacy.getOrNull()?.contains(params) == true
    }
    fun surface(view: View): Any {
        val contract = root.getOrThrow()
        val owner = contract.root.invoke(view) ?: error("窗口 Surface 尚未就绪")
        return requireNotNull(contract.control.invoke(owner)).also {
            check(contract.valid.invoke(it) == true) { "窗口 Surface 已失效" }
        }
    }
    fun skipScreenshot(transaction: Any, surface: Any) { dialog.getOrThrow().skip.invoke(transaction, surface, true) }
}
