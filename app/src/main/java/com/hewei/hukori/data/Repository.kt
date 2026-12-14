package com.hewei.hukori.data

import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

import android.content.*
import android.os.*
import com.google.protobuf.ByteString
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.store.*
import com.hewei.hukori.store.proto.StoreProto as P
import io.github.libxposed.service.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import java.io.File
import java.util.UUID
import java.util.concurrent.*

enum class StoreConnectionState { CONNECTING, CONNECTED, READ_ONLY_CACHE, SELECTION_REQUIRED, READ_ONLY_RECOVERY, INCOMPATIBLE }
class Repository(
    context:Context,
    private val connectFramework:Boolean=true,
    private val ownedEngine:String?=null,
    deferBackgroundWorkUntilFirstFrame:Boolean=false,
) {
    private val applicationContext=context.applicationContext
    val imageAssets by lazy { ImageAssetStore.get(applicationContext).also(CommandClipboard::bindImages) }
    private val user=Process.myUid()/100000
    private val io=ScheduledThreadPoolExecutor(1) { r->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            r.run()
        },"hukori-client").apply { isDaemon=true }
    }
    private val peerReadyNotifier=PeerReadyNotifier {
        applicationContext.contentResolver.notifyChange(android.net.Uri.parse("content://${Wire.AUTHORITY}/${Protocol.PEER_READY_PATH}"),null)
    }
    private val connectionRequests=PeerReadyNotifier("hukori-connection",::connectionEvent)
    private val cachePrefs by lazy { applicationContext.createDeviceProtectedStorageContext().getSharedPreferences("hukori-client-cache",0) }
    private val startupSeed=if(connectFramework) StartupSnapshotStore.peekPreloaded() else null
    private val startupWorkGate=CountDownLatch(if(connectFramework && deferBackgroundWorkUntilFirstFrame && startupSeed!=null) 1 else 0)
    internal fun releaseStartupWorkGate() { startupWorkGate.countDown() }
    private fun awaitFirstFrame() {
        if(startupWorkGate.count>0L) runCatching { startupWorkGate.await(220L,TimeUnit.MILLISECONDS) }
    }
    private val applicationDirectoryDelegate = lazy { ApplicationDirectory(user) }
    private val applicationDirectory by applicationDirectoryDelegate
    private val legacyPrefs by lazy { context.createDeviceProtectedStorageContext().getSharedPreferences("hukori-store",0) }
    val external by lazy { requireUserUnlocked(); ExternalIngress(applicationContext,this) }
    val contextMenus=MutableStateFlow(ContextMenuSettings())
    val gestureShareRequest=MutableStateFlow<GestureShareRequest?>(null)
    private val executionMonitor = lazy { requireUserUnlocked(); ExecutionMonitor(context,this) }
    val executions by executionMonitor
    // Only small runtime settings and globals. Production never stores the rule library here.
    val snapshot=MutableStateFlow(RuleSnapshot())
    val applicationSets=MutableStateFlow(ApplicationSetsSettings())
    val framework=MutableStateFlow("框架未连接")
    @Volatile private var frameworkService:XposedService?=null
    val frameworkConnection=MutableStateFlow<XposedService?>(null)
    val frameworkTargets by lazy {FrameworkTargets(this)}
    @Volatile private var retiringRuntime=false
    private val connectionGate=Any()
    private val metadataGate=Any() // publication and cache writes, never remote calls
    private val localMetadataReadGate=Any()
    private var metadataPublished=false
    private var connectionTicket=0L
    private var runtimeTicket=0L
    private var storeTicket=0L
    @Volatile private var runtimeSession:RuntimeSession?=null
    @Volatile private var storeSession:StoreSession?=null
    private val retiredSessions=ConcurrentHashMap.newKeySet<StartupSession>()
    // Fixed step count, one in-flight operation per step. Idle threads leave after 15 seconds.
    private val startupWorker=ThreadPoolExecutor(4,4,15,TimeUnit.SECONDS,ArrayBlockingQueue(64),
        { task->
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                task.run()
            },"hukori-startup").apply { isDaemon=true }
        }).apply { allowCoreThreadTimeOut(true) }
    private val startupDiagnosticGate=Any()
    private var startupNotice=""
    private val startupState=MutableStateFlow<Map<String,StartupStatus>>(emptyMap())
    internal val startupStatus=startupState.asStateFlow()
    private val unlock=UserUnlockGate(applicationContext,::resumeInitialization) {
        android.util.Log.w("HukoriStartup","Unlock observation failed: ${it.javaClass.simpleName}")
    }

    internal fun requireUserUnlocked() {
        check(applicationContext.getSystemService(UserManager::class.java)?.isUserUnlocked==true) { "请首次解锁手机后重试" }
    }

    private fun sessionComplete(session: StartupSession?): Boolean {
        if (session == null || session.dead.get()) return false
        val states = session.steps.snapshot().values
        return states.isNotEmpty() && states.all { it.state == StartupState.COMPLETE }
    }

    /** Real foreground/feature/framework events can recover failed steps, even with the same Binder. */
    fun resumeStartup() {
        if (!connectFramework || retiringRuntime) return
        if (sessionComplete(runtimeSession) && sessionComplete(storeSession)) return
        requestRuntimeConnection()
    }
    private fun resumeInitialization() {
        if(retiringRuntime)return
        runtimeSession?.steps?.request()
        storeSession?.steps?.request()
        retiredSessions.forEach(::releaseSession)
    }
    private fun initializationChanged() = synchronized(startupDiagnosticGate) {
        // Bind each snapshot and its ready marker to the same connection generation.
        val activeRuntime=runtimeSession
        val activeStore=storeSession
        val states=buildMap {
            activeRuntime?.steps?.snapshot()?.forEach { (key,value)->put("runtime.$key",value) }
            activeStore?.steps?.snapshot()?.forEach { (key,value)->put("store.$key",value) }
        }
        if(activeRuntime!==runtimeSession||activeStore!==storeSession)return@synchronized
        startupState.value=states
        activeRuntime?.let { reportStartup(it,"runtime",states) }
        activeStore?.let { reportStartup(it,"store",states) }
        // Never erase a notification or execution error written by another owner.
        val failure=states.entries.firstOrNull { it.value.state==StartupState.FAILED }
        val labels=mapOf("runtime.lifecycle" to "运行时监听", "runtime.shell" to "命令服务", "runtime.external" to "外部调用",
            "runtime.attachments" to "分享附件核对", "runtime.screenshot" to "截图宿主", "runtime.notification" to "通知宿主",
            "store.hello" to "系统存储", "store.listener" to "存储监听", "store.migration" to "旧数据迁移", "store.metadata" to "配置读取", "store.globals" to "全局变量读取")
        val next=failure?.let { "${labels[it.key] ?: "连接初始化"}尚未完成，下次连接或打开应用时重试" }.orEmpty()
        if(next!=startupNotice) {
            if(next.isNotEmpty())android.util.Log.w("HukoriStartup","${failure?.key}: ${failure?.value?.failure}")
            if(startupNotice.isNotEmpty())message.compareAndSet(startupNotice,next)
            else if(next.isNotEmpty())message.compareAndSet("",next)
            startupNotice=next
        }
    }

    private fun reportStartup(session:StartupSession,kind:String,states:Map<String,StartupStatus>) {
        val own=states.filterKeys { it.startsWith("$kind.") }.values
        if(own.isNotEmpty()&&own.all{it.state==StartupState.COMPLETE}&&session.reportedReady.compareAndSet(false,true))
            android.util.Log.i("HukoriStartup","$kind ready generation=${session.id} user=$user")
        if(own.any{it.state==StartupState.WAITING_UNLOCK}&&session.reportedWaiting.compareAndSet(false,true))
            android.util.Log.i("HukoriStartup","$kind waiting for unlock generation=${session.id} user=$user")
    }

    /** Also used by the Provider when an APK update has killed the old manager process. */
    internal fun retireRuntime(expected:IBinder?=null):Boolean = runCatching {
        val sessions=synchronized(connectionGate) {
            check(expected==null||runtime.value==null||runtime.value?.asBinder()==expected){"runtime_retirement_mismatch"}
            check(runtimeSession?.host?.isIdle()!=false) { "框选尚未结束" }
            retiringRuntime=true
            runtimeTicket=++connectionTicket;storeTicket=connectionTicket
            val old=listOfNotNull(runtimeSession,storeSession)
            runtimeSession?.directory?.deactivate()
            runtimeSession=null;storeSession=null
            val hadBackend=runtime.value!=null||client!=null
            runtime.value=null;client=null;connection.value=StoreConnectionState.READ_ONLY_CACHE
            if(hadBackend)notifyPeerReady()
            old
        }
        sessions.forEach { retiredSessions+=it;it.steps.close() }
        // A cancelled future is not proof that a Binder operation has returned.
        for(session in retiredSessions.toList()) {
            session.steps.close().get(2,TimeUnit.SECONDS)
            session.release()
            retiredSessions.remove(session)
        }
        if(executionMonitor.isInitialized())kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(1500){executionMonitor.value.detachForReload()}
        }
        io.submit{}.get(2,TimeUnit.SECONDS)
        initializationChanged()
        true
    }.getOrElse{false}
    internal fun registerRuntime(binder:IBinder,store:IBinder?) {
        val ticket=synchronized(connectionGate) {
            retiringRuntime=false
            // Reserve both halves before either link can block or another request can arrive.
            runtimeTicket=++connectionTicket
            storeTicket=connectionTicket
            connectionTicket
        }
        // Store acceptance must still be attempted if the runtime link itself is dead.
        val runtimeResult=runCatching { connectRuntime(binder,ticket) }
        val storeResult=runCatching { store?.let { connectStore(it,ticket) } }
        runtimeResult.exceptionOrNull()?.let { error->storeResult.exceptionOrNull()?.let(error::addSuppressed);throw error }
        storeResult.getOrThrow()
    }
    val openDownloadManager=MutableStateFlow(false)
    val message=MutableStateFlow("")
    val connection=MutableStateFlow(StoreConnectionState.CONNECTING)
    val generation=MutableStateFlow(0L)
    private val readIndexFlow = lazy { MutableStateFlow(P.ReadIndex.getDefaultInstance()) }
    val readIndex: MutableStateFlow<P.ReadIndex> get() = readIndexFlow.value
    val storageEngine=MutableStateFlow("")
    val pendingDrafts=MutableStateFlow(0)
    val edits by lazy { CommandEditStore(context, this) }
    val runtime=MutableStateFlow<IHukoriRuntime?>(null)
    /** One discovery request plus the Provider's connection event; never retry by polling. */
    internal suspend fun acquireExternalRuntime(): IHukoriRuntime {
        resumeStartup()
        runtime.value?.let { return it }
        check(!retiringRuntime) { "运行时正在退出，请稍后重新分享" }
        ServiceDiscovery.find(ServiceDiscovery.RUNTIME)?.let(::connect)
        runtime.value?.let { return it }
        applicationContext.sendBroadcast(Intent(Protocol.MANAGER_READY).setPackage("android"))
        return kotlinx.coroutines.withTimeoutOrNull(5000) { runtime.filterNotNull().first() }
            ?: error("模块尚未连接，请在应弦中检查运行状态")
    }
    internal suspend fun externalMenuEntry(id:String): ContextMenuEntry {
        val store=client ?: run {
            kotlinx.coroutines.withTimeoutOrNull(5000) { connection.first { it==StoreConnectionState.CONNECTED } }
            client ?: error("菜单存储尚未连接")
        }
        val settings=store.entry("settings","context-menus")?.value?.toStringUtf8()
            ?.let { Wire.json.decodeFromString<ContextMenuSettings>(it).also(ContextMenuSettings::validate) }
            ?: ContextMenuSettings()
        return settings.entries.singleOrNull { it.id==id } ?: error("菜单项目已删除")
    }
    fun notificationHideRules(target: IHukoriRuntime = runtime.value ?: error("系统运行时未连接")): NotificationHideListing {
        check(runtime.value === target) { "系统运行时已切换，请刷新规则" }
        check(target.protocolVersion >= NotificationHiding.MIN_RUNTIME_VERSION) { "通知隐藏管理需要加载新版系统模块" }
        val raw = target.notificationHideRules
        require(raw.length <= 1048576); DictionaryValues.checkJsonDepth(raw, 12)
        return Wire.json.decodeFromString<NotificationHideListing>(raw).also { require(it.rules.size <= NotificationHiding.MAX_RULES) }
    }
    fun restoreNotificationHide(id: String, all: Boolean, target: IHukoriRuntime = runtime.value ?: error("系统运行时未连接")): String {
        check(runtime.value === target) { "系统运行时已切换，请刷新规则" }
        check(target.protocolVersion >= NotificationHiding.MIN_RUNTIME_VERSION) { "通知隐藏管理需要加载新版系统模块" }
        val raw = target.restoreNotificationHideRules(id, all)
        require(raw.length <= 8192); DictionaryValues.checkJsonDepth(raw, 8)
        val result = Wire.json.parseToJsonElement(raw) as kotlinx.serialization.json.JsonObject
        return (result["detail"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            ?: if ((result["status"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "SUBMITTED") "已解除隐藏规则，显示恢复已提交" else "隐藏规则已更新，显示恢复尚未确认"
    }
    fun savedWifiNetworks(): List<SavedWifiNetwork> {
        val target = runtime.value ?: error("系统运行时未连接")
        check(target.protocolVersion >= SystemStateCapabilities.MIN_RUNTIME_VERSION) { "请加载支持已保存 WiFi 读取的新版系统模块" }
        val payload = target.savedWifiNetworks
        check(payload.toByteArray().size <= 512 * 1024) { "网络列表超出读取预算" }
        val result = Wire.json.decodeFromString<List<SavedWifiNetwork>>(payload)
        check(result.size <= 1024 && result.all { it.networkId >= 0 && it.ssid.length in 1..128 }) { "网络列表格式无效" }
        check(runtime.value === target) { "系统运行时已变化，请重新选择网络" }
        return result
    }
    fun deviceCapabilityState(): DeviceCapabilityState {
        val target = runtime.value ?: error("系统运行时未连接")
        check(target.protocolVersion >= 9) { "当前已加载模块尚不支持设备能力，请在适当时机加载新版模块" }
        return Wire.json.decodeFromString(target.deviceCapabilityState)
    }
    val appearance=MutableStateFlow(startupSeed?.appearance ?: AppearancePreferences())
    private val appearanceLock = Any()
    private var appearanceRevision = 0L
    private var appearanceLocal = false
    private val savedAppearanceValue=MutableStateFlow<AppearancePreferences?>(null)
    val savedAppearance=savedAppearanceValue.asStateFlow()
    val directLayout=MutableStateFlow(startupSeed?.directLayout ?: ListPreferences())
    val autoLayout=MutableStateFlow(startupSeed?.autoLayout ?: ListPreferences())
    val collections=MutableStateFlow<List<CommandCollection>>(startupSeed?.collections ?: emptyList())
    @Volatile private var directHomeCache: CachedHomePage? = startupSeed?.directHome
    @Volatile private var autoHomeCache: CachedHomePage? = null
    private val snapshotPersistGate = Any()
    private var snapshotPersistJob: ScheduledFuture<*>? = null
    internal fun cachedHome(command: Boolean, signature: String): CachedHomePage? =
        (if (command) directHomeCache else autoHomeCache)?.takeIf { it.signature == signature }
    internal fun rememberHome(command: Boolean, page: CachedHomePage) {
        if (command) {
            if (directHomeCache == page) return
            directHomeCache = page
            scheduleStartupSnapshotWrite()
        } else {
            autoHomeCache = page
        }
    }
    private fun scheduleStartupSnapshotWrite() {
        if (!connectFramework) return
        synchronized(snapshotPersistGate) {
            snapshotPersistJob?.cancel(false)
            snapshotPersistJob = runCatching {
                io.schedule({
                    val snap = StartupSnapshot(
                        appearance = savedAppearanceValue.value ?: appearance.value,
                        directLayout = directLayout.value,
                        autoLayout = autoLayout.value,
                        collections = collections.value,
                        directHome = directHomeCache,
                    )
                    runCatching { StartupSnapshotStore.write(applicationContext, snap) }
                }, 400L, TimeUnit.MILLISECONDS)
            }.getOrNull()
        }
    }
    @Volatile var client:StoreClient?=null;private set
    private val details=object:LinkedHashMap<String,RuleDefinition>(32,.75f,true){override fun removeEldestEntry(e:MutableMap.MutableEntry<String,RuleDefinition>?)=size>32}
    private val capabilityCache=object:LinkedHashMap<String,CapabilityDefinition>(64,.75f,true){override fun removeEldestEntry(e:MutableMap.MutableEntry<String,CapabilityDefinition>?)=size>64}
    private val drafts=ConcurrentHashMap<String,String>()
    private val draftJobs=ConcurrentHashMap<String,ScheduledFuture<*>>()
    private val draftGate=Any() // only memory; never wait for Binder or the image disk gate
    private val draftVersions=HashMap<String,Long>()
    private val dirtyDrafts=LinkedHashSet<String>()
    private var draftSequence=0L
    private val assetWrites = Any()
    private val applicationSetDraftGate=Any() // memory only; UI edits never wait for durable writes
    private val applicationSetDraftOperations=kotlinx.coroutines.sync.Mutex()
    private val applicationSetDraftBusy=HashSet<String>()
    private val applicationSetManagementDrafts=ConcurrentHashMap<String,MutableStateFlow<ApplicationSetManagementDraft>>()
    private val applicationSetMemberDrafts=ConcurrentHashMap<String,MutableStateFlow<ApplicationSetMemberDraft>>()
    private val applicationSetMemberKeys=ConcurrentHashMap<String,MutableSet<String>>()
    private val cacheDir by lazy { requireUserUnlocked(); File(context.cacheDir,"store-pages").apply { mkdirs() } }
    private var localUsers:UserStores?=null
    private var localVariables:com.hewei.hukori.hook.SystemVariables?=null
    @Volatile private var migrationBlocked=false
    private val shellGate=Any()
    @Volatile private var shellBinder:IHukoriShell?=null
    private var shellBound=false
    private val shellConnection=object:ServiceConnection {
        override fun onServiceConnected(name:ComponentName,binder:IBinder){
            shellBinder=IHukoriShell.Stub.asInterface(binder)
            runtimeSession?.steps?.request(setOf("shell"))
        }
        override fun onServiceDisconnected(name:ComponentName){
            // The binding still exists; Android reconnects it. Do not bind twice.
            shellBinder=null;runtimeSession?.steps?.request(setOf("shell"))
        }
        override fun onBindingDied(name:ComponentName) { releaseShell();runtimeSession?.steps?.request(setOf("shell")) }
        override fun onNullBinding(name:ComponentName) { releaseShell() }
    }
    init {
        if(!connectFramework) {
            val local=UserStores(File(context.filesDir,if(ownedEngine==null)"owned-store" else "owned-$ownedEngine"),standaloneEngines=ownedEngine!=null)
            ownedEngine?.let{local.select(it)};localUsers=local
            lateinit var endpoint:StoreEndpoint
            val variableService=com.hewei.hukori.hook.SystemVariables(local){u,c->endpoint.notifyVariableCommit(u,c)};localVariables=variableService
            endpoint=StoreEndpoint(local,{user},parallel=ownedEngine!=null,variableRequest={u,q->variableService.request(u,q)},variableCommit=variableService::commit,flushVariables=variableService::flush,resetVariables=variableService::reset)
            client=StoreClient(endpoint,user);connection.value=StoreConnectionState.CONNECTED
            migrate();refreshMetadata()
        } else {
            io.execute {
                awaitFirstFrame()
                if(!metadataPublished) runCatching { loadCache() }.onFailure(::failed)
                unlock.observe()
                XposedServiceHelper.registerListener(object:XposedServiceHelper.OnServiceListener {
                    override fun onServiceBind(bound:XposedService){frameworkService=bound;frameworkConnection.value=bound;framework.value="${bound.frameworkName} ${bound.frameworkVersion} / API ${bound.apiVersion}";resumeStartup()}
                    override fun onServiceDied(dead:XposedService){if(frameworkService===dead){frameworkService=null;frameworkConnection.value=null;framework.value="框架连接已断开"}}
                })
            }
            requestRuntimeConnection()

        }
    }
    /** One pending demand covers a burst; no timer and no unbounded queue of discovery calls. */
    private fun requestRuntimeConnection() { if(connectFramework)connectionRequests.signal() }
    private fun connectionEvent() {
        awaitFirstFrame()
        if(retiringRuntime)return
        unlock.observe();resumeInitialization()
        if(client==null)runCatching { ServiceDiscovery.find(ServiceDiscovery.STORE)?.let(::connectStore) }.onFailure(::failed)
        if(runtime.value==null)runCatching { ServiceDiscovery.find(ServiceDiscovery.RUNTIME)?.let(::connect) }.onFailure(::failed)
        if(!retiringRuntime && (client==null || runtime.value==null))runCatching {
            applicationContext.sendBroadcast(Intent(Protocol.MANAGER_READY).setPackage("android"))
        }.onFailure(::failed)
    }
    private fun failed(e:Throwable){message.value=e.message ?: "系统存储不可用"}
    fun requestHookScope(packageName:String,done:(String)->Unit){
        require(packageName.isNotBlank())
        val service=frameworkService ?: error("框架尚未连接，请先启用应弦模块")
        val target=if(packageName=="android")"system" else packageName
        if(target in service.scope){done("此应用已在框架作用域中");return}
        service.requestScope(listOf(target),object:XposedService.OnScopeEventListener{
            override fun onScopeRequestApproved(scopes:MutableList<String>){done("作用域已启用，目标应用下次启动时生效")}
            override fun onScopeRequestFailed(message:String){done("作用域申请未完成：$message")}
        })
    }
    private fun writable():StoreClient = synchronized(connectionGate) {
        check(connection.value==StoreConnectionState.CONNECTED){"系统存储未连接或为只读状态"}
        client ?: error("系统存储未连接")
    }
    private fun bindShell():IHukoriShell? {
        val bind=synchronized(shellGate) { if(shellBound)false else { shellBound=true;true } }
        if(bind)try {
            check(applicationContext.bindService(Intent(applicationContext,AppShellService::class.java),shellConnection,Context.BIND_AUTO_CREATE)) { "Shell 服务尚未绑定" }
        } catch(error:Exception) { synchronized(shellGate){shellBound=false};throw error }
        return shellBinder
    }
    private fun releaseShell() {
        val bound=synchronized(shellGate) { shellBinder=null;if(shellBound){shellBound=false;true}else false }
        if(bound)try { applicationContext.unbindService(shellConnection) }
        catch(_:IllegalArgumentException) { /* Already unbound by Android. */ }
        catch(error:Exception) { synchronized(shellGate){shellBound=true};throw error }
    }

    private abstract inner class StartupSession(val binder:IBinder,val id:Long) {
        val reportedReady=java.util.concurrent.atomic.AtomicBoolean()
        val reportedWaiting=java.util.concurrent.atomic.AtomicBoolean()
        val dead=java.util.concurrent.atomic.AtomicBoolean()
        val releasing=java.util.concurrent.atomic.AtomicBoolean()
        abstract val steps:StartupSteps
        abstract val death:IBinder.DeathRecipient
        abstract fun release()
    }
    private inner class RuntimeSession(val endpoint:IHukoriRuntime,id:Long):StartupSession(endpoint.asBinder(),id) {
        val directory = applicationDirectory.connection()
        @Volatile var host:com.hewei.hukori.screenshot.ScreenshotHost?=null
        private var listenerAttempted=false
        private var unlinked=false
        private val listener=object:IHukoriRuntimeLifecycle.Stub(){
            override fun onRuntimeRetiring(generation:Long):Boolean =
                if(runtimeSession!==this@RuntimeSession)true else retireRuntime(binder)
        }
        fun current()=runtimeSession===this&&!retiringRuntime&&!dead.get()
        override val death=IBinder.DeathRecipient {
            dead.set(true)
            val lost=synchronized(connectionGate) {
                if(runtimeSession===this){directory.deactivate();runtimeSession=null;runtime.value=null;notifyPeerReady();true}else false
            }
            if(lost){stopSession(this);initializationChanged();requestRuntimeConnection()}
        }
        override val steps:StartupSteps=StartupSteps(startupWorker,{unlock.isUnlocked},::current,::initializationChanged,listOf(
            StartupSteps.Step("lifecycle") {
                if(endpoint.protocolVersion>=5) { listenerAttempted=true;endpoint.registerLifecycleListener(listener) };true
            },
            StartupSteps.Step("directory", credentialProtected=true) { directory.attach(endpoint); true },
            StartupSteps.Step("shell") {
                val shell=bindShell()
                if(shell==null)false else { if(current())endpoint.attachShell(shell);true }
            },
            StartupSteps.Step("external",credentialProtected=true) { external;true },
            StartupSteps.Step("attachments",credentialProtected=true,after=setOf("external")) {
                kotlinx.coroutines.runBlocking { external.initialize(endpoint,::current) };true
            },
            StartupSteps.Step("screenshot",credentialProtected=true) {
                if(endpoint.protocolVersion>=ScreenshotAction.MIN_RUNTIME_VERSION) {
                    val value=host ?: com.hewei.hukori.screenshot.ScreenshotHost(applicationContext,applicationContext,false) {
                        DialogCaller.enforceUid(Process.SYSTEM_UID)
                    }.also { host=it }
                    if(current())endpoint.attachScreenshotHost(value,true)
                };true
            },
            StartupSteps.Step("notification",credentialProtected=true) { AppNotificationBridge.ready(endpoint);true },
        ))
        @Synchronized override fun release() {
            check(steps.close().isDone) { "运行时初始化仍在退出" }
            releaseResources(
                { if(!unlinked){
                    if(!dead.get()&&binder.isBinderAlive)try {binder.unlinkToDeath(death,0)} catch(_:NoSuchElementException) { /* Binder already died. */ }
                    unlinked=true
                } },
                { directory.release() },
                { if(listenerAttempted) {
                    if(!dead.get()&&binder.isBinderAlive)endpoint.unregisterLifecycleListener(listener)
                    listenerAttempted=false
                } },
                { host?.let { check(it.isIdle()){ "框选尚未结束" };it.close();check(it.awaitClosed(1500)){"截图宿主仍在退出"};host=null } },
            )
        }
    }

    private inner class StoreSession(val store:StoreClient,id:Long):StartupSession(store.remote.asBinder(),id) {
        val metadataReadGate=Any()
        @Volatile private var needsMigration=true
        @Volatile private var listenerRegistered=false
        private var listenerAttempted=false
        private var unlinked=false
        fun current()=storeSession===this&&!retiringRuntime&&!dead.get()
        private val listener=object:IHukoriStoreListener.Stub(){
            override fun onStoreChanged(userId:Int,value:Long) {
                if(userId==user&&current()&&listenerRegistered)steps.request(setOf("metadata","globals"))
            }
        }
        override val death=IBinder.DeathRecipient {
            dead.set(true)
            val lost=synchronized(connectionGate) {
                if(storeSession===this){storeSession=null;client=null;connection.value=StoreConnectionState.READ_ONLY_CACHE;notifyPeerReady();true}else false
            }
            if(lost){stopSession(this);initializationChanged();requestRuntimeConnection()}
        }
        override val steps:StartupSteps=StartupSteps(startupWorker,{unlock.isUnlocked||!needsMigration},::current,::initializationChanged,listOf(
            StartupSteps.Step("hello") {
                val hello=store.request("hello")
                if(!current())false else if(hello.libraryVersion<3) {
                    synchronized(connectionGate){if(current())acceptLibrary(hello)};false
                } else if(hello.engine=="pending") {
                    synchronized(connectionGate){if(current())connection.value=StoreConnectionState.SELECTION_REQUIRED};false
                } else { needsMigration=store.entry("migration","app-v1")==null;true }
            },
            StartupSteps.Step("listener",after=setOf("hello")) {
                listenerAttempted=true
                store.remote.registerListener(listener)
                listenerRegistered=true
                // The endpoint does not replay its current state when registering a listener.
                // Merge a refresh with any initial read, including notifications during registration.
                steps.request(setOf("metadata"))
                true
            },
            StartupSteps.Step("migration",credentialProtected=true,after=setOf("hello")) {
                if(needsMigration)migrate(store,::current)
                synchronized(connectionGate){if(current())migrationBlocked=false};true
            },
            StartupSteps.Step("metadata",after=setOf("migration")) { refreshMetadata(store, includeGlobals = false);true },
            StartupSteps.Step("globals",after=setOf("metadata")) { refreshGlobals(store);true },
        ))
        @Synchronized override fun release() {
            check(steps.close().isDone) { "存储初始化仍在退出" }
            releaseResources(
                { if(!unlinked){
                    if(!dead.get()&&binder.isBinderAlive)try {binder.unlinkToDeath(death,0)} catch(_:NoSuchElementException) { /* Binder already died. */ }
                    unlinked=true
                } },
                { if(listenerAttempted) {
                    listenerRegistered=false
                    if(!dead.get()&&binder.isBinderAlive)store.remote.unregisterListener(listener)
                    listenerAttempted=false
                } },
            )
        }
    }
    private fun releaseResources(vararg operations:()->Unit) {
        var failure:Exception?=null
        for(operation in operations)try { operation() }catch(error:Exception){
            if(failure==null)failure=error else failure.addSuppressed(error)
        }
        failure?.let { throw it }
    }
    private fun stopSession(session:StartupSession) {
        retiredSessions+=session
        session.steps.close().thenRun { releaseSession(session) }
    }
    private fun releaseSession(session:StartupSession) {
        if(!session.steps.close().isDone||!session.releasing.compareAndSet(false,true))return
        try { startupWorker.execute {
            runCatching { session.release() }.onSuccess { retiredSessions.remove(session) }
                .onFailure { android.util.Log.w("HukoriStartup","Connection cleanup pending: ${it.javaClass.simpleName}") }
            session.releasing.set(false)
        } } catch(_:RejectedExecutionException) { session.releasing.set(false) /* Retained until the next actual event. */ }
    }

    fun connect(binder:IBinder) {
        val ticket=synchronized(connectionGate) {
            if(retiringRuntime)return
            runtimeTicket=++connectionTicket
            runtimeTicket
        }
        connectRuntime(binder,ticket)
    }
    private fun connectRuntime(binder:IBinder,ticket:Long) {
        val same=synchronized(connectionGate) {
            check(!retiringRuntime&&ticket==runtimeTicket) { "运行时连接已失效" }
            runtimeSession?.takeIf { it.binder==binder }.also {
                if(it==null)check(retiredSessions.size<16){"旧连接尚未退出"}
            }
        }
        same?.let { it.steps.request();return }
        val next=RuntimeSession(IHukoriRuntime.Stub.asInterface(binder),ticket)
        try { binder.linkToDeath(next.death,0) } catch(error:Exception) { next.steps.close();throw error }
        val old=try { synchronized(connectionGate) {
            check(!retiringRuntime&&ticket==runtimeTicket&&!next.dead.get()&&binder.isBinderAlive) { "运行时连接已失效" }
            val previous=runtimeSession;next.directory.activate();runtimeSession=next;runtime.value=next.endpoint;notifyPeerReady();previous
        } } catch(error:Exception) { stopSession(next);throw error }
        old?.let(::stopSession)
        next.steps.request()
    }
    private fun notifyPeerReady() { peerReadyNotifier.signal() }
    fun connectStore(binder:IBinder) {
        val ticket=synchronized(connectionGate) {
            if(retiringRuntime)return
            storeTicket=++connectionTicket
            storeTicket
        }
        connectStore(binder,ticket)
    }
    private fun connectStore(binder:IBinder,ticket:Long) {
        val same=synchronized(connectionGate) {
            check(!retiringRuntime&&ticket==storeTicket) { "存储连接已失效" }
            storeSession?.takeIf { it.binder==binder }.also {
                if(it==null)check(retiredSessions.size<16){"旧连接尚未退出"}
            }
        }
        same?.let { it.steps.request();return }
        val next=StoreSession(StoreClient(IHukoriStore.Stub.asInterface(binder),user),ticket)
        try { binder.linkToDeath(next.death,0) } catch(error:Exception) { next.steps.close();throw error }
        val old=try { synchronized(connectionGate) {
            check(!retiringRuntime&&ticket==storeTicket&&!next.dead.get()&&binder.isBinderAlive) { "存储连接已失效" }
            val previous=storeSession;storeSession=next;client=next.store;migrationBlocked=true
            connection.value=StoreConnectionState.READ_ONLY_CACHE;notifyPeerReady();previous
        } } catch(error:Exception) { stopSession(next);throw error }
        synchronized(capabilityCache){capabilityCache.clear()}
        old?.let(::stopSession)
        next.steps.request()
    }
    fun refreshStorageStatus(){val c=client ?: return;val s=c.request("status");readIndex.value=s.readIndex;storageEngine.value=s.engine}
    fun rebuildReadIndex(){writable().request("rebuild_index");refreshStorageStatus()}
    fun selectEngine(engine:String){val c=client ?: error("系统后端未连接");check(acceptLibrary(c.request("hello"))){"请更新系统后端"};c.request("select_engine"){key=engine};migrationBlocked=true;connection.value=StoreConnectionState.READ_ONLY_CACHE;storeSession?.steps?.request(setOf("hello","migration","metadata")) ?: run {migrate();refreshMetadata()}}
    fun publish():Boolean=connection.value==StoreConnectionState.CONNECTED
    fun acceptRuntimeSnapshot(payload:String){error("旧整包配置写入已停用")}
    private fun loadCache() {
        if(synchronized(connectionGate){ metadataPublished })return
        val values=cachePrefs.getString("settings",null)?.let { Wire.json.decodeFromString<Map<String,String>>(it) }
        val settings=values?.let(::decodeSettings)
        synchronized(metadataGate) {
            synchronized(connectionGate) {
                // A disk read started at construction can return after a live store publication.
                if(metadataPublished)return
                settings?.let(::applySettings)
                if(client==null)connection.value=StoreConnectionState.READ_ONLY_CACHE
            }
            values?.get("recent-icons")?.let { cachePrefs.edit().putString("recent-icons",it).apply() }
        }
    }
    private data class DecodedSettings(
        val appearance:Result<AppearancePreferences>,
        val directLayout:Result<ListPreferences>,
        val autoLayout:Result<ListPreferences>,
        val runtime:Result<RuntimePreferences>,
        val collections:Result<List<CommandCollection>>,
        val contextMenus:ContextMenuSettings,
        val applicationSets:Result<ApplicationSetsSettings>,
    )
    private fun decodeSettings(values:Map<String,String>) = DecodedSettings(
        appearance=runCatching {
            values["appearance"]?.let { Wire.json.decodeFromString<AppearancePreferences>(it).normalized() } ?: AppearancePreferences()
        },
        directLayout=runCatching { values["layout:direct"]?.let(::decodeListPreferences) ?: ListPreferences() },
        autoLayout=runCatching { values["layout:auto"]?.let(::decodeListPreferences) ?: ListPreferences() },
        runtime=runCatching { values["runtime"]?.let { Wire.json.decodeFromString<RuntimePreferences>(it) } ?: RuntimePreferences() },
        collections=runCatching { values["collections"]?.let { Wire.json.decodeFromString<List<CommandCollection>>(it) } ?: emptyList() },
        contextMenus=values["context-menus"]?.let {
            runCatching { Wire.json.decodeFromString<ContextMenuSettings>(it).also(ContextMenuSettings::validate) }.getOrNull()
        } ?: ContextMenuSettings(),
        applicationSets=runCatching {
            values["application-sets"]?.let { Wire.json.decodeFromString<ApplicationSetsSettings>(it).validate() } ?: ApplicationSetsSettings()
        },
    )
    /** Only decoded immutable values enter the connection gate; malformed fields keep their prior policy. */
    private fun applySettings(settings:DecodedSettings) {
        settings.appearance.onSuccess {
            synchronized(appearanceLock) { if(!appearanceLocal)appearance.value=it }
            savedAppearanceValue.value=it
        }.onFailure(::failed)
        settings.directLayout.onSuccess { directLayout.value=it }.onFailure(::failed)
        settings.autoLayout.onSuccess { autoLayout.value=it }.onFailure(::failed)
        settings.runtime.onSuccess { snapshot.value=snapshot.value.copy(runtime=it) }.onFailure(::failed)
        settings.collections.onSuccess { collections.value=it }.onFailure(::failed)
        contextMenus.value=settings.contextMenus
        applicationSets.value=settings.applicationSets.onFailure(::failed).getOrDefault(ApplicationSetsSettings())
    }
    private fun acceptLibrary(response:P.Response):Boolean {
        if(response.libraryVersion>=3)return true
        connection.value=StoreConnectionState.INCOMPATIBLE
        message.value="系统存储版本较旧，请更新后端"
        return false
    }
    private fun refreshMetadata(target:StoreClient?=client, includeGlobals:Boolean=true) {
        val c=target ?: return
        val readGate=synchronized(connectionGate) {
            if(client!==c)return
            storeSession?.takeIf { it.store===c }?.metadataReadGate ?: localMetadataReadGate
        }
        // A blocked old endpoint cannot hold up the replacement's initial read.
        synchronized(readGate) {
            if(client!==c)return
            val status=c.request("status")
            if(status.libraryVersion<3) {
                synchronized(connectionGate){if(client===c)acceptLibrary(status)}
                return
            }
            val values=c.entries("settings").associate { it.key to it.value.toStringUtf8() }
            val settings=decodeSettings(values)
            val encodedSettings=Wire.json.encodeToString(values)
            var readGeneration=status.generation
            val globals=if(includeGlobals) readGlobalsMap(c) { readGeneration=maxOf(readGeneration,it) } else null
            synchronized(metadataGate) {
                synchronized(connectionGate) {
                    if(client!==c)return
                    generation.value=readGeneration
                    readIndex.value=status.readIndex;storageEngine.value=status.engine
                    connection.value=if(status.readOnly)StoreConnectionState.READ_ONLY_RECOVERY else if(migrationBlocked)StoreConnectionState.READ_ONLY_CACHE else StoreConnectionState.CONNECTED
                    applySettings(settings)
                    snapshot.value=if(globals!=null) snapshot.value.copy(generation=readGeneration,globals=globals)
                        else snapshot.value.copy(generation=readGeneration)
                    metadataPublished=true
                }
                // Persist in publication order, without holding the Binder acceptance gate.
                val edit=cachePrefs.edit().putString("settings",encodedSettings)
                values["recent-icons"]?.let { edit.putString("recent-icons",it) }
                edit.apply()
                scheduleStartupSnapshotWrite()
            }
            if(!connectFramework)snapshot.value=snapshot.value.copy(rules=allCards().map { getRule(it.id) })
        }
    }
    private fun readGlobalsMap(c:StoreClient, onGeneration:(Long)->Unit):Map<String,VariableValue> =
        if(!connectFramework || runCatching{runtime.value?.protocolVersion ?: 0}.getOrDefault(0)>=14)
            readVariablePage("",false){q->c.variables(q).also{onGeneration(it.generation)}}.values
        else c.entries("globals").associate { it.key to Wire.json.decodeFromString<VariableValue>(it.value.toStringUtf8()) }
    private fun refreshGlobals(target:StoreClient?=client) {
        val c=target ?: return
        val readGate=synchronized(connectionGate) {
            if(client!==c)return
            storeSession?.takeIf { it.store===c }?.metadataReadGate ?: localMetadataReadGate
        }
        synchronized(readGate) {
            if(client!==c)return
            var readGeneration=generation.value
            val globals=readGlobalsMap(c) { readGeneration=maxOf(readGeneration,it) }
            synchronized(metadataGate) {
                synchronized(connectionGate) {
                    if(client!==c)return
                    if(readGeneration>generation.value)generation.value=readGeneration
                    snapshot.value=snapshot.value.copy(generation=maxOf(snapshot.value.generation,readGeneration),globals=globals)
                }
            }
        }
    }
    private fun entry(domain:String,key:String,value:String,secret:Boolean=false)=P.Entry.newBuilder().setDomain(domain).setKey(key).setValue(ByteString.copyFromUtf8(value)).setSecret(secret).build()
    val applicationCatalog get() = applicationDirectory.snapshots
    internal val directoryProfiles get() = applicationDirectory.profiles
    internal fun applicationCatalog(profile: ApplicationDirectoryWire.Profile, modules: Boolean = false) = applicationDirectory.view(profile, modules)
    internal suspend fun searchApplicationDirectory(profile: ApplicationDirectoryWire.Profile, query: String, revision: Long) =
        applicationDirectory.search(profile, query, revision)
    internal suspend fun applicationComponents(profile: ApplicationDirectoryWire.Profile, pkg: String, revision: Long, kind: ApplicationDirectoryWire.ComponentKind) =
        applicationDirectory.components(profile, pkg, revision, kind)
    internal suspend fun applicationIcon(profile: ApplicationDirectoryWire.Profile, pkg: String, revision: Long) =
        applicationDirectory.icon(profile, pkg, revision)
    fun prepareApplicationCatalog(modules: Boolean = false) = applicationDirectory.request(modules)
    suspend fun installedApplications():List<ApplicationCatalogEntry> = applicationDirectory.snapshot()
    fun closeApplicationDirectory() { if (applicationDirectoryDelegate.isInitialized()) applicationDirectory.close() }
    internal fun closeStartup() {
        synchronized(snapshotPersistGate) { snapshotPersistJob?.cancel(false); snapshotPersistJob = null }
        connectionRequests.close()
        check(connectionRequests.awaitClosed(3000)) { "连接发现仍在退出" }
        unlock.close()
        check(retireRuntime()) { "连接仍在退出" }
        releaseShell()
        startupWorker.shutdown()
        check(startupWorker.awaitTermination(3,TimeUnit.SECONDS)) { "初始化仍在退出" }
        peerReadyNotifier.close()
    }
    /** Durable operations suspend one another; synchronous input only takes the memory gate. */
    private suspend fun <T> applicationSetDraftOperation(key:String, operation:()->T):T = applicationSetDraftOperations.withLock {
        synchronized(applicationSetDraftGate) { check(applicationSetDraftBusy.add(key)) }
        try { operation() }
        finally { synchronized(applicationSetDraftGate) { applicationSetDraftBusy.remove(key) } }
    }
    suspend fun openApplicationSetManagementDraft(key:String):MutableStateFlow<ApplicationSetManagementDraft> = withContext(kotlinx.coroutines.Dispatchers.IO) {
        applicationSetDraftOperation(key) {
            applicationSetManagementDrafts[key]?.let{return@applicationSetDraftOperation it}
            val value=loadDraft(key)?.let { Wire.json.decodeFromString<ApplicationSetManagementDraft>(it).also(::validateApplicationSetManagementDraft) }
                ?: applicationSets.value.let { ApplicationSetManagementDraft(it,it) }
            val session=applicationSetManagementDrafts.putIfAbsent(key,MutableStateFlow(value)) ?: applicationSetManagementDrafts.getValue(key)
            applicationSetMemberKeys.computeIfAbsent(key){ConcurrentHashMap.newKeySet()}
                .addAll(session.value.memberDraftIds.map { ApplicationSetDraftKeys.member(key,it) })
            session
        }
    }
    fun updateApplicationSetManagementDraft(key:String,draft:ApplicationSetManagementDraft) {
        synchronized(applicationSetDraftGate) {
            check(key !in applicationSetDraftBusy) { "应用集草稿正在保存或关闭" }
            validateApplicationSetManagementDraft(draft)
            val session=applicationSetManagementDrafts[key] ?: error("应用集编辑会话已结束")
            session.value=draft
            writeDraft(key,Wire.json.encodeToString(draft))
        }
    }
    fun restoreDeletedApplicationSet(key:String,set:ApplicationSet,originalIndex:Int) {
        synchronized(applicationSetDraftGate) {
            check(key !in applicationSetDraftBusy) { "应用集草稿正在保存或关闭" }
            val current=applicationSetManagementDrafts[key]?.value ?: error("应用集编辑会话已结束")
            updateApplicationSetManagementDraft(key,current.restoreDeletedSet(set,originalIndex))
        }
    }
    private fun validateApplicationSetManagementDraft(draft:ApplicationSetManagementDraft) {
        draft.baseline.validate();draft.working.validate()
        require(draft.memberDraftIds.size<=ApplicationSetCapabilities.MAX_SETS &&
            draft.memberDraftIds.all { ApplicationSetCapabilities.validId(it) && !ApplicationSetCapabilities.isBuiltin(it) }) { "应用集条目草稿索引无效" }
    }
    /** Commit related drafts/settings atomically through the same durable gate as ordinary drafts. */
    private fun commitApplicationSetDraftMutation(mutation:P.Mutation):P.Commit = synchronized(assetWrites) {
        val result=commitWithImages(mutation)
        synchronized(draftGate) {
            val puts=mutation.putsList.filter { it.domain=="draft" }.associate { it.key to it.value.toStringUtf8() }
            val removes=mutation.removesList.filter { it.domain=="draft" }.map { it.key }.toSet()
            (puts.keys+removes).forEach { key ->
                draftJobs.remove(key)?.cancel(false)
                dirtyDrafts.remove(key)
                ++draftSequence // invalidates reads started before this durable transition
                if(key in removes) { drafts.remove(key);draftVersions.remove(key) }
                else { drafts[key]=puts.getValue(key);draftVersions[key]=draftSequence }
                imageAssets.working("legacy:$key",emptySet())
            }
            pendingDrafts.value=dirtyDrafts.size
        }
        result
    }
    private fun persistApplicationSetDraftChanges(puts:Map<String,String>,removes:Set<String>):P.Commit {
        check(puts.keys.intersect(removes).isEmpty())
        val mutation=P.Mutation.newBuilder()
        puts.forEach { (key,value) ->
            require(value.toByteArray().size<=IndexedRuleStore.BODY_BYTES)
            mutation.addPuts(entry("draft",key,value))
        }
        removes.forEach { mutation.addRemoves(entry("draft",it,"")) }
        return commitApplicationSetDraftMutation(mutation.build())
    }
    suspend fun openApplicationSetMemberDraft(parentKey:String,setId:String,create:Boolean=false):MutableStateFlow<ApplicationSetMemberDraft> = withContext(kotlinx.coroutines.Dispatchers.IO) {
        applicationSetDraftOperation(parentKey) {
            val parent=applicationSetManagementDrafts[parentKey] ?: error("应用集管理会话已结束")
            require(ApplicationSetCapabilities.validId(setId) && !ApplicationSetCapabilities.isBuiltin(setId)) { "应用集 ID 无效" }
            val set=parent.value.working.find(setId)
            check(if(create)set==null else set!=null) { if(create)"应用集 ID 已存在" else "应用集不存在" }
            if(setId !in parent.value.memberDraftIds) {
                val next=parent.value.copy(memberDraftIds=parent.value.memberDraftIds+setId)
                persistApplicationSetDraftChanges(mapOf(parentKey to Wire.json.encodeToString(next)),emptySet())
                parent.value=next
            }
            val key=ApplicationSetDraftKeys.member(parentKey,setId)
            applicationSetMemberKeys.computeIfAbsent(parentKey){ConcurrentHashMap.newKeySet()}.add(key)
            applicationSetMemberDrafts[key]?.let { session ->
                check((session.value.baselineName==null)==create) { "应用集编辑类型不匹配" }
                return@applicationSetDraftOperation session
            }
            val value=loadDraft(key)?.let { Wire.json.decodeFromString<ApplicationSetMemberDraft>(it) }
                ?: ApplicationSetMemberDraft(set?.name,set?.name.orEmpty(),set?.packages.orEmpty(),set?.packages.orEmpty(),
                    set?.description.orEmpty(),set?.description.orEmpty())
            check((value.baselineName==null)==create) { "应用集编辑类型不匹配" }
            require(value.workingDescription.length <= ApplicationSetCapabilities.MAX_DESCRIPTION_LENGTH) { "应用集描述过长" }
            require(value.workingName.length<=ApplicationSetCapabilities.MAX_NAME_LENGTH) { "应用集名称过长" }
            ApplicationSetCapabilities.validatePackageDraft(value.workingPackages)
            require(value.baselinePackages.size<=ApplicationSetCapabilities.MAX_PACKAGES_PER_SET &&
                value.baselinePackages.distinct().size==value.baselinePackages.size && value.baselinePackages.all(ApplicationActions::validPackage)) { "应用集基线成员草稿无效" }
            applicationSetMemberDrafts.putIfAbsent(key,MutableStateFlow(value)) ?: applicationSetMemberDrafts.getValue(key)
        }
    }
    fun updateApplicationSetMemberDraft(parentKey:String,setId:String,draft:ApplicationSetMemberDraft) {
        synchronized(applicationSetDraftGate) {
            check(parentKey !in applicationSetDraftBusy) { "应用集草稿正在保存或关闭" }
            ApplicationSetCapabilities.validatePackageDraft(draft.workingPackages)
            require(draft.workingDescription.length <= ApplicationSetCapabilities.MAX_DESCRIPTION_LENGTH) { "应用集描述过长" }
            require(draft.workingName.length<=ApplicationSetCapabilities.MAX_NAME_LENGTH) { "应用集名称过长" }
            val key=ApplicationSetDraftKeys.member(parentKey,setId)
            val session=applicationSetMemberDrafts[key] ?: error("应用集成员编辑会话已结束")
            session.value=draft
            writeDraft(key,Wire.json.encodeToString(draft))
        }
    }
    suspend fun applyApplicationSetMemberDraft(parentKey:String,setId:String):Unit = withContext(kotlinx.coroutines.Dispatchers.IO) {
        applicationSetDraftOperation(parentKey) {
            val key=ApplicationSetDraftKeys.member(parentKey,setId)
            val member=applicationSetMemberDrafts[key]?.value ?: error("应用集成员编辑会话已结束")
            val parent=applicationSetManagementDrafts[parentKey] ?: error("应用集管理会话已结束")
            val settings=parent.value.working
            val set=settings.find(setId)
            val next=if(member.baselineName==null) {
                check(set==null) { "应用集 ID 已存在" }
                ApplicationSetCapabilities.create(settings,member.workingName,member.workingPackages,setId,member.workingDescription)
            } else {
                val current=set ?: error("应用集已从管理草稿中移除")
                check((current.name==member.baselineName || current.name==member.workingName) &&
                    (current.packages==member.baselinePackages || current.packages==member.workingPackages) &&
                    (current.description==member.baselineDescription || current.description==member.workingDescription)) { "应用集已在管理草稿中修改，请重新打开" }
                val name=member.workingName.trim()
                if(current.name==name && current.description==member.workingDescription && current.packages==member.workingPackages) settings
                else settings.copy(sets=settings.sets.map {
                    if(it.id==setId) it.copy(name=name,description=member.workingDescription,packages=member.workingPackages,
                        updatedAt=maxOf(System.currentTimeMillis(),it.createdAt)) else it
                }).validate()
            }
            val parentNext=parent.value.copy(working=next,memberDraftIds=parent.value.memberDraftIds-setId)
            persistApplicationSetDraftChanges(mapOf(parentKey to Wire.json.encodeToString(parentNext)),setOf(key))
            parent.value=parentNext
            applicationSetMemberDrafts.remove(key)
            applicationSetMemberKeys[parentKey]?.remove(key)
        }
    }
    suspend fun saveApplicationSetManagementDraft(key:String):ApplicationSetsSettings = withContext(kotlinx.coroutines.Dispatchers.IO) {
        val store=writable()
        repeat(8) {
            val saved=applicationSetDraftOperation(key) {
                val draft=applicationSetManagementDrafts[key]?.value ?: error("应用集管理会话已结束")
                validateApplicationSetManagementDraft(draft)
                val childKeys=(applicationSetMemberKeys[key].orEmpty()+draft.memberDraftIds.map { ApplicationSetDraftKeys.member(key,it) }).toSet()
                val expected=store.request("status").generation
                val current=store.entry("settings","application-sets")?.value?.toStringUtf8()
                    ?.let { Wire.json.decodeFromString<ApplicationSetsSettings>(it).validate() } ?: ApplicationSetsSettings()
                if(store.request("status").generation!=expected)return@applicationSetDraftOperation null
                val next=ApplicationSetCapabilities.mergeDraft(draft.baseline,draft.working,current)
                checkApplicationSetProtocol(next)
                val mutation=P.Mutation.newBuilder().setExpectedGeneration(expected)
                if(next!=current) mutation.addPuts(entry("settings","application-sets",Wire.json.encodeToString(next)))
                mutation.addRemoves(entry("draft",key,""))
                childKeys.forEach { child -> mutation.addRemoves(entry("draft",child,"")) }
                try {
                    val result=commitApplicationSetDraftMutation(mutation.build())
                    generation.value=result.generation
                    applicationSets.value=next
                    snapshot.value=snapshot.value.copy(generation=result.generation)
                    val settings=cachePrefs.getString("settings",null)?.let { raw -> runCatching { Wire.json.decodeFromString<Map<String,String>>(raw) }.getOrDefault(emptyMap()) }.orEmpty() +
                        ("application-sets" to Wire.json.encodeToString(next))
                    cachePrefs.edit().putString("settings",Wire.json.encodeToString(settings)).apply()
                    childKeys.forEach(applicationSetMemberDrafts::remove)
                    applicationSetMemberKeys.remove(key);applicationSetManagementDrafts.remove(key)
                    message.value="应用集已保存"
                    next
                } catch(error:StoreException) {
                    if(error.code!="conflict")throw error
                    null
                }
            }
            if(saved!=null)return@withContext saved
        }
        throw StoreException("application_sets_busy","应用集在其他位置持续变化，请重试")
    }
    suspend fun discardApplicationSetManagementDraft(key:String):Unit = withContext(kotlinx.coroutines.Dispatchers.IO) {
        applicationSetDraftOperation(key) {
            val draft=applicationSetManagementDrafts[key]?.value
            val childKeys=(applicationSetMemberKeys[key].orEmpty()+draft?.memberDraftIds.orEmpty().map { ApplicationSetDraftKeys.member(key,it) }).toSet()
            persistApplicationSetDraftChanges(emptyMap(),(listOf(key)+childKeys).toSet())
            childKeys.forEach(applicationSetMemberDrafts::remove)
            applicationSetMemberKeys.remove(key);applicationSetManagementDrafts.remove(key)
        }
    }
    suspend fun discardApplicationSetMemberDraft(parentKey:String,setId:String):Unit = withContext(kotlinx.coroutines.Dispatchers.IO) {
        applicationSetDraftOperation(parentKey) {
            val key=ApplicationSetDraftKeys.member(parentKey,setId)
            val parent=applicationSetManagementDrafts[parentKey] ?: error("应用集管理会话已结束")
            val next=parent.value.copy(memberDraftIds=parent.value.memberDraftIds-setId)
            persistApplicationSetDraftChanges(mapOf(parentKey to Wire.json.encodeToString(next)),setOf(key))
            parent.value=next
            applicationSetMemberDrafts.remove(key)
            applicationSetMemberKeys[parentKey]?.let { keys -> keys.remove(key);if(keys.isEmpty())applicationSetMemberKeys.remove(parentKey,keys) }
        }
    }
    private fun checkApplicationSetProtocol(settings: ApplicationSetsSettings) {
        if (connectFramework && settings.scopedIds.isNotEmpty()) check((runtime.value?.protocolVersion ?: 0) >= ApplicationSetCapabilities.PROFILE_RUNTIME_VERSION) {
            "保存带用户身份的应用集需要已连接的新版系统模块"
        }
    }

    fun mutateApplicationSets(change:(ApplicationSetsSettings)->ApplicationSetsSettings):ApplicationSetsSettings {
        val store=writable()
        repeat(8) {
            val beforeGeneration=store.request("status").generation
            val current=store.entry("settings","application-sets")?.value?.toStringUtf8()
                ?.let { Wire.json.decodeFromString<ApplicationSetsSettings>(it).validate() } ?: ApplicationSetsSettings()
            if(store.request("status").generation!=beforeGeneration)return@repeat
            val next=change(current).validate()
            checkApplicationSetProtocol(next)
            if(next==current){applicationSets.value=current;return current}
            val mutation=P.Mutation.newBuilder().setExpectedGeneration(beforeGeneration)
                .addPuts(entry("settings","application-sets",Wire.json.encodeToString(next))).build()
            try {
                val committed=store.commit(mutation)
                check(committed.durable){"保存尚未落盘"}
                generation.value=committed.generation
                snapshot.value=snapshot.value.copy(generation=committed.generation)
                applicationSets.value=next
                val cached=cachePrefs.getString("settings",null)?.let {
                    runCatching { Wire.json.decodeFromString<Map<String,String>>(it) }.getOrDefault(emptyMap())
                }.orEmpty() + ("application-sets" to Wire.json.encodeToString(next))
                cachePrefs.edit().putString("settings",Wire.json.encodeToString(cached)).apply()
                message.value="已保存到系统存储"
                return next
            } catch(error:StoreException) {
                if(error.code!="conflict")throw error
            }
        }
        throw StoreException("application_sets_busy","应用集在其他位置持续变化，请重试")
    }
    /** Serialize the durable write with its image-root transition, including legacy drafts. */
    private fun commitWithImages(m:P.Mutation,announce:Boolean=false,storeCommit:(P.Mutation)->P.Commit={ writable().commit(it) }):P.Commit = synchronized(assetWrites) {
        val assetRoots = linkedMapOf<String, Set<String>>()
        m.upsertsList.forEach { record -> val rule=RuleCodec.decode(record);assetRoots["rule:${rule.id}"]=WallpaperAction.references(listOf(rule)) }
        m.deletesList.forEach { assetRoots["rule:$it"]=emptySet() }
        m.putsList.filter { it.domain==CapabilityCatalog.VERSION_DOMAIN }.forEach { entry ->
            val definition=Wire.json.decodeFromString<CapabilityDefinition>(entry.value.toStringUtf8())
            assetRoots["component:${definition.key}"]=WallpaperAction.references(emptyList(),listOf(definition))
        }
        m.putsList.filter { it.domain=="draft" }.forEach { entry ->
            assetRoots["draft:legacy:${entry.key}"]=WallpaperAction.referencesInText(entry.value.toStringUtf8())
        }
        m.removesList.forEach { entry -> when(entry.domain) {
            "draft" -> assetRoots["draft:legacy:${entry.key}"]=emptySet()
            CapabilityCatalog.VERSION_DOMAIN -> assetRoots["component:${entry.key}"]=emptySet()
        } }
        val finishAssets=if(assetRoots.isEmpty())({})else imageAssets.stage(assetRoots)
        val result=storeCommit(m);check(result.durable){"保存尚未落盘"}
        runCatching(finishAssets).onSuccess { if(announce)message.value="已保存到系统存储" }
            .onFailure { message.value="内容已保存，图片引用整理失败：${it.message.orEmpty()}" }
        result
    }
    private fun commit(m:P.Mutation):P.Commit {
        val connection=writable()
        val incoming=m.putsList.filter { it.domain==com.hewei.hukori.store.CapabilityCatalog.VERSION_DOMAIN }.map { Wire.json.decodeFromString<CapabilityDefinition>(it.value.toStringUtf8()) }
        val grantRules=m.upsertsList.map(RuleCodec::decode).map { rule -> CapabilityRules.resolve(rule) { ref -> incoming.firstOrNull { it.key==ref.key } ?: capability(ref) } }
        val grants=HukoriNetworkGrants.prepare(applicationContext,grantRules)
        try {
            val result=commitWithImages(m,true) { mutation ->
                val committed=try { if((mutation.putsList+mutation.removesList).any { it.domain==GestureStore.DATA }) connection.commitGesture(mutation,applicationContext.cacheDir) else connection.commit(mutation) } catch(error:android.os.RemoteException) {
                    // The write may already be visible. Preserve both staged images and grants
                    // until its result is reconciled; never invalidate a possibly live command.
                    grants.committed();throw error
                }
                grants.committed()
                check(committed.durable) { "保存尚未落盘，目录授权待保存结果确认" }
                committed
            }
            generation.value=result.generation
            refreshMetadata();return result
        } finally { grants.close() }
    }
    private fun setting(key:String,value:String){commit(P.Mutation.newBuilder().addPuts(entry("settings",key,value)).build())}
    fun setLayout(command:Boolean,value:ListPreferences){io.execute {runCatching{setting("layout:${if(command)"direct" else "auto"}",Wire.json.encodeToString(value))}.onFailure(::failed)}}
    /** UI previews own the visible value until their final write finishes. Metadata may refresh in between. */
    fun previewAppearance(change: (AppearancePreferences) -> AppearancePreferences) = synchronized(appearanceLock) {
        appearanceRevision++; appearanceLocal = true
        appearance.value = change(appearance.value).normalized()
    }
    fun setAppearance(change: (AppearancePreferences) -> AppearancePreferences) {
        val (revision, next) = synchronized(appearanceLock) {
            appearanceLocal = true
            val next = change(appearance.value).normalized()
            appearance.value = next
            ++appearanceRevision to next
        }
        io.execute {
            val result = runCatching { setting("appearance", Wire.json.encodeToString(next)) }
            synchronized(appearanceLock) {
                if (appearanceRevision == revision) {
                    appearanceLocal = false
                    if (result.isFailure) savedAppearanceValue.value?.let { appearance.value = it }
                }
            }
            result.onFailure(::failed)
        }
    }
    fun updateRuntime(value:RuntimePreferences)=setting("runtime",Wire.json.encodeToString(value))
    fun query(q:P.Query):P.Page {
        val name=java.security.MessageDigest.getInstance("SHA-256").digest(q.toByteArray()).joinToString(""){"%02x".format(it)}
        val file=File(cacheDir,name)
        if(client==null || connection.value !in setOf(StoreConnectionState.CONNECTED,StoreConnectionState.READ_ONLY_RECOVERY))
            return if(file.exists())P.Page.parseFrom(file.readBytes()) else P.Page.getDefaultInstance()
        val page=client!!.query(q)
        android.util.AtomicFile(file).let { atomic->val stream=atomic.startWrite();try{stream.write(page.toByteArray());atomic.finishWrite(stream)}catch(e:Exception){atomic.failWrite(stream)} }
        cacheDir.listFiles()?.sortedByDescending {it.lastModified()}?.drop(24)?.forEach {it.delete()}
        return page
    }
    fun queryAllIds(spec:P.Query):List<String> {
        val result=ArrayList<String>();var q=spec.toBuilder().setLimit(200).clearCursor().build()
        do{val p=query(q);result+=p.cardsList.map{it.id};q=q.toBuilder().setCursor(p.nextCursor).build()}while(!q.cursor.isEmpty)
        return result
    }
    fun recentIcons():String=cachePrefs.getString("recent-icons","").orEmpty()
    fun saveRecentIcons(value:String){io.execute{runCatching{setting("recent-icons",value)}.onFailure(::failed)}}
    fun allCards(kind:Int=0,group:String?=null):List<P.Card>{
        var q=P.Query.newBuilder().setKind(kind).setLimit(200).apply{if(group!=null){filterGroup=true;this.group=group}}.build();val result=ArrayList<P.Card>()
        do{val p=query(q);result+=p.cardsList;q=q.toBuilder().setCursor(p.nextCursor).build()}while(!q.cursor.isEmpty)
        return result
    }
    fun cachedRule(id:String):RuleDefinition?=synchronized(details){details[id]}
    fun getRule(id:String):RuleDefinition {
        if(client==null) return synchronized(details){details[id]} ?: error("离线缓存中没有这条指令正文")
        val stored=RuleCodec.decode(client!!.rule(id))
        val value=if(!connectFramework || runCatching{runtime.value?.protocolVersion ?: 0}.getOrDefault(0)>=14)
            stored.copy(parameters=emptyMap(),commandParameters=variablePage(id).values.mapValues{VariableValues.durable(it.value)})else stored
        synchronized(details){details[id]=value};return value
    }
    fun save(input:RuleDefinition){
        val rule=input.commandContent()
        requireHookRuntime(listOf(rule))
        val m=P.Mutation.newBuilder().setExpectedGeneration(generation.value).addUpserts(RuleCodec.encode(rule))
        if(rule.group.isNotBlank() && collections.value.none {it.name==rule.group && it.command==(rule.isCommand)})
            m.addPuts(entry("settings","collections",Wire.json.encodeToString(collections.value+CommandCollection(name=rule.group,command=rule.isCommand))))
        addContextMenus(m,listOf(rule))
        commit(m.build());synchronized(details){details[rule.id]=rule}
    }
    private fun addContextMenus(m:P.Mutation.Builder,rules:List<RuleDefinition>,incoming:List<ContextMenuEntry> = emptyList(),components:List<CapabilityDefinition> = emptyList()) {
        val entries=contextMenus.value.entries.toMutableList()
        val seeds=incoming+rules.flatMap { rule -> ControlCapabilities.allEvents(CapabilityRules.resolve(rule) { ref -> components.find { d -> d.key==ref.key } ?: capability(ref) }) }.filter { it.spec.provider==ExternalTriggers.MENU }.map {
            ContextMenuEntry(ExternalTriggers.text(it.spec,"menuId"),ExternalTriggers.text(it.spec,"menuTitle"))
        }
        seeds.forEach { seed -> if(entries.none { it.id==seed.id })entries+=seed }
        val settings=contextMenus.value.copy(entries=entries).also(ContextMenuSettings::validate)
        if(settings!=contextMenus.value)m.addPuts(entry("settings","context-menus",Wire.json.encodeToString(settings)))
        // Local secrets are never part of command exports. Persist in the same store transaction
        // so authenticated scoped peers can construct PROCESS_TEXT intents without callback IPC.
        entries.forEach { menu -> m.addPuts(entry("external-menu-tokens",menu.id,external.menuToken(menu.id))) }
    }
    fun saveContextMenus(value:ContextMenuSettings,expectedGeneration:Long) {
        value.validate()
        val removed=contextMenus.value.entries.map { it.id }.toSet()-value.entries.map { it.id }.toSet()
        if(removed.isNotEmpty())allCards().forEach { card ->
            val rule=CapabilityRules.resolve(getRule(card.id),::capability)
            check(ControlCapabilities.allEvents(rule).none { it.spec.provider==ExternalTriggers.MENU && ExternalTriggers.text(it.spec,"menuId") in removed }) { "菜单项目仍被指令引用，请先移除引用" }
        }
        val m=P.Mutation.newBuilder().setExpectedGeneration(expectedGeneration).addPuts(entry("settings","context-menus",Wire.json.encodeToString(value)))
        value.entries.forEach { m.addPuts(entry("external-menu-tokens",it.id,external.menuToken(it.id))) }
        removed.forEach { m.addRemoves(entry("external-menu-tokens",it,"")) }
        commit(m.build())
    }
    fun editRule(id:String,transform:(RuleDefinition)->RuleDefinition)=save(transform(getRule(id)))
    fun delete(id:String)=deleteRules(setOf(id))
    private fun requireHookRuntime(rules:List<RuleDefinition>, incoming:List<CapabilityDefinition> = emptyList()){
        if (connectFramework && rules.any { rule -> InputReferences.requiredBy(rule) { ref ->
            incoming.firstOrNull { it.key == ref.key } ?: capability(ref)
        } }) check(runCatching { runtime.value?.protocolVersion ?: 0 }.getOrDefault(0) >= InputReferences.MIN_RUNTIME_VERSION) {
            "自动变量引用需要加载新版系统模块（协议 ${InputReferences.MIN_RUNTIME_VERSION}）"
        }
        val minimum = TriggerRuntimeRequirements.minimum(rules, applicationSets.value.scopedIds) { ref ->
            incoming.firstOrNull { it.key == ref.key } ?: capability(ref)
        }
        if (connectFramework && minimum > 0) check(runCatching { runtime.value?.protocolVersion ?: 0 }.getOrDefault(0) >= minimum) {
            "此能力需要加载新版系统模块（协议 $minimum）"
        }
        if(connectFramework&&rules.any{it.commandParameters.values.any{v->v.type==VariableType.DICTIONARY} || (it.actions+it.conditions).any{n->n.provider in DictionaryCapabilities.providers || (n.configuration["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content=="Dictionary"}})
            check(runCatching{runtime.value?.protocolVersion ?: 0}.getOrDefault(0)>=16){"字典需要加载新版系统模块（协议 16）"}
        if(connectFramework&&rules.any{it.commandParameters.isNotEmpty() || (it.actions+it.conditions).any{node->node.provider in VariableCapabilities.providers}})
            check(runCatching{runtime.value?.protocolVersion ?: 0}.getOrDefault(0)>=14){"变量动作与指令参数需要加载新版系统模块（协议 14）"}
        if(connectFramework&&rules.any{it.triggers!=null || it.componentRefs().isNotEmpty()})
            check(runCatching{runtime.value?.protocolVersion ?: 0}.getOrDefault(0)>=7){"组件与新触发器需要加载新版系统模块（协议 7）"}
        if(connectFramework&&rules.any{it.hook?.let{h->h.mode==HookMode.MUTATE||h.packageName !in setOf("android","com.android.systemui")}==true})
            check(runCatching{runtime.value?.protocolVersion ?: 0}.getOrDefault(0)>=4){"此 Hook 配置需要更新并加载新版系统模块"}
    }
    fun saveRules(input:List<RuleDefinition>){val rules=input.map{it.commandContent()};requireHookRuntime(rules);val mutation=P.Mutation.newBuilder().setExpectedGeneration(generation.value).addAllUpserts(rules.map(RuleCodec::encode));addContextMenus(mutation,rules);commit(mutation.build())}
    fun editRules(ids:Set<String>,transform:(RuleDefinition)->RuleDefinition)=saveRules(ids.map {transform(getRule(it))})
    fun deleteRules(ids:Set<String>){commit(P.Mutation.newBuilder().setExpectedGeneration(generation.value).addAllDeletes(ids).build());synchronized(details){ids.forEach(details::remove)};ShortcutActions(applicationContext,this).removeDeleted(ids)}
    fun moveRule(id:String,delta:Int){
        val rule=getRule(id);val ordered=allCards(if(rule.isCommand)1 else 2).sortedBy{it.order}.toMutableList()
        val at=ordered.indexOfFirst{it.id==id};val target=at+delta;if(at<0||target !in ordered.indices)return
        val other=getRule(ordered[target].id);saveRules(listOf(rule.copy(order=other.order),other.copy(order=rule.order)))
    }
    fun variableRequest(query:VariableRequest):VariableReply {
        if(connectFramework && (query.operation.startsWith("dictionary.") || query.value?.type==VariableType.DICTIONARY))
            check(runCatching{runtime.value?.protocolVersion ?: 0}.getOrDefault(0)>=16){"字典需要加载新版系统模块（协议 16）"}
        if(connectFramework)check(runCatching{runtime.value?.protocolVersion ?: 0}.getOrDefault(0)>=14){"变量与对象管理需要加载新版系统模块（协议 14）"}
        return writable().variables(query).also{if(it.generation>generation.value)generation.value=it.generation}
    }
    fun variablePage(owner:String="",metadataOnly:Boolean=false):VariableReply = readVariablePage(owner,metadataOnly,::variableRequest)
    private fun readVariablePage(owner:String,metadataOnly:Boolean,request:(VariableRequest)->VariableReply):VariableReply {
        val values=linkedMapOf<String,VariableValue>();val info=linkedMapOf<String,VariableInfo>();var after="";var status=VariableStatus()
        do {val page=request(VariableRequest("list",owner=owner,after=after,metadataOnly=true));values+=page.values;info+=page.info;after=page.next;status=page.status}while(after.isNotEmpty())
        if(!metadataOnly)for((name,value) in values.toMap())if(value.type==VariableType.DICTIONARY && value.isSet) {
            val entries=linkedMapOf<String,DictionaryValue>();var cursor="";var revision=info[name]?.revision
            do {
                val page=request(VariableRequest("dictionary.entries",owner=owner,name=name,after=cursor))
                check(revision==null || revision==page.revision){"字典已改变，请刷新"};revision=page.revision
                entries+=page.entries;cursor=page.next
            }while(cursor.isNotEmpty())
            values[name]=value.copy(dictionary=DictionaryValue(DictionaryKind.DICTIONARY,entries=entries))
        }
        return VariableReply(values,info,status=status)
    }
    fun saveVariable(name:String,value:VariableValue)=editVariable(null,name,value)
    fun editVariable(previous:String?,name:String,value:VariableValue){
        VariableValues.name(name)
        if(connectFramework) {
            if(previous!=null)variableRequest(VariableRequest("edit",name=previous,nextName=name,value=value))
            else variableRequest(VariableRequest("define",name=name,value=value,createOnly=true))
            refreshMetadata();return
        }
        require(previous==name || name !in snapshot.value.globals){"变量名称已存在"}
        val m=P.Mutation.newBuilder().setExpectedGeneration(generation.value).addPuts(entry("globals",name,Wire.json.encodeToString(value)))
        if(previous!=null && previous!=name)m.addRemoves(entry("globals",previous,""));commit(m.build())
    }
    fun deleteVariable(name:String){
        if(connectFramework){variableRequest(VariableRequest("delete",name=name));refreshMetadata()}
        else commit(P.Mutation.newBuilder().setExpectedGeneration(generation.value).addRemoves(entry("globals",name,"")).build())
    }
    fun saveCollection(collection:CommandCollection){
        val name=collection.name.trim();require(name.isNotBlank()&&name.length<=64&&name !in listOf("全部","置顶"))
        require(collections.value.none{it.id!=collection.id&&it.command==collection.command&&it.name==name}){"集合名称已存在"}
        val old=collections.value.find{it.id==collection.id};val groups=collections.value.filterNot{it.id==collection.id}+collection.copy(name=name)
        val m=P.Mutation.newBuilder().setExpectedGeneration(generation.value).addPuts(entry("settings","collections",Wire.json.encodeToString(groups)))
        if(old!=null && old.name!=name)allCards(if(old.command)1 else 2,old.name).forEach{m.addUpserts(RuleCodec.encode(getRule(it.id).copy(group=name)))}
        val layout=if(collection.command)directLayout.value else autoLayout.value
        if(old!=null && layout.group==old.name)m.addPuts(entry("settings","layout:${if(collection.command)"direct" else "auto"}",Wire.json.encodeToString(layout.copy(group=name))))
        commit(m.build())
    }
    fun deleteCollection(id:String){
        val old=collections.value.find{it.id==id} ?: return
        val m=P.Mutation.newBuilder().setExpectedGeneration(generation.value).addPuts(entry("settings","collections",Wire.json.encodeToString(collections.value.filterNot{it.id==id})))
        allCards(if(old.command)1 else 2,old.name).forEach{m.addUpserts(RuleCodec.encode(getRule(it.id).copy(group="")))}
        val layout=if(old.command)directLayout.value else autoLayout.value
        if(layout.group==old.name)m.addPuts(entry("settings","layout:${if(old.command)"direct" else "auto"}",Wire.json.encodeToString(layout.copy(group="全部"))))
        commit(m.build())
    }
    fun importRules(input:List<RuleDefinition>,groups:List<CommandCollection> = emptyList(),components:List<CapabilityDefinition> = emptyList(),contextMenus:List<ContextMenuEntry> = emptyList(),images:List<ImageAsset> = emptyList(),gestures:List<GestureResource> = emptyList()){
        val expected = generation.value
        val existing = gestures.associate { it.metadata.id to gestureMetadata(it.metadata.id) }
        val ids=gestures.mapNotNull { r->existing[r.metadata.id]?.takeIf{it.sha256!=r.metadata.sha256}?.let{r.metadata.id to UUID.randomUUID().toString()} }.toMap()
        val incoming=GestureReferences.remap(ImportPreview("导入",input,groups,components=components,contextMenus=contextMenus,images=images,gestures=gestures),ids)
        val rules=incoming.rules.map{it.commandContent()}
        requireHookRuntime(rules, incoming.components)
        val all=(collections.value+groups+rules.filter{it.group.isNotBlank()}.map{CommandCollection(name=it.group,command=it.isCommand)}).distinctBy{it.name to it.command}
        val mutation=P.Mutation.newBuilder().setExpectedGeneration(expected).addAllUpserts(rules.map(RuleCodec::encode)).addAllPuts(incoming.components.map { com.hewei.hukori.store.CapabilityCatalog.entry(it) }).addPuts(entry("settings","collections",Wire.json.encodeToString(all)))
        incoming.gestures.forEach { r->if(existing[r.metadata.id]==null)mutation.addAllPuts(GestureStore.put(r.metadata,r.file).putsList) }
        addContextMenus(mutation,rules,contextMenus,incoming.components)
        imageAssets.importAssets(incoming.images).use { commit(mutation.build()) }
        if(ids.isNotEmpty())message.value="已导入 / 冲突手势已保留为新 ID："+ids.entries.joinToString{ "${it.key} → ${it.value}" }
    }
    fun gestures():List<GestureMetadata> = writable().entries(GestureStore.META).map(GestureStore::metadata).sortedByDescending{it.createdAt}
    fun gestureMetadata(id:String):GestureMetadata? = writable().entry(GestureStore.META,id)?.let(GestureStore::metadata)
    fun renameGesture(id:String,name:String) {
        val expected = generation.value
        val old=gestureMetadata(id) ?: error("手势已删除")
        val next=old.copy(name=name.trim()).also{it.validate()}
        commit(P.Mutation.newBuilder().setExpectedGeneration(expected).addPuts(GestureStore.entry(next)).build())
    }
    fun deleteGesture(id:String) {
        val expected = generation.value
        val old=gestureMetadata(id) ?: error("手势已删除")
        commit(GestureStore.remove(old).toBuilder().setExpectedGeneration(expected).build())
    }
    fun exportGesture(id:String,directory:File=applicationContext.cacheDir):GestureResource {
        val metadata=gestureMetadata(id) ?: error("引用的手势不存在：$id")
        val file=File.createTempFile("hukori-gesture-export-",".hkg",directory)
        try {file.outputStream().use{writable().copyGesture(id,it)};return GestureResource(metadata,file)}
        catch(t:Throwable){file.delete();throw t}
    }
    fun previewGesture(id:String):List<GesturePreviewPath> {
        val resource=exportGesture(id)
        return try {resource.file.inputStream().buffered().use{gesturePreview(it,resource.metadata)}}finally{resource.file.delete()}
    }
    fun gestureUsage(id:String):List<String> = allCards().mapNotNull{card->
        val rule=getRule(card.id)
        card.name.takeIf{id in GestureReferences.collect(listOf(rule),emptyList(),::capability).ids}
    }
    fun gestureControl(node:ScriptNode?=null):GestureState {
        val target=runtime.value ?: error("系统运行时未连接")
        check(target.protocolVersion>=GestureCapabilities.MIN_RUNTIME_VERSION){"手势能力需要加载新版系统模块"}
        return Wire.json.decodeFromString(target.gestureControl(node?.let{Wire.json.encodeToString(it)} ?: "state"))
    }
    private val managerCatalog = ManagerCapabilityCatalog { query ->
        Wire.json.decodeFromString(writable().request("capabilities") {
            payload=ByteString.copyFromUtf8(Wire.json.encodeToString(query)) }.payload.toStringUtf8())
    }
    fun capabilityQuery(query:CapabilityQuery):CapabilityPage = managerCatalog.query(query)
    fun cachedCapability(ref:CapabilityRef):CapabilityDefinition? = BuiltinCapabilities.find(ref.id,ref.version)
        ?: synchronized(capabilityCache){capabilityCache[ref.key]}
    fun capability(ref:CapabilityRef):CapabilityDefinition {
        BuiltinCapabilities.find(ref.id,ref.version)?.let{return it}
        synchronized(capabilityCache){capabilityCache[ref.key]}?.let{return it}
        val definition:CapabilityDefinition=writable().entry(com.hewei.hukori.store.CapabilityCatalog.VERSION_DOMAIN,ref.key)?.let { Wire.json.decodeFromString(it.value.toStringUtf8()) } ?: error("组件版本不存在：${ref.key}")
        synchronized(capabilityCache){capabilityCache[ref.key]=definition};return definition
    }
    fun publishCapability(definition:CapabilityDefinition) { commit(P.Mutation.newBuilder().setExpectedGeneration(generation.value)
        .addPuts(com.hewei.hukori.store.CapabilityCatalog.entry(definition)).build()) }
    fun archiveCapability(id:String,archive:Boolean) { commit(P.Mutation.newBuilder().setExpectedGeneration(generation.value)
        .addPuts(entry(com.hewei.hukori.store.CapabilityCatalog.ARCHIVE_DOMAIN,id,archive.toString())).build()) }
    fun capabilityUsage(ref:CapabilityRef):List<CapabilityUsage> {
        val result=ArrayList<CapabilityUsage>();var after=""
        do {val page:List<CapabilityUsage> = Wire.json.decodeFromString(writable().request("capability_usage") { id=ref.id;offset=ref.version.toLong();key=after }.payload.toStringUtf8())
            result+=page;after=page.lastOrNull()?.ruleId.orEmpty()
        }while(page.size==100)
        return result
    }
    fun upgradeCapability(previous:CapabilityRef,next:CapabilityDefinition,ruleIds:Set<String>) {
        require(previous.id==next.id && next.version>previous.version)
        fun update(ref:CapabilityRef?):CapabilityRef? = if(ref?.key==previous.key) {
            val supplied=ref.arguments.filterKeys { key -> next.parameters.any { it.key==key } }
            CapabilityRules.arguments(next,supplied)
            ref.copy(version=next.version,arguments=supplied)
        }else ref
        fun updateNode(node:ScriptNode):ScriptNode=NodeTree.mapChildren(node.copy(component=update(node.component))) { n,_->updateNode(n) }
        saveRules(ruleIds.map { id -> val rule=getRule(id)
            rule.copy(hook=null,triggers=rule.triggerInstances().map { it.copy(component=update(it.component)) },
                conditions=rule.conditions.map(::updateNode),actions=rule.actions.map(::updateNode))
        })
    }
    fun componentDependencies(rules:List<RuleDefinition>):List<CapabilityDefinition> = rules.flatMap { it.componentRefs() }.distinctBy { it.key }
        .filterNot { it.id.startsWith("builtin.") }.map(::capability)
    fun catalogPreference(name:String):Set<String> = cachePrefs.getString("catalog:$name","").orEmpty().split('|').filter(String::isNotEmpty).toSet()
    fun setCatalogPreference(name:String,ids:Collection<String>) { cachePrefs.edit().putString("catalog:$name",ids.distinct().take(200).joinToString("|")).apply() }
    fun pickerCollapsed(kind:CapabilityKind):Set<String> = runCatching {
        Wire.json.decodeFromString<List<String>>(cachePrefs.getString("picker:collapsed:${kind.name}","[]")!!).toSet()
    }.getOrDefault(emptySet())
    fun setPickerCollapsed(kind:CapabilityKind,groups:Set<String>) {
        cachePrefs.edit().putString("picker:collapsed:${kind.name}",Wire.json.encodeToString(groups.toList())).apply()
    }
    fun installPreviewSamples()=importRules(listOf(Samples.command(),Samples.screen()))
    fun loadDraft(key:String):String? {
        val stamp=synchronized(draftGate) { if(key in dirtyDrafts)return drafts[key];draftSequence }
        val value=client?.entry("draft",key)?.value?.toStringUtf8()
        return synchronized(draftGate) {
            if(draftSequence==stamp && value!=null)drafts[key]=value
            drafts[key]
        }
    }
    fun readDraft(key:String):String?=drafts[key]
    private fun updateDraft(key:String,value:String?):Long = synchronized(draftGate) {
        if(value!=null) {
            imageAssets.working("legacy:$key",WallpaperAction.referencesInText(value))
            drafts[key]=value
        } else drafts.remove(key) // keep its images pinned until the deletion is durable
        draftJobs.remove(key)?.cancel(false)
        dirtyDrafts+=key
        val version=++draftSequence;draftVersions[key]=version
        pendingDrafts.value=dirtyDrafts.size
        version
    }
    private fun persistDrafts(selected:Map<String,Long>) = synchronized(assetWrites) {
        // Select *inside* the durable write gate. An older delayed writer cannot resurrect a
        // draft whose deletion has already passed this gate.
        val bodies=synchronized(draftGate) { selected.filter { (key,version) -> key in dirtyDrafts && draftVersions[key]==version }
            .mapValues { (key,version) -> version to drafts[key] } }
        if(bodies.isEmpty())return@synchronized
        val mutation=P.Mutation.newBuilder()
        bodies.forEach { (key,item) -> val body=item.second
            if(body==null)mutation.addRemoves(entry("draft",key,"")) else mutation.addPuts(entry("draft",key,body)) }
        commitWithImages(mutation.build())
        synchronized(draftGate) {
            bodies.forEach { (key,item) -> if(draftVersions[key]==item.first) {
                dirtyDrafts-=key;draftJobs.remove(key)?.cancel(false)
                imageAssets.working("legacy:$key",emptySet())
                if(item.second==null)draftVersions.remove(key)
            } }
            pendingDrafts.value=dirtyDrafts.size
        }
    }
    /** Editor snapshots have already been debounced; called from its serial IO writer. */
    fun writeDraftNow(key:String,value:String){
        require(value.toByteArray().size<=IndexedRuleStore.BODY_BYTES)
        val version=updateDraft(key,value)
        persistDrafts(mapOf(key to version))
    }
    fun writeDraft(key:String,value:String){
        require(value.toByteArray().size<=IndexedRuleStore.BODY_BYTES)
        synchronized(draftGate) {
            val version=updateDraft(key,value)
            if(connection.value!=StoreConnectionState.CONNECTED){
                message.value="离线只读，草稿仅暂存于内存"
                return
            }
            draftJobs[key]=io.schedule({runCatching { persistDrafts(mapOf(key to version)) }.onFailure(::failed)},500,TimeUnit.MILLISECONDS)
        }
    }
    fun flushDrafts(){
        persistDrafts(synchronized(draftGate) { dirtyDrafts.associateWith { draftVersions.getValue(it) } })
    }
    fun clearDraft(key:String){
        val version=updateDraft(key,null)
        persistDrafts(mapOf(key to version))
    }
    fun shortcutToken(id:String):String=client?.entry("shortcuts",id)?.value?.toStringUtf8() ?: UUID.randomUUID().toString().also {
        writable().commit(P.Mutation.newBuilder().addPuts(entry("shortcuts",id,it,true)).build()) }
    fun verifyShortcut(id:String,token:String)=token.isNotBlank()&&token==client?.entry("shortcuts",id)?.value?.toStringUtf8()
    fun executeDraft(target:IHukoriRuntime,rule:RuleDefinition):String {
        requireHookRuntime(listOf(rule))
        if(runCatching{target.protocolVersion}.getOrDefault(1)<3)return target.executeDraft(Wire.json.encodeToString(rule))
        val c=writable();val id=UUID.randomUUID().toString()
        c.commit(P.Mutation.newBuilder().addPuts(P.Entry.newBuilder().setDomain("execution-draft").setKey(id).setValue(RuleCodec.encode(rule).toByteString())).build())
        return try {target.executeStoredDraft(id)}finally{runCatching{c.commit(P.Mutation.newBuilder().addRemoves(entry("execution-draft",id,"")).build())}}
    }
    @kotlinx.serialization.Serializable data class SystemBackupInfo(val timestampMs: Long, val ruleCount: Int, val collectionCount: Int)
    fun clearedLogCutoffs(): Map<String, Long> = buildMap {
        cachePrefs.all.forEach { (k, v) ->
            val ts = (v as? Number)?.toLong() ?: return@forEach
            if (k == "cleared_logs_all") put("", ts)
            else if (k.startsWith("cleared_logs_rule:")) put(k.removePrefix("cleared_logs_rule:"), ts)
        }
    }
    fun setClearedLogCutoffMs(ruleId: String = "", cutoffMs: Long) {
        val key = if (ruleId.isBlank()) "cleared_logs_all" else "cleared_logs_rule:$ruleId"
        cachePrefs.edit().putLong(key, cutoffMs).apply()
    }
    fun systemBackupInfo(): SystemBackupInfo? {
        val raw = runCatching { client?.entry("migration-backup", "latest-backup-meta.json")?.value?.toStringUtf8() }.getOrNull()
            ?: cachePrefs.getString("latest_backup_meta", null)
        return raw?.let { runCatching { Wire.json.decodeFromString<SystemBackupInfo>(it) }.getOrNull() }
    }
    fun history():List<ExecutionRecord> = client?.request("entries"){domain="history"}?.entriesList.orEmpty().map {Wire.json.decodeFromString(it.value.toStringUtf8())}
    fun backup(): SystemBackupInfo {
        val info = SystemBackupInfo(
            timestampMs = System.currentTimeMillis(),
            ruleCount = runCatching { allCards().size }.getOrDefault(0),
            collectionCount = collections.value.size,
        )
        val encoded = Wire.json.encodeToString(info)
        runCatching { writable().commit(P.Mutation.newBuilder().addPuts(entry("migration-backup", "latest-backup-meta.json", encoded)).build()) }
        writable().request("backup")
        cachePrefs.edit().putString("latest_backup_meta", encoded).apply()
        return info
    }
    fun restoreBackup(){val c=client ?: error("系统存储未连接");c.request("restore"){key="RESTORE_HUKORI_BACKUP"};synchronized(capabilityCache){capabilityCache.clear()};refreshMetadata()}
    fun legacyMigrationPreview():RuleSnapshot?=client?.entry("migration-backup","snapshot.json")?.value?.toStringUtf8()?.let(Wire::decodeSnapshot)
    fun applyLegacyMigration(replace:Boolean) {
        val old=legacyMigrationPreview() ?: error("没有旧配置备份")
        val existing=allCards().map{it.id}.toSet();val m=P.Mutation.newBuilder().setExpectedGeneration(generation.value)
        if(replace)m.addAllDeletes(existing)
        m.addAllUpserts(old.rules.filter{replace || it.id !in existing}.map(RuleCodec::encode))
        if(replace){
            snapshot.value.globals.keys.forEach { m.addRemoves(entry("globals",it,"")) }
            old.globals.forEach{(k,v)->m.addPuts(entry("globals",k,Wire.json.encodeToString(v)))}
            m.addPuts(entry("settings","runtime",Wire.json.encodeToString(old.runtime)))
        }
        commit(m.build())
    }
    fun clearSystemData() {
        synchronized(assetWrites) {
            val finishAssets=imageAssets.stageClearStored()
            (client ?: error("系统存储未连接")).request("clear"){key="DELETE_HUKORI_SYSTEM_DATA"}
            synchronized(draftGate) {
                draftJobs.values.forEach { it.cancel(false) };draftJobs.clear()
                (drafts.keys+draftVersions.keys).forEach { imageAssets.working("legacy:$it",emptySet()) }
                drafts.clear();draftVersions.clear();dirtyDrafts.clear();draftSequence++;pendingDrafts.value=0
            }
            runCatching(finishAssets).onFailure { message.value="系统数据已清除，图片引用整理失败：${it.message.orEmpty()}" }
        }
        synchronized(details){details.clear()};synchronized(capabilityCache){capabilityCache.clear()}
        directHomeCache=null;autoHomeCache=null
        synchronized(snapshotPersistGate){snapshotPersistJob?.cancel(false);snapshotPersistJob=null}
        StartupSnapshotStore.clear(applicationContext)
        migrationBlocked=false;generation.value=-1;cachePrefs.edit().clear().commit()
        cacheDir.listFiles()?.forEach{it.delete()};refreshMetadata()
    }
    private fun migrate(target:StoreClient?=client, current:()->Boolean={client===target}){
        val c=target ?: return
        check(current()){ "存储连接已切换" }
        if(c.entry("migration","app-v1")!=null)return
        requireUserUnlocked()
        val raw=legacyPrefs.getString("snapshot",null)
        val old=raw?.let(Wire::decodeSnapshot)
        old?.let{ require(it.schemaVersion in 1..2);require(it.rules.map{r->r.id}.distinct().size==it.rules.size) }
        val m=P.Mutation.newBuilder().setRequestId("hukori-migration-app-v1-user-$user")
        if(raw!=null)m.addPuts(entry("migration-backup","snapshot.json",raw,true))
        m.addPuts(entry("migration-backup","preferences.json",Wire.json.encodeToString(legacyPrefs.all.mapValues{it.value.toString()}),true))
        val status=c.query(P.Query.newBuilder().setLimit(1).build())
        m.expectedGeneration=status.generation
        val empty=status.generation==0L && status.total==0L
        val oldHistory=File(applicationContext.filesDir,"execution-history.json")
        if(oldHistory.exists())m.addPuts(entry("migration-backup","execution-history.json",oldHistory.readText(),true))
        if(empty){
            old?.rules?.forEach{m.addUpserts(RuleCodec.encode(it))}
            old?.globals?.forEach{(k,v)->m.addPuts(entry("globals",k,Wire.json.encodeToString(v)))}
            old?.runtime?.let{m.addPuts(entry("settings","runtime",Wire.json.encodeToString(it)))}
            for((k,v) in legacyPrefs.all) if(v is String){
                val pair=when{ k=="appearance_v2"->"settings" to "appearance";k.startsWith("layout:")->"settings" to k;k=="collections_v1"->"settings" to "collections";k.startsWith("draft:")->"draft" to k.removePrefix("draft:");k.startsWith("shortcut:")->"shortcuts" to k.removePrefix("shortcut:");else->null }
                pair?.let{m.addPuts(entry(it.first,it.second,v,it.first=="shortcuts"))}
            }
            LegacySettings.materialize(old,legacyPrefs.all.mapNotNull { (key,value)->(value as? String)?.let {key to it} }.toMap())
                .forEach{(key,value)->m.addPuts(entry("settings",key,value))}
            val history=File(applicationContext.filesDir,"execution-history.json")
            if(history.exists())Wire.json.decodeFromString<List<ExecutionRecord>>(history.readText()).forEach{r->m.addPuts(entry("history","${SearchIndex.signed(r.startedAt.inv())}:${r.id}",Wire.json.encodeToString(r)))}
            val recent=applicationContext.getSharedPreferences("hukori-icons",0).getString("recent",null)
            recent?.let{m.addPuts(entry("settings","recent-icons",it))}
        }else if(raw!=null)message.value="已保留旧 JSON 备份；系统端已有数据，未自动覆盖"
        m.addPuts(entry("migration","app-v1",if(empty)"migrated" else "system-preferred"));check(current()){ "存储连接已切换" };c.commit(m.build())
    }
}
