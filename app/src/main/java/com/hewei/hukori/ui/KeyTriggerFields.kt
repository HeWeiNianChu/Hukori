package com.hewei.hukori.ui

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriDisclosureScene
import com.hewei.hukori.ui.design.HukoriReveal
import com.hewei.hukori.ui.design.HukoriFormSwap
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.RadioButtonPreference

@Composable internal fun <T:Enum<T>> KeyChoice(title:String,value:T,values:Map<T,String>,change:(T)->Unit) {
    CapabilityChoice(title,value.name,values.keys.map{it.name},valueLabel={name->values.entries.first{it.key.name==name}.value}) {name->change(values.keys.first{it.name==name})}
}

@Composable internal fun KeyTriggerFields(vm:HukoriViewModel,edit:NodeEditSession,trigger:TriggerInstance,change:(TriggerInstance)->Unit) {
    val provider=KeyTriggers.providerOf(trigger)
    val config=KeyTriggers.parse(KeyTriggers.effectiveSpec(trigger))
    fun update(value:KeyTriggerConfiguration) {if(!edit.closed)change(KeyTriggers.write(trigger,value))}
    @Composable fun time(title: String, value: Long, range: LongRange, set: (Long) -> KeyTriggerConfiguration) {
        val rawText = config.invalidInputs[title] ?: value.toString()
        val parsed = rawText.trim().toLongOrNull()
        val invalid = title in config.invalidInputs || parsed == null || parsed !in range
        EditorField(
            label = title,
            value = rawText,
            reference = false,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            imeAction = ImeAction.Next,
        ) { raw ->
            val n = raw.trim().toLongOrNull()
            update(
                if (n == null || n !in range) config.copy(invalidInputs = config.invalidInputs + (title to raw))
                else set(n).copy(invalidInputs = config.invalidInputs - title),
            )
        }
        HukoriReveal(invalid, scene = HukoriDisclosureScene.ValidationMessage) {
            HintText("范围 ${range.first}–${range.last} 毫秒，无效输入尚未应用", true)
        }
    }
    when (provider) {
        KeyTriggers.SINGLE -> KeyButtonField(config.steps.single().members.single().button) { button ->
            update(config.copy(steps = config.steps.map { step -> step.copy(members = step.members.map { it.copy(button = button) }) }))
        }
        KeyTriggers.CHORD -> {
            val chord = config.steps.firstOrNull() ?: KeyChord()
            KeyChordInlineEditor(
                title = "组合按键",
                members = chord.members,
                minRequired = 2,
                keyboardOnly = false,
                sequential = false,
                heldPrefix = chord.mode == KeyChordMode.HELD_PREFIX,
            ) { members ->
                update(config.copy(steps = listOf(chord.copy(members = members))))
            }
        }
        else -> {
            KeySequenceInlineEditor(steps = config.steps) { steps ->
                update(config.copy(steps = steps))
            }
        }
    }
    FormPreferences {
        if(provider!=KeyTriggers.SEQUENCE)KeyChoice("触发手势",config.gesture,KeyTriggers.gestures){update(config.copy(gesture=it))}
        if(provider==KeyTriggers.CHORD)KeyChoice("组合方式",config.steps.single().mode,KeyTriggers.modes) {mode->update(config.copy(steps=config.steps.map{it.copy(mode=mode)}))}
        KeyChoice("重叠手势",config.conflict,KeyTriggers.conflicts){update(config.copy(conflict=it))}
        FormSwitchPreference("拦截匹配输入",config.intercept,{update(config.copy(intercept=it))})
    }
    FormSection("时间与适用范围", initial = config.invalidInputs.isNotEmpty(), summary = if (config.invalidInputs.isNotEmpty()) "时间输入有误" else null) {
        FormFields {
            HukoriReveal(config.gesture==KeyGesture.DOUBLE,scene=HukoriDisclosureScene.DependentField) {
                time("双击间隔（毫秒）",config.doubleMs, 50L..5000L){config.copy(doubleMs=it)}
            }
            HukoriReveal(config.gesture==KeyGesture.LONG,scene=HukoriDisclosureScene.DependentField) {
                time("长按时长（毫秒）",config.longMs, 100L..10000L){config.copy(longMs=it)}
            }
            HukoriReveal(config.steps.any{it.mode==KeyChordMode.SIMULTANEOUS && it.members.size>1},scene=HukoriDisclosureScene.DependentField) {
                time("同时按键窗口（毫秒）",config.simultaneousMs, 20L..2000L){config.copy(simultaneousMs=it)}
            }
            if(provider==KeyTriggers.SEQUENCE)time("步骤间隔（毫秒）",config.sequenceMs, 50L..10000L){config.copy(sequenceMs=it)}
            HukoriReveal(config.intercept && config.steps.any{it.mode==KeyChordMode.HELD_PREFIX},scene=HukoriDisclosureScene.DependentField) {
                time("等待后键拦截时限（毫秒）",config.prefixWaitMs, 100L..10000L){config.copy(prefixWaitMs=it)}
            }
        }
        FormPreferences {
            KeyChoice("屏幕状态",config.screen,KeyTriggers.screens){update(config.copy(screen=it))}
            KeyChoice("窗口变化",config.windowChange,KeyTriggers.windows){update(config.copy(windowChange=it))}
            KeyChoice("输入设备",config.deviceMode,KeyTriggers.devices){update(config.copy(deviceMode=it))}
        }
        HukoriReveal(config.deviceMode==KeyDeviceMode.KEYBOARD_MOUSE,scene=HukoriDisclosureScene.DependentField) { FormFields {
            EditorField("键盘设备描述符（留空自动关联）",config.keyboardDevice,reference=false){update(config.copy(keyboardDevice=it))}
            EditorField("鼠标设备描述符（留空自动关联）",config.mouseDevice,reference=false){update(config.copy(mouseDevice=it))}
        } }
    }
    HintText("单击在完整松开后识别，双击在第二次松开后识别，长按只触发一次。复杂手势优先会等待可能的双击、组合或顺序输入；独立触发互不影响。\n\n默认保留原按键行为。拦截以本触发器匹配为准，不等待后续条件或动作结果。未命中或超过拦截时限会恢复输入；拖动会取消待定点击。息屏和锁屏时仍需系统实际送达该输入。\n\nAndroid 8 / 10 会把 Meta + Backspace 转为“返回”、Meta + Enter 转为“主页”；这些组合请按系统转换后的键码配置。")
}

