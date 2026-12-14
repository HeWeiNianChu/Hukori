package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.ArrowPreference
import java.util.UUID

/** Collection entry types that edit comfortably inside a bottom FormDialog without pushing a full page. */
internal fun usesQuickDialogEditor(type: EditorCollections.Type, node: ScriptNode, address: String): Boolean = when (type) {
    EditorCollections.Type.ITEM -> !(address == "items" && DialogCapabilities.providerOf(node) == DialogCapabilities.provider(DialogKind.MENU))
    EditorCollections.Type.INTENT_EXTRA,
    EditorCollections.Type.HTTP_FIELD,
    EditorCollections.Type.HTTP_OUTPUT,
    EditorCollections.Type.DOWNLOAD_OUTPUT -> true
    else -> false
}

/** Collection entry types that can be created quickly in a bottom FormDialog (including menu items). */
internal fun usesQuickAddDialog(type: EditorCollections.Type): Boolean = type in setOf(
    EditorCollections.Type.ITEM,
    EditorCollections.Type.INTENT_EXTRA,
    EditorCollections.Type.HTTP_FIELD,
    EditorCollections.Type.HTTP_OUTPUT,
    EditorCollections.Type.DOWNLOAD_OUTPUT,
)

@Composable private fun QuickDiscardConfirmDialog(
    show: Boolean,
    onKeep: () -> Unit,
    onDiscard: () -> Unit,
    onSave: (() -> Unit)? = null,
) {
    val action = rememberPopupAction(show)
    FormDialog(
        show = show,
        title = "放弃修改？",
        summary = "本次修改尚未保存。",
        onDismissRequest = { action.execute(onKeep) },
        onDismissFinished = action::finish,
    ) {
        if (onSave != null) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HukoriDialogButton("继续编辑", { action.execute(onKeep) }, Modifier.fillMaxWidth(), primary = true)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    HukoriDialogButton("放弃修改", { action.execute(onDiscard) }, Modifier.weight(1f), destructive = true)
                    HukoriDialogButton("保存", { action.execute(onSave) }, Modifier.weight(1f))
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HukoriDialogButton("放弃修改", { action.execute(onDiscard) }, Modifier.weight(1f), destructive = true)
                HukoriDialogButton("继续编辑", { action.execute(onKeep) }, Modifier.weight(1f), primary = true)
            }
        }
    }
}

internal data class QuickEntryDialogState(
    val id: String,
    val type: EditorCollections.Type,
    val initial: JsonObject,
    val isNew: Boolean,
)

