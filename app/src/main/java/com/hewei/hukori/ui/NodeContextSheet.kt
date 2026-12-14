package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.*
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.glass.GlassBottomSheetDefaults
import top.yukonga.miuix.kmp.glass.GlassCard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.overlay.OverlayBottomSheet
import top.yukonga.miuix.kmp.layout.SheetMotion
import top.yukonga.miuix.kmp.squircle.squircleBackground
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType

@Composable internal fun TypeBadge(type: String) {
    Text(type, Modifier.squircleBackground(MiuixTheme.colorScheme.primaryContainer, 8.dp).padding(horizontal=8.dp,vertical=4.dp),
        style=MiuixTheme.textStyles.footnote1,color=MiuixTheme.colorScheme.onPrimaryContainer)
}

private val commonSystemContextKeys = setOf(
    "eventTime", "timestamp", "triggerId", "triggerTag", "triggerProvider",
    "ruleId", "ruleName", "executionId", "userId", "displayId", "uid", "appId", "processName",
)

@Composable internal fun NodeContextSheet(vm: HukoriViewModel, fragment: NodeFragment, definition: CapabilityDefinition?,
    show: Boolean, update: (NodeFragment) -> Unit = {}, dismiss: () -> Unit) {
    val fields = remember(fragment, definition) { NodeContextRegistry.fields(fragment, definition) }
    var editing by remember { mutableStateOf<ContextFieldDescriptor?>(null) }
    var query by remember { mutableStateOf("") }
    var searchExpanded by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val active by rememberUpdatedState(show && LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    LaunchedEffect(show) { if (!show) { editing = null; query = ""; searchExpanded = false } }
    val glass = rememberPopupGlass(show)
    val sheetBackdrop = if (glass) glassBackdrop(LocalOverlayBackdrop.current, usesGlass = true) else null
    fun close() { editing = null; dismiss() }
    fun copyText(label: String, text: String) {
        if (!active || !alive) return
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText(label, text))
        vm.notice.value = "已复制 $text"
    }
    val filteredFields = remember(fields, query) {
        val q = query.trim()
        if (q.isEmpty()) fields else fields.filter {
            it.key.contains(q, true) || it.expression.contains(q, true) ||
                it.description.contains(q, true) || it.type.contains(q, true)
        }
    }
    val (primaryFields, systemFields) = remember(filteredFields, query) {
        if (query.isNotBlank() || filteredFields.size <= 4) filteredFields to emptyList()
        else {
            val sys = filteredFields.filter { it.key in commonSystemContextKeys }
            val main = filteredFields.filter { it.key !in commonSystemContextKeys }
            if (main.isEmpty()) filteredFields to emptyList() else main to sys
        }
    }
    @Composable fun FieldCard(field: ContextFieldDescriptor) {
        val itemContent: @Composable ColumnScope.() -> Unit = {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(field.expression, Modifier.weight(1f), style = MiuixTheme.textStyles.headline1)
                    TypeBadge(field.type)
                    if (field.editor != ContextNameEditor.INLINE) IconButton(onClick = { if (active && alive) editing = field }, modifier = Modifier.size(48.dp).testTag("edit_context_${field.key}")) {
                        Icon(AppSymbols.Edit, "编辑 ${field.key}", Modifier.size(22.dp))
                    }
                }
                field.description.split("\n\n").forEach { MetaText(it) }
                if (field.nullable) MetaText("可为空")
                if (field.example.isNotEmpty()) MetaText("示例：${field.example}")
                if (field.editor == ContextNameEditor.INLINE) MetaText("变量名称在对应输入字段中编辑")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { copyText(field.key, field.expression) },
                        modifier = Modifier.weight(1f).testTag("copy_template_${field.key}"),
                    ) {
                        Text("复制模板", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Button(
                        onClick = { copyText(field.key, field.key) },
                        modifier = Modifier.weight(1f).testTag("copy_script_${field.key}"),
                    ) {
                        Text("复制脚本名", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        if (glass) {
            GlassCard(
                modifier = Modifier.fillMaxWidth().testTag("context_${field.key}").clickable { copyText(field.key, field.expression) },
                pressFeedbackType = PressFeedbackType.Sink,
                showIndication = true,
                content = itemContent,
            )
        } else {
            Card(
                modifier = Modifier.fillMaxWidth().testTag("context_${field.key}").clickable { copyText(field.key, field.expression) },
                pressFeedbackType = PressFeedbackType.Sink,
                showIndication = true,
                content = itemContent,
            )
        }
    }
    val sheetBody: @Composable (PaddingValues) -> Unit = { innerPadding ->
        CompositionLocalProvider(LocalDialogDescription provides true,
            LocalHukoriGlassInputSurface provides (sheetBackdrop != null),
            LocalPreferenceContainer provides PreferenceContainer.NONE,
            LocalHukoriContentActive provides active) {
            Column(Modifier.fillMaxWidth().padding(innerPadding).hukoriContentInteraction(active).navigationBarsPadding().padding(bottom=24.dp)) {
                if (fields.size > 3) {
                    AppSearchBar(
                        query = query,
                        onQueryChange = { if (active && alive) query = it },
                        expanded = searchExpanded,
                        onExpandedChange = { if (active && alive) searchExpanded = it },
                        label = "搜索变量名或说明",
                        onSearch = {},
                        onCancel = { if (active && alive) { query = ""; searchExpanded = false } },
                        modifier = Modifier.padding(bottom = 10.dp),
                        inputModifier = Modifier.testTag("node_context_search"),
                    )
                }
                Column(Modifier.weight(1f,fill=false).verticalScroll(rememberScrollState()).testTag("node_context_fields"),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    HintText("文本字段使用 {变量名}，JS/MVEL 脚本直接使用变量名可保留原始类型。\n\n" +
                        if(fragment.kind==CapabilityKind.TRIGGER) "变量由本次命中的触发器提供，可空字段取决于事件信息。" else "变量在成功执行后提供给后续步骤。")
                    if (filteredFields.isEmpty()) {
                        HintText("没有匹配的上下文变量")
                    } else {
                        primaryFields.forEach { FieldCard(it) }
                        if (systemFields.isNotEmpty()) {
                            FormSection("通用系统字段（${systemFields.size}）", initial = false) {
                                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    systemFields.forEach { FieldCard(it) }
                                }
                            }
                        }
                    }
                }
                HukoriDialogButton("关闭", ::close, Modifier.fillMaxWidth().padding(top = 12.dp))
            }
        }
    }
    if (glass) {
        GlassBottomSheet(
            onDismissRequest = ::close,
            show = show,
            backdrop = sheetBackdrop,
            title = "上下文变量",
            stroke = glassStroke(GlassBottomSheetDefaults.stroke(), usesGlass = true),
            content = sheetBody,
        )
    } else {
        OverlayBottomSheet(
            motion = SheetMotion.Default,
            surface = null,
            show = show,
            title = "上下文变量",
            onDismissRequest = ::close,
        ) {
            sheetBody(PaddingValues(0.dp))
        }
    }
    RetainedPopup(editing.takeIf { show }) { field, visible, finished ->
        var name by remember(field) { mutableStateOf(field.key) }
        var error by remember(field) { mutableStateOf("") }
        val action = rememberPopupAction(visible && show)
        val currentAction by rememberUpdatedState(action)
        var renameAlive by remember { mutableStateOf(true) }
        DisposableEffect(Unit) { onDispose { renameAlive = false } }
        FormDialog(scrollHeader=true, show=visible && show,title="变量名称",summary="留空恢复默认名称。改名后请检查已有引用，脚本和文本不会自动修改。",
            onDismissRequest={editing=null},onDismissFinished={action.finish();finished()}) {
            FormDialogBody(actions={
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    HukoriDialogButton("取消",{editing=null},Modifier.weight(1f))
                    HukoriDialogButton("确定",{
                        if (active && alive && renameAlive && visible && editing == field && currentAction === action) {
                            runCatching { action.execute { ContextOutputNames.rename(fragment,field,name,definition).also(update) } }
                                .onSuccess { editing = null }.onFailure { error = it.message ?: "保存失败，修改仍保留" }
                        }
                    },Modifier.weight(1f),primary=true)
                }
            }) {
                EditorField("名称",name){name=it;error=""}
                com.hewei.hukori.ui.design.HukoriReveal(error.isNotBlank(), scene = HukoriDisclosureScene.ValidationMessage){HintText(error,true)}
            }
        }
    }
}
