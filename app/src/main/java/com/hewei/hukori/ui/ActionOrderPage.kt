package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.hewei.hukori.data.ActionListEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriDialogButton
import kotlinx.coroutines.*
import top.yukonga.miuix.kmp.basic.*

@Composable internal fun ActionOrderPage(vm:HukoriViewModel,key:String,back:()->Unit,open:(Route)->Unit={}) {
    val ownedKey=rememberSaveable(key){"action-list:"+java.util.UUID.randomUUID()}
    var loaded by remember(ownedKey){mutableStateOf<ActionListEditSession?>(null)}
    var loadError by remember(ownedKey){mutableStateOf("")}
    LaunchedEffect(ownedKey) {
        val owner=currentCoroutineContext()
        withContext(NonCancellable) {
            try {
                val created=withContext(Dispatchers.IO){vm.repo.edits.beginActionList(key,ownedKey)}
                if(owner.isActive)loaded=created else created.discard()
            } catch(e:Exception){if(owner.isActive)loadError=e.message ?: "无法读取动作草稿"}
        }
    }
    val session=loaded
    if(session==null) {
        HukoriPage("排序动作",back,fixedTitle=true) { padding ->
            Box(Modifier.fillMaxSize().padding(padding),contentAlignment=Alignment.Center) {
                if(loadError.isBlank())CircularProgressIndicator() else HintText(loadError,true)
            }
        }
        return
    }
    val rule by session.child.working.collectAsState()
    val scope=rememberCoroutineScope()
    var ask by rememberSaveable{mutableStateOf(false)}
    var error by remember{mutableStateOf("")}
    var busy by remember{mutableStateOf(false)}
    val recovery by session.child.recovery.collectAsState()
    fun update(value:RuleDefinition){if(!session.closed && !busy)session.child.update(value)}
    fun discard(){if(!busy){busy=true;scope.launch{try{session.discard();back()}catch(e:Exception){error=e.message ?: "无法关闭草稿";busy=false}}}}
    fun leave(){if(busy)return;if(session.modified)ask=true else discard()}
    fun save(){if(!busy){busy=true;scope.launch{try{withContext(Dispatchers.IO){session.confirm()};back()}catch(e:Exception){error=e.message.orEmpty();busy=false}}}}
    DisposableEffect(session) {
        onDispose {
            if (!session.closed && !session.modified) {
                vm.work { session.discard() }
            }
        }
    }
    LiveEditBackHandler(session.child.working,{session.modified},busy=busy,onBack=::leave)
    val rows=rule.actions.map{node->val fragment=NodeFragment(CapabilityKind.ACTION,node=node)
        ManagedRow(node.id,nodeTitle(fragment,vm),fragment.configuredSummary(fragment.component?.let(vm.repo::cachedCapability)).trim().ifBlank{nodeTypeTitle(fragment,vm)},node.enabled)}
    CollectionListPage("排序动作","动作",rows,::leave,::save,
        add={},canAdd=false,
        rename={},
        edit={},
        copy={},
        delete={},
        reorder={ids->update(rule.copy(actions=ids.map{id->rule.actions.first{it.id==id}}))},
        orderOnly=true,showRename=false,overlay={
            DiscardNodeDialog(ask, { ask = false }, discard = { ask = false; discard() }, save = { ask = false; save() })
            RecoveryDialog(recovery!=null,{scope.launch{session.restoreRecovery()}},{scope.launch{session.child.declineRecovery()}}, recovery = recovery)
            FormOverlayDialog(show=error.isNotEmpty(),title="无法保存",summary=error,onDismissRequest={error=""}){
                HukoriDialogButton("继续编辑", { error = "" }, Modifier.fillMaxWidth(), primary = true)
            }
        })
}
