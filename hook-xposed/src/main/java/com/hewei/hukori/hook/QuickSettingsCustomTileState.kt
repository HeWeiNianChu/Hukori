package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable

/**
 * Reads canonical, user-tagged custom-tile data only while its committed Tile is still current.
 * A stopped view-model replay is only a change detector, never the source of current data.
 * Unfinished original initialization can await one shared binding event; its owner is borrowed.
 * The original mapper performs icon/grant and pending-bind checks and must run off the main thread.
 * Source: AOSP android-16.0.0_r1 CustomTileDataModel / CustomTileMapper / QSTileViewModelImpl.
 */
internal class QuickSettingsCustomTileState(members: SystemBarMembers, private val calls: QuickSettingsForeignCalls) {
    private val currentDefaults = QuickSettingsCustomDefaults(members, calls)
    private val consistency = QuickSettingsCustomTileConsistency(members)
    private val adapter = "com.android.systemui.qs.tiles.base.ui.viewmodel.QSTileViewModelAdapter"
    private val model = "com.android.systemui.qs.tiles.base.ui.viewmodel.QSTileViewModelImpl"
    private val dataName = "com.android.systemui.qs.tiles.impl.custom.domain.model.CustomTileDataModel"
    private val sourceName = "com.android.systemui.qs.tiles.impl.custom.domain.interactor.CustomTileDataInteractor"
    private val interactorName = "com.android.systemui.qs.tiles.impl.custom.domain.interactor.CustomTileInteractor"
    private val mapperName = "com.android.systemui.qs.tiles.impl.custom.ui.mapper.CustomTileMapper"
    private val configName = "com.android.systemui.qs.tiles.base.shared.model.QSTileConfig"
    private val stateName = "com.android.systemui.qs.tiles.base.shared.model.QSTileState"
    private val modelType = members.type(model)
    private val dataType = members.type(dataName)
    private val mapperType = members.type(mapperName)
    private val sourceType = members.type(sourceName)
    private val sourceProvider = members.field(model, "tileDataInteractor", "kotlin.jvm.functions.Function0")
    private val tileInteractor = members.field(sourceName, "customTileInteractor", interactorName)
    private val committedTile = members.method(interactorName, "getTile", "android.service.quicksettings.Tile", "android.os.UserHandle")
    private val dataTile = members.method(dataName, "getTile", "android.service.quicksettings.Tile")
    private val viewModel = members.field(adapter, "qsTileViewModel")
    private val data = members.field(model, "tileData", "kotlinx.coroutines.flow.SharedFlow")
    private val mapper = members.field(model, "mapper", "kotlin.jvm.functions.Function0")
    private val configuration = members.method(model, "getConfig", configName)
    private val replay = members.method("kotlinx.coroutines.flow.SharedFlow", "getReplayCache", "java.util.List")
    private val providerValue = members.method("kotlin.jvm.functions.Function0", "invoke", "java.lang.Object")
    private val dataUser = members.method(dataName, "getUser", "android.os.UserHandle")
    private val userId = members.method("android.os.UserHandle", "getIdentifier", "int")
    private val dataComponent = members.method(dataName, "getComponentName", "android.content.ComponentName")
    private val componentPackage = members.method("android.content.ComponentName", "getPackageName", "java.lang.String")
    private val componentClass = members.method("android.content.ComponentName", "getClassName", "java.lang.String")
    private val map = members.method(mapperName, "map", stateName, configName, dataName)
    private val activation = members.method(stateName, "getActivationState", "$stateName\$ActivationState")
    private val legacyState = members.method("$stateName\$ActivationState", "getLegacyState", "int")

    private fun latest(owner: Any): Any? {
        val values = replay.invoke(data.get(owner)) as List<*>
        if (values.isEmpty() || values.size == 1 && values.single() == null) return null
        if (values.size != 1 || !dataType.isInstance(values.single()))
            throw CapabilityUnavailable("自定义磁贴用户状态类型未匹配")
        return values.single()
    }

