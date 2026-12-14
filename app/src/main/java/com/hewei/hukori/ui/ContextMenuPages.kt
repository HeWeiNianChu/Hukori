package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.ContextMenuDrafts
import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import top.yukonga.miuix.kmp.basic.*
import java.util.UUID

@Composable internal fun ContextMenuPage(vm:HukoriViewModel,route:Route.ContextMenus,back:()->Unit,open:(Route)->Unit) {
    var session by remember(route.key) { mutableStateOf<ContextMenuDrafts.Session?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(route.key) { try { session=withContext(Dispatchers.IO){vm.contextMenuDrafts.load(route.key,requireRecovery=route.section.isNotBlank())} }
        catch(e:CancellationException){throw e} catch(e:Exception){error=e.message} }
    val edit=session
    if(edit==null) {
        PageList("上下文菜单",back) { item { if(error==null)Box(Modifier.fillMaxWidth().height(96.dp),contentAlignment=androidx.compose.ui.Alignment.Center){InfiniteProgressIndicator()} else HintText(error.orEmpty()) } }
        return
    }
    val draft by edit.command.working.collectAsState()
    val value=remember(draft) { edit.current }
    val recovery by edit.command.recovery.collectAsState()
    val scope=rememberCoroutineScope()
    val active by rememberUpdatedState(LocalEntryActive.current && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(edit.key) { onDispose { alive=false } }
    var discard by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var addingApp by rememberSaveable { mutableStateOf(false) }
    var appPackage by rememberSaveable { mutableStateOf("") }
    var editingEntryId by rememberSaveable { mutableStateOf<String?>(null) }
    var editingEntryTitle by rememberSaveable { mutableStateOf("") }
    var editingEntryIsNew by rememberSaveable { mutableStateOf(false) }
    val appAction = com.hewei.hukori.ui.design.rememberPopupAction(addingApp && active)
    val currentAppAction by rememberUpdatedState(appAction)
    val entryAction = com.hewei.hukori.ui.design.rememberPopupAction(editingEntryId != null && active)
    val currentEntryAction by rememberUpdatedState(entryAction)
    fun exit() {
        if(busy || !alive || !active || edit.closed || recovery!=null)return
        if(edit.current!=edit.baseline)discard=true
        else { busy=true;scope.launch { try { withContext(Dispatchers.IO){edit.discard()};if(alive && active)back() } catch(e:Exception){error=e.message} finally{busy=false} } }
    }
    LiveEditBackHandler(edit.command.working, { true }, busy=busy, onBack=::exit)
    fun change(next:ContextMenuSettings) { if(!busy && alive && active && !edit.closed && recovery==null)edit.update(next) }
    fun save() {
        if(busy || !alive || !active || edit.closed || recovery!=null)return;busy=true
        scope.launch { try {
            if(route.section=="entry")require(edit.current.entries.any { it.id==route.itemId && it.title.isNotBlank() }) { "请输入菜单名称" }
            withContext(Dispatchers.IO){edit.confirm()};if(alive && active)back()
        } catch(e:Exception) { error=e.message } finally { busy=false } }
    }
    fun child(section:String,itemId:String="",pkg:String="") {
        if(busy || !alive || !active || edit.closed || recovery!=null)return;busy=true
        scope.launch { var created:ContextMenuDrafts.Session?=null
            try {
                withContext(NonCancellable) { created=withContext(Dispatchers.IO){edit.child()} }
                if(currentCoroutineContext().isActive && alive && active && !edit.closed) { open(Route.ContextMenus(requireNotNull(created).key,section,itemId,pkg));created=null }
            } catch(e:Exception) { error=e.message } finally {
                created?.let { orphan->withContext(NonCancellable+Dispatchers.IO){orphan.discard()} };busy=false
            }
        }
    }
    val overlay:@Composable ()->Unit={
        RecoveryDialog(recovery!=null,{
            if(alive && active && !busy) { busy=true;scope.launch { try { withContext(Dispatchers.IO){edit.restoreRecovery()} }catch(e:Exception){error=e.message}finally{busy=false} } }
        },{
            if(alive && active && !busy) { busy=true;scope.launch { try { withContext(Dispatchers.IO){edit.discard()};if(alive && active)back() }catch(e:Exception){error=e.message}finally{busy=false} } }
        })
        DiscardNodeDialog(discard && active,{discard=false},{discard=false;busy=true;scope.launch { try { withContext(Dispatchers.IO){edit.discard()};if(alive && active)back() }catch(e:Exception){error=e.message}finally{busy=false} }})
        FormOverlayDialog(show=addingApp && active,title="应用排序",onDismissRequest={addingApp=false},scrollHeader=true) {
            FormDialogBody(actions={Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                TextButton("取消",{addingApp=false},Modifier.weight(1f))
                TextButton("确定",{
                    if (addingApp && active && alive && currentAppAction === appAction) appAction.execute {
                    val pkg=appPackage.trim()
                    addingApp=false
                    if(!pkg.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")))error="请输入完整应用包名"
                    else {child("order",pkg=pkg)}
                    }
                },Modifier.weight(1f))
            }}){EditorField("应用包名",appPackage){appPackage=it}}
        }
        FormOverlayDialog(show=editingEntryId!=null && active,title=if(editingEntryIsNew)"新增自定义菜单" else "编辑自定义菜单",onDismissRequest={editingEntryId=null},scrollHeader=true) {
            FormDialogBody(actions={Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                com.hewei.hukori.ui.design.HukoriDialogButton("取消",{editingEntryId=null},Modifier.weight(1f))
                com.hewei.hukori.ui.design.HukoriDialogButton("确定",{
                    val id = editingEntryId
                    if (id != null && active && alive && currentEntryAction === entryAction) entryAction.execute {
                        val trimmed = editingEntryTitle.trim()
                        if (trimmed.isBlank()) {
                            entryAction.finish()
                            error = "请输入菜单名称"
                        } else {
                            val current = edit.current
                            val entry = ContextMenuEntry(id, trimmed)
                            change(current.copy(entries = if (current.entries.any { it.id == id }) current.entries.map { if (it.id == id) entry else it } else current.entries + entry))
                            editingEntryId = null
                        }
                    }
                },Modifier.weight(1f),primary=true)
            }}) { EditorField("显示名称",editingEntryTitle){if(it.length<=80)editingEntryTitle=it} }
        }
        FormOverlayDialog(show=error!=null && active,title="上下文菜单",summary=error,onDismissRequest={error=null}) { TextButton("确定",{error=null},Modifier.fillMaxWidth()) }
    }
    val undo = com.hewei.hukori.ui.design.LocalHukoriUndo.current
    when(route.section) {
        "entries" -> CollectionListPage("自定义菜单","自定义菜单",value.entries.map { ManagedRow(it.id,it.title,"选中文本菜单") },::exit,::save,
            {editingEntryId=UUID.randomUUID().toString();editingEntryTitle="";editingEntryIsNew=true},!busy && value.entries.size<64,{},
            {id->value.entries.find{it.id==id}?.let{editingEntryId=it.id;editingEntryTitle=it.title;editingEntryIsNew=false}},
            { id->value.entries.find { it.id==id }?.let { change(value.copy(entries=value.entries+it.copy(id=UUID.randomUUID().toString()))) } },
            {id->
                val snapshot=value
                val label=value.entries.find{it.id==id}?.title?.ifBlank{"自定义菜单"} ?: "自定义菜单"
                change(value.copy(entries=value.entries.filterNot { it.id==id },order=value.order-ContextMenuSettings.customKey(id),applicationOrders=value.applicationOrders.mapValues { it.value-ContextMenuSettings.customKey(id) }))
                undo?.showUndo("已删除「$label」", onUndo = { if(!edit.closed) change(snapshot) })
            },
            {ids->change(value.copy(entries=ids.map { id->value.entries.single { it.id==id } }))},showRename=false,overlay=overlay)
        "order" -> {
            val labels=ContextMenuSettings.systemItems+value.entries.associate { ContextMenuSettings.customKey(it.id) to it.title }
            val order=value.orderFor(route.packageName)
            val ids=(order+labels.keys).distinct()
            fun update(next:List<String>) { change(if(route.packageName.isBlank())value.copy(order=next) else value.copy(applicationOrders=value.applicationOrders+(route.packageName to next))) }
            CollectionListPage(if(route.packageName.isBlank())"全局默认顺序" else route.packageName,"菜单顺序",ids.map { ManagedRow(it,labels[it] ?: it,if(it.startsWith("hukori:"))"自定义菜单" else "系统菜单") },
                ::exit,{update(ids);save()},{},false,{}, {}, {}, {},::update,orderOnly=true,showRename=false,overlay=overlay)
        }
        "apps" -> PageList("按应用排序",::exit,actions={EditorIcon("Add","添加应用",enabled=!busy){appPackage="";addingApp=true};EditorIcon("Check","保存应用排序",enabled=!busy,click=::save)},overlay=overlay) {
            if(value.applicationOrders.isEmpty())item { HintText("尚无单独设置的应用。未设置时使用全局默认顺序。") }
            items(value.applicationOrders.keys.toList(),key={it}) { pkg->
                Row(Modifier.animateItem()) { Box(Modifier.weight(1f)){CollectionLink(pkg,value.applicationOrders.getValue(pkg).size){child("order",pkg=pkg)}}
                    EditorIcon("Delete","移除 $pkg 的覆盖"){
                        val snapshot=value
                        change(value.copy(applicationOrders=value.applicationOrders-pkg))
                        undo?.showUndo("已移除「$pkg」的覆盖", onUndo = { if(!edit.closed) change(snapshot) })
                    } }
            }
        }
        "entry" -> PageList("菜单项目",::exit,actions={EditorIcon("Check","保存菜单项目",enabled=!busy,click=::save)},overlay=overlay) {
            item { EditorField("显示名称",value.entries.find { it.id==route.itemId }?.title.orEmpty()) { title->
                if(alive && active && !busy && !edit.closed && recovery==null && title.length<=80) {
                    val current=edit.current
                    val entry=ContextMenuEntry(route.itemId,title)
                    edit.update(current.copy(entries=if(current.entries.any { it.id==route.itemId })current.entries.map { if(it.id==route.itemId)entry else it } else current.entries+entry))
                }
            } }
        }
        else -> PageList("上下文菜单",::exit,actions={EditorIcon("Check","保存上下文菜单",enabled=!busy,click=::save)},overlay=overlay) {
            item { CollectionLink("自定义菜单",value.entries.size){child("entries")} }
            item { CollectionLink("全局默认顺序",(value.order+ContextMenuSettings.systemItems.keys+value.entries.map { ContextMenuSettings.customKey(it.id) }).distinct().size){child("order")} }
            item { CollectionLink("按应用排序",value.applicationOrders.size){child("apps")} }
            item { HintText("长按拖动把手调整系统项与自定义项的顺序，也可使用无障碍上移 / 下移。自定义项有启用的自动指令引用时才显示。全部修改在此页确认后发布。适用于已加载模块的标准文本选择菜单。") }
        }
    }
}
