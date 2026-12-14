package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriDisclosureScene

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.hewei.hukori.ui.icons.NotificationIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriFormSwap
import com.hewei.hukori.ui.design.HukoriReveal
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

@Composable internal fun NotificationFields(vm:HukoriViewModel,node:ScriptNode,change:(ScriptNode)->Unit) {
    val spec=NotificationSpecs.editorIds(NotificationSpecs.parse(node))
    fun update(next:NotificationSpec)=change(node.copy(configuration=NotificationSpecs.config(next),boundParameters=node.boundParameters-"spec"-"title"-"text"-"channel"-"ongoing"))
    fun parsed(field:String,raw:String,parse:()->NotificationSpec) {
        val next=runCatching(parse).getOrNull()
        update(next?.copy(invalidInputs=spec.invalidInputs-field) ?: spec.copy(invalidInputs=spec.invalidInputs+(field to raw)))
    }
    FormBlocks {
        FormPreferences {
            CapabilityChoice("发布来源",spec.publisher.name,NotificationPublisher.entries.map { it.name },{if(it=="APP")"应弦 App" else "SystemUI"}) { update(spec.copy(publisher=NotificationPublisher.valueOf(it))) }
            if(node.provider!=SystemControls.FINISH)CapabilityChoice("通知样式",spec.template.name,NotificationTemplate.entries.map { it.name },{when(it){"TEXT"->"文本";"IMAGE"->"大图";"PROGRESS"->"进度与阶段";"TIMER"->"计时器";else->"实时消息"}}) { update(spec.copy(template=NotificationTemplate.valueOf(it))) }
        }
        FormFields {
            EditorField("标题",spec.title,reference=true) { update(spec.copy(title=it)) }
            EditorField("正文",spec.text,multiline=true,reference=true) { update(spec.copy(text=it)) }
            EditorField("状态摘要",spec.summary,reference=true) { update(spec.copy(summary=it)) }
            EditorField("业务标识（留空按当前节点）",spec.businessKey,reference=true) { update(spec.copy(businessKey=it)) }
        }
        if(node.provider!=SystemControls.POST)HintText("填写与发布动作相同的业务标识；仅更新仍存在的通知。已确认移除的通知不会由恢复流程重新发布。")
        if(node.provider==SystemControls.FINISH)FormPreferences { FormSwitchPreference(title="移除通知",checked=spec.finishRemove,onCheckedChange={update(spec.copy(finishRemove=it))},summary="关闭时保留普通结果通知和已有按钮") }
        else {
        val appearanceSummary = remember(spec.channel, spec.ongoing, spec.smallIcon, spec.largeIcon, spec.sound, spec.vibration, spec.invalidInputs) {
            buildList {
                if ("显示时间" in spec.invalidInputs) add("输入有误")
                if (spec.channel != "NORMAL") add(if (spec.channel == "SILENT") "静默" else "重要")
                if (spec.ongoing) add("持续显示")
                if (spec.smallIcon.isNotBlank() || spec.largeIcon.isNotBlank()) add("自定义图标")
                if (spec.sound != NotificationAlert.CHANNEL_DEFAULT) add("自定义声音")
                if (spec.vibration != NotificationAlert.CHANNEL_DEFAULT) add("自定义振动")
            }.joinToString(" / ").takeIf(String::isNotBlank)
        }
        FormSection("图标与外观", initial = "显示时间" in spec.invalidInputs, summary = appearanceSummary, errorSummary = "显示时间" in spec.invalidInputs) { FormBlocks {
            HukoriReveal(spec.publisher==NotificationPublisher.SYSTEM_UI, scene = HukoriDisclosureScene.DependentField) { FormFields {
                EditorField("发布显示名称（留空使用系统名称）",spec.publisherName,reference=true) { update(spec.copy(publisherName=it)) }
            } }
            NotificationIconField(vm,node.id,"smallIcon","小图标",spec.smallIcon) { update(spec.copy(smallIcon=it)) }
            NotificationIconField(vm,node.id,"largeIcon","大图标",spec.largeIcon) { update(spec.copy(largeIcon=it)) }
            HukoriReveal(spec.template==NotificationTemplate.IMAGE, scene = HukoriDisclosureScene.DependentField) { NotificationIconField(vm,node.id,"image","通知大图",spec.image) { update(spec.copy(image=it)) } }
            FormPreferences {
                CapabilityChoice("通知渠道",spec.channel,listOf("NORMAL","SILENT","IMPORTANT"),{when(it){"SILENT"->"静默";"IMPORTANT"->"重要";else->"普通"}}) { update(spec.copy(channel=it)) }
                CapabilityChoice("声音",spec.sound.name,NotificationAlert.entries.map { it.name },{when(it){"ON"->"系统通知声音";"OFF"->"关闭声音";else->"渠道默认"}}) { update(spec.copy(sound=NotificationAlert.valueOf(it))) }
                CapabilityChoice("振动",spec.vibration.name,NotificationAlert.entries.map { it.name },{when(it){"ON"->"开启振动";"OFF"->"关闭振动";else->"渠道默认"}}) { update(spec.copy(vibration=NotificationAlert.valueOf(it))) }
                CapabilityChoice("锁屏内容",spec.visibility,listOf("PRIVATE","PUBLIC","SECRET"),{when(it){"PUBLIC"->"显示内容";"SECRET"->"隐藏通知";else->"隐藏敏感内容"}}) { update(spec.copy(visibility=it)) }
                FormSwitchPreference(title="持续显示",checked=spec.ongoing,onCheckedChange={update(spec.copy(ongoing=it))})
                FormSwitchPreference(title="点击后移除",checked=spec.autoCancel,onCheckedChange={update(spec.copy(autoCancel=it))})
                FormSwitchPreference(title="更新时不重复提醒",checked=spec.onlyAlertOnce,onCheckedChange={update(spec.copy(onlyAlertOnce=it))})
                FormSwitchPreference(title="显示时间",checked=spec.showWhen,onCheckedChange={update(spec.copy(showWhen=it))})
            }
            FormFields {
                EditorField("分组标识",spec.group){update(spec.copy(group=it))}
                EditorField(
                    label = "显示时间（Unix 毫秒，0 为当前）",
                    value = spec.invalidInputs["显示时间"] ?: spec.whenMillis.toString(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    imeAction = ImeAction.Next,
                ) { raw -> parsed("显示时间", raw) { spec.copy(whenMillis = raw.trim().toLong().also { require(it >= 0) }) } }
                HukoriReveal("显示时间" in spec.invalidInputs, scene = HukoriDisclosureScene.ValidationMessage) {
                    HintText("请输入非负整数时间戳（0 表示当前时间）", true)
                }
            }
            FormPreferences { FormSwitchPreference(title="分组摘要",checked=spec.groupSummary,onCheckedChange={update(spec.copy(groupSummary=it))}) }
            HintText("小图标按系统规范使用单色轮廓，大图标保留色彩。声音和振动作为渠道的初始偏好，系统静默模式、勿扰及用户在渠道中的设置仍然有效。发布显示名称仅在 SystemUI 支持时使用，不改变通知的实际来源。")
        } }
        val liveSummary = remember(spec.live, spec.watchGlobals, spec.island) {
            buildList {
                if (spec.live) add("实时通知")
                if (spec.watchGlobals) add("随变量更新")
            }.joinToString(" / ").takeIf(String::isNotBlank)
        }
        FormSection("实时更新", summary = liveSummary) { FormBlocks {
            FormPreferences {
                FormSwitchPreference(title="请求系统实时通知",checked=spec.live,onCheckedChange={update(spec.copy(live=it))})
                FormSwitchPreference(title="随引用的全局变量更新",checked=spec.watchGlobals,onCheckedChange={update(spec.copy(watchGlobals=it))},summary="仅更新通知内容，不重新执行原指令")
            }
            HukoriReveal(spec.live, scene = HukoriDisclosureScene.DependentField) { FormPreferences { CapabilityChoice("原生焦点显示",spec.island.name,NotificationIsland.entries.map { it.name },{when(it){"AUTO"->"自动适配";"OFF"->"不请求厂商焦点";"XIAOMI_FOCUS"->"小米焦点通知";else->"小米超级岛"}}) { update(spec.copy(island=NotificationIsland.valueOf(it))) } } }
            HintText("系统支持时使用原生实时通知、流体云或超级岛。显示位置和样式由系统管理；不支持时保留原生通知并报告原因。")
        } }
        HukoriReveal(spec.template==NotificationTemplate.PROGRESS, scene = HukoriDisclosureScene.FormSection) { FormSection("进度与阶段",initial=true) { FormBlocks {
            var stagesBuffer by remember(node.id) { mutableStateOf(spec.stages.joinToString("\n")) }
            LaunchedEffect(spec.stages) {
                if (stagesBuffer.lines().filter(String::isNotBlank) != spec.stages) {
                    stagesBuffer = spec.stages.joinToString("\n")
                }
            }
            val progressMaxLong = spec.progressMax.toLongOrNull()
            val segmentSum = spec.segments.sumOf { it.length.toLong() }
            val segmentMismatch = "分段长度" !in spec.invalidInputs && spec.segments.isNotEmpty() && progressMaxLong != null && segmentSum != progressMaxLong
            FormFields {
                EditorField("当前进度",spec.progress,reference=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),imeAction=ImeAction.Next){update(spec.copy(progress=it))}
                EditorField("最大进度",spec.progressMax,reference=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),imeAction=ImeAction.Next){update(spec.copy(progressMax=it))}
                EditorField("阶段名称（每行一项）",stagesBuffer,multiline=true,reference=true){ raw ->
                    stagesBuffer = raw
                    update(spec.copy(stages = raw.lines().filter(String::isNotBlank)))
                }
                EditorField("当前阶段（从 0 开始）",spec.stage,reference=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),imeAction=ImeAction.Next){update(spec.copy(stage=it))}
                EditorField("分段长度（逗号分隔，留空单段）",spec.invalidInputs["分段长度"] ?: spec.segments.joinToString(","){it.length.toString()}){ text->
                    parsed("分段长度",text) { spec.copy(segments=if(text.isBlank())emptyList() else text.split(',').map { NotificationSegment(it.trim().toInt().also { n->require(n>0) }) }) }
                }
                HukoriReveal("分段长度" in spec.invalidInputs, scene = HukoriDisclosureScene.ValidationMessage) {
                    HintText("请输入以逗号分隔的正整数列表，例如 30,40,30", true)
                }
                HukoriReveal(segmentMismatch, scene = HukoriDisclosureScene.ValidationMessage) {
                    HintText("当前分段总和为 $segmentSum，须等于最大进度 $progressMaxLong", true)
                }
            }
            FormPreferences { FormSwitchPreference(title="不确定进度",checked=spec.indeterminate,onCheckedChange={update(spec.copy(indeterminate=it))}) }
        } } }
        HukoriReveal(spec.template==NotificationTemplate.TIMER, scene = HukoriDisclosureScene.FormSection) { FormSection("计时器",initial=true) { FormBlocks {
            val initialRelativeMs = remember(node.id) { NotificationSpecs.parseRelativeTimerMs(spec.timerEndMillis) }
            val initialDurationEditable = remember(node.id) {
                spec.timerEndMillis.isBlank() || (initialRelativeMs != null && initialRelativeMs <= 86_399_000L)
            }
            val initialTotalSec = remember(node.id) {
                initialRelativeMs?.takeIf { it <= 86_399_000L }?.let { (it / 1000L).coerceAtLeast(1L) } ?: 300L
            }
            var timerMode by rememberSaveable(node.id) { mutableStateOf(if (initialDurationEditable) "DURATION" else "TIMESTAMP") }
            var durHours by rememberSaveable(node.id) { mutableStateOf((initialTotalSec / 3600L).toInt().coerceIn(0, 23)) }
            var durMinutes by rememberSaveable(node.id) { mutableStateOf(((initialTotalSec % 3600L) / 60L).toInt().coerceIn(0, 59)) }
            var durSeconds by rememberSaveable(node.id) { mutableStateOf((initialTotalSec % 60L).toInt().coerceIn(0, 59)) }
            fun applyRelativeDuration(h: Int, m: Int, s: Int) {
                val totalMs = (h * 3600L + m * 60L + s) * 1000L
                update(spec.copy(timerEndMillis = if (totalMs > 0L) "+$totalMs" else ""))
            }
            LaunchedEffect(node.id, spec.template) {
                if (spec.template == NotificationTemplate.TIMER && timerMode == "DURATION" && spec.timerEndMillis.isBlank()) {
                    val totalMs = (durHours * 3600L + durMinutes * 60L + durSeconds) * 1000L
                    if (totalMs > 0L) update(spec.copy(timerEndMillis = "+$totalMs"))
                }
            }
            FormPreferences {
                CapabilityChoice("计时方式", timerMode, listOf("DURATION", "TIMESTAMP"), { if (it == "DURATION") "倒计时时长（时/分/秒）" else "目标时间（Unix 毫秒 / 引用）" }) {
                    timerMode = it
                    if (it == "DURATION") applyRelativeDuration(durHours, durMinutes, durSeconds)
                }
            }
            HukoriFormSwap(timerMode) { mode ->
                if (mode == "DURATION") {
                    val totalMs = (durHours * 3600L + durMinutes * 60L + durSeconds) * 1000L
                    val durationLabel = listOfNotNull(
                        durHours.takeIf { it > 0 }?.let { "$it 时" },
                        durMinutes.takeIf { it > 0 }?.let { "$it 分" },
                        durSeconds.takeIf { it > 0 }?.let { "$it 秒" },
                    ).joinToString(" ")
                    FormBlocks {
                        Row(Modifier.fillMaxWidth()) {
                            NumberPicker(durHours, { h ->
                                durHours = h
                                applyRelativeDuration(h, durMinutes, durSeconds)
                            }, range = 0..23, label = { "$it 时" }, modifier = Modifier.weight(1f))
                            NumberPicker(durMinutes, { m ->
                                durMinutes = m
                                applyRelativeDuration(durHours, m, durSeconds)
                            }, range = 0..59, label = { "$it 分" }, modifier = Modifier.weight(1f))
                            NumberPicker(durSeconds, { s ->
                                durSeconds = s
                                applyRelativeDuration(durHours, durMinutes, s)
                            }, range = 0..59, label = { "$it 秒" }, modifier = Modifier.weight(1f))
                        }
                        if (totalMs <= 0L) {
                            HintText("倒计时时长须大于 0 秒。", true)
                        } else {
                            HintText("每次执行时从当前时刻开始倒计时：$durationLabel（相对时长 +$totalMs ms）。如需固定时刻或变量引用，可切至「目标时间」。")
                        }
                    }
                } else {
                    val trimmedTimer = spec.timerEndMillis.trim()
                    val relativePreviewMs = NotificationSpecs.parseRelativeTimerMs(trimmedTimer)
                    val absoluteTs = if (trimmedTimer.startsWith("+")) null else trimmedTimer.toLongOrNull()?.takeIf { it > 0L }
                    val formattedTarget = remember(absoluteTs) {
                        absoluteTs?.let { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(it)) }
                    }
                    FormFields {
                        EditorField(
                            label = "目标时间（Unix 毫秒 / +毫秒时长）",
                            value = spec.timerEndMillis,
                            reference = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            imeAction = ImeAction.Done,
                        ) { update(spec.copy(timerEndMillis = it)) }
                        if (relativePreviewMs != null) {
                            HintText("相对时长：每次执行时在当前时刻基础上加 ${relativePreviewMs} ms。")
                        } else if (formattedTarget != null) {
                            HintText("固定目标时刻：$formattedTarget")
                        }
                    }
                }
            }
            FormPreferences { FormSwitchPreference(title="倒计时",checked=spec.countdown,onCheckedChange={update(spec.copy(countdown=it))}) }
        } } }
        HukoriReveal(spec.template==NotificationTemplate.MESSAGING, scene = HukoriDisclosureScene.FormSection) { FormSection("消息会话",initial=true) { FormBlocks {
            FormFields {
                EditorField("会话名称",spec.conversation,reference=true){update(spec.copy(conversation=it))}
                EditorField("自己的名称",spec.person,reference=true){update(spec.copy(person=it))}
            }
            FormPreferences { FormSwitchPreference(title="群聊",checked=spec.groupConversation,onCheckedChange={update(spec.copy(groupConversation=it))}) }
            NodeCollectionLink(vm,node.id,"messages","消息记录",spec.messages.size)
        } } }
        NodeCollectionLink(vm,node.id,"bodyActions","正文点击后的步骤",spec.bodyActions.size)
        NodeCollectionLink(vm,node.id,"buttons","通知按钮",spec.buttons.size)
        val extrasSummary = when {
            "扩展字段" in spec.invalidInputs -> "JSON 有误"
            spec.extras.isNotEmpty() -> "${spec.extras.size} 项"
            else -> null
        }
        FormSection("扩展字段", initial = "扩展字段" in spec.invalidInputs, summary = extrasSummary, errorSummary = "扩展字段" in spec.invalidInputs) {
            FormFields {
                EditorField("JSON 标量字段（留空按 {}）", spec.invalidInputs["扩展字段"] ?: JsonObject(spec.extras).toString(), multiline = true) { raw ->
                    parsed("扩展字段", raw) {
                        if (raw.isBlank()) {
                            spec.copy(extras = emptyMap())
                        } else {
                            val obj = Wire.json.parseToJsonElement(raw).jsonObject
                            require(obj.values.all { it is JsonPrimitive && it != JsonNull })
                            spec.copy(extras = obj.mapValues { it.value.jsonPrimitive })
                        }
                    }
                }
                HukoriReveal("扩展字段" in spec.invalidInputs, scene = HukoriDisclosureScene.ValidationMessage) {
                    HintText("请输入有效的 JSON 对象，键值须为非空标量（字符串/数字/布尔）", true)
                }
            }
        }
        HintText("正文无动作时打开应弦。点击使用独立执行；绑定指令以最新保存版本为准，参数被修改或指令被删除时拒绝执行。")
        }
    }
}

