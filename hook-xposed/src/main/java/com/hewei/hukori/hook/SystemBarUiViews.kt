package com.hewei.hukori.hook

import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.SystemBarRequest
import com.hewei.hukori.runtime.SystemBarScenes
import java.util.IdentityHashMap

/** Only SystemUI-owned status rows/reservations; application views never enter this collection. */
internal class SystemBarUiViews(private val b: SystemBarViewAccess, val display: Int) : AutoCloseable {
    enum class Part { ROW, TOP_MARGIN, TILE_MARGIN, TOP_PADDING, LEGACY_HEADER }
    class Entry(val view: View, val part: Part) {
        val visibility = SystemBarOwnedValue(view.visibility)
        val height = SystemBarOwnedValue(view.layoutParams?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT)
        val minimum = SystemBarOwnedValue(view.minimumHeight)
        val padding = SystemBarOwnedValue(view.paddingTop)
        val margin = SystemBarOwnedValue((view.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0)
        var params: ViewGroup.LayoutParams? = view.layoutParams
        val active get() = visibility.active || height.active || minimum.active || padding.active || margin.active
        fun capture() {
            visibility.authored(view.visibility); minimum.authored(view.minimumHeight); padding.authored(view.paddingTop)
            view.layoutParams?.let { lp ->
                height.authored(lp.height, lp !== params)
                if (lp is ViewGroup.MarginLayoutParams) margin.authored(lp.topMargin, lp !== params)
                params = lp
            }
        }
    }
    private val entries = IdentityHashMap<View, Entry>()
    private val tree = java.util.Collections.newSetFromMap(IdentityHashMap<View, Boolean>())
    private var roots: List<View> = emptyList()
    private var shade: View? = null
    private var missing: String? = null
    private var control: SystemBarUiControl? = null
    private var scenes = SystemBarScenes()
    var writing = false; private set
    fun entry(view: View): Entry? = entries[view]
    fun entryViews(): Set<View> = entries.keys
    fun treeViews(): Set<View> = tree
    fun rootViews(): List<View> = roots
    private inline fun write(block: () -> Unit) {
        val before = writing; writing = true
        try { block() } finally { writing = before }
    }
    fun <T> frameworkSetter(block: () -> T): T {
        val before = writing; writing = true
        return try { block() } finally { writing = before }
    }
    fun updateRoots(all: List<View>, shadeRoot: View?) {
        val next = all.filter { it.display?.displayId == display && it.isAttachedToWindow }
        val retained = java.util.Collections.newSetFromMap(IdentityHashMap<View, Boolean>())
        next.forEach { root -> b.walk(root) { retained.add(it) } }
        write {
            var failure: Throwable? = null
            entries.entries.toList().forEach { (view, entry) -> if (view !in retained) {
                try { restore(entry); entries.remove(view) } catch (t: Throwable) {
                    if (failure == null) failure = t else failure!!.addSuppressed(t)
                }
            } }
            failure?.let { throw it }
        }
        tree.clear(); tree.addAll(retained)
        roots = next; shade = shadeRoot
        fun add(view: View?, part: Part) {
            if (view != null && view in retained) {
                val entry = entries.getOrPut(view) { Entry(view, part) }
                check(entry.part == part) { "系统状态行布局角色不唯一" }
            }
        }
        val context = shadeRoot?.context ?: next.firstOrNull()?.context
        if (context != null) {
            fun find(name: String): List<View> {
                val id = b.id(context, name)
                return if (id == 0) emptyList() else next.mapNotNull { it.findViewById<View>(id) }
            }
            find("keyguard_header").forEach { add(it, Part.ROW) }
            val separateHeaders = find("split_shade_status_bar")
            separateHeaders.forEach { add(it, Part.ROW) }
            retained.forEach { view ->
                // Newer QuickStatusBarHeader is tiles-only. Only field-proven status-row layouts
                // receive this transform; the tile panel itself stays visible.
                if (b.quickClass?.isInstance(view) == true && b.quickRows.isNotEmpty()) {
                    val rows = b.quickRows.mapNotNull { b.fieldView(it, view) }
                    if (rows.isNotEmpty()) {
                        rows.forEach { add(it, Part.ROW) }
                        add(view, Part.LEGACY_HEADER)
                        add(b.fieldView(b.legacyQuickTiles, view), Part.TILE_MARGIN)
                    }
                }
                if (b.qsClass?.isInstance(view) == true)
                    add(b.fieldView(b.qsScroll, view) ?: b.fieldView(b.qsPanel, view), Part.TOP_PADDING)
            }
            if (separateHeaders.isNotEmpty()) find("qs_frame").forEach { add(it, Part.TOP_MARGIN) }
        }
        missing = if (shadeRoot != null && entries.values.none { it.part == Part.ROW })
            "尚未确认此 SystemUI 的锁屏/通知状态行布局" else null
    }
    fun configure(value: SystemBarUiControl?, valueScenes: SystemBarScenes) {
        control = value; scenes = valueScenes; apply()
    }
    /** Physical cutout is independent of the user's EXTEND choice and adjusted client Insets. */
    private fun physicalSafeTop(): Int = roots.maxOfOrNull {
        if (Build.VERSION.SDK_INT >= 29) it.display?.cutout?.safeInsetTop ?: 0
        else if (Build.VERSION.SDK_INT >= 28) it.rootWindowInsets?.displayCutout?.safeInsetTop ?: 0 else 0
    } ?: 0
    private fun safeTop(): Int = if (control?.statusSpec?.cutout == SystemBarCutout.EXTEND) 0 else physicalSafeTop()
    private fun hide(): Boolean = control?.let {
        it.status == SystemBarMode.HIDE && !it.transientStatus &&
            SystemBarRequest(SystemBarMode.HIDE, it.statusSpec).effective(scenes) == SystemBarMode.HIDE
    } == true
    fun apply() {
        val hide = hide(); val safe = safeTop()
        write {
            var failure: Throwable? = null
            entries.values.forEach { entry -> try {
                entry.capture()
                if (!hide) restore(entry) else when (entry.part) {
                    Part.ROW -> {
                        entry.visibility.force(View.GONE) { if (entry.view.visibility != it) entry.view.visibility = it }
                        forceHeight(entry, 0); forceMinimum(entry, 0)
                    }
                    Part.TOP_MARGIN -> forceMargin(entry, safe)
                    Part.TILE_MARGIN -> forceMargin(entry, 0)
                    Part.TOP_PADDING -> forcePadding(entry, safe)
                    Part.LEGACY_HEADER -> {
                        val tile = b.fieldView(b.legacyQuickTiles, entry.view)
                            ?: error("SystemUI 快捷开关布局尚未建立")
                        val tileHeight = maxOf(tile.measuredHeight, tile.layoutParams?.height ?: 0)
                        forceHeight(entry, tileHeight + safe + entry.view.paddingBottom)
                        forceMinimum(entry, tileHeight + safe); forcePadding(entry, safe)
                    }
                }
            } catch (t: Throwable) { if (failure == null) failure = t else failure!!.addSuppressed(t) } }
            failure?.let { throw it }
        }
    }
    private fun height(entry: Entry, value: Int) {
        val lp = requireNotNull(entry.view.layoutParams)
        if (lp.height != value) { lp.height = value; entry.view.layoutParams = lp }
        entry.params = lp
    }
    private fun margin(entry: Entry, value: Int) {
        val lp = entry.view.layoutParams as? ViewGroup.MarginLayoutParams ?: error("SystemUI 顶部边距不可读")
        if (lp.topMargin != value) { lp.topMargin = value; entry.view.layoutParams = lp }
        entry.params = lp
    }
    private fun padding(entry: Entry, value: Int) {
        val v = entry.view
        if (v.paddingTop != value) {
            if (v.isPaddingRelative) v.setPaddingRelative(v.paddingStart, value, v.paddingEnd, v.paddingBottom)
            else v.setPadding(v.paddingLeft, value, v.paddingRight, v.paddingBottom)
        }
    }
    private fun minimum(entry: Entry, value: Int) { if (entry.view.minimumHeight != value) entry.view.minimumHeight = value }
    private fun forceHeight(entry: Entry, value: Int) = entry.height.force(value) { height(entry, it) }
    private fun forceMargin(entry: Entry, value: Int) = entry.margin.force(value) { margin(entry, it) }
    private fun forcePadding(entry: Entry, value: Int) = entry.padding.force(value) { padding(entry, it) }
    private fun forceMinimum(entry: Entry, value: Int) = entry.minimum.force(value) { minimum(entry, it) }
    private fun restore(entry: Entry) {
        entry.capture()
        val restores = SystemBarRestorations()
        restores.remember { entry.visibility.restore { if (entry.view.visibility != it) entry.view.visibility = it } }
        restores.remember { entry.height.restore { height(entry, it) } }
        restores.remember { entry.minimum.restore { minimum(entry, it) } }
        restores.remember { entry.padding.restore { padding(entry, it) } }
        restores.remember { entry.margin.restore { margin(entry, it) } }
        restores.restore()?.let { throw it }
    }
    /** Called only for an identity-matched view, on main, before Android's setter. */
    fun authored(entry: Entry, id: String, args: Array<Any?>) {
        if (!entry.active) return
        when (id) {
            "viewVisibility" -> if (entry.visibility.active) {
                entry.visibility.authored(args[0] as Int, true); args[0] = View.GONE
            }
            "viewMinimum" -> if (entry.minimum.active) {
                entry.minimum.authored(args[0] as Int, true)
                args[0] = if (entry.part == Part.ROW) 0 else entry.view.minimumHeight
            }
            "viewPadding", "viewPaddingRelative" -> if (entry.padding.active) {
                entry.padding.authored(args[1] as Int, true); args[1] = safeTop()
            }
            "viewLayout" -> {
                val lp = args[0] as ViewGroup.LayoutParams
                entry.height.authored(lp.height, lp !== entry.params)
                if (entry.height.active) lp.height = if (entry.part == Part.ROW) 0 else entry.view.layoutParams.height
                if (lp is ViewGroup.MarginLayoutParams) {
                    entry.margin.authored(lp.topMargin, lp !== entry.params)
                    if (entry.margin.active) lp.topMargin = if (entry.part == Part.TILE_MARGIN) 0 else safeTop()
                }
                entry.params = lp
            }
        }
    }
    /** Framework resource writers must see authored geometry rather than our temporary values. */
    fun restoreForFramework() = write {
        var failure: Throwable? = null
        entries.values.forEach { try { restore(it) } catch (t: Throwable) {
            if (failure == null) failure = t else failure!!.addSuppressed(t)
        } }
        failure?.let { throw it }
    }
    private fun ancestorsShown(view: View): Boolean {
        var parent = view.parent; var count = 0
        while (parent is View) {
            if (++count > 128 || parent.visibility != View.VISIBLE || parent.alpha <= 0f || parent.scaleX == 0f || parent.scaleY == 0f) return false
            parent = parent.parent
        }
        return (view.rootView.layoutParams as? WindowManager.LayoutParams)?.alpha != 0f
    }
    private fun ancestorsLaidOut(view: View): Boolean {
        var parent = view.parent; var count = 0
        while (parent is View) {
            // INVISIBLE and alpha zero still occupy space. Only GONE removes a layout.
            if (++count > 128 || parent.visibility == View.GONE) return false
            parent = parent.parent
        }
        return true
    }
    fun observe(): Triple<Boolean?, Boolean?, String?> {
        missing?.let { return Triple(null, null, it) }
        if (shade != null && entries.values.none { it.part == Part.ROW }) return Triple(null, null, "SystemUI 状态行尚未建立")
        val region = Rect()
        val visible = entries.values.any { e -> e.part == Part.ROW && e.view.let { v ->
            v.isAttachedToWindow && v.isShown && v.alpha > 0f && v.scaleX != 0f && v.scaleY != 0f &&
                ancestorsShown(v) && v.getGlobalVisibleRect(region) && !region.isEmpty
        } }
        val activeScene = scenes.lockscreen || scenes.notifications
        val safe = physicalSafeTop()
        val reserve = activeScene && entries.values.any { entry ->
            val v = entry.view
            if (!v.isAttachedToWindow || v.visibility == View.GONE || !ancestorsLaidOut(v)) false else when (entry.part) {
                Part.ROW -> v.measuredHeight > 0
                Part.TOP_MARGIN, Part.TILE_MARGIN -> ((v.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0) > safe
                Part.TOP_PADDING -> v.paddingTop > safe
                Part.LEGACY_HEADER -> {
                    val tile = b.fieldView(b.legacyQuickTiles, v)
                    v.measuredHeight > (tile?.measuredHeight ?: 0) + safe + v.paddingBottom
                }
            }
        }
        return Triple(visible, reserve, null)
    }
    override fun close() {
        restoreForFramework()
        entries.clear(); tree.clear(); roots = emptyList(); shade = null; control = null
    }
}
