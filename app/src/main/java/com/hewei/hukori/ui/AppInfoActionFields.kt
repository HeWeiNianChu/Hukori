package com.hewei.hukori.ui

import androidx.compose.runtime.*
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriDisclosureScene
import com.hewei.hukori.ui.design.HukoriReveal
import com.hewei.hukori.ui.design.HukoriFormSwap
import top.yukonga.miuix.kmp.preference.ArrowPreference

@Composable internal fun AppInfoActionFields(node: ScriptNode, definition: CapabilityDefinition? = null, change: (ScriptNode) -> Unit) {
    val spec = AppInfoAction.parse(if (definition == null) node else CapabilityRules.editorBody(node, definition))
    val editKey = LocalNodeEditKey.current
    val openPicker = LocalOpenApplicationPicker.current
    fun update(value: AppInfoSpec) = change(AppInfoAction.withSpec(node, value))
    FormPreferences {
        CapabilityChoice("查询应用", spec.target.name, AppInfoTarget.entries.map { it.name }, { when(AppInfoTarget.valueOf(it)) {
            AppInfoTarget.PACKAGE_NAME -> "包名"; AppInfoTarget.APP_NAME -> "应用名称（精确匹配）"; AppInfoTarget.FOREGROUND -> "当前前台应用"
        } }) { update(spec.copy(target = AppInfoTarget.valueOf(it))) }
        PreferenceSurface { ArrowPreference(title = "选择应用", summary = "选择应用及所属用户", onClick = { openPicker(editKey) }) }
    }
    HukoriReveal(spec.target != AppInfoTarget.FOREGROUND, scene = HukoriDisclosureScene.DependentField) {
        // Incoming/outgoing fields coexist; bind saved input history to the rendered branch.
        HukoriFormSwap(spec.target, animateHeight = false) { target ->
            EditorField(if(target == AppInfoTarget.APP_NAME) "应用名称" else "应用包名", spec.query,
                reference = true, referenceKey = "appInfo.${node.id}.query.${target.name}") { update(spec.copy(query = it)) }
        }
    }
    FormSection("用户与显示屏") { FormFields {
        EditorField("用户 ID（CURRENT 为执行时用户）", spec.userId, reference = true, referenceKey = "appInfo.${node.id}.userId") { update(spec.copy(userId = it)) }
        EditorField("显示屏 ID（用于前台查询）", spec.displayId, reference = true, referenceKey = "appInfo.${node.id}.displayId") { update(spec.copy(displayId = it)) }
    } }
    FormSection("输出字段", initial = true) {
        FormPreferences { AppInfoFieldGroup.entries.forEach { group ->
            FormSwitchPreference(group.title, group in spec.groups, { checked -> update(spec.copy(groups = if(checked) spec.groups + group else spec.groups - group)) })
        } }
    }
    HintText("包名查询不扫描全部应用。名称精确匹配出现同名时返回 AMBIGUOUS 与候选包名，不自动选中。进程、组件、权限、签名、图标和空间统计仅在选择对应字段时读取。缺失值返回 null 与原因；图标 URI 属于有界缓存，回收后需重新查询。")
}

@Composable internal fun AppInfoApplicationPickerPage(vm: HukoriViewModel, edit: NodeEditSession, back: () -> Unit, definition: CapabilityDefinition? = null) {
    fun current(): AppInfoSpec {
        val node = requireNotNull(edit.value.node)
        return AppInfoAction.parse(if(definition == null) node else CapabilityRules.editorBody(node, definition))
    }
    val initial = remember(edit.key) { current().let { Triple(it.target, it.query, it.userId) } }
    SingleApplicationPickerPage(vm, edit, back, definition?.script, "选择应用", packageValue = {
        current().let { if(it.target == AppInfoTarget.PACKAGE_NAME) ApplicationProfileKey.parse(it.userId)?.qualify(it.query) ?: it.query else "" }
    }, scoped = true, applyPackage = { value ->
        val target = requireNotNull(ApplicationReference.application(value))
        val spec = current()
        check(Triple(spec.target, spec.query, spec.userId) == initial) { "查询应用已在其他位置修改" }
        val node = requireNotNull(edit.value.node)
        edit.update(edit.value.copy(node = AppInfoAction.withSpec(node, spec.copy(target = AppInfoTarget.PACKAGE_NAME, query = target.name, userId = target.profile?.encoded ?: spec.userId))))
    })
}
