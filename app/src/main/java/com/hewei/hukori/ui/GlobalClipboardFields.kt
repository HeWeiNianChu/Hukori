package com.hewei.hukori.ui

import androidx.compose.runtime.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.preference.ArrowPreference

@Composable internal fun GlobalClipboardFields(vm: HukoriViewModel, provider: String,
    values: Map<String, JsonElement>, change: (Map<String, JsonElement>) -> Unit) {
    val active by rememberUpdatedState(LocalHukoriContentActive.current && LocalEntryActive.current)
    val alive = remember { java.util.concurrent.atomic.AtomicBoolean(true) }
    DisposableEffect(Unit) { onDispose { alive.set(false) } }
    fun publish(next: Map<String, JsonElement>) { if (alive.get() && active) change(next) }
    val definition = requireNotNull(SystemControls.definition(provider))
    val effective = definition.parameters.associate { it.key to it.defaultValue } + values
    val editKey = LocalNodeEditKey.current
    val picker = LocalOpenApplicationFieldPicker.current
    val sets by vm.repo.applicationSets.collectAsState()
    fun text(key: String) = (effective[key] as? JsonPrimitive)?.content.orEmpty()
    fun update(key: String, value: String) = publish(values + (key to JsonPrimitive(value)))
    definition.parameters.forEach { field -> key(provider, field.key) {
        HukoriReveal(GlobalClipboardCapabilities.activeField(provider, field.key, effective), scene = HukoriDisclosureScene.DependentField) {
            when (field.key) {
                "windowType" -> FormPreferences {
                    val choices = listOf(2002, 2008, 2007, 2038, 2003, 2009, 2020, 2010)
                    CapabilityChoice("窗口类型", text(field.key), choices.map(Int::toString), { value ->
                        "${ScreenshotAction.windowTypes[value.toInt()] ?: "系统窗口"} / $value"
                    }) { update(field.key, it) }
                }
                "image" -> ClipboardImageField(text(field.key)) { update(field.key, it) }
                "packages" -> FormBlocks {
                    FormPreferences { PreferenceSurface {
                        ArrowPreference(title = "选择来源应用", summary = "已配置 ${text("packages").lines().count(String::isNotBlank)} 个应用",
                            onClick = { if (alive.get() && active) picker(editKey, "packages", true) })
                    } }
                    EditorField("包名 / 自动引用", text("packages"), multiline = true, reference = true, referenceKey = "packages") { update("packages", it) }
                }
                "applicationSetIds" -> FormPreferences {
                    val options = (ApplicationSetCapabilities.builtins.map { it.id to it.name } + sets.sets.map { it.id to it.name }).toMap()
                    MultiChoice(options, text(field.key).lines().filter(String::isNotBlank).toSet(), title = "来源应用集") {
                        update(field.key, it.joinToString("\n"))
                    }
                }
                else -> ParameterInputs(listOf(field), values, choiceLabel = { key, value -> clipboardChoiceLabel(key, value) }, change = ::publish)
            }
        }
    } }
    HintText(definition.description)
}

internal fun clipboardChoiceLabel(key: String, value: String): String = when (value) {
    "FOLLOW_SETTING" -> "跟随全局设置"; "PASTE_AND_CLOSE" -> "粘贴并关闭"; "COPY_AND_CLOSE" -> "复制并关闭"; "PASTE_KEEP_OPEN" -> "粘贴后保持打开"
    "BY_INDEX" -> "按序号"; "BY_ID" -> "按条目 ID"; "LATEST" -> "最新一条"; "SEARCH" -> "检索"
    "DEFAULT" -> "置顶优先"; "CHRONO" -> "按时间"; "PINNED" -> "仅置顶"; "UNPINNED" -> "仅非置顶"
    "EITHER" -> "写入或前台应用"; "SOURCE" -> "写入应用"; "FOREGROUND" -> "获取时前台应用"
    "DEDUPLICATE" -> "合并重复内容"; "ALWAYS_ADD" -> "始终新增"; "KEEP_LATEST" -> "保留最新"; "KEEP_PINNED_FIRST" -> "优先保留置顶"
    "PIN" -> "置顶"; "UNPIN" -> "取消置顶"; "TOGGLE" -> "切换"; "COPY" -> "仅复制"; "PASTE" -> "粘贴"
    "CLEAR_ALL" -> "全部删除（含置顶）"; "CLEAR_UNPINNED" -> "清空非置顶"; "MATCH" -> "按筛选条件"
    "MATCH_FIELDS" -> "匹配属性"; "EXISTS" -> "存在"; "NOT_EXISTS" -> "不存在"; "AT_LEAST_ONE" -> "至少一条"; "AT_LEAST_N" -> "至少指定条数"; "NONE" -> "不存在匹配"
    "RECENT" -> "最近"; "OLDER" -> "早于"; "NORMAL" -> "允许截图"; "SECURE" -> "防截屏"; "ALL" -> if (key == "textCombination") "全部匹配" else "全部"
    "TEXT" -> "文字"; "LINK" -> "链接"; "HTML" -> "富文本"; "IMAGE" -> "图片"; "MIXED" -> "多条目"
    "45", "55", "65" -> "$value%"
    else -> SystemControls.label(key, value)
}
