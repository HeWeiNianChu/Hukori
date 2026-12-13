package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable enum class DialogKind(val title: String) {
    ALERT("显示对话框"), MENU("显示菜单对话框"), INPUT("显示输入对话框"), CHOICE("显示选择对话框"), LIST("显示列表对话框")
}
@Serializable enum class DialogSourceKind { CONFIGURED, JSON, TEXT, REFERENCE }
@Serializable enum class DialogTimeoutMode { OFF, FIXED, IDLE }
@Serializable enum class DialogCapture { NONE, SURFACE, ROUNDED_OVERLAY }
@Serializable enum class DialogFieldKind(val title: String) {
    TEXT("文本"), MULTILINE("多行文本"), PASSWORD("密码"), INTEGER("整数"), DECIMAL("小数"), EMAIL("邮箱"), PHONE("电话"), SWITCH("开关"), SINGLE("单选"), MULTIPLE("多选")
}
@Serializable data class DialogInsets(val left: Float = 24f, val top: Float = 24f, val right: Float = 24f, val bottom: Float = 24f)
@Serializable data class DialogStyle(
    val theme: String = "APP", val bottom: Boolean = false,
    val fontSizeSp: Float = 0f, val fontScale: Float = 1f, val letterSpacing: Float = 0f, val lineSpacing: Float = 0f,
    val widthDp: Float = 0f, val widthPercent: Float = 0f, val heightDp: Float = 0f,
    val margin: DialogInsets = DialogInsets(), val padding: DialogInsets = DialogInsets(), val itemSpacing: Float = 8f,
    val windowType: Int = 2008, val capture: DialogCapture = DialogCapture.NONE,
)
@Serializable data class DialogSource(val kind: DialogSourceKind = DialogSourceKind.CONFIGURED, val text: String = "", val delimiter: String = "\n",
    val titlePath: String = "", val descriptionPath: String = "", val valuePath: String = "", val iconPath: String = "", val selectedPath: String = "")
@Serializable data class DialogActionStep(val node: ScriptNode? = null, val commandId: String = "", val arguments: Map<String, JsonElement> = emptyMap(), val returns: Map<String, String> = emptyMap(), val editorId: String = "", val editor: EditorMetadata = EditorMetadata())
@Serializable data class DialogButton(val id: String = "ok", val label: String = "确定", val submit: Boolean = true, val value: JsonElement = JsonNull, val actions: List<DialogActionStep> = emptyList(), val editorId: String = "", val editor: EditorMetadata = EditorMetadata())
@Serializable data class DialogItem(val id: String = "", val title: String = "", val description: String = "", val value: JsonElement = JsonNull,
    val icon: String = "", val selected: Boolean = false, val enabled: Boolean = true, val raw: JsonElement = JsonNull, val actions: List<DialogActionStep> = emptyList(), val editorId: String = "", val editor: EditorMetadata = EditorMetadata())
@Serializable data class DialogField(val key: String = "input1", val label: String = "", val hint: String = "", val kind: DialogFieldKind = DialogFieldKind.TEXT,
    val initial: JsonElement = JsonNull, val required: Boolean = false, val maxLength: Int = 4096, val minimum: Double? = null, val maximum: Double? = null,
    val options: List<DialogItem> = emptyList(), val editorId: String = "", val editor: EditorMetadata = EditorMetadata())
@Serializable data class DialogSpec(
    val version: Int = 1, val kind: DialogKind = DialogKind.ALERT, val title: String = "", val message: String = "",
    val source: DialogSource = DialogSource(), val style: DialogStyle = DialogStyle(),
    val outsideDismiss: Boolean = true, val timeoutMode: DialogTimeoutMode = DialogTimeoutMode.OFF, val timeoutMs: Long = 0,
    val multiple: Boolean = false, val confirm: Boolean = true, val bottomConfirm: Boolean = true,
    val search: Boolean = true, val batchSelection: Boolean = true, val selectionKey: String = "selectedItems",
    val items: List<DialogItem> = emptyList(), val fields: List<DialogField> = emptyList(),
    val buttons: List<DialogButton> = if(kind == DialogKind.MENU) listOf(DialogButton("cancel", "取消", false)) else listOf(DialogButton("cancel", "取消", false), DialogButton()),
)
@Serializable data class DialogRequest(val id: String, val userId: Int, val generation: Long, val spec: DialogSpec,
    val appearance: AppearancePreferences = AppearancePreferences())
