package com.hewei.hukori.hook

import android.graphics.Region
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.hewei.hukori.discovery.SystemDexResolver
import com.hewei.hukori.discovery.SystemMethodDescriptor
import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method

/** Prepared once, before installing anything. No member enumeration on the event/read path. */
internal class SystemScreenBindings(loader: ClassLoader, hasMatrix: Boolean) {
    val managerClass: Class<*> = Class.forName(ScreenSourceContracts.manager, false, loader)
    val magnification = ScreenMagnificationFields(Class.forName("android.view.MagnificationSpec", false, loader))
    private val fields = HashMap<String, Field>()
    private val calls = HashMap<String, Method>()
    val hooks: Map<String, Method>
    val hasUid: Boolean
    val cookieState: Boolean
    val legacyWindows = managerClass.declaredFields.none { it.name == "mA11yWindowManager" }
    val delegatedEvents = managerClass.declaredMethods.none { it.name == "dispatchAccessibilityEventLocked" &&
        it.returnType == Void.TYPE && it.parameterTypes.contentEquals(arrayOf(AccessibilityEvent::class.java)) }
    private val proxyTracking: Boolean
    private val proxyField: Field?
    private val deviceField: Field?
    private val isProxied: Method?
    private val legacyCallback: Constructor<*>?
    private val regionGetter: Method?
    private val displayGetter: Method?
    private val displayResolver: Method?

