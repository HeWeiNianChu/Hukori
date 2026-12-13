package com.hewei.hukori.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.hewei.hukori.model.ScreenshotTriggers as S
import com.hewei.hukori.model.TriggerSpec
import com.hewei.hukori.ui.design.*
import kotlinx.serialization.json.*

@Composable internal fun ScreenshotTriggerFields(spec: TriggerSpec, change: (TriggerSpec) -> Unit) {
    FormPreferences {
        CapabilityChoice("触发时机", S.stage(spec), S.stages.keys.toList(), valueLabel = { S.stages[it].orEmpty() }) {
            change(spec.copy(configuration = spec.configuration + ("stage" to JsonPrimitive(it))))
        }
        ApplicationTargets(spec, S.apps(spec)) {
            change(spec.copy(configuration = spec.configuration + ("apps" to JsonArray(it.sorted().map(::JsonPrimitive)))))
        }
    }
    HukoriFormSwap(S.stage(spec),Modifier.testTag("screenshot_stage_help")) { stage ->
    HintText(if (stage == "REQUESTED")
        "系统收到截图请求或开始一次长截图时触发；之后取消或保存失败也可能已有事件。此时没有图片 URI。\n\n按本次截图来源筛选应用；系统未提供应用身份时，只匹配全部应用。"
    else "普通、区域和长截图按每份正式保存的图片触发。普通截图后继续保存长截图，两份图片分别触发；失败、取消和临时缓存不触发。\n\n按本次截图来源筛选应用；无法确认应用时，只匹配全部应用。")
    }
}
