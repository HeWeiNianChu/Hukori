package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable enum class SystemBar { STATUS, NAVIGATION }
@Serializable enum class SystemBarMode { SHOW, HIDE }
@Serializable enum class SystemBarCutout { PRESERVE, EXTEND }

/** Display references stay text until execution; switches are strict JSON booleans. */
@Serializable data class SystemBarSpec(
    val displayId: String = "0",
    val hideWithKeyboard: Boolean = false,
    val hideOnLockscreen: Boolean = false,
    val hideWithNotifications: Boolean = false,
    val cutout: SystemBarCutout = SystemBarCutout.EXTEND,
) {
    fun display(): Int = displayId.toIntOrNull()?.takeIf { it >= 0 }
        ?: throw IllegalArgumentException("显示屏 ID 需要非负整数")
    fun keepsHidden(keyboard: Boolean, lockscreen: Boolean, notifications: Boolean): Boolean =
        (!keyboard || hideWithKeyboard) && (!lockscreen || hideOnLockscreen) &&
            (!notifications || hideWithNotifications)
}

object SystemBars {
    const val MIN_RUNTIME_VERSION = 43
    const val LAYOUT_VERSION = "layoutPolicyVersion"
    const val CURRENT_LAYOUT_VERSION = 2
    const val STATUS_SHOW = "system.bar.status.show"
    const val STATUS_HIDE = "system.bar.status.hide"
    const val NAVIGATION_SHOW = "system.bar.navigation.show"
    const val NAVIGATION_HIDE = "system.bar.navigation.hide"
    const val STATUS_SHOWN = "system.bar.status.shown.match"
    const val STATUS_HIDDEN = "system.bar.status.hidden.match"
    const val NAVIGATION_SHOWN = "system.bar.navigation.shown.match"
    const val NAVIGATION_HIDDEN = "system.bar.navigation.hidden.match"
    val actions = setOf(STATUS_SHOW, STATUS_HIDE, NAVIGATION_SHOW, NAVIGATION_HIDE)
    val conditions = setOf(STATUS_SHOWN, STATUS_HIDDEN, NAVIGATION_SHOWN, NAVIGATION_HIDDEN)
    val providers = actions + conditions
    val hideActions = setOf(STATUS_HIDE, NAVIGATION_HIDE)
    fun bar(provider: String): SystemBar = when (provider) {
        STATUS_SHOW, STATUS_HIDE, STATUS_SHOWN, STATUS_HIDDEN -> SystemBar.STATUS
        NAVIGATION_SHOW, NAVIGATION_HIDE, NAVIGATION_SHOWN, NAVIGATION_HIDDEN -> SystemBar.NAVIGATION
        else -> error("未知系统栏能力")
    }
    fun mode(provider: String): SystemBarMode = when (provider) {
        STATUS_SHOW, NAVIGATION_SHOW, STATUS_SHOWN, NAVIGATION_SHOWN -> SystemBarMode.SHOW
        STATUS_HIDE, NAVIGATION_HIDE, STATUS_HIDDEN, NAVIGATION_HIDDEN -> SystemBarMode.HIDE
        else -> error("未知系统栏能力")
    }
    val definitions: List<CapabilityDefinition> by lazy {
        val display = ParameterField("displayId", "显示屏 ID", defaultValue = JsonPrimitive("0"))
        val scenes = listOf(
            "hideWithKeyboard" to "键盘显示时继续隐藏",
            "hideOnLockscreen" to "锁屏时继续隐藏",
            "hideWithNotifications" to "通知面板展开时继续隐藏",
        ).map { (key, label) -> ParameterField(key, label, ParameterType.BOOLEAN, defaultValue = JsonPrimitive(false)) }
        listOf(
            STATUS_SHOW to "显示状态栏", STATUS_HIDE to "隐藏状态栏",
            NAVIGATION_SHOW to "显示导航栏", NAVIGATION_HIDE to "隐藏导航栏",
            STATUS_SHOWN to "状态栏已显示", STATUS_HIDDEN to "状态栏已隐藏",
            NAVIGATION_SHOWN to "导航栏已显示", NAVIGATION_HIDDEN to "导航栏已隐藏",
        ).map { (id, name) ->
            CapabilityDefinition(
                id = "builtin.$id", name = name,
                kind = if (id in conditions) CapabilityKind.CONDITION else CapabilityKind.ACTION,
                category = "系统栏", icon = "material:PhoneAndroid", keywords = listOf(name, "状态栏", "导航栏", "全屏", "显示屏"),
                description = when {
                    id in conditions -> "判断实际可见性；临时呼出算显示，不可见且无系统栏占位才算隐藏。读取不完整时报告不可用。"
                    id in hideActions -> "隐藏整个系统栏及其占位，跨应用保持；边缘滑动可临时呼出。"
                    else -> "强制显示系统栏，包括全屏应用；跨应用保持，直到该栏收到下一次控制动作。"
                },
                parameters = listOf(display) + (if (id in hideActions) scenes else emptyList()) +
                    (if (id == STATUS_HIDE) listOf(ParameterField("cutout", "摄像头区域", ParameterType.CHOICE,
                        defaultValue = JsonPrimitive(SystemBarCutout.EXTEND.name), choices = SystemBarCutout.entries.map { it.name })) else emptyList()),
                script = ScriptNode(provider = id, configuration = if (id == STATUS_HIDE) currentConfiguration else emptyMap()), createdAt = 0,
                outputs = if (id in conditions) "result：Boolean" else "result：Map，status、displayId、bar、mode",
            )
        }
    }
    val currentConfiguration: Map<String, JsonElement> get() = mapOf(LAYOUT_VERSION to JsonPrimitive(CURRENT_LAYOUT_VERSION))

