package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun dictionaryKindLabel(kind: DictionaryKind): String = when (kind) {
    DictionaryKind.NULL -> "空值"
    DictionaryKind.STRING -> "文本"
    DictionaryKind.INT64 -> "整数"
    DictionaryKind.BOOLEAN -> "布尔"
    DictionaryKind.LIST -> "列表"
    DictionaryKind.DICTIONARY -> "子字典"
    DictionaryKind.OBJECT -> "对象"
}

@Composable internal fun DictionaryManagerPage(vm:HukoriViewModel,owner:String,name:String,stored:Boolean,seed:VariableValue?,saveDraft:(VariableValue)->Unit,back:()->Unit) {
    var entries by remember(owner,name){mutableStateOf(seed?.dictionary?.entries.orEmpty())}
    var revision by remember(owner,name){mutableStateOf<Long?>(null)}
    var refresh by remember{mutableIntStateOf(0)}
    var failure by remember{mutableStateOf("")}
    var loading by remember{mutableStateOf(stored)}
    var editing by remember{mutableStateOf<Pair<String,DictionaryValue>?>(null)}
    var query by remember{mutableStateOf("")}
    LaunchedEffect(owner,name,refresh) {
        if(stored)try {
            loading=true
            val rows=linkedMapOf<String,DictionaryValue>();var after="";var version:Long?=null
            do {
                val page=withContext(Dispatchers.IO){vm.repo.variableRequest(VariableRequest("dictionary.entries",owner,name,after=after))}
                require(version==null || version==page.revision){"字典正在变化，请刷新"}
                version=page.revision;rows+=page.entries;after=page.next
            }while(after.isNotEmpty())
            entries=rows;revision=version;failure=""
        }catch(e:CancellationException){throw e}catch(e:Exception){failure=e.message ?: "读取失败"}finally{loading=false}
    }
    suspend fun saveEntry(originalKey: String, newKey: String, node: DictionaryValue?) {
        val isCreate = originalKey.isEmpty()
        val isRename = !isCreate && node != null && newKey != originalKey
        if (stored) withContext(Dispatchers.IO) {
            if (isRename) {
                require(newKey !in entries) { "字典键已存在：$newKey" }
                val setReply = vm.repo.variableRequest(
                    VariableRequest(
                        "dictionary.setEntry",
                        owner,
                        name,
                        expectedRevision = revision,
                        key = newKey,
                        entry = node,
                        createOnly = true,
                    ),
                )
                vm.repo.variableRequest(
                    VariableRequest(
                        "dictionary.deleteEntry",
                        owner,
                        name,
                        expectedRevision = setReply.revision,
                        key = originalKey,
                    ),
                )
            } else {
                vm.repo.variableRequest(
                    VariableRequest(
                        if (node == null) "dictionary.deleteEntry" else "dictionary.setEntry",
                        owner,
                        name,
                        expectedRevision = revision,
                        key = newKey,
                        entry = node,
                        createOnly = isCreate,
                    ),
                )
            }
        } else {
            if (isCreate || isRename) check(newKey !in entries) { "字典键已存在：$newKey" }
            val updated = when {
                node == null -> entries - newKey
                isRename -> (entries - originalKey) + (newKey to node)
                else -> entries + (newKey to node)
            }
            val value = VariableValue(type = VariableType.DICTIONARY, dictionary = DictionaryValues.encode(updated), secret = seed?.secret == true)
            saveDraft(value)
            entries = updated
        }
        refresh++
    }
    val undo = com.hewei.hukori.ui.design.LocalHukoriUndo.current
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    var pendingDeletes by remember { mutableStateOf(emptySet<String>()) }
    OverlaySearchList("字典 / $name",query,{query=it},searchLabel="搜索键名",back=back,actions={
        EditorIcon("Add","添加条目",click={editing="" to DictionaryValue(DictionaryKind.STRING)})
        EditorIcon("Refresh","刷新字典",enabled=!loading,click={refresh++})
    }) { searching ->
        val activeQuery = if (searching) query else ""
        if (!searching) item{Card {
            BasicComponent(title=if(owner.isEmpty())"所有指令共享" else "仅此指令可以使用",summary="${entries.size - pendingDeletes.size} 个条目 / 修改后立即保存当前条目")
        }}
        if(loading)item{LoadingPlaceholder()}
        if(failure.isNotBlank())item{HintText(failure,true)}
        val visibleEntries = entries.filterKeys { it !in pendingDeletes && (activeQuery.isBlank() || it.contains(activeQuery, true)) }.toSortedMap()
        if (!loading && failure.isBlank() && visibleEntries.isEmpty()) {
            item {
                if (activeQuery.isNotBlank()) {
                    EmptyState("没有匹配的键", "尝试其他关键词", AppSymbols.Search)
                } else {
                    EmptyState("字典为空", "点击右上角 + 添加第一个键值对", AppSymbols.Data)
                }
            }
        }
        for((key,node) in visibleEntries) item(key=key){
            var menuOpen by remember(key) { mutableStateOf(false) }
            val preview = if (seed?.secret == true) "••••••" else when (node.kind) {
                DictionaryKind.NULL -> "空值"
                DictionaryKind.BOOLEAN -> if (node.scalar.equals("true", ignoreCase = true)) "真（true）" else "假（false）"
                DictionaryKind.OBJECT -> if (node.isSet) "实例 / ${node.objectClass}" else "对象未赋值 / ${node.objectClass}"
                DictionaryKind.DICTIONARY -> "${node.entries.size} 个键"
                DictionaryKind.LIST -> "${node.items.size} 个元素"
                else -> runCatching { DictionaryValues.json(node).toString() }.getOrDefault("")
            }
            val menuEntries = listOf(
                DropdownEntry(listOf(menuItem("编辑", AppSymbols.Edit) { editing = key to node })),
                DropdownEntry(listOf(menuItem("删除", AppSymbols.Delete) {
                    if (undo != null) {
                        pendingDeletes = pendingDeletes + key
                        undo.showUndo(
                            message = "已删除「$key」",
                            onUndo = { pendingDeletes = pendingDeletes - key },
                            onCommit = {
                                // Use ViewModel-scoped IO job so navigating away within the 5s undo window still commits deletion.
                                vm.work {
                                    try {
                                        saveEntry(key, key, null)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        val msg = e.message.orEmpty().ifBlank { "删除「$key」失败" }
                                        withContext(Dispatchers.Main) {
                                            if (alive) failure = msg else vm.postNotice(msg)
                                        }
                                    } finally {
                                        withContext(Dispatchers.Main) {
                                            if (alive) pendingDeletes = pendingDeletes - key
                                        }
                                    }
                                }
                            },
                        )
                    } else {
                        vm.work {
                            try {
                                saveEntry(key, key, null)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                val msg = e.message.orEmpty().ifBlank { "删除「$key」失败" }
                                withContext(Dispatchers.Main) {
                                    if (alive) failure = msg else vm.postNotice(msg)
                                }
                            }
                        }
                    }
                })),
            )
            Card(Modifier.animateItem()){
                BasicComponent(
                    title = key,
                    summary = "${dictionaryKindLabel(node.kind)} / ${preview.take(160)}",
                    onClick = { editing = key to node },
                    endActions = {
                        Box {
                            IconButton(onClick = { menuOpen = true }) {
                                Icon(AppSymbols.More, "$key 操作菜单", Modifier.size(22.dp), tint = MiuixTheme.colorScheme.onSurfaceVariantActions)
                            }
                            CommandPopup(menuOpen, { menuOpen = false }, menuEntries)
                        }
                    },
                )
            }
        }
    }
    RetainedPopup(editing){item,show,finished->
        DictionaryEntryDialog(item.first,item.second,show,{editing=null},finished){newKey,node->saveEntry(item.first,newKey,node)}
    }
}

