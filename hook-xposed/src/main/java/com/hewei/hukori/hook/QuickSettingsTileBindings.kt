package com.hewei.hukori.hook

import android.content.Context
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.util.Collections
import java.util.IdentityHashMap

/** Prepared exact members, borrowed live registries, and one main-thread snapshot per request. */
internal class QuickSettingsTileBindings(private val members: SystemBarMembers,
    private val legacyWork: QuickSettingsTileWork = QuickSettingsTileWork(),
    private val validateUser: (Int) -> Unit = {}, private val retain: () -> AutoCloseable = { AutoCloseable {} },
    private val networkRead: () -> ((Int) -> Any?) = { throw CapabilityUnavailable("系统磁贴网络通道尚未连接") },
    private val sensorRead: () -> ((Int, Int) -> Boolean) = { throw CapabilityUnavailable("系统磁贴隐私通道尚未连接") },
    private val colorRead: () -> ((Int, Boolean) -> Boolean) = { throw CapabilityUnavailable("系统磁贴颜色通道尚未连接") },
    private val mobileRead: () -> ((Int) -> IntArray) = { throw CapabilityUnavailable("系统磁贴电话通道尚未连接") },
    private val subscriptionRead: () -> ((Int) -> Int) = { throw CapabilityUnavailable("系统磁贴订阅通道尚未连接") },
    private val installClick: (java.lang.reflect.Method, String, io.github.libxposed.api.XposedInterface.Hooker) -> AutoCloseable = { _, _, _ -> throw CapabilityUnavailable("磁贴点击观察安装入口未连接") },
    private val dispatchClick: (() -> Unit) -> Unit = { throw CapabilityUnavailable("磁贴点击退出队列未连接") },
    private val validateClickTarget: (() -> Unit) -> Unit = { it() },
    private val application: () -> Any?) : AutoCloseable {
    constructor(loader: ClassLoader, context: Context, legacyWork: QuickSettingsTileWork = QuickSettingsTileWork(),
        validateUser: (Int) -> Unit = {}, retain: () -> AutoCloseable = { AutoCloseable {} },
        networkRead: () -> ((Int) -> Any?) = { throw CapabilityUnavailable("系统磁贴网络通道尚未连接") },
        sensorRead: () -> ((Int, Int) -> Boolean) = { throw CapabilityUnavailable("系统磁贴隐私通道尚未连接") },
        colorRead: () -> ((Int, Boolean) -> Boolean) = { throw CapabilityUnavailable("系统磁贴颜色通道尚未连接") },
        mobileRead: () -> ((Int) -> IntArray) = { throw CapabilityUnavailable("系统磁贴电话通道尚未连接") },
        subscriptionRead: () -> ((Int) -> Int) = { throw CapabilityUnavailable("系统磁贴订阅通道尚未连接") },
        installClick: (java.lang.reflect.Method, String, io.github.libxposed.api.XposedInterface.Hooker) -> AutoCloseable = { _, _, _ -> throw CapabilityUnavailable("磁贴点击观察安装入口未连接") },
        dispatchClick: (() -> Unit) -> Unit = { throw CapabilityUnavailable("磁贴点击退出队列未连接") },
        validateClickTarget: (() -> Unit) -> Unit = { it() }) :
        this(SystemBarMembers(loader), legacyWork, validateUser, retain, networkRead, sensorRead, colorRead, mobileRead, subscriptionRead, installClick, dispatchClick, validateClickTarget, { context.applicationContext })
    private val dependency = members.field("com.android.systemui.Dependency", "sDependency")
    private val dependencies = members.field("com.android.systemui.Dependency", "mDependencies")
    private val manager = members.optionalField("com.android.systemui.Dependency", "mDumpManager")
    private val dumps = manager?.let { members.optional(it.type.name, "getDumpables", "java.util.Collection")
        ?: members.optional("com.android.systemui.dump.DumpManagerImpl", "getDumpables", "java.util.Collection") }
    private val dumpMap = manager?.let { if (dumps == null) members.optionalField(it.type.name, "dumpables") else null }
    private val dumpValue = listOf("com.android.systemui.dump.RegisteredDumpable", "com.android.systemui.dump.DumpsysEntry\$DumpableEntry")
        .mapNotNull { members.optionalType(it)?.let { type -> members.optionalField(type.name, "dumpable") } }
    private val applications = listOf("com.android.systemui.SystemUIApplication", "com.android.systemui.application.impl.SystemUIApplicationImpl")
        .mapNotNull(members::optionalType)
    private val components = applications.mapNotNull { members.optionalField(it.name, "mComponents") }
    private val services = applications.mapNotNull { members.optionalField(it.name, "mServices") }
    private val links = listOf(
        "com.android.systemui.statusbar.phone.StatusBar" to listOf("mQSPanel", "mQSPanelController"),
        "com.android.systemui.statusbar.phone.CentralSurfacesImpl" to listOf("mQSPanelController"),
        "com.android.systemui.qs.QSPanel" to listOf("mHost"),
        "com.android.systemui.qs.QSPanelControllerBase" to listOf("mHost"),
        "com.android.systemui.qs.pipeline.domain.startable.QSPipelineCoreStartable" to listOf("currentTilesInteractor"))
        .flatMap { (owner, names) -> members.optionalType(owner)?.let { names.mapNotNull { name -> members.optionalField(owner, name) } }.orEmpty() }
    private val adapter = members.optionalType("com.android.systemui.qs.QSHostAdapter")
    private val legacy = members.optionalType("com.android.systemui.qs.QSTileHost")
    private val adapterTiles = adapter?.let { members.optional(it.name, "getTiles", "java.util.Collection") }
    private val legacyTiles = legacy?.let { members.optional(it.name, "getTiles", "java.util.Collection") }
    private val adapterUser = adapter?.let { members.optional(it.name,"getUserId","int") }
    private val legacyUser = legacy?.let { members.optional(it.name,"getUserId","int") }
    private val legacyUserField = legacy?.let { members.optionalField(it.name,"mCurrentUser","int") }
    private val useNewHost = adapter?.let { members.optionalField(it.name,"useNewHost","boolean") }
    private val legacyDelegate = adapter?.let { members.optionalField(it.name,"qsTileHost") }
    private val interactor = adapter?.let { members.optionalField(it.name, "interactor") }
    private val currentType = members.optionalType("com.android.systemui.qs.pipeline.domain.interactor.CurrentTilesInteractorImpl")
    private val currentTiles = currentType?.let { members.optionalField(it.name, "currentTiles") }
    private val currentUser = currentType?.let { members.optionalField(it.name, "userId") }
    private val flowValue = members.optional("kotlinx.coroutines.flow.StateFlow", "getValue", "java.lang.Object")
    private val modelTile = members.optionalType("com.android.systemui.qs.pipeline.domain.model.TileModel")?.let { members.optionalField(it.name, "tile") }
    private val tileType = members.type("com.android.systemui.plugins.qs.QSTile")
    private val tileUser = members.optional(tileType.name, "getCurrentTileUser", "int")
    private val destroyed = members.optional(tileType.name, "isDestroyed", "boolean")
    private val viewModelAdapter = members.optionalType("com.android.systemui.qs.tiles.base.ui.viewmodel.QSTileViewModelAdapter")
    private val foreignCalls = if (viewModelAdapter == null) null else runCatching { QuickSettingsForeignCalls(members, retain) }
    private val freshState = if (viewModelAdapter == null) null else runCatching {
        QuickSettingsFreshTileState(members, requireNotNull(foreignCalls).getOrThrow(), networkRead, sensorRead, colorRead, mobileRead, subscriptionRead, ::objects, validateUser, retain)
    }
    private val modernClick = lazy { runCatching {
        QuickSettingsModernClick(members, requireNotNull(foreignCalls).getOrThrow(), retain, installClick, dispatchClick)
    } }
    /** Called by the RPC worker BEFORE its main-thread target capture. */
    fun prepareClickBindings() { if (viewModelAdapter != null) modernClick.value }
    val idle: Boolean get() = foreignCalls?.getOrNull()?.idle != false &&
        (!modernClick.isInitialized() || modernClick.value.getOrNull()?.idle != false)
    override fun close() {
        val click = if (modernClick.isInitialized()) modernClick.value.getOrNull() else null
        click?.close()
        // A live original click still borrows the state demand. Closing all foreign calls here
        // would cancel its last state subscriber before the original handler has actually left.
        if (click?.idle != false) foreignCalls?.getOrNull()?.close()
    }
    fun awaitClosed(timeoutMs: Long): Boolean {
        if (modernClick.isInitialized() && modernClick.value.getOrNull()?.awaitClosed(timeoutMs) == false) return false
        foreignCalls?.getOrNull()?.close()
        return foreignCalls?.getOrNull()?.awaitClosed(timeoutMs) != false
    }
    private val viewModelReady = viewModelAdapter?.let { members.optional(it.name, "isTileReady", "boolean") }
    private val viewModelUserAction = members.optionalType("com.android.systemui.qs.tiles.base.shared.model.QSTileState\$UserAction")
    private val viewModelSupportsAction = viewModelAdapter?.let { adapter -> viewModelUserAction?.let { action ->
        members.optional(adapter.name, "isActionSupported", "boolean", action.name)
    } }
    private val viewModelClick = viewModelUserAction?.enumConstants?.singleOrNull { (it as Enum<*>).name == "CLICK" }
    private val legacyTileType = members.optionalType("com.android.systemui.qs.tileimpl.QSTileImpl")
    private val legacyAccess = legacyTileType?.let { runCatching { QuickSettingsLegacyTileAccess(members) } }
    private val modernCustomState = runCatching { QuickSettingsCustomTileState(members, requireNotNull(foreignCalls).getOrThrow()) }
    private val customType = members.optionalType("com.android.systemui.qs.external.CustomTile")
    private val customUser = customType?.let { members.optional(it.name, "getUser", "int") }
    private val spec = members.method(tileType.name, "getTileSpec", "java.lang.String")
    private val state = members.method(tileType.name, "getState", "com.android.systemui.plugins.qs.QSTile\$State")
    private val stateValue = members.field("com.android.systemui.plugins.qs.QSTile\$State", "state", "int")
    // Newer overloads carry optional animation origins. A null origin is explicitly supported.
    private val click = members.optional(tileType.name, "click", "void", "com.android.systemui.animation.Expandable")
        ?: members.optional(tileType.name, "click", "void", "android.view.View")
        ?: members.optional(tileType.name, "click", "void")
    private fun objects(): Set<Any> {
        val dep = dependency.get(null) ?: throw CapabilityUnavailable("SystemUI 依赖尚未就绪")
        val roots = synchronized(dep) { (dependencies.get(dep) as Map<*, *>).also { require(it.size <= 1024) }.values.filterNotNull() }.toMutableList()
        manager?.get(dep)?.let { owner ->
            val values = if (dumps != null) dumps.invoke(owner) as Collection<*>
                else if (dumpMap != null) synchronized(owner) { (dumpMap.get(owner) as Map<*, *>).values.toList() } else emptyList<Any>()
            require(values.size <= 2048)
            values.filterNotNull().forEach { entry -> dumpValue.singleOrNull { it.declaringClass.isInstance(entry) }?.get(entry)?.let(roots::add) }
        }
        val app = application()
        components.filter { it.declaringClass.isInstance(app) }.forEach { field -> field.get(app)?.let { value ->
            val map = value as Map<*, *>; require(map.size <= 1024); roots.addAll(map.values.filterNotNull())
        } }
        services.filter { it.declaringClass.isInstance(app) }.forEach { field -> field.get(app)?.let { value ->
            // The Android17/HyperOS application moves this registry behind AtomicReference.
            val entries = if (value is java.util.concurrent.atomic.AtomicReference<*>) value.get() else value
            if (entries != null) {
                val array = entries as Array<*>; require(array.size <= 1024); roots.addAll(array.filterNotNull())
            }
        } }
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val queue = ArrayDeque<Pair<Any, Int>>(); roots.forEach { queue.add(it to 0) }
        while (queue.isNotEmpty()) {
            val (value, depth) = queue.removeFirst()
            if (!seen.add(value)) continue
            require(seen.size <= 4096)
            if (depth < 3) links.filter { it.declaringClass.isInstance(value) }.forEach { field -> field.get(value)?.let { queue.add(it to depth + 1) } }
        }
        return seen
    }
    private fun tiles(user: Int): Collection<*> {
        val roots = objects()
        val adapters = roots.filter { adapter?.isInstance(it) == true }
        require(adapters.size <= 1) { "存在多个快捷设置宿主" }
        val selected = adapters.singleOrNull()
        val values = if (selected != null && adapterTiles != null) {
            val current = adapterUser ?: throw CapabilityUnavailable("快捷设置宿主用户契约未匹配")
            check(current.invoke(selected) == user) { "磁贴用户已切换" }
            adapterTiles.invoke(selected) as Collection<*>
        }
        else {
            val candidates = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
            if (selected == null || useNewHost?.getBoolean(selected) != false) roots.filterTo(candidates) { currentType?.isInstance(it) == true }
            if (selected != null && useNewHost?.getBoolean(selected) != false) interactor?.get(selected)?.let(candidates::add)
            if (candidates.isNotEmpty()) {
                require(candidates.size == 1) { "存在多个当前磁贴数据源" }
                val current = candidates.single()
                val read = flowValue ?: throw CapabilityUnavailable("磁贴快照读取契约未匹配")
                val userFlow = currentUser?.get(current) ?: throw CapabilityUnavailable("磁贴用户身份不可观察")
                check(read.invoke(userFlow) == user) { "磁贴用户已切换" }
                val flow = currentTiles?.get(current) ?: throw CapabilityUnavailable("磁贴数据源尚未匹配")
                val models = read.invoke(flow) as List<*>; require(models.size <= 256)
                val field = modelTile ?: throw CapabilityUnavailable("磁贴模型契约未匹配")
                models.map { field.get(requireNotNull(it)) }
            } else {
                val hosts = Collections.newSetFromMap(IdentityHashMap<Any,Boolean>())
                roots.filterTo(hosts) { legacy?.isInstance(it) == true }
                if (selected != null && useNewHost?.getBoolean(selected) == false) legacyDelegate?.get(selected)?.let(hosts::add)
                if (hosts.size != 1) throw CapabilityUnavailable("快捷设置宿主不存在或不唯一")
                val read = legacyTiles ?: throw CapabilityUnavailable("磁贴列表读取契约未匹配")
                val host = hosts.single()
                val actualUser = legacyUser?.invoke(host) ?: legacyUserField?.getInt(host)
                    ?: throw CapabilityUnavailable("快捷设置宿主用户契约未匹配")
                check(actualUser == user) { "磁贴用户已切换" }
                read.invoke(host) as Collection<*>
            }
        }
        require(values.size <= 256)
        return values
    }
    private fun target(user: Int, tileSpec: String, customRead: Boolean = false): Any {
        require(tileSpec.isNotBlank() && tileSpec.length <= 1024)
        val candidates = tiles(user).filter { it != null && tileType.isInstance(it) && spec.invoke(it) == tileSpec }
        if (candidates.size != 1) throw CapabilityUnavailable(if (candidates.isEmpty()) "磁贴不存在：$tileSpec" else "磁贴 tileSpec 不唯一：$tileSpec")
        val selected = requireNotNull(candidates.single())
        val modernRead = customRead && viewModelAdapter?.isInstance(selected) == true
        validateTile(selected, user, tileSpec, modernRead)
        return selected
    }
    private fun validateTile(selected: Any, user: Int, tileSpec: String, modernRead: Boolean = false) {
        if (spec.invoke(selected) != tileSpec) throw CapabilityUnavailable("磁贴标识已变化")
        // Pipeline userId changes before its asynchronous tile-list rebuild. A custom tile can
        // still belong to the previous user, even when the host reports the requested user.
        if (!modernRead && (tileSpec.startsWith("custom(") || customType?.isInstance(selected) == true)) {
            val read = customUser?.takeIf { it.declaringClass.isInstance(selected) }
                ?: throw CapabilityUnavailable("自定义磁贴用户契约未匹配")
            check(read.invoke(selected) == user) { "磁贴列表仍在切换用户" }
        }
        // A matching host does not authorize a tile that has not even received that user yet.
        // Equality is only a necessary check: it does not certify asynchronous user-switch completion.
        tileUser?.let { if (it.invoke(selected) != user) throw CapabilityUnavailable("磁贴对象仍属于其他用户") }
        if (destroyed?.invoke(selected) == true) throw CapabilityUnavailable("磁贴对象已销毁")
        if (!modernRead && viewModelAdapter?.isInstance(selected) == true) {
            val ready = viewModelReady ?: throw CapabilityUnavailable("磁贴初始状态契约未匹配")
            // The adapter otherwise synthesizes AdapterState(), whose default is STATE_ACTIVE.
            // Only the concrete adapter has this null-currentState readiness contract; the
            // QSTile interface default and legacy listening flag are not equivalent evidence.
            if (ready.invoke(selected) != true) throw CapabilityUnavailable("磁贴状态尚未初始化")
        }
    }
    private fun <T> legacyPlan(tile: Any, user: Int, tileSpec: String, submitOnUi: (() -> Unit)? = null,
        perform: () -> T): QuickSettingsTileWork.Plan<T>? {
        if (legacyTileType?.isInstance(tile) != true) return null
        val access = requireNotNull(legacyAccess).getOrElse {
            throw CapabilityUnavailable("磁贴按需监听契约未匹配：${it.message}")
        }
        return access.plan(tile, { validateUser(user); validateTile(tile, user, tileSpec) }, submitOnUi, perform)
    }
    class Read(val evaluate: () -> Int, val validate: (() -> Unit)? = null)
    /** Capture on main; queue waits and custom mapping run on the caller's worker, followed by main validation. */
    fun prepareRead(user: Int, tileSpec: String): Read {
        val tile = target(user, tileSpec, customRead = true)
        if (tileSpec.startsWith("custom(") && viewModelAdapter?.isInstance(tile) == true) {
            val binding = modernCustomState.getOrElse { throw CapabilityUnavailable("自定义磁贴状态契约未匹配：${it.message}") }
            val snapshot = binding.capture(tile, user, tileSpec)
            return Read(snapshot.evaluate) {
                if (target(user, tileSpec, customRead = true) !== tile)
                    throw CapabilityUnavailable("磁贴目标在读取期间已替换")
                snapshot.validate()
            }
        }
        if (viewModelAdapter?.isInstance(tile) == true) {
            val binding = requireNotNull(freshState).getOrElse {
                throw CapabilityUnavailable("磁贴按需状态契约未匹配：${it.message}")
            }
            val snapshot = binding.capture(tile, user)
            return Read(snapshot.evaluate) {
                if (target(user, tileSpec, customRead = true) !== tile)
                    throw CapabilityUnavailable("磁贴目标在读取期间已替换")
                snapshot.validate()
            }
        }
        fun value(): Int {
            val value = stateValue.getInt(state.invoke(tile) ?: throw CapabilityUnavailable("磁贴未返回状态"))
            if (value !in 0..2) throw CapabilityUnavailable("磁贴状态未知：$value")
            return value
        }
        legacyPlan(tile, user, tileSpec, perform = ::value)?.let { plan ->
            return Read({ legacyWork.execute(plan) }) {
                if (target(user, tileSpec) !== tile) throw CapabilityUnavailable("磁贴目标在读取期间已替换")
            }
        }
        val value = value()
        return Read({ value })
    }
    /** Synchronous fixture entry; production separates the two main-thread boundaries. */
    fun read(user: Int, tileSpec: String): Int = prepareRead(user, tileSpec).let { request ->
        request.evaluate().also { request.validate?.invoke() }
    }
    class Click(val execute: () -> Unit, val worker: Boolean)
    fun prepareClick(user: Int, tileSpec: String): Click {
        val method = click ?: throw CapabilityUnavailable("磁贴点击契约未匹配")
        val tile = target(user, tileSpec, customRead = true)
        if (viewModelAdapter?.isInstance(tile) == true) {
            if (!modernClick.isInitialized()) throw CapabilityUnavailable("磁贴原输入观察尚未在后台准备")
            val binding = modernClick.value.getOrElse { throw CapabilityUnavailable("磁贴原输入契约未匹配：${it.message}") }
            val plan = binding.capture(tile, user) {
                validateClickTarget {
                    validateUser(user)
                    if (target(user, tileSpec, customRead = true) !== tile) throw CapabilityUnavailable("磁贴目标在提交前已替换")
                }
            }
            return Click(plan.execute, worker = true)
        }
        fun invokeClick() { if (method.parameterCount == 0) method.invoke(tile) else method.invoke(tile, null) }
        legacyPlan(tile, user, tileSpec, submitOnUi = {
            if (target(user, tileSpec) !== tile) throw CapabilityUnavailable("磁贴目标在提交前已替换")
            invokeClick()
        }, perform = {})?.let { plan ->
            return Click({ legacyWork.execute(plan) }, worker = true)
        }
        return Click({
            if (target(user, tileSpec) !== tile) throw CapabilityUnavailable("磁贴目标在提交前已替换")
            invokeClick()
        }, worker = false)
    }
    /** Synchronous exact-member fixture entry; production keeps queue waits off main. */
    fun click(user: Int, tileSpec: String) = prepareClick(user, tileSpec).execute()
}
