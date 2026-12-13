package com.hewei.hukori.hook

import android.content.*
import android.net.Uri
import android.os.*
import com.google.protobuf.ByteString
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import com.hewei.hukori.store.*
import com.hewei.hukori.store.proto.StoreProto as P
import java.util.concurrent.atomic.AtomicReference

internal class SystemNotificationBridge(private val context:Context,private val access:SystemControlAccess):NotificationPort,AutoCloseable {
    private data class Peer(val host:IHukoriNotificationHost,val death:IBinder.DeathRecipient,val uid:Int,val pid:Int)
    private val peer=AtomicReference<Peer?>()
    private val islandSupported by lazy {
        runCatching { access.type("android.os.SystemProperties").getMethod("getBoolean",String::class.java,Boolean::class.javaPrimitiveType)
            .invoke(null,"persist.sys.feature.island",false) as Boolean }.getOrDefault(false)
    }
    private val focusProtocol=HukoriXiaomiFocus()
    private val registrations by lazy {
        val ams=access.service("activity","android.app.IActivityManager").use {
            require(it.binder is Binder) { "直接广播核验需要同进程系统服务" }
            it.api
        }
        HukoriRegisteredReceivers(ams,access::type)
    }
    private var observer:OwnedNotificationObserver?=null
    override fun observe(user:Int,removed:(NotificationPublisher,String,String)->Unit,disconnected:()->Unit):AutoCloseable {
        observer?.close();observer=null
        val listener=OwnedNotificationObserver(user,removed,disconnected)
        observer=listener
        try { listener.start(context) } catch(t:Throwable) {
            try { listener.close();observer=null } catch(cleanup:Throwable) { t.addSuppressed(cleanup) }
            throw t
        }
        return AutoCloseable { listener.close();if(observer===listener)observer=null }
    }
    fun attach(host:IHukoriNotificationHost):Boolean {
        if(peer.get()?.host?.asBinder()==host.asBinder())return false
        val death=IBinder.DeathRecipient { peer.get()?.takeIf { it.host.asBinder()==host.asBinder() }?.let { peer.compareAndSet(it,null) } }
        host.asBinder().linkToDeath(death,0)
        val previous=peer.getAndSet(Peer(host,death,Binder.getCallingUid(),Binder.getCallingPid()))
        previous?.let { it.host.asBinder().unlinkToDeath(it.death,0) }
        check(host.asBinder().isBinderAlive) { "SystemUI 通知宿主已断开" };return true
    }
    fun detach(host:IHukoriNotificationHost) { peer.get()?.takeIf { it.host.asBinder()==host.asBinder() }?.let { if(peer.compareAndSet(it,null))it.host.asBinder().unlinkToDeath(it.death,0) } }
    fun floatingReady(user:Int,token:RunToken):HukoriFloatingReply.Profile {
        val before=peer.get() ?: throw CapabilityUnavailable("SystemUI 通知宿主未连接")
        val reply=exchange(user,NotificationPublisher.SYSTEM_UI,NotificationHostRequest(HukoriFloatingReply.OPERATION),token)
        token.check()
        if(peer.get()!==before || !before.host.asBinder().isBinderAlive)throw CapabilityUnavailable("SystemUI 通知宿主已变化")
        if(reply.status!="READY")throw CapabilityUnavailable(reply.detail.ifBlank { "SystemUI 未确认浮窗回复入口" })
        return HukoriFloatingReply.Profile.entries.singleOrNull { it.name==reply.keys["profile"] }
            ?: throw CapabilityUnavailable("SystemUI 返回未知浮窗契约")
    }
    override fun exchange(user:Int,publisher:NotificationPublisher,request:NotificationHostRequest,token:RunToken?):NotificationHostReply {
        token?.check()
        val expires=SystemClock.elapsedRealtime()+5000
        val expectedPeer=peer.get().takeIf { publisher==NotificationPublisher.SYSTEM_UI }
        val directUsed=java.util.concurrent.atomic.AtomicBoolean()
        fun active() = SystemClock.elapsedRealtime()<expires && runCatching { token?.check() }.isSuccess
        val gate=object:Binder() {
            override fun onTransact(code:Int,data:Parcel,reply:Parcel?,flags:Int):Boolean {
                if(code==HukoriFloatingReply.DIRECT_REGISTRATION_CHECK) {
                    check(request.operation==HukoriFloatingReply.OPERATION && expectedPeer!=null && peer.get()===expectedPeer && active())
                    check(Binder.getCallingUid()==expectedPeer.uid && Binder.getCallingPid()==expectedPeer.pid)
                    check(directUsed.compareAndSet(false,true) && data.dataAvail()<=64 && reply!=null)
                    val receiver=requireNotNull(data.readStrongBinder());check(data.dataAvail()==0)
                    val result=runCatching {
                        registrations.ready(receiver,expectedPeer.uid,expectedPeer.pid,user)
                        check(active() && peer.get()===expectedPeer && expectedPeer.host.asBinder().isBinderAlive)
                    }
                    reply.writeNoException();reply.writeInt(if(result.isSuccess)1 else 0)
                    if(result.isFailure)reply.writeString((result.exceptionOrNull()?.message ?: "直接广播注册核验失败").take(512))
                    return true
                }
                if(code!=Protocol.TOAST_CHECK)return super.onTransact(code,data,reply,flags)
                reply?.writeNoException();reply?.writeInt(if(active())1 else 0);return true
            }
        }
        val focus=request.publication?.spec?.let { spec ->
            if(spec.live && spec.island!=NotificationIsland.OFF && spec.template!=NotificationTemplate.MESSAGING)
                runCatching { focusProtocol.supported(access.context(context,user), request.operation=="POST") { check(active()) { "通知请求已取消或过期" } } }
                    .onFailure { android.util.Log.w("HukoriNotification", "Focus preparation failed: ${it.javaClass.simpleName}") }.getOrDefault(false)
            else false
        } ?: false
        token?.check()
        val payload=Wire.json.encodeToString(if(request.operation==HukoriFloatingReply.OPERATION)request else request.copy(islandSupported=islandSupported,focusProtocolVerified=focus))
        require(payload.toByteArray().size<=NotificationSpecs.MAX_BYTES)
        val result=if(publisher==NotificationPublisher.SYSTEM_UI) {
            val selected=expectedPeer?.host ?: return NotificationHostReply("REJECTED",detail="SystemUI 通知宿主未连接，请加载新版模块")
            selected.exchange(user,payload,gate)
        } else {
            val scoped=access.context(context,user)
            scoped.contentResolver.call(Uri.parse("content://${Wire.AUTHORITY}"),Protocol.NATIVE_NOTIFICATION,null,Bundle().apply {
                putInt("userId",user);putString("request",payload);putBinder("gate",gate)
            })?.getString("reply") ?: throw CapabilityUnavailable("应弦通知宿主未响应")
        }
        return Wire.json.decodeFromString(result)
    }
    override fun close() { focusProtocol.clear();observer?.close();observer=null;peer.getAndSet(null)?.let { it.host.asBinder().unlinkToDeath(it.death,0) } }
}

