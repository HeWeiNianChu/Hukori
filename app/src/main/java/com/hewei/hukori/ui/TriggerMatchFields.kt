package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriDisclosureScene

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import com.hewei.hukori.ui.design.HukoriFormSwap
import com.hewei.hukori.ui.design.HukoriReveal
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.*

// Only application/screenshot triggers have a dedicated package picker.
// Media ownership and download submitter matching belong in both native and reference forms.
internal fun triggerMatchTextFields(provider: String): List<TriggerTextField> {
    val packageInPicker = provider in ApplicationTriggers.ids || provider == ScreenshotTriggers.ID
    return TriggerTextMatching.fields(provider).filterNot { packageInPicker && it.key == "packageName" }
}

@Composable internal fun TriggerMatchFields(spec: TriggerSpec, change: (TriggerSpec) -> Unit) {
    triggerMatchTextFields(spec.provider).forEach { field ->
        TriggerMatchField(spec, field, change)
    }
}
@Composable
internal fun TriggerMatchField(spec: TriggerSpec, field: TriggerTextField, change: (TriggerSpec) -> Unit) {
    Column {
        SectionTitle(field.label)
        TriggerMatchInputs(spec, field, change)
    }
}

// Both native pages and embedded forms must use the same mode-specific inputs.
@Composable
internal fun TriggerMatchInputs(spec: TriggerSpec, field: TriggerTextField, change: (TriggerSpec) -> Unit) {
    if (spec.provider == Providers.BROADCAST && field.key == "action") {
        val current by rememberUpdatedState(spec)
        HukoriFormSwap(spec.broadcast.mode) { mode ->
            if (mode == BroadcastMode.RECEIVER) {
                FormBlocks(Modifier.testTag("match_action")) {
                    EditorField(
                        "精确 Action（每行一条，至少一条）",
                        spec.broadcast.receiverActions.joinToString("\n"),
                        multiline = true,
                        reference = true,
                        referenceKey = "broadcast:receiverActions",
                    ) { value ->
                        if (current.broadcast.mode == mode) {
                            change(current.copy(broadcast = current.broadcast.copy(receiverActions = value.lines())))
                        }
                    }
                }
            } else {
                TextMatchInputs(spec.copy(broadcast = spec.broadcast.copy(mode = mode)), field) {
                    if (current.broadcast.mode == mode) change(it)
                }
            }
        }
    } else {
        TextMatchInputs(spec, field, change)
    }
}

@Composable internal fun TextMatchInputs(spec: TriggerSpec, field: TriggerTextField, change: (TriggerSpec) -> Unit) { FormBlocks {
        val match = TriggerTextMatching.effective(spec, field.key)
        fun update(value: TextMatchSpec) = change(TriggerTextMatching.withMatch(spec, field.key, value))
        FormPreferences { CapabilityChoice("匹配方式", match.mode.name, TextMatchMode.entries.map { it.name }, valueLabel = {
            when(TextMatchMode.valueOf(it)) {
                TextMatchMode.EXACT -> "等于"
                TextMatchMode.CONTAINS -> "包含"
                TextMatchMode.REGEX_CONTAINS -> "正则包含"
                TextMatchMode.REGEX_FULL -> "正则全匹配"
            }
        }) { update(match.copy(mode = TextMatchMode.valueOf(it))) } }
        FormBlocks(Modifier.testTag("match_${field.key}")) {
            EditorField("匹配内容（每行一条，留空不限）", match.patterns.joinToString("\n"), multiline = true, reference = true, referenceKey="match:${field.key}") {
                update(match.copy(patterns = it.lines()))
            }
            val validation = runCatching { TriggerTextMatching.validate(spec.copy(textMatchers = mapOf(field.key to match))) }.exceptionOrNull()
            HukoriReveal(validation != null, scene = HukoriDisclosureScene.ValidationMessage) { HintText(validation?.message.orEmpty(), true) }
        }
        HukoriReveal(match.patterns.count(String::isNotBlank) > 1, scene = HukoriDisclosureScene.DependentField) { FormPreferences { CapabilityChoice("批量条件", match.combination.name,
            MatchCombination.entries.map { it.name }, valueLabel = { if(it == "ANY") "任一满足" else "全部满足" }) {
            update(match.copy(combination = MatchCombination.valueOf(it)))
        } } }
}
}
