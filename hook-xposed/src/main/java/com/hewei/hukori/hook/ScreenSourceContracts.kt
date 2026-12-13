package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.discovery.SystemMethodQuery

/** Complete source profiles selected by the loaded contracts, never by an Android allowlist. */
internal object ScreenSourceContracts {
    const val manager = "com.android.server.accessibility.AccessibilityManagerService"
    const val state = "com.android.server.accessibility.AccessibilityUserState"
    const val client = "$manager\$Client"
    const val windows = "com.android.server.accessibility.AccessibilityWindowManager"
    const val remote = "$windows\$RemoteAccessibilityConnection"
    const val callback = "android.view.accessibility.IAccessibilityManagerClient"
    const val connection = "android.view.accessibility.IAccessibilityInteractionConnection"
    const val nodeCallback = "android.view.accessibility.IAccessibilityInteractionConnectionCallback"
    const val legacyState = "$manager\$UserState"
    const val legacyRemote = "$manager\$RemoteAccessibilityConnection"
    const val legacyPolicy = "$manager\$SecurityPolicy"
    const val legacyWindowCallback = "$manager\$WindowsForAccessibilityCallback"
    const val automation = "com.android.server.accessibility.UiAutomationManager"
    fun hooks(legacy: Boolean, delegatedEvents: Boolean) = linkedMapOf(
        "addClient" to query("addClient", "long", listOf(callback, "int")),
        "computeRelevantEventTypesLocked" to query("computeRelevantEventTypesLocked", "int", listOf(if(legacy) legacyState else state, client)),
        "state" to SystemMethodQuery("screen.state/2", manager, "lambda\$sendStateToClients\$", "void",
            listOf(listOf("int", callback), listOf("int", "java.lang.Object")), namePrefix = true,
            invokes = listOf(SystemMethodDescriptor(callback, "setState", listOf("int"), "void"))),
        "dispatchAccessibilityEventLocked" to if(delegatedEvents)
            SystemMethodQuery("screen.validatedEventDelegate/1", automation, "sendAccessibilityEventLocked", "void",
                listOf(listOf("android.view.accessibility.AccessibilityEvent")))
            else query("dispatchAccessibilityEventLocked", "void", listOf("android.view.accessibility.AccessibilityEvent")),
        "addAccessibilityInteractionConnection" to SystemMethodQuery("screen.addAccessibilityInteractionConnection/4", manager,
            "addAccessibilityInteractionConnection", "int", listOf(
                listOf("android.view.IWindow", connection, "java.lang.String", "int"),
                listOf("android.view.IWindow", "android.os.IBinder", connection, "java.lang.String", "int"))),
        "stopTrackingWindows" to if(legacy) query("updateWindowsForAccessibilityCallbackLocked", "void", listOf(legacyState))
            else SystemMethodQuery("screen.windows/2", windows, "stopTrackingWindows", "void", listOf(listOf("int"))),
    )
    private fun query(name: String, result: String, parameters: List<String>) =
        SystemMethodQuery("screen.$name/3", manager, name, result, listOf(parameters))

    val legacyFind = listOf("long", "android.graphics.Region", "int", nodeCallback, "int", "int", "long", "android.view.MagnificationSpec", "android.os.Bundle")
    val matrixFind = legacyFind.dropLast(1) + listOf("float[]", "android.os.Bundle")
    val findLayouts = listOf(legacyFind, matrixFind)
    val trackingLayouts = listOf(listOf("int"), listOf("int", "boolean"))

    fun selectLayout(actual: Collection<SystemMethodDescriptor>, owner: String, name: String, result: String,
        parameters: List<List<String>>): SystemMethodDescriptor {
        val found = actual.filter { it.owner == owner && it.name == name && it.result == result && it.parameters in parameters }
        check(found.size == 1) { "screen_signature：$owner#$name 需要唯一完整签名，实际 ${found.size}" }
        return found.single()
    }
}
