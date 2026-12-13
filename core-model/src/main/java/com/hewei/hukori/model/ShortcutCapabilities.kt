package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

/** Versioned portable data; never a Parcel blob, Intent URI or generated script. */
@Serializable data class ShortcutExtra(val type:String, val value:String?=null,
    val items:List<String?> = emptyList(), val entries:Map<String,ShortcutExtra> = emptyMap())
@Serializable data class ShortcutIntent(val action:String?=null, val data:String?=null, val mimeType:String?=null,
    val packageName:String?=null, val componentPackage:String?=null, val componentClass:String?=null,
    val flags:Int=0, val categories:List<String> = emptyList(), val identifier:String?=null,
    val sourceBounds:List<Int>?=null, val extras:Map<String,ShortcutExtra>?=null, val selector:ShortcutIntent?=null,
    val contentUserHint:Int?=null)
@Serializable data class ShortcutTarget(val version:Int=1, val packageName:String="", val userId:Int=-1,
    val id:String="", val label:String="", val startingTheme:String?=null, val intents:List<ShortcutIntent> = emptyList(),
    val profile:String="")
@Serializable data class ShortcutChoice(val target:ShortcutTarget, val dynamic:Boolean=false, val manifest:Boolean=false,
    val pinned:Boolean=false, val enabled:Boolean=true, val disabledReason:String="")
@Serializable data class ShortcutList(val items:List<ShortcutChoice> = emptyList(), val error:String="",val truncated:Boolean=false)
@Serializable data class CapabilityCaptureRequest(val kind:String, val packageName:String="",val userId:Int=-1,val profile:String="")
@Serializable data class CapabilityCaptureResult(val status:String, val uid:String="", val shortcut:ShortcutTarget?=null,val error:String="")

object ShortcutCapabilities {
    const val APP="application.shortcut"
    const val PINNED="application.shortcut.pinned"
    const val MIN_RUNTIME_VERSION=60
    const val MAX_BYTES=128*1024
    val providers=setOf(APP,PINNED)
    fun configuration(target:ShortcutTarget)=mapOf("shortcut" to JsonPrimitive(Wire.json.encodeToString(target)))
    private val scalarTypes = setOf("NULL", "STRING", "BOOLEAN", "INT", "LONG", "DOUBLE", "FLOAT", "BYTE", "SHORT", "CHAR")
    private val arrayTypes = (scalarTypes - "NULL").mapTo(HashSet()) { "${it}_ARRAY" }
    private val persistableTypes = setOf("NULL", "STRING", "BOOLEAN", "INT", "LONG", "DOUBLE",
        "STRING_ARRAY", "BOOLEAN_ARRAY", "INT_ARRAY", "LONG_ARRAY", "DOUBLE_ARRAY", "PERSISTABLE_BUNDLE")

    fun parse(values: Map<String, JsonElement>): ShortcutTarget {
        val value = values["shortcut"] ?: return ShortcutTarget()
        if (value == JsonNull || value is JsonPrimitive && value.content.isBlank()) return ShortcutTarget()
        // Check before the recursive JSON decoder (including imported object-form configurations).
        fun checkTree(node: JsonElement, depth: Int, budget: LongArray) {
            require(depth <= 48 && ++budget[0] <= 16_384) { "快捷方式配置嵌套或数量超过预算" }
            when (node) {
                is JsonPrimitive -> budget[1] += node.content.length
                is JsonArray -> node.forEach { checkTree(it, depth + 1, budget) }
                is JsonObject -> node.forEach { (key, child) ->
                    budget[1] += key.length
                    checkTree(child, depth + 1, budget)
                }
            }
            require(budget[1] <= MAX_BYTES) { "快捷方式配置超过预算" }
        }
        val text = if (value is JsonPrimitive) value.content else {
            checkTree(value, 0, longArrayOf(0, 0))
            value.toString()
        }
        require(text.length <= MAX_BYTES && text.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) { "快捷方式配置超过预算" }
        DictionaryValues.checkJsonDepth(text, 48)
        return Wire.json.decodeFromString(text)
    }
    fun parse(node: ScriptNode) = parse(node.configuration + node.boundParameters)

