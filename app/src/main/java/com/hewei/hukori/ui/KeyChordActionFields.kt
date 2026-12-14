package com.hewei.hukori.ui

import androidx.compose.runtime.Composable
import com.hewei.hukori.model.*

@Composable internal fun KeyChordActionFields(vm: HukoriViewModel, node: ScriptNode, definition: CapabilityDefinition? = null, change: (ScriptNode) -> Unit) {
    val spec = KeyChordAction.parse(if (definition == null) node else CapabilityRules.editorBody(node, definition))
    fun update(value: KeyChordActionSpec) = change(KeyChordAction.withSpec(node, value))
    KeyChordInlineEditor(
        title = "按键（按下顺序）",
        members = spec.members,
        minRequired = 1,
        keyboardOnly = true,
        sequential = true,
    ) { members ->
        update(spec.copy(members = members))
    }
    FormFields {
        EditorField("保持时间（毫秒）", spec.holdMs, reference = true, referenceKey = "keyChord.${node.id}.holdMs") { update(spec.copy(holdMs = it)) }
        EditorField("显示屏 ID", spec.displayId, reference = true, referenceKey = "keyChord.${node.id}.displayId") { update(spec.copy(displayId = it)) }
    }
    HintText("按列表顺序按下，保持后逆序松开。输入服务接受事件不代表目标应用已完成业务操作；取消时也会释放本次按键。")
}
