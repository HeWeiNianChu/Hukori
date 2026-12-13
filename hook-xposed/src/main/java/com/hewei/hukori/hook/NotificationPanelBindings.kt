package com.hewei.hukori.hook

import android.content.Context
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap

/** Exact member preparation; reads use the existing SystemUI registries on its main thread. */
internal class NotificationPanelBindings(private val m: SystemBarMembers, private val applicationContext: () -> Any?,
    private val manager: Any?) {
    constructor(loader: ClassLoader, context: Context) : this(SystemBarMembers(loader), { context.applicationContext }, context.getSystemService("statusbar"))
    private val dependency = m.field("com.android.systemui.Dependency", "sDependency")
    private val dependencies = m.field("com.android.systemui.Dependency", "mDependencies")
    private val dumpManager = m.optionalField("com.android.systemui.Dependency", "mDumpManager")
    private val dumpEntries = dumpManager?.let { m.optional(it.type.name, "getDumpables", "java.util.Collection")
        ?: m.optional("com.android.systemui.dump.DumpManagerImpl", "getDumpables", "java.util.Collection") }
    private val dumpMap = dumpManager?.takeIf { dumpEntries == null }?.let { m.optionalField(it.type.name, "dumpables") }
    private val dumpValues = listOf("com.android.systemui.dump.DumpsysEntry\$DumpableEntry", "com.android.systemui.dump.RegisteredDumpable")
        .mapNotNull { name -> m.optionalType(name)?.let { m.optionalField(name, "dumpable") } }
    private val application = m.optionalType("com.android.systemui.SystemUIApplication")
    private val components = application?.let { m.optionalField(it.name, "mComponents") }
    private val services = application?.let { m.optionalField(it.name, "mServices") }
    private val stateValue = m.optional("kotlinx.coroutines.flow.StateFlow", "getValue", "java.lang.Object")
    private val lazyGet = m.optional("dagger.Lazy", "get", "java.lang.Object")
    private val transition = "com.android.compose.animation.scene.TransitionKey"
    private val sceneName = "com.android.systemui.shade.domain.interactor.ShadeInteractorSceneContainerImpl"
    private val scene = m.optionalType(sceneName)
    private val sceneMode = scene?.let { m.optionalField(sceneName, "shadeModeInteractor") }
    private val dual = sceneMode?.let { m.optional(it.type.name, "isDualShade", "boolean") }
    private val split = sceneMode?.let { m.optional(it.type.name, "isSplitShade", "boolean") }
    private val sceneShade = scene?.let { m.optional(sceneName, "getShadeExpansionFlow", "kotlinx.coroutines.flow.StateFlow") }
    private val sceneQs = scene?.let { m.optional(sceneName, "getQsExpansionFlow", "kotlinx.coroutines.flow.StateFlow") }
    private val sceneCommands = if (scene == null) emptyMap() else mapOf(
        NotificationPanels.SHADE_OPEN to m.optional(sceneName, "expandNotificationsShade", "void", "java.lang.String", transition),
        NotificationPanels.SHADE_CLOSE to m.optional(sceneName, "collapseNotificationsShade", "void", "java.lang.String", transition),
        NotificationPanels.QS_OPEN to m.optional(sceneName, "expandQuickSettingsShade", "void", "java.lang.String", transition),
        NotificationPanels.QS_CLOSE to m.optional(sceneName, "collapseQuickSettingsShade", "void", "java.lang.String", transition, "boolean"))
    private val sceneCollapseEither = scene?.let { m.optional(sceneName, "collapseEitherShade", "void", "java.lang.String", transition) }
    private val panels = listOf("com.android.systemui.shade.NotificationPanelViewController",
        "com.android.systemui.statusbar.phone.NotificationPanelViewController", "com.android.systemui.statusbar.phone.NotificationPanelView")
        .mapNotNull { m.optionalType(it) }.map { type -> Legacy(type) }
    private inner class Legacy(val type: Class<*>) {
        val fraction = m.optionalField(type.name, "mExpandedFraction", "float")
        val barState = m.optionalField(type.name, "mBarState", "int")
        val dozing = m.optionalField(type.name, "mDozing", "boolean")
        val dragController = m.optionalField(type.name, "mLockscreenShadeTransitionController")
        val dragDown = dragController?.let { m.optionalField(it.type.name, "dragDownAmount", "float") }
        val qs = m.optionalField(type.name, "mQsController")
        val qsName = qs?.type?.name ?: type.name
        val qsHeight = m.optionalField(qsName, if (qs == null) "mQsExpansionHeight" else "mExpansionHeight", "float")
        val qsMin = m.optionalField(qsName, if (qs == null) "mQsMinExpansionHeight" else "mMinExpansionHeight", "int")
        val qsMax = m.optionalField(qsName, if (qs == null) "mQsMaxExpansionHeight" else "mMaxExpansionHeight", "int")
        val split = m.optionalField(type.name, "mSplitShadeEnabled", "boolean")
        val closeQs = m.optional(qsName, "closeQs", "void")
        val openShade = m.optional(type.name, "expandToNotifications", "void")
        val openQs = m.optional(type.name, "expandToQs", "void")
        val collapse = m.optional(type.name, "collapse", "void", "boolean", "float")
            ?: m.optional(type.name, "collapse", "void", "float", "boolean")
            ?: m.optional(type.name, "collapse", "void", "boolean", "float", "java.lang.String")
        // DEX-verified Android 15/16 and Color 17 preserve delayed/speed semantics.
        val collapseArgs: Array<Any> = when {
            collapse?.parameterCount == 3 -> arrayOf(false, 1f, "Hukori")
            collapse?.parameterTypes?.firstOrNull() == Float::class.javaPrimitiveType -> arrayOf(1f, false)
            else -> arrayOf(false, 1f)
        }
    }
    private val centerName = "com.android.systemui.controlcenter.policy.ControlCenterControllerImpl"
    private val center = m.optionalType(centerName)
    private val centerEnabled = center?.let { m.optional(centerName, "isUseControlCenter", "boolean") }
    private val controllerCollapsed = center?.let { m.optional(centerName, "isCollapsed", "boolean") }
    private val centerValue = center?.let { m.optionalField(centerName, "controlCenter") }
    private val centerCollapsed = m.optional("com.android.systemui.controlcenter.ControlCenter", "isCollapsed", "boolean")
    private val centerOpen = center?.let { m.optional(centerName, "openPanel", "void") }
    private val centerClose = center?.let { m.optional(centerName, "collapseControlCenter", "void", "boolean") }
    private val migratedCenter = "com.miui.systemui.controlcenter.ControlCenterImpl"
    private val migratedOpen = m.optional(migratedCenter, "expand", "void", "boolean")
    private val migratedClose = m.optional(migratedCenter, "collapse", "void", "boolean")
    private val migratedEnabled = m.optional(migratedCenter, "getPanelEnabled", "boolean")
    private val migratedContent = m.optional(migratedCenter, "getContentController",
        "com.miui.systemui.controlcenter.container.ControlCenterContentController")
    private val migratedContentValue = migratedContent?.let { m.optionalField(it.returnType.name, "content") }
    private val migratedExpansion = m.optional(migratedCenter, "getExpandControllerDelegate",
        "com.miui.systemui.controlcenter.container.ControlCenterExpandControllerDelegate")
    private val migratedExpansionValue = migratedExpansion?.let { m.optionalField(it.returnType.name, "expandController") }
    private val migratedHeight = migratedExpansion?.let { m.optional(it.returnType.name, "getExpandHeight", "float") }
    // Only source-verified controller links, never arbitrary field/heap enumeration.
    private val linkNames = listOf("mNotificationPanel", "mNotificationPanelViewController", "mQsController", "baseShadeInteractor",
        "shadeInteractor", "mShadeInteractor", "mShadeController", "shadeController", "mPanelViewController", "mPanel", "mShadeSurface")
    private val linkTypes = (panels.map { it.type } + listOfNotNull(scene, center) + listOf(
        "com.android.systemui.shade.domain.interactor.ShadeInteractorImpl", "com.android.systemui.shade.ShadeSurfaceImpl",
        "com.android.systemui.statusbar.phone.CentralSurfacesImpl",
        "com.android.systemui.statusbar.phone.StatusBar", "com.android.systemui.shade.ShadeControllerImpl",
        "com.android.systemui.statusbar.phone.ShadeControllerImpl", "com.android.systemui.statusbar.phone.StatusBarWindowView",
        "com.android.systemui.shade.NotificationShadeWindowView").mapNotNull(m::optionalType)).distinct()
    private val links = linkTypes.associateWith { type -> linkNames.mapNotNull { m.optionalField(type.name, it) } }
    private val common = mapOf(
        NotificationPanels.SHADE_OPEN to m.optional("android.app.StatusBarManager", "expandNotificationsPanel", "void"),
        NotificationPanels.SHADE_CLOSE to m.optional("android.app.StatusBarManager", "collapsePanels", "void"),
        NotificationPanels.QS_OPEN to m.optional("android.app.StatusBarManager", "expandSettingsPanel", "void", "java.lang.String"))
    data class Targets(val scene: Any?, val panel: Any?, val center: Any?)
    fun discover(): Targets {
        val dep = dependency.get(null) ?: throw CapabilityUnavailable("SystemUI 面板依赖尚未初始化")
        val values = synchronized(dep) { (dependencies.get(dep) as Map<*, *>).also { check(it.size <= 1024) }.values.filterNotNull() }.toMutableList()
        dumpManager?.get(dep)?.let { manager ->
            val entries = if (dumpEntries != null) dumpEntries.invoke(manager) as Collection<*>
                else if (dumpMap != null) synchronized(manager) { (dumpMap.get(manager) as Map<*, *>).values.toList() } else emptyList<Any>()
            check(entries.size <= 2048)
            entries.filterNotNull().forEach { entry -> dumpValues.singleOrNull { it.declaringClass.isInstance(entry) }?.get(entry)?.let(values::add) }
        }
        // Android 10 keeps StatusBar in the application component registry rather than Dependency.
        // Both registries are borrowed and read on the SystemUI main thread; never instantiate a controller.
        val app = applicationContext()
        if (application?.isInstance(app) == true) {
            (components?.get(app) as? Map<*, *>)?.let { entries ->
                check(entries.size <= 1024); values.addAll(entries.values.filterNotNull())
            }
            (services?.get(app) as? Array<*>)?.let { entries ->
                check(entries.size <= 1024); values.addAll(entries.filterNotNull())
            }
        }
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val queue = ArrayDeque<Pair<Any, Int>>(); values.forEach { queue.add(it to 0) }
        while (queue.isNotEmpty()) {
            val (value, depth) = queue.removeFirst()
            if (!seen.add(value)) continue
            check(seen.size <= 4096) { "SystemUI 面板来源超过上限" }
            if (depth >= 5) continue
            links.filterKeys { it.isInstance(value) }.values.flatten().distinct().forEach { f ->
                f.get(value)?.let { queue.add(it to depth + 1) }
            }
        }
        fun unique(predicate: (Any) -> Boolean): Any? = seen.filter(predicate).also { check(it.size <= 1) { "SystemUI 面板来源不唯一" } }.singleOrNull()
        val selectedScene = unique { scene?.isInstance(it) == true }
        val selectedPanel = if (selectedScene == null) unique { v -> panels.any { it.type.isInstance(v) } } else null
        return Targets(selectedScene, selectedPanel, unique { center?.isInstance(it) == true })
    }
    private fun number(value: Any?): Float? = (value as? Number)?.toFloat()?.takeIf { it.isFinite() && it >= 0f }
    private fun flow(method: Method?, receiver: Any): Float? = method?.invoke(receiver)?.let { stateValue?.invoke(it) }?.let(::number)
    private fun independent(t: Targets): Boolean = t.center?.let { centerEnabled?.invoke(it) == true } == true
    private fun centerValue(t: Targets): Any? = t.center?.let { centerValue?.get(it) }?.let { value ->
        if (lazyGet?.declaringClass?.isInstance(value) == true) lazyGet.invoke(value) else value
    }
    private fun migratedCenterOpen(value: Any): Boolean? {
        if (migratedExpansion?.declaringClass?.isInstance(value) != true) return null
        val delegate = migratedExpansion.invoke(value) ?: return null
        // The native boolean becomes true at EXPANDING, before a visible height is guaranteed.
        // Read the current plugin controller height; an absent plugin is unknown, never closed.
        if (migratedExpansionValue?.get(delegate) == null) return null
        return migratedHeight?.invoke(delegate)?.let(::number)?.let { it > 0f }
    }
    fun read(t: Targets, user: Int, session: Long, sequence: Long): NotificationPanelState {
        t.scene?.let { value ->
            val mode = sceneMode?.get(value)
            if (mode == null || dual == null || split == null || sceneShade == null || sceneQs == null || stateValue == null)
                return NotificationPanelState(user, session, sequence, failure = "当前场景面板状态契约尚未匹配")
            val separate = dual.invoke(mode) as Boolean
            val n = flow(sceneShade, value)?.let { it > 0f }; val q = flow(sceneQs, value)?.let { it > 0f }
            return NotificationPanelState(user, session, sequence, if (!separate && q == true) true else n, q,
                if (separate) "INDEPENDENT" else if (split!!.invoke(mode) == true) "FIXED_SPLIT" else "COMBINED")
        }
        val separate = independent(t)
        val centerOpen = if (separate) {
            val value = centerValue(t)
            if (controllerCollapsed != null) !(controllerCollapsed.invoke(t.center) as Boolean)
            else if (value != null && centerCollapsed?.declaringClass?.isInstance(value) == true) !(centerCollapsed.invoke(value) as Boolean)
            else value?.let(::migratedCenterOpen)
        } else null
        var n: Boolean? = null; var q: Boolean? = centerOpen; var fixed = false
        t.panel?.let { value ->
            val b = panels.first { it.type.isInstance(value) }; fixed = b.split?.getBoolean(value) == true
            val qs = b.qs?.get(value) ?: value
            val state = NotificationPanelVisibility.legacy(
                b.fraction?.get(value)?.let(::number), b.barState?.getInt(value), b.dozing?.getBoolean(value),
                b.dragController?.get(value)?.let { b.dragDown?.get(it)?.let(::number) },
                b.qsHeight?.get(qs)?.let(::number), b.qsMin?.get(qs)?.let(::number), b.qsMax?.get(qs)?.let(::number),
                fixed, separate, centerOpen)
            n = state.first; q = state.second
        }
        return NotificationPanelState(user, session, sequence, n, q, if (separate) "INDEPENDENT" else if (fixed) "FIXED_SPLIT" else "COMBINED",
            if (n == null || q == null) "当前面板的部分状态尚不可观察" else null)
    }
    fun control(t: Targets, provider: String, state: NotificationPanelState) {
        if (provider == NotificationPanels.QS_CLOSE && state.layout == "FIXED_SPLIT")
            throw CapabilityUnavailable("当前为固定分栏，无法保留通知栏并单独收起快捷面板")
        t.scene?.let { value ->
            val method = if (provider == NotificationPanels.SHADE_CLOSE && state.layout != "INDEPENDENT") sceneCollapseEither else sceneCommands[provider]
            val selected = method ?: throw CapabilityUnavailable("场景面板动作未匹配")
            if (provider == NotificationPanels.QS_CLOSE) selected.invoke(value, "Hukori", null, false) else selected.invoke(value, "Hukori", null)
            return
        }
        if (NotificationPanels.quickSettings(provider) && independent(t)) {
            val method = if (provider == NotificationPanels.QS_OPEN) centerOpen else centerClose
            if (method != null) {
                if (method.parameterCount == 0) method.invoke(t.center) else method.invoke(t.center, true)
                return
            }
            val value = centerValue(t)
            val migrated = if (provider == NotificationPanels.QS_OPEN) migratedOpen else migratedClose
            if (value == null || migrated?.declaringClass?.isInstance(value) != true)
                throw CapabilityUnavailable("独立控制中心动作未匹配")
            val content = migratedContent?.invoke(value)
            if (content == null || migratedContentValue?.get(content) == null)
                throw CapabilityUnavailable("独立控制中心内容尚未连接")
            if (provider == NotificationPanels.QS_OPEN && migratedEnabled?.invoke(value) != true)
                throw CapabilityUnavailable("系统当前不允许展开控制中心")
            migrated.invoke(value, true)
            return
        }
        t.panel?.let { value ->
            val b = panels.first { it.type.isInstance(value) }
            val method = when (provider) { NotificationPanels.SHADE_OPEN -> b.openShade; NotificationPanels.QS_OPEN -> b.openQs
                NotificationPanels.SHADE_CLOSE -> b.collapse; NotificationPanels.QS_CLOSE -> b.closeQs; else -> null }
            if (method != null) {
                val receiver = if (provider == NotificationPanels.QS_CLOSE) b.qs?.get(value) ?: value else value
                if (method.parameterCount == 0) method.invoke(receiver) else method.invoke(receiver, *b.collapseArgs)
                return
            }
        }
        // A global collapse would also close an independent control center: it is not equivalent.
        if (provider == NotificationPanels.SHADE_CLOSE && independent(t)) throw CapabilityUnavailable("独立通知栏收起动作尚未匹配")
        val fallback = common[provider] ?: throw CapabilityUnavailable("此系统没有已匹配的面板动作")
        check(manager != null)
        if (fallback.parameterCount == 0) fallback.invoke(manager) else fallback.invoke(manager, null)
    }
}
