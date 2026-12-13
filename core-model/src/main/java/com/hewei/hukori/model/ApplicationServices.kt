package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.math.BigDecimal
import java.util.UUID

@Serializable enum class IntentExtraType { STRING, BOOLEAN, INT, LONG, FLOAT, DOUBLE, STRING_ARRAY, BOOLEAN_ARRAY, INT_ARRAY, LONG_ARRAY, FLOAT_ARRAY, DOUBLE_ARRAY }
@Serializable data class IntentExtra(val id: String = UUID.randomUUID().toString(), val key: String = "",
    val type: IntentExtraType = IntentExtraType.STRING, val value: String = "", val editor: EditorMetadata = EditorMetadata())
@Serializable data class IntentExtras(val extras: List<IntentExtra> = emptyList())
data class ApplicationComponent(val packageName: String, val className: String, val profile: ApplicationProfileKey? = null) {
    val flattened: String get() = "$packageName/$className"
    val reference: String get() = profile?.qualify(flattened) ?: flattened
}
data class ApplicationIntent(val component: ApplicationComponent?, val action: String, val data: String,
    val mime: String, val categories: List<String>, val flags: Int, val extras: Map<String, Any>)

/** One-shot calls and fresh condition snapshots. No system-version admission whitelist. */
object ApplicationServices {
    const val MIN_RUNTIME_VERSION = 59
    const val SUSPEND = "system.app.suspend"
    const val UNSUSPEND = "system.app.unsuspend"
    const val KILL = "system.process.kill"
    const val START_SERVICE = "system.service.start"
    const val STOP_SERVICE = "system.service.stop"
    const val SIM = "system.sim.control"
    const val FOCUS = "system.audio.focus"
    const val START_PROCESS = "system.process.start"
    const val START_ACTIVITY = "system.activity.start"
    const val SERVICE_RUNNING = "system.service.running.match"
    const val WINDOW_FOCUS = "system.app.window.focus.match"
    const val MEMORY = "system.memory.available.match"
    const val ACTIVITY_VISIBLE = "system.activity.visible.match"
    const val LIMIT = 256
    val packageActions = setOf(SUSPEND, UNSUSPEND, START_PROCESS)
    val intentActions = setOf(START_ACTIVITY, START_SERVICE)
    val conditions = setOf(SERVICE_RUNNING, WINDOW_FOCUS, MEMORY, ACTIVITY_VISIBLE)
    val actions = packageActions + intentActions + setOf(KILL, STOP_SERVICE, SIM, FOCUS)
    val providers = actions + conditions
    val pages = intentActions
    fun provider(node: ScriptNode): String = node.component?.id?.removePrefix("builtin.")?.takeIf { it in providers } ?: node.provider
    val definitions: List<CapabilityDefinition> by lazy {
        fun text(key: String, label: String, default: String = "", multiline: Boolean = false) =
            ParameterField(key, label, defaultValue = JsonPrimitive(default), multiline = multiline)
        fun choice(key: String, label: String, vararg options: String) = ParameterField(key, label, ParameterType.CHOICE,
            defaultValue = JsonPrimitive(options.first()), choices = options.toList())
        val packages = text("packages", "应用包名（每行一个）", multiline = true)
        val sets = text("applicationSetIds", "应用集 ID（每行一个）", multiline = true)
        val components = text("components", "组件（每行 包名/类名）", multiline = true)
        val combination = choice("combination", "多项匹配", "ANY", "ALL")
        val intent = listOf(text("component", "组件（包名/类名）"), text("action", "Action"), text("data", "Data / URI"),
            text("mime", "MIME 类型"), text("categories", "Category（每行一个）", multiline = true), text("flags", "Flags（十进制 / 0x十六进制）", "0"),
            ParameterField("spec", "Extras", defaultValue = JsonPrimitive(Wire.json.encodeToString(IntentExtras.serializer(), IntentExtras()))))
        fun item(id: String, name: String, description: String, fields: List<ParameterField>) = CapabilityDefinition(
            id = "builtin.$id", name = name, kind = if(id in conditions) CapabilityKind.CONDITION else CapabilityKind.ACTION,
            category = when(id) { SIM -> "连接"; FOCUS -> "音频"; MEMORY -> "设备"; else -> "应用" },
            icon = "material:" + when(id) { SIM -> "SimCard"; FOCUS -> "VolumeUp"; MEMORY -> "Memory"; else -> "Apps" },
            description = description, keywords = listOf(name, "应用", "服务", "系统"), parameters = fields,
            script = ScriptNode(provider = id), outputs = output(id), createdAt = 0)
        listOf(
            item(SUSPEND, "挂起应用", "按所选应用所属用户挂起应用，以应弦作为独立来源；保留系统保护和每项结果。", listOf(packages, sets)),
            item(UNSUSPEND, "解除挂起应用", "尝试移除指定应用的可识别挂起来源，包括其他工具；保留系统、管理策略和隔离限制，返回仍未解除的来源。", listOf(packages, sets)),
            item(KILL, "杀进程", "按所选用户和完整进程名结束匹配进程。保留系统应用和共享 UID 进程；不强制停止应用，系统仍可能重新启动进程。", listOf(text("processes", "完整进程名（每行一个）", multiline = true))),
            item(START_SERVICE, "启动服务", "向所选服务组件所属用户提交 Intent；前台模式仍需目标服务及时进入前台。返回提交结果，不代表服务已就绪。", intent + choice("mode", "服务模式", "NORMAL", "FOREGROUND")),
            item(STOP_SERVICE, "停止服务", "停止指定组件的启动状态；不存在时不操作。仍被绑定的服务可能继续存活，不强制销毁。", listOf(components)),
            item(SIM, "开关 SIM 卡", "按真实卡槽或订阅身份启停 UICC 应用。卡槽从0开始；读取不明时报告不可用，不猜测订阅号。设置接受不代表无线电已完成切换。",
                listOf(choice("selector", "选择方式", "SLOT", "SUBSCRIPTION"), text("target", "卡槽 / 订阅 ID", "0"), choice("operation", "操作", "ENABLE", "DISABLE", "TOGGLE"))),
            item(FOCUS, "申请 / 释放音频焦点", "申请媒体音乐的持续音频焦点。默认在本次指令结束时释放；可按标识跨指令保留，同一标识重复申请不增加持有，首次来源指令负责该标识。直到显式释放、来源被禁用/删除/替换或永久失焦；不会自动重新申请。",
                listOf(choice("operation", "操作", "REQUEST", "RELEASE"), choice("lifetime", "持续方式", "EXECUTION", "PERSISTENT"), text("focusId", "焦点标识", "default"))),
            item(START_PROCESS, "启动应用进程", "请求启动应用默认进程，不打开界面。已运行时不操作；返回提交结果，不保证初始化完成或永久存活。", listOf(packages, sets)),
            item(START_ACTIVITY, "启动 Activity", "向所选组件所属用户提交 Intent；未指定用户时使用当前执行用户。自动保留 NEW_TASK，返回提交结果，解析或权限失败会报告错误。", intent),
            item(SERVICE_RUNNING, "服务正在运行", "按所选组件所属用户匹配真实服务与存活进程；普通、前台和绑定服务均计入，等待重启不计入。", listOf(components, combination)),
            item(WINDOW_FOCUS, "应用有窗口焦点", "匹配当前焦点显示屏上拥有输入焦点窗口的应用，按所选应用所属用户区分。无焦点与读取失败分别处理。", listOf(packages, sets, combination)),
            item(MEMORY, "可用内存", "比较系统当前可用内存，按字节保留精度；MiB为2²⁰字节，GiB为2³⁰字节。", listOf(choice("compare", "比较", "GE", "GT", "EQ", "NE", "LE", "LT"), text("value", "内存", "1024"), choice("unit", "单位", "MIB", "GIB"))),
            item(ACTIVITY_VISIBLE, "指定 Activity 在前台", "匹配当前焦点显示屏中可见且未结束的 Activity，包括分屏另一侧；按所选组件所属用户、包名和完整类名匹配。", listOf(components, combination)),
        )
    }
    fun output(id: String) = if(id in conditions) "条件匹配结果；无法确认真实状态时报告不可用，不参与取反。" else
        "结果包含 userId、status 和逐目标 items；NO_OP 未操作、SUBMITTED 系统已接受请求、COMPLETED 状态已确认；失败/拒绝/未知保留详情，不自动重试。"
    fun values(node: ScriptNode): Map<String, JsonElement> {
        val id = provider(node)
        val definition = definitions.single { it.script?.provider == id }
        return definition.parameters.associate { it.key to it.defaultValue } + node.configuration + node.component?.arguments.orEmpty() + node.boundParameters
    }
    fun extras(node: ScriptNode): IntentExtras {
        val value = values(node)["spec"] ?: return IntentExtras()
        return if(value == JsonNull || value is JsonPrimitive && value.content.isBlank()) IntentExtras()
        else if(value is JsonPrimitive && value.isString) Wire.json.decodeFromString(IntentExtras.serializer(), value.content)
        else Wire.json.decodeFromJsonElement(value)
    }
    fun withExtras(node: ScriptNode, value: IntentExtras): ScriptNode {
        val config = mapOf("spec" to JsonPrimitive(Wire.json.encodeToString(IntentExtras.serializer(), value)))
        return node.component?.let { node.copy(component = it.copy(arguments = it.arguments + config), boundParameters = node.boundParameters - "spec") }
            ?: node.copy(configuration = node.configuration + config, boundParameters = node.boundParameters - "spec")
    }
    fun component(value: String): ApplicationComponent {
        require(value.length <= ApplicationActions.MAX_PACKAGE_NAME_LENGTH + 2048 + 54) { "组件超过长度预算" }
        val at = value.indexOf('@')
        val name = if (at < 0) value else value.substring(0, at)
        val profile = if (at < 0) null else requireNotNull(ApplicationProfileKey.parse(value.substring(at + 1))) { "组件所属资料无效" }
        val parts = name.split('/')
        require(parts.size == 2 && ApplicationActions.validPackage(parts[0]) && ApplicationActions.validClass(parts[1])) { "组件需要有效的 包名/类名" }
        return ApplicationComponent(parts[0], ApplicationActions.componentClass(parts[0], parts[1]), profile)
    }
    fun lines(value: String, allowEmpty: Boolean = false): List<String> = value.lines().map(String::trim).filter(String::isNotBlank).also {
        require(it.size <= LIMIT && (allowEmpty || it.isNotEmpty())) { "需要 1 至 ${LIMIT} 个目标" }
    }.distinct()
    fun flags(value: String): Int {
        val n = if(value.startsWith("0x", true)) value.drop(2).toLongOrNull(16) else value.toLongOrNull()
        require(n != null && n in Int.MIN_VALUE.toLong()..0xffffffffL) { "Flags 需要32位整数" }
        return n.toInt()
    }
    fun memoryBytes(value: String, unit: String): BigDecimal {
        val n = try { BigDecimal(value) } catch(_: NumberFormatException) { throw IllegalArgumentException("内存需要有效数字") }
        require(n >= BigDecimal.ZERO && n.precision() <= 32 && n.scale() in -32..32) { "内存超出精度或范围" }
        val bytes = n.multiply(BigDecimal(if(unit == "MIB") 1048576 else if(unit == "GIB") 1073741824 else error("内存单位无效")))
        require(bytes <= BigDecimal(Long.MAX_VALUE)) { "内存超出范围" }; return bytes
    }
    private fun scalar(type: IntentExtraType, raw: Any?): Any {
        val value = when(raw) { is String -> raw; is Number, is Boolean -> raw.toString(); else -> error("Extra 需要标量") }
        require(value.length <= 16384) { "展开后的 Extra 值超出预算" }
        return when(type) {
            IntentExtraType.STRING -> value
            IntentExtraType.BOOLEAN -> value.toBooleanStrictOrNull() ?: error("Boolean 只能为 true / false")
            IntentExtraType.INT -> value.toIntOrNull() ?: error("Int 超出范围或格式无效")
            IntentExtraType.LONG -> value.toLongOrNull() ?: error("Long 超出范围或格式无效")
            IntentExtraType.FLOAT -> value.toFloatOrNull()?.takeIf { it.isFinite() } ?: error("Float 需要有限数字")
            IntentExtraType.DOUBLE -> value.toDoubleOrNull()?.takeIf { it.isFinite() } ?: error("Double 需要有限数字")
            else -> error("不是标量类型")
        }
    }
    fun extraValue(extra: IntentExtra, resolve: (String) -> Any? = { it }): Any {
        val value = resolve(extra.value)
        if(!extra.type.name.endsWith("_ARRAY")) return scalar(extra.type, value)
        val count = when(value) {
            is Collection<*> -> value.size; is Array<*> -> value.size
            is IntArray -> value.size; is LongArray -> value.size; is BooleanArray -> value.size
            is FloatArray -> value.size; is DoubleArray -> value.size
            is String -> { require(value.length <= 16384) { "展开后的数组文本超出预算" }; 0 }
            else -> 0
        }
        require(count <= 1024) { "Extra 数组最多1024项" }
        val items = when(value) {
            is List<*> -> value
            is Array<*> -> value.toList()
            is IntArray -> value.toList(); is LongArray -> value.toList(); is BooleanArray -> value.toList()
            is FloatArray -> value.toList(); is DoubleArray -> value.toList()
            is String -> (Wire.json.parseToJsonElement(value) as? JsonArray ?: error("数组使用 JSON 数组或列表引用")).map {
                require(it is JsonPrimitive && it != JsonNull) { "数组不能包含对象或 null" }
                if(extra.type == IntentExtraType.STRING_ARRAY) require(it.isString) { "String 数组需要文本条目" }
                it.content
            }
            else -> error("数组使用 JSON 数组或列表引用")
        }
        require(items.size <= 1024) { "Extra 数组最多1024项" }
        val type = IntentExtraType.valueOf(extra.type.name.removeSuffix("_ARRAY"))
        val parsed = items.map { scalar(type, it) }
        return when(extra.type) {
            IntentExtraType.STRING_ARRAY -> parsed.map { it as String }.toTypedArray()
            IntentExtraType.BOOLEAN_ARRAY -> parsed.map { it as Boolean }.toBooleanArray()
            IntentExtraType.INT_ARRAY -> parsed.map { it as Int }.toIntArray()
            IntentExtraType.LONG_ARRAY -> parsed.map { it as Long }.toLongArray()
            IntentExtraType.FLOAT_ARRAY -> parsed.map { it as Float }.toFloatArray()
            IntentExtraType.DOUBLE_ARRAY -> parsed.map { it as Double }.toDoubleArray()
            else -> error("不是数组类型")
        }
    }
    fun validateExtras(spec: IntentExtras, deferred: Boolean = false) {
        require(spec.extras.size <= 64 && spec.extras.map { it.id }.distinct().size == spec.extras.size) { "Extras 数量超限或标识重复" }
        require(spec.extras.all { it.id.matches(Regex("[a-zA-Z0-9_.-]{1,128}")) && it.editor.name.length <= 256 }) { "Extra 编辑身份无效" }
        require(spec.extras.sumOf { it.key.length + it.value.length } <= 16384) { "Extras 内容超出预算" }
        require(spec.extras.map { it.key }.distinct().size == spec.extras.size) { "Extra 键重复" }
        spec.extras.forEach {
            require(it.key.isNotBlank() && it.key.length <= 256) { "Extra 键不能为空或过长" }
            if(!deferred || !InputReferences.mayDeferValidation(it.value)) extraValue(it)
        }
    }
    fun parse(node: ScriptNode, deferred: Boolean = false, template: Boolean = false): SystemControlPlan {
        val id = provider(node); val definition = definitions.single { it.script?.provider == id }; val raw = values(node)
        require(raw.keys.all { key -> definition.parameters.any { it.key == key } }) { "未知应用与服务参数" }
        require(raw.values.sumOf { it.toString().length } <= 32768) { "配置超出预算" }
        val values = raw.filterKeys { it != "spec" }.mapValues { (key, value) ->
            require(value is JsonPrimitive && value.isString && value.content.length <= 16384) { "$key 需要有界文本" }; value.content
        }
        definition.parameters.filter { it.type == ParameterType.CHOICE }.forEach { require(values[it.key] in it.choices) { "${it.label}无效" } }
        fun dynamic(v: String) = deferred && InputReferences.mayDeferValidation(v)
        fun targets(key: String, check: (String) -> Unit) {
            val v = values.getValue(key); if(template && v.isBlank() || dynamic(v)) return
            lines(v).forEach { if(!dynamic(it)) check(it) }
        }
        when(id) {
            in packageActions, WINDOW_FOCUS -> {
                val sets = ApplicationActions.setIds(values.getValue("applicationSetIds"), deferred)
                val packages = values.getValue("packages")
                if(packages.isNotBlank()) targets("packages") { require(ApplicationReference.validApplication(it)) { "应用包名无效" } }
                require(template || packages.isNotBlank() || sets.isNotEmpty()) { "请选择应用或应用集" }
            }
            STOP_SERVICE, SERVICE_RUNNING, ACTIVITY_VISIBLE -> targets("components") { component(it) }
            KILL -> targets("processes") { require(ApplicationReference.process(it) != null) { "进程名无效" } }
            MEMORY -> if(!dynamic(values.getValue("value"))) memoryBytes(values.getValue("value"), values.getValue("unit"))
            SIM -> if(!dynamic(values.getValue("target"))) require(values.getValue("target").toIntOrNull()?.let { it >= 0 } == true) { "卡槽 / 订阅 ID 需要非负整数" }
            FOCUS -> require(values.getValue("focusId").isNotBlank() && values.getValue("focusId").length <= 256) { "焦点标识需要1至256字" }
            in intentActions -> {
                val c = values.getValue("component")
                if(c.isNotBlank() && !dynamic(c)) component(c)
                if(!template) require(c.isNotBlank() || id == START_ACTIVITY && values.getValue("action").isNotBlank()) { "请选择组件或填写 Action；启动服务必须指定组件" }
                if(!dynamic(values.getValue("flags"))) flags(values.getValue("flags"))
                if(!dynamic(values.getValue("categories"))) require(lines(values.getValue("categories"), true).size <= 32)
                validateExtras(extras(node), deferred)
            }
        }
        return SystemControlPlan(id, node.id, values, if(id in intentActions) extras(node) else null)
    }
    fun resolve(node: ScriptNode, source: InputReferences.Source): SystemControlPlan {
        val id = provider(node); val fields = definitions.single { it.script?.provider == id }.parameters.associateBy { it.key }
        fun resolved(text: String) = InputReferences.resolve(text, source).value
        fun text(value: Any?): String = when(value) { is String -> value; is Number, is Boolean -> value.toString(); else -> error("引用需要文本或标量") }
        val raw = values(node).mapValues { (key, value) ->
            if(key == "spec" || fields.getValue(key).type != ParameterType.TEXT) value
            else {
                val r = resolved((value as JsonPrimitive).content)
                JsonPrimitive(if(key in setOf("packages", "applicationSetIds", "components", "processes", "categories") && r is List<*>) {
                    require(r.size <= LIMIT); r.joinToString("\n") { require(it is String); it }
                } else text(r))
            }
        }
        val resolvedNode = node.copy(provider = id, component = null, configuration = raw, boundParameters = emptyMap())
        val plan = parse(resolvedNode, deferred = true)
        if(id !in intentActions) return parse(resolvedNode)
        val spec = extras(resolvedNode)
        val entries = spec.extras.map { extra -> text(resolved(extra.key)) to extraValue(extra, ::resolved) }
        require(entries.map { it.first }.distinct().size == entries.size && entries.all { it.first.isNotBlank() && it.first.length <= 256 }) { "展开后的 Extra 键重复或无效" }
        // Bound the entire expanded parcel, including referenced lists, before any platform call.
        fun cost(value: Any): Long = when(value) {
            is String -> value.length.toLong() * 2
            is Array<*> -> value.sumOf { (it as String).length.toLong() * 2 }
            is IntArray -> value.size.toLong() * 4; is LongArray -> value.size.toLong() * 8
            is FloatArray -> value.size.toLong() * 4; is DoubleArray -> value.size.toLong() * 8
            is BooleanArray -> value.size.toLong() * 4
            else -> 8L
        }
        require(entries.sumOf { it.first.length.toLong() * 2 + cost(it.second) } <= 65536) { "展开后的 Extras 总量超出预算" }
        val v = plan.values
        // Resolved values are not recursively interpreted as references.
        require(v.getValue("component").isNotBlank() || id == START_ACTIVITY && v.getValue("action").isNotBlank())
        val target = v.getValue("component").takeIf(String::isNotBlank)?.let(::component)
        val categories = lines(v.getValue("categories"), true); require(categories.size <= 32)
        return plan.copy(content = ApplicationIntent(target, v.getValue("action"), v.getValue("data"), v.getValue("mime"), categories, flags(v.getValue("flags")), entries.toMap()))
    }
    fun packages(plan: SystemControlPlan): List<String> =
        (plan.content as? ResolvedApplicationPackages)?.packages ?: lines(plan.text("packages"))
    fun label(key: String, value: String): String = when(value) {
        "REQUEST" -> "申请"; "RELEASE" -> "释放"; "EXECUTION" -> "本次指令结束"; "PERSISTENT" -> "直到显式释放"
        "FOREGROUND" -> "前台服务"; "NORMAL" -> "普通服务"; "SLOT" -> "卡槽"; "SUBSCRIPTION" -> "订阅 ID"
        "MIB" -> "MiB"; "GIB" -> "GiB"; "ANY" -> "任一满足"; "ALL" -> "全部满足"
        else -> SystemControls.label(key, value)
    }
}
