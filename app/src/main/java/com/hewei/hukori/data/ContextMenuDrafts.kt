package com.hewei.hukori.data

import com.hewei.hukori.model.*
import kotlinx.serialization.Serializable
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Serializable private data class ContextMenuEnvelope(val baseline:ContextMenuSettings,val working:ContextMenuSettings=baseline,val parent:String="")
/** Reuses the local command recovery writer. A child confirmation changes only its parent draft. */
class ContextMenuDrafts(private val repo:Repository,private val edits:CommandEditStore=repo.edits) {
    private val sessions=ConcurrentHashMap<String,Session>()
    inner class Session internal constructor(val key:String,val command:CommandEditSession) {
        private fun envelope(rule:RuleDefinition=command.working.value)=Wire.json.decodeFromString<ContextMenuEnvelope>(rule.actions.single().source)
        val current get()=envelope().working
        val baseline get()=envelope().baseline
        val parent get()=envelope(command.recovery.value?.working ?: command.working.value).parent
        val closed get()=command.closed
        private var applied=false
        fun update(value:ContextMenuSettings) {
            check(!applied && !closed && command.recovery.value==null)
            command.transform { rule -> encode(rule,envelope(rule).copy(working=value)) }
        }
        suspend fun child():Session {
            check(!closed && command.recovery.value==null)
            command.flush() // Persist ancestry before the child can enter navigation.
            return open("context-menu:${UUID.randomUUID()}",ContextMenuEnvelope(current,parent=key)).also { it.command.flush() }
        }
        suspend fun restoreRecovery() { restoreRecovery(linkedSetOf()) }
        private suspend fun restoreRecovery(visited:MutableSet<String>) {
            check(visited.size<8 && visited.add(key)) { "菜单恢复副本的父子关系无效" }
            if(command.recovery.value==null)return
            val ownerKey=parent
            if(ownerKey.isNotBlank())load(ownerKey,requireRecovery=true).restoreRecovery(visited)
            command.restoreRecovery()
        }
        suspend fun confirm() {
            check(!closed && command.recovery.value==null) { "请先处理上次未保存的恢复副本" }
            current.validate()
            if(!applied) {
                val next=current
                if(parent.isBlank()) {
                    val expected=repo.generation.value
                    check(repo.contextMenus.value==baseline) { "菜单配置已被其他编辑修改，请重新进入" }
                    repo.saveContextMenus(next,expected)
                } else {
                    val owner=load(parent,requireRecovery=true)
                    check(!owner.closed && owner.command.recovery.value==null) { "上一级菜单草稿尚未恢复或已结束" }
                    owner.command.transform { rule ->
                        val value=owner.envelope(rule)
                        check(value.working==baseline) { "上一级菜单草稿已改变" }
                        encode(rule,value.copy(working=next))
                    }
                    applied=true
                }
                applied=true
            }
            if(parent.isNotBlank())load(parent,requireRecovery=true).command.flush()
            discard()
        }
        suspend fun discard() {
            if(closed)return
            sessions.values.filter { it.parent==key }.forEach { it.discard() }
            command.discard();sessions.remove(key);edits.retireClosed(key)
        }
    }
    private fun encode(rule:RuleDefinition,value:ContextMenuEnvelope)=rule.copy(actions=listOf(ScriptNode(id="context-menus",source=Wire.json.encodeToString(value))))
    private fun open(key:String,value:ContextMenuEnvelope,requireRecovery:Boolean=false):Session {
        require(key.startsWith("context-menu:") && runCatching { UUID.fromString(key.substringAfter(':')) }.isSuccess)
        return sessions.computeIfAbsent(key) {
            // A fixed empty baseline makes even an untouched child persist its parent identity.
            // Recovery remains an explicit decision and cannot publish settings.
            val empty=encode(RuleDefinition(id=key,enabled=false,automatic=false,hook=null),ContextMenuEnvelope(ContextMenuSettings()))
            val command=edits.open(key,empty,false)
            check(!requireRecovery || command.recovery.value!=null) { "菜单草稿已结束或恢复副本不可读" }
            if(command.recovery.value==null)command.update(encode(empty.copy(name="context-menu-draft"),value))
            Session(key,command)
        }
    }
    fun load(key:String,requireRecovery:Boolean=false):Session=sessions[key] ?: open(key,ContextMenuEnvelope(repo.contextMenus.value),requireRecovery)
}
