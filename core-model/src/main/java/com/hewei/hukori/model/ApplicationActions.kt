package com.hewei.hukori.model

import kotlinx.serialization.json.*
import java.math.BigDecimal

/** App/task mutations and one-shot delays. No Android-version whitelist. */
object ApplicationActions {
    const val MIN_RUNTIME_VERSION = 53
    const val FORCE_STOP = "system.app.force_stop"
    const val FINISH_ACTIVITY = "system.activity.finish"
    const val CLEAR_BACKGROUND = "system.app.background.clear"
    const val DELAY = "time.delay"
    const val PREVIOUS = "system.app.previous"
    const val NEXT = "system.app.next"
    const val CLEAR_DATA = "system.app.data.clear"
    const val CLEAR_CACHE = "system.app.cache.clear"
    val targeted = setOf(FORCE_STOP, CLEAR_DATA, CLEAR_CACHE)
    val switching = setOf(PREVIOUS, NEXT)
    val providers = targeted + switching + setOf(FINISH_ACTIVITY, CLEAR_BACKGROUND, DELAY)
    val pages = setOf(CLEAR_BACKGROUND)
    const val MAX_PACKAGES = 256
    const val MAX_PACKAGE_NAME_LENGTH = ApplicationSetCapabilities.MAX_PACKAGE_NAME_LENGTH
    const val MAX_PACKAGE_INPUT_LENGTH = ApplicationSetCapabilities.MAX_PACKAGE_INPUT_LENGTH
    val units = linkedMapOf("MS" to "毫秒", "SECONDS" to "秒", "MINUTES" to "分钟", "HOURS" to "小时")
    private val classPattern = Regex("[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*)*")

