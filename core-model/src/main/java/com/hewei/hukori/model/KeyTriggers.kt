package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.util.UUID

@Serializable enum class KeyGesture { DOWN, UP, SINGLE, DOUBLE, LONG }
@Serializable enum class KeyChordMode { SIMULTANEOUS, HELD_PREFIX }
@Serializable enum class KeyConflict { COMPLEX_FIRST, INDEPENDENT }
@Serializable enum class KeyScreen { ANY, ON, UNLOCKED }
@Serializable enum class KeyWindowChange { CANCEL, REPLAY }
@Serializable enum class KeyDeviceMode { SAME_DEVICE, KEYBOARD_MOUSE }
@Serializable enum class KeyInputKind { KEY, MOUSE }

/** Android key codes and MotionEvent button bits; this model has no Android dependency. */
@Serializable data class KeyButton(val kind: KeyInputKind = KeyInputKind.KEY, val code: Int = 25) {
    val token: Int get() = if (kind == KeyInputKind.KEY) code else 0x10000 or code
}
@Serializable data class KeyMember(val id: String = UUID.randomUUID().toString(), val button: KeyButton = KeyButton(),
    val editor: EditorMetadata = EditorMetadata())
@Serializable data class KeyChord(val id: String = UUID.randomUUID().toString(), val mode: KeyChordMode = KeyChordMode.SIMULTANEOUS,
    val members: List<KeyMember> = listOf(KeyMember()), val editor: EditorMetadata = EditorMetadata())
@Serializable data class KeyTriggerConfiguration(
    val gesture: KeyGesture = KeyGesture.SINGLE,
    val steps: List<KeyChord> = listOf(KeyChord()),
    val conflict: KeyConflict = KeyConflict.COMPLEX_FIRST,
    val intercept: Boolean = false,
    val screen: KeyScreen = KeyScreen.ANY,
    val windowChange: KeyWindowChange = KeyWindowChange.CANCEL,
    val deviceMode: KeyDeviceMode = KeyDeviceMode.SAME_DEVICE,
    val keyboardDevice: String = "",
    val mouseDevice: String = "",
    val doubleMs: Long = 300,
    val longMs: Long = 500,
    val simultaneousMs: Long = 150,
    val sequenceMs: Long = 800,
    val prefixWaitMs: Long = 500,
    val invalidInputs:Map<String,String> = emptyMap(),
)

