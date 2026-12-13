package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.preference.ArrowPreference

@Composable internal fun ShortcutFields(edit:NodeEditSession,values:Map<String,JsonElement>) {
    val selected=runCatching{ShortcutCapabilities.parse(values)}.getOrDefault(ShortcutTarget())
    val open=LocalOpenApplicationPicker.current
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember(edit.key){mutableStateOf(true)}
    DisposableEffect(edit.key){onDispose{alive=false}}
    FormPreferences { PreferenceSurface {
        ArrowPreference(title="快捷方式",summary=selected.label.ifBlank{selected.id}.ifBlank{"选择应用及快捷方式"},
            modifier=Modifier.testTag("shortcut_select"),onClick={if(alive && active && !edit.closed)open(edit.key)})
    } }
}

@Composable internal fun NfcTriggerFields(spec:TriggerSpec,edit:NodeEditSession?,description:String?=null,change:(TriggerSpec)->Unit) {
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember(edit?.key){mutableStateOf(true)}
    DisposableEffect(edit?.key){onDispose{alive=false}}
    val capture=edit?.capabilityCapture
    val state=capture?.state?.collectAsState()?.value
    FormFields {
        EditorField("UID（留空为任意标签）",(spec.configuration["uid"] as? JsonPrimitive)?.content.orEmpty()) {
            if(alive && active && edit?.closed!=true) {
                capture?.cancel()
                change(spec.copy(configuration=spec.configuration+("uid" to JsonPrimitive(it))))
            }
        }
        if(edit!=null)FormPreferences { PreferenceSurface {
            ArrowPreference(title=if(state?.running==true)"取消读卡" else "读取标签",modifier=Modifier.testTag("nfc_capture"),
                endActions={Box(Modifier.size(24.dp)){if(state?.running==true)InfiniteProgressIndicator()}},
                onClick={if(alive && active && !edit.closed){if(state?.running==true)capture?.cancel()else edit.captureNfc()}})
        } }
        HukoriReveal(!state?.error.isNullOrEmpty(),scene=HukoriDisclosureScene.ValidationMessage) { HintText(state?.error.orEmpty(),true) }
    }
    HintText("系统发现标签时按 UID 匹配，不读写 NDEF，也不更改锁屏或息屏读卡策略。读卡只对本次草稿生效，5 分钟后自动结束。", continuation = description)
}
