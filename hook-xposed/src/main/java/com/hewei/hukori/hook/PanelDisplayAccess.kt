package com.hewei.hukori.hook

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.IBinder
import android.view.Display
import com.hewei.hukori.discovery.SystemMethodQuery
import java.lang.reflect.Method
import java.lang.reflect.Modifier

internal interface PanelDisplayPort {
    val setPower:Method
    val uiHandler:Handler
    fun main():PanelDisplayAccess.Main?
}

/** Read-only main-panel access shared with the final-mode observer. */
internal class PanelDisplayAccess(context: Context, private val loader: ClassLoader):PanelDisplayPort {
    data class Main(val physicalId: Long, val token: IBinder, val initialMode: Int?)
    private val displays = requireNotNull(context.getSystemService(DisplayManager::class.java))
    private val methods = SystemSourceMethods(loader)
    private val surface by lazy { Class.forName("android.view.SurfaceControl", false, loader) }
    override val setPower: Method by lazy {
        methods.service(SystemMethodQuery("panel.commit/1", surface.name, "setDisplayPowerMode", "void",
            listOf(listOf("android.os.IBinder", "int"))))
    }
    override val uiHandler: Handler by lazy {
        Class.forName("com.android.server.UiThread", false, loader).getDeclaredMethod("getHandler").invoke(null) as Handler
    }
    private val addressType by lazy { Class.forName("android.view.DisplayAddress", false, loader) }
    // Intentional Hook/framework contract lookup; existing preparation failure/optional handling stays active.
    private val address by lazy {
        @android.annotation.SuppressLint("BlockedPrivateApi")
        val resolved = Display::class.java.getDeclaredMethod("getAddress").apply { isAccessible = true }
        resolved
    }
    private val physicalId: (Any) -> Long by lazy {
        // New layouts declare the getter on DisplayAddress, dispatching to the
        // actual Physical/StablePhysical instance. Older layouts keep it on Physical.
        val baseGetter = try { addressType.getDeclaredMethod("getPhysicalDisplayId") } catch (_: NoSuchMethodException) { null }
        val physical = if (baseGetter == null) Class.forName("android.view.DisplayAddress\$Physical", false, loader) else addressType
        val getter = baseGetter ?: try { physical.getDeclaredMethod("getPhysicalDisplayId") } catch (_: NoSuchMethodException) { null }
        if (getter != null) {
            check(getter.returnType == Long::class.javaPrimitiveType && !Modifier.isStatic(getter.modifiers)) { "物理屏幕地址方法签名不符" }
            getter.isAccessible = true
            val read: (Any) -> Long = { value -> check(physical.isInstance(value)) { "主屏幕缺少物理地址" }; getter.invoke(value) as Long }
            read
        } else {
            val field = SystemSourceMethods.field(physical, "mPhysicalDisplayId", "long")
            check(!Modifier.isStatic(field.modifiers)) { "物理屏幕地址字段归属不符" }
            val read: (Any) -> Long = { value -> check(physical.isInstance(value)) { "主屏幕缺少物理地址" }; field.getLong(value) }
            read
        }
    }
    private val displayType by lazy { Display::class.java.getDeclaredMethod("getType").apply { isAccessible = true } }
    private val physicalToken by lazy {
        val modern = try {
            Class.forName("com.android.server.display.DisplayControl", false, loader)
                .getDeclaredMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType!!)
        } catch (_: ClassNotFoundException) { null } catch (_: NoSuchMethodException) { null }
        val owner = modern?.declaringClass ?: surface
        val query = SystemMethodQuery("panel.token/1", owner.name, "getPhysicalDisplayToken", "android.os.IBinder", listOf(listOf("long")))
        methods.service(query).also { check(Modifier.isStatic(it.modifiers)) { "物理屏幕 token 方法归属不符" } }
    }
    override fun main(): Main? {
        val display = displays.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        check(displayType.invoke(display) == 1) { "默认显示不是内置物理屏幕" }
        val value = address.invoke(display)
        check(addressType.isInstance(value)) { "主屏幕缺少物理地址" }
        val id = physicalId(requireNotNull(value))
        check(id != -1L) { "主屏幕没有有效物理地址" }
        val token = physicalToken.invoke(null, id) as? IBinder ?: error("主物理屏幕已离线")
        val mode = when (display.state) { 1 -> 0; 2, 5 -> 2; 3 -> 1; 4 -> 3; 6 -> 4; else -> null }
        return Main(id, token, mode)
    }
}
