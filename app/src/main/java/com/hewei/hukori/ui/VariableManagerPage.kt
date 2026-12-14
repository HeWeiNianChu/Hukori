package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable internal fun VariableManagerPage(vm:HukoriViewModel,draftKey:String?,back:()->Unit) {
    val draft=if(draftKey!=null)rememberDraft(vm,draftKey){RuleDefinition()}else null
    val owner=draft?.rule?.id.orEmpty()
    var page by remember(owner){mutableStateOf(VariableReply())}
    var stored by remember(owner){mutableStateOf(draft==null)}
    var loading by remember(owner){mutableStateOf(true)}
    var failure by remember(owner){mutableStateOf("")}
    var refresh by remember{mutableIntStateOf(0)}
    var query by rememberSaveable{mutableStateOf("")}
    var editing by remember{mutableStateOf<Pair<String,VariableValue>?>(null)}
    var dictionary by rememberSaveable{mutableStateOf<String?>(null)}
    var renaming by remember{mutableStateOf<String?>(null)}
    var clearing by remember{mutableStateOf<String?>(null)}
    val generation by vm.repo.generation.collectAsState()
    LaunchedEffect(owner,refresh,generation) {
        try {
            val result=withContext(Dispatchers.IO) {
                val exists=if(draft==null)true else try{requireNotNull(vm.repo.client){"系统存储未连接"}.rule(owner);true}catch(e:com.hewei.hukori.store.StoreException){if(e.code=="not_found")false else throw e}
                if(exists)vm.repo.variablePage(owner,metadataOnly=true)else null
            }
            stored=result!=null
            page=result ?: VariableReply(draft!!.rule.parameters.mapValues{VariableValue(it.value)}+draft.rule.commandParameters)
            failure=""
        }catch(e:Exception){failure=e.message ?: "读取失败"}finally{loading=false}
    }
    LaunchedEffect(refresh,page.status.pendingCleanup,page.status.pendingWrites) {
        if(page.status.pendingCleanup>0 || page.status.pendingWrites>0){kotlinx.coroutines.delay(1000);refresh++}
    }
    fun mutate(operation:String,name:String,value:VariableValue?=null,next:String="",create:Boolean=false) {
        vm.work {
            if(stored)vm.repo.variableRequest(VariableRequest(operation,owner,name,next,value,
                expectedRevision=page.info[name]?.revision,createOnly=create))
            else withContext(Dispatchers.Main) {
                val before=draft!!.rule.parameters.mapValues{VariableValue(it.value)}+draft.rule.commandParameters
                val after=when(operation){
                    "define"->{require(!create || name !in before){"名称已存在"};before+(name to requireNotNull(value))}
                    "clear"->before+(name to VariableKind.of(before.getValue(name)).empty())
                    "delete"->before-name
                    "rename"->{require(next !in before){"名称已存在"};(before-name)+(next to before.getValue(name))}
                    else->error("操作无效")
                }
                draft.update(draft.rule.copy(parameters=emptyMap(),commandParameters=after));page=VariableReply(after)
            }
            withContext(Dispatchers.Main){refresh++}
        }
    }
    TransientBackHandler(dictionary!=null){dictionary=null;refresh++}
    com.hewei.hukori.ui.design.HukoriDirectorySwap(dictionary,backwards=dictionary==null) { shownDictionary ->
    if(shownDictionary!=null) {
        DictionaryManagerPage(vm,owner,shownDictionary,stored,page.values[shownDictionary],{value->
            val before=draft!!.rule.parameters.mapValues{VariableValue(it.value)}+draft.rule.commandParameters
            draft.update(draft.rule.copy(parameters=emptyMap(),commandParameters=before+(shownDictionary to value)))
            page=page.copy(values=before+(shownDictionary to value))
        }){dictionary=null;refresh++}
    } else {
    val undo = com.hewei.hukori.ui.design.LocalHukoriUndo.current
    val pendingDeleteKeys by vm.pendingDeleteVariableKeys.collectAsState()
    fun pendingKey(name: String) = "$owner:$name"
    fun openDictionaryAttributes(name: String, value: VariableValue, info: VariableInfo?) {
        if (!stored || !value.isSet || value.dictionary != null) {
            editing = name to value
            return
        }
        if ((info?.objectCount ?: 0) > 0) {
            vm.postNotice("包含运行中对象实例的字典请先清理对象后再编辑属性")
            return
        }
        vm.work {
            val entries = linkedMapOf<String, DictionaryValue>()
            var cursor = ""
            var expectedRevision = info?.revision
            do {
                val reply = vm.repo.variableRequest(VariableRequest("dictionary.entries", owner, name, after = cursor))
                check(expectedRevision == null || expectedRevision == reply.revision) { "字典已改变，请刷新后重试" }
                expectedRevision = reply.revision
                entries += reply.entries
                cursor = reply.next
            } while (cursor.isNotEmpty())
            val fullValue = value.copy(dictionary = DictionaryValue(DictionaryKind.DICTIONARY, entries = entries))
            withContext(Dispatchers.Main) { editing = name to fullValue }
        }
    }
    OverlaySearchList(if(draft==null)"全局变量" else "指令参数",query,{query=it},searchLabel="搜索名称或内容",back=back,actions={
        EditorIcon("Add",if(draft==null)"添加变量" else "添加参数",click={editing="" to VariableValue()})
    }, overlay = {
        val targetClear = clearing
        ConfirmDialog(
            show = targetClear != null,
            title = "清空变量值",
            summary = "将清空「${targetClear.orEmpty()}」的当前值并恢复为未赋值状态（变量定义会保留）。",
            dismiss = { clearing = null },
        ) {
            targetClear?.let { name ->
                mutate("clear", name)
                vm.postNotice("已清空「$name」")
            }
            clearing = null
        }
    }) { searching ->
        val activeQuery = if (searching) query else ""
        if (!searching) item { Card {
            BasicComponent(title=if(draft==null)"所有指令共享" else "仅此指令可以使用",summary=if(stored)"普通值持久保存 / 对象由系统端长期保管" else "保存指令后，参数才会交给系统端保管")
        } }
        if(page.status.saveError.isNotEmpty())item{HintText("保存失败：${page.status.saveError}",true)}
        
        for((name,error) in page.status.cleanupErrors)item{HintText("$name 清理失败：$error",true)}
        if(loading)item{LoadingPlaceholder()}
        if(failure.isNotBlank())item{HintText(failure,true)}
        val visibleEntries = page.values.filter {
            pendingKey(it.key) !in pendingDeleteKeys && (activeQuery.isBlank() || it.key.contains(activeQuery, true) || (!it.value.secret && it.value.type != VariableType.DICTIONARY && formatVariablePreview(it.value, page.info[it.key]).contains(activeQuery, true)))
        }
        if (!loading && failure.isBlank() && visibleEntries.isEmpty()) {
            item {
                if (activeQuery.isNotBlank()) {
                    EmptyState("没有匹配的变量", "试试其他名称或内容关键词", AppSymbols.Search)
                } else if (draft == null) {
                    EmptyState("暂无全局变量", "点击右上角 + 添加所有指令共享的持久变量", AppSymbols.Data)
                } else {
                    EmptyState("暂无指令参数", "点击右上角 + 添加仅属于当前指令的参数", AppSymbols.Data)
                }
            }
        }
        for((name,value) in visibleEntries) item(key=name){
            val info=page.info[name]
            var menuOpen by remember(name) { mutableStateOf(false) }
            val menuEntries = listOf(
                DropdownEntry(buildList {
                    add(menuItem(if (value.type == VariableType.DICTIONARY) "打开字典" else "编辑", AppSymbols.Edit) {
                        if (value.type == VariableType.DICTIONARY) dictionary = name else editing = name to value
                    })
                    if (value.type == VariableType.DICTIONARY) {
                        add(menuItem("编辑属性", AppSymbols.Settings) { openDictionaryAttributes(name, value, info) })
                        add(menuItem("重命名", AppSymbols.Replace) { renaming = name })
                    }
                    add(menuItem("清空值", AppSymbols.Clear) { clearing = name })
                }),
                DropdownEntry(listOf(
                    menuItem("删除", AppSymbols.Delete) {
                        if (draft != null && !stored) {
                            val snapshot = draft.rule
                            val pageSnapshot = page
                            mutate("delete", name)
                            undo?.showUndo("已删除「$name」", onUndo = {
                                if (!draft.session.closed) {
                                    draft.update(snapshot)
                                    page = pageSnapshot
                                }
                            })
                        } else if (undo != null) {
                            val key = pendingKey(name)
                            val expectedRevision = page.info[name]?.revision
                            vm.pendingDeleteVariableKeys.value = vm.pendingDeleteVariableKeys.value + key
                            undo.showUndo(
                                message = "已删除「$name」",
                                onUndo = { vm.pendingDeleteVariableKeys.value = vm.pendingDeleteVariableKeys.value - key },
                                onCommit = {
                                    vm.work {
                                        try {
                                            if (stored) {
                                                vm.repo.variableRequest(VariableRequest("delete", owner, name, expectedRevision = expectedRevision))
                                            }
                                            withContext(Dispatchers.Main) { refresh++ }
                                        } finally {
                                            vm.pendingDeleteVariableKeys.value = vm.pendingDeleteVariableKeys.value - key
                                        }
                                    }
                                },
                            )
                        } else {
                            mutate("delete", name)
                        }
                    },
                )),
            )
            Card(Modifier.animateItem()) {
                BasicComponent(
                    title = name,
                    summary = buildString {
                        append(variableKindDisplayName(VariableKind.of(value)))
                        append(if (value.isSet) " / 已赋值" else " / 未赋值")
                        if (value.secret) append(" / 敏感")
                        if (info != null) append(if (info.saved) " / 已保存" else " / 待保存")
                        append('\n')
                        append(formatVariablePreview(value, info))
                        if (info?.error?.isNotBlank() == true) {
                            append('\n')
                            append(info.error)
                        }
                    },
                    onClick = { if (value.type == VariableType.DICTIONARY) dictionary = name else editing = name to value },
                    endActions = {
                        Box {
                            IconButton(onClick = { menuOpen = true }) {
                                Icon(AppSymbols.More, "$name 操作菜单", Modifier.size(22.dp), tint = MiuixTheme.colorScheme.onSurfaceVariantActions)
                            }
                            CommandPopup(menuOpen, { menuOpen = false }, menuEntries)
                        }
                    },
                )
            }
        }
    }
    RetainedPopup(editing){item,show,finished->val (previous,value)=item
        VariableDialog(previous,value,{editing=null},show,finished){name,next->
            withContext(Dispatchers.IO) {
                if(stored) {
                    vm.repo.variableRequest(VariableRequest(if(previous.isEmpty())"define" else "edit",owner,
                        if(previous.isEmpty())name else previous,nextName=name,value=next,
                        expectedRevision=page.info[previous]?.revision,createOnly=previous.isEmpty()))
                }else withContext(Dispatchers.Main){
                    val before=draft!!.rule.parameters.mapValues{VariableValue(it.value)}+draft.rule.commandParameters
                    require(previous==name || name !in before){"名称已存在"}
                    draft.update(draft.rule.copy(parameters=emptyMap(),commandParameters=(before-previous)+(name to next)))
                }
                withContext(Dispatchers.Main){editing=null;refresh++}
            }
        }
    }
    RetainedPopup(renaming){previous,show,finished->
        var next by remember(previous){mutableStateOf(previous)}
        var saving by remember{mutableStateOf(false)}
        var error by remember{mutableStateOf("")}
        val scope=rememberCoroutineScope()
        val action=rememberPopupAction(show)
        val currentAction by rememberUpdatedState(action)
        val active by rememberUpdatedState(show && LocalEntryActive.current && LocalHukoriContentActive.current)
        var alive by remember { mutableStateOf(true) }
        DisposableEffect(Unit) { onDispose { alive=false } }
        fun acceptsInput()=alive && active && currentAction === action
        fun cancel() { if(acceptsInput() && !saving)action.execute { renaming=null } }
        FormDialog(scrollHeader=true, show=show,title="重命名字典",onDismissRequest=::cancel,onDismissFinished=finished) {
            FormDialogBody(actions={
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    com.hewei.hukori.ui.design.HukoriDialogButton("取消",::cancel,Modifier.weight(1f))
                    com.hewei.hukori.ui.design.HukoriDialogButton("确定",{if(acceptsInput() && !saving)action.execute { saving=true;scope.launch {
                        try {
                            if(!acceptsInput())return@launch
                            VariableValues.name(next)
                            if(next!=previous) {
                                if(stored)withContext(Dispatchers.IO){vm.repo.variableRequest(VariableRequest("rename",owner,previous,nextName=next,expectedRevision=page.info[previous]?.revision))}
                                else {
                                    val before=draft!!.rule.parameters.mapValues{VariableValue(it.value)}+draft.rule.commandParameters
                                    require(next !in before){"名称已存在"}
                                    draft.update(draft.rule.copy(parameters=emptyMap(),commandParameters=(before-previous)+(next to before.getValue(previous))))
                                }
                            }
                            if(acceptsInput()){renaming=null;refresh++}
                        }catch(e:CancellationException){throw e}catch(e:Exception){if(acceptsInput()){error=e.message ?: "重命名失败";action.finish()}}finally{saving=false}
                    }}},Modifier.weight(1f),enabled=!saving && !action.pending,primary=true)
                }
            }) {
                EditorField("名称",next){next=it}
                com.hewei.hukori.ui.design.HukoriReveal(error.isNotBlank(), scene = HukoriDisclosureScene.ValidationMessage){HintText(error,true)}
            }
        }
    }
    }
    }
}

