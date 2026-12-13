package com.hewei.hukori.ui

import androidx.compose.runtime.*
import com.hewei.hukori.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Old array-offset routes return to the owning collection, never to a different item. */
@Composable internal fun DialogOrderPage(vm:HukoriViewModel,route:Route.DialogOrder,back:()->Unit,open:(Route)->Unit={}) {
    LegacyCollectionPage(vm,route.editKey,route.nodeId,route.collection.substringBefore('/'),route.title,back,open)
}

@Composable internal fun LegacyCollectionPage(vm:HukoriViewModel,editKey:String,nodeId:String,address:String,title:String,
    back:()->Unit,open:(Route)->Unit) {
    var edit by remember(editKey){mutableStateOf(vm.repo.edits.nodeEdit(editKey))}
    LaunchedEffect(editKey){edit=withContext(Dispatchers.IO){vm.repo.edits.obtainNode(editKey)}}
    val owner=edit
    val working=owner?.child?.working?.collectAsState()?.value
    val node=working?.let{NodeTree.find(it.actions+it.conditions,nodeId)}
    val count=node?.let{runCatching{EditorCollections.entries(collectionBody(it,vm),address).size}.getOrNull()}
    PageList("管理$title",back) {
        item {
            if(owner!=null && count!=null)CompositionLocalProvider(LocalNodeEditKey provides owner.key,LocalNodeNavigate provides open) {
                NodeCollectionLink(vm,nodeId,address,title,count)
            } else HintText("这次编辑已结束，请返回后重新打开。")
        }
    }
}
