package com.hewei.hukori.hook

import android.content.Context
import android.view.View
import android.view.ViewGroup
import java.lang.reflect.Field
import java.lang.reflect.Method

/** Preparation-only discovery in SystemUI's existing Dependency/DumpManager registries. */
internal class SystemBarUiBindings(val m: SystemBarMembers) : SystemBarViewAccess {
    constructor(loader: ClassLoader) : this(SystemBarMembers(loader))
    private val dependency = m.field("com.android.systemui.Dependency", "sDependency")
    private val dependencies = m.field("com.android.systemui.Dependency", "mDependencies")
    private val dumpManager = m.optionalField("com.android.systemui.Dependency", "mDumpManager")
    private val dumpEntries = dumpManager?.let { m.optional(it.type.name, "getDumpables", "java.util.Collection")
        ?: m.optional("com.android.systemui.dump.DumpManagerImpl", "getDumpables", "java.util.Collection") }
    private val dumpMap = dumpManager?.takeIf { dumpEntries == null }?.let { m.field(it.type.name, "dumpables") }
    private val dumpValue = dumpManager?.let {
        val owner = listOf("com.android.systemui.dump.DumpsysEntry\$DumpableEntry", "com.android.systemui.dump.RegisteredDumpable")
            .firstOrNull { name -> m.optionalType(name) != null } ?: error("system_bar_dump_entry")
        m.optionalField(owner, "dumpable") ?: m.field(owner, "dumpable")
    }
    val shadeClass = listOf("com.android.systemui.shade.NotificationShadeWindowControllerImpl",
        "com.android.systemui.statusbar.phone.NotificationShadeWindowControllerImpl",
        "com.android.systemui.statusbar.phone.NotificationShadeWindowController",
        "com.android.systemui.statusbar.phone.StatusBarWindowController")
        .mapNotNull(m::optionalType).firstOrNull { !it.isInterface } ?: error("system_bar_shade_controller")
    val state = m.field(shadeClass.name, "mCurrentState")
    val shadeRoot = listOf("mWindowRootView", "mNotificationShadeView", "mStatusBarView")
        .firstNotNullOfOrNull { m.optionalField(shadeClass.name, it) } ?: error("system_bar_shade_root")
    val keyguard = m.optionalField(state.type.name, "keyguardShowing", "boolean") ?: m.field(state.type.name, "mKeyguardShowing", "boolean")
    val occluded = m.optionalField(state.type.name, "keyguardOccluded", "boolean") ?: m.field(state.type.name, "mKeyguardOccluded", "boolean")
    val expanded = m.optionalField(state.type.name, "panelVisible", "boolean")
        ?: m.optionalField(state.type.name, "mPanelVisible", "boolean")
        ?: m.field(state.type.name, "shadeOrQsExpanded", "boolean")
    val qs = m.optionalField(state.type.name, "shadeOrQsExpanded", "boolean")
        ?: m.optionalField(state.type.name, "qsExpanded", "boolean") ?: m.field(state.type.name, "mQsExpanded", "boolean")
    private val globalInstance = m.method("android.view.WindowManagerGlobal", "getInstance", "android.view.WindowManagerGlobal")
    private val global by lazy { globalInstance.invoke(null) }
    private val globalViews = m.method("android.view.WindowManagerGlobal", "getWindowViews", "java.util.ArrayList")
    override val qsClass = m.optionalType("com.android.systemui.qs.QSContainerImpl")
    override val qsPanel = qsClass?.let { m.optionalField(it.name, "mQSPanel") }
    override val qsScroll = qsClass?.let { m.optionalField(it.name, "mQSPanelContainer") }
    override val quickClass = m.optionalType("com.android.systemui.qs.QuickStatusBarHeader")
    val legacyQuickIcons = quickClass?.let { m.optionalField(it.name, "mQuickQsStatusIcons") }
    val legacySystemIcons = quickClass?.let { m.optionalField(it.name, "mSystemIconsView") }
    val legacyQuickText = quickClass?.let { m.optionalField(it.name, "mHeaderTextContainerView") }
    override val legacyQuickTiles = quickClass?.let { m.optionalField(it.name, "mHeaderQsPanel") }
    override val quickRows = quickClass?.let { type -> listOf("mQuickQsStatusIcons", "mSystemIconsView", "mHeaderTextContainerView",
        "mClockIconsView", "mDatePrivacyView", "mStatusIconsView").mapNotNull { m.optionalField(type.name, it) } }.orEmpty()
    val hooks: Map<String, Method>
    init {
        m.hook("scene", m.method(shadeClass.name, "apply", "void", state.type.name))
        // Scope these two View hooks by identity. No traversal/IPC occurs on the unrelated-view path.
        m.hook("viewVisibility", m.method("android.view.View", "setVisibility", "void", "int"))
        m.hook("viewLayout", m.method("android.view.View", "setLayoutParams", "void", "android.view.ViewGroup\$LayoutParams"))
        m.hook("viewPadding", m.method("android.view.View", "setPadding", "void", "int", "int", "int", "int"))
        m.hook("viewPaddingRelative", m.method("android.view.View", "setPaddingRelative", "void", "int", "int", "int", "int"))
        m.hook("viewMinimum", m.method("android.view.View", "setMinimumHeight", "void", "int"))
        m.hook("childAdded", m.method("android.view.ViewGroup", "addViewInner", "void", "android.view.View", "int", "android.view.ViewGroup\$LayoutParams", "boolean"))
        m.hook("childRemoved", m.method("android.view.ViewGroup", "removeViewInternal", "void", "int", "android.view.View"))
        val wm = "android.view.WindowManagerGlobal"
        val add = m.optional(wm, "addView", "void", "android.view.View", "android.view.ViewGroup\$LayoutParams", "android.view.Display", "android.view.Window", "int")
            ?: m.method(wm, "addView", "void", "android.view.View", "android.view.ViewGroup\$LayoutParams", "android.view.Display", "android.view.Window")
        m.hook("rootAdded", add)
        m.hook("rootRemoved", m.method(wm, "removeView", "void", "android.view.View", "boolean"))
        listOf("com.android.systemui.shade.NotificationsQSContainerController", "com.android.systemui.statusbar.phone.NotificationsQSContainerController").forEach { name ->
            if (m.optionalType(name) != null) m.optional(name, "updateResources", "void")?.let { m.hook("containerResources", it) }
        }
        listOf("com.android.systemui.shade.ShadeHeaderController", "com.android.systemui.shade.LargeScreenShadeHeaderController").forEach { name ->
            if (m.optionalType(name) != null) {
                (m.optional(name, "updateVisibility", "void") ?: m.optional(name, "updateVisibility\$2", "void"))?.let { m.hook("headerVisibility", it) }
            }
        }
        quickClass?.let { type -> m.optional(type.name, "updateResources", "void")?.let { m.hook("quickResources", it) } }
        qsClass?.let { type ->
            (m.optional(type.name, "updateResources", "void", "com.android.systemui.qs.QSPanelController", "com.android.systemui.qs.QuickStatusBarHeaderController")
                ?: m.optional(type.name, "updateResources", "void"))?.let { m.hook("qsResources", it) }
        }
        hooks = m.verifyHooks()
    }
    fun controllers(): List<Any> {
        val dep = dependency.get(null) ?: error("SystemUI 依赖尚未初始化")
        val known = synchronized(dep) {
            val map = dependencies.get(dep) as Map<*, *>
            check(map.size <= 1024) { "system_bar_dependency_budget" }; map.values.filterNotNull()
        }.toMutableList()
        dumpManager?.get(dep)?.let { manager ->
            val entries = if (dumpEntries != null) dumpEntries.invoke(manager) as Collection<*>
                else synchronized(manager) { (dumpMap!!.get(manager) as Map<*, *>).values.toList() }
            check(entries.size <= 2048) { "system_bar_dump_budget" }
            entries.forEach { entry -> if (entry != null) dumpValue!!.get(entry)?.let(known::add) }
        }
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        return known.filter { shadeClass.isInstance(it) && seen.add(it) }
    }
    fun roots(): List<View> {
        val roots = globalViews.invoke(global) as List<*>
        check(roots.size <= 64) { "system_bar_ui_window_budget" }
        return roots.filterIsInstance<View>()
    }
    fun scenes(controller: Any): Pair<Boolean, Boolean> {
        val current = requireNotNull(state.get(controller))
        return (keyguard.getBoolean(current) && !occluded.getBoolean(current)) to
            (expanded.getBoolean(current) || qs.getBoolean(current))
    }
    fun root(controller: Any): View? = shadeRoot.get(controller) as? View
    override fun id(context: Context, name: String): Int = context.resources.getIdentifier(name, "id", "com.android.systemui")
}

/** View geometry is independent of service discovery; the implementation still supplies only
 * SystemUI-owned roots and verified field identities. */
internal interface SystemBarViewAccess {
    val qsClass: Class<*>?
    val qsPanel: Field?
    val qsScroll: Field?
    val quickClass: Class<*>?
    val legacyQuickTiles: Field?
    val quickRows: List<Field>
    fun id(context: Context, name: String): Int
    fun fieldView(field: Field?, value: Any): View? = field?.get(value) as? View
    fun walk(root: View, visit: (View) -> Unit) {
        val queue = ArrayDeque<View>(); queue.add(root); var count = 0
        while (queue.isNotEmpty()) {
            check(++count <= 8192) { "system_bar_ui_tree_budget" }
            val view = queue.removeFirst(); visit(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) queue.addLast(view.getChildAt(i))
        }
    }
}
