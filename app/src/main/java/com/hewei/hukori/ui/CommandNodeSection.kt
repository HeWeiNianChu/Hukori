package com.hewei.hukori.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hewei.hukori.data.CommandClipboard
import com.hewei.hukori.data.fragment
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.*
import com.hewei.hukori.ui.design.AppSymbols
import com.hewei.hukori.ui.design.HukoriIconDropdownMenu
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun CapabilityKind.editorLabel() = when(this) {
    CapabilityKind.TRIGGER->"触发器"; CapabilityKind.CONDITION->"条件"; CapabilityKind.ACTION->"动作"
}

internal fun pasteNodes(vm: HukoriViewModel, draft: RuleDraft, target: InsertionTarget, open: (Route)->Unit) {
    val entries=CommandClipboard.matching(target.kind)
    if (entries.isEmpty()) {
        vm.notice.value = "暂无可粘贴的${target.kind.editorLabel()}"
    } else {
        pasteFragment(vm, draft.key, target, entries.first().fragment) {
            vm.notice.value = "已粘贴「${nodeTitle(entries.first().fragment, vm)}」"
        }
    }
}
internal fun pasteFragment(vm: HukoriViewModel, key: String, target: InsertionTarget, value: NodeFragment, done: ()->Unit) {
    vm.work {
        value.component?.let { vm.repo.capability(it) }
        withContext(Dispatchers.Main) {
            val session=checkNotNull(vm.repo.edits.find(key)) { "编辑会话已结束" }
            if (target.containerId.isNotBlank() && !NodeTree.canInsertPresentationFragment(session.working.value, target.containerId, value)) {
                vm.notice.value = "已达弹窗 / 通知嵌套层级上限，请使用「绑定已有指令」复用复杂流程。"
                return@withContext
            }
            session.transform { it.insertNode(target, value) }; done()
        }
    }
}

