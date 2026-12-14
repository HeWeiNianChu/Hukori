package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable internal fun ExecutionDomainWorkspace(
    vm: HukoriViewModel, edit: NodeEditSession, node: ScriptNode,
    groupId: String = "", back: () -> Unit, save: () -> Unit, busy: Boolean,
    open: (Route) -> Unit, overlay: @Composable () -> Unit,
    extraActions: (@Composable RowScope.() -> Unit)? = null,
    testBanner: (@Composable () -> Unit)? = null,
    onTestRun: ((RuleDefinition, Boolean) -> Unit)? = null,
) {
    val spec = remember(node) { ExecutionDomains.parse(node) }
    val kind = ExecutionDomains.kind(node)
    fun find(g: FlowCondition, path: String): Pair<FlowCondition,String>? =
        if(g.id == groupId || groupId.isEmpty() && path == "condition") g to path
        else g.children.firstNotNullOfOrNull { find(it,"$path/children/${it.id}") }
    val group = if(kind == CapabilityKind.CONDITION)find(spec.condition,"condition") else null
    val address = group?.let { "${it.second}/children" } ?: "actions"
    val target = InsertionTarget(kind,containerId=node.id,groupId=group?.first?.id.orEmpty())
    val observed = edit.child.working.collectAsState()
    val draft = remember(edit) { RuleDraft(edit.child,observed) }
    val scope = rememberCoroutineScope()
    var opening by remember { mutableStateOf(false) }
    var alive by remember { mutableStateOf(true) }
    var rename by remember { mutableStateOf<Triple<InsertionTarget,String,String>?>(null) }
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current && !busy)
    DisposableEffect(edit.key) { onDispose { alive=false } }
    val undo = LocalHukoriUndo.current
    fun change(transform: (ScriptNode) -> ScriptNode): Boolean {
        if(!alive || !active || edit.closed)return false
        return runCatching { edit.child.transform { rule -> rule.updateNode(kind,node.id) { it.copy(node=transform(requireNotNull(it.node))) } } }
            .onFailure { vm.postNotice(it.message ?: if (kind == CapabilityKind.ACTION) "动作组已改变" else "条件组已改变") }.isSuccess
    }
    fun removeWithTargetedUndo(label: String, remove: (ScriptNode) -> Pair<ScriptNode, (ScriptNode) -> ScriptNode>?) {
        if (!alive || !active || edit.closed) return
        var restoreFn: ((ScriptNode) -> ScriptNode)? = null
        val ok = change { owner ->
            val result = remove(owner) ?: return@change owner
            restoreFn = result.second
            result.first
        }
        val restore = restoreFn
        if (ok && restore != null) {
            undo?.showUndo("已删除「$label」", onUndo = {
                if (!edit.closed) {
                    runCatching {
                        edit.child.transform { rule ->
                            rule.updateNode(kind, node.id) { current ->
                                current.copy(node = restore(requireNotNull(current.node)))
                            }
                        }
                    }
                }
            })
        }
    }
    fun setSpec(transform: (ExecutionDomainSpec) -> ExecutionDomainSpec) { change { ExecutionDomains.withSpec(it,transform(ExecutionDomains.parse(it))) } }
    fun setGroup(mode: ConditionMode) = setSpec { value ->
        fun update(g: FlowCondition): FlowCondition = if(g.id==group?.first?.id)g.copy(mode=mode) else g.copy(children=g.children.map(::update))
        value.copy(condition=update(value.condition))
    }
    fun collection(item: String = "", order: Boolean = false) {
        if(opening || !alive || !active || edit.closed)return
        // Imported single-leaf roots are promoted before collection sorting/editing.
        val (normalized, path)=FlowEditorLists.collection(requireNotNull(edit.value.node),target)
        if(normalized!=edit.value.node)change { normalized }
        opening=true
        scope.launch {
            try { openCollectionDraft(vm,edit.key,edit.value,path,{ alive && active && !edit.closed }) {
                open(Route.NodeCollection(it.key,path,item,order))
            } } catch(t: CancellationException) { throw t }
            catch(t: Exception) { vm.postNotice(t.message ?: "无法打开草稿") }
            finally { opening=false }
        }
    }
    fun addConditionGroup() {
        if (opening || !alive || !active || edit.closed) return
        val newGroup = FlowCondition()
        val (normalized, path) = FlowEditorLists.collection(requireNotNull(edit.value.node), target)
        if (normalized != edit.value.node) change { normalized }
        opening = true
        scope.launch {
            try {
                openCollectionDraft(vm, edit.key, edit.value, path, { alive && active && !edit.closed }, prepare = { child ->
                    val current = requireNotNull(child.value.node)
                    val (base, resolvedPath) = FlowEditorLists.collection(current, target)
                    val existing = EditorCollections.entries(base, resolvedPath)
                    val updated = EditorCollections.set(base, resolvedPath, existing.map { it.value } + Wire.json.encodeToJsonElement(newGroup).jsonObject)
                    child.update(child.value.copy(node = updated))
                }) {
                    open(Route.NodeCollection(it.key, path, newGroup.id))
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Exception) {
                vm.postNotice(t.message ?: "无法创建条件组")
            } finally {
                opening = false
            }
        }
    }
    val rows = if(group!=null)FlowEditorLists.children(group.first).map { FlowListRow(it.node?.id ?: it.id,it.node,it.takeIf { g->g.node==null },it.editor.name) }
        else spec.actions.map { FlowListRow(it.id,it,null,it.editor.name) }
    val groupBreadcrumbs = remember(spec.condition, groupId) {
        if (groupId.isEmpty() || kind != CapabilityKind.CONDITION) emptyList()
        else {
            fun trace(current: FlowCondition, acc: List<String>): List<String>? {
                if (current.id == groupId) return acc
                return current.children.firstNotNullOfOrNull { child ->
                    trace(child, acc + child.editor.name.ifBlank { "子条件组" })
                }
            }
            trace(spec.condition, listOf("条件组")) ?: listOf("条件组", "子条件组")
        }
    }
    val pageTitle = if (groupId.isEmpty()) {
        if (kind == CapabilityKind.ACTION) "动作组" else "条件组"
    } else {
        group?.first?.editor?.name?.ifBlank { "子条件组" } ?: "子条件组"
    }
    HukoriPage(
        pageTitle,
        back,
        fixedTitle = true,
        bottom = {
            if (groupBreadcrumbs.isNotEmpty()) {
                Text(
                    text = groupBreadcrumbs.joinToString(" › "),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp).testTag("domain_group_breadcrumbs"),
                )
            }
        },
        actions = {
            extraActions?.invoke(this)
            EditorIcon("Check", "保存", enabled = !busy && !opening, tag = "node_config_save", click = save)
        },
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
            val side=((maxWidth-800.dp)/2).coerceAtLeast(12.dp)
            val list=rememberLazyListState()
            LazyColumn(state=list,modifier=Modifier.fillMaxSize().testTag("execution_domain_editor")
                .commandNodeSurfaces(list,MiuixTheme.colorScheme.surfaceContainer,side),
                contentPadding=PaddingValues(start=side,end=side,bottom=pageBottomInset+12.dp)) {
                if (testBanner != null) item("domain_test_banner") {
                    Box(Modifier.padding(bottom = 12.dp)) { testBanner() }
                }
                item("strategy") { FormBlocks(Modifier.padding(bottom=12.dp)) {
                    FormPreferences {
                        if(groupId.isEmpty()) CapabilityChoice("执行方式",spec.execution.name,FlowExecution.entries.map { it.name },
                            {if(it==FlowExecution.PARALLEL.name)"并发执行" else "顺序执行"}) { value -> setSpec { it.copy(execution=FlowExecution.valueOf(value)) } }
                        group?.let { (g,_) -> CapabilityChoice("匹配方式",g.mode.name,ConditionMode.entries.map { it.name },
                            {if(it==ConditionMode.ALL.name)"全部满足" else "任一满足"}) { setGroup(ConditionMode.valueOf(it)) } }
                    }
                    HintText(
                        if(spec.execution==FlowExecution.PARALLEL) "组内各项同时执行，全部完成后按列表顺序合并输出。"
                        else "组内各项按顺序依次执行，后项可使用前项的输出。",
                        modifier=Modifier.testTag("execution_domain_hint"),
                    )
                } }
                item("section:${target.kind}") {
                    CommandSectionTitle(if (kind == CapabilityKind.CONDITION) "条件" else "动作") {
                        if (kind == CapabilityKind.CONDITION) {
                            EditorIcon("AccountTree", "添加条件组", enabled = active && !opening && rows.size < 64, tag = "domain_add_group", click = ::addConditionGroup)
                        }
                        if (rows.size > 1) {
                            EditorIcon("Sort", "排序", enabled = active && !opening, click = { collection(order = true) })
                        }
                    }
                }
                flowNodeRows(vm,draft,target,address,rows,active && !opening,open,{change(it)},
                    { label, remove -> removeWithTargetedUndo(label, remove) },
                    { t,id,name->rename=Triple(t,id,name) },{collection(order=true)},{collection(it)}, onTestRun = onTestRun)
            }
        }
        RetainedPopup(rename) { request,visible,finished ->
            var text by rememberSaveable(request) { mutableStateOf(request.third) }
            var confirmDiscard by remember(request) { mutableStateOf(false) }
            val action=rememberPopupAction(visible)
            fun saveRename() {
                action.execute { change { FlowEditorLists.rename(it, request.first, request.second, text) }; rename = null }
            }
            fun requestDismiss() {
                if (text != request.third) confirmDiscard = true else action.execute { rename = null }
            }
            FormOverlayDialog(scrollHeader=true,show=visible,title="重命名",onDismissRequest=::requestDismiss,onDismissFinished={confirmDiscard=false;action.finish();finished()}) {
                FormDialogBody(actions={Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    HukoriDialogButton("取消",::requestDismiss,Modifier.weight(1f))
                    HukoriDialogButton("确定",::saveRename,Modifier.weight(1f),enabled=text.length<=256,primary=true)
                }}) { EditorField("名称",text) {text=it} }
            }
            FormOverlayDialog(
                show = confirmDiscard && visible,
                title = "放弃修改？",
                summary = "新名称尚未保存。",
                onDismissRequest = { confirmDiscard = false },
                renderInRootScaffold = false,
            ) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HukoriDialogButton("继续编辑", { confirmDiscard = false }, Modifier.fillMaxWidth(), primary = true)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        HukoriDialogButton("放弃修改", { confirmDiscard = false; action.execute { rename = null } }, Modifier.weight(1f), destructive = true)
                        HukoriDialogButton("保存", { confirmDiscard = false; if (text.length <= 256) saveRename() }, Modifier.weight(1f), enabled = text.length <= 256)
                    }
                }
            }
        }
        overlay()
    }
}