internal class SystemNotificationPersistence(private val users:UserStores, private val imageOwner:(NotificationPublication,Boolean)->Unit = {_,_->}):NotificationPersistence {
    private val domain="notification-leases-v1"
    // Accessed only by NotificationRuntime's serial lane. Cache identities, not publication data.
    private var indexedUser:Int?=null
    private val identities=mutableSetOf<String>()
    private fun key(value:NotificationPublication)="${value.handle.key}.${value.token}"
    override fun load(user:Int):List<NotificationPublication> = users.withUser(user) {
        val store=users.get(user).store
        val first=store.entries(domain,"",200)
        val rows=(first+if(first.size==200)store.entries(domain,first.last().key,200) else emptyList()).distinctBy { it.key }
        require(rows.size<=256) { "通知恢复记录超过上限" }
        val values=rows.map { Wire.json.decodeFromString<NotificationPublication>(it.value.toStringUtf8()) }
        require(values.all { it.handle.user==user }) { "通知恢复用户不匹配" }
        indexedUser=user;identities.clear();identities.addAll(rows.map { it.key })
        values
    }
    override fun save(value:NotificationPublication) {
        imageOwner(value,false)
        users.withUser(value.handle.user) {
        if(indexedUser!=value.handle.user)load(value.handle.user)
        val id=key(value);val prefix=value.handle.key+"."
        require(id in identities || identities.size<256) { "通知恢复记录达到上限，请先恢复宿主" }
        require(identities.any { it.startsWith(prefix) } || identities.map { it.substringBefore('.') }.distinct().size<128) { "活动通知达到上限" }
        require(identities.count { it.startsWith(prefix) && it!=id }<2) { "同一通知仍有未核对的提交" }
        val opened=users.get(value.handle.user);check(!opened.readOnly)
        val bytes=Wire.json.encodeToString(value);require(bytes.toByteArray().size<=NotificationSpecs.MAX_BYTES)
        val entry=P.Entry.newBuilder().setDomain(domain).setKey(id).setSecret(true).setValue(ByteString.copyFromUtf8(bytes))
        check(opened.store.commit(P.Mutation.newBuilder().addPuts(entry).build()).durable)
        identities.add(id);Unit
        }
    }
    override fun remove(value:NotificationPublication) { users.withUser(value.handle.user) {
        val opened=users.get(value.handle.user);check(!opened.readOnly)
        check(opened.store.commit(P.Mutation.newBuilder().addRemoves(P.Entry.newBuilder().setDomain(domain).setKey(key(value))).build()).durable)
        if(indexedUser==value.handle.user)identities.remove(key(value));Unit
        }
        imageOwner(value,true)
    }
}
