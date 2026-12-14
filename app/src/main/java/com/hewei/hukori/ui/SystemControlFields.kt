package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriDisclosureScene

import androidx.compose.runtime.*
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import top.yukonga.miuix.kmp.preference.ArrowPreference
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriReveal
import kotlinx.serialization.json.*

@Composable internal fun SystemControlFields(vm:HukoriViewModel,provider:String,values:Map<String,JsonElement>,change:(Map<String,JsonElement>)->Unit) {
    if (provider in GlobalClipboardCapabilities.providers) { GlobalClipboardFields(vm, provider, values, change); return }
    if (provider in DeviceAppControls.providers) { DeviceAppControlFields(provider, values, change); return }
    if(provider in CommandControls.providers) { CommandControlFields(vm,provider,values,change);return }
    if(provider in ApplicationServices.providers) { ApplicationServiceFields(provider,values,change);return }
    if(provider in SystemStateCapabilities.providers) { SystemStateFields(provider,values,change);return }
    if(provider in ApplicationActions.providers) { ApplicationActionFields(provider,values,change=change);return }
    if(provider in DeviceInteractions.providers) { DeviceInteractionFields(provider,values,change);return }
    if (provider in StateConditions.providers) { StateConditionFields(provider, values, change); return }
    val definition=requireNotNull(SystemControls.definition(provider))
    val effective=definition.parameters.associate { it.key to it.defaultValue }+values
    fun text(key:String)=(effective[key] as? JsonPrimitive)?.content.orEmpty()
    fun shown(key:String)=when(key) {
        "hideId"->provider!=NotificationHiding.RESTORE || text("restoreScope")!="ALL"
        "slot"->text("sim")=="SLOT"
        "seconds"->provider!=SystemControls.AWAKE || text("operation")!="DISABLE" && text("duration")=="TIMED"
        "duration","afterSleep"->provider!=SystemControls.AWAKE || text("operation")!="DISABLE"
        "toggleMode"->text("mode")=="TOGGLE"
        "buttonLabelMode","buttonLabelCombination"->text("buttonBy")=="LABEL"
        "buttonLabel"->text("buttonBy")=="LABEL"
        "buttonIndex"->text("buttonBy")=="INDEX"
        else->!key.endsWith("Combination") || text(key.removeSuffix("Combination")).lines().count(String::isNotBlank)>1
    }
    fun dynamic(key:String)=key in setOf("hideId","toggleMode","slot","seconds","duration","afterSleep","buttonLabel","buttonIndex","buttonLabelMode","buttonLabelCombination") || key.endsWith("Combination")
    val groups=definition.parameters.filter { it.key != ApplicationPackageTargets.SET_IDS }.fold(mutableListOf<MutableList<ParameterField>>()) { groups,field ->
        if(groups.isEmpty() || dynamic(field.key) || field.key=="key" || dynamic(groups.last().last().key) || groups.last().last().key=="key")groups.add(mutableListOf())
        groups.last().add(field);groups
    }
    if(provider in ApplicationCapabilities.providers) {
        val editKey=LocalNodeEditKey.current
        val open=LocalOpenApplicationPicker.current
        FormPreferences { PreferenceSurface { ArrowPreference(title="选择应用",summary=if(provider in ApplicationPackageTargets.providers) applicationTargetSummary(effective,"packageName") else text("packageName").ifBlank { "从已安装应用选择" },
            modifier=Modifier.formPreferenceInteraction(),onClick={open(editKey)}) } }
    }
    if(provider in setOf(ApplicationCapabilities.START_PROCESS,ApplicationCapabilities.PROCESS_RUNNING)) {
        val context=androidx.compose.ui.platform.LocalContext.current
        val selectedPackage=text("packageName").trim()
        val active=com.hewei.hukori.ui.design.LocalHukoriContentActive.current && LocalEntryActive.current
        var candidates by remember(selectedPackage) { mutableStateOf<List<String>>(emptyList()) }
        LaunchedEffect(selectedPackage,active) {
            if(!active || selectedPackage.isBlank() || selectedPackage.contains('\n') || InputReferences.mayReference(selectedPackage))return@LaunchedEffect
            candidates=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val pm=context.packageManager
                    @Suppress("DEPRECATION") val pkg=pm.getPackageInfo(selectedPackage,
                        android.content.pm.PackageManager.GET_ACTIVITIES or android.content.pm.PackageManager.GET_RECEIVERS or
                            android.content.pm.PackageManager.GET_SERVICES or android.content.pm.PackageManager.GET_PROVIDERS)
                    val main=pkg.applicationInfo?.processName ?: selectedPackage
                    buildSet {
                        add("")
                        (pkg.activities.orEmpty().asList()+pkg.receivers.orEmpty().asList()+pkg.providers.orEmpty().asList()).forEach {
                            if(it.enabled && it.processName!=main)add(it.processName ?: main)
                        }
                        pkg.services.orEmpty().forEach {
                            if(it.enabled && it.flags and (android.content.pm.ServiceInfo.FLAG_ISOLATED_PROCESS or android.content.pm.ServiceInfo.FLAG_USE_APP_ZYGOTE) == 0 && it.processName!=main)add(it.processName ?: main)
                        }
                    }.take(128).sorted()
                }.getOrDefault(emptyList())
            }
        }
        HukoriReveal(candidates.isNotEmpty(),scene=HukoriDisclosureScene.DependentField) {
            FormPreferences {
                CapabilityChoice("选择进程",text("processName"),candidates,
                    {if(it.isEmpty())"主进程" else it}) { change(values+("processName" to JsonPrimitive(it))) }
            }
        }
    }
    groups.forEach { fields -> key(fields.first().key) {
        val field=fields.first()
        if(field.key=="key")EditorField(field.label,text(field.key),reference=true,referenceKey="notificationKey") { change(values+(field.key to JsonPrimitive(it))) }
        else if(dynamic(field.key))HukoriReveal(shown(field.key), scene = HukoriDisclosureScene.DependentField) {
            ParameterInputs(fields,values,choiceLabel={ key,value->when { provider in TextCapabilities.providers -> TextCapabilities.label(value); provider in ScreenTimeControls.providers -> if(value=="BOOT_TOTAL")"本次开机累计" else "本次连续亮屏"; provider in QuickSettingsTiles.providers -> when(value){"ACTIVE"->"已激活";"INACTIVE"->"未激活";"UNAVAILABLE"->"不可用";else->value};else->SystemControls.label(key,value) } },change=change)
        }
        else ParameterInputs(fields,values,choiceLabel={ key,value->when { provider in TextCapabilities.providers -> TextCapabilities.label(value); provider in ScreenTimeControls.providers -> if(value=="BOOT_TOTAL")"本次开机累计" else "本次连续亮屏"; provider in QuickSettingsTiles.providers -> when(value){"ACTIVE"->"已激活";"INACTIVE"->"未激活";"UNAVAILABLE"->"不可用";else->value};else->SystemControls.label(key,value) } },change=change)
    } }
    val detail=when {
        provider==NotificationHiding.HIDE->"筛选字段之间须同时满足；留空不限。匹配后持续隐藏，通知更新不会自行解除；可在通知隐藏管理中恢复。正则不支持反向引用与前后环视；匹配超过文本或计算上限时保留未确认的通知，并在管理页显示原因。"
        provider in SystemControls.notificationFilters->"筛选字段之间须同时满足；标题、正文和包名支持多行及正则。无匹配和读取失败分开报告，查询结果包含完整性标记。"
        provider in SystemControls.smsQueries->"按时间从新到旧扫描限定条数，再匹配号码与正文。被截断且未找到匹配时，存在条件报告无法确认；不删除或标记短信。"
        provider==SystemControls.RINGER_MATCH->"判断系统设置的正常 / 振动 / 静音模式，不代表此刻正在来电响铃或马达正在振动；音量和免打扰分别配置。"
        provider==SystemControls.SMS_TEXT->"可引用短信查询结果，或直接输入短信文本；不会监听或查询新短信。"
        provider==SystemControls.AWAKE->"常亮属于应弦全局开关。动作结束后保持，任意指令可关闭；保留模式在主屏恢复交互时继续，不主动亮屏，定时仍按原截止时间结束。"
        else->definition.description
    }
    HintText(detail,continuation=when {
        provider in NotificationHiding.providers->"规则停用或删除不会恢复通知。恢复只显示仍有效的最新内容，不重复响铃、振动、悬浮提醒或全屏弹出；其他隐藏规则仍然有效。"
        provider in NotificationPanels.providers->"动作返回已确认或已提交；动画完成后的状态可由对应条件读取。"
        provider==SystemControls.POST->"发布前需在系统设置中允许应弦通知；通知渠道的实际提醒方式由系统设置决定。"
        provider==SystemControls.SEND_SMS->"最多 64 个分段；等待最多 60 秒的发送回执，未知结果不会重发。"
        provider==SystemControls.BRIGHTNESS->"采用主显示器的系统亮度设置；不表示应用窗口覆盖或面板实测亮度。"
        provider == ShareContent.ID->"附件为本次内容副本，只授予读取权限；副本最长保留 24 小时，接收方应及时保存。"
        provider in TextCapabilities.providers || provider in ScreenTimeControls.providers -> null
        provider in SystemControls.actions->"系统接口成功返回后继续；实际状态由条件独立读取。"
        else->null
    })
}