    init {
        fun type(name: String): Class<*> = when(name) {
            "void" -> Void.TYPE; "int" -> Integer.TYPE; "boolean" -> java.lang.Boolean.TYPE; "long" -> java.lang.Long.TYPE
            else -> Class.forName(name, false, loader)
        }
        fun field(owner: String, name: String, expected: String): Field = type(owner).getDeclaredField(name).apply {
            check(SystemSourceMethods.typeName(this.type) == expected) { "screen_field：$owner#$name 类型不符" }
            isAccessible = true; fields[name] = this
        }
        fun method(owner: String, name: String, result: String, vararg parameters: String): Method =
            type(owner).getDeclaredMethod(name, *parameters.map(::type).toTypedArray()).apply {
                check(SystemSourceMethods.typeName(returnType) == result) { "screen_result：$owner#$name 返回类型不符" }
                isAccessible = true; calls[name] = this
            }
        fun optionalMethod(owner: String, name: String, result: String, vararg parameters: String): Method? =
            try { method(owner, name, result, *parameters) } catch(_: NoSuchMethodException) { null }
        val m = ScreenSourceContracts.manager; val w = ScreenSourceContracts.windows
        val s = if(legacyWindows) ScreenSourceContracts.legacyState else ScreenSourceContracts.state
        val r = if(legacyWindows) ScreenSourceContracts.legacyRemote else ScreenSourceContracts.remote
        val c = ScreenSourceContracts.client
        field(m, "mLock", "java.lang.Object")
        field(m, "mGlobalClients", "android.os.RemoteCallbackList")
        field(s, "mUserClients", "android.os.RemoteCallbackList")
        field(c, "mCallback", ScreenSourceContracts.callback)
        field(c, "mPackageNames", "java.lang.String[]")
        hasUid = type(c).declaredFields.any { it.name == "mUid" }
        if(hasUid) field(c, "mUid", "int")
        field(r, "mConnection", ScreenSourceContracts.connection)
        field(r, "mPackageName", "java.lang.String")
        method(m, "getUserStateLocked", s, "int")
        if(legacyWindows) method(s, "getClientState", "int") else method(m, "getClientStateLocked", "int", s)
        method(m, "computeRelevantEventTypesLocked", "int", s, c)
        method(m, "updateWindowsForAccessibilityCallbackLocked", "void", s)
        if(hasMatrix) method(m, "getWindowTransformationMatrixAndMagnificationSpec", "android.util.Pair", "int")
        else method(m, "getCompatibleMagnificationSpecLocked", "android.view.MagnificationSpec", "int")
        if(legacyWindows) {
            field(m, "mSecurityPolicy", ScreenSourceContracts.legacyPolicy)
            field(ScreenSourceContracts.legacyPolicy, "mWindows", "java.util.List")
            field(m, "mWindowsForAccessibilityCallback", ScreenSourceContracts.legacyWindowCallback)
            field(m, "mWindowManagerService", "com.android.server.wm.WindowManagerInternal")
            legacyCallback = type(ScreenSourceContracts.legacyWindowCallback).getDeclaredConstructor(managerClass).apply {
                check(declaringClass.classLoader === managerClass.classLoader); isAccessible = true
            }
            method("com.android.server.wm.WindowManagerInternal", "setWindowsForAccessibilityCallback", "void",
                "com.android.server.wm.WindowManagerInternal\$WindowsForAccessibilityCallback")
            method(ScreenSourceContracts.legacyPolicy, "computePartialInteractiveRegionForWindowLocked", "boolean", "int", "android.graphics.Region")
            method(m, "getConnectionLocked", r, "int")
            method(m, "findWindowTokenLocked", "android.os.IBinder", "int")
            proxyTracking = false
            displayResolver = null
        } else {
            legacyCallback = null
            field(m, "mA11yWindowManager", w)
            method(w, "getWindowListLocked", "java.util.List", "int")
            method(w, "computePartialInteractiveRegionForWindowLocked", "boolean", "int", "android.graphics.Region")
            method(w, "getConnectionLocked", r, "int", "int")
            method(w, "getWindowTokenForUserAndWindowIdLocked", "android.os.IBinder", "int", "int")
            val displayMethods = listOfNotNull(
                optionalMethod(w, "getDisplayIdByUserIdAndWindowId", "int", "int", "int"),
                optionalMethod(w, "getDisplayIdByUserIdAndWindowIdLocked", "int", "int", "int"))
            check(displayMethods.size == 1) { "screen_display：需要唯一的窗口显示屏映射方法" }
            displayResolver = displayMethods.single()
            val tracking = ScreenSourceContracts.selectLayout(type(w).declaredMethods.map(::descriptor), w,
                "startTrackingWindows", "void", ScreenSourceContracts.trackingLayouts)
            proxyTracking = tracking.parameters.size == 2
            method(w, tracking.name, tracking.result, *tracking.parameters.toTypedArray())
        }
        if(delegatedEvents) field(m, "mUiAutomationManager", ScreenSourceContracts.automation)
        regionGetter = optionalMethod("android.view.accessibility.AccessibilityWindowInfo", "getRegionInScreen", "void", "android.graphics.Region")
        displayGetter = optionalMethod("android.view.accessibility.AccessibilityEvent", "getDisplayId", "int")
        method(ScreenSourceContracts.callback, "setState", "void", "int")
        method(ScreenSourceContracts.callback, "setRelevantEventTypes", "void", "int")
        method("android.os.RemoteCallbackList", "beginBroadcast", "int")
        method("android.os.RemoteCallbackList", "getBroadcastCookie", "java.lang.Object", "int")
        method("android.os.RemoteCallbackList", "finishBroadcast", "void")
        method("android.view.accessibility.AccessibilityRecord", "getSourceNodeId", "long")
        // Modern AMS excludes proxy-device clients in the same state-dispatch lambda.
        proxyField = managerClass.declaredFields.singleOrNull { it.name == "mProxyManager" }?.apply { isAccessible = true }
        deviceField = if(proxyField != null) field(c, "mDeviceId", "int") else null
        isProxied = proxyField?.type?.getDeclaredMethod("isProxyedDeviceId", Integer.TYPE)?.apply {
            check(returnType == java.lang.Boolean.TYPE); isAccessible = true
        }
        val files = listOf(File("/system/framework/services.jar"))
        val expectedLoader = managerClass.classLoader
        check(expectedLoader != null && files.all { it.canonicalPath in SystemSourceMethods.loadedPaths(expectedLoader) }) {
            "screen_loader：services DEX 不属于实际系统加载器"
        }
        val resolver = SystemDexResolver(File("/data/system/hukori/device/system-dex-cache"))
        val resolved = HashMap<SystemMethodDescriptor, Method>()
        val queries = ScreenSourceContracts.hooks(legacyWindows, delegatedEvents)
        val found = resolver.locateAll(queries.values.toList(), files, Build.FINGERPRINT) {
            resolved[it.descriptor] = it.descriptor.resolve(loader, expectedLoader)
        }
        hooks = queries.mapValues { (_, query) -> resolved.getValue(found.getValue(query).getOrThrow().descriptor) }
        cookieState = hooks.getValue("state").parameterTypes[1] == Any::class.java
    }

