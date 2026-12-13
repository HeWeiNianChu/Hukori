package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriDisclosureScene

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.hewei.hukori.dialog.DialogContent
import com.hewei.hukori.ui.design.HukoriReveal
import com.hewei.hukori.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.SwitchPreference
import java.util.UUID

@Composable internal fun DialogActionFields(vm:HukoriViewModel,node:ScriptNode,change:(ScriptNode)->Unit) {
    val spec=runCatching { DialogCapabilities.editorIds(DialogCapabilities.parse(node)) }.getOrElse { DialogCapabilities.default(DialogCapabilities.kind(node.provider)) }
    fun update(next:DialogSpec)=change(node.copy(configuration=node.configuration+DialogCapabilities.config(next),boundParameters=node.boundParameters-"spec"))
    val editKey = LocalNodeEditKey.current
    val editSession = remember(vm, editKey) { vm.repo.edits.nodeEdit(editKey) }
    val navigate = LocalNodeNavigate.current
    var preview by remember { mutableStateOf(false) }
    var levels by remember { mutableStateOf<RuntimeWindowState?>(null) }
    val runtime by vm.repo.runtime.collectAsState()
    val appearance by vm.repo.appearance.collectAsState()
    LaunchedEffect(runtime,spec.style.capture) {
        levels=withContext(Dispatchers.IO) { runCatching {
            runtime?.takeIf { it.protocolVersion >= RuntimeWindows.MIN_RUNTIME_VERSION }
                ?.getRuntimeWindowState(Wire.json.encodeToString(RuntimeWindowQuery(capture=spec.style.capture)))
                ?.let { Wire.json.decodeFromString<RuntimeWindowState>(it) }
        }.getOrNull() }
    }
    SideEffect { if (editSession?.closed == false) editSession.windowReference.value = levels }
    FormBlocks {
    FormFields {
    EditorField("标题",spec.title,reference=true,referenceKey="dialog.${node.id}.title"){update(spec.copy(title=it))}
    EditorField("正文 / 说明",spec.message,multiline=true,reference=true,referenceKey="dialog.${node.id}.message"){update(spec.copy(message=it))}
    }
    val sourceSummary = when (spec.source.kind) {
        DialogSourceKind.CONFIGURED -> "可视化配置"
        DialogSourceKind.JSON -> "JSON"
        DialogSourceKind.TEXT -> "字符串"
        DialogSourceKind.REFERENCE -> "上下文 List / Map"
    }
    DialogSection(
        title = "数据来源",
        initial = spec.kind != DialogKind.ALERT || spec.source.kind != DialogSourceKind.CONFIGURED,
        collapsible = spec.kind == DialogKind.ALERT,
        summary = if (spec.kind == DialogKind.ALERT) sourceSummary else null,
    ) {
        FormPreferences { CapabilityChoice("来源",spec.source.kind.name,DialogSourceKind.entries.map { it.name },{when(it){"CONFIGURED"->"可视化配置";"JSON"->"JSON";"TEXT"->"字符串";else->"上下文 List / Map"}}) {update(spec.copy(source=spec.source.copy(kind=DialogSourceKind.valueOf(it))))} }
        HukoriReveal(spec.source.kind!=DialogSourceKind.CONFIGURED, scene = HukoriDisclosureScene.FormSection) {
            FormBlocks {
            FormFields {
            EditorField("数据",spec.source.text,multiline=true,reference=true,referenceKey="dialog.${node.id}.source"){update(spec.copy(source=spec.source.copy(text=it)))}
            HukoriReveal(spec.source.kind==DialogSourceKind.TEXT, scene = HukoriDisclosureScene.DependentField){EditorField("分隔符（空表示不拆分）",spec.source.delimiter){update(spec.copy(source=spec.source.copy(delimiter=it)))}}
            if(spec.kind in setOf(DialogKind.MENU,DialogKind.CHOICE,DialogKind.LIST)) {
                EditorField("名称字段（自动：title / name / label）",spec.source.titlePath){update(spec.copy(source=spec.source.copy(titlePath=it)))}
                EditorField("描述字段（自动：description / summary）",spec.source.descriptionPath){update(spec.copy(source=spec.source.copy(descriptionPath=it)))}
                EditorField("返回值字段（自动：__value / value）",spec.source.valuePath){update(spec.copy(source=spec.source.copy(valuePath=it)))}
                EditorField("图标字段（自动：__icon / icon）",spec.source.iconPath){update(spec.copy(source=spec.source.copy(iconPath=it)))}
                EditorField("初选字段（自动：selected）",spec.source.selectedPath){update(spec.copy(source=spec.source.copy(selectedPath=it)))}
            }
            }
            HintText(
                when (spec.kind) {
                    DialogKind.INPUT -> "JSON 使用字段数组或 {\"fields\":[…]}；字段有 key、kind、label、initial、required、options。"
                    DialogKind.ALERT -> "支持字符串、数组（按行拼接为正文）或包含 title / message / buttons 的 JSON 对象。"
                    else -> "支持 JSON 数组或包含 items 的对象。额外字段保留在结果 items 中；图标支持 app://包名。"
                },
            )
            }
        }
    }
    HukoriReveal(spec.source.kind==DialogSourceKind.CONFIGURED, scene = HukoriDisclosureScene.FormSection) { FormBlocks {
        if(spec.kind in setOf(DialogKind.CHOICE,DialogKind.LIST,DialogKind.MENU))
            NodeCollectionLink(vm,node.id,"items","选项",spec.items.size)
        if(spec.kind==DialogKind.INPUT)NodeCollectionLink(vm,node.id,"fields","表单字段",spec.fields.size)
    } }
    if(spec.kind in setOf(DialogKind.CHOICE,DialogKind.LIST))DialogSection("选择与搜索",true,collapsible=false) { FormPreferences {
        FormSwitchPreference(title="允许多选",checked=spec.multiple,onCheckedChange={update(spec.copy(multiple=it))})
        HukoriReveal(!spec.multiple, scene = HukoriDisclosureScene.DependentField) { FormSwitchPreference(title="选择后需要确认",checked=spec.confirm,onCheckedChange={update(spec.copy(confirm=it))}) }
        val needsConfirm = spec.multiple || spec.confirm
        HukoriReveal(needsConfirm, scene = HukoriDisclosureScene.DependentField) { FormSwitchPreference(title="显示底部确认按钮",checked=spec.bottomConfirm,onCheckedChange={update(spec.copy(bottomConfirm=it))}) }
        FormSwitchPreference(title="搜索",checked=spec.search,onCheckedChange={update(spec.copy(search=it))})
        HukoriReveal(spec.multiple, scene = HukoriDisclosureScene.DependentField) { FormSwitchPreference(title="全选 / 清空 / 反选",checked=spec.batchSelection,onCheckedChange={update(spec.copy(batchSelection=it))}) }
    }
        InlineHelpText((spec.multiple || spec.confirm) && !spec.bottomConfirm, "确认入口显示在顶部；返回键不会提交选择。", Modifier.testTag("dialog_confirm_hint"))
    }
    NodeCollectionLink(vm,node.id,"buttons","按钮与后续动作",spec.buttons.size)
    TextButton("预览外观",{preview=true},Modifier.fillMaxWidth().testTag("dialog_preview_open"))
    val styleSummary = remember(spec.style) {
        val s = spec.style
        buildList {
            if (s.theme != "APP") add(when(s.theme){"SYSTEM"->"跟随系统";"LIGHT"->"浅色";"DARK"->"深色";"MONET_SYSTEM"->"Monet / 跟随系统";"MONET_LIGHT"->"Monet / 浅色";else->"Monet / 深色"})
            if (s.bottom) add("底部弹出")
            if (s.fontSizeSp != 0f) add("${s.fontSizeSp.toString().removeSuffix(".0")}sp")
            if (s.fontScale != 1f) add("缩放 ${s.fontScale}x")
            if (s.widthDp > 0f) add("宽 ${s.widthDp.toInt()}dp")
            else if (s.widthPercent > 0f) add("宽 ${s.widthPercent.toInt()}%")
            if (s.heightDp > 0f) add("高 ${s.heightDp.toInt()}dp")
        }.joinToString(" / ").takeIf(String::isNotBlank)
    }
    DialogSection("外观与间距",false, summary = styleSummary) {
        val s=spec.style;fun style(next:DialogStyle)=update(spec.copy(style=next))
        FormPreferences {
        CapabilityChoice("主题",s.theme,listOf("APP","SYSTEM","LIGHT","DARK","MONET_SYSTEM","MONET_LIGHT","MONET_DARK"),{when(it){"APP"->"跟随应弦";"SYSTEM"->"跟随系统";"LIGHT"->"浅色";"DARK"->"深色";"MONET_SYSTEM"->"Monet / 跟随系统";"MONET_LIGHT"->"Monet / 浅色";else->"Monet / 深色"}}){style(s.copy(theme=it))}
        CapabilityChoice("位置",if(s.bottom)"BOTTOM" else "CENTER",listOf("CENTER","BOTTOM"),{if(it=="CENTER")"居中" else "底部"}){style(s.copy(bottom=it=="BOTTOM"))}
        }
        FormFields {
        NumberSetting(
            label = "正文字号（sp，0 为主题默认）",
            value = s.fontSizeSp,
            range = 0f..96f,
            validCheck = { it == 0f || it in 8f..96f },
            errorHint = "字号须为 0（主题默认）或 8–96 sp，无效输入尚未应用",
        ) { style(s.copy(fontSizeSp = it)) }
        NumberSetting("字体缩放",s.fontScale,.5f..3f){style(s.copy(fontScale=it))}
        NumberSetting("字间距（sp）",s.letterSpacing,-2f..20f){style(s.copy(letterSpacing=it))}
        NumberSetting("额外行间距（sp）",s.lineSpacing,0f..100f){style(s.copy(lineSpacing=it))}
        NumberSetting("宽度（dp，0 为自动）",s.widthDp,0f..4096f){style(s.copy(widthDp=it))}
        NumberSetting("宽度百分比（0 为自动，固定宽度优先）",s.widthPercent,0f..100f){style(s.copy(widthPercent=it))}
        NumberSetting("高度（dp，0 为内容自适应）",s.heightDp,0f..4096f){style(s.copy(heightDp=it))}
        NumberSetting("条目间距（dp）",s.itemSpacing,0f..128f){style(s.copy(itemSpacing=it))}
        }
        InsetFields("窗口外间距",s.margin){style(s.copy(margin=it))}
        InsetFields("内容距对话框边缘",s.padding){style(s.copy(padding=it))}
    }
    DialogSection("窗口行为",true,collapsible=false) {
        val available=levels?.levels.orEmpty()
        FormPreferences {
            if(available.isNotEmpty()) {
                // Keep the stored value visible even when this ROM/mode no longer permits it.
                val choices=(available.filter { it.available }.map { it.type }+spec.style.windowType).distinct().map(Int::toString)
                CapabilityChoice("窗口优先级",spec.style.windowType.toString(),choices,{id->available.firstOrNull { it.type.toString()==id }?.let {
                    "${windowName(it.type)} / 策略层级 ${it.layer} / ${it.type}"+if(it.available)"" else " / 不可用"
                } ?: "${windowName(id.toInt())} / 不可用"}) {update(spec.copy(style=spec.style.copy(windowType=it.toInt())))}
            } else CapabilityChoice("窗口优先级",spec.style.windowType.toString(),listOf("2002","2008","2007","2038","2003","2009","2020","2010"),{windowName(it.toInt())}) {update(spec.copy(style=spec.style.copy(windowType=it.toInt())))}
            CapabilityChoice("截图 / 录屏隐藏",spec.style.capture.name,DialogCapture.entries.map { it.name },{when(it){"NONE"->"关闭";"SURFACE"->"隐藏，保留窗口优先级";else->"圆角标志兼容模式"}}) {update(spec.copy(style=spec.style.copy(capture=DialogCapture.valueOf(it))))}
            FormSwitchPreference(title="点击空白处关闭",summary="关闭不提交草稿，并返回关闭原因。",checked=spec.outsideDismiss,onCheckedChange={update(spec.copy(outsideDismiss=it))})
        }
        val notes=buildList {
            if(available.isEmpty())add(levels?.error?.takeIf(String::isNotBlank) ?: "system_server 窗口宿主尚未就绪，需要加载新版系统模块。")
            val currentLevel=available.firstOrNull { it.type==spec.style.windowType }
            if(currentLevel?.available==false)add("不可用：${currentLevel.reason}")
            if(spec.style.capture==DialogCapture.ROUNDED_OVERLAY)add("圆角标志会改变实际策略层级；列表已按此模式计算。输入法等其他窗口不在隐藏范围内。")
            if(spec.kind==DialogKind.INPUT && currentLevel!=null && levels?.imeLayer?.let { currentLevel.layer>=it }==true)
                add("此窗口层级不低于输入法，可能遮挡键盘；需要输入时请选择较低的窗口优先级。")
        }
        com.hewei.hukori.ui.design.HukoriFormSwap(notes) { shown -> if(shown.isNotEmpty())HintText(shown.joinToString("\n\n")) }
        FormPreferences {
            top.yukonga.miuix.kmp.preference.ArrowPreference(title = "全部窗口类型及限制",
                onClick = { navigate(Route.NodeReference(editKey, NodeReferenceTopic.WINDOW_TYPES)) },
                modifier = Modifier.testTag("window_reference_open"))
        }
    }
    DialogSection("超时",true,collapsible=false) {
        FormPreferences { CapabilityChoice("超时模式",spec.timeoutMode.name,DialogTimeoutMode.entries.map { it.name },{when(it){"OFF"->"不自动关闭";"FIXED"->"显示后固定计时";else->"连续无操作计时"}}) {update(spec.copy(timeoutMode=DialogTimeoutMode.valueOf(it),timeoutMs=if(it!="OFF" && spec.timeoutMs==0L)60000 else spec.timeoutMs))} }
        HukoriReveal(spec.timeoutMode!=DialogTimeoutMode.OFF, scene = HukoriDisclosureScene.FormSection) { FormBlocks { DialogDuration(spec.timeoutMs){update(spec.copy(timeoutMs=it))} } }
    }
    val error=runCatching { DialogCapabilities.validate(spec,node.outputKey) }.exceptionOrNull()?.message
    HukoriReveal(error!=null, scene = HukoriDisclosureScene.ValidationMessage){HintText(error.orEmpty(),true)}
    FormDialog(scrollHeader=true, show=preview,title="对话框预览",onDismissRequest={preview=false}) {
        val content=remember(spec) { runCatching { DialogCapabilities.preview(spec).also { DialogCapabilities.validate(it,node.outputKey) } } }
        val previewScroll=rememberScrollState()
        LaunchedEffect(content) {
            val extent=snapshotFlow {previewScroll.maxValue}.first {it!=Int.MAX_VALUE}
            previewScroll.scrollTo(if(spec.style.bottom)extent else extent/2)
        }
        FormDialogBody(actions={TextButton("关闭预览",{preview=false},Modifier.testTag("dialog_preview_close"))},scrollState=previewScroll) {
            content.getOrNull()?.let { data ->
                Box(Modifier.fillMaxWidth().height(440.dp).testTag("dialog_preview_body")) {
                    DialogContent(data,appearance=appearance,finish={preview=false},preview=true)
                }
            }
            content.exceptionOrNull()?.let { HintText(if(spec.source.kind==DialogSourceKind.REFERENCE)"此预览需要运行时数据；请运行指令查看。" else it.message ?: "数据无效",true) }
        }
    }
    }
}