    val definitions: List<CapabilityDefinition> by lazy {
        fun text(key: String, label: String, value: String = "", multiline: Boolean = false) =
            ParameterField(key, label, defaultValue = JsonPrimitive(value), multiline = multiline)
        fun choice(key: String, label: String, vararg values: String) = ParameterField(key, label, ParameterType.CHOICE,
            defaultValue = JsonPrimitive(values.first()), choices = values.toList())
        fun item(id: String, name: String, icon: String, fields: List<ParameterField>, description: String, vararg keywords: String) =
            CapabilityDefinition(id = "builtin.$id", name = name, kind = CapabilityKind.ACTION,
                category = if(id == DELAY) "时间" else "应用", icon = "material:$icon", parameters = fields,
                script = ScriptNode(provider = id), description = description, keywords = listOf(name) + keywords,
                outputs = output(id), createdAt = 0)
        val packages = listOf(text("packages", "应用包名（每行一个）", multiline = true),
            text("applicationSetIds", "应用集 ID（每行一个）", multiline = true))
        listOf(
            item(FORCE_STOP, "强制停止应用", "StopCircle", packages,
                "按所选应用所属用户强制停止应用。未指定用户的包名按当前执行用户解析。不会自动重试；应用下次被明确启动后可重新运行。", "结束应用", "杀进程"),
            item(FINISH_ACTIVITY, "结束指定 Activity", "Close", listOf(text("packageName", "应用包名"), text("activityClass", "Activity 类名"),
                choice("selection", "结束范围", "FRONT", "ALL")),
                "默认结束最前或最近的一个匹配实例，可选全部匹配实例；不会用结束整个任务替代结束 Activity。", "关闭界面"),
            item(CLEAR_BACKGROUND, "清理后台应用", "CleaningServices", listOf(text("excludedPackages", "排除包名（每行一个）", multiline = true),
                text("excludedApplicationSetIds", "排除应用集 ID（每行一个）", multiline = true),
                choice("keepAudio", "保留正在播放音频的应用", "YES", "NO"), choice("keepCalls", "保留通话应用", "YES", "NO"),
                choice("keepForegroundServices", "保留前台服务应用", "YES", "NO")),
                "强制停止后台应用并移除其最近任务。始终保留可见前台、桌面、输入法、应弦及必要系统组件；保护状态无法确认时停止清理。", "清理最近任务"),
            item(DELAY, "延迟", "Schedule", listOf(text("duration", "时长", "1"), choice("unit", "单位", *units.keys.toTypedArray()),
                choice("mode", "等待方式", "NORMAL", "WAKEUP")).map { if(it.key == "unit") it.copy(defaultValue = JsonPrimitive("SECONDS")) else it },
                "等待指定时间后继续。普通等待不唤醒休眠设备；唤醒模式安排一次性闹钟。取消指令会取消等待，进程退出或重启后不恢复。", "延时", "等待", "休眠唤醒"),
            item(PREVIOUS, "切换上一个应用", "NavigateBefore", emptyList(),
                "按当前显示器的最近任务顺序切换。连续5秒内保持遍历顺序，到边界后循环；离开切换目标后重新建立顺序。"),
            item(NEXT, "切换下一个应用", "NavigateNext", emptyList(),
                "按当前显示器的最近任务顺序反向切换。连续5秒内保持遍历顺序，到边界后循环；没有其他应用时不操作。"),
            item(CLEAR_DATA, "清理应用数据", "DeleteForever", packages,
                "删除指定应用的数据，包括登录状态、设置和本地文件，并停止该应用。保存配置即确认此行为，执行时不再询问；等待系统清理回执。"),
            item(CLEAR_CACHE, "清理应用缓存", "DeleteSweep", packages,
                "仅请求删除指定应用的缓存，不清除登录和设置。等待系统清理回执；应用可以重新生成缓存。")
        )
    }
    fun output(provider: String) = when(provider) {
        DELAY -> "result：Map，status、mode、requestedMillis、elapsedMillis；计时包含系统调度迟到，不代表硬实时。"
        in switching -> "result：Map，status（SUBMITTED / NO_OP）、packageName、taskId、displayId、userId。SUBMITTED 表示系统接受切换请求。"
        else -> "result：Map，status、userId、items（逐目标状态、原因及任务结果）、count。部分失败使节点失败，详情保留已完成项；SUBMITTED 与 COMPLETED 分别表示系统调用返回和清理回执成功。"
    }
    fun parse(node: ScriptNode, deferred: Boolean = false, template: Boolean = false): SystemControlPlan {
        val definition = definitions.single { it.script?.provider == node.provider }
        val raw = definition.parameters.associate { it.key to it.defaultValue } + node.configuration + node.boundParameters
        require(raw.keys.all { key -> definition.parameters.any { it.key == key } }) { "未知应用动作参数" }
        val values = raw.mapValues { (key, value) ->
            require(value is JsonPrimitive && value.isString && value.content.length <= 32768) { "$key 需要有界文本" }
            value.content
        }
        definition.parameters.filter { it.type == ParameterType.CHOICE }.forEach { require(values[it.key] in it.choices) { "${it.label}无效" } }
        fun variable(value: String) = deferred && InputReferences.mayDeferValidation(value)
        when(node.provider) {
            in targeted -> {
                val fixedPackages=packages(values.getValue("packages"), deferred, allowEmpty = true)
                val setIds=setIds(values.getValue("applicationSetIds"), deferred)
                require(template || fixedPackages.isNotEmpty() || setIds.isNotEmpty() || variable(values.getValue("packages")) || variable(values.getValue("applicationSetIds"))) { "请选择应用或应用集" }
            }
            CLEAR_BACKGROUND -> {
                packages(values.getValue("excludedPackages"), deferred, allowEmpty = true)
                setIds(values.getValue("excludedApplicationSetIds"), deferred)
            }
            FINISH_ACTIVITY -> {
                val pkg = values.getValue("packageName"); val cls = values.getValue("activityClass")
                if(!template || pkg.isNotBlank()) require(variable(pkg) || ApplicationReference.validApplication(pkg)) { "请填写一个有效应用包名" }
                if(!template || cls.isNotBlank()) require(variable(cls) || validClass(cls)) { "请填写有效 Activity 类名（可用 .MainActivity）" }
            }
            DELAY -> if(!variable(values.getValue("duration"))) durationMillis(values.getValue("duration"), values.getValue("unit"))
        }
        return SystemControlPlan(node.provider, node.id, values)
    }
    fun validPackage(value: String): Boolean {
        val len = value.length
        if (len == 0 || len > MAX_PACKAGE_NAME_LENGTH) return false
        if (value == "android") return true
        var dots = 0
        var segmentStart = true
        for (index in 0 until len) {
            val ch = value[index]
            if (segmentStart) {
                if (ch !in 'a'..'z' && ch !in 'A'..'Z' && ch != '_') return false
                segmentStart = false
            } else if (ch == '.') {
                dots++
                segmentStart = true
            } else if (ch !in 'a'..'z' && ch !in 'A'..'Z' && ch !in '0'..'9' && ch != '_') {
                return false
            }
        }
        return dots > 0 && !segmentStart
    }
    fun validClass(value: String) = value.length <= 2048 && value.isNotBlank() && classPattern.matches(value.removePrefix("."))
    fun componentClass(pkg: String, value: String) = when {
        value.startsWith('.') -> pkg + value
        '.' !in value -> "$pkg.$value"
        else -> value
    }
    fun packages(value: String, deferred: Boolean = false, allowEmpty: Boolean = false): List<String> {
        require(value.length <= MAX_PACKAGE_INPUT_LENGTH) { "应用包名输入超过预算" }
        val rows = value.lines().map(String::trim).filter(String::isNotEmpty)
        require(rows.size <= MAX_PACKAGES) { "最多 $MAX_PACKAGES 个应用" }
        require(allowEmpty || rows.isNotEmpty()) { "请选择应用或填写包名" }
        rows.forEach { require(deferred && InputReferences.mayDeferValidation(it) || ApplicationReference.validApplication(it)) { "无效应用包名：$it" } }
        return rows.distinct()
    }
    fun setIds(value: String, deferred: Boolean = false): List<String> {
        val rows=value.lines().map(String::trim).filter(String::isNotEmpty)
        require(rows.size<=ApplicationSetCapabilities.MAX_ACTION_SET_IDS) { "最多选择 ${ApplicationSetCapabilities.MAX_ACTION_SET_IDS} 个应用集" }
        rows.forEach { require(deferred && InputReferences.mayDeferValidation(it) || ApplicationReference.set(it) != null) { "无效应用集 ID：$it" } }
        return rows.distinct()
    }
    fun durationMillis(value: String, unit: String): Long {
        val factor = when(unit) { "MS" -> 1; "SECONDS" -> 1000; "MINUTES" -> 60000; "HOURS" -> 3600000; else -> error("未知延迟单位") }
        val millis = try { BigDecimal(value).multiply(BigDecimal(factor)).longValueExact() }
        catch(_: NumberFormatException) { throw IllegalArgumentException("延迟需要有效数字") }
        catch(_: ArithmeticException) { throw IllegalArgumentException("延迟溢出或精度小于1毫秒") }
        require(millis in 0..Long.MAX_VALUE / 1_000_000) { "延迟不能为负数或超出计时范围" }
        return millis
    }
    fun resolve(node: ScriptNode, source: InputReferences.Source): SystemControlPlan {
        val raw = SystemControls.values(node)
        val fields = definitions.single { it.script?.provider == node.provider }.parameters.associateBy { it.key }
        val values = raw.mapValues { (key, value) ->
            if(fields.getValue(key).type != ParameterType.TEXT) value else {
                val resolved = InputReferences.resolve((value as JsonPrimitive).content, source).value
                val text = when {
                    resolved is String || resolved is Number -> resolved.toString()
                    key in setOf("packages", "excludedPackages", "applicationSetIds", "excludedApplicationSetIds") && resolved is List<*> -> {
                        require(resolved.size <= (if(key.endsWith("Ids")) ApplicationSetCapabilities.MAX_ACTION_SET_IDS else MAX_PACKAGES) && resolved.all { it is String }) { "应用选择需要文本列表" }
                        resolved.joinToString("\n")
                    }
                    else -> error("$key 的引用需要文本或数字")
                }
                JsonPrimitive(text)
            }
        }
        return parse(node.copy(configuration = values, boundParameters = emptyMap()))
    }
    fun label(key: String, value: String): String = when(key) {
        "unit" -> units[value] ?: value
        "mode" -> if(value == "NORMAL") "普通等待" else "休眠时唤醒"
        "selection" -> if(value == "FRONT") "最前 / 最近的一个实例" else "全部匹配实例"
        else -> if(value == "YES") "保留" else if(value == "NO") "不保留" else value
    }
}
