package com.hewei.hukori.hook

import android.util.SparseArray

/** Reads completed native Insets animation frames, including alpha and translated visible insets. */
internal class SystemBarAnimation(m: SystemBarMembers) {
    private val owner = "android.view.InsetsAnimationControlImpl"
    private val controls = m.field(owner, "mControls", "android.util.SparseArray")
    private val alpha = m.method(owner, "getCurrentAlpha", "float")
    private val current = m.method(owner, "getCurrentInsets", "android.graphics.Insets")
    private val edges = listOf("left", "top", "right", "bottom").map { m.field("android.graphics.Insets", it, "int") }
    private val leash = m.method("android.view.InsetsSourceControl", "getLeash", "android.view.SurfaceControl")
    private val same = m.method("android.view.SurfaceControl", "isSameSurface", "boolean", "android.view.SurfaceControl")
    private val valid = m.method("android.view.SurfaceControl", "isValid", "boolean")
    init { m.hook("animateInsets", m.method(owner, "applyChangeInsets", "boolean", "android.view.InsetsState")) }
    fun leashes(controller: Any): List<Any> {
        val values = controls.get(controller) as SparseArray<*>
        check(values.size() <= 32) { "系统栏动画源超过上限" }
        return (0 until values.size()).mapNotNull { index -> values.valueAt(index)?.let { leash.invoke(it) } }
    }
    fun same(first: Any, second: Any): Boolean = valid.invoke(first) == true && valid.invoke(second) == true &&
        (first === second || same.invoke(first, second) == true)
    fun visible(controller: Any, edge: Int): Boolean? {
        val value = current.invoke(controller) ?: return null
        val opacity = alpha.invoke(controller) as Float
        if (!opacity.isFinite()) return null
        return opacity > 0f && edges[edge].getInt(value) > 0
    }
}
