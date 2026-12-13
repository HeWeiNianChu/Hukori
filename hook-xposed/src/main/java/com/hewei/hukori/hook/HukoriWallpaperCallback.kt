package com.hewei.hukori.hook

import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicReference

/** One operation's AIDL completion, usable by a local service or a remote Binder proxy. */
internal class HukoriWallpaperCallback(private val contract: Contract, complete: () -> Unit) : AutoCloseable {
    class Contract(loader: ClassLoader) {
        val type: Class<*> = loader.loadClass("android.app.IWallpaperManagerCallback")
        private val stub = loader.loadClass("android.app.IWallpaperManagerCallback\$Stub")
        val changed: Int
        val colors: Int?
        init {
            check(type.isInterface && IInterface::class.java.isAssignableFrom(type))
            check(stub.classLoader === type.classLoader && Binder::class.java.isAssignableFrom(stub))
            check(type.getMethod("onWallpaperChanged").returnType == Void.TYPE)
            changed = transaction("onWallpaperChanged")
            val colorMethod = type.methods.filter { it.name == "onWallpaperColorsChanged" }
            check(colorMethod.size <= 1)
            colors = colorMethod.singleOrNull()?.let {
                check(it.returnType == Void.TYPE && it.parameterTypes.map { parameter -> parameter.name } ==
                    listOf("android.app.WallpaperColors", "int", "int"))
                transaction(it.name)
            }
            check(colors == null || changed != colors)
            check(type.methods.all { method ->
                when (method.name) {
                    "asBinder" -> method.parameterCount == 0 && method.returnType == IBinder::class.java
                    "onWallpaperChanged" -> method.parameterCount == 0 && method.returnType == Void.TYPE
                    "onWallpaperColorsChanged" -> colors != null
                    else -> false
                }
            }) { "壁纸回调包含未验证的方法" }
        }
        private fun transaction(name: String): Int {
            val field = stub.getDeclaredField("TRANSACTION_$name").apply { isAccessible = true }
            check(field.type == Int::class.javaPrimitiveType && Modifier.isStatic(field.modifiers))
            return field.getInt(null).also { check(it in IBinder.FIRST_CALL_TRANSACTION..IBinder.LAST_CALL_TRANSACTION) }
        }
    }
    private val destination = AtomicReference<(() -> Unit)?>(complete)
    private fun deliver() { destination.getAndSet(null)?.invoke() }
    val binder: Binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) { reply?.writeString(contract.type.name); return true }
            if (code != contract.changed && code != contract.colors) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(contract.type.name)
            if (code == contract.changed) {
                require(data.dataAvail() == 0) { "壁纸完成回调包含未知参数" }
                deliver()
            }
            // Color notifications do not complete a setWallpaper operation; do not decode a bitmap/color payload.
            return true
        }
    }
    val api: Any = Proxy.newProxyInstance(contract.type.classLoader, arrayOf(contract.type)) { self, method, args ->
        when (method.name) {
            "asBinder" -> binder
            "onWallpaperChanged" -> { deliver(); null }
            "onWallpaperColorsChanged" -> null
            "equals" -> self === args?.firstOrNull()
            "hashCode" -> System.identityHashCode(self)
            "toString" -> "HukoriWallpaperCompletion"
            else -> error("未知壁纸完成回调：${method.name}")
        }
    }.also { binder.attachInterface(it as IInterface, contract.type.name) }
    override fun close() { destination.set(null) }
}
