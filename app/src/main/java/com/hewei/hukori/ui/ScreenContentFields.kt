package com.hewei.hukori.ui

import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriDisclosureScene
import com.hewei.hukori.ui.design.HukoriFormSwap
import com.hewei.hukori.ui.design.HukoriReveal
import kotlinx.serialization.json.*

@Composable internal fun ScreenContentFields(provider: String, values: Map<String,JsonElement>, description: String? = null, change: (Map<String,JsonElement>) -> Unit) {
    fun value(key: String, default: String = "") = ScreenContent.text(values,key,default)
    fun set(key: String, text: String) = change(values + (key to JsonPrimitive(text)))
    fun textModeLabel(mode: String) = when(mode) {"EXACT"->"相等";"CONTAINS"->"包含";"REGEX_CONTAINS"->"正则包含";else->"正则全匹配"}
    val readMode = value("readMode","ALL")
    if(provider == ScreenContent.WATCH) FormPreferences {
        CapabilityChoice("捕获模式",value("mode","POWER_SAVE"),listOf("POWER_SAVE","EVERY_CHANGE"),{if(it=="POWER_SAVE")"省电优先" else "及时捕获"}) { set("mode",it) }
        CapabilityChoice("触发时机",value("occurrence","APPEARED"),ScreenOccurrence.entries.map { it.name },{when(it){"APPEARED"->"出现时";"DISAPPEARED"->"消失时";"CHANGED"->"命中内容变化时";else->"出现或命中内容变化时"}}) { set("occurrence",it) }
    }
    FormPreferences {
        CapabilityChoice("读取方式",readMode,ScreenReadMode.entries.map {it.name},{when(it){
            "RANGE"->"指定节点范围";"UNTIL_TARGET"->"读到目标节点";else->"全部节点"
        }}) {set("readMode",it)}
    }
    HukoriFormSwap(readMode,Modifier.testTag("screen_content_read_scope")) { mode ->
        when(mode) {
            "RANGE" -> FormBlocks {
                FormFields {
                    EditorField("起始节点（从 1 开始）",value("nodeStart","1")) {set("nodeStart",it)}
                    EditorField("结束节点（含此节点）",value("nodeEnd","200")) {set("nodeEnd",it)}
                }
                FormPreferences {
                    CapabilityChoice("节点计数",value("nodeCount","VISITED"),ScreenNodeCountMode.entries.map {it.name},{
                        if(it=="VISITED")"遍历节点（含容器和空文本）" else "通过筛选的节点"
                    }) {set("nodeCount",it)}
                }
            }
            "UNTIL_TARGET" -> FormBlocks {
                FormPreferences {
                    CapabilityChoice("停止目标",value("stopField","TEXT"),ScreenTargetField.entries.map {it.name},{when(it){
                        "VIEW_ID"->"控件 ID";"CLASS_NAME"->"控件类名";else->"文本"
                    }}) {set("stopField",it)}
                    HukoriReveal(value("stopField","TEXT")=="TEXT",scene=HukoriDisclosureScene.DependentField) {
                        CapabilityChoice("目标文本匹配",value("stopTextMode","CONTAINS"),TextMatchMode.entries.map {it.name},::textModeLabel) {set("stopTextMode",it)}
                    }
                }
                EditorField("目标内容",value("stopValue")) {set("stopValue",it)}
                FormPreferences {
                    CapabilityChoice("读取内容",value("stopOutput","TARGET"),ScreenTargetOutput.entries.map {it.name},{
                        if(it=="TARGET")"仅目标节点" else "截至目标的节点（含目标）"
                    }) {set("stopOutput",it)}
                }
            }
        }
    }
    Box(Modifier.testTag("screen_content_patterns")) {
        EditorField("文本（每行一项，留空不限制）",value("patterns"),multiline=true) {set("patterns",it)}
    }
    FormPreferences {
        CapabilityChoice("文本匹配",value("textMode","CONTAINS"),TextMatchMode.entries.map{it.name},::textModeLabel) {set("textMode",it)}
        CapabilityChoice("多项匹配",value("combination","ANY"),listOf("ANY","ALL"),{if(it=="ANY")"任意一项" else "全部（可位于不同节点）"}) {set("combination",it)}
        FormSwitchPreference(title="同时匹配内容描述",checked=value("includeDescriptions","true").toBoolean(),onCheckedChange={set("includeDescriptions",it.toString())})
    }
    FormFields {
    EditorField("应用包名（每行一个，留空全部）",value("packages"),multiline=true) {set("packages",it)}
    EditorField("控件 ID（可用完整或短 ID）",value("viewId")) {set("viewId",it)}
    EditorField("控件类名",value("className")) {set("className",it)}
    EditorField("显示屏 ID",value("displayId","0")) {set("displayId",it)}
    EditorField("区域：左,上,右,下（像素，留空全屏）",value("region")) {set("region",it)}
    }
    FormPreferences {
        val selected=value("windowTypes").lines().filter(String::isNotEmpty).toSet()
        MultiChoice(linkedMapOf("1" to "应用","2" to "输入法","3" to "系统","4" to "无障碍浮层","5" to "分屏分隔","6" to "放大浮层"),selected,"窗口类型（不选为全部）") {set("windowTypes",it.joinToString("\n"))}
        if(provider == ScreenContent.WATCH) CapabilityChoice("传递内容",value("output","MATCHES"),listOf("MATCHES","FULL"),{if(it=="FULL") {if(readMode=="ALL")"全屏 JSON" else "读取范围内的 JSON"} else "命中节点详情"}) {set("output",it)}
        if(provider == ScreenContent.READ) CapabilityChoice("输出格式",value("output","JSON"),listOf("JSON","OBJECT","TEXT"),{when(it){"JSON"->"JSON 字符串";"OBJECT"->"结构化对象";else->"纯文本"}}) {set("output",it)}
        FormSwitchPreference(title="读取字符位置",summary="仅在节点提供字符位置时可用，额外读取会增加开销",checked=value("characterBounds","false").toBoolean(),onCheckedChange={set("characterBounds",it.toString())})
    }
    FormFields {
    EditorField("应用增强（包名，每行一个）",value("enhancedPackages"),multiline=true) {set("enhancedPackages",it)}
    EditorField("节点预算",value("maxNodes","10000")) {set("maxNodes",it)}
    EditorField("读取期限（毫秒）",value("timeoutMs","3000")) {set("timeoutMs",it)}
    }
    HintText(buildString {
        append("省电模式合并密集变化；及时模式尽量保留每次可观察变化。")
        if(provider == ScreenContent.WATCH) append("从不命中到命中属于出现；若还需响应持续命中时的变化，请选择“出现或命中内容变化时”。")
        append("节点按窗口顺序逐层读取。前 200 个可填 1 到 200；只读第 N 个可把起点和终点都填 N。停止目标独立于下方筛选，读取结果仍须符合筛选。")
        if(provider == ScreenContent.WATCH && readMode!="ALL") append("限定范围时由节点采样确认变化，无法确定位置的瞬时文字不作为命中。")
        append("应用增强需要目标应用加载应弦模块。图片或视频中的文字无法通过节点读取。")
    }, continuation = description)
}