/** In-place Miuix bottom dialog for lightweight collection entries (options, key-value pairs, outputs, extras). */
@Composable internal fun CollectionQuickEntryDialog(
    state: QuickEntryDialogState?,
    node: ScriptNode,
    address: String,
    onDismiss: () -> Unit,
    onConfirm: (QuickEntryDialogState, JsonObject) -> String?,
) {
    RetainedPopup(state) { request, visible, finished ->
        var working by remember(request.id, request.initial) { mutableStateOf(request.initial) }
        var error by remember(request.id) { mutableStateOf("") }
        var confirmDiscard by remember(request.id, request.initial) { mutableStateOf(false) }
        var alive by remember { mutableStateOf(true) }
        DisposableEffect(Unit) { onDispose { alive = false } }
        val active by rememberUpdatedState(visible && LocalEntryActive.current && LocalHukoriContentActive.current)
        val action = rememberPopupAction(visible && active)
        val currentAction by rememberUpdatedState(action)
        fun acceptsInput() = alive && active && currentAction === action
        fun requestClose() {
            if (!acceptsInput()) return
            if (working != request.initial) confirmDiscard = true else action.execute(onDismiss)
        }

        val title = (if (request.isNew) "新增" else "编辑") + request.type.title
        FormDialog(
            show = visible,
            title = title,
            scrollHeader = true,
            onDismissRequest = ::requestClose,
            onDismissFinished = { confirmDiscard = false; action.finish(); finished() },
        ) {
            FormDialogBody(
                actions = {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        HukoriDialogButton(
                            "取消",
                            ::requestClose,
                            Modifier.weight(1f).testTag("collection_quick_cancel"),
                        )
                        HukoriDialogButton(
                            "确定",
                            {
                                if (acceptsInput()) {
                                    if (request.type == EditorCollections.Type.ITEM && (working["title"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()) {
                                        error = "请输入选项名称"
                                        return@HukoriDialogButton
                                    }
                                    var failure: String? = null
                                    if (action.execute {
                                            failure = onConfirm(request, working)
                                            if (failure == null) onDismiss()
                                        }
                                    ) {
                                        failure?.let {
                                            action.finish()
                                            error = it
                                        }
                                    }
                                }
                            },
                            Modifier.weight(1f).testTag("collection_quick_confirm"),
                            primary = true,
                        )
                    }
                },
            ) {
                when (request.type) {
                    EditorCollections.Type.ITEM -> QuickDialogItemFields(working) { working = it; error = "" }
                    EditorCollections.Type.INTENT_EXTRA -> QuickIntentExtraFields(node.id, working) { working = it; error = "" }
                    EditorCollections.Type.HTTP_FIELD -> QuickHttpFieldFields(address, working) { working = it; error = "" }
                    EditorCollections.Type.HTTP_OUTPUT -> QuickHttpOutputFields(working) { working = it; error = "" }
                    EditorCollections.Type.DOWNLOAD_OUTPUT -> QuickDownloadOutputFields(working) { working = it; error = "" }
                    else -> Unit
                }
                HukoriReveal(error.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage) {
                    HintText(error, true)
                }
            }
        }
        QuickDiscardConfirmDialog(
            show = confirmDiscard && visible,
            onKeep = { confirmDiscard = false },
            onDiscard = { confirmDiscard = false; action.execute(onDismiss) },
            onSave = {
                confirmDiscard = false
                if (acceptsInput()) {
                    if (request.type == EditorCollections.Type.ITEM && (working["title"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()) {
                        error = "请输入选项名称"
                    } else {
                        var failure: String? = null
                        if (action.execute {
                                failure = onConfirm(request, working)
                                if (failure == null) onDismiss()
                            }
                        ) {
                            failure?.let {
                                action.finish()
                                error = it
                            }
                        }
                    }
                }
            },
        )
    }
}

@Composable private fun QuickDialogItemFields(value: JsonObject, change: (JsonObject) -> Unit) {
    val item = remember(value) { Wire.json.decodeFromJsonElement<DialogItem>(value) }
    fun set(next: DialogItem) = change(Wire.json.encodeToJsonElement(next).jsonObject)
    val hasAdvanced = remember(item.editorId) {
        item.icon.isNotBlank() || item.selected || !item.enabled ||
            (item.value != JsonNull && (item.value as? JsonPrimitive)?.contentOrNull != item.title)
    }
    FormBlocks {
        FormFields {
            EditorField(
                "名称",
                item.title,
                reference = true,
                referenceKey = "dialog.item.${item.editorId}.title",
            ) { nextTitle ->
                val syncedValue = if (item.value == JsonNull || (item.value as? JsonPrimitive)?.contentOrNull == item.title) {
                    if (nextTitle.isEmpty()) JsonNull else JsonPrimitive(nextTitle)
                } else {
                    item.value
                }
                set(item.copy(title = nextTitle, value = syncedValue))
            }
            EditorField(
                "描述（可选）",
                item.description,
                multiline = true,
                reference = true,
                referenceKey = "dialog.item.${item.editorId}.description",
            ) { set(item.copy(description = it)) }
        }
        FormSection("更多设置", initial = hasAdvanced) {
            FormBlocks {
                JsonValueField("返回值", item.value, "dialog.item.${item.editorId}.value") { set(item.copy(value = it)) }
                FormFields {
                    EditorField("图标（名称或 app://包名）", item.icon) { set(item.copy(icon = it)) }
                }
                FormPreferences {
                    FormSwitchPreference(title = "默认选中", checked = item.selected, onCheckedChange = { set(item.copy(selected = it)) })
                    FormSwitchPreference(title = "可选择", checked = item.enabled, onCheckedChange = { set(item.copy(enabled = it)) })
                }
            }
        }
    }
}

internal fun intentExtraTypeLabel(type: IntentExtraType): String = when (type) {
    IntentExtraType.STRING -> "文本 (String)"
    IntentExtraType.BOOLEAN -> "布尔值 (Boolean)"
    IntentExtraType.INT -> "整数 (Int)"
    IntentExtraType.LONG -> "长整数 (Long)"
    IntentExtraType.FLOAT -> "单精度小数 (Float)"
    IntentExtraType.DOUBLE -> "双精度小数 (Double)"
    IntentExtraType.STRING_ARRAY -> "文本数组 (String[])"
    IntentExtraType.BOOLEAN_ARRAY -> "布尔数组 (Boolean[])"
    IntentExtraType.INT_ARRAY -> "整数数组 (Int[])"
    IntentExtraType.LONG_ARRAY -> "长整数数组 (Long[])"
    IntentExtraType.FLOAT_ARRAY -> "单精度数组 (Float[])"
    IntentExtraType.DOUBLE_ARRAY -> "双精度数组 (Double[])"
}

@Composable private fun QuickIntentExtraFields(nodeId: String, value: JsonObject, change: (JsonObject) -> Unit) {
    val extra = remember(value) { Wire.json.decodeFromJsonElement<IntentExtra>(value) }
    fun set(next: IntentExtra) = change(Wire.json.encodeToJsonElement(next).jsonObject)
    FormBlocks {
        FormFields {
            EditorField("Extra 键", extra.key, reference = true, referenceKey = "intent.$nodeId.${extra.id}.key") { set(extra.copy(key = it)) }
        }
        FormPreferences {
            CapabilityChoice("值类型", extra.type.name, IntentExtraType.entries.map { it.name }, { intentExtraTypeLabel(IntentExtraType.valueOf(it)) }) {
                set(extra.copy(type = IntentExtraType.valueOf(it)))
            }
        }
        FormFields {
            EditorField("值 / 数组 JSON", extra.value, multiline = true, reference = true, referenceKey = "intent.$nodeId.${extra.id}.value") {
                set(extra.copy(value = it))
            }
        }
        HintText("数组使用 JSON 数组或完整列表引用。数值与 Boolean 会按所选类型校验；引用不会重复展开。")
    }
}

@Composable private fun QuickHttpFieldFields(address: String, value: JsonObject, change: (JsonObject) -> Unit) {
    val field = remember(value) { Wire.json.decodeFromJsonElement<HukoriHttpField>(value) }
    fun set(next: HukoriHttpField) = change(Wire.json.encodeToJsonElement(next).jsonObject)
    FormBlocks {
        FormFields {
            EditorField("字段名称", field.name, reference = true, referenceKey = "network.${field.id}.name") { set(field.copy(name = it)) }
            EditorField("字段值", field.value, reference = true, referenceKey = "network.${field.id}.value") { set(field.copy(value = it)) }
        }
        HukoriReveal(address.endsWith("headers"), scene = HukoriDisclosureScene.DependentField) {
            FormPreferences {
                FormSwitchPreference("敏感请求头 / 跨源重定向移除", field.sensitive, { set(field.copy(sensitive = it)) })
            }
        }
    }
}

@Composable private fun QuickHttpOutputFields(value: JsonObject, change: (JsonObject) -> Unit) {
    val output = remember(value) { Wire.json.decodeFromJsonElement<HukoriHttpOutput>(value) }
    fun set(next: HukoriHttpOutput) = change(Wire.json.encodeToJsonElement(next).jsonObject)
    FormBlocks {
        FormFields {
            EditorField("输出变量名", output.name) { set(output.copy(name = it)) }
        }
        FormPreferences {
            CapabilityChoice("响应字段", output.field.name, HukoriHttpOutputField.entries.map { it.name }, { HukoriHttpOutputField.valueOf(it).label }) {
                set(output.copy(field = HukoriHttpOutputField.valueOf(it)))
            }
        }
        HukoriReveal(output.field == HukoriHttpOutputField.JSON_POINTER, scene = HukoriDisclosureScene.FormSection) {
            FormBlocks {
                FormFields {
                    EditorField("JSON Pointer / 例如 /data/items/0/id", output.pointer) { set(output.copy(pointer = it)) }
                }
                HintText("空 Pointer 表示整个 JSON。斜线转义为 ~1，波浪号转义为 ~0；数组下标从 0 开始。")
            }
        }
        HukoriReveal(output.field in setOf(HukoriHttpOutputField.JSON_POINTER, HukoriHttpOutputField.JSON), scene = HukoriDisclosureScene.DependentField) {
            FormPreferences {
                FormSwitchPreference("提取失败时标记此请求失败", output.required, { set(output.copy(required = it)) })
            }
        }
    }
}

@Composable private fun QuickDownloadOutputFields(value: JsonObject, change: (JsonObject) -> Unit) {
    val output = remember(value) { Wire.json.decodeFromJsonElement<HukoriDownloadOutput>(value) }
    fun set(next: HukoriDownloadOutput) = change(Wire.json.encodeToJsonElement(next).jsonObject)
    FormBlocks {
        FormFields {
            EditorField("输出变量名", output.name) { set(output.copy(name = it)) }
        }
        FormPreferences {
            CapabilityChoice("任务字段", output.field.name, HukoriDownloadOutputField.entries.map { it.name }, { HukoriDownloadOutputField.valueOf(it).label }) {
                set(output.copy(field = HukoriDownloadOutputField.valueOf(it)))
            }
        }
    }
}

/** Batch quick-add dialog for list/choice/input options (one option per line: "名称" or "名称=返回值"). */
@Composable internal fun BulkDialogItemsDialog(
    show: Boolean,
    existingCount: Int,
    limit: Int,
    onDismiss: () -> Unit,
    onAddItems: (List<JsonObject>) -> Unit,
) {
    var text by rememberSaveable(show) { mutableStateOf("") }
    var error by remember(show) { mutableStateOf("") }
    var confirmDiscard by remember(show) { mutableStateOf(false) }
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    val active by rememberUpdatedState(show && LocalEntryActive.current && LocalHukoriContentActive.current)
    val action = rememberPopupAction(show && active)
    val currentAction by rememberUpdatedState(action)
    fun acceptsInput() = alive && active && currentAction === action
    fun requestClose() {
        if (!acceptsInput()) return
        if (text.isNotBlank()) confirmDiscard = true else action.execute(onDismiss)
    }

    FormDialog(
        show = show,
        title = "批量添加选项",
        summary = "每行一项，支持“名称”或“名称=返回值”格式。",
        scrollHeader = true,
        onDismissRequest = ::requestClose,
        onDismissFinished = { confirmDiscard = false; action.finish() },
    ) {
        FormDialogBody(
            actions = {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    HukoriDialogButton("取消", ::requestClose, Modifier.weight(1f))
                    HukoriDialogButton(
                        "添加",
                        {
                            if (acceptsInput()) {
                                val parsed = EditorCollections.parseBulkItems(text, existingCount)
                                when {
                                    parsed.isEmpty() -> error = "请至少输入一行选项"
                                    existingCount + parsed.size > limit -> error = "选项总数不能超过 $limit 项"
                                    else -> action.execute { onAddItems(parsed); onDismiss() }
                                }
                            }
                        },
                        Modifier.weight(1f).testTag("collection_bulk_confirm"),
                        primary = true,
                    )
                }
            },
        ) {
            FormFields {
                EditorField("选项列表（每行一项）", text, multiline = true) { text = it; error = "" }
            }
            HukoriReveal(error.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage) {
                HintText(error, true)
            }
        }
    }
    QuickDiscardConfirmDialog(
        show = confirmDiscard && show,
        onKeep = { confirmDiscard = false },
        onDiscard = { confirmDiscard = false; action.execute(onDismiss) },
    )
}

/** Searchable command binding editor for DialogActionStep(commandId = ...) used by dialog & notification follow-up steps. */
@Composable internal fun DialogCommandBindingDialog(
    vm: HukoriViewModel,
    step: DialogActionStep?,
    isNew: Boolean,
    notification: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (DialogActionStep) -> Unit,
) {
    RetainedPopup(step) { initial, visible, finished ->
        var working by remember(initial.editorId, initial) { mutableStateOf(initial) }
        var commands by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
        var pickerOpen by rememberSaveable(initial.editorId) { mutableStateOf(false) }
        var query by rememberSaveable(initial.editorId) { mutableStateOf("") }
        var searchExpanded by remember { mutableStateOf(false) }
        var error by remember(initial.editorId) { mutableStateOf("") }
        var confirmDiscard by remember(initial.editorId, initial) { mutableStateOf(false) }
        var alive by remember { mutableStateOf(true) }
        DisposableEffect(Unit) { onDispose { alive = false } }
        val active by rememberUpdatedState(visible && LocalEntryActive.current && LocalHukoriContentActive.current)
        val action = rememberPopupAction(visible && active)
        val currentAction by rememberUpdatedState(action)
        fun acceptsInput() = alive && active && currentAction === action
        fun requestClose() {
            if (pickerOpen) {
                pickerOpen = false
                return
            }
            if (!acceptsInput()) return
            if (working != initial) confirmDiscard = true else action.execute(onDismiss)
        }

        LaunchedEffect(visible) {
            if (visible) {
                commands = withContext(Dispatchers.IO) {
                    runCatching {
                        val q = com.hewei.hukori.store.proto.StoreProto.Query.newBuilder().setKind(1).setLimit(200).build()
                        vm.repo.queryAllIds(q).associateWith { vm.repo.getRule(it).name }
                    }.getOrDefault(emptyMap())
                }
            }
        }
        val matches = remember(commands, query) {
            commands.entries.filter { query.isBlank() || it.value.contains(query, true) || it.key.contains(query, true) }
        }

        FormDialog(
            show = visible,
            title = if (pickerOpen) "选择一键指令" else if (isNew) "绑定已有指令" else "编辑指令绑定",
            scrollHeader = true,
            onDismissRequest = ::requestClose,
            onDismissFinished = {
                pickerOpen = false
                confirmDiscard = false
                action.finish()
                finished()
            },
        ) {
            HukoriFormSwap(pickerOpen) { picking ->
                if (picking) {
                    FormDialogCandidateBody(
                        actions = {
                            HukoriDialogButton("返回", { pickerOpen = false }, Modifier.fillMaxWidth())
                        },
                        heading = {
                            AppSearchBar(
                                query = query,
                                onQueryChange = { if (acceptsInput()) query = it },
                                expanded = searchExpanded,
                                onExpandedChange = { if (acceptsInput()) searchExpanded = it },
                                label = "搜索一键指令",
                                onSearch = {},
                                onCancel = { if (acceptsInput()) { query = ""; searchExpanded = false } },
                            )
                        },
                    ) {
                        if (matches.isEmpty()) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                HintText(if (commands.isEmpty()) "暂无可用一键指令" else "没有匹配的指令")
                            }
                        } else {
                            LazyColumn(Modifier.fillMaxSize()) {
                                items(matches, key = { it.key }) { (id, name) ->
                                    PreferenceSurface {
                                        BasicComponent(
                                            title = name.ifBlank { id },
                                            onClick = {
                                                if (acceptsInput()) {
                                                    working = working.copy(commandId = id)
                                                    error = ""
                                                    pickerOpen = false
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    FormDialogBody(
                        actions = {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                HukoriDialogButton("取消", ::requestClose, Modifier.weight(1f))
                                HukoriDialogButton(
                                    "确定",
                                    {
                                        if (acceptsInput()) {
                                            if (working.commandId.isBlank() || working.commandId == "请选择指令") {
                                                error = "请选择要执行的一键指令"
                                            } else {
                                                action.execute { onConfirm(working); onDismiss() }
                                            }
                                        }
                                    },
                                    Modifier.weight(1f).testTag("dialog_command_binding_confirm"),
                                    primary = true,
                                )
                            }
                        },
                    ) {
                        FormBlocks {
                            val selectedName = commands[working.commandId]
                                ?: vm.repo.cachedRule(working.commandId)?.name?.takeIf(String::isNotBlank)
                                ?: working.commandId.takeIf { it.isNotBlank() && it != "请选择指令" }?.let { "已绑定指令" }
                                ?: "点击选择一键指令"
                            FormPreferences {
                                PreferenceSurface {
                                    ArrowPreference(
                                        title = "目标指令",
                                        summary = selectedName,
                                        onClick = { if (acceptsInput()) pickerOpen = true },
                                    )
                                }
                            }
                            CommandBindingMappingsEditor(
                                vm = vm,
                                commandId = working.commandId,
                                arguments = working.arguments,
                                returns = working.returns,
                                notification = notification,
                                onArgumentsChange = { working = working.copy(arguments = it) },
                                onReturnsChange = { working = working.copy(returns = it) },
                            )
                            HukoriReveal(error.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage) {
                                HintText(error, true)
                            }
                        }
                    }
                }
            }
        }
        QuickDiscardConfirmDialog(
            show = confirmDiscard && visible,
            onKeep = { confirmDiscard = false },
            onDiscard = { confirmDiscard = false; action.execute(onDismiss) },
            onSave = {
                confirmDiscard = false
                if (acceptsInput()) {
                    if (working.commandId.isBlank() || working.commandId == "请选择指令") {
                        error = "请先选择一个目标指令"
                    } else {
                        action.execute {
                            onConfirm(working)
                            onDismiss()
                        }
                    }
                }
            },
        )
    }
}

private fun bindingElementToText(element: JsonElement?): String = when {
    element == null || element == JsonNull -> ""
    element is JsonPrimitive && element.isString -> element.content
    else -> element.toString()
}

private fun bindingTextToElement(text: String, previous: JsonElement?): JsonElement {
    val trimmed = text.trim()
    val wasStructured = previous != null && previous !is JsonPrimitive
    if (wasStructured || trimmed.startsWith("{") || trimmed.startsWith("[")) {
        runCatching { Wire.json.parseToJsonElement(trimmed) }.getOrNull()?.let { return it }
    }
    return JsonPrimitive(text)
}

private data class CustomArgRow(val rowId: String, val key: String, val valueText: String)
private data class ReturnMappingRow(val rowId: String, val childVar: String, val parentVar: String)

/** Structured key-value editor for bound command arguments and return mappings (replaces fragile raw JsonValueField). */
@Composable internal fun CommandBindingMappingsEditor(
    vm: HukoriViewModel,
    commandId: String,
    arguments: Map<String, JsonElement>,
    returns: Map<String, String>,
    notification: Boolean,
    onArgumentsChange: (Map<String, JsonElement>) -> Unit,
    onReturnsChange: (Map<String, String>) -> Unit,
) {
    var targetRule by remember(commandId) { mutableStateOf(commandId.takeIf { it.isNotBlank() && it != "请选择指令" }?.let(vm.repo::cachedRule)) }
    LaunchedEffect(commandId) {
        if (commandId.isNotBlank() && commandId != "请选择指令") {
            targetRule = withContext(Dispatchers.IO) { runCatching { vm.repo.getRule(commandId) }.getOrNull() }
        } else {
            targetRule = null
        }
    }
    val declaredParams = remember(targetRule) {
        val out = linkedMapOf<String, String>()
        targetRule?.parameters?.forEach { (k, desc) -> out[k] = desc }
        targetRule?.commandParameters?.forEach { (k, v) -> if (k !in out) out[k] = v.type.name }
        out
    }
    val extraArgEntries = remember(arguments, declaredParams) {
        arguments.entries.filter { it.key !in declaredParams }
    }
    var customRows by remember(commandId) {
        mutableStateOf(
            extraArgEntries.map { (k, v) ->
                CustomArgRow(UUID.randomUUID().toString(), k, bindingElementToText(v))
            },
        )
    }
    LaunchedEffect(extraArgEntries) {
        val knownKeys = customRows.mapTo(mutableSetOf()) { it.key }
        val missing = extraArgEntries.filter { it.key !in knownKeys }
        if (missing.isNotEmpty()) {
            customRows = customRows + missing.map { (k, v) ->
                CustomArgRow(UUID.randomUUID().toString(), k, bindingElementToText(v))
            }
        }
    }
    fun emitArguments(rows: List<CustomArgRow>) {
        val nextMap = linkedMapOf<String, JsonElement>()
        declaredParams.keys.forEach { paramKey -> arguments[paramKey]?.let { nextMap[paramKey] = it } }
        val counts = rows.groupingBy { it.key }.eachCount()
        rows.forEach { row ->
            if (row.key.isNotBlank() && row.key !in declaredParams && (counts[row.key] ?: 0) == 1) {
                nextMap[row.key] = bindingTextToElement(row.valueText, arguments[row.key])
            }
        }
        onArgumentsChange(nextMap)
    }
    var returnRows by remember(commandId) {
        mutableStateOf(returns.entries.map { (k, v) -> ReturnMappingRow(UUID.randomUUID().toString(), k, v) })
    }
    LaunchedEffect(returns) {
        val knownPairs = returnRows.mapTo(mutableSetOf()) { it.childVar to it.parentVar }
        val missing = returns.entries.filter { (k, v) -> (k to v) !in knownPairs && returnRows.none { it.childVar == k } }
        if (missing.isNotEmpty()) {
            returnRows = returnRows + missing.map { (k, v) -> ReturnMappingRow(UUID.randomUUID().toString(), k, v) }
        }
    }
    fun emitReturns(rows: List<ReturnMappingRow>) {
        val counts = rows.groupingBy { it.childVar }.eachCount()
        val out = linkedMapOf<String, String>()
        rows.forEach { row ->
            if (row.childVar.isNotBlank() && row.parentVar.isNotBlank() && (counts[row.childVar] ?: 0) == 1) {
                out[row.childVar] = row.parentVar
            }
        }
        onReturnsChange(out)
    }
    val hasContent = arguments.isNotEmpty() || returns.isNotEmpty() || declaredParams.isNotEmpty()
    var mappingsExpanded by rememberSaveable(commandId) { mutableStateOf(hasContent) }
    LaunchedEffect(declaredParams.isNotEmpty()) {
        if (declaredParams.isNotEmpty()) mappingsExpanded = true
    }
    FormSection(
        title = "参数与结果映射",
        initial = hasContent,
        expanded = mappingsExpanded,
        onExpandedChange = { mappingsExpanded = it },
    ) {
        FormBlocks {
            if (declaredParams.isNotEmpty()) {
                MetaText("目标指令声明的参数")
                FormFields {
                    declaredParams.forEach { (paramKey, hint) ->
                        val label = if (hint.isNotBlank()) "$paramKey（$hint）" else paramKey
                        val currentValue = bindingElementToText(arguments[paramKey])
                        EditorField(
                            label = label,
                            value = currentValue,
                            reference = true,
                            referenceKey = "binding.arg.$commandId.$paramKey",
                        ) { next ->
                            if (next.isEmpty()) {
                                onArgumentsChange(arguments - paramKey)
                            } else {
                                onArgumentsChange(arguments + (paramKey to bindingTextToElement(next, arguments[paramKey])))
                            }
                        }
                    }
                }
            }
            if (customRows.isNotEmpty()) {
                MetaText("自定义参数")
                val keyCounts = remember(customRows) { customRows.groupingBy { it.key }.eachCount() }
                FormBlocks {
                    customRows.forEach { row ->
                        key(row.rowId) {
                            val duplicate = row.key.isNotBlank() && (row.key in declaredParams || (keyCounts[row.key] ?: 0) > 1)
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    EditorField("参数名", row.key) { nextKey ->
                                        val trimmed = nextKey.trim()
                                        val updated = customRows.map { if (it.rowId == row.rowId) it.copy(key = trimmed) else it }
                                        customRows = updated
                                        emitArguments(updated)
                                    }
                                    if (duplicate) {
                                        HintText("参数名「${row.key}」重复，修改后生效", true)
                                    }
                                    EditorField(
                                        label = "参数值",
                                        value = row.valueText,
                                        reference = true,
                                        referenceKey = "binding.custom.$commandId.${row.rowId}",
                                    ) { nextVal ->
                                        val updated = customRows.map { if (it.rowId == row.rowId) it.copy(valueText = nextVal) else it }
                                        customRows = updated
                                        emitArguments(updated)
                                    }
                                }
                                EditorIcon("Delete", "删除参数") {
                                    val updated = customRows.filterNot { it.rowId == row.rowId }
                                    customRows = updated
                                    emitArguments(updated)
                                }
                            }
                        }
                    }
                }
            }
            Button(
                onClick = {
                    val existingKeys = customRows.mapTo(mutableSetOf()) { it.key }
                    val newKey = generateSequence(1) { it + 1 }.map { "arg$it" }.first { it !in declaredParams && it !in existingKeys && it !in arguments }
                    val updated = customRows + CustomArgRow(UUID.randomUUID().toString(), newKey, "")
                    customRows = updated
                    emitArguments(updated)
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("添加自定义参数")
            }
            if (!notification) {
                if (returnRows.isNotEmpty()) {
                    MetaText("结果映射（子链变量 -> 父链变量）")
                    val childCounts = remember(returnRows) { returnRows.groupingBy { it.childVar }.eachCount() }
                    FormBlocks {
                        returnRows.forEach { row ->
                            key(row.rowId) {
                                val duplicate = row.childVar.isNotBlank() && (childCounts[row.childVar] ?: 0) > 1
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        EditorField("子链变量名", row.childVar) { nextChild ->
                                            val updated = returnRows.map { if (it.rowId == row.rowId) it.copy(childVar = nextChild.trim()) else it }
                                            returnRows = updated
                                            emitReturns(updated)
                                        }
                                        if (duplicate) {
                                            HintText("子链变量「${row.childVar}」重复，修改后生效", true)
                                        }
                                        EditorField("父链变量名", row.parentVar) { nextParent ->
                                            val updated = returnRows.map { if (it.rowId == row.rowId) it.copy(parentVar = nextParent.trim()) else it }
                                            returnRows = updated
                                            emitReturns(updated)
                                        }
                                    }
                                    EditorIcon("Delete", "删除结果映射") {
                                        val updated = returnRows.filterNot { it.rowId == row.rowId }
                                        returnRows = updated
                                        emitReturns(updated)
                                    }
                                }
                            }
                        }
                    }
                }
                Button(
                    onClick = { returnRows = returnRows + ReturnMappingRow(UUID.randomUUID().toString(), "", "") },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("添加结果映射")
                }
            }
        }
    }
}
