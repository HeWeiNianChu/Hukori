package com.hewei.hukori.hook

import java.lang.reflect.Modifier

/** Exact no-window target contracts from AOSP 11–16 and the supplied 12/13/Color/HyperOS DEX. */
internal object SystemBarTargetContract {
    private val window = "com.android.server.wm.WindowState"
    private val token = "android.view.inputmethod.ImeTracker\$Token"
    private val shapes = mapOf(
        "getWindow" to listOf(listOf(window)),
        "getWindowToken" to listOf(listOf("android.os.IBinder")),
        "canShowTransient" to listOf(listOf("boolean")),
        "isRequestedVisible" to listOf(listOf("boolean", "int")),
        "getRequestedVisibility" to listOf(listOf("boolean", "int")),
        "getRequestedVisibleTypes" to listOf(listOf("int")),
        "getAnimatingTypes" to listOf(listOf("int")),
        "notifyInsetsControlChanged" to listOf(listOf("void"), listOf("void", "int")),
        "showInsets" to listOf(listOf("void", "int", "boolean"), listOf("void", "int", "boolean", token), listOf("void", "int", token)),
        "hideInsets" to listOf(listOf("void", "int", "boolean"), listOf("void", "int", "boolean", token), listOf("void", "int", token)),
        "setAnimatingTypes" to listOf(listOf("void", "int", token)),
        "setImeInputTargetRequestedVisibility" to listOf(listOf("void", "boolean"), listOf("void", "boolean", token)),
        "setInsetsDebugLogState" to listOf(listOf("void", "boolean")),
        "dumpDebug" to listOf(listOf("void", "android.util.proto.ProtoOutputStream", "long")),
    )
    fun check(type: Class<*>) {
        require(type.isInterface)
        type.methods.filterNot { Modifier.isStatic(it.modifiers) }.forEach { method ->
            val signature = listOf(SystemSourceMethods.typeName(method.returnType)) + method.parameterTypes.map(SystemSourceMethods::typeName)
            check(signature in shapes[method.name].orEmpty()) { "系统栏控制目标含未核对的签名：${method.name}$signature" }
        }
    }
}