@Serializable data class DialogReply(val status: String, val buttonId: String = "", val indices: List<Int> = emptyList(),
    val fields: Map<String, JsonElement> = emptyMap(), val shownNanos: Long = 0, val finishedNanos: Long = 0, val error: String = "")
@Serializable data class DialogWindowLevel(val type: Int, val name: String, val layer: Int, val available: Boolean, val reason: String = "")
@Serializable data class DialogHostState(val connected: Boolean = false, val version: Int = 1, val levels: List<DialogWindowLevel> = emptyList(),
    val captureAvailable: Boolean = false, val error: String = "", val inputPickerVersion: Int = 0)

data class DialogResult(val spec: DialogSpec, val reply: DialogReply, val data: Map<String, Any?>, val callbacks: List<DialogActionStep>) {
    fun outputs(key: String): Map<String, Any?> = buildMap {
        put(key.ifBlank { "dialogResult" }, data)
        if(spec.kind in setOf(DialogKind.LIST, DialogKind.CHOICE, DialogKind.MENU) && spec.selectionKey.isNotBlank()) put(spec.selectionKey, data["values"])
        spec.fields.forEach { put(it.key, (data["fields"] as Map<*, *>)[it.key]) }
    }
    fun redacted(outputs: Map<String, Any?>): Map<String, Any?> {
        val passwords = spec.fields.filter { it.kind == DialogFieldKind.PASSWORD }.map { it.key }.toSet()
        fun redact(v: Any?): Any? = if(v is Map<*, *>) v.entries.associate { (k,x) -> k to if(k in passwords) "••••" else redact(x) } else v
        return outputs.mapValues { (k,v) -> if(k in passwords) "••••" else redact(v) }
    }
}

