package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.AppSymbols
import com.hewei.hukori.ui.design.HukoriDialogButton
import com.hewei.hukori.ui.design.HukoriDisclosureScene
import com.hewei.hukori.ui.design.HukoriReveal
import com.hewei.hukori.ui.design.TopBarIconButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Trigger collections use their own typed adapter and the existing isolated node drafts. */
@Composable internal fun KeyCollectionPage(vm:HukoriViewModel,edit:NodeEditSession,route:Route.NodeCollection,back:()->Unit,open:(Route)->Unit) {
    val observed by edit.child.working.collectAsState()
    val trigger=observed.triggerInstances().first{it.id==edit.id}
    val type=EditorCollections.type(trigger,route.address)
    val rows=EditorCollections.entries(trigger,route.address)
    val scope=rememberCoroutineScope()
    var alive by remember{mutableStateOf(true)}
    DisposableEffect(Unit){onDispose{alive=false}}
    val active by rememberUpdatedState(LocalEntryActive.current && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
    var opening by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf("")}
    val editorActions = rememberNodeEditorActions(edit, enabled = !opening, onFinished = { back() }, onError = { error = it })
    val busy = opening || editorActions.busy
    val ask by edit.confirmExit.collectAsState()
    val recovery by edit.child.recovery.collectAsState()
    fun update(value:TriggerInstance) {if(!opening && editorActions.acceptsInput)edit.update(edit.value.copy(trigger=value))}
    fun attempt(work:()->Unit) {if(!opening && editorActions.acceptsInput)runCatching(work).onFailure{error=it.message ?: "修改失败"}}
    fun change(id:String,value:JsonObject)=attempt{update(EditorCollections.update(trigger,route.address,id,value))}
    fun replace(values:List<JsonObject>)=attempt{update(EditorCollections.set(trigger,route.address,values))}
    fun leave() { if(!opening)editorActions.leave() }
    fun save() { if(!opening)editorActions.finish(true) }
    fun item(id:String,new:JsonObject?=null) {if(!opening && editorActions.acceptsInput){opening=true;scope.launch{try{
        openCollectionDraft(vm,edit.key,edit.value,route.address,{alive && active && !edit.closed},prepare={child->
            if(new!=null)child.update(child.value.copy(trigger=EditorCollections.set(trigger,route.address,rows.map{it.value}+new)))
        }) {child->open(Route.NodeCollection(child.key,route.address,id))}
    }catch(e:CancellationException){throw e}catch(e:Exception){if(alive && active)error=e.message ?: "无法编辑按键"}finally{opening=false}}}}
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
    CompositionLocalProvider(LocalNodeEditKey provides edit.key,LocalNodeNavigate provides open,LocalFormWindow provides false) {
        if(route.itemId.isBlank())CollectionListPage(trigger.editor.collections[route.address].orEmpty().ifBlank{type.title},type.title,
            rows.map{ManagedRow(it.id,it.title,it.typeHint)},::leave,::save,
            add={val next=EditorCollections.newEntry(type,rows);item(next.getValue("id").jsonPrimitive.content,next)},canAdd=rows.size<type.limit,
            rename={name->update(trigger.copy(editor=trigger.editor.copy(collections=trigger.editor.collections+(route.address to name))))},
            edit={item(it)},copy={id->attempt{update(EditorCollections.copyEntry(trigger,route.address,id))}},
            delete={id->
                val removedIndex = rows.indexOfFirst { it.id == id }
                if (removedIndex >= 0) {
                    val removedRow = rows[removedIndex]
                    val removedValue = removedRow.value
                    val label = removedRow.title
                    val removedNames = trigger.editor.collections.filterKeys { it.startsWith("${route.address}/$id/") }
                    replace(rows.filterNot { it.id == id }.map { it.value })
                    undo?.showUndo("已删除「$label」", onUndo = {
                        if (!edit.closed) {
                            runCatching {
                                edit.child.transform { rule ->
                                    rule.updateNode(edit.kind, edit.id) { current ->
                                        val currentTrigger = requireNotNull(current.trigger)
                                        val existing = EditorCollections.entries(currentTrigger, route.address)
                                        if (existing.any { it.id == id }) current else {
                                            val values = existing.map { it.value }.toMutableList()
                                            values.add(removedIndex.coerceIn(0, values.size), removedValue)
                                            val restored = EditorCollections.set(currentTrigger, route.address, values)
                                                .let { it.copy(editor = it.editor.copy(collections = it.editor.collections + removedNames)) }
                                            current.copy(trigger = restored)
                                        }
                                    }
                                }
                            }
                        }
                    })
                }
            },reorder={ids->replace(ids.map{id->rows.first{it.id==id}.value})},showRename=true,overlay=overlay)
        else {
            val row=rows.firstOrNull{it.id==route.itemId}
            PageList(row?.title ?: "条目已移除",::leave,actions={TopBarIconButton(onClick=::save,icon=AppSymbols.Ok,contentDescription="保存条目",enabled=!busy,modifier=Modifier.testTag("collection_item_save"))},overlay=overlay) {
                item {if(row!=null)FormBlocks {
                    if(type==EditorCollections.Type.KEY_MEMBER) {
                        val member=Wire.json.decodeFromJsonElement<KeyMember>(row.value)
                        KeyButtonField(member.button){change(row.id,Wire.json.encodeToJsonElement(KeyMember.serializer(),member.copy(button=it)).jsonObject)}
                    } else {
                        val step=Wire.json.decodeFromJsonElement<KeyChord>(row.value)
                        KeyChordInlineEditor(
                            title = "步骤按键",
                            members = step.members,
                            minRequired = 1,
                            heldPrefix = step.mode == KeyChordMode.HELD_PREFIX,
                        ) { members ->
                            change(row.id, Wire.json.encodeToJsonElement(KeyChord.serializer(), step.copy(members = members)).jsonObject)
                        }
                        HukoriReveal(step.members.size > 1, scene = HukoriDisclosureScene.DependentField) {
                            FormPreferences {KeyChoice("组合方式",step.mode,KeyTriggers.modes){change(row.id,Wire.json.encodeToJsonElement(KeyChord.serializer(),step.copy(mode=it)).jsonObject)}}
                        }
                        HintText("本步骤单击全部松开后进入下一步；按住前键模式在最后一键松开后完成。")
                    }
                }}
            }
        }
    }
}
