package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

/** Ordered key *action*, not a key-gesture subscription. Text timings preserve draft/reference values. */
@Serializable data class KeyChordActionSpec(
    val version: Int = 1,
    val members: List<KeyMember> = listOf(KeyMember(id = "ctrl", button = KeyButton(code = 113)), KeyMember(id = "c", button = KeyButton(code = 31))),
    val holdMs: String = "50",
    val displayId: String = "0",
)

object KeyChordAction {
    const val PROVIDER = "system.input.key_chord"
    const val MIN_RUNTIME_VERSION = 62
    const val MAX_PAYLOAD_BYTES = 8192
    val definition = CapabilityDefinition(
        id = "builtin.$PROVIDER", kind = CapabilityKind.ACTION, name = "组合按键",
        description = "按顺序按下组合键，保持后逆序释放；异常或取消仍释放本次按键。",
        category = "输入", keywords = listOf("组合按键", "快捷键", "Ctrl", "Alt", "Shift", "键盘"), icon = "material:Keyboard",
        parameters = listOf(ParameterField("keyChord", "组合按键配置", defaultValue = JsonPrimitive(Wire.json.encodeToString(KeyChordActionSpec())))),
        script = ScriptNode(provider = PROVIDER, configuration = configuration(KeyChordActionSpec())), createdAt = 0,
    )
    fun providerOf(node: ScriptNode): String = node.provider.takeIf { it == PROVIDER }
        ?: node.component?.id?.takeIf { it == "builtin.$PROVIDER" }?.removePrefix("builtin.").orEmpty()
    fun parse(node: ScriptNode): KeyChordActionSpec {
        val values = node.configuration + node.component?.arguments.orEmpty() + node.boundParameters
        require(values.keys.all { it == "keyChord" }) { "未知组合按键参数" }
        val raw = values["keyChord"] ?: return KeyChordActionSpec()
        require(raw.toString().toByteArray().size <= MAX_PAYLOAD_BYTES) { "组合按键配置过大" }
        val text = if(raw is JsonPrimitive && raw.isString) raw.content else raw.toString()
        DictionaryValues.checkJsonDepth(text, 8)
        return Wire.json.decodeFromString(text)
    }
    fun configuration(spec: KeyChordActionSpec) = mapOf("keyChord" to JsonPrimitive(Wire.json.encodeToString(spec)))
    fun withSpec(node: ScriptNode, spec: KeyChordActionSpec): ScriptNode {
        val config = configuration(spec)
        return if(node.component != null) node.copy(component = node.component.copy(arguments = node.component.arguments + config), boundParameters = node.boundParameters - "keyChord")
        else node.copy(configuration = node.configuration + config, boundParameters = node.boundParameters - "keyChord")
    }
    fun validateStructure(spec: KeyChordActionSpec) {
        require(spec.version == 1) { "未知组合按键配置版本" }
        require(spec.members.size <= KeyTriggers.MAX_MEMBERS) { "最多 ${KeyTriggers.MAX_MEMBERS} 个按键" }
        require(spec.members.all { it.id.isNotBlank() && it.id.length <= 128 && it.editor.name.length <= 256 }) { "按键标识或名称无效" }
        require(spec.members.map { it.id }.distinct().size == spec.members.size) { "按键标识重复" }
        require(spec.members.all { it.button.kind == KeyInputKind.KEY && it.button.code in 1..65535 }) { "组合按键仅支持有效 Android 键码" }
        require(spec.members.map { it.button.code }.distinct().size == spec.members.size) { "同一个键不能重复按下" }
        require(spec.holdMs.length <= 1024 && spec.displayId.length <= 1024) { "参数过长" }
    }
    fun validate(spec: KeyChordActionSpec, deferred: Boolean = false) {
        validateStructure(spec)
        require(spec.members.isNotEmpty()) { "请至少添加一个按键" }
        if(!deferred || !InputReferences.mayDeferValidation(spec.holdMs))
            require(spec.holdMs.toLongOrNull()?.let { it in 0..60000 } == true) { "保持时间需要 0–60000 毫秒整数" }
        if(!deferred || !InputReferences.mayDeferValidation(spec.displayId))
            require(spec.displayId.toIntOrNull()?.let { it >= 0 } == true) { "显示屏 ID 需要非负整数" }
    }
    fun resolve(spec: KeyChordActionSpec, source: InputReferences.Source): KeyChordActionSpec {
        fun text(value: String): String = when(val resolved = InputReferences.resolve(value, source).value) {
            is String -> resolved
            is Number -> resolved.toString()
            else -> error("组合按键参数引用需要文本或数字")
        }
        return spec.copy(holdMs = text(spec.holdMs), displayId = text(spec.displayId)).also { validate(it) }
    }
}