object DialogCapabilities {
    const val MIN_RUNTIME_VERSION = 19
    const val MAX_BYTES = 2 * 1024 * 1024
    const val MAX_DEPTH = 16
    val providers = DialogKind.entries.map { "ui.dialog.${it.name.lowercase()}" }.toSet()
    fun provider(kind: DialogKind) = "ui.dialog.${kind.name.lowercase()}"
    fun providerOf(node:ScriptNode):String = node.provider.takeIf { it in providers } ?: node.component?.id?.takeIf { it.startsWith("builtin.action.dialog.") }?.replace("builtin.action.dialog.","ui.dialog.").orEmpty()
    fun kind(provider: String) = DialogKind.entries.first { provider(it) == provider }
    fun default(kind: DialogKind) = DialogSpec(kind = kind, fields = if(kind == DialogKind.INPUT) listOf(DialogField()) else emptyList())
    val definitions by lazy { DialogKind.entries.map { kind ->
        CapabilityDefinition(id = "builtin.action.dialog.${kind.name.lowercase()}", name = kind.title, category = "交互对话框",
            description = "Miuix 系统对话框，支持独立样式、结构化数据和异步结果", keywords = listOf("弹窗", "对话框", "Dialog", "菜单", "表单", "列表"), icon = "material:Chat",
            parameters = listOf(ParameterField("spec", "对话框配置", multiline = true, defaultValue = JsonPrimitive(Wire.json.encodeToString(default(kind))))),
            script = ScriptNode(provider = provider(kind)), createdAt = 0)
    } }
    fun config(spec: DialogSpec): Map<String, JsonElement> = mapOf("spec" to JsonPrimitive(Wire.json.encodeToString(spec)))
    fun parse(node: ScriptNode): DialogSpec {
        val raw = (node.configuration + node.boundParameters + node.component?.arguments.orEmpty())["spec"] ?: return default(kind(providerOf(node)))
        val text = if(raw is JsonPrimitive && raw.isString) raw.content else raw.toString()
        require(text.toByteArray().size <= MAX_BYTES) { "对话框配置过大" }; DictionaryValues.checkJsonDepth(text, 96)
        return Wire.json.decodeFromString<DialogSpec>(text).copy(kind = kind(providerOf(node)))
    }
    private val reserved = setOf("context", "hook", "hukori", "shortx", "console", "activity", "ui", "data", "input", "hw", "battery", "Packages", "importClass", "importPackage")
    fun key(name: String) { require(name.matches(Regex("[a-zA-Z_][a-zA-Z0-9_]{0,63}")) && name !in reserved && !name.startsWith("__hukori_")) { "上下文变量名无效：$name" } }
    fun validate(spec: DialogSpec, outputKey: String = "dialogResult") {
        require(spec.version == 1) { "不支持的对话框配置版本" }
        require(spec.title.length <= 8192 && spec.message.length <= 131072)
        require(spec.timeoutMs in 0..31536000000L) { "超时须在 0 到 365 天之间" }
        val s = spec.style
        require(s.theme in setOf("APP", "SYSTEM", "LIGHT", "DARK", "MONET_SYSTEM", "MONET_LIGHT", "MONET_DARK")) { "未知主题模式" }
        require(s.fontSizeSp == 0f || s.fontSizeSp in 8f..96f) { "字号应为 8–96 sp，或 0 使用主题默认" }
        require(s.fontScale.isFinite() && s.fontScale in .5f..3f && s.letterSpacing in -2f..20f && s.lineSpacing in 0f..100f)
        require(s.widthDp in 0f..4096f && s.heightDp in 0f..4096f && s.widthPercent in 0f..100f && s.itemSpacing in 0f..128f)
        listOf(s.margin,s.padding).forEach { require(listOf(it.left,it.top,it.right,it.bottom).all { v -> v.isFinite() && v in 0f..512f }) }
        require(s.windowType in 1..2999) { "窗口类型无效" }
        require(spec.items.size <= 10000 && spec.fields.size <= 64 && spec.buttons.size <= 16)
        spec.items.forEach { require(it.title.length<=8192 && it.description.length<=32768 && it.icon.length<=1024 && it.id.length<=128) { "条目内容过长" } }
        require(spec.source.text.length<=MAX_BYTES && spec.source.delimiter.length<=256)
        require(spec.buttons.all { it.label.length<=1024 && it.id.length<=128 })
        val output = outputKey.ifBlank { "dialogResult" }; key(output)
        val keys = spec.fields.map { it.key } + listOfNotNull(spec.selectionKey.takeIf { spec.kind in setOf(DialogKind.CHOICE,DialogKind.LIST,DialogKind.MENU) && it.isNotEmpty() }) + output
        keys.forEach(::key); require(keys.distinct().size == keys.size) { "输出变量名称重复" }
        require(spec.buttons.all { it.id.isNotBlank() && it.label.isNotBlank() } && spec.buttons.map { it.id }.distinct().size == spec.buttons.size) { "按钮标识重复或内容为空" }
        spec.fields.forEach { f ->
            require(f.maxLength in 1..131072 && f.options.size <= 10000 && f.label.length<=8192 && f.hint.length<=8192)
            require(f.minimum?.isFinite() != false && f.maximum?.isFinite() != false && (f.minimum == null || f.maximum == null || f.minimum <= f.maximum)) { "输入范围无效" }
        }
        if(spec.kind == DialogKind.INPUT || (spec.kind in setOf(DialogKind.CHOICE, DialogKind.LIST) && (spec.multiple || spec.confirm)))
            require(spec.buttons.any { it.submit }) { "请保留一个确认按钮" }
        require(spec.items.map { it.id }.filter(String::isNotBlank).let { it.distinct().size == it.size }) { "条目标识重复" }
    }
    /** Legacy rows get deterministic editor identities once; updates retain them through reorder/rename. */
    fun editorIds(spec: DialogSpec): DialogSpec {
        fun steps(values: List<DialogActionStep>, prefix:String)=values.mapIndexed { i,v->v.copy(editorId=v.editorId.ifBlank { "$prefix-step-$i" }) }
        fun items(values:List<DialogItem>,prefix:String)=values.mapIndexed{i,v->v.copy(editorId=v.editorId.ifBlank{"$prefix-item-$i"},actions=steps(v.actions,"$prefix-item-$i"))}
        return spec.copy(fields=spec.fields.mapIndexed{i,f->f.copy(editorId=f.editorId.ifBlank{"field-$i"},options=items(f.options,"field-$i"))},
            buttons=spec.buttons.mapIndexed{i,b->b.copy(editorId=b.editorId.ifBlank{"button-$i"},actions=steps(b.actions,"button-$i"))},items=items(spec.items,"dialog"))
    }
    fun actions(spec: DialogSpec) = spec.buttons.flatMap { it.actions } + spec.items.flatMap { it.actions }
    fun walk(nodes: List<ScriptNode>, depth: Int = 0): List<ScriptNode> = NodeTree.walk(nodes,depth)
    fun mapChildren(node:ScriptNode,transform:(ScriptNode)->ScriptNode):ScriptNode = mapSteps(node) { it.copy(node=it.node?.let(transform)) }
    fun mapSteps(node:ScriptNode,transform:(DialogActionStep)->DialogActionStep):ScriptNode {
        if(providerOf(node) !in providers)return node
        val s=parse(node)
        val updated=s.copy(buttons=s.buttons.map { it.copy(actions=it.actions.map(transform)) },items=s.items.map { it.copy(actions=it.actions.map(transform)) })
        if(node.component!=null)return node.copy(component=node.component.copy(arguments=node.component.arguments+config(updated)))
        return node.copy(configuration=node.configuration+config(updated),boundParameters=node.boundParameters-"spec")
    }
    fun json(value: Any?, depth: Int = 0): JsonElement {
        require(depth <= 32) { "数据嵌套过深" }
        return when(value) {
            null -> JsonNull
            is JsonElement -> value
            is String -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            is Byte, is Short, is Int, is Long -> JsonPrimitive((value as Number).toLong())
            is Float, is Double -> { val n = (value as Number).toDouble(); require(n.isFinite()); JsonPrimitive(n) }
            is Map<*, *> -> { require(value.keys.all { it is String }); JsonObject(value.entries.associate { it.key as String to json(it.value,depth+1) }) }
            is Iterable<*> -> JsonArray(value.map { json(it,depth+1) })
            is Array<*> -> JsonArray(value.map { json(it,depth+1) })
            else -> error("对话框数据不能包含对象实例：${value.javaClass.simpleName}")
        }
    }
    /** Literal preview leaves unknown tokens as text; it never reads runtime data. */
    fun preview(spec: DialogSpec): DialogSpec = resolve(spec, object: InputReferences.Source {
        override fun names(kind: InputReferences.Kind) = emptyList<String>()
        override fun get(kind: InputReferences.Kind, name: String): InputReferences.Value? = null
    })
    fun resolve(original: DialogSpec, source: InputReferences.Source): DialogSpec {
        fun text(s: String) = InputReferences.render(InputReferences.resolve(s, source).value)
        var spec = original
        val input = original.source
        if(input.kind != DialogSourceKind.CONFIGURED) {
            val content = when(input.kind) {
                DialogSourceKind.REFERENCE -> json(InputReferences.resolve(input.text, source).value)
                DialogSourceKind.JSON -> { val s = text(input.text); require(s.toByteArray().size <= MAX_BYTES); DictionaryValues.checkJsonDepth(s,32); Wire.json.parseToJsonElement(s) }
                DialogSourceKind.TEXT -> JsonArray(if(input.text.isEmpty()) emptyList() else text(input.text).let { if(input.delimiter.isEmpty())listOf(it)else it.split(input.delimiter) }.map(::JsonPrimitive))
                else -> JsonNull
            }
            val envelope = content as? JsonObject
            fun string(k: String, default: String) = (envelope?.get(k) as? JsonPrimitive)?.contentOrNull ?: default
            spec = spec.copy(title = string("title",spec.title),message = string("message",spec.message))
            if(spec.kind == DialogKind.INPUT) {
                val array = (envelope?.get("fields") ?: content) as? JsonArray ?: error("输入数据需要字段数组或包含 fields 的对象")
                spec = spec.copy(fields = array.mapIndexed { i,row -> if(row is JsonPrimitive)DialogField(key="input${i+1}",label=row.contentOrNull.orEmpty())else Wire.json.decodeFromJsonElement<DialogField>(row) })
            } else if(spec.kind == DialogKind.ALERT) {
                if(content is JsonPrimitive) spec = spec.copy(message = content.contentOrNull.orEmpty())
                else if(content is JsonArray)spec = spec.copy(message=content.joinToString("\n") { InputReferences.render(CapabilityRules.plain(it)) })
                envelope?.get("buttons")?.let { spec = spec.copy(buttons = Wire.json.decodeFromJsonElement<List<DialogButton>>(it).map { button -> button.copy(actions=original.buttons.find { configured -> configured.id==button.id }?.actions.orEmpty()) }) }
            } else {
                val array = (envelope?.get("items") ?: content) as? JsonArray ?: error("列表数据需要数组或包含 items 的对象")
                spec = spec.copy(items = array.mapIndexed { i,row -> item(row,i,input) })
            }
        }
        fun expand(item: DialogItem, i: Int) = item.copy(id = item.id.ifBlank { "item$i" },title = text(item.title),description = text(item.description),icon = text(item.icon),
            value = if(item.value is JsonPrimitive && item.value.isString && input.kind == DialogSourceKind.CONFIGURED) JsonPrimitive(text(item.value.content)) else item.value)
        spec = spec.copy(title = text(spec.title),message = text(spec.message),source = DialogSource(),
            items = spec.items.mapIndexed { i,it -> expand(it,i) }, buttons = spec.buttons.map { it.copy(label = text(it.label)) },
            fields = spec.fields.map { f -> f.copy(label = text(f.label),hint = text(f.hint),options = f.options.mapIndexed { i,it -> expand(it,i) },initial = if(f.initial is JsonPrimitive && f.initial.isString) json(InputReferences.resolve(f.initial.content,source).value) else f.initial) })
        return spec
    }
    private fun item(raw: JsonElement, i: Int, source: DialogSource): DialogItem {
        val obj = raw as? JsonObject ?: return DialogItem(id = "item$i", title = InputReferences.render(CapabilityRules.plain(raw)), value = raw, raw = raw)
        fun get(path: String, vararg aliases: String): JsonElement? = if(path.isNotBlank()) ReferencePaths.read(CapabilityRules.plain(obj),path)?.let { json(it.value) } else aliases.firstNotNullOfOrNull { obj[it] }
        fun str(value: JsonElement?) = value?.let { InputReferences.render(CapabilityRules.plain(it)) }.orEmpty()
        return DialogItem(id = str(obj["id"]).ifBlank { "item$i" }, title = str(get(source.titlePath,"title","name","label")),
            description = str(get(source.descriptionPath,"description","summary","message")),value = get(source.valuePath,"__value","value") ?: raw,
            icon = str(get(source.iconPath,"__icon","icon")),selected = (get(source.selectedPath,"selected","__selected","isSelectedByDefault") as? JsonPrimitive)?.booleanOrNull == true,
            enabled = (obj["enabled"] as? JsonPrimitive)?.booleanOrNull != false,raw = raw)
    }
    fun initialIndices(spec: DialogSpec): List<Int> = spec.items.indices.filter { spec.items[it].enabled && spec.items[it].selected }.let { if(spec.multiple)it else it.take(1) }
    fun initialField(field: DialogField): JsonElement = if(field.initial != JsonNull) field.initial else when(field.kind) {
        DialogFieldKind.SWITCH -> JsonPrimitive(false)
        DialogFieldKind.SINGLE -> field.options.firstOrNull { it.selected && it.enabled }?.value ?: JsonNull
        DialogFieldKind.MULTIPLE -> JsonArray(field.options.filter { it.selected && it.enabled }.map { it.value })
        else -> JsonPrimitive("")
    }
    fun fieldValue(field: DialogField, raw: JsonElement): JsonElement {
        val text = (raw as? JsonPrimitive)?.contentOrNull.orEmpty()
        val empty = raw == JsonNull || raw is JsonArray && raw.isEmpty() || raw is JsonPrimitive && raw.isString && text.isBlank()
        require(!field.required || !empty) { "${field.label.ifBlank { field.key }}不能为空" }
        val options = field.options.filter { it.enabled }.map { it.value }
        if(empty && !field.required) return when(field.kind) { DialogFieldKind.INTEGER,DialogFieldKind.DECIMAL,DialogFieldKind.SINGLE -> JsonNull; DialogFieldKind.MULTIPLE -> JsonArray(emptyList()); else -> raw }
        return when(field.kind) {
            DialogFieldKind.SWITCH -> { require((raw as? JsonPrimitive)?.booleanOrNull != null) { "开关值需要 Boolean" }; JsonPrimitive(raw.jsonPrimitive.boolean) }
            DialogFieldKind.SINGLE -> { require(raw in options) { "请选择有效选项" }; raw }
            DialogFieldKind.MULTIPLE -> { require(raw is JsonArray && raw.all { it in options }) { "多选值无效" }; JsonArray(options.filter { it in raw }) }
            DialogFieldKind.INTEGER,DialogFieldKind.DECIMAL -> {
                val number = if(field.kind == DialogFieldKind.INTEGER) text.toLongOrNull() ?: error("请输入整数") else text.toDoubleOrNull()?.takeIf(Double::isFinite) ?: error("请输入有效小数")
                require(field.minimum == null || number.toDouble() >= field.minimum) { "小于最小值" }; require(field.maximum == null || number.toDouble() <= field.maximum) { "超过最大值" }
                if(field.kind == DialogFieldKind.INTEGER)JsonPrimitive(number.toLong()) else JsonPrimitive(number.toDouble())
            }
            else -> {
                require(raw is JsonPrimitive && raw.isString && text.length <= field.maxLength) { "输入长度或类型无效" }
                if(field.kind == DialogFieldKind.EMAIL) require(text.count { it == '@' } == 1 && text.substringBefore('@').isNotEmpty() && text.substringAfter('@').contains('.')) { "邮箱格式无效" }
                if(field.kind == DialogFieldKind.PHONE) require(text.length in 3..64 && text.all { it.isDigit() || it in "+()- .#*" }) { "电话格式无效" }
                raw
            }
        }
    }
    fun result(spec: DialogSpec, reply: DialogReply): DialogResult {
        require(reply.error.isEmpty()) { reply.error }
        require(reply.status in setOf("confirmed","cancelled","back","outside","timeout")) { "关闭原因无效" }
        val confirmed = reply.status == "confirmed"
        val button = spec.buttons.find { it.id == reply.buttonId }
        val menuIndex = reply.indices.singleOrNull()?.takeIf { it in spec.items.indices && spec.items[it].enabled }
        if(confirmed) require(button?.submit == true || spec.kind == DialogKind.MENU && menuIndex != null || spec.kind in setOf(DialogKind.LIST,DialogKind.CHOICE) && !spec.multiple && !spec.confirm) { "缺少明确提交操作" }
        require(reply.status != "outside" || spec.outsideDismiss)
        require(reply.status != "timeout" || spec.timeoutMode != DialogTimeoutMode.OFF && spec.timeoutMs>0) { "此对话框没有启用超时" }
        if(reply.status == "cancelled") require(button?.submit == false)
        val indices = if(confirmed) reply.indices.distinct().sorted().also { ids ->
            require(ids.all { it in spec.items.indices && spec.items[it].enabled } && (spec.multiple || ids.size <= 1)) { "选中索引无效" }
        } else emptyList()
        val fields = if(confirmed) spec.fields.associate { it.key to CapabilityRules.plain(fieldValue(it, reply.fields[it.key] ?: initialField(it))) } else emptyMap()
        val values = if(confirmed && spec.kind == DialogKind.ALERT && button != null && button.value != JsonNull) listOf(CapabilityRules.plain(button.value)) else indices.map { CapabilityRules.plain(spec.items[it].value) }
        val data = linkedMapOf<String, Any?>("status" to reply.status,"buttonId" to reply.buttonId,"values" to values,"items" to indices.map { spec.items[it].let { item -> CapabilityRules.plain(item.raw.takeIf { it != JsonNull } ?: json(mapOf("id" to item.id,"title" to item.title,"description" to item.description,"value" to CapabilityRules.plain(item.value)))) } },"indices" to indices,"fields" to fields)
        val callbacks = if(spec.kind == DialogKind.MENU && confirmed && menuIndex != null) spec.items[menuIndex].actions else if(reply.status in setOf("confirmed","cancelled"))button?.actions.orEmpty()else emptyList()
        return DialogResult(spec,reply,data,callbacks)
    }
    /** Executable steps stay in the backend; renderer receives data only. */
    fun presentation(spec: DialogSpec) = spec.copy(buttons = spec.buttons.map { it.copy(actions = emptyList()) },items = spec.items.map { it.copy(actions = emptyList()) },fields=spec.fields.map { f -> f.copy(options=f.options.map { it.copy(actions=emptyList()) }) })
}