internal fun LazyListScope.commandNodeSection(
    vm: HukoriViewModel,
    draft: RuleDraft,
    kind: CapabilityKind,
    open: (Route)->Unit,
    rule: RuleDefinition,
    rows: List<CommandNodeVisual>,
    movingNodes: Boolean,
    onSort: ((CapabilityKind) -> Unit)? = null,
    onTestRun: ((RuleDefinition, Boolean) -> Unit)? = null,
) {
    val fragments=when(kind) {
        CapabilityKind.TRIGGER -> rule.triggerInstances().map { NodeFragment(kind,trigger=it) }
        CapabilityKind.CONDITION -> rule.conditions.map { NodeFragment(kind,node=it) }
        CapabilityKind.ACTION -> rule.actions.map { NodeFragment(kind,node=it) }
    }
    val label=kind.editorLabel()
    item(key="section:$kind") {
        CommandSectionTitle(if(kind==CapabilityKind.CONDITION)"条件（可选）" else label, Modifier.testTag("section_title_$kind")) {
            if (kind == CapabilityKind.TRIGGER && fragments.size > 1 && onSort != null) {
                IconButton(onClick = { onSort(CapabilityKind.TRIGGER) }, modifier = Modifier.testTag("trigger_sort_button")) {
                    Icon(controlIcon("material:Sort"), "排序触发器")
                }
            }
            // Removing the last condition must not also collapse the heading's icon-height slot.
            if(kind==CapabilityKind.CONDITION) Row(
                Modifier.heightIn(min = 40.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if(fragments.isNotEmpty()) {
                    val modeLabel = if (rule.conditionMode == ConditionMode.ALL) "全部满足" else "任一满足"
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(MiuixTheme.colorScheme.secondaryContainer)
                            .clickable {
                                val next = if (rule.conditionMode == ConditionMode.ALL) ConditionMode.ANY else ConditionMode.ALL
                                draft.update(draft.rule.copy(conditionMode = next))
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                            .testTag("condition_mode_toggle"),
                    ) {
                        Text(
                            text = modeLabel,
                            style = MiuixTheme.textStyles.footnote1,
                            fontWeight = FontWeight.Medium,
                            color = MiuixTheme.colorScheme.onSecondaryContainer,
                            maxLines = 1,
                        )
                    }
                    if (fragments.size > 1 && onSort != null) {
                        IconButton(onClick = { onSort(CapabilityKind.CONDITION) }, modifier = Modifier.testTag("condition_sort_button")) {
                            Icon(controlIcon("material:Sort"), "排序条件")
                        }
                    }
                }
            }
            if(kind==CapabilityKind.ACTION) {
                var show by remember { mutableStateOf(false) }
                Box {
                    IconButton(onClick={show=true},modifier=Modifier.testTag("action_section_menu")) { Icon(controlIcon("material:MoreVert"),"动作选项") }
                    CommandPopup(show,{show=false},listOf(DropdownEntry(buildList {
                        add(menuItem("执行动作",controlIcon("material:PlayArrow"),fragments.any{it.node?.enabled==true}) {
                            val snap = draft.rule.copy(name = draft.rule.name.ifBlank { "未命名测试指令" }).actionSnapshot()
                            if (onTestRun != null) onTestRun(snap, true) else vm.executions.run(snap, actionsOnly = true)
                        })
                        if (fragments.size > 1) {
                            add(menuItem("排序", controlIcon("material:Sort")) {
                                if (onSort != null) onSort(CapabilityKind.ACTION) else open(Route.ActionOrder(draft.key))
                            })
                        }
                        add(menuItem("动作记录",controlIcon("material:History")) {open(Route.Logs(rule.id,actionsOnly=true))})
                    })))
                }
            }
        }
    }
    itemsIndexed(rows,key={_,row->"$kind:${row.id}"},
        contentType={index,_->CommandNodeSurfacePart(kind,first=index==0)}) { _,row ->
        Box(if(movingNodes) Modifier.animateItem(fadeInSpec=null,fadeOutSpec=null,placementSpec=tween(CommandMotionMillis)) else Modifier) {
            AnimatedCommandNode(row) {
                CommandNodeRow(vm,draft,row.fragment,Modifier,open,interactive=!row.removing,onSort=onSort,onTestRun=onTestRun)
            }
        }
    }
    item(key="add:$kind",contentType=CommandNodeSurfacePart(kind,first=rows.isEmpty(),last=true)) {
        CommandAddNodes(vm,draft,InsertionTarget(kind),open)
    }
}

@Composable internal fun CommandAddNodes(vm: HukoriViewModel, draft: RuleDraft, target: InsertionTarget, open: (Route)->Unit, enabled: Boolean = true) {
        val kind=target.kind
        val label=kind.editorLabel()
        val clipboardEntries by CommandClipboard.entries.collectAsState()
        val matchingCount = remember(clipboardEntries, kind) { clipboardEntries.count { it.fragment.kind == kind } }
        Row(
            Modifier.fillMaxWidth().padding(16.dp).testTag("node_paste_area_$kind"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = { open(Route.Capabilities(kind, draft.key, insertion = target)) },
                enabled = enabled,
                modifier = Modifier.compactAddCapsule().testTag("add_node_$kind"),
                cornerRadius = 50.dp,
                minHeight = 0.dp,
                insideMargin = PaddingValues(horizontal = 16.dp),
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Icon(controlIcon("material:Add"), null, Modifier.size(20.dp))
                Spacer(Modifier.width(6.dp))
                Text("添加$label")
            }
            Button(
                onClick = { pasteNodes(vm, draft, target, open) },
                enabled = enabled && matchingCount > 0,
                modifier = Modifier.compactAddCapsule().alpha(if (matchingCount > 0) 1f else 0.55f).testTag("paste_node_$kind"),
                cornerRadius = 50.dp,
                minHeight = 0.dp,
                insideMargin = PaddingValues(horizontal = 14.dp),
            ) {
                Icon(controlIcon("material:ContentPaste"), null, Modifier.size(18.dp))
                Spacer(Modifier.width(5.dp))
                Text(if (matchingCount > 0) "粘贴 ($matchingCount)" else "粘贴")
            }
            if (matchingCount > 1) {
                IconButton(
                    onClick = { open(Route.Clipboard(kind, draft.key, target)) },
                    enabled = enabled,
                    modifier = Modifier.testTag("paste_history_$kind"),
                ) {
                    Icon(AppSymbols.RecentTasks, "从剪贴板历史选择", Modifier.size(20.dp))
                }
            }
        }
}

private data class NodeAnnotation(val field: String, val initial: String)

@Composable internal fun CommandNodeRow(
    vm: HukoriViewModel,
    draft: RuleDraft,
    fragment: NodeFragment,
    modifier: Modifier,
    open: (Route)->Unit,
    interactive: Boolean = true,
    target: InsertionTarget = InsertionTarget(fragment.kind),
    extraItems: List<DropdownItem> = emptyList(),
    onRemove: (() -> Unit)? = null,
    alias: String = "",
    onSort: ((CapabilityKind) -> Unit)? = null,
    onTestRun: ((RuleDefinition, Boolean) -> Unit)? = null,
) {
    val kind=fragment.kind; val node=fragment.node; val trigger=fragment.trigger
    val id=node?.id ?: trigger!!.id
    val enabled=node?.enabled ?: trigger!!.enabled
    val note=node?.note ?: trigger!!.note
    val definition by produceState<CapabilityDefinition?>(fragment.component?.let(vm.repo::cachedCapability),fragment.component?.key) {
        fragment.component?.let { ref->value=withContext(Dispatchers.IO){runCatching {vm.repo.capability(ref)}.getOrNull()} }
    }
    val title=definition?.name ?: if(trigger!=null)trigger.spec.title() else fragment.title
    val effectiveAlias = alias.ifBlank { node?.editor?.name.orEmpty().ifBlank { trigger?.editor?.name.orEmpty() } }
    val preview=remember(fragment, definition) {
        val def = definition
        if (trigger != null && (def == null || def.builtin)) {
            val spec = if (trigger.component != null && def?.trigger != null) {
                if (def.trigger!!.provider in KeyTriggers.ids) KeyTriggers.effectiveSpec(trigger) else def.trigger!!
            } else {
                trigger.spec
            }
            spec.summary()
        } else {
            fragment.configuredSummary(def)
        }
    }
    val icon=remember(fragment, definition) { fragment.icon(definition) }
    var show by remember(id) { mutableStateOf(false) }
    var annotation by remember(id) { mutableStateOf<NodeAnnotation?>(null) }
    var contextOpen by remember(id) { mutableStateOf(false) }
    val colors=MiuixTheme.colorScheme
    val undo = LocalHukoriUndo.current
    val titleColor by animateColorAsState(if(enabled)colors.onSurface else colors.onSurfaceVariantSummary.copy(alpha = 0.65f),label="nodeEnabled")
    val summaryColor=if(enabled)colors.onSurfaceVariantSummary else colors.onSurfaceVariantSummary.copy(alpha = 0.55f)
    val iconTint = if(enabled)colors.primary else colors.onSurfaceVariantSummary.copy(alpha = 0.55f)
    val decoration=if(enabled)TextDecoration.None else TextDecoration.LineThrough
    fun change(transform:(NodeFragment)->NodeFragment) { draft.update(draft.rule.updateNode(kind,id,transform)) }
    fun edit() { open(Route.CapabilityInstance(draft.key,id,kind)) }
    fun adjacent(after: Boolean) = target.copy(anchorId=id,after=after)
    fun performDelete() {
        if (onRemove != null) {
            onRemove()
            return
        }
        val currentRule = draft.rule
        val removedIndex = when (kind) {
            CapabilityKind.TRIGGER -> currentRule.triggerInstances().indexOfFirst { it.id == id }
            CapabilityKind.CONDITION -> currentRule.conditions.indexOfFirst { it.id == id }
            CapabilityKind.ACTION -> currentRule.actions.indexOfFirst { it.id == id }
        }
        if (removedIndex < 0) return
        val removedFragment = fragment
        val displayTitle = effectiveAlias.ifBlank { title }
        draft.session.transform { it.removeNode(kind, id) }
        undo?.showUndo("已删除「$displayTitle」", onUndo = {
            if (!draft.session.closed) {
                draft.session.transform { it.restoreNode(removedFragment, removedIndex) }
            }
        })
    }
    fun entries(): List<DropdownEntry> {
        val arrangeItems = mutableListOf<DropdownItem>()
        arrangeItems+=menuItem("在上方插入",controlIcon("material:VerticalAlignTop")) {open(Route.Capabilities(kind,draft.key,insertion=adjacent(false)))}
        arrangeItems+=menuItem("在下方插入",controlIcon("material:VerticalAlignBottom")) {open(Route.Capabilities(kind,draft.key,insertion=adjacent(true)))}
        arrangeItems+=menuItem("在上方粘贴",controlIcon("material:ContentPasteGo")) {pasteNodes(vm,draft,adjacent(false),open)}
        arrangeItems+=menuItem("在下方粘贴",controlIcon("material:ContentPaste")) {pasteNodes(vm,draft,adjacent(true),open)}
        if (CommandClipboard.matching(kind).isNotEmpty()) {
            arrangeItems+=menuItem("从剪贴板历史选择",AppSymbols.RecentTasks) {open(Route.Clipboard(kind,draft.key,adjacent(true)))}
        }
        arrangeItems+=menuItem("复制",AppSymbols.Copy) {CommandClipboard.copy(fragment);vm.notice.value="已复制到指令节点剪贴板"}
        if (target.containerId.isEmpty()) {
            arrangeItems+=menuItem("生成副本",AppSymbols.AddCircle) {
                runCatching { draft.session.transform { it.insertNode(adjacent(true), fragment) } }
                    .onFailure { vm.notice.value = it.message ?: "无法生成副本" }
            }
        }
        val manageItems = mutableListOf<DropdownItem>()
        manageItems+=menuItem("备注",controlIcon("material:StickyNote2")) {annotation=NodeAnnotation("备注",note)}
        if(kind==CapabilityKind.TRIGGER) manageItems+=menuItem("设置标签",controlIcon("material:Label")) {annotation=NodeAnnotation("标签",trigger!!.tag)}
        if(kind==CapabilityKind.CONDITION) {
            manageItems+=menuItem("取反",controlIcon("material:SwapHoriz"),selected=node!!.invert) {change {it.copy(node=it.node!!.copy(invert=!it.node!!.invert))}}
            manageItems+=menuItem("测试条件",controlIcon("material:PlayArrow")) {
                val snap = draft.rule.copy(name = draft.rule.name.ifBlank { "未命名测试指令" }).singleNodeSnapshot(CapabilityKind.CONDITION, node)
                if (onTestRun != null) onTestRun(snap, false) else vm.executions.run(snap, actionsOnly = false)
            }
        }
        if(kind==CapabilityKind.ACTION) {
            manageItems+=menuItem("执行",controlIcon("material:PlayArrow"),enabled) {
                val snap = draft.rule.copy(name = draft.rule.name.ifBlank { "未命名测试指令" }).singleNodeSnapshot(CapabilityKind.ACTION, node!!)
                if (onTestRun != null) onTestRun(snap, true) else vm.executions.run(snap, actionsOnly = true)
            }
        }
        if (target.containerId.isEmpty()) {
            val sectionCount = when (kind) {
                CapabilityKind.TRIGGER -> draft.rule.triggerInstances().size
                CapabilityKind.CONDITION -> draft.rule.conditions.size
                CapabilityKind.ACTION -> draft.rule.actions.size
            }
            if (sectionCount > 1 && (onSort != null || kind == CapabilityKind.ACTION)) {
                manageItems+=menuItem("排序",controlIcon("material:Sort")) {
                    if (onSort != null) onSort(kind) else open(Route.ActionOrder(draft.key))
                }
            }
        }
        manageItems+=extraItems
        manageItems+=menuItem(if(enabled)"停用" else "启用",if(enabled) AppSymbols.Pause else AppSymbols.Play, selected = !enabled) {
            change {it.copy(node=it.node?.copy(enabled=!it.node!!.enabled),trigger=it.trigger?.copy(enabled=!it.trigger!!.enabled))}
        }
        val dangerItems = listOf(
            menuItem("删除", AppSymbols.Delete) { performDelete() },
        )
        return listOf(DropdownEntry(arrangeItems), DropdownEntry(manageItems), DropdownEntry(dangerItems))
    }
    Row(modifier.fillMaxWidth().testTag("node_row_$id")
        .combinedClickable(enabled=interactive,onClick=::edit,onLongClick={show=true}).padding(horizontal=8.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            RuleIconGlyph(icon, tint = iconTint, size = 24.dp)
        }
        Column(Modifier.weight(1f).padding(horizontal=8.dp,vertical=6.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (node?.invert == true) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(colors.primaryContainer)
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                    ) {
                        Text(
                            text = "非",
                            style = MiuixTheme.textStyles.footnote2,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onPrimaryContainer,
                            maxLines = 1,
                        )
                    }
                }
                Text(
                    text = effectiveAlias.ifBlank { title },
                    style = MiuixTheme.textStyles.headline2,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = titleColor,
                    textDecoration = decoration,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!enabled) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(colors.surfaceVariant)
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                    ) {
                        Text(
                            text = "已停用",
                            style = MiuixTheme.textStyles.footnote2,
                            color = colors.onSurfaceVariantSummary,
                            maxLines = 1,
                        )
                    }
                }
            }
            val detail=if(effectiveAlias.isBlank())preview else listOf(title,preview).filter(String::isNotBlank).joinToString(" / ")
            if(detail.isNotBlank())Text(detail,style=MiuixTheme.textStyles.footnote1,maxLines=2,overflow=TextOverflow.Ellipsis,color=summaryColor,textDecoration=decoration)
            if(note.isNotBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(
                        controlIcon("material:StickyNote2"),
                        null,
                        Modifier.size(13.dp),
                        tint = if (enabled) colors.primary.copy(alpha = 0.72f) else colors.onSurfaceVariantSummary.copy(alpha = 0.5f),
                    )
                    Text(
                        text = note,
                        style = MiuixTheme.textStyles.footnote1,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        color = if (enabled) colors.onSurface.copy(alpha = 0.78f) else summaryColor,
                    )
                }
            }
            if(!trigger?.tag.isNullOrBlank())Text("#${trigger.tag}",style=MiuixTheme.textStyles.footnote1,color=summaryColor,textDecoration=decoration)
        }
        if(NodeContextRegistry.fields(fragment, definition).isNotEmpty()) {
            IconButton(onClick={contextOpen=true},enabled=interactive,modifier=Modifier.testTag("node_context_$id")) {
                Icon(controlIcon("material:DataObject"),"上下文变量",Modifier.size(22.dp))
            }
            Spacer(Modifier.width(1.dp).height(24.dp).background(colors.dividerLine))
        }
        Box {
            HukoriIconAction(
                icon = AppSymbols.More,
                label = "更多操作 $title",
                modifier = Modifier.testTag("node_menu_$id"),
                enabled = interactive,
                onClick = { show = true },
            )
            CommandPopup(show,{show=false},entries())
        }
    }
    NodeContextSheet(vm, fragment, definition, contextOpen, update={ next ->
        check(draft.rule.fragment(kind,id)==fragment) { "节点已在其他位置修改，请重新打开变量面板" }
        val candidate=draft.rule.updateNode(kind,id){next}
        if(target.containerId.isEmpty())ContextOutputNames.validateRule(candidate) else ContextOutputNames.validate(next,definition)
        draft.update(candidate)
    }) { contextOpen = false }
    RetainedPopup(annotation) { request,visible,finished ->
        var value by remember(request) { mutableStateOf(request.initial) }
        var confirmDiscard by remember(request) { mutableStateOf(false) }
        val action=rememberPopupAction(visible)
        val maximum=if(request.field=="标签")128 else 8192
        fun requestClose() {
            if (value != request.initial) confirmDiscard = true else action.execute { annotation = null }
        }
        FormOverlayDialog(scrollHeader=true, show=visible,title=request.field,onDismissRequest=::requestClose,onDismissFinished={confirmDiscard=false;action.finish();finished()}) {
            FormDialogBody(actions={
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    HukoriDialogButton("取消",::requestClose,Modifier.weight(1f))
                    HukoriDialogButton("保存",{
                        val text=value
                        if(action.execute {change { current->if(request.field=="标签")current.copy(trigger=current.trigger!!.copy(tag=text.trim()))
                            else current.copy(node=current.node?.copy(note=text),trigger=current.trigger?.copy(note=text)) }})annotation=null
                    },Modifier.weight(1f).testTag("node_annotation_save"),enabled=value.length<=maximum,primary=true)
                }
            }) {
                EditorField(request.field,value,multiline=request.field=="备注") {value=it}
            }
        }
        FormOverlayDialog(
            show = confirmDiscard && visible,
            title = "放弃修改？",
            summary = "本次修改尚未保存。",
            onDismissRequest = { confirmDiscard = false },
            renderInRootScaffold = false,
        ) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HukoriDialogButton("继续编辑", { confirmDiscard = false }, Modifier.fillMaxWidth(), primary = true)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    HukoriDialogButton("放弃修改", { confirmDiscard = false; action.execute { annotation = null } }, Modifier.weight(1f), destructive = true)
                    HukoriDialogButton("保存", {
                        confirmDiscard = false
                        val text = value
                        if (text.length <= maximum && action.execute {
                                change { current ->
                                    if (request.field == "标签") current.copy(trigger = current.trigger!!.copy(tag = text.trim()))
                                    else current.copy(node = current.node?.copy(note = text), trigger = current.trigger?.copy(note = text))
                                }
                            }) annotation = null
                    }, Modifier.weight(1f), enabled = value.length <= maximum)
                }
            }
        }
    }
}
