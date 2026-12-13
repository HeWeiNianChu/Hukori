package com.hewei.hukori.hook

import android.graphics.Rect
import com.hewei.hukori.model.SystemBar
import com.hewei.hukori.hook.SystemBarWindowBindings.Companion.DF
import com.hewei.hukori.hook.SystemBarWindowBindings.Companion.DP
import com.hewei.hukori.hook.SystemBarWindowBindings.Companion.WM
import com.hewei.hukori.hook.SystemBarWindowBindings.Companion.WS
import java.lang.reflect.Field

/** Pre-WindowLayout geometry. Keep real bar windows sized so native edge gestures still work. */
internal class SystemBarLegacyBindings(private val m: SystemBarMembers) {
    private val rectNames = listOf("mStable", "mStableFullscreen", "mDock", "mCurrent", "mContent",
        "mSystem", "mRestricted", "mRestrictedOverscan", "mVoiceContent")
    private val frames = rectNames.mapNotNull { m.optionalField(DF, it, "android.graphics.Rect") }
    private val unrestricted = m.field(DF, "mUnrestricted", "android.graphics.Rect")
    private val safe = m.field(DF, "mDisplayCutoutSafe", "android.graphics.Rect")
    val cutout = m.field(DF, "mDisplayCutout")
    val noCutout = m.field(cutout.type.name, "NO_CUTOUT").get(null)
    private val statusController = m.field(DP, "mStatusBarController")
    private val navController = m.field(DP, "mNavigationBarController")
    private val transient = m.method(WM + "BarController", "isTransientShowing", "boolean")
    val statusHeight = m.field(DP, "mStatusBarHeightForRotation", "int[]")
    val navSizes = listOf("mNavigationBarHeightForRotationDefault", "mNavigationBarHeightForRotationInCarMode",
        "mNavigationBarWidthForRotationDefault", "mNavigationBarWidthForRotationInCarMode").mapNotNull {
        m.optionalField(DP, it, "int[]")
    }
    init {
        check(navSizes.isNotEmpty()) { "system_bar_legacy_navigation_dimensions" }
        m.hook("legacyLayout", m.method(DP, "beginLayoutLw", "void", DF, "int"))
        m.hook("legacyWindow", m.method(DP, "layoutWindowLw", "void", WS, WS, DF))
        m.hook("legacyFlags", m.method(WM + "PolicyControl", "getWindowFlags", "int", WS, "android.view.WindowManager\$LayoutParams"))
        m.hook("legacyUiFlags", m.method(WM + "PolicyControl", "getSystemUiVisibility", "int", WS, "android.view.WindowManager\$LayoutParams"))
        listOf("getConfigDisplayWidth", "getConfigDisplayHeight", "getNonDecorDisplayWidth", "getNonDecorDisplayHeight").forEach {
            m.hook("legacy.$it", m.method(DP, it, "int", "int", "int", "int", "int", "android.view.DisplayCutout"))
        }
        for (name in listOf("getStableInsetsLw", "getNonDecorInsetsLw")) m.optional(DP, name, "void", "int", "int", "int", "android.view.DisplayCutout", "android.graphics.Rect")?.let { m.hook("legacy.$name", it) }
        m.hook("legacyStable", m.method(DP, "convertNonDecorInsetsToStableInsets", "void", "android.graphics.Rect", "int"))
    }
    fun transient(b: SystemBarWindowBindings, dc: Any, bar: SystemBar): Boolean =
        transient.invoke((if (bar == SystemBar.STATUS) statusController else navController).get(b.policy(dc))) as Boolean

    /** Restore only the removed bar's edge, preserving keyboard and other independent insets. */
    fun adjust(displayFrames: Any, bar: SystemBar, barFrame: Rect, extend: Boolean) {
        val full = unrestricted.get(displayFrames) as Rect
        val cutoutSafe = safe.get(displayFrames) as Rect
        val target = Rect(full)
        if (!extend) target.intersect(cutoutSafe)
        frames.forEach { field ->
            val value = field.get(displayFrames) as Rect
            if (bar == SystemBar.STATUS) {
                if (value.top >= full.top && value.top <= barFrame.bottom) value.top = target.top
            } else if (barFrame.width() >= barFrame.height()) {
                if (value.bottom >= barFrame.top) value.bottom = target.bottom
            } else if (barFrame.left <= full.left) {
                if (value.left <= barFrame.right) value.left = target.left
            } else {
                if (value.right >= barFrame.left) value.right = target.right
            }
        }
    }
    fun overrideSizes(policy: Any, status: Boolean, navigation: Boolean, restores: SystemBarRestorations) {
        val fields = (if (status) listOf(statusHeight) else emptyList()) + (if (navigation) navSizes else emptyList())
        fields.forEach { field ->
            val value = field.get(policy) as IntArray
            restores.remember { field.set(policy, value) }
            field.set(policy, IntArray(value.size))
        }
    }
}
