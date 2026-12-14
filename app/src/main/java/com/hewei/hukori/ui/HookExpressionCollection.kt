package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriDialogButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

@Composable internal fun HookExpressionLink(vm:HukoriViewModel,parent:String,trigger:TriggerInstance,open:(Route)->Unit) {
    val scope=rememberCoroutineScope();var busy by remember{mutableStateOf(false)}
    val active by rememberUpdatedState(LocalEntryActive.current && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
    CollectionLink("同步表达式",trigger.spec.hook?.expressions?.size ?: 0,trigger.editor.collections["hookExpressions"].orEmpty(),"collection_link_hookExpressions") {
        if(!busy){busy=true;scope.launch{try{
            openCollectionDraft(vm,parent,NodeFragment(CapabilityKind.TRIGGER,trigger=trigger),"hookExpressions",{active && vm.repo.edits.find(parent)?.closed==false}) {edit->open(Route.NodeCollection(edit.key,"hookExpressions"))}
        }catch(e:Exception){vm.postNotice(e.message.orEmpty())}finally{busy=false}}}
    }
}

@Composable internal fun HookExpressionCollectionPage(vm:HukoriViewModel,edit:NodeEditSession,route:Route.NodeCollection,back:()->Unit,open:(Route)->Unit) {
    val observed by edit.child.working.collectAsState()
    val trigger=observed.triggerInstances().first{it.id==edit.id}
    val hook=requireNotNull(trigger.spec.hook)
    val expressions=hook.expressions.mapIndexed{i,e->e.copy(editorId=e.editorId.ifBlank{"expression-$i"})}
    val rows=expressions.map{EditorCollections.Entry(it.editorId,Wire.json.encodeToJsonElement(it).jsonObject,EditorCollections.Type.EXPRESSION)}
    val scope=rememberCoroutineScope();var opening by remember{mutableStateOf(false)};var error by remember{mutableStateOf("")}
    val editorActions = rememberNodeEditorActions(edit, enabled = !opening, onFinished = { back() }, onError = { error = it })
    val busy = opening || editorActions.busy
    val ask by edit.confirmExit.collectAsState();val recovery by edit.child.recovery.collectAsState()
    val active by rememberUpdatedState(LocalEntryActive.current && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
    fun update(values:List<HookExpression>){if(!opening && editorActions.acceptsInput)edit.update(edit.value.copy(trigger=trigger.copy(spec=trigger.spec.copy(hook=hook.copy(expressions=values)))))}
    fun leave(){if(!opening)editorActions.leave()}
    fun save(){if(!opening)editorActions.finish(true)}
    fun item(id:String,new:HookExpression?=null){if(!opening && editorActions.acceptsInput){opening=true;scope.launch{try{
        openCollectionDraft(vm,edit.key,edit.value,"hookExpressions",{active && !edit.closed},prepare={child->
            if(new!=null)child.update(child.value.copy(trigger=trigger.copy(spec=trigger.spec.copy(hook=hook.copy(expressions=expressions+new)))))
        }) {child->open(Route.NodeCollection(child.key,"hookExpressions",id))}
    }catch(e:CancellationException){throw e}catch(e:Exception){if(active)error=e.message.orEmpty()}finally{opening=false}}}}
    LiveEditBackHandler(edit.child.working,{edit.modified},busy=busy,onBack=::leave)
    val overlay:@Composable ()->Unit={
        DiscardNodeDialog(
            ask && LocalEntryActive.current,
            { edit.confirmExit.value = false },
            discard = { if (!opening) editorActions.finish(false) },
            save = { edit.confirmExit.value = false; save() },
        )
        RecoveryDialog(recovery!=null,{scope.launch{edit.restoreRecovery()}},{scope.launch{edit.child.declineRecovery()}},recovery=recovery)
        FormOverlayDialog(show=error.isNotEmpty(),title="请检查配置",summary=error,onDismissRequest={error=""}){
            if (edit.modified) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    HukoriDialogButton("放弃修改", { error = ""; if (!opening) editorActions.finish(false) }, Modifier.weight(1f), destructive = true)
                    HukoriDialogButton("继续编辑", { error = "" }, Modifier.weight(1f), primary = true)
                }
            } else {
                HukoriDialogButton("继续编辑", { error = "" }, Modifier.fillMaxWidth(), primary = true)
            }
        }
    }
    val undo = com.hewei.hukori.ui.design.LocalHukoriUndo.current
    if(route.itemId.isBlank())CollectionListPage(trigger.editor.collections["hookExpressions"].orEmpty().ifBlank{"同步表达式"},"同步表达式",
        expressions.mapIndexed{i,e->ManagedRow(e.editorId,e.editor.name.ifBlank{"表达式 ${i+1}"},"MVEL / "+e.contextKey.ifBlank{"不保存结果"})},::leave,::save,
        add={val e=Wire.json.decodeFromJsonElement<HookExpression>(EditorCollections.newEntry(EditorCollections.Type.EXPRESSION,rows));item(e.editorId,e)},canAdd=rows.size<32,
        rename={if(!opening && editorActions.acceptsInput)edit.update(edit.value.copy(trigger=trigger.copy(editor=trigger.editor.copy(collections=trigger.editor.collections+("hookExpressions" to it)))))},
        edit={item(it)},copy={id->update(expressions+Wire.json.decodeFromJsonElement<HookExpression>(EditorCollections.duplicate(rows.first{it.id==id},rows)))},
        delete={id->
            val removedIndex = expressions.indexOfFirst { it.editorId == id }
            if (removedIndex >= 0) {
                val removedExpression = expressions[removedIndex]
                val label = removedExpression.editor.name.ifBlank { "表达式 ${removedIndex + 1}" }
                update(expressions.filterNot { it.editorId == id })
                undo?.showUndo("已删除「$label」", onUndo = {
                    if (!edit.closed) {
                        runCatching {
                            edit.child.transform { rule ->
                                rule.updateNode(edit.kind, edit.id) { current ->
                                    val currentTrigger = requireNotNull(current.trigger)
                                    val currentHook = currentTrigger.spec.hook ?: return@updateNode current
                                    val currentExprs = currentHook.expressions.mapIndexed { i, e -> e.copy(editorId = e.editorId.ifBlank { "expression-$i" }) }
                                    if (currentExprs.any { it.editorId == id }) current else {
                                        val nextExprs = currentExprs.toMutableList()
                                        nextExprs.add(removedIndex.coerceIn(0, nextExprs.size), removedExpression)
                                        current.copy(trigger = currentTrigger.copy(spec = currentTrigger.spec.copy(hook = currentHook.copy(expressions = nextExprs))))
                                    }
                                }
                            }
                        }
                    }
                })
            }
        },reorder={ids->update(ids.map{id->expressions.first{it.editorId==id}})},showRename=true,overlay=overlay)
    else {
        val index=expressions.indexOfFirst{it.editorId==route.itemId};val expression=expressions.getOrNull(index)
        PageList(expression?.editor?.name?.ifBlank{"同步表达式"} ?: "条目已移除",::leave,actions={com.hewei.hukori.ui.design.TopBarIconButton(onClick=::save,icon=com.hewei.hukori.ui.design.AppSymbols.Ok,contentDescription="保存表达式",modifier=androidx.compose.ui.Modifier.testTag("collection_item_save"))},overlay=overlay) {
            item { if(expression!=null)FormBlocks {
                EditorField("备注名称（可选）",expression.editor.name){if(it.length<=256)update(expressions.map{e->if(e.editorId==expression.editorId)e.copy(editor=e.editor.copy(name=it))else e})}
                EditorField("上下文变量",expression.contextKey){update(expressions.map{e->if(e.editorId==expression.editorId)e.copy(contextKey=it)else e})}
                CollectionLink("编辑 MVEL 表达式",1,preview=expression.expressionMVEL.take(100)){open(Route.ScriptEditor(edit.key,expressionIndex=index,triggerId=trigger.id))}
            } }
        }
    }
}