@Composable internal fun NotificationIconField(vm:HukoriViewModel,node:String,field:String,title:String,value:String,change:(String)->Unit) {
    val context=LocalContext.current;val open=LocalNodeNavigate.current;val edit=LocalNodeEditKey.current
    val latest by rememberUpdatedState(change)
    val scope=rememberCoroutineScope()
    var error by remember(node,field) { mutableStateOf("") }
    var loading by remember(node,field) { mutableStateOf(false) }
    val image=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri->if(uri!=null && vm.repo.edits.nodeEdit(edit)?.closed==false) {
        scope.launch {
            loading=true
            try {
                val imported=withContext(Dispatchers.IO) { NotificationIcons.import(context,uri.toString(),field=="smallIcon" || field.startsWith("button:")) }
                if(vm.repo.edits.nodeEdit(edit)?.closed==false) { error="";latest(imported) }
            } catch(t:Exception) { error=t.message ?: "图片读取失败" }
            finally { loading=false }
        }
    } }
    var showCustomUri by rememberSaveable(node, field) { mutableStateOf(value.isNotBlank() && !value.startsWith("data:image/")) }
    LaunchedEffect(value) {
        if (value.startsWith("data:image/")) showCustomUri = false
    }
    FormBlocks {
        FormPreferences {
            ArrowPreference(title=title,summary=if(value.startsWith("data:image/"))"已选本地图片" else value.ifBlank { "使用默认" },onClick={open(Route.NotificationIcon(edit,node,field))})
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(
                text = if (loading) "读取中..." else "本地图片",
                onClick = { image.launch(arrayOf("image/*")) },
                modifier = Modifier.weight(1f),
                enabled = !loading,
            )
            if (!value.startsWith("data:image/")) {
                TextButton(
                    text = if (showCustomUri) "收起 URI" else "自定义 URI",
                    onClick = { showCustomUri = !showCustomUri },
                    modifier = Modifier.weight(1f),
                    enabled = !loading,
                )
            }
            if (value.isNotBlank()) {
                TextButton(
                    text = "恢复默认",
                    onClick = { error = ""; showCustomUri = false; latest("") },
                    modifier = Modifier.weight(1f),
                    enabled = !loading,
                )
            }
        }
        HukoriReveal(showCustomUri && !value.startsWith("data:image/"), scene = HukoriDisclosureScene.DependentField) {
            FormFields { EditorField("$title URI / app://包名", value, reference = true, referenceKey = "notification.$node.$field", change = change) }
        }
        HukoriReveal(error.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage){HintText(error,true)}
    }
}
