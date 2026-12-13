package com.hewei.hukori.ui

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.ScriptDiagnostics
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.preference.ArrowPreference

internal fun notificationBody(node:ScriptNode,vm:HukoriViewModel):ScriptNode = node.component?.let { ref->
    (vm.repo.cachedCapability(ref)?.script ?: node).copy(id=node.id,boundParameters=ref.arguments)
} ?: node
internal fun notificationWithSpec(node:ScriptNode,spec:NotificationSpec):ScriptNode=NotificationSpecs.withSpec(node,spec)
private fun findNotification(node:ScriptNode,id:String,vm:HukoriViewModel):ScriptNode? = if(node.id==id)node else
    NodeTree.children(notificationBody(node,vm)).firstNotNullOfOrNull { findNotification(it.node,id,vm) }
private fun replaceNotification(node:ScriptNode,id:String,vm:HukoriViewModel,change:(ScriptNode)->ScriptNode):ScriptNode {
    if(node.id==id)return change(node)
    val body=notificationBody(node,vm)
    val updated=NodeTree.mapChildren(body) { child,_->replaceNotification(child,id,vm,change) }
    return if(node.component!=null && body.provider in NotificationSpecs.publishers)notificationWithSpec(node,NotificationSpecs.parse(updated)) else updated
}
@Composable internal fun NotificationOrderPage(vm:HukoriViewModel,route:Route.NotificationOrder,back:()->Unit,open:(Route)->Unit={}) {
    val address=when(route.collection) {
        "body" -> "bodyActions"
        "buttons", "messages" -> route.collection
        else -> "buttons" // Old nested paths are reopened through their owning buttons.
    }
    LegacyCollectionPage(vm,route.editKey,route.nodeId,address,route.title,back,open)
}
@Composable internal fun NotificationIconPage(vm:HukoriViewModel,route:Route.NotificationIcon,back:()->Unit) {
    val edit=remember(route.editKey){vm.repo.edits.obtainNode(route.editKey)}
    val node=edit?.value?.node?.let { findNotification(it,route.nodeId,vm) }
    if(edit==null || node==null) { LaunchedEffect(Unit){back()};return }
    val spec=NotificationSpecs.parse(notificationBody(node,vm))
    val selected=when(route.field) { "smallIcon"->spec.smallIcon;"largeIcon"->spec.largeIcon;"image"->spec.image;else->spec.buttons.firstOrNull { it.id==route.field.substringAfter(':') }?.icon.orEmpty() }
    IconPickerPage(vm,route.editKey,back,selection=selected,onChoose={ chosen->
        if(!edit.closed) {
            val current=findNotification(requireNotNull(edit.value.node),route.nodeId,vm) ?: return@IconPickerPage
            val s=NotificationSpecs.parse(notificationBody(current,vm))
            val next=when(route.field) { "smallIcon"->s.copy(smallIcon=chosen);"largeIcon"->s.copy(largeIcon=chosen);"image"->s.copy(image=chosen)
                else->s.copy(buttons=s.buttons.map { if(it.id==route.field.substringAfter(':'))it.copy(icon=chosen) else it }) }
            edit.update(edit.value.copy(node=replaceNotification(edit.value.node!!,route.nodeId,vm){notificationWithSpec(it,next)}))
        }
    })
}
