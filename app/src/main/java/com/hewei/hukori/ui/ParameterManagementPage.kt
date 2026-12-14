package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriDisclosureScene

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.testTag
import com.hewei.hukori.data.CommandEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriReveal
import com.hewei.hukori.ui.design.HukoriDirectorySwap
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.TextButton

@Serializable internal data class ParameterScope(val fields:List<ParameterField>,val name:String="") {
    fun canonical(): ParameterScope = copy(
        fields = fields.map { it.copy(editor = it.editor.canonical()) },
        name = name.trim(),
    )
    fun applyTo(current:CapabilityDefinition,baseline:ParameterScope):CapabilityDefinition {
        check(from(current)==baseline) { "参数已在其他页面修改，请返回后重新打开" }
        val nextCollections = if (name.isBlank()) current.editor.collections - "parameters"
        else current.editor.collections + ("parameters" to name)
        return current.copy(parameters=fields,editor=current.editor.copy(collections=nextCollections))
    }
    companion object {
        fun from(value:CapabilityDefinition)=ParameterScope(value.parameters.mapIndexed{i,p->p.copy(editorId=p.editorId.ifBlank{"parameter-$i"})},value.editor.collections["parameters"].orEmpty())
    }
}
@Serializable private data class ParameterDraftContent(val baseline:ParameterScope,val working:ParameterScope=baseline,
    val item:ParameterField?=null,val itemBaseline:ParameterField?=null)

