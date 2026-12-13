package com.hewei.hukori.ui

import android.content.pm.PackageManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.PrivacyUsage
import com.hewei.hukori.model.TriggerSpec
import com.hewei.hukori.model.ApplicationTriggers as A
import com.hewei.hukori.store.SearchIndex
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference

@Composable internal fun ApplicationTriggerFields(spec: TriggerSpec, change: (TriggerSpec) -> Unit) {
    fun set(key: String, value: JsonElement) = change(spec.copy(configuration = spec.configuration + (key to value)))
    fun text(key: String, value: String) = set(key, JsonPrimitive(value))
    val descriptions = mutableListOf<String>()
    fun hint(value: String) { descriptions += value }
    @Composable fun field(key: String, label: String) { Column { EditorField(label, A.text(spec, key)) { text(key, it) } } }
    @Composable fun choice(key: String, label: String, default: String, choices: Map<String, String>) {
        val selected = A.text(spec, key, default)
        CapabilityChoice(label, selected, choices.keys.toList(), valueLabel = { choices[it].orEmpty() }) { text(key, it) }
    }
    FormPreferences {
        if(spec.provider != A.TASK) MultiChoice(A.events(spec.provider), A.selectedEvents(spec)) { chosen -> set("events", JsonArray(chosen.map(::JsonPrimitive))) }
        if (spec.provider == A.PRIVACY) MultiChoice(PrivacyUsage.operations, PrivacyUsage.selected(spec), title = "监控项目") { chosen -> set("operations", JsonArray(chosen.map(::JsonPrimitive))) }
        ApplicationTargets(spec, A.strings(spec,"apps")) { set("apps",JsonArray(it.sorted().map(::JsonPrimitive))) }
        if(spec.provider in A.displayProviders) choice("display","显示器范围","MAIN",A.displays)
        if(spec.provider==A.NOTIFICATION)choice("reason","移除原因","ANY",A.removalReasons)
    }
    HukoriReveal(spec.provider != A.TASK && A.selectedEvents(spec).isEmpty(), scene = HukoriDisclosureScene.ValidationMessage){HintText("请至少选择一种事件。", error = true)}
    when(spec.provider) {
        A.PRIVACY -> hint("按系统记录的活跃使用会话触发。各项目独立判断；同一项目首路开始、最后一路结束时触发。录音指麦克风使用，不代表已保存文件；定位不以获得首条坐标为开始条件。")
        A.ACTIVITY -> { hint("启动指进入或恢复前台，返回已有页面也会触发；组件示例：com.example/.MainActivity。") }
        A.VISIBILITY -> hint("所选显示器上至少一个 Activity 可见就算前台，包含分屏和画中画。全部页面不再可见才算回到后台。")
        A.PROCESS -> hint("进程名称留空匹配任意进程；可以按完整名称或正则筛选。")
        A.NOTIFICATION -> {
            hint("填写的字段须同时满足；更新匹配新内容，移除匹配移除前内容。")
        }

        A.TASK -> hint("从最近任务列表划掉，或应用、系统实际移除任务时触发；任务重新排序及普通页面关闭不单独触发。")
        A.PACKAGE -> hint("覆盖安装只触发更新。可手动填写尚未安装的应用包名；卸载后已选包名仍会保留。")
        A.RUNNING -> hint("同一用户下首个进程启动算冷启动，最后一个进程退出算停止运行；后台服务拉起也计入。")
        A.AUDIO_FOCUS -> hint("监听真正的音频焦点。失去包含暂时失去、允许降低音量、永久失去及主动释放；全选即监听任意变化。播放状态请使用单独的触发器。")
        A.PLAYBACK -> hint("首个播放器开始播放时触发开始；全部播放器停止、暂停或释放时触发停止。音频焦点变化不代表播放状态变化。")
        A.WINDOW_FOCUS -> hint("同一应用内部窗口切换不触发；焦点变为空会触发失去焦点。分屏可见性与窗口焦点分别判断。")
    }
    hint("首次启用只建立当前状态，不补发已有事件。")
    if (descriptions.isNotEmpty()) HintText(descriptions.joinToString("\n\n"))
}

@Composable internal fun ApplicationTargets(spec: TriggerSpec, selected: Set<String>, change: (Set<String>) -> Unit) {
    val key=LocalNodeEditKey.current
    val open=LocalOpenApplicationPicker.current
    ArrowPreference(title="监听应用",modifier=Modifier.formPreferenceInteraction(),summary=spec.textMatchers["packageName"]?.patterns?.filter(String::isNotBlank)?.takeIf { it.isNotEmpty() }?.let { "包名匹配 / ${it.size} 条" } ?: com.hewei.hukori.model.ApplicationTargetSelection.summary(spec),onClick={open(key)})
    if(key.isEmpty()) FormFields(Modifier.padding(horizontal=16.dp)) {
        EditorField("包名（每行一个，留空不限）",selected.joinToString("\n"),true) {change(it.lines().map(String::trim).filter(String::isNotEmpty).toSet())}
    }
}