@Composable private fun DictionaryEntryDialog(original:String,initial:DictionaryValue,show:Boolean,dismiss:()->Unit,finished:()->Unit,save:suspend(String,DictionaryValue)->Unit) {
    var key by remember(original){mutableStateOf(original)}
    var kind by remember(original){mutableStateOf(initial.kind)}
    var input by remember(original){mutableStateOf(if(initial.kind==DictionaryKind.NULL)"" else if(initial.kind==DictionaryKind.STRING)initial.scalar else runCatching{DictionaryValues.json(initial).toString()}.getOrDefault(""))}
    var error by remember{mutableStateOf("")};var saving by remember{mutableStateOf(false)}
    var clearObject by remember{mutableStateOf(false)}
    val scope=rememberCoroutineScope()
    val action=rememberPopupAction(show)
    val currentAction by rememberUpdatedState(action)
    val active by rememberUpdatedState(show && LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive=false } }
    fun acceptsInput()=alive && active && currentAction === action
    fun cancel() { if(acceptsInput() && !saving)action.execute(dismiss) }
    FormDialog(scrollHeader=true, show=show,title=if(original.isEmpty())"新增字典条目" else "编辑字典条目",onDismissRequest=::cancel,onDismissFinished=finished) {
        FormDialogBody(actions={Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            HukoriDialogButton("取消",::cancel,Modifier.weight(1f),enabled=!saving)
            HukoriDialogButton("保存",onClick={if(!acceptsInput() || saving)return@HukoriDialogButton;action.execute { saving=true;scope.launch {
                try {
                    if(!acceptsInput())return@launch
                    VariableValues.name(key)
                    if(kind==DictionaryKind.OBJECT && initial.kind==kind && initial.isSet && !clearObject && key == original){dismiss();return@launch}
                    val node=when(kind) {
                        DictionaryKind.NULL->DictionaryValue(kind)
                        DictionaryKind.STRING->DictionaryValue(kind,scalar=input)
                        DictionaryKind.INT64->DictionaryValue(kind,scalar=input.trim().toLong().toString())
                        DictionaryKind.BOOLEAN->DictionaryValue(kind,scalar=input.equals("true", ignoreCase = true).toString())
                        DictionaryKind.OBJECT->if (initial.kind == DictionaryKind.OBJECT && initial.isSet && !clearObject) initial else DictionaryValues.objectValue(null,initial.objectClass)
                        else->DictionaryValues.fromJson(input).also{require(it.kind==kind){"内容类型不符"}}
                    }
                    error="";save(key,node);if(acceptsInput())dismiss()
                }catch(e:CancellationException){throw e}catch(e:Exception){if(acceptsInput()){error=e.message ?: "保存失败";action.finish()}}finally{saving=false}
            }}},modifier=Modifier.weight(1f),enabled=!saving && !action.pending,primary=true)
        }}) {
            EditorField("键名",key){key=it}
            CapabilityChoice("类型",kind.name,DictionaryKind.entries.map{it.name},{ dictionaryKindLabel(DictionaryKind.valueOf(it)) }){
                kind=DictionaryKind.valueOf(it)
                input=when(kind){DictionaryKind.DICTIONARY->"{}";DictionaryKind.LIST->"[]";DictionaryKind.BOOLEAN->"false";DictionaryKind.INT64->"0";else->""}
            }
            HukoriReveal(kind==DictionaryKind.OBJECT, scene = HukoriDisclosureScene.DependentField) { FormBlocks {
                HintText(if(initial.isSet && initial.kind==DictionaryKind.OBJECT)"${initial.objectClass} / 实例由脚本保管" else "保存对象声明；由脚本写入实例。")
                if(initial.kind==DictionaryKind.OBJECT && initial.isSet)FormSwitchPreference(title="清除当前实例",checked=clearObject,onCheckedChange={clearObject=it})
            } }
            HukoriReveal(kind!=DictionaryKind.OBJECT && kind!=DictionaryKind.NULL, scene = HukoriDisclosureScene.DependentField) { FormBlocks {
                if(DictionaryValues.hasObjectDeclarations(initial))HintText("替换此条目的内容会释放其中的对象；其他键不受影响。")
                when (kind) {
                    DictionaryKind.BOOLEAN -> {
                        val checked = input.equals("true", ignoreCase = true)
                        FormSwitchPreference(
                            title = "布尔值",
                            summary = if (checked) "当前为真（true）" else "当前为假（false）",
                            checked = checked,
                            onCheckedChange = { input = it.toString() },
                        )
                    }
                    DictionaryKind.INT64 -> {
                        HukoriLabelledInputLayout(label = "整数值", modifier = Modifier.fillMaxWidth()) { geometry ->
                            HukoriTextField(
                                value = input,
                                onValueChange = { input = it },
                                modifier = Modifier.fillMaxWidth(),
                                label = "整数值",
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                geometry = geometry,
                            )
                        }
                    }
                    else -> EditorField(if(kind in listOf(DictionaryKind.DICTIONARY,DictionaryKind.LIST))"内容（JSON）" else "内容",input,multiline=true){input=it}
                }
            } }
            HukoriReveal(error.isNotBlank(), scene = HukoriDisclosureScene.ValidationMessage){HintText(error,true)}
        }
    }
}