    fun field(target: Any, name: String): Any? = fields.getValue(name).get(target)
    fun call(target: Any, name: String, vararg args: Any?): Any? = calls.getValue(name).invoke(target, *args)
    fun clientState(service: Any, state: Any): Int = if(legacyWindows) call(state, "getClientState") as Int
        else call(service, "getClientStateLocked", state) as Int
    private fun windowOwner(service: Any) = requireNotNull(field(service, if(legacyWindows) "mSecurityPolicy" else "mA11yWindowManager"))
    fun supportsDisplay(display: Int) = !legacyWindows || display == Display.DEFAULT_DISPLAY
    fun windowList(service: Any, display: Int): List<AccessibilityWindowInfo> {
        check(supportsDisplay(display)) { "当前旧窗口接口只提供默认显示屏的交互窗口" }
        val owner = windowOwner(service)
        return (if(legacyWindows) field(owner, "mWindows") else call(owner, "getWindowListLocked", display))
            .let { it as? List<*> }?.filterIsInstance<AccessibilityWindowInfo>().orEmpty()
    }
    fun connection(service: Any, user: Int, window: Int) = if(legacyWindows) call(service, "getConnectionLocked", window)
        else call(windowOwner(service), "getConnectionLocked", user, window)
    fun token(service: Any, user: Int, window: Int) = if(legacyWindows) call(service, "findWindowTokenLocked", window)
        else call(windowOwner(service), "getWindowTokenForUserAndWindowIdLocked", user, window)
    fun region(service: Any, info: AccessibilityWindowInfo, bounds: android.graphics.Rect): Region = Region(bounds).also { region ->
        regionGetter?.invoke(info, region)
        call(windowOwner(service), "computePartialInteractiveRegionForWindowLocked", info.id, region)
    }
    fun eventOwner(service: Any): Any = if(delegatedEvents) requireNotNull(field(service, "mUiAutomationManager")) else service
    fun eventDisplay(service: Any, user: Int, event: AccessibilityEvent): Int? {
        (displayGetter?.invoke(event) as? Int)?.takeIf { it >= 0 }?.let { return it }
        if(!legacyWindows) return (requireNotNull(displayResolver).invoke(windowOwner(service), user, event.windowId) as Int).takeIf { it >= 0 }
        return Display.DEFAULT_DISPLAY.takeIf { windowList(service, it).any { window -> window.id == event.windowId } }
    }
    fun startTracking(service: Any, displays: Set<Int>) {
        if(legacyWindows) return // The legacy update hook owns creation and the original owns teardown.
        val owner = windowOwner(service)
        displays.forEach { display ->
            if(proxyTracking) call(owner, "startTrackingWindows", display, false) else call(owner, "startTrackingWindows", display)
        }
    }
    /** Called under AMS.mLock. Borrow an existing callback; create only when no owner has one. */
    fun ensureLegacyTracking(service: Any) {
        if(field(service, "mWindowsForAccessibilityCallback") != null) return
        val callback = requireNotNull(legacyCallback).newInstance(service)
        fields.getValue("mWindowsForAccessibilityCallback").set(service, callback)
        // Keep the field until the original update path has assessed other services' demand,
        // including on registration failure. It alone decides whether to unregister/clear.
        call(requireNotNull(field(service, "mWindowManagerService")), "setWindowsForAccessibilityCallback", callback)
    }
    fun proxyClient(service: Any, client: Any): Boolean = proxyField?.get(service)?.let { proxy ->
        isProxied!!.invoke(proxy, deviceField!!.getInt(client)) as Boolean
    } ?: false

    companion object {
        private fun descriptor(method: Method) = SystemMethodDescriptor(method.declaringClass.name, method.name,
            method.parameterTypes.map(SystemSourceMethods::typeName), SystemSourceMethods.typeName(method.returnType))
    }
}
