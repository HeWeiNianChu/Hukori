package com.hewei.hukori.ipc

import android.os.Binder
import android.os.IBinder
import android.os.RemoteCallbackList
import com.hewei.hukori.store.RuleCodec
import com.hewei.hukori.model.FileMediaTriggers
import com.hewei.hukori.model.HookSpec
import com.hewei.hukori.model.ScreenshotTriggers
import com.hewei.hukori.model.ScreenshotNativeEvents
import com.hewei.hukori.model.TelephonyTriggers
import com.hewei.hukori.model.NfcTriggers
import com.hewei.hukori.model.NfcNativeEvents
import com.hewei.hukori.model.PhoneNativeEvents
import com.hewei.hukori.store.proto.StoreProto as P
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class HookPeerIdentity(val uid:Int,val pid:Int,val user:Int,val process:String,val packages:Set<String>)
data class HookPlanOwner(val id:String,val revision:Long,val spec:HookSpec,val provider:String="",val commandId:String=id,
    val smsNormal:Boolean=false,val smsBlocked:Boolean=false,
    val screenshotRequested:Boolean=false,val screenshotSaved:Boolean=false)

interface ScreenPeerBroker {
    fun attach(identity: HookPeerIdentity, peer: IHukoriScreenPeer)
    fun changed(identity: HookPeerIdentity, displayId: Int, windowId: Int, sourceId: String?, text: String?)
    fun detach(identity: HookPeerIdentity)
    fun detach(identity: HookPeerIdentity, peer: IHukoriScreenPeer?) { detach(identity) }
}

