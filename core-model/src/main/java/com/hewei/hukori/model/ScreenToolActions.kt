package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

@Serializable enum class ScreenToolKind { COPY, DRAWBOARD }
@Serializable enum class ScreenToolHost { APPLICATION, SYSTEM_SERVER }
@Serializable enum class ScreenToolCompletion { FINISHED, SHOWN }
@Serializable enum class ScreenToolCanvas { LIVE, FROZEN }
@Serializable data class ScreenToolRequest(val id: String, val userId: Int, val kind: ScreenToolKind, val spec: ScreenToolSpec)

/** Runtime-tool preferences are not written back into this node draft. */
@Serializable data class ScreenToolSpec(
    val version: Int = 1,
    val host: ScreenToolHost = ScreenToolHost.SYSTEM_SERVER,
    val windowType: Int = 2010,
    val displayId: String = "0",
    val completion: ScreenToolCompletion = ScreenToolCompletion.FINISHED,
    val canvas: ScreenToolCanvas = ScreenToolCanvas.LIVE,
    val timeoutMs: String = "0",
) {
    fun windowQuery(kind: ScreenToolKind) = RuntimeWindowQuery(
        purpose = if (kind == ScreenToolKind.COPY) RuntimeWindowPurpose.SCREEN_COPY else RuntimeWindowPurpose.SCREEN_DRAWBOARD,
        displayId = displayId.toInt(), application = host == ScreenToolHost.APPLICATION,
    )
}

object ScreenToolActions {
    const val COPY = "system.screen.copy"
    const val DRAWBOARD = "system.screen.drawboard"
    // Recheck against the integrated main snapshot before delivery; installation is not activation.
    const val MIN_RUNTIME_VERSION = 62
    const val MAX_PAYLOAD_BYTES = 8192
    val providers = setOf(COPY, DRAWBOARD)
    fun kind(provider: String) = when (provider) {
        COPY -> ScreenToolKind.COPY
        DRAWBOARD -> ScreenToolKind.DRAWBOARD
        else -> error("未知屏幕工具")
    }
    fun providerOf(node: ScriptNode): String = node.provider.takeIf { it in providers }
        ?: node.component?.id?.removePrefix("builtin.")?.takeIf { node.component.id.startsWith("builtin.") && it in providers }.orEmpty()
    val definitions: List<CapabilityDefinition> = listOf(
        definition(COPY, "全局复制", "框选屏幕文字或图片，使用节点取文、离线 OCR、分词、编辑及相关图片和 Pin 工具。", "material:ContentCopy"),
        definition(DRAWBOARD, "屏幕画板", "在透明画板实时绘制，或冻结截图后使用完整图片编辑工具。", "material:Draw"),
    )
    private fun definition(provider: String, name: String, description: String, icon: String) = CapabilityDefinition(
        id = "builtin.$provider", kind = CapabilityKind.ACTION, name = name, description = description,
        category = "屏幕", keywords = listOf(name, "屏幕", "文字", "图片", "编辑", "OCR", "Pin"), icon = icon,
        parameters = listOf(ParameterField("screenTool", "屏幕工具配置", defaultValue = JsonPrimitive(Wire.json.encodeToString(ScreenToolSpec())))),
        script = ScriptNode(provider = provider, configuration = configuration(ScreenToolSpec())), createdAt = 0,
    )
    fun configuration(spec: ScreenToolSpec) = mapOf("screenTool" to JsonPrimitive(Wire.json.encodeToString(spec)))
    fun parse(node: ScriptNode): ScreenToolSpec {
        require(providerOf(node) in providers) { "未知屏幕工具" }
        val values = node.configuration + node.component?.arguments.orEmpty() + node.boundParameters
        require(values.keys.all { it == "screenTool" }) { "未知屏幕工具参数" }
        val raw = values["screenTool"] ?: return ScreenToolSpec()
        require(raw.toString().toByteArray(Charsets.UTF_8).size <= MAX_PAYLOAD_BYTES) { "屏幕工具配置过大" }
        val text = if (raw is JsonPrimitive && raw.isString) raw.content else raw.toString()
        DictionaryValues.checkJsonDepth(text, 6)
        return Wire.json.decodeFromString(text)
    }
    fun withSpec(node: ScriptNode, spec: ScreenToolSpec): ScriptNode {
        val config = configuration(spec)
        return if (node.component != null) node.copy(component = node.component.copy(arguments = node.component.arguments + config), boundParameters = node.boundParameters - "screenTool")
        else node.copy(configuration = node.configuration + config, boundParameters = node.boundParameters - "screenTool")
    }
    fun validate(spec: ScreenToolSpec, deferred: Boolean = false) {
        require(spec.version == 1) { "未知屏幕工具配置版本" }
        require(spec.displayId.length <= 1024 && spec.timeoutMs.length <= 1024) { "屏幕工具参数过长" }
        require(RuntimeWindows.unavailable(spec.windowType, spec.host == ScreenToolHost.APPLICATION).isEmpty()) {
            RuntimeWindows.unavailable(spec.windowType, spec.host == ScreenToolHost.APPLICATION)
        }
        if (!deferred || !InputReferences.mayDeferValidation(spec.displayId))
            require(spec.displayId.toIntOrNull()?.let { it >= 0 } == true) { "显示屏 ID 需要非负整数" }
        if (!deferred || !InputReferences.mayDeferValidation(spec.timeoutMs))
            require(spec.timeoutMs.toLongOrNull()?.let { it in 0..86_400_000 } == true) { "窗口超时需要 0–86400000 毫秒；0 表示不自动关闭" }
    }
    fun resolve(spec: ScreenToolSpec, source: InputReferences.Source): ScreenToolSpec {
        fun text(value: String) = when (val result = InputReferences.resolve(value, source).value) {
            is String -> result
            is Number -> result.toString()
            else -> error("屏幕工具引用需要文本或数字")
        }
        return spec.copy(displayId = text(spec.displayId), timeoutMs = text(spec.timeoutMs)).also { validate(it) }
    }
}

/** Full-size image wire budget, separate from the deliberately small screenshot preview wire. */
object ScreenToolImageLimits {
    const val MAX_DIMENSION = 8192
    const val MAX_PIXELS = 8_388_608
    const val MAX_BYTES = MAX_PIXELS * 4
    fun bytes(width: Int, height: Int): Int {
        require(width in 1..MAX_DIMENSION && height in 1..MAX_DIMENSION && width.toLong() * height <= MAX_PIXELS) { "屏幕工具图片超过尺寸预算" }
        return width * height * 4
    }
}