    fun validate(target: ShortcutTarget, complete: Boolean = true) {
        require(target.profile.isEmpty() || ApplicationProfileKey.parse(target.profile) != null) { "快捷方式所属资料无效" }
        require(target.version == 1) { "不支持的快捷方式数据版本" }
        require(target.packageName.length <= 256 && target.label.length <= 1024 && target.id.length <= 1024 && target.userId >= -1) { "快捷方式身份无效" }
        if (complete) require(target.packageName.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")) && target.id.isNotBlank()) { "请选择快捷方式" }
        require(target.intents.size <= 16) { "快捷方式启动栈超过 16 项" }
        var nodes = 0
        var characters = 0L
        fun text(value: String?) {
            characters += value?.length ?: 0
            require(characters <= MAX_BYTES) { "快捷方式快照超过预算" }
        }
        text(target.packageName); text(target.id); text(target.label); text(target.startingTheme)
        fun scalar(type: String, value: String?) {
            text(value)
            if (type == "NULL") { require(value == null) { "NULL 类型不能携带值" }; return }
            if (type == "STRING") return
            require(value != null) { "快捷方式附加值不可为空" }
            require(when (type) {
                "BOOLEAN" -> value == "true" || value == "false"
                "INT" -> value.toIntOrNull() != null
                "LONG" -> value.toLongOrNull() != null
                "DOUBLE" -> value.toDoubleOrNull() != null
                "FLOAT" -> value.toFloatOrNull() != null
                "BYTE" -> value.toByteOrNull() != null
                "SHORT" -> value.toShortOrNull() != null
                "CHAR" -> value.length == 1
                else -> false
            }) { "快捷方式附加值与类型不一致：$type" }
        }
        fun extra(value: ShortcutExtra, depth: Int, persistable: Boolean) {
            require(depth <= 8 && ++nodes <= 2048 && value.entries.size <= 256 && value.items.size <= 4096) { "快捷方式附加数据超过预算" }
            require(value.type in scalarTypes || value.type in arrayTypes || value.type in setOf("BUNDLE", "PERSISTABLE_BUNDLE")) { "不支持的快捷方式附加类型：${value.type}" }
            require(!persistable || value.type in persistableTypes) { "PersistableBundle 不能保存 ${value.type}" }
            val array = value.type in arrayTypes
            val bundle = value.type == "BUNDLE" || value.type == "PERSISTABLE_BUNDLE"
            require((array || value.items.isEmpty()) && (bundle || value.entries.isEmpty()) && (!(array || bundle) || value.value == null)) { "快捷方式附加类型与数据不一致" }
            if (array) value.items.forEach { scalar(value.type.removeSuffix("_ARRAY"), it) }
            else if (!bundle) scalar(value.type, value.value)
            value.entries.forEach { (key, item) ->
                require(key.length <= 1024); text(key)
                extra(item, depth + 1, value.type == "PERSISTABLE_BUNDLE")
            }
        }
        fun intent(value: ShortcutIntent, depth: Int) {
            require(depth <= 4 && ++nodes <= 2048) { "快捷方式 Intent 嵌套过深" }
            require((value.componentClass == null) == (value.componentPackage == null)) { "快捷方式组件身份不完整" }
            require(value.packageName == null || value.selector == null) { "Intent 的 package 与 selector 不能同时设置" }
            require(value.categories.size <= 64 && value.sourceBounds?.size.let { it == null || it == 4 } && (value.extras?.size ?: 0) <= 256) { "快捷方式 Intent 数据无效" }
            listOf(value.action, value.data, value.mimeType, value.packageName, value.componentPackage, value.componentClass, value.identifier).forEach(::text)
            value.categories.forEach(::text)
            value.extras?.forEach { (key, item) -> require(key.length <= 1024); text(key); extra(item, 0, false) }
            value.selector?.let { intent(it, depth + 1) }
        }
        target.intents.forEach { intent(it, 0) }
        require(Wire.json.encodeToString(target).toByteArray(Charsets.UTF_8).size <= MAX_BYTES) { "快捷方式快照超过 128 KiB" }
    }
    fun validate(node:ScriptNode,complete:Boolean=true) {
        if(node.provider !in providers)return
        val target=parse(node);validate(target,complete)
        require(node.provider==PINNED || target.intents.isEmpty()) {"应用快捷方式按身份执行，不接收固定快照"}
    }
    fun definition(provider:String)=definitions.find{it.script?.provider==provider}
    val definitions=listOf(APP to "应用快捷方式",PINNED to "固定的快捷方式").map { (id,name)->
        CapabilityDefinition("builtin.action.$id",1,CapabilityKind.ACTION,name,
            category="应用",icon="material:Shortcut",keywords=listOf("快捷方式","Shortcut"),
            description=if(id==APP)"选择应用发布的快捷方式，按应用、用户及 ID 启动，保留完整启动栈"
                else "选择已固定的快捷方式，或临时采集应用发起的固定请求；不改变桌面的处理流程",
            parameters=listOf(ParameterField("shortcut","快捷方式",ParameterType.TEXT,defaultValue=JsonPrimitive(""))),
            script=ScriptNode(provider=id),createdAt=0)
    }
}