internal fun variableKindDisplayName(kind: VariableKind): String = when (kind) {
    VariableKind.STRING -> "文本"
    VariableKind.STRING_LIST -> "文本列表"
    VariableKind.INT -> "整数"
    VariableKind.INT_LIST -> "整数列表"
    VariableKind.BOOLEAN -> "布尔"
    VariableKind.BOOLEAN_LIST -> "布尔列表"
    VariableKind.OBJECT -> "对象"
    VariableKind.DICTIONARY -> "字典"
}

internal fun formatVariablePreview(value: VariableValue, info: VariableInfo?): String = when {
    value.type == VariableType.OBJECT -> info?.objectClass?.ifBlank { "暂无对象实例" } ?: "暂无对象实例"
    value.secret -> "••••••"
    value.type == VariableType.DICTIONARY -> "${info?.entryCount ?: value.dictionary?.entries?.size ?: 0} 个条目 / ${info?.objectCount ?: 0} 个实例"
    !value.isSet -> "未赋值"
    value.items != null -> "[${value.items.orEmpty().joinToString(", ")}]".take(200)
    value.type == VariableType.BOOLEAN -> if (value.scalar.equals("true", ignoreCase = true)) "真（true）" else "假（false）"
    else -> value.scalar.ifEmpty { "（空文本）" }.take(200)
}
