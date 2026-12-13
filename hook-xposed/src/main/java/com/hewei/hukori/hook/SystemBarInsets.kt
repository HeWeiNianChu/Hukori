package com.hewei.hukori.hook

import android.graphics.Rect
import android.util.SparseArray
import com.hewei.hukori.model.SystemBar
import java.lang.reflect.Field

/** Values are copied before changing client/simulated state; raw providers remain system-owned. */
internal class SystemBarInsets(private val members: SystemBarMembers) {
    private val source = "android.view.InsetsSource"
    private val state = "android.view.InsetsState"
    private val getType = members.method(source, "getType", "int")
    private val publicType = members.optional(state, "toPublicType", "int", "int")
    private val getId = members.optional(source, "getId", "int")
    private val getFrame = members.method(source, "getFrame", "android.graphics.Rect")
    private val isVisible = members.method(source, "isVisible", "boolean")
    private val setFrame = members.optional(source, "setFrame", source, "android.graphics.Rect")
        ?: members.method(source, "setFrame", "void", "android.graphics.Rect")
    private val setVisible = members.optional(source, "setVisible", source, "boolean")
        ?: members.method(source, "setVisible", "void", "boolean")
    private val setVisibleFrame = members.optional(source, "setVisibleFrame", source, "android.graphics.Rect")
        ?: members.optional(source, "setVisibleFrame", "void", "android.graphics.Rect")
    private val sources = members.field(state, "mSources")
    private val stateCopy = members.type(state).getDeclaredConstructor(members.type(state), java.lang.Boolean.TYPE).apply { isAccessible = true }
    private val sourceCopy = members.type(source).getDeclaredConstructor(members.type(source)).apply { isAccessible = true }
    private val setState = members.method(state, "set", "void", state, "boolean")
    private val setCutout = members.optional(state, "setDisplayCutout", "void", "android.view.DisplayCutout")
    private val noCutout = setCutout?.let { members.field("android.view.DisplayCutout", "NO_CUTOUT").get(null) }
    private val removeSource = members.optional(state, "removeSource", "void", "int")
        ?: members.method(state, "removeSource", "boolean", "int")
    private val displayFrame = members.method(state, "getDisplayFrame", "android.graphics.Rect")
    private val empty by lazy { Rect() }
    private val cutout = members.optional(state, "getDisplayCutout", "android.view.DisplayCutout")
    private val cutoutInsets = cutout?.let { members.method("android.view.DisplayCutout", "getSafeInsets", "android.graphics.Rect") }
    val publicTypes: Boolean get() = getId != null
    init {
        check(getId != null || publicType != null || members.optionalField(state, "TYPE_TOP_BAR", "int") != null)
        check(sources.type.isArray || SparseArray::class.java.isAssignableFrom(sources.type) || Map::class.java.isAssignableFrom(sources.type)) { "system_bar_sources_layout" }
    }
    fun type(value: Any): Int {
        val raw = getType.invoke(value) as Int
        return if (publicTypes) raw else publicType?.invoke(null, raw) as? Int ?: when (raw) { 0 -> 1; 1 -> 2; 10 -> 8; else -> 0 }
    }
    fun internalType(value: Any): Int = getType.invoke(value) as Int
    fun bar(value: Any): SystemBar? = when (type(value)) { 1 -> SystemBar.STATUS; 2 -> SystemBar.NAVIGATION; else -> null }
    fun frame(value: Any): Rect = getFrame.invoke(value) as Rect
    fun visible(value: Any): Boolean = isVisible.invoke(value) as Boolean
    fun bounds(value: Any): Rect = displayFrame.invoke(value) as Rect
    fun sources(value: Any): List<Any> {
        val raw = sources.get(value)
        return when (raw) {
            is SparseArray<*> -> { check(raw.size() <= 256) { "system_bar_source_budget" }; (0 until raw.size()).mapNotNull { raw.valueAt(it) } }
            is Map<*, *> -> { check(raw.size <= 256); raw.values.filterNotNull() }
            is Array<*> -> { check(raw.size <= 256) { "system_bar_source_budget" }; raw.filterNotNull() }
            else -> error("system_bar_sources_unreadable")
        }
    }
    fun empty(value: Any, invisible: Boolean = false) {
        setFrame.invoke(value, empty)
        setVisibleFrame?.invoke(value, null)
        if (invisible) setVisible.invoke(value, false)
    }
    fun restoreFrame(value: Any, frame: Rect) { setFrame.invoke(value, frame) }
    fun visibility(value: Any, visible: Boolean) { setVisible.invoke(value, visible) }
    fun adjust(original: Any, hideStatus: Boolean, hideNavigation: Boolean, extend: Boolean): Any {
        if (!hideStatus && !hideNavigation && !extend) return original
        val copy = stateCopy.newInstance(original, true)
        adjustOwned(copy, hideStatus, hideNavigation, extend)
        return copy
    }
    fun adjustInPlace(state: Any, hideStatus: Boolean, hideNavigation: Boolean, extend: Boolean) {
        if (!hideStatus && !hideNavigation && !extend) return
        // Metrics/simulation outputs may share InsetsSource instances with raw gesture providers.
        // Replace their values from a private deep copy; never empty a borrowed source in place.
        val copy = stateCopy.newInstance(state, true)
        adjustOwned(copy, hideStatus, hideNavigation, extend)
        setState.invoke(state, copy, false)
    }
    fun emptyCopy(value: Any): Any = sourceCopy.newInstance(value).also { empty(it, true) }
    private fun adjustOwned(state: Any, hideStatus: Boolean, hideNavigation: Boolean, extend: Boolean) {
        sources(state).forEach { value ->
            val type = type(value)
            if (type == 1 && hideStatus || type == 2 && hideNavigation) empty(value, true)
            if (extend && type == 128) removeSource.invoke(state, getId?.invoke(value) ?: getType.invoke(value))
        }
        if (extend) setCutout?.invoke(state, noCutout)
    }
    fun safeInsets(state: Any): Rect? = cutout?.invoke(state)?.let { cutoutInsets?.invoke(it) as? Rect }
    fun canExtend(): Boolean = setCutout != null
    fun reserve(state: Any, bar: SystemBar): Boolean = sources(state).any { this.bar(it) == bar && !frame(it).isEmpty }
    fun observed(state: Any, bar: SystemBar): Pair<Boolean, Boolean>? {
        val found = sources(state).filter { this.bar(it) == bar }
        if (found.isEmpty()) return null
        return found.any { visible(it) } to found.any { !frame(it).isEmpty }
    }
}
