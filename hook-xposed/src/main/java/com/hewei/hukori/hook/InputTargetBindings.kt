package com.hewei.hukori.hook

import com.hewei.hukori.ipc.HookPeerIdentity
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.RunToken
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.util.concurrent.TimeUnit

internal class PreparedInputBinding internal constructor(val target:InputNodeReference,internal val peer:InputPeerEndpoint) {
    internal val encodedTarget=Wire.json.encodeToJsonElement(target)
}

/** Positive endpoint bindings only. Current editor state is always checked inside the target process. */
internal class InputTargetBindings(private val user:()->Int) : AutoCloseable {
    private data class Peer(val identity:HookPeerIdentity,val endpoint:InputPeerEndpoint)
    private val lock=Any()
    private val peers=HashMap<Int,Peer>()
    private val current=HashSet<InputPeerEndpoint>()
    private data class BindingKey(val target:InputNodeReference,val editAction:String?)
    private val cache=LinkedHashMap<BindingKey,PreparedInputBinding>(32,0.75f,true)
    private var revision=0L
    private var selectedUser=user()
    private var closed=false
    private val requests=InputPeerRequests()
    fun attach(identity:HookPeerIdentity,endpoint:InputPeerEndpoint) {
        synchronized(lock) {
            check(!closed) { "输入绑定已关闭" }
            revision++
            cache.entries.removeAll { it.key.target.userId==identity.user && it.key.target.packageName in identity.packages }
            val old=peers.put(identity.pid,Peer(identity,endpoint))
            old?.let { current.remove(it.endpoint) };current.add(endpoint)
            old
        }
    }
    fun remove(identity:HookPeerIdentity,endpoint:InputPeerEndpoint) {
        synchronized(lock) {
            if(peers[identity.pid]?.endpoint===endpoint) { peers.remove(identity.pid);revision++ }
            current.remove(endpoint)
            cache.entries.removeAll { it.value.peer===endpoint }
        }
    }
    fun detach(identity:HookPeerIdentity,endpoint:InputPeerEndpoint,dead:Boolean,retired:()->Unit) {
        remove(identity,endpoint)
        requests.invalidate(endpoint,dead)
        requests.whenRetired(endpoint,retired)
    }
    fun changed(displayId:Int,windowId:Int) { synchronized(lock) {
        cache.entries.removeAll { it.key.target.displayId==displayId && (windowId<0 || it.key.target.windowId==windowId) }
    } }
    private fun check(target:InputNodeReference,token:RunToken) { token.check();check(target.userId==user()) { "输入用户已切换" } }
    private fun until(token:RunToken)=minOf(token.deadlineNanos,System.nanoTime()+TimeUnit.SECONDS.toNanos(3))
    private suspend fun probe(peer:InputPeerEndpoint,target:InputNodeReference,scope:InputRequestScope,deadline:Long,editAction:String?):Boolean {
        val payload=buildJsonObject {
            put("command","probe");put("target",Wire.json.encodeToJsonElement(target));put("deadlineNanos",deadline)
            if(editAction!=null) {put("editing",true);put("editAction",editAction)}
        }.toString()
        val reply=try { requests.execute(peer,scope,payload,deadline) } catch(_:InputEndpointUnavailable) { return false }
        val value=Wire.json.parseToJsonElement(reply).jsonObject
        value["error"]?.jsonPrimitive?.content?.let { error(it) }
        return value["available"]?.jsonPrimitive?.boolean==true
    }
    suspend fun prepare(target:InputNodeReference,scope:InputRequestScope,token:RunToken,editAction:String?=null):PreparedInputBinding? {
        check(target,token)
        val key=BindingKey(target,editAction)
        val (cached,candidates,version)=synchronized(lock) {
            check(!closed) { "输入绑定已关闭" }
            if(selectedUser!=user()) { selectedUser=user();cache.clear();revision++ }
            Triple(cache[key],peers.values.filter { it.identity.user==target.userId && target.packageName in it.identity.packages },revision)
        }
        val deadline=until(token)
        val cachedPeer=cached?.peer?.takeIf { peer -> candidates.any { it.endpoint===peer } }
        if(cachedPeer!=null && probe(cachedPeer,target,scope,deadline,editAction)) {
            check(target,token)
            if(synchronized(lock) { revision==version })return cached
            error("输入端点在准备时发生变化，尚未提交操作")
        }
        require(candidates.size<=16) { "目标应用进程超过输入探测预算" }
        synchronized(lock) { cache.remove(key) }
        val matching=coroutineScope {
            val found=ArrayList<InputPeerEndpoint>()
            for(batch in candidates.filter { it.endpoint!==cachedPeer }.chunked(4)) {
                check(target,token)
                found+=batch.map { peer -> async { peer.endpoint.takeIf { probe(it,target,scope,deadline,editAction) } } }.awaitAll().filterNotNull()
            }
            found
        }
        check(target,token)
        return synchronized(lock) {
            check(revision==version) { "输入端点在准备时发生变化，尚未提交操作" }
            if(matching.size!=1)null else PreparedInputBinding(target,matching.single()).also {
                cache[key]=it
                while(cache.size>32)cache.remove(cache.keys.first())
            }
        }
    }
    suspend fun text(binding:PreparedInputBinding,request:JsonObject,scope:InputRequestScope,token:RunToken):JsonObject {
        check(binding.target,token)
        check(synchronized(lock) { !closed && binding.peer in current }) { "实际输入端点已失效" }
        val deadline=until(token)
        val payload=JsonObject(request+mapOf("target" to binding.encodedTarget,"deadlineNanos" to JsonPrimitive(deadline))).toString()
        val reply=Wire.json.parseToJsonElement(requests.execute(binding.peer,scope,payload,deadline)).jsonObject
        check(binding.target,token)
        reply["error"]?.jsonPrimitive?.content?.let { message -> synchronized(lock) { cache.entries.removeAll { it.key.target==binding.target } };error(message) }
        return reply
    }
    fun isIdle()=requests.isIdle()
    fun awaitClosed(timeoutMs:Long)=requests.awaitClosed(timeoutMs)
    override fun close() { synchronized(lock) { closed=true;cache.clear();peers.clear();current.clear();revision++ };requests.close() }
}
