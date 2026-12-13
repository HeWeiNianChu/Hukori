package com.hewei.hukori.ui

import androidx.compose.runtime.*
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.TextButton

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
        DiscardNodeDialog(ask && LocalEntryActive.current,{edit.confirmExit.value=false}){if(!opening)editorActions.finish(false)}
        RecoveryDialog(recovery!=null,{scope.launch{edit.restoreRecovery()}},{scope.launch{edit.child.declineRecovery()}})
        FormOverlayDialog(show=error.isNotEmpty(),title="请检查配置",summary=error,onDismissRequest={error=""}){TextButton("继续编辑",{error=""})}
    }
    val undo = com.hewei.hukori.ui.design.LocalHukoriUndo.current
    CompositionLocalProvider(LocalNodeEditKey provides edit.key,LocalNodeNavigate provides open,LocalFormWindow provides false) {
        if(route.itemId.isBlank())CollectionListPage(trigger.editor.collections[route.address].orEmpty().ifBlank{type.title},type.title,
            rows.map{ManagedRow(it.id,it.title,it.typeHint)},::leave,::save,
            add={val next=EditorCollections.newEntry(type,rows);item(next.getValue("id").jsonPrimitive.content,next)},canAdd=rows.size<type.limit,
            rename={name->update(trigger.copy(editor=trigger.editor.copy(collections=trigger.editor.collections+(route.address to name))))},
            edit={item(it)},copy={id->attempt{update(EditorCollections.copyEntry(trigger,route.address,id))}},
            delete={id->
                val label=rows.find{it.id==id}?.title ?: type.title
                val snapshot=edit.value
                replace(rows.filterNot{it.id==id}.map{it.value})
                undo?.showUndo("已删除「$label」", onUndo = { if(!edit.closed) edit.update(snapshot) })
            },reorder={ids->replace(ids.map{id->rows.first{it.id==id}.value})},overlay=overlay)
        else {
            val row=rows.firstOrNull{it.id==route.itemId}
            PageList(row?.title ?: "条目已移除",::leave,actions={EditorIcon("Check","保存条目",enabled=!busy,tag="collection_item_save",click=::save)},overlay=overlay) {
                item {if(row!=null)FormBlocks {
                    EditorField("编辑名称",row.name){change(row.id,EditorCollections.named(row,it))}
                    if(type==EditorCollections.Type.KEY_MEMBER) {
                        val member=Wire.json.decodeFromJsonElement<KeyMember>(row.value)
                        KeyButtonField(member.button){change(row.id,Wire.json.encodeToJsonElement(KeyMember.serializer(),member.copy(button=it)).jsonObject)}
                    } else {
                        val step=Wire.json.decodeFromJsonElement<KeyChord>(row.value)
                        KeyCollectionLink(vm,edit,trigger,"steps/${step.id}/members")
                        FormPreferences {KeyChoice("组合方式",step.mode,KeyTriggers.modes){change(row.id,Wire.json.encodeToJsonElement(KeyChord.serializer(),step.copy(mode=it)).jsonObject)}}
                        HintText("本步骤单击全部松开后进入下一步；按住前键模式在最后一键松开后完成。")
                    }
                }}
            }
        }
    }
}
