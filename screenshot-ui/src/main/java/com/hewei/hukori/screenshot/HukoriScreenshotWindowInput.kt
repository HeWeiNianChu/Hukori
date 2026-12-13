package com.hewei.hukori.screenshot

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import java.lang.reflect.Proxy

/** These attributes belong only to our privileged screenshot windows, never the underlying app. */
@SuppressLint("BlockedPrivateApi", "SoonBlockedPrivateApi") // system_server is the production presenter; permission is checked before use.
internal object HukoriScreenshotWindowInput {
    private class Trust {
        val params = WindowManager.LayoutParams::class.java
        val setter = runCatching { params.getDeclaredMethod("setTrustedOverlay").apply { isAccessible = true } }.getOrNull()
        val flags = runCatching { params.getDeclaredField("privateFlags").apply { isAccessible = true } }.getOrNull()
        val bit = runCatching { params.getDeclaredField("PRIVATE_FLAG_TRUSTED_OVERLAY").apply { isAccessible = true }.getInt(null) }.getOrNull()
    }
    private val trust by lazy { Trust() }

    fun prepare(context: Context, params: WindowManager.LayoutParams) {
        com.hewei.hukori.ipc.HukoriWindowCapture.prepareScreenshotWindow(context, params)
        // View.alpha does not control InputDispatcher's obscuring opacity. S+ also clamps
        // untrusted NOT_TOUCHABLE alert windows to 0.8, making even an opaque bitmap translucent.
        val contract = trust
        if (contract.setter != null || (contract.flags != null && contract.bit != null)) {
            check(context.checkSelfPermission("android.permission.INTERNAL_SYSTEM_WINDOW") == PackageManager.PERMISSION_GRANTED) {
                "截图反馈宿主缺少可信窗口权限"
            }
            if (contract.setter != null) contract.setter.invoke(params)
            else contract.flags!!.setInt(params, contract.flags.getInt(params) or contract.bit!!)
        } else check(Build.VERSION.SDK_INT < 31) { "当前系统的可信截图窗口接口不可用" }
        params.alpha = 1f
    }
}

/** AOSP screenshot's internal-insets contract, resolved once and confined to one owned ViewRoot. */
@SuppressLint("BlockedPrivateApi", "SoonBlockedPrivateApi") // Same privileged presenter, with exact AOSP signatures and fail-closed input.
internal class HukoriScreenshotTouchRegion(
    private val view: View,
    private val fill: (Region) -> Unit,
    private val computed: () -> Unit,
    private val failed: (Throwable) -> Unit,
) : AutoCloseable {
    private class Contract {
        val listener = Class.forName("android.view.ViewTreeObserver\$OnComputeInternalInsetsListener")
        val info = Class.forName("android.view.ViewTreeObserver\$InternalInsetsInfo")
        val add = ViewTreeObserver::class.java.getDeclaredMethod("addOnComputeInternalInsetsListener", listener).apply { isAccessible = true }
        val remove = ViewTreeObserver::class.java.getDeclaredMethod("removeOnComputeInternalInsetsListener", listener).apply { isAccessible = true }
        val setInsets = info.getDeclaredMethod("setTouchableInsets", Int::class.javaPrimitiveType).apply { isAccessible = true }
        val region = info.getDeclaredField("touchableRegion").apply { isAccessible = true }
        val content = info.getDeclaredField("contentInsets").apply { isAccessible = true }
        val visible = info.getDeclaredField("visibleInsets").apply { isAccessible = true }
        val regionMode = info.getDeclaredField("TOUCHABLE_INSETS_REGION").apply { isAccessible = true }.getInt(null)
    }
    companion object { private val contract by lazy { Contract() } }
    private var closed = false
    private var broken = false
    private val callback = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(contract.listener)) { proxy, method, args ->
        when (method.name) {
            "onComputeInternalInsets" -> {
                try {
                    val info = requireNotNull(args?.single())
                    contract.setInsets.invoke(info, contract.regionMode)
                    (contract.content.get(info) as Rect).setEmpty()
                    (contract.visible.get(info) as Rect).setEmpty()
                    val region = contract.region.get(info) as Region
                    region.setEmpty()
                    if (!closed && !broken) { fill(region); computed() }
                } catch (error: Throwable) {
                    if (!broken) { broken = true; failed(error.cause ?: error) }
                }
                null
            }
            "equals" -> proxy === args?.firstOrNull()
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "HukoriScreenshotTouchRegion"
            else -> null
        }
    }
    init { contract.add.invoke(view.viewTreeObserver, callback) }
    override fun close() {
        if (closed) return
        // Retain the callback if platform removal fails, so explicit retirement can try again.
        val observer = view.viewTreeObserver
        if (observer.isAlive) contract.remove.invoke(observer, callback)
        closed = true
    }
}