/** Reuse the command recovery writer. Android SavedState contains only the draft key. */
@Composable internal fun ParameterManagementPage(vm:HukoriViewModel,initial:CapabilityDefinition,back:()->Unit,save:(baseline:ParameterScope,next:ParameterScope)->Unit) {
    val key=rememberSaveable { "parameter-edit:"+java.util.UUID.randomUUID() }
    var loaded by remember(key){mutableStateOf<CommandEditSession?>(null)}
    var error by remember{mutableStateOf("")}
    LaunchedEffect(key) {
        val owner=currentCoroutineContext()
        withContext(NonCancellable) {
            try {
                val session=withContext(Dispatchers.IO) {
                    val baseline=ParameterScope.from(initial)
                    vm.repo.edits.open(key,RuleDefinition(id=key,enabled=false,automatic=false,hook=null,
                        actions=listOf(ScriptNode(id="parameters",source=Wire.json.encodeToString(ParameterDraftContent(baseline))))),false)
                }
                if(owner.isActive)loaded=session else {session.discard();vm.repo.edits.retireClosed(key)}
            }catch(e:Exception){if(owner.isActive)error=e.message ?: "无法读取参数草稿"}
        }
    }
    val session=loaded
    if(session==null){PageList("管理参数",back){item{if(error.isBlank())LoadingPlaceholder()else HintText(error,true)}};return}
    val rule by session.working.collectAsState()
    val state=remember(rule){Wire.json.decodeFromString<ParameterDraftContent>(rule.actions.single().source)}
    val draft=initial.copy(parameters=state.working.fields,editor=initial.editor.copy(collections=initial.editor.collections+("parameters" to state.working.name)))
    var retained by remember { mutableStateOf<ParameterField?>(null) }
    SideEffect{if(state.item!=null)retained=state.item}
    var ask by rememberSaveable{mutableStateOf(false)}
    var busy by remember{mutableStateOf(false)}
    var applied by rememberSaveable{mutableStateOf(false)}
    val recovery by session.recovery.collectAsState()
    val scope=rememberCoroutineScope()
    fun update(value:ParameterDraftContent){if(!session.closed && !busy && !applied)session.update(rule.copy(actions=listOf(rule.actions.single().copy(source=Wire.json.encodeToString(value)))))}
    fun finish(apply:Boolean){if(!busy){busy=true;scope.launch {
        try {
            if(apply && !applied) {
                require(draft.parameters.map{it.key}.distinct().size==draft.parameters.size){"参数标识重复"}
                save(state.baseline,state.working)
                applied=true
            }
            withContext(NonCancellable+Dispatchers.IO){session.discard();vm.repo.edits.retireClosed(key)}
            back()
        }catch(e:Exception){error=e.message ?: "无法保存";busy=false}
    }}}
    fun leave(){if(busy)return;if(if(state.item!=null)state.item?.copy(editor=state.item.editor.canonical())!=state.itemBaseline?.copy(editor=state.itemBaseline.editor.canonical()) else state.working.canonical()!=state.baseline.canonical())ask=true else if(state.item!=null)update(state.copy(item=null,itemBaseline=null))else finish(false)}
    TransientBackHandler(true,::leave)
    val rows=draft.parameters.map{EditorCollections.Entry(it.editorId,Wire.json.encodeToJsonElement(it).jsonObject,EditorCollections.Type.PARAMETER)}
    fun open(p:ParameterField){update(state.copy(item=p,itemBaseline=p))}
    fun fields(values:List<ParameterField>){update(state.copy(working=state.working.copy(fields=values)))}
    val overlay:@Composable ()->Unit={
        DiscardNodeDialog(ask,{ask=false}){ask=false;if(state.item!=null)update(state.copy(item=null,itemBaseline=null))else finish(false)}
        RecoveryDialog(recovery!=null,{scope.launch{session.restoreRecovery()}},{scope.launch{session.declineRecovery()}})
        FormOverlayDialog(show=error.isNotEmpty(),title="请检查配置",summary=error,onDismissRequest={error=""}){TextButton("继续编辑",{error=""})}
    }
    val undo = com.hewei.hukori.ui.design.LocalHukoriUndo.current
    HukoriDirectorySwap(state.item!=null,backwards=state.item==null) { editing ->
        if(!editing)CollectionListPage(state.working.name.ifBlank{"参数表单"},"参数表单",
            rows.mapIndexed{index,row->val field=draft.parameters[index];ManagedRow(row.id,row.title,listOf(field.type.label(),field.label,field.key).filter(String::isNotBlank).distinct().joinToString(" / "))},::leave,{finish(true)},
            add={open(Wire.json.decodeFromJsonElement(EditorCollections.newEntry(EditorCollections.Type.PARAMETER,rows)))},canAdd=rows.size<32 && !busy,
            rename={update(state.copy(working=state.working.copy(name=it)))},
            edit={id->open(draft.parameters.first{it.editorId==id})},
            copy={id->fields(draft.parameters+Wire.json.decodeFromJsonElement<ParameterField>(EditorCollections.duplicate(rows.first{it.id==id},rows)))},
            delete={id->
                val label=rows.find{it.id==id}?.title ?: "参数"
                val snapshot=draft.parameters
                fields(draft.parameters.filterNot{it.editorId==id})
                undo?.showUndo("已删除「$label」", onUndo = { if(!session.closed) fields(snapshot) })
            },reorder={ids->fields(ids.map{id->draft.parameters.first{it.editorId==id}})},overlay=overlay)
        else (state.item ?: retained)?.let { field ->
            fun editField(p:ParameterField){update(state.copy(item=p))}
            PageList(field.label.ifBlank{field.key}.ifBlank{"参数"},::leave,actions={com.hewei.hukori.ui.design.TopBarIconButton(onClick={
                runCatching {
                    require(field.key.matches(Regex("[A-Za-z_][A-Za-z0-9_]{0,63}"))){"参数标识需要以字母或下划线开头"}
                    require(draft.parameters.none{it.editorId!=field.editorId && it.key==field.key}){"参数标识重复"}
                    val fields=if(draft.parameters.any{it.editorId==field.editorId})draft.parameters.map{if(it.editorId==field.editorId)field else it}else draft.parameters+field
                    update(state.copy(working=state.working.copy(fields=fields),item=null,itemBaseline=null))
                }.onFailure{error=it.message.orEmpty()}
            },icon=com.hewei.hukori.ui.design.AppSymbols.Ok,contentDescription="保存参数",enabled=!busy,modifier=androidx.compose.ui.Modifier.testTag("parameter_item_save"))},overlay=overlay) {
                item { FormBlocks {
                    FormFields {
                        EditorField("参数标识",field.key){editField(field.copy(key=it))}
                        EditorField("显示名称",field.label){editField(field.copy(label=it))}
                    }
                    FormPreferences {
                        CapabilityChoice("类型",field.type.name,ParameterType.entries.map{it.name},{ParameterType.valueOf(it).label()}){editField(field.copy(type=ParameterType.valueOf(it),defaultValue=JsonNull))}
                        HukoriReveal(field.type==ParameterType.TEXT, scene = HukoriDisclosureScene.DependentField){FormSwitchPreference(title="多行文本",checked=field.multiline,onCheckedChange={editField(field.copy(multiline=it))})}
                        FormSwitchPreference(title="必填",checked=field.required,onCheckedChange={editField(field.copy(required=it))})
                    }
                    HukoriReveal(field.type in setOf(ParameterType.CHOICE,ParameterType.MULTI_CHOICE), scene = HukoriDisclosureScene.DependentField){EditorField("选项（逗号分隔）",field.choices.joinToString(",")){editField(field.copy(choices=it.split(',').map(String::trim).filter(String::isNotBlank)))}}
                    com.hewei.hukori.ui.design.HukoriFormSwap(field.type) { type ->
                        ParameterInputs(listOf(field.copy(type=type,label="默认值",required=false)),mapOf(field.key to field.defaultValue)){editField(field.copy(defaultValue=it[field.key] ?: JsonNull))}
                    }
                } }
            }
        }
    }
}
