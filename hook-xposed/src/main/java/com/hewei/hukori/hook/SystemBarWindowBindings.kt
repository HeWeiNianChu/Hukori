package com.hewei.hukori.hook

import android.graphics.Rect
import android.os.Handler
import android.util.SparseArray
import com.hewei.hukori.model.SystemBar
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.Field
import java.lang.reflect.Method

/** Prepared signatures from the source/sample ledger, selected by structure, never SDK ranges. */
internal class SystemBarWindowBindings(val members: SystemBarMembers) {
    constructor(loader: ClassLoader) : this(SystemBarMembers(loader))
    val insets = SystemBarInsets(members)
    private val m = members
    private val root = m.field(WMS, "mRoot", WM + "RootWindowContainer")
    private val wmLock = m.method(WMS, "getWindowManagerLock", "java.lang.Object")
    private val wmHandler = m.field(WMS, "mH")
    private val display = m.method(WM + "RootWindowContainer", "getDisplayContent", DC, "int")
    val displayId = m.method(DC, "getDisplayId", "int")
    val windowDisplay = m.method(WS, "getDisplayContent", DC)
    val getPolicy = m.method(DC, "getDisplayPolicy", DP)
    val getInsetsPolicy = if (m.optionalType(IP) != null) m.method(DC, "getInsetsPolicy", IP) else null
    val getController = m.method(DC, "getInsetsStateController", ISC)
    val policyDisplay = m.field(DP, "mDisplayContent", DC)
    val providerDisplay = m.field(ISP, "mDisplayContent", DC)
    val controllerDisplay = m.field(ISC, "mDisplayContent", DC)
    val providerSource = m.field(ISP, "mSource", "android.view.InsetsSource")
    val providerWindow = m.optionalField(ISP, "mWin", WS) ?: m.field(ISP, "mWindowContainer", WM + "WindowContainer")
    val providerClient = m.field(ISP, "mClientVisible", "boolean")
    val providerServer = m.field(ISP, "mServerVisible", "boolean")
    val providerSourceFrame = m.optionalField(ISP, "mSourceFrame", "android.graphics.Rect")
    val providerOverrideFrames = m.optionalField(ISP, "mOverrideFrames", "android.util.SparseArray")
    val providerImeFrame = m.optionalField(ISP, "mImeOverrideFrame", "android.graphics.Rect")
    private val providers = m.optionalField(ISC, "mProviders") ?: m.field(ISC, "mControllers")
    private val rawState = m.optional(ISC, "getRawInsetsState", "android.view.InsetsState")
    private val stateField = if (rawState == null) m.field(ISC, "mState", "android.view.InsetsState") else null
    val statusWindow = m.field(DP, "mStatusBar", WS)
    val navWindow = m.field(DP, "mNavigationBar", WS)
    val shadeWindow = m.optionalField(DP, "mNotificationShade", WS)
    private val imeWindow = m.optionalField(DC, "mInputMethodWindow", WS)
    private val getImeWindow = if (imeWindow == null) m.method(DC, "getImeWindow", WS) else null
    val focusWindow = m.field(DC, "mCurrentFocus", WS)
    val policyInsetsDisplay = if (getInsetsPolicy != null) m.field(IP, "mDisplayContent", DC) else null
    val displayFrames = m.field(DC, "mDisplayFrames", DF)
    val cutoutSafe = m.field(DF, "mDisplayCutoutSafe", "android.graphics.Rect")
    val unrestricted = m.field(DF, "mUnrestricted", "android.graphics.Rect")
    val frameInsets = m.optionalField(DF, "mInsetsState", "android.view.InsetsState")
    private val stableFrame = m.optionalField(DF, "mStable", "android.graphics.Rect")
    private val rotation = m.field(DF, "mRotation", "int")
    private val decorInfo = m.optional(DP, "getDecorInsetsInfo", DP + "\$DecorInsets\$Info", "int", "int", "int")
    private val decorRects = decorInfo?.let { method -> listOf("mConfigInsets", "mNonDecorInsets", "mOverrideConfigInsets", "mOverrideNonDecorInsets")
        .mapNotNull { m.optionalField(method.returnType.name, it, "android.graphics.Rect") } }.orEmpty()
    val windowAttrs = m.field(WS, "mAttrs", "android.view.WindowManager\$LayoutParams")
    val frame = m.optional(WS, "getFrame", "android.graphics.Rect") ?: m.method(WS, "getFrameLw", "android.graphics.Rect")
    val visible = m.method(WS, "isVisible", "boolean")
    private val animator = m.field(WS, "mWinAnimator", WM + "WindowStateAnimator")
    private val surfaceShown = m.method(WM + "WindowStateAnimator", "getShown", "boolean")
    private val surfaceAlpha = m.field(WM + "WindowStateAnimator", "mShownAlpha", "float")
    private val parentContainer = m.method(WM + "WindowContainer", "getParent", WM + "WindowContainer")
    private val surfaceAnimator = m.field(WM + "WindowContainer", "mSurfaceAnimator", WM + "SurfaceAnimator")
    private val surfaceAnimating = m.method(WM + "SurfaceAnimator", "isAnimating", "boolean")
    private val surfaceAnimationType = m.optional(WM + "SurfaceAnimator", "getAnimationType", "int")
    val windowInsets = m.optional(WS, "getInsetsState", "android.view.InsetsState", "boolean")
        ?: m.optional(WS, "getInsetsState", "android.view.InsetsState")
    val dispatchInsets = m.optional(ISC, "getInsetsForDispatch", "android.view.InsetsState", WS)
    val policyVisible = m.optional(WS, "isLegacyPolicyVisibility", "boolean") ?: m.method(WS, "isVisibleByPolicy", "boolean")
    val available = m.method(WS, "wouldBeVisibleIfPolicyIgnored", "boolean")
    val providerControlTarget = if (getInsetsPolicy != null) m.field(ISP, "mControlTarget", ICT) else null
    val show = m.optional(WS, "show", "boolean", "boolean", "boolean")
        ?: m.optional(WS, "showLw", "boolean", "boolean", "boolean") ?: m.method(WS, "showLw", "boolean", "boolean")
    val hide = m.optional(WS, "hide", "boolean", "boolean", "boolean")
        ?: m.optional(WS, "hideLw", "boolean", "boolean", "boolean") ?: m.method(WS, "hideLw", "boolean", "boolean")
    val setClientVisible = m.method(ISP, "setClientVisible", "void", "boolean")
    val setServerVisible = m.method(ISP, "setServerVisible", "void", "boolean")
    val providerPostLayout = m.optional(ISP, "onPostLayout", "void") ?: m.method(ISP, "onPostLayout", "boolean")
    val updateSourceFrame = m.optional(ISP, "updateSourceFrame", "void", "android.graphics.Rect")
        ?: m.optional(ISP, "updateSourceFrame", "void")
    val frameVisibility = m.optional(ISP, "updateSourceFrameForServerVisibility", "void")
    val updateVisibility = m.method(ISP, "updateVisibility", "void")
    val layoutNeeded = m.method(DC, "setLayoutNeeded", "void")
    val traversal = m.method(WMS, "requestTraversal", "void")
    val notifyInsets = m.method(ISC, "notifyInsetsChanged", "void")
    val configuration = m.optional(DC, "sendNewConfiguration", "boolean") ?: m.method(DC, "sendNewConfiguration", "void")
    val attributes = m.optional(DP, "updateSystemBarAttributes", "void")
        ?: m.optional(DP, "updateSystemUiVisibilityLw", "boolean")
        ?: m.method(DP, "updateSystemUiVisibilityLw", "int")
    val isKeyguard = m.optional(DP, "isKeyguardShowing", "boolean")
    val isOccluded = m.optional(DP, "isKeyguardOccluded", "boolean")
    val decor = m.optionalField(DP, "mDecorInsets")
    val invalidateDecor = decor?.let { m.method(it.type.name, "invalidate", "void") }
    val keepDecor = if (decor != null) m.optional(DP, "shouldKeepCurrentDecorInsets", "boolean") else null
    val controlTarget = m.optionalType(ICT)
    private val animatingTypes = controlTarget?.let { m.optional(ICT, "getAnimatingTypes", "int") }
    val animation = if (controlTarget != null) SystemBarAnimation(m) else null
    val nativeTarget = if (controlTarget != null) SystemBarNativeTarget(m) else null
    val providerControl = if (controlTarget != null) m.field(ISP, "mControl", "android.view.InsetsSourceControl") else null
    private val barWindow = IP + "\$BarWindow"
    val barWindowPolicy = if (getInsetsPolicy != null) m.field(barWindow, "this\$0", IP) else null
    val barWindowId = if (getInsetsPolicy != null) m.field(barWindow, "mId", "int") else null
    val abortTransient = if (getInsetsPolicy != null) m.method(IP, "abortTransient", "void") else null
    val policyFocused = if (getInsetsPolicy != null) m.field(IP, "mFocusedWin", WS) else null
    val updateTargets = if (getInsetsPolicy != null) m.method(IP, "updateBarControlTarget", "void", WS) else null
    val transient = if (getInsetsPolicy != null) m.method(IP, "isTransient", "boolean", "int") else null
    val showingTransient = if (getInsetsPolicy != null) m.field(IP, "mShowingTransientTypes") else null
    val hidingTransient = if (getInsetsPolicy != null) m.optionalField(IP, "mHidingTransientTypes", "int") else null
    val transientTarget = if (getInsetsPolicy != null) listOf("mShowingTransientControlTarget", "mTransientControlTarget", "mDummyControlTarget")
        .firstNotNullOfOrNull { m.optionalField(IP, it, ICT) } ?: error("system_bar_transient_target") else null
    val showingTarget = if (getInsetsPolicy != null) m.optionalField(IP, "mShowingPermanentControlTarget", ICT)
        ?: m.optionalField(IP, "mPermanentControlTarget", ICT) else null
    val hidingTarget = if (getInsetsPolicy != null) m.optionalField(IP, "mHidingPermanentControlTarget", ICT) else null
    val fakeArgument = getInsetsPolicy != null && m.optional(IP, "getFakeControlTarget", ICT, WS, ICT) == null
    val intArraySize = showingTransient?.takeIf { it.type.name == "android.util.IntArray" }?.let { m.method(it.type.name, "size", "int") }
    val intArrayGet = intArraySize?.let { m.method("android.util.IntArray", "get", "int", "int") }
    val getControl = controlTarget?.let { m.method(ISP, "getControl", "android.view.InsetsSourceControl", ICT) }
    val getLeash = controlTarget?.let { m.method("android.view.InsetsSourceControl", "getLeash", "android.view.SurfaceControl") }
    val pendingTransaction = controlTarget?.let { m.method(DC, "getPendingTransaction", "android.view.SurfaceControl\$Transaction") }
    val scheduleAnimation = controlTarget?.let { m.method(DC, "scheduleAnimation", "void") }
    val transactionAlpha = controlTarget?.let { m.method("android.view.SurfaceControl\$Transaction", "setAlpha", "android.view.SurfaceControl\$Transaction", "android.view.SurfaceControl", "float") }
    val transactionShow = controlTarget?.let { m.method("android.view.SurfaceControl\$Transaction", "show", "android.view.SurfaceControl\$Transaction", "android.view.SurfaceControl") }
    val transactionHide = controlTarget?.let { m.method("android.view.SurfaceControl\$Transaction", "hide", "android.view.SurfaceControl\$Transaction", "android.view.SurfaceControl") }
    val hooks: Map<String, Method>
    val legacy: SystemBarLegacyBindings?
    init {
        check(Handler::class.java.isAssignableFrom(wmHandler.type))
        m.hook("show", show); m.hook("hide", hide)
        m.hook("serverVisible", setServerVisible); m.hook("clientVisible", setClientVisible)
        m.hook("providerPostLayout", providerPostLayout)
        updateSourceFrame?.let { m.hook("sourceFrame", it) }
        m.hook("sourceVisibility", updateVisibility)
        frameVisibility?.let { m.hook("sourceServerFrame", it) }
        m.hook("postLayout", m.method(ISC, "onPostLayout", "void"))
        m.hook("policyLayout", m.optional(DP, "finishPostLayoutPolicyLw", "void") ?: m.method(DP, "finishPostLayoutPolicyLw", "int"))
        m.hook("removeDisplay", m.method(DC, "removeImmediately", "void"))
        if (getInsetsPolicy != null) {
            (m.optional(IP, "startAnimation", "void", "boolean", "java.lang.Runnable", "android.view.InsetsState")
                ?: m.optional(IP, "startAnimation", "void", "boolean", "java.lang.Runnable"))
                ?.let { m.hook("prepareTransient", it) }
            m.hook("barVisible", m.method(barWindow, "setVisible", "void", "boolean"))
            for ((id, name) in listOf("statusTarget" to "getStatusControlTarget", "navigationTarget" to "getNavControlTarget")) {
                val inner = m.optional(IP, name + "Inner", ICT, WS, "boolean")
                m.hook(id, inner ?: m.optional(IP, name, ICT, WS, "boolean")
                    ?: m.optional(IP, name, ICT, WS, "boolean", "int[]")
                    ?: m.method(IP, name, ICT, WS))
            }
            m.hook("updateTargets", requireNotNull(updateTargets))
            val simulated = m.optional(ISP, "createSimulatedSource", "android.view.InsetsSource", DF, "android.graphics.Rect")
                ?: m.optional(ISP, "createSimulatedSource", "android.view.InsetsSource", DF, WM + "WindowFrames")
            simulated?.let { m.hook("simulatedSource", it) }
            windowInsets?.let { m.hook("windowInsets", it) }
            m.optional(IP, "getInsetsForWindowMetrics", "void", WM + "WindowToken", "android.view.InsetsState")?.let { m.hook("metricsInsets", it) }
            m.optional(IP, "getInsetsForWindowMetrics", "android.view.InsetsState", "android.view.WindowManager\$LayoutParams")?.let { m.hook("metricsResult", it) }
            m.optional(IP, "onAnimatingTypesChanged", "void", ICT, "int", "int")?.let { m.hook("animation", it) }
            val showTransient = m.optional(IP, "showTransient", "void", "int", "boolean")
                ?: m.optional(IP, "showTransient", "void", "android.util.IntArray", "boolean")
                ?: m.optional(IP, "showTransient", "void", "android.util.IntArray")
                ?: m.optional(IP, "showTransient", "int", "android.util.IntArray")
                ?: m.optional(IP, "showTransient", "void", "int[]", "boolean")
                ?: m.method(IP, "showTransient", "void", "int[]")
            m.hook("showTransient", showTransient)
            m.hook("hideTransient", m.method(IP, "hideTransient", "void"))
            m.hook("abortTransient", requireNotNull(abortTransient))
        }
        dispatchInsets?.let { m.hook("dispatchInsets", it) }
        (m.optional(DP, "simulateLayoutDisplay", "void", DF)
            ?: m.optional(DP, "simulateLayoutDisplay", "void", DF, "android.util.SparseArray")
            ?: m.optional(DP, "simulateLayoutDisplay", "void", DF, "android.view.InsetsState", "android.util.SparseArray"))?.let { m.hook("simulateDisplay", it) }
        if (m.optional(DP, "beginLayoutLw", "void", DF, "int") == null)
            m.hook("layoutWindow", m.method(DP, "layoutWindowLw", "void", WS, WS, DF))
        keepDecor?.let { m.hook("keepDecor", it) }
        legacy = if (m.optional(DP, "beginLayoutLw", "void", DF, "int") != null) SystemBarLegacyBindings(m) else null
        hooks = m.verifyHooks()
    }
    fun manager(): Any {
        val type = m.type("android.os.ServiceManager")
        val target = type.getDeclaredMethod("getService", String::class.java).invoke(null, "window")
        return target?.takeIf { m.type(WMS).isInstance(it) } ?: throw CapabilityUnavailable("系统栏需要当前进程内的窗口服务")
    }
    fun lock(wms: Any): Any = requireNotNull(wmLock.invoke(wms))
    fun handler(wms: Any): Handler = wmHandler.get(wms) as Handler
    fun display(wms: Any, id: Int): Any? = display.invoke(root.get(wms), id)
    fun id(dc: Any): Int = displayId.invoke(dc) as Int
    fun imeWindow(dc: Any): Any? = imeWindow?.get(dc) ?: getImeWindow?.invoke(dc)
    fun policy(dc: Any): Any = requireNotNull(getPolicy.invoke(dc))
    fun controller(dc: Any): Any = requireNotNull(getController.invoke(dc))
    fun insetsPolicy(dc: Any): Any? = getInsetsPolicy?.invoke(dc)
    fun raw(dc: Any): Any = controller(dc).let { requireNotNull(rawState?.invoke(it) ?: stateField!!.get(it)) }
    fun window(dc: Any, bar: SystemBar): Any? = (if (bar == SystemBar.STATUS) statusWindow else navWindow).get(policy(dc))
    fun providers(dc: Any): List<Any> = when (val raw = providers.get(controller(dc))) {
        is SparseArray<*> -> { check(raw.size() <= 256); (0 until raw.size()).mapNotNull { raw.valueAt(it) } }
        is Map<*, *> -> { check(raw.size <= 256); raw.values.filterNotNull() }
        else -> error("system_bar_providers_layout")
    }
    fun windowVisibility(win: Any, visible: Boolean) {
        val call = if (visible) show else hide
        if (call.parameterCount == 2) call.invoke(win, false, true) else call.invoke(win, false)
    }
    fun surfaceVisible(win: Any): Boolean {
        val anim = requireNotNull(animator.get(win))
        return surfaceShown.invoke(anim) == true && surfaceAlpha.getFloat(anim) > 0f
    }
    fun attached(win: Any): Boolean = parentContainer.invoke(win) != null
    fun target(provider: Any): Any? = providerControlTarget?.get(provider)
    fun clientAnimating(dc: Any, bar: SystemBar): Boolean {
        val get = animatingTypes ?: return false
        return providers(dc).any { provider -> insets.bar(requireNotNull(providerSource.get(provider))) == bar &&
            providerControlTarget?.get(provider)?.let { target ->
                m.type(WS).isInstance(target) && (get.invoke(target) as Int) and (if (bar == SystemBar.STATUS) 1 else 2) != 0
            } == true }
    }
    /** Parent animations can move/fade an otherwise shown window outside the display. */
    fun hasUnobservedParentAnimation(win: Any): Boolean {
        var current: Any? = win
        var count = 0
        while (current != null) {
            check(++count <= 64) { "系统栏父窗口层级超过上限" }
            val animator = requireNotNull(surfaceAnimator.get(current))
            if (surfaceAnimating.invoke(animator) == true && surfaceAnimationType?.invoke(animator) != 32) return true
            current = parentContainer.invoke(current)
        }
        return false
    }
    fun deliveredInsets(dc: Any): Any {
        val win = focusWindow.get(dc) ?: throw CapabilityUnavailable("显示屏还没有可读取布局的前台窗口")
        return requireNotNull(when {
            windowInsets?.parameterCount == 1 -> windowInsets.invoke(win, false)
            windowInsets != null -> windowInsets.invoke(win)
            else -> dispatchInsets!!.invoke(controller(dc), win)
        })
    }
    fun stableReservation(dc: Any, bar: SystemBar, preserveCutout: Boolean = true): Boolean? {
        val frames = displayFrames.get(dc)
        val full = unrestricted.get(frames) as Rect
        val safe = cutoutSafe.get(frames) as Rect
        fun distance(high: Int, low: Int) = (high.toLong() - low.toLong()).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        val physical = if(preserveCutout) Rect(distance(safe.left, full.left), distance(safe.top, full.top),
            distance(full.right, safe.right), distance(full.bottom, safe.bottom)) else Rect()
        val values = if (decorInfo != null) {
            val info = decorInfo.invoke(policy(dc), rotation.getInt(frames), full.width(), full.height())
            decorRects.map { it.get(info) as Rect }
        } else stableFrame?.let { field -> (field.get(frames) as Rect).let {
            listOf(Rect(it.left - full.left, it.top - full.top, full.right - it.right, full.bottom - it.bottom))
        } }.orEmpty()
        if (values.isEmpty()) return null
        val nav = if (bar == SystemBar.NAVIGATION) window(dc, bar)?.let { frame.invoke(it) as Rect } else null
        return values.any { value ->
            if (bar == SystemBar.STATUS) value.top > physical.top
            else if (nav == null || nav.width() >= nav.height()) value.bottom > physical.bottom
            else if (nav.left <= full.left) value.left > physical.left else value.right > physical.right
        }
    }
    fun transient(dc: Any, bar: SystemBar): Boolean {
        val policy = insetsPolicy(dc) ?: return legacy?.transient(this, dc, bar) == true
        val bits = showingTransient!!.get(policy)
        val mask = if (bar == SystemBar.STATUS) 1 else 2
        return if (bits is Int) bits and mask != 0 || (hidingTransient?.getInt(policy) ?: 0) and mask != 0
            else (0 until (intArraySize!!.invoke(bits) as Int)).any {
                intArrayGet!!.invoke(bits, it) == (if (bar == SystemBar.STATUS) 0 else 1)
            }
    }
    companion object {
        const val WM = "com.android.server.wm."
        const val WMS = WM + "WindowManagerService"
        const val WS = WM + "WindowState"
        const val DC = WM + "DisplayContent"
        const val DP = WM + "DisplayPolicy"
        const val DF = WM + "DisplayFrames"
        const val ISC = WM + "InsetsStateController"
        const val ISP = WM + "InsetsSourceProvider"
        const val IP = WM + "InsetsPolicy"
        const val ICT = WM + "InsetsControlTarget"
    }
}
