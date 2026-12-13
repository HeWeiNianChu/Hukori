package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable enum class GestureFit { ORIGINAL, SCALE, ROTATE_SCALE }
@Serializable data class GestureSpec(
    val provider: String, val name: String = "手势", val displayId: Int = 0,
    val showTrace: Boolean = false, val save: Boolean = true, val sessionId: String = "",
    val gestureId: String = "", val speed: Double = 1.0, val fit: GestureFit = GestureFit.ORIGINAL,
)
@Serializable data class GestureGeometry(val width: Int, val height: Int, val rotation: Int) {
    fun validate() { require(width in 1..32768 && height in 1..32768 && rotation in 0..3) { "手势显示几何无效" } }
}
@Serializable data class GestureMetadata(
    val id: String, val name: String, val sha256: String, val bytes: Long,
    val durationMs: Long, val samples: Int, val events: Int, val segments: Int,
    val geometry: GestureGeometry, val createdAt: Long, val truncated: Boolean = false, val reason: String = "STOPPED",
) {
    fun validate() {
        require(GestureCapabilities.validId(id) && name.isNotBlank() && name.length <= 128)
        require(sha256.matches(Regex("[a-f0-9]{64}")) && bytes in 1..GestureLimits.BYTES)
        require(durationMs in 0..GestureLimits.DURATION_MS && samples in 1..GestureLimits.SAMPLES && events in 1..samples && segments in 1..4096)
        require(reason.length in 1..128); geometry.validate()
    }
}
@Serializable data class GestureState(val phase: String = "IDLE", val sessionId: String = "", val displayId: Int = 0,
    val name: String = "", val recording: Boolean = false, val error: String = "")