@Composable internal fun KeyButtonField(button:KeyButton,keyboardOnly:Boolean=false,change:(KeyButton)->Unit) {
    var picker by rememberSaveable {mutableStateOf(false)}
    FormPreferences {
        PreferenceSurface {ArrowPreference(title="按键",summary=KeyTriggers.label(button),onClick={picker=true})}
    }
    KeyButtonPicker(picker,button,{picker=false},keyboardOnly) {change(it);picker=false}
}

@Composable internal fun KeyButtonPicker(
    show: Boolean,
    selected: KeyButton,
    dismiss: () -> Unit,
    keyboardOnly: Boolean,
    disabledTokens: Set<Int> = emptySet(),
    change: (KeyButton) -> Unit,
) {
    var alive by remember {mutableStateOf(true)}
    DisposableEffect(Unit){onDispose{alive=false}}
    val active by rememberUpdatedState(show && LocalEntryActive.current && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
    val action = com.hewei.hukori.ui.design.rememberPopupAction(show && active)
    val currentAction by rememberUpdatedState(action)
    fun acceptsInput() = alive && active && currentAction === action
    fun choose(button:KeyButton){if(acceptsInput() && button.token !in disabledTokens && (!keyboardOnly || button.kind == KeyInputKind.KEY))action.execute { change(button) }}
    fun cancel(){if(acceptsInput())action.execute(dismiss)}
    var query by rememberSaveable(show) {mutableStateOf("")}
    var category by rememberSaveable(show) {mutableStateOf("全部")}
    var expanded by remember {mutableStateOf(false)}
    var pickerMode by rememberSaveable(show) {mutableStateOf("LIST")}
    var code by rememberSaveable(show) {mutableStateOf(selected.code.toString())}
    var captureError by remember(show, pickerMode) { mutableStateOf("") }
    val captureFocus = remember { FocusRequester() }
    LaunchedEffect(show, pickerMode) {
        if (show && pickerMode == "CAPTURE") {
            runCatching { captureFocus.requestFocus() }
        }
    }
    val choices=remember(keyboardOnly) { KeyTriggers.choices.filter { !keyboardOnly || it.button.kind == KeyInputKind.KEY } }
    val matches=remember(query,category,choices) {
        val q = query.trim()
        choices.filter { choice ->
            (q.isNotEmpty() || category == "全部" || choice.category == category) &&
                (q.isEmpty() || choice.label.contains(q, true) || choice.button.code.toString() == q || keyMatchesChineseAlias(choice.label, choice.button.code, q))
        }
    }
    FormDialog(show=show,title="选择按键",scrollHeader=true,onDismissRequest=::cancel) {
        val actions:@Composable ()->Unit={Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            TextButton("取消",::cancel,Modifier.weight(1f).testTag("key_picker_cancel"))
            if(pickerMode == "MANUAL") {
                val parsed = code.trim().toIntOrNull()
                val valid = parsed != null && parsed in 1..65535 && KeyButton(code = parsed).token !in disabledTokens
                TextButton("确定",{parsed?.let{choose(KeyButton(code=it))}},Modifier.weight(1f).testTag("key_picker_confirm"),enabled=valid,colors=ButtonDefaults.textButtonColorsPrimary())
            }
        }}
        HukoriFormSwap(pickerMode) { mode ->
            when (mode) {
                "CAPTURE" -> FormDialogBody(actions = actions) {
                    FormBlocks {
                        FormPreferences {
                            CapabilityChoice("选择方式", pickerMode, listOf("LIST", "CAPTURE", "MANUAL"), {
                                when (it) { "CAPTURE" -> "按下实体键捕获"; "MANUAL" -> "手动输入 KeyCode"; else -> "列表选择" }
                            }) { pickerMode = it }
                        }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .focusRequester(captureFocus)
                                .focusable()
                                .onPreviewKeyEvent { event ->
                                    if (event.type == KeyEventType.KeyDown) {
                                        val nativeCode = event.nativeKeyEvent.keyCode
                                        if (nativeCode in 1..65535) {
                                            val candidate = KeyButton(code = nativeCode)
                                            if (candidate.token in disabledTokens) {
                                                captureError = "「${KeyTriggers.label(candidate)}」已在当前组合中，请按其他按键"
                                            } else {
                                                choose(candidate)
                                            }
                                            true
                                        } else false
                                    } else false
                                },
                        ) {
                            HintText("请直接按下目标实体按键或外接键盘按键，系统将自动捕获并选中。")
                        }
                        HukoriReveal(captureError.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage) {
                            HintText(captureError, true)
                        }
                    }
                }
                "MANUAL" -> FormDialogBody(actions = actions) {
                    FormBlocks {
                        FormPreferences {
                            CapabilityChoice("选择方式", pickerMode, listOf("LIST", "CAPTURE", "MANUAL"), {
                                when (it) { "CAPTURE" -> "按下实体键捕获"; "MANUAL" -> "手动输入 KeyCode"; else -> "列表选择" }
                            }) { pickerMode = it }
                        }
                        FormFields {
                            EditorField(
                                label = "KeyCode（1–65535）",
                                value = code,
                                reference = false,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                imeAction = ImeAction.Done,
                            ) { code = it }
                        }
                        val parsed = code.trim().toIntOrNull()
                        val previewText = when {
                            parsed == null || parsed !in 1..65535 -> "请输入 1–65535 范围内的整数键码"
                            KeyButton(code = parsed).token in disabledTokens -> "「${KeyTriggers.label(KeyButton(code = parsed))}」已在当前组合中"
                            else -> "键码预览：${KeyTriggers.label(KeyButton(code = parsed))}（$parsed）"
                        }
                        HintText(previewText, error = parsed == null || parsed !in 1..65535 || KeyButton(code = parsed).token in disabledTokens)
                    }
                }
                else -> FormDialogCandidateBody(actions = actions, heading = {
                    FormBlocks {
                        FormPreferences {
                            CapabilityChoice("选择方式", pickerMode, listOf("LIST", "CAPTURE", "MANUAL"), {
                                when (it) { "CAPTURE" -> "按下实体键捕获"; "MANUAL" -> "手动输入 KeyCode"; else -> "列表选择" }
                            }) { pickerMode = it }
                            CapabilityChoice("分类", category, listOf("全部") + choices.map { it.category }.distinct()) { category = it }
                        }
                        AppSearchBar(query, { query = it }, expanded, { expanded = it }, "搜索按键名称、别名或代码", {}, { query = ""; expanded = false })
                    }
                }) {
                    if (matches.isEmpty()) {
                        Box(Modifier.fillMaxWidth().padding(vertical = 24.dp)) {
                            HintText("没有匹配的按键，可尝试中文别名（如 音量+、电源、返回）或切换为实体键捕获。")
                        }
                    } else {
                        LazyColumn(Modifier.fillMaxWidth().testTag("key_button_choices")) {
                            items(matches, key = { it.button.token }) { choice ->
                                val taken = choice.button.token in disabledTokens
                                val isCurrent = choice.button == selected
                                PreferenceSurface {
                                    RadioButtonPreference(
                                        title = choice.label,
                                        summary = when {
                                            taken -> "已在当前组合中"
                                            isCurrent -> "当前已选"
                                            else -> "KeyCode ${choice.button.code}"
                                        },
                                        selected = isCurrent,
                                        enabled = !taken,
                                        onClick = { choose(choice.button) },
                                        modifier = Modifier.testTag("key_choice_${choice.button.token}"),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private val KeyChineseAliases = mapOf(
    "音量+" to listOf("volume up", "音量+", "音量加", "24"),
    "音量加" to listOf("volume up", "音量+", "24"),
    "音量-" to listOf("volume down", "音量-", "音量减", "25"),
    "音量减" to listOf("volume down", "音量-", "25"),
    "静音" to listOf("mute", "静音", "164"),
    "电源" to listOf("power", "电源", "26"),
    "返回" to listOf("back", "返回", "4"),
    "主页" to listOf("home", "主页", "3"),
    "菜单" to listOf("menu", "菜单", "82"),
    "拍照" to listOf("camera", "拍照", "27"),
    "回车" to listOf("enter", "回车", "66"),
    "空格" to listOf("space", "空格", "62"),
    "退格" to listOf("del", "backspace", "退格", "67"),
    "删除" to listOf("del", "delete", "删除", "67", "112"),
    "播放" to listOf("play", "media", "播放"),
    "暂停" to listOf("pause", "media", "暂停"),
    "下一曲" to listOf("next", "下一"),
    "上一曲" to listOf("previous", "上一"),
)

private fun keyMatchesChineseAlias(label: String, code: Int, query: String): Boolean {
    val lowered = label.lowercase()
    val codeStr = code.toString()
    return KeyChineseAliases.any { (alias, targets) ->
        (alias.contains(query) || query.contains(alias)) &&
            targets.any { t -> lowered.contains(t) || codeStr == t }
    }
}

@Composable internal fun KeyCollectionLink(vm:HukoriViewModel,edit:NodeEditSession,trigger:TriggerInstance,address:String) {
    val open=LocalNodeNavigate.current
    val type=EditorCollections.type(trigger,address)
    val rows=EditorCollections.entries(trigger,address)
    val scope=rememberCoroutineScope();var busy by remember{mutableStateOf(false)}
    var alive by remember {mutableStateOf(true)}
    DisposableEffect(Unit){onDispose{alive=false}}
    val active by rememberUpdatedState(LocalEntryActive.current && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
    CollectionLink(type.title,rows.size,trigger.editor.collections[address].orEmpty(),"collection_link_$address") {
        if(!busy && !edit.closed) {busy=true;scope.launch {try {
            openCollectionDraft(vm,edit.key,edit.value,address,{alive && active && !edit.closed}) {child->open(Route.NodeCollection(child.key,address))}
        } catch(e:kotlinx.coroutines.CancellationException){throw e}catch(e:Exception){if(alive && active)vm.notice.value=e.message ?: "无法打开按键集合"}finally{busy=false}}}
    }
}