    /** Built-in defaults cannot version old instances; explicit custom template choices stay valid. */
    fun instanceConfiguration(instance: ScriptNode, body: ScriptNode): Map<String, JsonElement> =
        if (body.provider == STATUS_HIDE) (body.configuration -
            if (instance.component?.id == "builtin.$STATUS_HIDE") setOf(LAYOUT_VERSION) else emptySet()) +
            instance.configuration.filterKeys { it == LAYOUT_VERSION }
        else body.configuration

    /** Legacy PRESERVE was the old default; a versioned explicit choice is never migrated again. */
    fun normalize(node: ScriptNode): ScriptNode {
        val provider = node.provider.ifEmpty { node.component?.id?.takeIf { it == "builtin.$STATUS_HIDE" }?.removePrefix("builtin.").orEmpty() }
        if (provider != STATUS_HIDE) return node
        require(LAYOUT_VERSION !in node.boundParameters && LAYOUT_VERSION !in node.component?.arguments.orEmpty()) { "布局版本不是组件参数" }
        val version = node.configuration[LAYOUT_VERSION]?.let {
            require(it is JsonPrimitive && !it.isString && it.intOrNull in 1..CURRENT_LAYOUT_VERSION) { "系统栏布局版本不受支持" }
            requireNotNull(it.intOrNull)
        } ?: 1
        if (version == CURRENT_LAYOUT_VERSION) return node
        fun migrate(values: Map<String, JsonElement>): Map<String, JsonElement> {
            val value = values["cutout"]
            return if (value == null || value == JsonPrimitive(SystemBarCutout.PRESERVE.name))
                values + ("cutout" to JsonPrimitive(SystemBarCutout.EXTEND.name)) else values
        }
        return node.copy(configuration = migrate(node.configuration) + currentConfiguration,
            boundParameters = if ("cutout" in node.boundParameters) migrate(node.boundParameters) else node.boundParameters,
            component = node.component?.let { it.copy(arguments = if ("cutout" in it.arguments) migrate(it.arguments) else it.arguments) })
    }

    fun parse(node: ScriptNode, deferred: Boolean = false): SystemControlPlan {
        val definition = requireNotNull(definitions.singleOrNull { it.script?.provider == node.provider }) { "未知系统栏能力" }
        val normalized = normalize(node)
        val raw = definition.parameters.associate { it.key to it.defaultValue } +
            (normalized.configuration - if (node.provider == STATUS_HIDE) setOf(LAYOUT_VERSION) else emptySet()) + normalized.boundParameters
        require(raw.keys.all { key -> definition.parameters.any { it.key == key } }) { "未知系统栏参数" }
        fun text(key: String, default: String): String = raw[key]?.let {
            require(it is JsonPrimitive && it.isString && it.content.length <= 4096) { "$key 需要文本" }
            it.content
        } ?: default
        fun flag(key: String): Boolean = raw[key]?.let {
            require(it is JsonPrimitive && !it.isString && it.booleanOrNull != null) { "$key 需要 Boolean" }
            requireNotNull(it.booleanOrNull)
        } ?: false
        val spec = SystemBarSpec(text("displayId", "0"), flag("hideWithKeyboard"), flag("hideOnLockscreen"),
            flag("hideWithNotifications"), SystemBarCutout.valueOf(text("cutout", SystemBarCutout.EXTEND.name)))
        if (!deferred || !InputReferences.mayDeferValidation(spec.displayId)) spec.display()
        return SystemControlPlan(node.provider, node.id, mapOf("displayId" to spec.displayId), spec)
    }
    fun spec(plan: SystemControlPlan): SystemBarSpec = plan.content as? SystemBarSpec ?: error("系统栏配置尚未解析")
}