@Composable private fun DialogSection(title:String,initial:Boolean=false,collapsible:Boolean=true,summary:String?=null,content:@Composable ()->Unit) =
    FormSection(title,initial,collapsible,summary=summary){FormBlocks { content() }}
@Composable internal fun NumberSetting(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    validCheck: (Float) -> Boolean = { it in range },
    errorHint: String = "范围 ${range.start}–${range.endInclusive}，无效输入尚未应用",
    change: (Float) -> Unit,
) {
    var input by remember { mutableStateOf(value.toString().removeSuffix(".0")) }
    LaunchedEffect(value) {
        val parsed = input.toFloatOrNull()
        if (parsed == null || parsed != value) {
            input = value.toString().removeSuffix(".0")
        }
    }
    val n = input.toFloatOrNull()
    val valid = n != null && n.isFinite() && validCheck(n)
    EditorField(
        label = label,
        value = input,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        imeAction = ImeAction.Next,
    ) { raw ->
        input = raw
        raw.toFloatOrNull()?.takeIf { it.isFinite() && validCheck(it) }?.let(change)
    }
    HukoriReveal(!valid, scene = HukoriDisclosureScene.ValidationMessage) { HintText(errorHint, true) }
}
@Composable internal fun OptionalNumberField(label: String, value: Double?, change: (Double?) -> Unit) {
    var input by remember { mutableStateOf(value?.toString()?.removeSuffix(".0").orEmpty()) }
    LaunchedEffect(value) {
        val parsed = if (input.isBlank()) null else input.toDoubleOrNull()
        if (parsed != value) {
            input = value?.toString()?.removeSuffix(".0").orEmpty()
        }
    }
    val invalid = input.isNotBlank() && input.toDoubleOrNull()?.isFinite() != true
    EditorField(
        label = label,
        value = input,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        imeAction = ImeAction.Next,
    ) { raw ->
        input = raw
        if (raw.isBlank()) change(null)
        else raw.toDoubleOrNull()?.takeIf(Double::isFinite)?.let(change)
    }
    HukoriReveal(invalid, scene = HukoriDisclosureScene.ValidationMessage) { HintText("请输入有效数字，无效输入尚未应用", true) }
}
@Composable private fun InsetFields(label:String,value:DialogInsets,change:(DialogInsets)->Unit) {
    DialogSection(label,false) { FormFields {
        NumberSetting("左（dp）",value.left,0f..512f){change(value.copy(left=it))};NumberSetting("上（dp）",value.top,0f..512f){change(value.copy(top=it))}
        NumberSetting("右（dp）",value.right,0f..512f){change(value.copy(right=it))};NumberSetting("下（dp）",value.bottom,0f..512f){change(value.copy(bottom=it))}
    } }
}
@Composable internal fun JsonValueField(label:String,value:JsonElement,referenceKey:String=label,change:(JsonElement)->Unit) {
    var jsonMode by rememberSaveable { mutableStateOf(value !is JsonPrimitive || !value.isString) }
    fun display(v:JsonElement)=if(v==JsonNull)"" else if(!jsonMode && v is JsonPrimitive)v.content else v.toString()
    var accepted by rememberSaveable { mutableStateOf(value.toString()) }
    var text by rememberSaveable(jsonMode) { mutableStateOf(display(value)) }
    var error by rememberSaveable { mutableStateOf("") }
    // Keep a user's valid JSON null (and formatting) while editing. Only an external
    // model update replaces the buffer; missing initial defaults still render blank.
    if(accepted!=value.toString()) { accepted=value.toString();text=display(value);error="" }
    FormBlocks {
    FormPreferences { CapabilityChoice("$label / 类型",if(jsonMode)"JSON" else "TEXT",listOf("TEXT","JSON"),{if(it=="TEXT")"文本" else "JSON / 数字 / Boolean"}) {jsonMode=it=="JSON"} }
    com.hewei.hukori.ui.design.HukoriFormSwap(jsonMode) { shownJson ->
    EditorField(label,text,multiline=shownJson,reference=!shownJson,referenceKey=referenceKey){text=it;runCatching { if(jsonMode)if(it.isBlank())JsonNull else Wire.json.parseToJsonElement(it) else JsonPrimitive(it) }.onSuccess{error="";accepted=it.toString();change(it)}.onFailure{error="JSON 无效，尚未应用"}}
    }
    HukoriReveal(error.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage){HintText(error,true)}
    }
}
@Composable internal fun DialogSteps(vm:HukoriViewModel,steps:List<DialogActionStep>,nodeId:String,identity:String) {
    NodeCollectionLink(vm,nodeId,if(identity=="body")"bodyActions" else identity,"点击后的步骤",steps.size)
}
@Composable private fun DialogDuration(value: Long, change: (Long) -> Unit) {
    var wheel by rememberSaveable { mutableStateOf(false) }
    var unit by rememberSaveable { mutableStateOf("SECONDS") }
    fun factorFor(u: String) = when (u) { "MINUTES" -> 60000L; "HOURS" -> 3600000L; else -> 1000L }
    fun formatted(ms: Long, u: String) = (ms.toDouble() / factorFor(u)).toString().removeSuffix(".0")
    var input by rememberSaveable { mutableStateOf(formatted(value, unit)) }
    LaunchedEffect(value, unit) {
        val factor = factorFor(unit)
        val parsed = input.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 && it * factor <= 31536000000L }?.let { (it * factor).toLong() }
        if (parsed != value) {
            input = formatted(value, unit)
        }
    }
    val factor = factorFor(unit)
    val parsedNum = input.toDoubleOrNull()
    val inputValid = parsedNum != null && parsedNum.isFinite() && parsedNum >= 0 && parsedNum * factor <= 31536000000L
    FormPreferences {
        CapabilityChoice("设置方式", if (wheel) "WHEEL" else "INPUT", listOf("INPUT", "WHEEL"), { if (it == "INPUT") "手动输入" else "天/时/分/秒滚轮" }) { wheel = it == "WHEEL" }
        HukoriReveal(!wheel, scene = HukoriDisclosureScene.DependentField) {
            CapabilityChoice("单位", unit, listOf("SECONDS", "MINUTES", "HOURS"), { when (it) { "SECONDS" -> "秒"; "MINUTES" -> "分钟"; else -> "小时" } }) { nextUnit ->
                unit = nextUnit
                input = formatted(value, nextUnit)
            }
        }
    }
    com.hewei.hukori.ui.design.HukoriFormSwap(wheel) { shown ->
        if (!shown) {
            FormFields {
                EditorField(
                    label = "时长",
                    value = input,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    imeAction = ImeAction.Done,
                ) { raw ->
                    input = raw
                    val f = factorFor(unit)
                    raw.toDoubleOrNull()?.takeIf { n -> n.isFinite() && n >= 0 && n * f <= 31536000000L }?.let { n -> change((n * f).toLong()) }
                }
                HukoriReveal(!inputValid, scene = HukoriDisclosureScene.ValidationMessage) {
                    HintText("请输入 0 至 365 天内的有效时长，无效输入尚未应用", true)
                }
            }
        } else {
            val totalSeconds = (value / 1000L).coerceIn(0L, 31536000L)
            val d = (totalSeconds / 86400L).toInt().coerceIn(0, 365)
            val h = ((totalSeconds % 86400L) / 3600L).toInt().coerceIn(0, 23)
            val m = ((totalSeconds % 3600L) / 60L).toInt().coerceIn(0, 59)
            val s = (totalSeconds % 60L).toInt().coerceIn(0, 59)
            fun applyParts(days: Int, hours: Int, minutes: Int, seconds: Int) {
                val ms = ((days * 86400L + hours * 3600L + minutes * 60L + seconds) * 1000L).coerceAtMost(31536000000L)
                change(ms)
            }
            Row(Modifier.fillMaxWidth()) {
                NumberPicker(d, { applyParts(it, h, m, s) }, range = 0..365, label = { "$it 天" }, modifier = Modifier.weight(1f))
                NumberPicker(h, { applyParts(d, it, m, s) }, range = 0..23, label = { "$it 时" }, modifier = Modifier.weight(1f))
                NumberPicker(m, { applyParts(d, h, it, s) }, range = 0..59, label = { "$it 分" }, modifier = Modifier.weight(1f))
                NumberPicker(s, { applyParts(d, h, m, it) }, range = 0..59, label = { "$it 秒" }, modifier = Modifier.weight(1f))
            }
        }
    }
    HintText("从实际显示开始计时；排队不计时。0 表示不超时。")
}
private fun windowName(type:Int)=when(type) {2002->"低层系统窗口";2008->"普通系统对话框";2007->"优先电话窗口";2038->"应用悬浮层";2003->"系统警告";2009->"锁屏对话框";2020->"音量面板层";2010->"系统错误窗口";2035->"无障碍悬浮窗";else->"窗口 $type"}
