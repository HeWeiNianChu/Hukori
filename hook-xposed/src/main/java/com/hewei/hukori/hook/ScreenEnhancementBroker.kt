package com.hewei.hukori.hook

import com.hewei.hukori.ipc.*
import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.*

/** Authenticated per-process endpoints; one capture, bounded Binder chunks, no persisted screen data. */
internal class ScreenEnhancementBroker(private val user: () -> Int) : ScreenPeerBroker, AutoCloseable {
    private class Peer(val identity:HookPeerIdentity,val endpoint:IHukoriScreenPeer, @Volatile var ready:java.util.concurrent.Future<*>?=null) : InputPeerEndpoint {
        @Volatile var input:IHukoriInputPeer?=null
        @Volatile var unsupported=false
        @Volatile var active=true
        var death:IBinder.DeathRecipient?=null
        private val callbacks=ConcurrentHashMap<String,InputPeerCallback>()
        private val resultEndpoint by lazy {
            object:IHukoriInputResult.Stub() {
                private fun callback(id:String):InputPeerCallback? {
                    check(Binder.getCallingUid()==identity.uid) { "input_callback_uid_mismatch" }
                    return callbacks[id]
                }
                override fun complete(id:String,payload:String) { callback(id)?.complete(payload) }
                override fun retired(id:String) { callback(id)?.retired() }
                override fun finished(id:String,payload:String) { callback(id)?.finished(payload) }
            }
        }
        override val alive get()=endpoint.asBinder().isBinderAlive
        override fun execute(id:String,payload:String,callback:InputPeerCallback) {
            if(!active)throw InputEndpointUnavailable("应用输入端点已退出")
            if(unsupported)throw InputEndpointUnavailable("目标应用需加载新版应弦输入模块")
            val selected=input ?: try {
                InputPeerProtocol.resolve(endpoint)?.also { input=it } ?: run {
                    unsupported=true;throw InputEndpointUnavailable("目标应用需加载新版应弦输入模块")
                }
            } catch(t:Throwable) {
                // Discovery is read-only; no execute has been submitted on this request.
                throw InputEndpointUnavailable("应用异步输入端点不可用",t)
            }
            if(!active || !callback.live())throw InputEndpointUnavailable("输入请求已取消，尚未提交")
            callbacks[id]=callback
            selected.execute(id,payload,resultEndpoint)
        }
        override fun cancel(id:String) { input?.cancel(id) }
        override fun release(id:String) { callbacks.remove(id) }
    }
    private val peers=ConcurrentHashMap<Int,Peer>()
    private val attachmentLock=Any()
    private val commands=ScheduledThreadPoolExecutor(1) { r->Thread(r,"hukori-screen-peers").apply {isDaemon=true} }.apply {
        removeOnCancelPolicy=true; setKeepAliveTime(10,TimeUnit.SECONDS); allowCoreThreadTimeOut(true)
    }
    private val reads=ScreenPeerReads()
    private val inputs=InputTargetBindings(user)
    @Volatile private var interests=emptyList<ScreenQuery>()
    @Volatile var onChanged:(ScreenChange)->Unit={}
    @Volatile private var closed=false
    private fun selected(identity:HookPeerIdentity)=if(identity.user==user())interests.filter { q->q.enhancedPackages.any {it in identity.packages} }else emptyList()
    private fun configure(peer:Peer) {
        if(closed)return
        peer.ready?.cancel(false)
        val ready=try { commands.submit { if(!closed && peers[peer.identity.pid]===peer) {
            val query=selected(peer.identity)
            peer.endpoint.configure(buildJsonObject { put("enabled",query.isNotEmpty());put("everyChange",query.any { it.eventMode == ScreenCaptureMode.EVERY_CHANGE }); }.toString())
        } } } catch(t:RejectedExecutionException) { if(!closed)throw t;return }
        peer.ready=ready
        if(!peer.active || closed)ready.cancel(false)
    }
    override fun attach(identity:HookPeerIdentity,peer:IHukoriScreenPeer) {
        check(!closed)
        val row=Peer(identity,peer)
        val death=IBinder.DeathRecipient { detachRow(row,true) }
        row.death=death;peer.asBinder().linkToDeath(death,0)
        val previous=synchronized(attachmentLock) {
            if(closed) { row.active=false;null }
            else {
                val previous=peers.put(identity.pid,row)
                previous?.active=false
                inputs.attach(identity,row)
                previous
            }
        }
        previous?.let { retireInput(it,!it.alive) }
        if(peers[identity.pid]===row)configure(row)
        else retireInput(row,!row.alive)
        if(!row.alive)detachRow(row,true)
    }
    override fun detach(identity:HookPeerIdentity) { peers[identity.pid]?.takeIf { it.identity==identity }?.let { detachRow(it,!it.alive) } }
    override fun detach(identity:HookPeerIdentity,endpoint:IHukoriScreenPeer?) {
        peers[identity.pid]?.takeIf { it.identity==identity && it.endpoint.asBinder()==endpoint?.asBinder() }?.let { detachRow(it,!it.alive) }
    }
    private fun detachRow(row:Peer,dead:Boolean) {
        synchronized(attachmentLock) { row.active=false;peers.remove(row.identity.pid,row);inputs.remove(row.identity,row) }
        retireInput(row,dead)
    }
    private fun retireInput(row:Peer,dead:Boolean) {
        row.active=false
        row.ready?.cancel(false)
        inputs.detach(row.identity,row,dead) {
            val death=synchronized(row) { row.death.also { row.death=null } }
            death?.let { runCatching { row.endpoint.asBinder().unlinkToDeath(it,0) } }
        }
    }
    override fun changed(identity:HookPeerIdentity,displayId:Int,windowId:Int,sourceId:String?,text:String?) {
        inputs.changed(displayId,windowId)
        if(!closed && selected(identity).any {it.displayId==displayId})onChanged(ScreenChange(displayId,windowId,sourceId,eventText=listOfNotNull(text),packageName=identity.packages.singleOrNull().orEmpty(),eventType=if(text==null)0 else 16))
    }
    fun interests(queries:List<ScreenQuery>) {
        if(interests==queries)return
        interests=queries
        peers.values.forEach(::configure)
    }
    fun capture(query:ScreenQuery,token:RunToken,deadline:Long,consume:(ScreenSnapshot)->Unit) {
        val selected=peers.values.filter {it.identity.user==user() && it.identity.packages.any(query.enhancedPackages::contains)}
        selected.forEach {peer ->
            token.check()
            val until=minOf(token.deadlineNanos,deadline)
            try { peer.ready?.let { token.awaitCompletion(it,(until-System.nanoTime()).coerceAtLeast(0)) } }
            catch(e:CancellationException) { token.check(); throw IllegalStateException("应用增强配置已变更",e) }
            val snapshot=reads.read(token,until) {
                val remaining=TimeUnit.NANOSECONDS.toMillis(until-System.nanoTime())
                if(remaining<=0) throw TimeoutException("应用增强读取超时")
                val id=peer.endpoint.capture(Wire.json.encodeToString(ScreenQuery.serializer(),query.copy(timeoutMs=remaining)))
                try {
                    val out=ByteArrayOutputStream()
                    while(true) {
                        token.check();if(System.nanoTime()>=until)throw java.util.concurrent.TimeoutException("应用增强读取超时")
                        val chunk=requireNotNull(peer.endpoint.read(id,out.size())) {"应用增强读取返回未完成结果"};if(chunk.isEmpty())break
                        require(chunk.size<=128*1024 && out.size()+chunk.size<=32*1024*1024){"应用采集结果超过预算"};out.write(chunk)
                    }
                    Wire.json.decodeFromString<ScreenSnapshot>(out.toString("UTF-8")).also { snapshot ->
                        require(snapshot.userId==user() && snapshot.displayId==query.displayId && snapshot.windows.all {it.packageName in peer.identity.packages} && snapshot.nodes.all {it.packageName in peer.identity.packages}) {"应用快照归属错误"}
                    }
                } finally { runCatching {peer.endpoint.release(id)} }
            }
            token.check();consume(snapshot)
        }
    }
    suspend fun prepareInput(target:InputNodeReference,scope:InputRequestScope,token:RunToken,editAction:String?=null)=inputs.prepare(target,scope,token,editAction)
    suspend fun input(binding:PreparedInputBinding,request:JsonObject,scope:InputRequestScope,token:RunToken)=inputs.text(binding,request,scope,token)
    fun isInputIdle()=inputs.isIdle()
    fun awaitInputClosed(timeoutMs:Long)=inputs.awaitClosed(timeoutMs)
    fun missing(query:ScreenQuery)=query.enhancedPackages.filter {pkg->peers.values.none {it.identity.user==user() && pkg in it.identity.packages}}
    override fun close() {
        val active=synchronized(attachmentLock) {
            if(closed)return
            closed=true;interests=emptyList()
            peers.values.toList().also { rows -> rows.forEach { it.active=false };peers.clear() }
        }
        active.forEach { peer ->
            peer.ready?.cancel(false)
            commands.execute { runCatching { peer.endpoint.configure("{\"enabled\":false}") } }
            retireInput(peer,!peer.alive)
        }
        commands.shutdown();inputs.close();reads.close()
    }
}
