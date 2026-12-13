package com.hewei.hukori.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriDisclosureScene
import com.hewei.hukori.ui.design.HukoriFormSwap
import com.hewei.hukori.ui.design.HukoriReveal
import com.hewei.hukori.ui.design.LocalHukoriContentActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import top.yukonga.miuix.kmp.basic.TextButton

/** Node-only configuration; runtime preferences and Pin storage have separate owners. */
@Composable internal fun ScreenToolActionFields(
    vm: HukoriViewModel, node: ScriptNode, definition: CapabilityDefinition? = null, change: (ScriptNode) -> Unit,
) {
    val body = if (definition == null) node else CapabilityRules.editorBody(node, definition)
    val provider = ScreenToolActions.providerOf(body)
    val spec = ScreenToolActions.parse(body)
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember(node.id) { mutableStateOf(true) }
    DisposableEffect(node.id) { onDispose { alive = false } }
    val changed by rememberUpdatedState(change)
    fun update(value: ScreenToolSpec) { if (alive && active) changed(ScreenToolActions.withSpec(node, value)) }
    val context = LocalContext.current
    val runtime by vm.repo.runtime.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var resume by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) resume++ }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var windows by remember { mutableStateOf<RuntimeWindowState?>(null) }
    var unavailable by remember { mutableStateOf("") }
    LaunchedEffect(runtime, provider, spec.host, spec.displayId, resume) {
        windows = null; unavailable = ""
        val display = spec.displayId.toIntOrNull()
        if (display == null || display < 0) {
            unavailable = "显示屏 ID 在运行时解析，实际窗口可用性届时检查。"
        } else {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val service = requireNotNull(runtime) { "系统模块未连接，窗口可用性尚未核实。" }
                    check(service.protocolVersion >= ScreenToolActions.MIN_RUNTIME_VERSION) {
                        "需加载支持屏幕工具的系统模块（协议 ${ScreenToolActions.MIN_RUNTIME_VERSION}）。"
                    }
                    Wire.json.decodeFromString<RuntimeWindowState>(service.getRuntimeWindowState(
                        Wire.json.encodeToString(spec.windowQuery(ScreenToolActions.kind(provider)))))
                }
            }
            result.fold({ windows = it }, { unavailable = it.message ?: "无法读取窗口策略" })
        }
    }
    FormBlocks {
        if (provider == ScreenToolActions.DRAWBOARD) FormPreferences {
            CapabilityChoice("初始画板", spec.canvas.name, ScreenToolCanvas.entries.map { it.name }, {
                if (it == ScreenToolCanvas.LIVE.name) "实时透明画板" else "冻结截图并编辑"
            }) { update(spec.copy(canvas = ScreenToolCanvas.valueOf(it))) }
        }
        FormSection("窗口", initial = true, collapsible = false) { FormBlocks {
            FormPreferences {
                CapabilityChoice("宿主身份", spec.host.name, ScreenToolHost.entries.map { it.name }, {
                    if (it == ScreenToolHost.APPLICATION.name) "应弦应用" else "系统宿主"
                }) {
                    val host = ScreenToolHost.valueOf(it)
                    if (host != spec.host) update(spec.copy(host = host, windowType = if (host == ScreenToolHost.APPLICATION) 2038 else 2010))
                }
                val types = RuntimeWindows.interactiveTypes.toList()
                CapabilityChoice("窗口类型", spec.windowType.toString(), types.map(Int::toString), valueLabel = { value ->
                    val type = value.toInt(); val level = windows?.levels?.firstOrNull { it.type == type }
                    val label = level?.name ?: ScreenshotAction.windowTypes[type] ?: "交互窗口"
                    "$label（$type）" + (level?.layer?.takeIf { it >= 0 }?.let { " / 层级 $it" } ?: "")
                }, disabledReason = { value ->
                    val type = value.toInt()
                    RuntimeWindows.unavailable(type, spec.host == ScreenToolHost.APPLICATION).takeIf(String::isNotEmpty)
                        ?: windows?.let { state -> state.levels.firstOrNull { it.type == type }
                            ?.takeIf { !it.available }?.reason?.ifBlank { "当前系统不支持此窗口" }
                            ?: if (state.levels.none { it.type == type }) state.error.ifBlank { "当前系统未提供此窗口类型" } else null }
                }) { update(spec.copy(windowType = it.toInt())) }
            }
            EditorField("显示屏 ID", spec.displayId, reference = true, referenceKey = "screenTool.${node.id}.displayId") { update(spec.copy(displayId = it)) }
            val selected = windows?.levels?.firstOrNull { it.type == spec.windowType }
            val explanation = buildString {
                append(if (spec.host == ScreenToolHost.APPLICATION)
                    "应弦应用以自身身份显示悬浮窗，需要悬浮窗权限。全局取文与截图仍由系统后端提供。"
                else "使用系统宿主显示工具窗口。层级以当前系统策略为准；宿主或所选窗口不可用时会明确报错。")
                if (selected?.available == false) append("\n\n${selected.reason}")
                windows?.error?.takeIf(String::isNotBlank)?.let { append("\n\n$it") }
                unavailable.takeIf(String::isNotBlank)?.let { append("\n\n$it") }
            }
            HukoriFormSwap(explanation) { HintText(it) }
            HukoriReveal(spec.host == ScreenToolHost.APPLICATION, scene = HukoriDisclosureScene.DependentField) {
                TextButton("悬浮窗权限", onClick = {
                    if (alive && active) context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}")))
                })
            }
        } }
        FormSection("完成方式", initial = true, collapsible = false) { FormBlocks {
            FormPreferences {
                CapabilityChoice("动作何时继续", spec.completion.name, ScreenToolCompletion.entries.map { it.name }, {
                    if (it == ScreenToolCompletion.FINISHED.name) "等待用户完成" else "窗口显示后继续"
                }) { update(spec.copy(completion = ScreenToolCompletion.valueOf(it))) }
            }
            EditorField("自动关闭时间（毫秒，0 为不限制）", spec.timeoutMs,
                reference = true, referenceKey = "screenTool.${node.id}.timeoutMs") { update(spec.copy(timeoutMs = it)) }
            HintText("等待完成时返回用户实际完成的文字、图片或操作结果；窗口显示后继续只返回会话标识。关闭工具不会自动保存编辑，已保存和加入 Pin 池的内容会保留。运行工具中的偏好与此动作草稿分别保存。")
        } }
    }
}