    fun capture(tile: Any, user: Int, spec: String): Snapshot {
        require(spec.startsWith("custom(") && spec.endsWith(')')) { "自定义磁贴标识无效" }
        val owner = viewModel.get(tile) ?: throw CapabilityUnavailable("自定义磁贴缺少数据模型")
        if (!modelType.isInstance(owner)) throw CapabilityUnavailable("自定义磁贴数据模型契约未匹配")
        val originalFlow = data.get(owner)
        val original = latest(owner)
        var value: Any? = null
        val expected = spec.removePrefix("custom(").removeSuffix(")").split('/', limit = 2)
        require(expected.size == 2 && expected.all(String::isNotBlank)) { "自定义磁贴组件无效" }
        val className = expected[1].let { if (it.startsWith('.')) expected[0] + it else it }
        fun validateValue() {
            if (userId.invoke(dataUser.invoke(value)) != user)
                throw CapabilityUnavailable("自定义磁贴数据仍属于其他用户")
            val component = dataComponent.invoke(value)
            if (componentPackage.invoke(component) != expected[0] || componentClass.invoke(component) != className)
                throw CapabilityUnavailable("自定义磁贴数据组件不匹配")
        }
        val config = configuration.invoke(owner)
        val provider = sourceProvider.get(owner)
        var expectedTile: Any? = null
        var source: Any? = null
        var interactor: Any? = null
        var validateSources: (() -> Unit)? = null
        fun validateCommittedTile() {
            val selectedSource = source ?: throw CapabilityUnavailable("自定义磁贴状态源尚未核对")
            val selectedInteractor = interactor ?: throw CapabilityUnavailable("自定义磁贴状态仓库尚未核对")
            if (sourceProvider.get(owner) !== provider || tileInteractor.get(selectedSource) !== selectedInteractor ||
                committedTile.invoke(selectedInteractor, dataUser.invoke(value)) !== expectedTile)
                throw CapabilityUnavailable("自定义磁贴已提交状态在读取期间已变化")
        }
        // Keep lazy providers on the worker too: Dagger creation may touch platform services.
        return Snapshot(
            evaluate = {
                // Resolve the original scoped provider only on the worker. Its constructor may
                // perform its own documented warm-up; we never start a duplicate binding flow.
                // The current-source reader can await its shared completion once, never poll.
                val selectedSource = providerValue.invoke(provider)
                    ?: throw CapabilityUnavailable("自定义磁贴缺少当前状态源")
                if (!sourceType.isInstance(selectedSource))
                    throw CapabilityUnavailable("自定义磁贴当前状态源契约未匹配")
                source = selectedSource
                interactor = tileInteractor.get(selectedSource)
                // Read the committed source even when a stopped view-model retains old data.
                // No source state is changed to bring that replay up to date.
                value = consistency.currentData(selectedSource, requireNotNull(interactor), user, calls)
                validateValue()
                expectedTile = dataTile.invoke(value) ?: throw CapabilityUnavailable("自定义磁贴缺少已提交状态")
                validateCommittedTile()
                validateSources = consistency.capture(selectedSource, requireNotNull(interactor), requireNotNull(value), user)
                val selectedMapper = providerValue.invoke(mapper.get(owner))
                    ?: throw CapabilityUnavailable("自定义磁贴缺少状态映射器")
                if (!mapperType.isInstance(selectedMapper))
                    throw CapabilityUnavailable("自定义磁贴状态映射契约未匹配")
                val fresh = currentDefaults.capture(selectedSource, requireNotNull(value))
                validateCommittedTile()
                requireNotNull(validateSources).invoke()
                val mapped = map.invoke(selectedMapper, config, fresh.data)
                    ?: throw CapabilityUnavailable("自定义磁贴未返回映射状态")
                val result = legacyState.invoke(activation.invoke(mapped)) as Int
                if (result !in 0..2) throw CapabilityUnavailable("磁贴状态未知：$result")
                fresh.validate()
                result
            },
            validate = {
                // A user/target change or new data during a slow mapper invalidates this read.
                // Do not retry: one condition evaluation must not splice different snapshots.
                if (viewModel.get(tile) !== owner || data.get(owner) !== originalFlow || latest(owner) !== original)
                    throw CapabilityUnavailable("自定义磁贴状态在读取期间已变化")
                validateValue()
                validateCommittedTile()
                requireNotNull(validateSources).invoke()
            },
        )
    }

    class Snapshot(val evaluate: () -> Int, val validate: () -> Unit)
}