object KeyTriggers {
    const val MIN_RUNTIME_VERSION = 40
    const val SOURCE_ERROR = "keys"
    const val SINGLE = "system.key.gesture"
    const val CHORD = "system.key.chord"
    const val SEQUENCE = "system.key.sequence"
    val ids = setOf(SINGLE, CHORD, SEQUENCE)
    const val MAX_MEMBERS = 8
    const val MAX_STEPS = 16
    const val MAX_CAPTURE_MS = 15_000L
    val gestures = linkedMapOf(KeyGesture.DOWN to "按下", KeyGesture.UP to "松开", KeyGesture.SINGLE to "单击",
        KeyGesture.DOUBLE to "双击", KeyGesture.LONG to "长按")
    val modes = linkedMapOf(KeyChordMode.SIMULTANEOUS to "同时按下", KeyChordMode.HELD_PREFIX to "按住前键，再按最后一键")
    val conflicts = linkedMapOf(KeyConflict.COMPLEX_FIRST to "复杂手势优先", KeyConflict.INDEPENDENT to "独立触发")
    val screens = linkedMapOf(KeyScreen.ANY to "所有屏幕状态", KeyScreen.ON to "仅亮屏", KeyScreen.UNLOCKED to "仅亮屏且已解锁")
    val windows = linkedMapOf(KeyWindowChange.CANCEL to "取消待定输入", KeyWindowChange.REPLAY to "回放至新窗口（同一用户）")
    val devices = linkedMapOf(KeyDeviceMode.SAME_DEVICE to "同一键盘 / 手机内置按键", KeyDeviceMode.KEYBOARD_MOUSE to "关联键盘和鼠标")
    val mouseButtons = linkedMapOf(1 to "鼠标左键", 2 to "鼠标右键", 4 to "鼠标中键", 8 to "鼠标后退键", 16 to "鼠标前进键", 32 to "触笔主键", 64 to "触笔副键")
    private val keyNames = linkedMapOf(24 to "音量加", 25 to "音量减", 26 to "电源", 4 to "返回", 3 to "主页", 187 to "最近任务",
        27 to "相机", 79 to "耳机按键", 85 to "播放 / 暂停", 86 to "停止播放", 87 to "下一曲", 88 to "上一曲", 164 to "静音",
        66 to "Enter", 62 to "Space", 61 to "Tab", 67 to "Backspace", 112 to "Delete", 111 to "Escape",
        19 to "↑", 20 to "↓", 21 to "←", 22 to "→", 92 to "PageUp", 93 to "PageDown", 122 to "Home", 123 to "End",
        113 to "Ctrl 左", 114 to "Ctrl 右", 59 to "Shift 左", 60 to "Shift 右", 57 to "Alt 左", 58 to "Alt 右", 117 to "Meta 左", 118 to "Meta 右")
    data class Choice(val category: String, val button: KeyButton, val label: String)
    val choices: List<Choice> by lazy {
        keyNames.map { (code, label) -> Choice(if (code in setOf(24,25,26,4,3,187,27,79,85,86,87,88,164)) "手机 / 媒体" else "键盘", KeyButton(code = code), label) } +
            (29..54).map { Choice("字母", KeyButton(code = it), ('A' + it - 29).toString()) } +
            (7..16).map { Choice("数字", KeyButton(code = it), (it - 7).toString()) } +
            (131..142).map { Choice("功能键", KeyButton(code = it), "F${it - 130}") } +
            mouseButtons.map { (code, label) -> Choice("鼠标 / 触笔", KeyButton(KeyInputKind.MOUSE, code), label) }
    }
    fun label(button: KeyButton): String = if (button.kind == KeyInputKind.MOUSE) mouseButtons[button.code] ?: "按钮 ${button.code}"
        else keyNames[button.code] ?: when (button.code) { in 29..54 -> ('A' + button.code - 29).toString(); in 7..16 -> (button.code - 7).toString(); in 131..142 -> "F${button.code - 130}"; else -> "KeyCode ${button.code}" }
    fun title(provider: String): String = when (provider) { SINGLE -> "单键手势"; CHORD -> "组合按键"; SEQUENCE -> "顺序按键"; else -> "按键事件" }
    fun defaults(provider: String): KeyTriggerConfiguration {
        fun step(id: String, vararg codes: Int) = KeyChord(id = id, members = codes.map { KeyMember("button-$it", KeyButton(code = it)) })
        return KeyTriggerConfiguration(steps = when(provider) {
            CHORD -> listOf(step("chord",24,25))
            SEQUENCE -> listOf(step("first",24),step("second",25))
            else -> listOf(step("key",25))
        })
    }
    fun parse(spec: TriggerSpec): KeyTriggerConfiguration {
        if(spec.configuration.isEmpty())return defaults(spec.provider)
        val known=setOf("gesture","steps","conflict","intercept","screen","windowChange","deviceMode","keyboardDevice","mouseDevice","doubleMs","longMs","simultaneousMs","sequenceMs","prefixWaitMs","invalidInputs")
        require(spec.configuration.keys.all{it in known}) {"未知按键触发器参数"}
        return Wire.json.decodeFromJsonElement(KeyTriggerConfiguration.serializer(),JsonObject(spec.configuration))
    }
    fun write(spec: TriggerSpec, value: KeyTriggerConfiguration): TriggerSpec = spec.copy(configuration = Wire.json.encodeToJsonElement(KeyTriggerConfiguration.serializer(), value).jsonObject)
    fun providerOf(trigger:TriggerInstance):String=trigger.spec.provider.takeIf{it in ids}
        ?: trigger.component?.id?.removePrefix("builtin.trigger.")?.let{"system.$it"}.orEmpty()
    fun effectiveSpec(trigger:TriggerInstance):TriggerSpec {
        val provider=providerOf(trigger)
        val body=trigger.spec.copy(provider=provider)
        val raw=trigger.component?.arguments?.get("keySpec") as? JsonPrimitive ?: return body
        return write(body,Wire.json.decodeFromString<KeyTriggerConfiguration>(raw.content))
    }
    fun write(trigger:TriggerInstance,value:KeyTriggerConfiguration):TriggerInstance =
        if(trigger.component==null)trigger.copy(spec=write(trigger.spec,value))
        else trigger.copy(component=trigger.component.copy(arguments=trigger.component.arguments+("keySpec" to JsonPrimitive(Wire.json.encodeToString(value)))))
    fun bind(spec:TriggerSpec,arguments:Map<String,JsonElement>):TriggerSpec {
        val raw=arguments["keySpec"] as? JsonPrimitive ?: return CapabilityRules.bind(spec,arguments)
        return write(spec,Wire.json.decodeFromString<KeyTriggerConfiguration>(raw.content)).also(::validate)
    }
    fun fingerprint(value: KeyTriggerConfiguration): String = Wire.json.encodeToString(value.copy(
        doubleMs=if(value.gesture==KeyGesture.DOUBLE)value.doubleMs else 300,
        longMs=if(value.gesture==KeyGesture.LONG)value.longMs else 500,
        simultaneousMs=if(value.steps.any{it.mode==KeyChordMode.SIMULTANEOUS && it.members.size>1})value.simultaneousMs else 150,
        sequenceMs=if(value.steps.size>1)value.sequenceMs else 800,
        prefixWaitMs=if(value.intercept && value.steps.any{it.mode==KeyChordMode.HELD_PREFIX && it.members.size>1})value.prefixWaitMs else 500,
        keyboardDevice=if(value.deviceMode==KeyDeviceMode.KEYBOARD_MOUSE)value.keyboardDevice else "",
        mouseDevice=if(value.deviceMode==KeyDeviceMode.KEYBOARD_MOUSE)value.mouseDevice else "",invalidInputs=emptyMap(),
        steps = value.steps.map { step ->
        step.copy(id = "", editor = EditorMetadata(), members = step.members.map { it.copy(id = "", editor = EditorMetadata()) })
    }))
    fun summary(spec: TriggerSpec): String = runCatching { val c = parse(spec)
        c.steps.joinToString(" → ") { chord -> chord.members.joinToString(" + ") { label(it.button) } } +
            if (spec.provider == SEQUENCE) " / 顺序单击" else " / ${gestures.getValue(c.gesture)}"
    }.getOrDefault("请完善按键配置")
    fun validate(spec: TriggerSpec, template: Boolean = false) {
        require(spec.provider in ids) { "未知按键触发器" }
        val c = parse(spec)
        validateStructure(c)
        fun time(label:String,value:Long,range:LongRange,active:Boolean) {if(active){
            require(label !in c.invalidInputs){"请检查时间输入：$label"}
            require(value in range){"$label 超出允许范围 ${range.first}–${range.last}"}
        }}
        time("双击间隔（毫秒）",c.doubleMs,100L..2000,c.gesture==KeyGesture.DOUBLE)
        time("长按时长（毫秒）",c.longMs,100L..10_000,c.gesture==KeyGesture.LONG)
        time("同时按键窗口（毫秒）",c.simultaneousMs,20L..2000,c.steps.any{it.mode==KeyChordMode.SIMULTANEOUS && it.members.size>1})
        time("步骤间隔（毫秒）",c.sequenceMs,100L..10_000,spec.provider==SEQUENCE)
        time("等待后键拦截时限（毫秒）",c.prefixWaitMs,100L..5000,c.intercept && c.steps.any{it.mode==KeyChordMode.HELD_PREFIX && it.members.size>1})
        when (spec.provider) {
            SINGLE -> require(c.steps.size == 1 && c.steps.single().members.size == 1) { "单键手势请选择一个按键" }
            CHORD -> require(c.steps.size == 1 && c.steps.single().members.size >= 2) { "组合按键至少需要两个按键" }
            SEQUENCE -> require(c.steps.size >= 2 && c.gesture == KeyGesture.SINGLE) { "顺序按键至少需要两个单击步骤" }
        }
        require(c.steps.all { it.members.isNotEmpty() }) { "请选择步骤中的按键" }
        val mixed = c.steps.flatMap{it.members}.map{it.button.kind}.distinct().size>1
        require(!mixed || c.deviceMode == KeyDeviceMode.KEYBOARD_MOUSE) { "键鼠组合请选择关联键盘和鼠标" }
    }
    fun validateStructure(c: KeyTriggerConfiguration) {
        fun identity(id: String) = id.matches(Regex("[A-Za-z0-9_.-]{1,128}"))
        require(c.steps.size in 0..MAX_STEPS && c.steps.all { identity(it.id) } && c.steps.map { it.id }.distinct().size == c.steps.size) { "按键步骤数量或标识不正确" }
        c.steps.forEach { step ->
            require(step.members.size <= MAX_MEMBERS && step.members.all { identity(it.id) } && step.members.map { it.id }.distinct().size == step.members.size) { "组合按键数量或标识不正确" }
            require(step.members.map { it.button }.distinct().size == step.members.size) { "同一组合不能重复添加相同按键" }
            step.members.forEach { member -> require(if (member.button.kind == KeyInputKind.KEY) member.button.code in 1..65535 else member.button.code in mouseButtons) { "按键代码不正确" } }
        }
        require(c.invalidInputs.size<=5 && c.invalidInputs.all{it.key.length<=64 && it.value.length<=256}) {"未完成的时间输入过长"}
        require(c.keyboardDevice.length <= 256 && c.mouseDevice.length <= 256) { "设备描述符过长" }
    }
    val definitions by lazy { ids.map { provider -> CapabilityDefinition(
        id = "builtin.trigger.${provider.removePrefix("system.")}", kind = CapabilityKind.TRIGGER, name = title(provider),
        description = when (provider) { SINGLE -> "手机按键、键盘或鼠标按钮的单击、双击、长按、按下和松开"; CHORD -> "同时按下多个键，或按住前键再按最后一键"; else -> "依次单击单键或组合按键时触发" },
        category = "按键事件", keywords = listOf("按键", "键盘", "鼠标", "组合键", "单击", "双击", "长按", "音量", "快捷键"),
        parameters=listOf(ParameterField("keySpec","按键配置",multiline=true,defaultValue=JsonPrimitive(Wire.json.encodeToString(defaults(provider))))),
        icon = "material:Keyboard", trigger = write(TriggerSpec(provider), defaults(provider)), script = null, createdAt = 0)
    } }
}