object GestureLimits {
    const val DURATION_MS = 600_000L
    const val SAMPLES = 100_000
    const val BYTES = 32L * 1024 * 1024
    const val QUEUE_BYTES = 1024 * 1024
    const val PACKET_BYTES = 512 * 1024
    const val STORE_CHUNK_BYTES = 64 * 1024
}
object GestureCapabilities {
    const val START = "system.gesture.record.start"
    const val STOP = "system.gesture.record.stop"
    const val TOGGLE = "system.gesture.record.toggle"
    const val PLAY = "system.gesture.play"
    const val RECORDING = "system.gesture.recording.match"
    const val MIN_RUNTIME_VERSION = 58
    const val RESULT_ID_REFERENCE = "{gestureResult.gestureId}"
    val actions = linkedSetOf(START, STOP, TOGGLE, PLAY)
    val providers = actions + RECORDING
    val titles = mapOf(START to "开始手势录制", STOP to "结束手势录制", TOGGLE to "开关手势录制", PLAY to "注入手势", RECORDING to "是否正在录制手势")
    private val idPattern = Regex("[a-zA-Z0-9_-]{1,128}")
    fun validId(id: String) = idPattern.matches(id)
    /** Whole-value component placeholders are data binding, never expression execution. */
    fun values(node: ScriptNode): Map<String, JsonElement> = node.configuration.mapValues { (_, value) ->
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (text != null && text.startsWith("{{") && text.endsWith("}}"))
            node.boundParameters[text.removeSurrounding("{{", "}}") ] ?: value else value
    } + node.boundParameters
    fun standardFields(definition: CapabilityDefinition): Boolean {
        val canonical = definitions.firstOrNull { it.script?.provider == definition.script?.provider } ?: return false
        // A custom template may reuse a provider while changing parameter types, labels or binding.
        // Only the canonical form can safely bypass the generic component editor.
        return canonical.parameters == definition.parameters && canonical.script?.configuration == definition.script?.configuration
    }
    fun parse(node: ScriptNode, deferred: Boolean = false): GestureSpec {
        val provider = node.provider
        require(provider in providers)
        val values = values(node)
        fun value(key: String, default: String): String {
            val raw = values[key] ?: return default
            require(raw is JsonPrimitive && raw != JsonNull) { "$key 配置类型无效" }
            return raw.content.also { require(it.length <= 512) { "$key 过长" } }
        }
        fun number(key: String, default: String) = value(key, default).let {
            if (deferred && InputReferences.mayReference(it)) default else it
        }
        fun flag(key: String, default: String) = when (value(key, default)) {
            "true", "ON" -> true
            "false", "OFF" -> false
            else -> error("$key 无效")
        }
        val starting = provider == START || provider == TOGGLE
        val stopping = provider == STOP || provider == TOGGLE
        val playing = provider == PLAY
        val name = if (starting) value("name", "手势").also {
            require(it.isNotBlank() && it.length <= 128) { "手势名称需为1–128个字符" }
        } else "手势"
        val display = if (starting || playing) number("displayId", "0").toIntOrNull()?.takeIf { it >= 0 }
            ?: error("显示屏 ID 应为非负整数") else 0
        val id = if (playing) value("gestureId", "").also {
            require(validId(it) || deferred && InputReferences.mayReference(it)) { "请选择手势或填写有效的手势 ID" }
        } else ""
        val session = if (stopping) value("sessionId", "").also {
            require(it.isEmpty() || validId(it) || deferred && InputReferences.mayReference(it)) { "会话 ID 无效" }
        } else ""
        val speed = if (playing) number("speed", "1").toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.1..10.0 }
            ?: error("回放速度应为0.1×–10×") else 1.0
        val fit = if (playing) GestureFit.valueOf(value("fit", "ORIGINAL")) else GestureFit.ORIGINAL
        return GestureSpec(provider, name, display, starting && flag("showTrace", "false"),
            !stopping || flag("save", "true"), session, id, speed, fit)
    }
    fun resolve(node: ScriptNode, source: InputReferences.Source): GestureSpec = parse(node.copy(configuration =
        values(node).mapValues { (k, v) ->
            if (k in setOf("name", "displayId", "sessionId", "gestureId", "speed") && v is JsonPrimitive && v.isString)
                JsonPrimitive(InputReferences.render(InputReferences.resolve(v.content, source).value)) else v
        }, boundParameters = emptyMap()))
    val definitions by lazy { providers.map { id -> CapabilityDefinition(
        id = "builtin.$id", kind = if (id == RECORDING) CapabilityKind.CONDITION else CapabilityKind.ACTION,
        name = titles.getValue(id), category = "输入与交互", icon = "material:Gesture",
        keywords = listOf("手势", "录制", "回放", "多指", "注入"),
        description = when (id) {
            START -> "监听和控制条就绪后开始；动作结束不停止录制"
            STOP -> "结束当前会话，保存完成后返回手势 ID；可选择丢弃"
            TOGGLE -> "原子切换当前录制会话，默认结束时保存"
            PLAY -> "回放手势库中的多指手势；真实触屏取消，默认保持原始屏幕几何"
            else -> "读取当前用户真实采集状态；不可用时报告错误，不冒充未录制"
        }, script = ScriptNode(provider = id, timeoutMs = if (id == PLAY) 0 else 30_000,
            configuration = if (id == PLAY) mapOf("gestureId" to JsonPrimitive(RESULT_ID_REFERENCE)) else emptyMap()),
        parameters = buildList {
            fun text(key:String,label:String,value:String="") { add(ParameterField(key,label,defaultValue=JsonPrimitive(value))) }
            fun choice(key:String,label:String,vararg options:String) { add(ParameterField(key,label,ParameterType.CHOICE,defaultValue=JsonPrimitive(options.first()),choices=options.toList())) }
            if(id in setOf(START,TOGGLE)) { text("name","手势名称","手势");choice("showTrace","显示轨迹","false","true") }
            if(id in setOf(START,TOGGLE,PLAY))text("displayId","显示屏 ID","0")
            if(id in setOf(STOP,TOGGLE)) { choice("save","保存录制","true","false");text("sessionId","会话 ID") }
            if(id==PLAY) {text("gestureId","手势 ID",RESULT_ID_REFERENCE);text("speed","回放速度","1");choice("fit","屏幕适配","ORIGINAL","SCALE","ROTATE_SCALE")}
        },
        outputs = if (id == RECORDING) "Boolean：是否正在采集" else "gestureResult：会话 ID、手势 ID、时长、采样/事件数、结束原因、截断标记", createdAt = 0,
    ) } }
}
