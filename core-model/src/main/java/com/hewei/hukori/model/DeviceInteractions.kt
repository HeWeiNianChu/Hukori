package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

/** Ordinary calls only: these capabilities do not install hooks or background state scans. */
object DeviceInteractions {
    const val MIN_RUNTIME_VERSION = 48
    const val OPEN = "system.link.open"
    const val WRITE = "system.clipboard.write"
    const val READ = "system.clipboard.read"
    const val KEY = "system.key.send"
    const val VIBRATE = "system.vibrate"
    const val SPEAK = "system.speech.speak"
    const val MEDIA = "system.media.control"
    const val CLIP_STATE = "system.clipboard.state.match"
    const val CLIP_TYPE = "system.clipboard.type.match"
    const val CLIP_TEXT = "system.clipboard.text.match"
    const val MAX_IMAGE_BYTES = 98304
    const val MAX_IMAGE_TEXT = 131136
    const val MAX_CLIP_TEXT = 65536
    val actions = setOf(OPEN, WRITE, READ, KEY, VIBRATE, SPEAK, MEDIA)
    val conditions = setOf(CLIP_STATE, CLIP_TYPE, CLIP_TEXT)
    val providers = actions + conditions
    val clipboard = setOf(WRITE, READ) + conditions
    val pages = setOf(OPEN, WRITE, SPEAK, CLIP_TEXT)
    val keyCodes = linkedMapOf("BACK" to 4, "HOME" to 3, "RECENTS" to 187,
        "VOLUME_UP" to 24, "VOLUME_DOWN" to 25, "VOLUME_MUTE" to 164,
        "DPAD_UP" to 19, "DPAD_DOWN" to 20, "DPAD_LEFT" to 21, "DPAD_RIGHT" to 22,
        "DPAD_CENTER" to 23, "ENTER" to 66)
    val streams = listOf("MUSIC", "NOTIFICATION", "ALARM", "RING", "VOICE_CALL", "SYSTEM")
    val definitions: List<CapabilityDefinition> by lazy {
        fun text(key: String, label: String, value: String = "", multiline: Boolean = false) =
            ParameterField(key, label, defaultValue = JsonPrimitive(value), multiline = multiline)
        fun choice(key: String, label: String, values: List<String>) =
            ParameterField(key, label, ParameterType.CHOICE, defaultValue = JsonPrimitive(values.first()), choices = values)
        fun item(id: String, name: String, category: String, description: String, vararg fields: ParameterField) = CapabilityDefinition(
            id = "builtin.$id", name = name, kind = if (id in conditions) CapabilityKind.CONDITION else CapabilityKind.ACTION,
            category = category, description = description, keywords = listOf(name, category, "系统") + when(id) {
                OPEN -> listOf("URL", "Intent", "深链", "网页", "地图", "支付", "聊天")
                SPEAK -> listOf("TTS", "语音", "媒体", "通知", "闹钟", "朗读")
                MEDIA -> listOf("播放", "暂停", "上一首", "下一首", "音乐")
                else -> emptyList()
            }, icon = "material:" + when(id) { OPEN -> "OpenInNew"; KEY -> "Keyboard"; VIBRATE -> "Vibration";
                SPEAK -> "RecordVoiceOver"; MEDIA -> "MusicNote"; else -> "ContentPaste" },
            parameters = fields.toList(), script = ScriptNode(provider = id, timeoutMs = if(id == SPEAK) 300000 else 30000),
            outputs = output(id), createdAt = 0)
        listOf(
            item(OPEN, "打开链接", "应用", "打开网页、深链、Intent 或 android-app 地址；交给当前用户的系统处理，不代表目标业务已完成。", text("uri", "链接 / Intent 地址", multiline = true)),
            item(WRITE, "写入剪贴板", "剪贴板", "写入文字或本地图片。图片可选择文件，也可填写路径、content URI 或前序图片引用；不下载网络图片。",
                choice("type", "内容类型", listOf("TEXT", "IMAGE")), text("text", "文字", multiline = true), text("image", "图片路径 / URI / 引用"), text("label", "标签", "应弦"),
                choice("recordHistory", "记录到全局剪贴板", listOf("FOLLOW_SETTING", "RECORD", "SKIP"))),
            item(READ, "读取剪贴板", "剪贴板", "返回当前剪贴板的文字、图片 URI、MIME 类型和条目。空剪贴板返回明确的空结果；无法读取时报告错误。"),
            item(KEY, "模拟系统按键", "输入", "发送系统按键，支持单击、双击和长按；取消时释放本次按下的键。",
                choice("key", "按键", keyCodes.keys.toList() + "CUSTOM"), text("keyCode", "Android KeyCode", "4"),
                choice("press", "按法", listOf("SINGLE", "DOUBLE", "LONG")), text("holdMs", "长按时长（毫秒）", "800"), text("gapMs", "双击间隔（毫秒）", "100")),
            item(VIBRATE, "振动", "设备", "执行有限振动，不主动亮屏；实际效果由设备和系统策略决定。波形从等待开始，交替填写等待、振动时长。",
                choice("mode", "方式", listOf("ONCE", "WAVEFORM")), text("durationMs", "时长（毫秒）", "200"), text("pattern", "波形（毫秒，逗号分隔）", "0,200,100,200")),
            item(SPEAK, "朗读文字", "音频", "使用系统默认语音引擎排队朗读，等待本段完成。音频类型遵循系统路由、音量、静音及勿扰策略。",
                text("text", "朗读内容", multiline = true), choice("stream", "音频类型", streams), text("language", "语言标签（留空使用引擎默认）"),
                text("rate", "语速（0.1–4）", "1"), text("pitch", "音调（0.1–4）", "1"), text("volume", "本段音量（0–100%）", "100")),
            item(MEDIA, "控制媒体播放", "音频", "控制当前系统媒体或指定应用的现有会话。指定应用没有会话或不支持操作时报告错误，不切换到其他播放器。",
                choice("operation", "操作", listOf("PLAY", "PAUSE", "PREVIOUS", "NEXT")), choice("target", "目标", listOf("CURRENT", "APP")), text("packageName", "应用包名")),
            item(CLIP_STATE, "剪贴板内容状态", "剪贴板", "无条目或只有空文字算空；无法读取不算空。", choice("state", "状态", listOf("HAS_CONTENT", "EMPTY"))),
            item(CLIP_TYPE, "剪贴板内容类型", "剪贴板", "按实际条目判断文字、图片、URI 或 Intent；混合剪贴板可以匹配多种类型。", choice("type", "包含类型", listOf("TEXT", "IMAGE", "URI", "INTENT"))),
            item(CLIP_TEXT, "剪贴板文字匹配", "剪贴板", "只匹配实际文字，不将图片 URI 转成文字。每行一条，留空不限制文字内容；没有文字时不匹配。",
                text("text", "匹配文字（每行一条）", multiline = true), choice("textMode", "匹配方式", listOf("CONTAINS", "EXACT", "REGEX_CONTAINS", "REGEX_FULL")),
                choice("textCombination", "多项匹配", listOf("ANY", "ALL")))
        )
    }
    fun output(id: String): String = when(id) {
        READ -> "result：Map，empty、text（String?）、imageUris、mimeTypes、items（text / uri / intent / mimeTypes）；读取失败不返回旧值。"
        SPEAK -> "result：Map，status=COMPLETED、utteranceId、stream；由语音完成回调确认。"
        in conditions -> "result：Boolean；不可读取时报错，不当作 false。"
        else -> "result：Map，status=SUBMITTED；提交成功不等于目标业务或物理效果已完成。"
    }
    fun parse(node: ScriptNode, deferred: Boolean = false, template: Boolean = false, content: Any? = null): SystemControlPlan {
        val definition = definitions.first { it.script!!.provider == node.provider }
        val raw = definition.parameters.associate { it.key to it.defaultValue } + node.configuration + node.boundParameters
        require(raw.keys.all { key -> definition.parameters.any { it.key == key } }) { "未知设备交互参数" }
        val values = raw.mapValues { (key, value) ->
            require(value is JsonPrimitive && value.isString && value.content.length <= if(key == "image") MAX_IMAGE_TEXT else MAX_CLIP_TEXT) { "$key 内容类型或长度无效" }
            value.content
        }
        definition.parameters.filter { it.type == ParameterType.CHOICE }.forEach { require(values[it.key] in it.choices) { "${it.label}无效" } }
        fun dynamic(key: String) = deferred && InputReferences.mayDeferValidation(values[key].orEmpty())
        fun number(key: String, min: Double, max: Double, integer: Boolean = false) {
            if(dynamic(key)) return
            val v = values.getValue(key); val n = v.toDoubleOrNull()
            require(n != null && n.isFinite() && n in min..max && (!integer || v.toLongOrNull() != null)) { "$key 必须在 $min 至 $max 之间${if(integer) "，且为整数" else ""}" }
        }
        fun required(key: String) { if(!template && content == null) require(!values[key].isNullOrBlank()) { "请填写${definition.parameters.first { it.key == key }.label}" } }
        when(node.provider) {
            OPEN -> { required("uri"); if(!template && !dynamic("uri")) require(values.getValue("uri").matches(Regex("[A-Za-z][A-Za-z0-9+.-]*:[\\s\\S]+"))) { "链接需要包含协议，如 https: 或 intent:" } }
            WRITE -> if(values["type"] == "IMAGE") { required("image"); if(!template && !dynamic("image") && content == null) validateImage(values.getValue("image")) }
            KEY -> { if(values["key"] == "CUSTOM") number("keyCode", 1.0, 65535.0, true); if(values["press"] == "LONG") number("holdMs", 500.0, 10000.0, true); if(values["press"] == "DOUBLE") number("gapMs", 1.0, 1000.0, true) }
            VIBRATE -> if(values["mode"] == "ONCE") number("durationMs", 1.0, 60000.0, true) else if(!dynamic("pattern")) waveform(values.getValue("pattern"))
            SPEAK -> { required("text"); require(values.getValue("text").length <= 4000) { "每段朗读最多 4000 个字符" }; number("rate", .1, 4.0); number("pitch", .1, 4.0); number("volume", 0.0, 100.0)
                if(!dynamic("language")) require(values.getValue("language").isEmpty() || values.getValue("language").matches(Regex("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*"))) { "语言请使用 zh-CN、en-US 等标签" } }
            MEDIA -> if(values["target"] == "APP") { required("packageName"); if(!template && !dynamic("packageName")) require(ApplicationReference.validApplication(values.getValue("packageName"))) { "应用包名无效" } }
            CLIP_TEXT -> { val patterns = values.getValue("text").lines().filter(String::isNotBlank); require(patterns.size <= 128) { "最多 128 条匹配内容" }
                if(values.getValue("textMode").startsWith("REGEX")) patterns.filterNot { deferred && InputReferences.mayDeferValidation(it) }.forEach { Regex(it) } }
        }
        return SystemControlPlan(node.provider, node.id, values, content)
    }
    /** Hidden branch values remain in the draft but are not evaluated at execution. */
    fun activeField(provider: String, key: String, values: Map<String, JsonElement>): Boolean {
        fun value(name: String) = (values[name] as? JsonPrimitive)?.content
        return when(provider) {
            WRITE -> when(key) { "image" -> value("type") == "IMAGE"; "text" -> value("type") == "TEXT"; else -> true }
            KEY -> when(key) { "keyCode" -> value("key") == "CUSTOM"; "holdMs" -> value("press") == "LONG"; "gapMs" -> value("press") == "DOUBLE"; else -> true }
            VIBRATE -> when(key) { "pattern" -> value("mode") == "WAVEFORM"; "durationMs" -> value("mode") == "ONCE"; else -> true }
            MEDIA -> key != "packageName" || value("target") == "APP"
            else -> true
        }
    }
    fun validateImage(raw: String) {
        require(raw.startsWith("/") || raw.startsWith("file://") || raw.startsWith("content://") || raw.startsWith("data:image/")) { "图片需要本地路径、content URI 或图片引用" }
    }
    fun imageReference(value: Any?): String = when(value) {
        is String -> value
        is Map<*, *> -> (value["uri"] ?: value["imageUri"] ?: value["path"] ?: (value["imageUris"] as? List<*>)?.singleOrNull()) as? String ?: error("图片结果需要一个 uri / path")
        else -> error("图片引用需要路径、URI 或图片结果")
    }.also(::validateImage)
    fun waveform(raw: String): LongArray {
        val parts = raw.split(','); require(parts.size in 2..64) { "波形需要 2–64 个时长" }
        val values = parts.map { it.trim().toLongOrNull()?.takeIf { n -> n in 0..60000 } ?: error("波形时长应为 0–60000 毫秒") }
        require(values.sum() in 1..60000 && values.withIndex().any { it.index % 2 == 1 && it.value > 0 }) { "波形须有振动段，总时长最多 60 秒" }
        return values.toLongArray()
    }
    fun label(key: String, value: String): String = when(value) {
        "TEXT" -> "文字"; "IMAGE" -> "图片"; "URI" -> "URI"; "INTENT" -> "Intent"; "CUSTOM" -> "自定义 KeyCode"
        "BACK" -> "返回"; "HOME" -> "桌面"; "RECENTS" -> "最近任务"; "VOLUME_UP" -> "音量加"; "VOLUME_DOWN" -> "音量减"; "VOLUME_MUTE" -> "音量静音"
        "DPAD_UP" -> "方向上"; "DPAD_DOWN" -> "方向下"; "DPAD_LEFT" -> "方向左"; "DPAD_RIGHT" -> "方向右"; "DPAD_CENTER" -> "方向确认"; "ENTER" -> "回车"
        "SINGLE" -> "单击"; "DOUBLE" -> "双击"; "LONG" -> "长按"; "ONCE" -> "单次"; "WAVEFORM" -> "波形"
        "CURRENT" -> "当前系统媒体"; "APP" -> "指定应用"; "PLAY" -> "播放"; "PAUSE" -> "暂停"; "PREVIOUS" -> "上一首"; "NEXT" -> "下一首"
        "FOLLOW_SETTING" -> "跟随全局设置"; "RECORD" -> "记录"; "SKIP" -> "不记录";
        "HAS_CONTENT" -> "有内容"; "EMPTY" -> "为空"; else -> SystemControls.label(key, value)
    }
}