/** Management stays in the runtime endpoint. Each peer only receives its own immutable projection. */
class HookPeerHub(private val authenticate:()->HookPeerIdentity,private val receive:(HookPeerIdentity,ByteArray)->Unit,private val gate:GenerationGate=GenerationGate(),private val screen:ScreenPeerBroker?=null,private val menus:((HookPeerIdentity,String)->ByteArray)?=null,private val variables:((Int,com.hewei.hukori.model.VariableRequest)->com.hewei.hukori.model.VariableReply)?=null):AutoCloseable {
    private data class Scope(val user:Int,val pkg:String,val process:String)
    private data class Published(val revision:Long,val user:Int,val scopes:Map<Scope,List<P.Owner>>,val owners:Map<String,P.Owner>)
    private data class MenuView(val user:Int,val revision:Long,val ids:Set<String>)
    private data class Subscription(val identity:HookPeerIdentity,val lifetime:IBinder,val alive:AtomicBoolean=AtomicBoolean(true),var listener:IHukoriStoreListener?=null,var death:IBinder.DeathRecipient?=null,@Volatile var lifecycle:IHukoriRuntimeLifecycle?=null,@Volatile var screenPeer:IHukoriScreenPeer?=null,@Volatile var menuView:MenuView?=null)
    @Volatile private var published=Published(0,0,emptyMap(),emptyMap())
    private val subscriptions=ConcurrentHashMap<IBinder,Subscription>()
    val activeSessions get()=subscriptions.size
    private data class TileTelephonyRegistration(val session: Subscription, val endpoint: IHukoriTileTelephonyPeer, val binder: IBinder)
    private val tileTelephonyLock = Any()
    private val tileTelephonyPeers = HashMap<IBinder, TileTelephonyRegistration>()
    private var tileTelephonyRevision = 0L
    private val channels=ConcurrentHashMap<IBinder,IHukoriHookPeer>()
    val rejected=java.util.concurrent.atomic.AtomicLong()
    private val peerErrors=ConcurrentHashMap<IBinder,Map<String,String>>()
    private val peerVersions=ConcurrentHashMap<IBinder,Int>()
    private val peerPlanRevisions=ConcurrentHashMap<IBinder,Long>()
    private val screenshotReady=ConcurrentHashMap<IBinder,Long>()
    private val nfcReady=ConcurrentHashMap<IBinder,Long>()
    private val fileMediaReady=ConcurrentHashMap<Pair<IBinder,String>,Long>()
    private val smsReady=ConcurrentHashMap<IBinder,Long>()
    private data class SourceReport(val user: Int, val owner: P.Owner, val error: String)
    private val sourceReports=ConcurrentHashMap<IBinder,Map<String,SourceReport>>()
    private data class SourceIdentity(val user: Int, val owner: P.Owner)
    private val disconnectedSources=ConcurrentHashMap<String,SourceIdentity>()
    @Volatile var onSourcesChanged: (() -> Unit)? = null
    @Volatile var onContextMenuFailure: ((Int, Long, Set<String>, String) -> Unit)? = null
    data class SourceReadiness(val pending: Set<String>, val errors: Map<String,String>)
    /** An installed plan acknowledgement, not merely a connected/fetched peer. Reports are
     * bound to the immutable owner revision so unrelated plan updates preserve readiness. */
    fun sourceReadiness(ids: Set<String>): SourceReadiness {
        val view=published
        val pending=LinkedHashSet<String>(); val failures=LinkedHashMap<String,String>()
        ids.forEach { id ->
            val owner=view.owners[id]
            val peers=if(owner==null)emptyList()else subscriptions.values.filter { it.alive.get() && owns(it.identity,view,owner,true) }
            if(owner==null || peers.isEmpty()) {
                if(owner!=null && disconnectedSources[id]==SourceIdentity(view.user,owner))failures[id]="事件进程已退出，订阅已失效"
                else pending+=id
            }
            else peers.forEach { peer ->
                val report=sourceReports[peer.lifetime]?.get(id)?.takeIf { it.user==view.user && it.owner==owner }
                when {
                    owner?.provider == com.hewei.hukori.model.Providers.AUTHENTICATION &&
                        owner.spec.methodName == com.hewei.hukori.model.AuthenticationSpec.COUNT_SOURCE_METHOD &&
                        (peerVersions[peer.lifetime] ?: 0) < com.hewei.hukori.model.AuthenticationSpec.COUNT_RUNTIME_VERSION ->
                        failures[id]="认证连续失败计数需要 SystemUI 加载新版模块（协议 ${com.hewei.hukori.model.AuthenticationSpec.COUNT_RUNTIME_VERSION}）"
                    report!=null && report.error.isNotEmpty() -> failures[id]=report.error
                    report!=null -> Unit
                    (peerVersions[peer.lifetime] ?: 0) in 1 until com.hewei.hukori.model.ControlCapabilities.MIN_RUNTIME_VERSION ->
                        failures[id]="事件进程 ${peer.identity.process} 尚未加载支持等待订阅确认的模块"
                    else -> pending+=id
                }
            }
        }
        return SourceReadiness(pending,failures)
    }
    private fun sourcesChanged() { runCatching { onSourcesChanged?.invoke() } }
    fun diagnostics():Map<String,String> {
        val result=peerErrors.values.flatMap{it.entries}.take(128).associate{it.key to it.value}.toMutableMap()
        val view=published
        view.owners.values.filter { it.provider == ScreenshotTriggers.ID }.forEach { owner ->
            val host=owner.spec.processName
            val key="$host:${ScreenshotTriggers.ID}"
            val peers=subscriptions.values.filter{it.alive.get() && owns(it.identity,view,owner,true)}
            if(key !in result && peers.none{(peerVersions[it.lifetime] ?: 0)>=ScreenshotTriggers.MIN_RUNTIME_VERSION && screenshotReady[it.lifetime]==view.revision})
                result[key]="截图来源 $host 尚未就绪，需要加载新版模块（协议 ${ScreenshotTriggers.MIN_RUNTIME_VERSION}）"
        }
        view.owners.values.filter { it.provider in FileMediaTriggers.peers }.forEach { owner ->
            val peers=subscriptions.values.filter { it.alive.get() && owns(it.identity,view,owner,true) }
            if(peers.none { (peerVersions[it.lifetime] ?: 0)>=FileMediaTriggers.MIN_RUNTIME_VERSION && fileMediaReady[it.lifetime to owner.id]==view.revision })
                result.putIfAbsent("${owner.spec.processName}:${owner.provider}","文件与媒体来源尚未就绪，需要对应系统应用加载新版模块（协议 ${FileMediaTriggers.MIN_RUNTIME_VERSION}）")
        }
        if(view.owners.values.any{it.provider==TelephonyTriggers.SMS}) {
            val peers=subscriptions.values.filter{it.alive.get()&&PhoneNativeEvents.accepts(it.identity.uid,it.identity.process,it.identity.packages)}
            if(peers.none{(peerVersions[it.lifetime] ?: 0)>=TelephonyTriggers.MIN_RUNTIME_VERSION && smsReady[it.lifetime]==view.revision})
                result.putIfAbsent("phone:${TelephonyTriggers.SMS}","短信来源尚未就绪，需要电话进程加载新版模块（协议 ${TelephonyTriggers.MIN_RUNTIME_VERSION}）")
        }
        if(view.owners.values.any{it.provider==NfcTriggers.ID}) {
            val peers=subscriptions.values.filter{it.alive.get() && NfcNativeEvents.accepts(it.identity.uid,it.identity.process,it.identity.packages)}
            if(peers.none{(peerVersions[it.lifetime] ?: 0)>=NfcNativeEvents.MIN_RUNTIME_VERSION && nfcReady[it.lifetime]==view.revision})
                result.putIfAbsent("${NfcTriggers.PACKAGE}:${NfcTriggers.ID}","NFC 进程尚未就绪，需要在授权范围内加载新版模块")
        }
        return result
    }
    private val callbacks=RemoteCallbackList<IHukoriStoreListener>()
    private val notifications=Executors.newSingleThreadExecutor{r->Thread(r,"hukori-plan-notify").apply{isDaemon=true}}
    private val notificationPending=AtomicBoolean()
    private val changeSequence=java.util.concurrent.atomic.AtomicLong()
    private val closed=AtomicBoolean()
    private val connectLock=Any()
    fun publish(revision:Long,user:Int,owners:List<HookPlanOwner>) {
        check(!closed.get()){"peer_hub_closed"}
        val scopes=owners.groupBy{Scope(user,it.spec.packageName,it.spec.processName)}.mapValues{(_,rows)->rows.sortedBy{it.id}.map{
            P.Owner.newBuilder().setId(it.id).setRevision(it.revision).setSpec(RuleCodec.hook(it.spec)).setProvider(it.provider).setCommandId(it.commandId).setSmsNormal(it.smsNormal).setSmsBlocked(it.smsBlocked).setScreenshotRequested(it.screenshotRequested).setScreenshotSaved(it.screenshotSaved).build()}}
        published=Published(revision,user,scopes,scopes.values.flatten().associateBy{it.id})
        sourceReports.replaceAll { _, reports -> reports.filter { (id,report) -> published.user==report.user && published.owners[id]==report.owner } }
        disconnectedSources.entries.removeAll { (id,source) -> published.user!=source.user || published.owners[id]!=source.owner }
        peerErrors.clear();fileMediaReady.clear()
        invalidate()
    }
    fun invalidate() { changeSequence.incrementAndGet();notifyChanged() }
    private fun notifyChanged(){
        if(closed.get()||!notificationPending.compareAndSet(false,true))return
        try{notifications.execute{
            var observed=0L
            // Read the sequence before the view: a publish between these reads
            // must schedule another notification, never acknowledge an unseen view.
            try{observed=changeSequence.get();val view=published;val count=callbacks.beginBroadcast()
                try{repeat(count){runCatching{callbacks.getBroadcastItem(it).onStoreChanged(view.user,view.revision)}}}finally{callbacks.finishBroadcast()}
            }finally{notificationPending.set(false);if(changeSequence.get()!=observed)notifyChanged()}
        }}catch(_:java.util.concurrent.RejectedExecutionException){notificationPending.set(false)}
    }
    private fun effective(identity:HookPeerIdentity,user:Int)=if(identity.process=="com.android.systemui"&&identity.process in identity.packages)identity.copy(user=user)else identity
    private fun owns(identity:HookPeerIdentity,view:Published,owner:P.Owner,native:Boolean):Boolean {
        return HookPeerEventPolicy.owns(identity,view.user,owner,native)
    }
    fun page(identity:HookPeerIdentity,request:ByteArray):ByteArray=gate.withLease {
        check(!closed.get()){"peer_hub_closed"}
        require(request.size<2048);val q=P.Request.parseFrom(request);require(q.version==1)
        val view=published;val peer=effective(identity,view.user);check(q.generation==0L||q.generation==view.revision){"stale_plan"}
        val result=P.HookPlan.newBuilder().setRevision(view.revision).setUserId(view.user)
        val ordinary=peer.packages.asSequence().flatMap{view.scopes[Scope(peer.user,it,peer.process)].orEmpty().asSequence()}
        val phone=if(PhoneNativeEvents.accepts(identity.uid,identity.process,identity.packages))
            view.owners.values.asSequence().filter{it.provider==TelephonyTriggers.SMS&&owns(identity,view,it,true)} else emptySequence()
        // SystemUI's screenshot service may run as user 0 for the foreground user.
        // Project only its screenshot owner; keep menus, variables and method owners scoped normally.
        val screenshots=view.owners.values.asSequence().filter{it.provider==ScreenshotTriggers.ID&&owns(identity,view,it,true)}
        val nfc=view.owners.values.asSequence().filter{it.provider==NfcTriggers.ID && owns(identity,view,it,true)}
        val media=view.owners.values.asSequence().filter { it.provider in FileMediaTriggers.peers && owns(identity,view,it,true) }
        val rows=(ordinary.filter { it.provider!=TelephonyTriggers.SMS && it.provider!=ScreenshotTriggers.ID && it.provider!=NfcTriggers.ID && it.provider !in FileMediaTriggers.peers }+phone+screenshots+nfc+media).filter{it.id>q.key}.sortedBy{it.id}
        for(row in rows){
            if(result.ownersCount==200||result.build().serializedSize+row.serializedSize>192*1024){check(result.ownersCount>0){"owner_too_large"};result.next=result.getOwners(result.ownersCount-1).id;break}
            result.addOwners(row)
        }
        result.build().toByteArray()
    }
    fun connect(lifetime:IBinder):IHukoriHookPeer=gate.withLease { synchronized(connectLock){
        check(!closed.get()){"peer_hub_closed"}
        val identity=authenticate();require(lifetime.isBinderAlive){"peer_lifetime_dead"}
        subscriptions[lifetime]?.let{check(it.identity==identity&&it.alive.get()){"peer_identity_changed"};return@synchronized requireNotNull(channels[lifetime])}
        require(subscriptions.values.count{it.identity.uid==identity.uid&&it.identity.pid==identity.pid}<4){"peer_session_limit"}
        val subscription=Subscription(identity,lifetime);subscriptions[lifetime]=subscription
        val death=IBinder.DeathRecipient{retire(subscription)};subscription.death=death
        try{lifetime.linkToDeath(death,0)}catch(e:Throwable){retire(subscription);throw e}
        val channel=object:IHukoriHookPeer.Stub(){
            private fun acceptsCaller(oneway:Boolean=false):Boolean {
                if(!subscription.alive.get() || Binder.getCallingUid()!=identity.uid)return false
                val pid=Binder.getCallingPid()
                // Oneway Binder calls have no caller PID. Keep the authenticated UID and
                // live session capability; synchronous operations still require the bound PID.
                return pid==identity.pid || oneway && pid==0
            }
            private fun checkCaller(oneway:Boolean=false){check(acceptsCaller(oneway)){"peer_session_closed"}}
            override fun getContextMenuPlan(packageName:String):ByteArray=gate.withLease {
                checkCaller()
                require(packageName in identity.packages) { "menu_package_mismatch" }
                val peer=effective(identity,published.user)
                require(peer.user==published.user) { "menu_user_mismatch" }
                val callingIdentity=Binder.clearCallingIdentity()
                try { requireNotNull(menus) { "context_menu_unavailable" }(peer,packageName).also {
                    require(it.size<=192*1024)
                    val plan=com.hewei.hukori.model.Wire.json.decodeFromString<com.hewei.hukori.model.ContextMenuPeerPlan>(it.toString(Charsets.UTF_8))
                    plan.validate()
                    require(plan.userId==peer.user) { "menu_user_mismatch" }
                    synchronized(subscription) {
                        check(subscription.alive.get()) { "peer_session_closed" }
                        // Keep no menu titles, credentials, or captured application objects.
                        subscription.menuView=MenuView(plan.userId,plan.revision,plan.entries.map { entry -> entry.id }.toSet())
                    }
                } }
                finally { Binder.restoreCallingIdentity(callingIdentity) }
            }
            override fun reportContextMenuFailure(catalogRevision:Long,userId:Int,message:String)=gate.withLease {
                val view=subscription.menuView
                if(!acceptsCaller(oneway=true) || view==null || view.user!=userId || view.revision!=catalogRevision ||
                    effective(identity,published.user).user!=userId || published.user!=userId || message.isBlank() || message.length>512) {
                    rejected.incrementAndGet();return@withLease
                }
                onContextMenuFailure?.invoke(userId,catalogRevision,view.ids,message)
            }
            override fun getProtocolVersion():Int=gate.withLease{checkCaller();Protocol.RUNTIME_VERSION}
            // These published slots are tombstones, with no listener or layout ownership.
            override fun reserved11(ignored:IBinder?):ByteArray=gate.withLease {
                checkCaller();throw UnsupportedOperationException("peer_transaction_retired")
            }
            override fun reserved12(ignored:IBinder?):Unit=gate.withLease {
                checkCaller();throw UnsupportedOperationException("peer_transaction_retired")
            }
            override fun reserved13(ignored:ByteArray?):Unit=gate.withLease {
                checkCaller();throw UnsupportedOperationException("peer_transaction_retired")
            }
            override fun attachTileTelephony(peer:IHukoriTileTelephonyPeer)=gate.withLease {
                checkCaller()
                require(identity.uid == 1001 && PhoneNativeEvents.accepts(identity.uid,identity.process,identity.packages)) { "tile_telephony_peer_identity" }
                val binder=peer.asBinder()
                require(binder.isBinderAlive) { "tile_telephony_peer_dead" }
                synchronized(subscription) {
                    checkCaller()
                    synchronized(tileTelephonyLock) {
                        check(tileTelephonyPeers.containsKey(subscription.lifetime) || tileTelephonyPeers.size < 16) { "tile_telephony_peers_full" }
                        if(tileTelephonyPeers[subscription.lifetime]?.binder !== binder) {
                            tileTelephonyPeers[subscription.lifetime]=TileTelephonyRegistration(subscription,peer,binder)
                            tileTelephonyRevision++
                        }
                    }
                }
            }
            override fun attachScreen(peer:IHukoriScreenPeer)=gate.withLease {checkCaller();require(identity.process.substringBefore(':') !in ScreenshotNativeEvents.vendors) { "screenshot_peer_has_no_screen_host" };screen?.attach(identity,peer);subscription.screenPeer=peer;if(!subscription.alive.get())screen?.detach(identity,peer);Unit}
            override fun screenChanged(displayId:Int,windowId:Int,sourceId:String?,text:String?)=gate.withLease {checkCaller(oneway=true);require(identity.process.substringBefore(':') !in ScreenshotNativeEvents.vendors) { "screenshot_peer_has_no_screen_host" };screen?.changed(identity,displayId,windowId,sourceId?.takeIf { it.length <= 64 },text?.takeIf { it.length <= 8192 });Unit}
            override fun registerLifecycleListener(listener:IHukoriRuntimeLifecycle)=gate.withLease{checkCaller();subscription.lifecycle=listener}
            override fun close()=gate.withLease{checkCaller();retire(subscription)}
            override fun getPlan(request:ByteArray):ByteArray=gate.withLease{
                checkCaller();val result=page(identity,request)
                peerPlanRevisions[lifetime]=P.HookPlan.parseFrom(result).revision
                val operation=P.Request.parseFrom(request).operation
                peerVersions[lifetime]=operation.takeIf{it.startsWith("hook-plan:")}?.substringAfter(':')?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                sourcesChanged()
                result
            }
            override fun registerListener(listener:IHukoriStoreListener)=gate.withLease{checkCaller();synchronized(subscription){
                if(subscription.listener?.asBinder()==listener.asBinder())return@withLease
                check(subscription.alive.get()&&subscription.listener==null){"peer_listener_reused"}
                subscription.listener=listener;callbacks.register(listener);Unit
            }}
            override fun variables(request:ByteArray):ByteArray=gate.withLease {
                checkCaller();require(request.size<=192*1024)
                val view=published;val peer=effective(identity,view.user)
            com.hewei.hukori.model.DictionaryValues.checkJsonDepth(request.toString(Charsets.UTF_8))
                val q=com.hewei.hukori.model.Wire.json.decodeFromString<com.hewei.hukori.model.VariableRequest>(request.toString(Charsets.UTF_8))
                val owner=view.owners[q.hookOwner] ?: error("unknown_owner")
                require(owner.provider.isEmpty()) { "native_owner_has_no_variables" }
                require(peer.user==view.user && owner.spec.packageName in peer.packages && owner.spec.processName==peer.process)
                require(q.owner.isEmpty() || q.owner==owner.commandId){"foreign_command_parameters"}
                val callingIdentity=Binder.clearCallingIdentity()
                val reply=try{requireNotNull(variables){"variables_unavailable"}(view.user,q)}finally{Binder.restoreCallingIdentity(callingIdentity)}
                com.hewei.hukori.model.Wire.json.encodeToString(reply).toByteArray().also{require(it.size<=192*1024){"variable_response_too_large"}}
            }
            override fun submit(events:ByteArray)=gate.withLease{
                if(!acceptsCaller(oneway=true)){rejected.incrementAndGet();return@withLease}
                val view=published;val peer=effective(identity,view.user)
                try{HookPeerEventPolicy.validate(identity,view.user,view.owners,peerVersions[lifetime] ?: 0,events)
                    receive(peer,events)
                }catch(_:Exception){rejected.incrementAndGet()};Unit
            }
            override fun reportErrors(ruleIds:Array<out String>,messages:Array<out String>)=gate.withLease{
                if(!acceptsCaller(oneway=true)){rejected.incrementAndGet();return@withLease}
                val view=published;val peer=effective(identity,view.user)
                if(ruleIds.size!=messages.size||ruleIds.size>32){rejected.incrementAndGet();return@withLease}
                val errors=LinkedHashMap(peerErrors[lifetime].orEmpty())
                ruleIds.forEachIndexed{i,id->val owner=view.owners[id]
                    if(owner!=null&&owns(identity,view,owner,true)) {
                        if(owner.provider in FileMediaTriggers.peers) {
                            val key=lifetime to owner.id
                            if(messages[i].isEmpty() && peerPlanRevisions[lifetime]==view.revision && (peerVersions[lifetime] ?: 0)>=FileMediaTriggers.MIN_RUNTIME_VERSION) fileMediaReady[key]=view.revision
                            else fileMediaReady.remove(key)
                        }
                        if(owner.provider==ScreenshotTriggers.ID) {
                            if(messages[i].isEmpty() && peerPlanRevisions[lifetime]==view.revision && (peerVersions[lifetime] ?: 0)>=ScreenshotTriggers.MIN_RUNTIME_VERSION) screenshotReady[lifetime]=view.revision
                            else screenshotReady.remove(lifetime)
                        }
                        if(owner.provider==NfcTriggers.ID) {
                            if(messages[i].isEmpty() && peerPlanRevisions[lifetime]==view.revision && (peerVersions[lifetime] ?: 0)>=NfcNativeEvents.MIN_RUNTIME_VERSION)nfcReady[lifetime]=view.revision else nfcReady.remove(lifetime)
                        }
                        if(owner.provider==TelephonyTriggers.SMS) {
                            if(messages[i].isEmpty() && (peerVersions[lifetime] ?: 0)>=TelephonyTriggers.MIN_RUNTIME_VERSION) smsReady[lifetime]=view.revision
                            else smsReady.remove(lifetime)
                        }
                        val errorKey="${peer.process}:${owner.provider.ifEmpty{id}}"
                        if(messages[i].isNotEmpty())errors[errorKey]=messages[i].take(512) else errors.remove(errorKey)
                    }
                }
                peerErrors[lifetime]=errors
                sourcesChanged()
            }
            override fun reportSources(planRevision:Long,userId:Int,ownerIds:Array<out String>,ownerRevisions:LongArray,messages:Array<out String>)=gate.withLease {
                if(!acceptsCaller(oneway=true)){rejected.incrementAndGet();return@withLease}
                val view=published
                if(planRevision!=view.revision || userId!=view.user || ownerIds.size!=messages.size || ownerIds.size!=ownerRevisions.size || ownerIds.size>32 ||
                    (peerVersions[lifetime] ?: 0)<com.hewei.hukori.model.ControlCapabilities.MIN_RUNTIME_VERSION) {
                    rejected.incrementAndGet();return@withLease
                }
                val reports=LinkedHashMap<String,SourceReport>()
                ownerIds.forEachIndexed { i,id ->
                    val owner=view.owners[id]
                    if(owner!=null && owner.revision==ownerRevisions[i] && owns(identity,view,owner,true)) {
                        reports[id]=SourceReport(view.user,owner,messages[i].take(512))
                        disconnectedSources.remove(id,SourceIdentity(view.user,owner))
                    } else rejected.incrementAndGet()
                }
                sourceReports.compute(lifetime) { _, current ->
                    val latest=published
                    if(!subscription.alive.get())null
                    else (current.orEmpty()+reports).filter { (id,report) -> latest.user==report.user && latest.owners[id]==report.owner }
                }
                reportErrors(ownerIds,messages)
            }
        }
        channels[lifetime]=channel
        if(!subscription.alive.get()){channels.remove(lifetime);error("peer_lifetime_dead")}
        channel
    } }
    private fun retire(subscription:Subscription){
        val screenPeer=synchronized(subscription){
            if(!subscription.alive.compareAndSet(true,false))return
            subscription.menuView=null
            synchronized(tileTelephonyLock) {
                if(tileTelephonyPeers.remove(subscription.lifetime)!=null)tileTelephonyRevision++
            }
            subscription.screenPeer
        }
        // Closing admission before removing this row also waits out an in-flight compute.
        // No acknowledgement can be published after retirement or escape the failure report.
        sourceReports.remove(subscription.lifetime).orEmpty().forEach { (id,report) ->
            val view=published
            if(view.user==report.user && view.owners[id]==report.owner)disconnectedSources[id]=SourceIdentity(report.user,report.owner)
        }
        screen?.detach(subscription.identity,screenPeer)
        synchronized(subscription){subscription.listener?.let{callbacks.unregister(it)}
        subscription.death?.let{runCatching{subscription.lifetime.unlinkToDeath(it,0)}};subscription.death=null
        subscriptions.remove(subscription.lifetime,subscription);channels.remove(subscription.lifetime);peerErrors.remove(subscription.lifetime);peerVersions.remove(subscription.lifetime);peerPlanRevisions.remove(subscription.lifetime);screenshotReady.remove(subscription.lifetime);smsReady.remove(subscription.lifetime);nfcReady.remove(subscription.lifetime);sourceReports.remove(subscription.lifetime);fileMediaReady.keys.removeAll { it.first==subscription.lifetime }}
        sourcesChanged()
    }
    /** The existing session owns this borrowed endpoint. No remote work under management locks. */
    fun readTileTelephony(): IntArray = withTileTelephony { endpoint ->
        val value = endpoint.read()
        check(value != null && value.size == 2 &&
            ((value[0] == -1 && value[1] == -1) || (value[0] >= 0 && value[0] != Int.MAX_VALUE && value[1] in 0..1))) {
            "tile_telephony_snapshot_invalid"
        }
        value.copyOf()
    }
    fun readTileActiveSubscription(): Int = withTileTelephony { endpoint ->
        endpoint.readActiveSubscription().also {
            check(it == -1 || (it >= 0 && it != Int.MAX_VALUE)) { "tile_telephony_subscription_invalid" }
        }
    }
    private fun <T> withTileTelephony(read: (IHukoriTileTelephonyPeer) -> T): T = gate.withLease {
        check(!closed.get()) { "peer_hub_closed" }
        val (revision, registration) = synchronized(tileTelephonyLock) {
            check(tileTelephonyPeers.size == 1) { "tile_telephony_peer_missing_or_ambiguous" }
            tileTelephonyRevision to tileTelephonyPeers.values.single()
        }
        val session = registration.session
        fun current(): Boolean {
            // Binder calls stay outside the registry/session locks.
            if (closed.get() || !session.alive.get() || subscriptions[session.lifetime] !== session ||
                !session.lifetime.isBinderAlive || !registration.binder.isBinderAlive) return false
            return synchronized(tileTelephonyLock) {
                tileTelephonyRevision == revision && tileTelephonyPeers[session.lifetime] === registration
            }
        }
        check(current()) { "tile_telephony_peer_retired" }
        val value = read(registration.endpoint)
        check(current()) { "tile_telephony_peer_changed" }
        value
    }
    fun canReload():Boolean=!notificationPending.get()&&subscriptions.values.all{it.lifecycle!=null}
    /** New peers acknowledge the invalidation synchronously before the old Binder is retired. */
    fun notifyRetiring(){
        check(canReload()){"old_peer_protocol"}
        subscriptions.values.toList().forEach{subscription->
            val ready=try{subscription.lifecycle!!.onRuntimeRetiring(published.revision)}catch(_:android.os.DeadObjectException){true}
            check(ready){"peer_retirement_refused"}
            retire(subscription)
        }
    }
    fun awaitClosed(timeoutMs:Long):Boolean=notifications.awaitTermination(timeoutMs,java.util.concurrent.TimeUnit.MILLISECONDS)
    override fun close(){gate.pause();synchronized(connectLock){if(!closed.compareAndSet(false,true))return;subscriptions.values.toList().forEach(::retire);onSourcesChanged=null;onContextMenuFailure=null;callbacks.kill();notifications.shutdownNow()}}
}
