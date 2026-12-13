package com.hewei.hukori.ui

import androidx.compose.runtime.*
import com.hewei.hukori.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/**
 * Legacy fallback route editor for [DialogActionStep].
 * Normal editing opens inline action steps directly via [Route.CapabilityInstance]
 * and bound command steps via [DialogCommandBindingDialog], avoiding inline recursion.
 */
@Composable internal fun DialogStepEditor(
    vm: HukoriViewModel,
    step: DialogActionStep,
    notification: Boolean,
    set: (DialogActionStep) -> Unit,
) {
    val node = step.node
    if (node != null) {
        val parentKey = LocalNodeEditKey.current
        val navigate = LocalNodeNavigate.current
        val fragment = NodeFragment(CapabilityKind.ACTION, node = node)
        CollectionLink(
            title = nodeTitle(fragment, vm),
            count = 1,
            preview = fragment.preview.trim().ifBlank { nodeTypeTitle(fragment, vm) },
        ) {
            navigate(Route.CapabilityInstance(parentKey, node.id, CapabilityKind.ACTION))
        }
        HintText("内嵌动作使用标准能力编辑页打开，并与嵌套层级限制联动。")
    } else {
        var commands by remember { mutableStateOf(emptyMap<String, String>()) }
        LaunchedEffect(Unit) {
            commands = withContext(Dispatchers.IO) {
                runCatching {
                    val q = com.hewei.hukori.store.proto.StoreProto.Query.newBuilder().setKind(1).setLimit(200).build()
                    vm.repo.queryAllIds(q).associateWith { vm.repo.getRule(it).name }
                }.getOrDefault(emptyMap())
            }
        }
        FormPreferences {
            CapabilityChoice("已有指令", step.commandId, commands.keys.toList(), { commands[it] ?: it }) {
                set(step.copy(commandId = it))
            }
        }
        CommandBindingMappingsEditor(
            vm = vm,
            commandId = step.commandId,
            arguments = step.arguments,
            returns = step.returns,
            notification = notification,
            onArgumentsChange = { set(step.copy(arguments = it)) },
            onReturnsChange = { set(step.copy(returns = it)) },
        )
    }
}