@Serializable data class ClipboardItem(val text: String? = null, val uri: String? = null, val intent: String? = null, val mimeTypes: List<String> = emptyList()) {
    val hasContent get() = !text.isNullOrEmpty() || uri != null || intent != null
    val image get() = uri != null && mimeTypes.any { it.startsWith("image/") }
    fun asMap(): Map<String, Any?> = mapOf("text" to text, "uri" to uri, "intent" to intent, "mimeTypes" to mimeTypes)
}
@Serializable data class ClipboardSnapshot(val items: List<ClipboardItem> = emptyList(), val mimeTypes: List<String> = emptyList()) {
    val empty get() = items.none { it.hasContent }
    val texts get() = items.mapNotNull { it.text }
    fun asMap(): Map<String, Any?> = mapOf("empty" to empty, "text" to texts.takeIf { it.isNotEmpty() }?.joinToString("\n"),
        "imageUris" to items.filter { it.image }.mapNotNull { it.uri }, "mimeTypes" to mimeTypes, "items" to items.map { it.asMap() })
    fun matches(plan: SystemControlPlan): Boolean = when(plan.provider) {
        DeviceInteractions.CLIP_STATE -> empty == (plan.text("state") == "EMPTY")
        DeviceInteractions.CLIP_TYPE -> items.any { when(plan.text("type")) { "TEXT" -> it.text != null; "IMAGE" -> it.image; "URI" -> it.uri != null; "INTENT" -> it.intent != null; else -> false } }
        DeviceInteractions.CLIP_TEXT -> texts.isNotEmpty() && plan.matches("text", texts.joinToString("\n"))
        else -> error("不是剪贴板条件")
    }
}
