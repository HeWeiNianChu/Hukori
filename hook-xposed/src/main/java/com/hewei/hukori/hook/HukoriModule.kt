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
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.*
import java.lang.reflect.Method
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicLong

class HukoriModule : XposedModule() {
    private val generationGate=GenerationGate()
    private val runtimeGeneration=System.nanoTime()
    @Volatile private var reloadState="RUNNING"
    @Volatile private var reloadReason=""
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val executors=java.util.concurrent.CopyOnWriteArrayList<ScheduledThreadPoolExecutor>()
    private fun executor(name:String)=ScheduledThreadPoolExecutor(1){r->Thread(r,name).apply{isDaemon=true}}.apply{
        removeOnCancelPolicy=true;setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        setContinueExistingPeriodicTasksAfterShutdownPolicy(false);executors.add(this)
    }
    private val control by lazy {executor("hukori-control")}
    private val notifications by lazy {executor("hukori-notify")}
    private val maintenance by lazy {executor("hukori-backup")}
    private val peerConnector by lazy {executor("hukori-peer-connect")}
    private val usersDelegate=lazy {UserStores()}
    private val users by usersDelegate
    private var runtimeHost:AndroidRuntimeHost?=null
    private var dialogs:SystemDialogBridge?=null
    private var notificationRuntime:NotificationRuntime?=null
    private var notificationBridge:SystemNotificationBridge?=null
    private var notificationHost:SystemUiNotificationHost?=null
    private var systemBarHost:SystemBarUiHost?=null
    private val contextMenuLock=Any()
    private val contextMenuPreparing=java.util.concurrent.atomic.AtomicBoolean()
    private var contextMenuHooks:ContextMenuHooks?=null
    private data class MenuFailureIdentity(val channel:IHukoriHookPeer,val revision:Long)
    private var reportedMenuFailure:MenuFailureIdentity?=null // guarded by contextMenuLock
    private val retiringContextMenus=ConcurrentHashMap.newKeySet<ContextMenuHooks>()
    private data class PublishedMenus(val user:Int,val revision:Long,val settings:ContextMenuSettings,val entries:List<ContextMenuPeerEntry>)
    @Volatile private var publishedMenus=PublishedMenus(0,0,ContextMenuSettings(),emptyList())
    private var panelHost:NotificationPanelHost?=null
    private var networkBridge:HukoriSystemNetworkBridge?=null
    private var networkHost:com.hewei.hukori.network.HukoriNetworkEndpoint?=null
    private var screenshotBridge:SystemScreenshotBridge?=null
    private var screenTools:SystemScreenToolBridge?=null
    private var screenshotHost:com.hewei.hukori.screenshot.ScreenshotHost?=null
    private var dialogHost:com.hewei.hukori.dialog.SystemDialogHost?=null
    private var runtimeUi:HukoriRuntimeUi?=null
    private var windowAccess:SystemWindowAccess?=null
    private val receivers=ArrayList<BroadcastReceiver>()
    private val lifecycleListeners=RemoteCallbackList<IHukoriRuntimeLifecycle>()
    private var peerDeath:IBinder.DeathRecipient?=null
    private var peerBinder:IBinder?=null
    private var shellDeath:IBinder.DeathRecipient?=null
    private var injectedDeath:IBinder.DeathRecipient?=null
    private val replacement by lazy {HookReplacement(this)}
    private fun owned(work:()->Unit){if(!generationGate.enter())return;try{work()}finally{generationGate.leave()}}
    @Volatile private var activeUser=0
    @Volatile private var snapshot=RuleSnapshot()
    @Volatile private var plans=emptyMap<String,Pair<HookOwner,RuleDefinition>>()
    @Volatile private var preparedRules=emptyMap<String,RuleDefinition>()
    private val waitStates = WaitStateBus()
    @Volatile private var waitEvents: WaitEventSubscriptions? = null
    private var waitConditions: SystemConditionObservations? = null
    private var waitClock: AndroidWaitClock? = null
    private var wallpaperService: SystemWallpaperService? = null
    private val triggerRouter=TriggerRouter(inputSource={rule,event -> waitEvents?.references(rule.id,event) ?: RuntimeInputReferences(requireNotNull(runtimeHost),EventContextBindings.from(event),rule.id)})
    private val eventMetadata=EventApplicationMetadata { systemContext }
    private var systemSources:SystemEventSources?=null
    private var callSources:CallEventSources?=null
    private var smsSources:SmsEventSources?=null
    private var nfcSource:NfcEventSource?=null
    private var shortcutService:SystemShortcutService?=null
    private var capabilityCaptures:CapabilityCaptures?=null
    private var pinShortcutSource:PinShortcutSource?=null
    private var nfcReadiness:PhonePeerReadiness?=null
    private var nfcAttach:AutoCloseable?=null
    private val nfcPeer get()=NfcNativeEvents.isHost(process)
    private val eventReadyPeer get()=phonePeer || nfcPeer
    private var phoneReadiness:PhonePeerReadiness?=null
    private var phoneAttach:AutoCloseable?=null
    private val phonePeer get()=PhoneNativeEvents.isHost(process)
    @Volatile private var smsPeerOwners:Map<String,HookOwner> = emptyMap()
    private var smsSubscriptionKeys = emptySet<String>()
    private var smsSubscriptionUser = -1
    private var screenSources:ScreenEventSources?=null
    @Volatile private var touchIdleSources:TouchIdleEventSource?=null
    private var timeSources:TimeEventSources?=null
    @Volatile private var keySources:KeyEventSources?=null
    private var retiringKeys:KeyEventSources?=null
    private data class KeyItem(val match:KeyGestureMachine.Match,val intercepted:Boolean,val user:Int,val revision:Long,val capturedNanos:Long=System.nanoTime())
    private val keyQueueDelegate=lazy {BoundedEventWorker<KeyItem>("hukori-key-delivery",256,4L*1024*1024,{ item -> owned {
        val match=item.match
        val config=match.subscription.config
        val event=TriggerEvent(provider=match.subscription.provider,userId=item.user,capturedNanos=item.capturedNanos,triggerIds=match.triggerIds,values=buildMap {
            put("ruleId",JsonPrimitive(match.subscription.ruleId));put("triggerId",JsonPrimitive(match.subscription.triggerId))
            put("configurationKey",JsonPrimitive(match.subscription.fingerprint));put("gesture",JsonPrimitive(config.gesture.name))
            put("keyCode",if(match.token and 0x10000==0)JsonPrimitive(match.token) else JsonNull)
            put("button",if(match.token and 0x10000!=0)JsonPrimitive(match.token and 0xffff) else JsonNull)
            put("members",JsonArray(config.steps.map { step -> buildJsonObject {
                put("mode",step.mode.name);put("buttons",JsonArray(step.members.map { member -> buildJsonObject {
                    put("kind",member.button.kind.name);put("code",member.button.code)
                } }))
            } }))
            put("deviceIds",JsonArray(match.deviceIds.map(::JsonPrimitive)));put("displayId",JsonPrimitive(match.displayId))
            put("durationMillis",JsonPrimitive(match.durationMs));put("inputTime",JsonPrimitive(match.at));put("intercepted",JsonPrimitive(item.intercepted))
        })
        val wake=requireNotNull(systemContext).getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Hukori:key-execution").apply{setReferenceCounted(false)}
        try {wake.acquire(10_000)}catch(t:Throwable){runCatching{if(wake.isHeld)wake.release()};throw t}
        val lease=TimeExecutionLease{runCatching{if(wake.isHeld)wake.release()}}
        var handedOff=false
        try {
            if(!nativeDelivery.deliver(event,item.revision) {view->
                triggerRouter.dispatch(event,view) {rule,matched->
                    if (waitEvents?.deliver(rule,matched) == true) return@dispatch
                    val body=Wire.json.encodeToJsonElement(TriggerEvent.serializer(),matched)
                    engine?.let{target->
                        target.run(rule,mapOf("__hukori_event" to CapabilityRules.plain(body),"__hukori_event_json" to body.toString())+EventContextBindings.from(matched),lease,triggerEvent=matched)
                        handedOff=true
                    }
                }
            })staleNative(event, planChanged = true)
        } finally {if(!handedOff)lease.close();lease.admissionFinished()}
    }},{error->sourceProblem("keys.delivery","按键派发失败：${error.javaClass.simpleName}")})}
    private val keyQueue by keyQueueDelegate
    private val timeUserLock = Any()
    private val nativeDelivery = TriggerDeliveryGate(timeUserLock, { activeUser }, { triggerRouter.plan })
    private var deviceServices:SystemDeviceService?=null
    private var connectivityServices:SystemConnectivityService?=null
    private var clipboardSheet: SystemClipboardSheetBridge? = null
    private var clipboardHistory: SystemClipboardHistoryService? = null
    private var clipboardPanel: ((SystemControlPlan, RunToken) -> Any?)? = null
    private var controlServices:SystemControlService?=null
    private var screenContent:ScreenContentEngine?=null
    private var inputRuntime:InputRuntime?=null
    private var gestureRuntime:GestureRuntime?=null
    private var inputPicker:SystemInputPicker?=null
    private val screenEnhancementsDelegate=lazy { ScreenEnhancementBroker {activeUser} }
    private val screenEnhancements by screenEnhancementsDelegate
    private val applicationScreenLock=Any()
    @Volatile private var applicationScreen:ApplicationScreenCapture?=null
    private val retiringApplicationScreens=ConcurrentHashMap.newKeySet<ApplicationScreenCapture>()
    private var screenSubscriptions:ScreenContentSubscriptions?=null
    @Volatile private var nativePeerOwners:Map<String,HookOwner> = emptyMap()
    private var nativePeerOwnerUser = -1
    private var fileSources:FileEventSources?=null
    private var fileMediaSources:FileMediaPeerSources?=null
    @Volatile private var fileMediaPeerOwners:Map<String,HookOwner> = emptyMap()
    private var screenshotSources:ScreenshotSource?=null
    @Volatile private var screenshotPeerOwners:Map<String,HookOwner> = emptyMap()
    private var screenshotHostContexts:com.hewei.hukori.runtime.HukoriUserContext?=null
    private val screenshotVendorPeer get()=pkg in ScreenshotNativeEvents.vendors
    private class NativeItem(val revision:Long,val screenBytes:Long=0,val factory:()->TriggerEvent) {
        constructor(event:TriggerEvent,revision:Long):this(revision,0,{event})
        val event by lazy(factory)
    }
    private val queuedScreenBytes=AtomicLong()
    private val screenDeliveryOverflows=AtomicLong()
    private fun queueScreenEvent(revision:Long,bytes:Long,event:()->TriggerEvent) {
        while(true) {
            val retained=queuedScreenBytes.get()
            if(retained+bytes>32L*1024*1024) {screenDeliveryOverflows.incrementAndGet();sourceProblem(ScreenContent.WATCH,"屏幕触发输出队列达到内存预算");error("屏幕触发输出队列达到内存预算")}
            if(queuedScreenBytes.compareAndSet(retained,retained+bytes))break
        }
        if(!nativeQueue.offer(NativeItem(revision,bytes,event))) {
            queuedScreenBytes.addAndGet(-bytes);screenDeliveryOverflows.incrementAndGet();sourceProblem(ScreenContent.WATCH,"屏幕触发输出队列已满");error("屏幕触发输出队列已满")
        }
    }
    private val nativeStale=AtomicLong()
    private fun queueNative(event:TriggerEvent,revision:Long):Boolean = nativeQueue.offer(NativeItem(event,revision)).also { accepted ->
        if(!accepted)sourceProblem(BroadcastTriggers.sourceKey(event),"事件队列已满，等待不能保证完整接收")
    }
    private fun staleNative(event:TriggerEvent, planChanged:Boolean=false) {
        nativeStale.incrementAndGet()
        if (!planChanged && (event.provider == Providers.AUTHENTICATION || event.provider == ScreenTriggers.UNLOCK)) triggerRouter.authenticationObservationGap()
        if(systemContext!=null) {
            if (planChanged && event.userId == activeUser && event.provider == ScreenTriggers.UNLOCK)
                synchronized(timeUserLock) { if (event.userId == activeUser) triggerRouter.resetAuthentication(event) }
            if(planChanged && event.userId==activeUser) {
                // The source already validated its own owner; global plan publication only
                // retires ordinary command admission, not a still-subscribed wait instance.
                val enriched=if(event.provider in FileMediaTriggers.ids)event else eventMetadata.enrich(event)
                synchronized(timeUserLock) {
                    if(event.userId==activeUser)waitEvents?.dispatchCaptured(triggerRouter,enriched,triggerRouter.plan)
                }
            } else if(!planChanged)waitEvents?.dropped(event,"等待期间事件来源发生切换，旧事件无法完整交付")
        } else sourceProblem(BroadcastTriggers.sourceKey(event),"事件来源发生切换，旧事件未交付")
    }
    private val deliveredHookEvents=object:LinkedHashMap<String,Boolean>(1024,.75f,true){override fun removeEldestEntry(e:MutableMap.MutableEntry<String,Boolean>?)=size>4096}
    private val nativeQueueDelegate=lazy {OccurrenceQueue<NativeItem>(512){item->try { owned {
        val captured = item.event
        if (systemContext != null && captured.provider in setOf(Providers.AUTHENTICATION, ScreenTriggers.UNLOCK))
            refreshAuthenticationObservation()
        if(systemContext==null) {
            // The source validated the immutable capture. A global plan update does not
            // retire its owner; transport via the current authenticated marker while
            // preserving the captured plan for the backend's ordinary-command gate.
            val marker=synchronized(timeUserLock) {
                nativePeerOwners[captured.provider]?.takeIf { captured.userId==activeUser &&
                    (captured.provider!=NfcTriggers.ID || it.revision==item.revision) }
            }
            if(marker!=null) {
                val e=P.Event.newBuilder().setRuleId(marker.id).setRevision(marker.revision)
                    .setNativePlanRevision(item.revision).setUserId(captured.userId)
                    .setPackageName(pkg).setProcessName(process).setMethod(marker.spec.methodName)
                    .setPhase(marker.spec.phase.ordinal)
                    .setTriggerEvent(ByteString.copyFromUtf8(Wire.json.encodeToString(captured))).build()
                peerChannel?.submit(P.Events.newBuilder().addEvents(e).build().toByteArray())
            }
        } else if (captured.provider == Providers.AUTHENTICATION) {
            val enriched = eventMetadata.enrich(captured)
            if (!nativeDelivery.authentication(enriched) { view -> triggerRouter.dispatch(enriched, view, ::runNativeTrigger) })
                staleNative(captured)
        } else if(captured.provider == TouchIdleTriggers.ID) {
            if(!nativeDelivery.touchIdle(captured,{touchIdleSources?.accepts(captured)==true}) { view ->
                triggerRouter.dispatch(captured,view,::runNativeTrigger)
            })staleNative(captured)
        } else if(captured.provider == NfcTriggers.ID) {
            if(!nativeDelivery.nfc(captured,{nativePeerOwners[NfcTriggers.ID]?.revision==item.revision}) { view ->
                triggerRouter.dispatch(captured,view,::runNativeTrigger)
                capabilityCaptures?.let { captures ->
                    captures.complete(captures.interested("NFC",captured.userId,capturedNanos=captured.capturedNanos),
                        CapabilityCaptureResult("CAPTURED",uid=(captured.values["uid"] as JsonPrimitive).content))
                }
            })staleNative(captured)
        } else if(captured.provider in TelephonyTriggers.calls) {
            if(!nativeDelivery.telephony(captured,{callSources?.accepts(captured)==true}) { view -> triggerRouter.dispatch(captured,view,::runNativeTrigger) })staleNative(captured)
        } else if (captured.provider in ApplicationTriggers.ids || captured.provider == ScreenshotTriggers.ID) {
            if (captured.userId == activeUser || triggerRouter.acceptsApplicationEvent(activeUser, captured.userId, captured.provider)) {
                val enriched = eventMetadata.enrich(captured)
                if (!nativeDelivery.application(enriched, item.revision, { owner, target -> triggerRouter.acceptsApplicationEvent(owner, target, enriched.provider) }) { view ->
                    triggerRouter.dispatch(enriched, view, ::runNativeTrigger)
                }) staleNative(captured, planChanged = true)
            }
        } else if(captured.userId!=activeUser || item.revision!=triggerRouter.plan.revision)staleNative(captured, planChanged = true)
        else {
            // Metadata may call PackageManager. Keep it outside the user/plan lock and recheck
            // admission afterwards; submission must use exactly the plan which was validated.
            val enriched = if(systemContext!=null && captured.provider !in FileMediaTriggers.ids)eventMetadata.enrich(captured) else captured
            if(!nativeDelivery.deliver(enriched,item.revision) { view ->
                triggerRouter.dispatch(enriched,view,::runNativeTrigger)
            })staleNative(captured, planChanged = true)
        }
    }} catch(t:Throwable) {
        sourceProblem(runCatching { BroadcastTriggers.sourceKey(item.event) }.getOrDefault(ScreenContent.WATCH),"事件交付失败：${t.message}")
        throw t
    } finally { if(item.screenBytes>0) queuedScreenBytes.addAndGet(-item.screenBytes) }}}
    private val nativeQueue by nativeQueueDelegate
    private data class SmsDelivery(val event:TriggerEvent,val revision:Long)
    private val smsQueueDelegate=lazy {BoundedEventWorker<SmsDelivery>("hukori-sms-delivery",TelephonyTriggers.SMS_QUEUE_ITEMS,
        TelephonyTriggers.SMS_QUEUE_BYTES.toLong(),{item->owned{
            val event=item.event
            if(systemContext!=null) {
                if(!nativeDelivery.telephony(event,{smsPeerOwners.values.any{it.revision==item.revision}}) {
                    view -> triggerRouter.dispatch(event,view,::runNativeTrigger)
                })staleNative(event)
            } else {
                // Capture the authenticated owner under the plan lock; Binder work stays outside.
                val owner=synchronized(timeUserLock) {
                    nativePeerOwners[TelephonyTriggers.SMS]?.takeIf{it.revision==item.revision&&event.userId==activeUser}
                }
                if(owner!=null) {
                    val encoded=Wire.json.encodeToString(event).toByteArray()
                    check(encoded.size<=TelephonyTriggers.MAX_SMS_BYTES){"sms_event_budget"}
                    val payload=P.Event.newBuilder().setRuleId(owner.id).setRevision(owner.revision).setUserId(event.userId)
                        .setPackageName(pkg).setProcessName(process).setMethod(owner.spec.methodName).setPhase(owner.spec.phase.ordinal)
                        .setTriggerEvent(ByteString.copyFrom(encoded)).build()
                    val batch=P.Events.newBuilder().addEvents(payload).build().toByteArray()
                    check(batch.size<=TelephonyTriggers.MAX_SMS_BATCH_BYTES){"sms_batch_budget"}
                    peerChannel?.submit(batch) ?: error("sms_peer_unavailable")
                } else nativeStale.incrementAndGet()
            }
        }},{smsProblem("短信事件交付失败：${it.javaClass.simpleName}")})}
    private val smsQueue by smsQueueDelegate
    private fun queueSms(event:TriggerEvent,rev:Long) {
        val size=Wire.json.encodeToString(event).toByteArray().size
        if(size>TelephonyTriggers.MAX_SMS_BYTES||!smsQueue.offer(SmsDelivery(event,rev),size.toLong()))smsProblem("短信事件队列达到容量或内存上限")
    }
    private fun updateVariableTriggerSource() {
        variableTriggerSubscription?.close();variableTriggerSubscription=null
        val target=engine ?: return
        target.recheckVariableTriggers()
        val view=triggerRouter.plan;val user=activeUser
        if(VariableTriggers.ID !in view.providers)return
        variableTriggerSubscription=requireNotNull(systemVariables).registry(user).occurrences.subscribe { occurrence -> owned {
            val event=occurrence.event(user)
            nativeDelivery.deliver(event,view.revision) { current ->
                if(current===view)triggerRouter.dispatch(event,view) { rule,matched ->
                    if(waitEvents?.deliver(rule,matched)==true)return@dispatch
                    if(!target.enqueueVariableTrigger(rule,matched,occurrence.feedback){activeUser==user && triggerRouter.plan===view})
                        errors[VariableTriggers.ID]="变量事件未接收；请检查过载、取消或计划变更"
                }
            }
        } }
    }
    private fun runNativeTrigger(rule:RuleDefinition,event:TriggerEvent) {
        if (waitEvents?.deliver(rule,event) == true) return
        val body=Wire.json.encodeToJsonElement(TriggerEvent.serializer(),event)
        @Suppress("UNCHECKED_CAST") val values=CapabilityRules.plain(body) as Map<String,Any?>
        engine?.run(rule,mapOf("__hukori_event" to java.util.Collections.unmodifiableMap(values),"__hukori_event_json" to body.toString()) + EventContextBindings.from(event),triggerEvent=event)
    }
    private data class ExternalDelivery(val event:TriggerEvent,val revision:Long)
    private val externalCallbacks=ConcurrentHashMap<String,IHukoriExternalReceipt>()
    private val externalReceipts=ConcurrentHashMap<String,ExternalReceipt>()
    private val externalNotice by lazy { ConflatedNotification(notifications) {
        externalReceipts.entries.toList().forEach { (id,value) ->
            if(externalReceipts.remove(id,value)) {
                val callback=externalCallbacks[id]
                runCatching { callback?.onChanged(Wire.json.encodeToString(value)) }
                if(value.complete && callback!=null)externalCallbacks.remove(id,callback)
            }
        }
    } }
    private val externalOccurrences=ExternalOccurrences({ receipt ->
        externalReceipts.compute(receipt.id) { _,old -> if(old!=null && old.revision>=receipt.revision)old else receipt }
        externalNotice.signal()
    })
    private val externalQueueDelegate=lazy { BoundedEventWorker<ExternalDelivery>("hukori-external-events",64,16L*1024*1024,{ delivery ->
        val event=delivery.event
        val admitted=generationGate.enter()
        var problem:String?=null
        try {
            check(admitted) { "运行时正在重载，请重新触发" }
            check(nativeDelivery.deliver(event,delivery.revision) { view ->
                triggerRouter.dispatch(event,view) { rule,matched ->
                    if (waitEvents?.deliver(rule,matched) == true) return@dispatch
                    val browsers=rule.triggerInstances().filter { it.id in matched.triggerIds && it.spec.provider==ExternalTriggers.BROWSER && ExternalTriggers.text(it.spec,"openAfter","false")=="true" }
                        .map { ExternalTriggers.text(it.spec,"browserPackage") }.distinct()
                    val ticket=externalOccurrences.execution(event.id,rule.id,matched.triggerIds,browsers)
                    try {
                        val current=requireNotNull(engine) { "运行时尚未准备好" }
                        val body=Wire.json.encodeToJsonElement(TriggerEvent.serializer(),matched)
                        val id=current.run(rule,mapOf("__hukori_event" to CapabilityRules.plain(body),"__hukori_event_json" to body.toString())+EventContextBindings.from(matched),retirementLease=ticket,triggerEvent=matched)
                        ticket.bind(id,current.executionRecords(listOf(id)).singleOrNull())
                    } catch(error:Throwable) { ticket.failed();throw error }
                }
            }.also { accepted -> if(!accepted)staleNative(event, planChanged = true) }) { "用户或规则已变更，请重新触发" }
        } catch(error:Throwable) { problem=error.message ?: "外部事件失败" }
        finally {
            try { externalOccurrences.seal(event.id,problem) }
            finally { if(admitted)generationGate.leave() }
        }
    },{ sourceProblem("external",it.message ?: "external_delivery_failed") }) }
    private val externalQueue get()=externalQueueDelegate.value
    private fun submitExternal(payload:String,receipt:IHukoriExternalReceipt) = generationGate.withLease {
        // onTransact also holds a lease; keep direct/local calls under the same admission contract.
        val bytes=payload.toByteArray().size
        require(bytes<=ExternalTriggers.MAX_EVENT_BYTES) { "外部事件超过容量" }
        val event=Wire.json.decodeFromString<TriggerEvent>(payload)
        ExternalTriggers.validateEvent(event)
        val captured=synchronized(timeUserLock) {
            check(event.userId==activeUser) { "外部事件用户已切换" }
            // Completed occurrences can still own an undelivered Binder receipt.
            // Do not let a duplicate ID replace that callback before it has retired.
            check(!externalCallbacks.containsKey(event.id)) { "此事件已提交" }
            check(externalCallbacks.size<64) { "待交付的外部事件过多" }
            externalOccurrences.begin(event.id,event.userId)
            externalCallbacks[event.id]=receipt
            ExternalDelivery(event,triggerRouter.plan.revision)
        }
        try {
            if(!externalQueue.offer(captured,bytes.toLong())) {
                waitEvents?.dropped(event,"外部事件队列已满");externalOccurrences.seal(event.id,"外部事件队列已满")
            }
        } catch(error:Throwable) { waitEvents?.dropped(event,error.message ?: "外部事件派发失败");externalOccurrences.seal(event.id,error.message ?: "外部事件派发失败") }
    }
    private val revision=AtomicLong(System.nanoTime())
    @Volatile private var planRevision=0L
    private var process=""
    private var pkg=""
    private var loader:ClassLoader?=null
    @Volatile private var systemContext:Context?=null
    private var engine:RuleEngine?=null
    private var bootstrap:XposedInterface.HookHandle?=null
    private val errors=ConcurrentHashMap<String,String>()
    private val dropped=AtomicLong()
    private val guard=ThreadLocal.withInitial { false }
    private val executionListeners=RemoteCallbackList<IHukoriExecutionListener>()
    private val pendingHistory=ConcurrentHashMap<String,ExecutionRecord>()
    private val recordsUser=ConcurrentHashMap<String,Int>()
    @Volatile private var directorySessions: SystemDirectorySessions? = null
    private var data:SystemRuntimeData?=null
    private var systemVariables:SystemVariables?=null
    private var variableTriggerSubscription:AutoCloseable?=null
    @Volatile private var storeEndpoint:StoreEndpoint?=null
    @Volatile private var shellProxy:IHukoriShell?=null
    @Volatile private var injectedShell:IHukoriShell?=null
    @Volatile private var systemUiSeen=0L
    @Volatile private var remote:IHukoriRuntime?=null
    @Volatile private var backendProtocol=0
    @Volatile private var peerChannel:IHukoriHookPeer?=null
    private val peerLifetime=Binder()
    private var tileTelephonyHost:QuickSettingsTileTelephonyHost?=null
    private val peerLifecycle=object:IHukoriRuntimeLifecycle.Stub(){
        override fun onRuntimeRetiring(generation:Long):Boolean {
            if(!generationGate.pause())return false
            if(generationGate.active!=0L||connecting.get()||dialogHost?.isIdle()==false||screenshotHost?.isIdle()==false||networkHost?.busy==true||(systemUiShellDelegate.isInitialized()&&!systemUiShell.isIdleForReload())){generationGate.resume();return false}
            mainHandler.removeCallbacksAndMessages(null)
            disconnectPeer(false);planRevision=0
            if(eventReadyPeer)generationGate.resume() else mainHandler.postDelayed({generationGate.resume();connectPeer()},1500)
            return true
        }
    }
    private val systemUiShellDelegate=lazy { ShellRpcEndpoint({ check(Binder.getCallingUid()==Process.SYSTEM_UID) },3600000,generationGate) }
    private val systemUiShell by systemUiShellDelegate
    private val eventQueueDelegate=lazy {HookEventQueue<MethodEvent>(256,onFailure={event,error->event.owners.forEach { hookError(it.id,error) }}){event->owned{dispatch(event)}}}
    private val eventQueue by eventQueueDelegate
    private data class Installed(val handle:XposedInterface.HookHandle)
    private val mutations=HashMap<Pair<String,ClassLoader>,PreparedHookMutation>()
    private val peerHubDelegate=lazy {HookPeerHub(::peerCaller,::receiveEvents,generationGate,screenEnhancements,menus={ identity,menuPackage ->
        val value=publishedMenus
        val plan=if(identity.user==value.user)ContextMenuPeerPlan(value.user,value.revision,value.entries,value.settings.orderFor(menuPackage))
            else ContextMenuPeerPlan(identity.user,value.revision)
        Wire.json.encodeToString(plan).toByteArray()
    }) { user,q -> requireNotNull(systemVariables).request(user,q,false) }.also { hub ->
        hub.onSourcesChanged={
            // Preserve even a disconnect/reconnect that completes before the control queue runs.
            refreshAuthenticationObservation()
            enqueue { prepareWaitEvents() }
        }
        hub.onContextMenuFailure={ user,catalog,ids,message ->
            val current=publishedMenus
            if(current.user==user && current.revision==catalog)waitEvents?.menuFailure(user,ids,message)
        }
    }}
    private val peerHub by peerHubDelegate
    private val hookListener=object:IHukoriStoreListener.Stub(){override fun onStoreChanged(user:Int,generation:Long){
        if(generation==Protocol.RETIRING_GENERATION){disconnectPeer(false);planRevision=0}
        if(generationGate.accepting && !(eventReadyPeer&&generation==Protocol.RETIRING_GENERATION))
            if(eventReadyPeer)mainHandler.post{connectPeer()} else mainHandler.postDelayed({connectPeer()},if(generation==Protocol.RETIRING_GENERATION)1000 else 0)
    }}
    private var peerAttempts=0
    private val connecting=java.util.concurrent.atomic.AtomicBoolean()
    private val refreshRequested=java.util.concurrent.atomic.AtomicBoolean()
    private var systemUiHeartbeatTask=false
    private val managerRegistrationDelegate=lazy {
        ManagerRegistration(generationGate,::registerWithApp) { error ->
            errors["bridge"]=(error.message ?: error.javaClass.simpleName).take(512)
            report(error)
        }
    }
    private val managerRegistration by managerRegistrationDelegate
    private fun requestManagerRegistration() { if(systemContext!=null)managerRegistration.request() }
    private val hookHelper by lazy {InjectedHookHelper(pkg,process)}
    @Volatile private var methodOwners=emptyMap<HookMethodKey,MethodOwners>()
    private val installed=HashMap<HookMethodKey,Installed>()
    private val resolved=HashMap<HookSpec,Method>()
    private val observedClasses=HashMap<String,MutableSet<Class<*>>>()
    @Volatile private var watchedClassNames=emptySet<String>()
    @Volatile private var activeOwners=emptyList<HookOwner>()
    private val loaderHooks=ArrayList<XposedInterface.HookHandle>()
    private val loadingNotifications=ConcurrentHashMap.newKeySet<Class<*>>()
    @Volatile private var visibleHookCount=0
    private fun report(e:Throwable) { runCatching { log(android.util.Log.ERROR,"Hukori",e.message ?: e.javaClass.name,e) } }
    private fun enqueue(work:()->Unit) {
        if(!generationGate.accepting)return
        try{control.execute {owned{try{work()}catch(e:Throwable){errors["runtime"]=(e.message ?: e.javaClass.simpleName).take(512);report(e)}}}}
        catch(_:RejectedExecutionException){}
    }
    override fun onModuleLoaded(param:ModuleLoadedParam) {
        process=if(param.isSystemServer) "system_server" else param.processName
        configureNativeLibrary(param.isSystemServer)
    }
    private fun configureNativeLibrary(isSystemServer:Boolean){
        val installation = moduleApplicationInfo
        HukoriFileWorkers.configure(prepareNow = isSystemServer) { installation.sourceDir to java.io.File("/data/system/hukori/file-workers") }
        // Module loaders only search APK!/lib, which cannot load our compressed libraries.
        // PackageManager's extracted directory has the executable apk_data_file label.
        com.hewei.hukori.nativebridge.NativeLibraryFile.verifyInstallation(installation.sourceDir, installation.nativeLibraryDir)
        com.hewei.hukori.discovery.DexKitNativeLibrary.configure(installation.nativeLibraryDir)
        // API102 supplies process identity separately; its initial name need not be "system_server".
        if (isSystemServer || process.substringBefore(':') == "com.android.systemui" || PhoneNativeEvents.isHost(process) || NfcNativeEvents.isHost(process) || ScreenshotNativeEvents.accepts(process,setOf(pkg),process)) {
            HukoriNativeMethodLibrary.configureInstalled(installation.nativeLibraryDir)
            // Package replacement can delete this directory even when a busy old generation
            // refuses reload. Map its own libraries now; Bridges and workers remain on demand.
            var failure: Throwable? = null
            try { com.hewei.hukori.discovery.DexKitNativeLibrary.load() } catch (e: Throwable) { failure = e }
            try { HukoriNativeMethodLibrary.load() } catch (e: Throwable) {
                if (failure == null) failure = e else if (failure !== e) failure.addSuppressed(e)
            }
            failure?.let { throw it }
        } else HukoriNativeMethodLibrary.configureApplication(installation.sourceDir) {
            val ctx = Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as? Context
                ?: error("native_context_unavailable")
            java.io.File(ctx.codeCacheDir, "hukori-native")
        }
    }
    private fun nativeReloadDirectory(): String? {
        if (!com.hewei.hukori.discovery.DexKitNativeLibrary.loaded && !HukoriNativeMethodLibrary.installedLoaded) return null
        val context = systemContext ?: Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as? Context
            ?: error("native_reload_context_unavailable")
        // Read the installed replacement, not this generation's ApplicationInfo snapshot.
        val next = context.packageManager.getApplicationInfo("com.hewei.hukori", 0)
        com.hewei.hukori.nativebridge.NativeLibraryFile.verifyInstallation(next.sourceDir, next.nativeLibraryDir)
        com.hewei.hukori.discovery.DexKitNativeLibrary.checkReload(next.nativeLibraryDir)
        HukoriNativeMethodLibrary.checkReload(next.nativeLibraryDir)
        return java.io.File(next.nativeLibraryDir).canonicalPath
    }

    private fun install(method:Method,id:String,callback:XposedInterface.Hooker):XposedInterface.HookHandle {
        return replacement.install(method,id,callback)
    }
    private fun disconnectPeer(close:Boolean) {
        synchronized(contextMenuLock) { reportedMenuFailure=null;contextMenuHooks.also { contextMenuHooks=null } }?.let { owner ->
            retiringContextMenus.add(owner)
            runCatching { peerConnector.execute { retireContextMenus(owner) } }.onFailure { errors[ExternalTriggers.MENU]="菜单退出等待清理" }
        }
        nativePeerOwners=emptyMap();screenshotPeerOwners=emptyMap();planRevision=0
        // A failed screenshot unhook must not prevent retirement of the shared peer channel.
        // ScreenshotEventSources has already stopped admission and retains failed handles.
        runCatching{screenshotSources?.close();screenshotSources=null}
            .onFailure{errors[ScreenshotTriggers.ID]="截图来源退出失败：${it.javaClass.simpleName}"}
        runCatching{nfcSource?.close();nfcSource=null}.onFailure{errors[NfcTriggers.ID]="NFC 来源退出失败：${it.javaClass.simpleName}"}
        runCatching{fileMediaSources?.close();fileMediaSources=null}
            .onFailure{failure->FileMediaTriggers.peers.forEach { errors[it]="文件与媒体来源退出失败：${failure.javaClass.simpleName}" }}
        runCatching{smsSources?.close();smsSources=null}.onFailure{errors[TelephonyTriggers.SMS]="短信来源退出失败：${it.javaClass.simpleName}"}
        val (capture,channel)=synchronized(applicationScreenLock) {
            (applicationScreen to peerChannel).also { applicationScreen=null;peerChannel=null }
        }
        capture?.let(::retireApplicationScreen)
        val target=remote
        if(close&&target!=null){
            check(backendProtocol>=5){"peer_backend_requires_v5"}
            channel?.close()
            if(systemUiShellDelegate.isInitialized())target.detachInjectedShell(systemUiShell)
            if(backendProtocol>=NotificationPanels.MIN_RUNTIME_VERSION)panelHost?.let { runCatching { target.detachPanelHost(it) } }
            if(backendProtocol>=SystemBars.MIN_RUNTIME_VERSION)systemBarHost?.let { runCatching { target.detachSystemBarHost(it) } }
            if(backendProtocol>=HukoriNetworkActions.MIN_RUNTIME_VERSION)networkHost?.let { runCatching { target.detachNetworkPeer(it) } }
            if(backendProtocol>=ScreenshotAction.MIN_RUNTIME_VERSION)screenshotHost?.let { runCatching { target.detachScreenshotHost(it,false) } }
        }
        peerDeath?.let{death->runCatching{peerBinder?.unlinkToDeath(death,0)}}
        peerDeath=null;peerBinder=null;remote=null
    }
    private fun retireContextMenus(owner:ContextMenuHooks) {
        runCatching { owner.close();owner.whenRetired {
            if(retiringContextMenus.remove(owner) && generationGate.accepting && peerChannel!=null)
                runCatching { peerConnector.execute { runCatching { prepareContextMenus() }.onFailure {
                    errors[ExternalTriggers.MENU]="菜单重新准备失败：${it.javaClass.simpleName}"
                } } }
        } }
            .onFailure { errors[ExternalTriggers.MENU]="菜单退出失败：${it.javaClass.simpleName}" }
    }
    private fun prepareContextMenus() {
        if(backendProtocol<ExternalTriggers.MIN_RUNTIME_VERSION || systemContext!=null || eventReadyPeer || screenshotVendorPeer)return
        check(contextMenuPreparing.compareAndSet(false,true)) { "context_menu_preparing" }
        var created:ContextMenuHooks?=null
        var fetched:Pair<IHukoriHookPeer,ContextMenuPeerPlan>?=null
        try {
            // A real catalog/connection event may retry failed unhook or main-thread cleanup.
            // Keep failed owners until their retirement signal; never add a timer retry.
            retiringContextMenus.toList().forEach(::retireContextMenus)
            val channel=requireNotNull(peerChannel)
            val ctx=Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as? Context ?: return
            val bytes=channel.getContextMenuPlan(ctx.packageName)
            require(bytes.size<=192*1024)
            val value=Wire.json.decodeFromString<ContextMenuPeerPlan>(bytes.toString(Charsets.UTF_8)).also { it.validate();require(it.userId==android.os.Process.myUid()/100000) }
            fetched=channel to value
            // Owner choice is short and local. Binder, source verification, install and unhook stay outside this lock.
            val existing=synchronized(contextMenuLock) {
                if(peerChannel!==channel || !generationGate.accepting)return
                contextMenuHooks
            }
            if(existing!=null) {
                if(value.entries.isEmpty() && value.order.isEmpty()) {
                    synchronized(contextMenuLock) { if(contextMenuHooks===existing)contextMenuHooks=null }
                    retiringContextMenus.add(existing);retireContextMenus(existing)
                } else existing.update(value)
                return
            }
            if(value.entries.isEmpty() && value.order.isEmpty())return
            check(retiringContextMenus.isEmpty()) { "context_menu_retirement_pending" }
            val owner=ContextMenuHooks(ctx,requireNotNull(loader),{method,id,hooker ->
                val handle=install(method,id,XposedInterface.Hooker { chain ->
                    if(!generationGate.enter())chain.proceed() else try { hooker.intercept(chain) } finally { generationGate.leave() }
                });AutoCloseable { handle.unhook() }
            },{error -> errors[ExternalTriggers.MENU]="菜单回调失败：${error.javaClass.simpleName}" },{ plan,error ->
                reportMenuFailure(channel,plan,"菜单回调失败：${error.javaClass.simpleName}")
            })
            created=owner
            owner.start(value)
            val published=synchronized(contextMenuLock) {
                if(peerChannel===channel && generationGate.accepting && contextMenuHooks==null) { contextMenuHooks=owner;true } else false
            }
            if(published) { created=null;errors.remove(ExternalTriggers.MENU) }
        } catch(error:Throwable) {
            fetched?.let { (channel,plan) -> reportMenuFailure(channel,plan,"菜单准备失败：${error.javaClass.simpleName}") }
            throw error
        } finally {
            created?.let { retiringContextMenus.add(it);retireContextMenus(it) }
            contextMenuPreparing.set(false)
        }
    }
    private fun publishContextMenus() {
        try {
        val store=users.get(activeUser).store
        val settings=store.entry("settings","context-menus")?.value?.toStringUtf8()?.let { Wire.json.decodeFromString<ContextMenuSettings>(it) } ?: ContextMenuSettings()
        settings.validate()
        val active=(preparedRules.values+waitEvents?.rules().orEmpty()).flatMap { it.triggerInstances() }.filter { it.enabled && it.spec.provider==ExternalTriggers.MENU }.map { ExternalTriggers.text(it.spec,"menuId") }.toSet()
        require(settings.entries.map { it.id }.toSet().containsAll(active)) { "等待引用的菜单项目不存在" }
        val entries=settings.entries.filter { it.id in active }.map { entry ->
            ContextMenuPeerEntry(entry.id,entry.title,store.entry("external-menu-tokens",entry.id)?.value?.toStringUtf8() ?: error("菜单调用密钥缺失"))
        }
        val previous=publishedMenus
        if(previous.user==activeUser && previous.settings==settings && previous.entries==entries)return
        publishedMenus=PublishedMenus(activeUser,revision.incrementAndGet(),settings,entries)
        if(peerHubDelegate.isInitialized())peerHub.invalidate()
        } catch(error:Throwable) {
            waitEvents?.problem(ExternalTriggers.MENU,"菜单发布失败：${error.message?.take(256) ?: error.javaClass.simpleName}")
            throw error
        }
    }
    private fun retireApplicationScreen(capture:ApplicationScreenCapture) {
        if(!retiringApplicationScreens.add(capture))return
        capture.close()
        capture.whenInputDrained {
            // The closing reply worker cannot wait for itself. Reuse the existing connector,
            // once, after its drain notification; failed termination remains owned for shutdown.
            runCatching { peerConnector.execute {
                if(capture.awaitInputClosed(2000))retiringApplicationScreens.remove(capture)
                else errors[ScreenContent.WATCH]="应用输入线程尚未退出"
            } }
        }
    }
    private fun logReloadRefusal(reason:String) {
        // API102 reports false as FAILED with a null message. Keep the reason observable
        // without throwing, reopening another owner's gate, or logging from Hook callbacks.
        runCatching {
            val name=process.take(96).replace('\n',' ').replace('\r',' ')
            val detail=reason.take(512).replace('\n',' ').replace('\r',' ')
            log(android.util.Log.WARN,"Hukori","hot_reload_refused generation=$runtimeGeneration process=$name state=$reloadState reason=$detail")
        }
    }
    private fun deferReload(reason:String):Boolean {
        reloadReason=reason;reloadState="DEFERRED";logReloadRefusal(reason)
        return false
    }
    private fun rejectReload(reason:String):Boolean {
        deferReload(reason)
        deviceServices?.cancelReload();networkHost?.cancelReload();generationGate.resume();requestManagerRegistration();timeSources?.update(clockChanged=true);touchIdleSources?.resume()
        return false
    }
    override fun onHotReloading(param:HotReloadingParam):Boolean {
        // Framework-triggered updates and manual requests use the same readiness checks,
        // including system_server and SystemUI. No target gets to bypass busy work.
        if(runtimeUi?.composeStarted==true)return deferReload("系统窗口已初始化 Compose；全局快照观察者无法完整退出，需正常重启后加载新模块")
        if(runtimeUi?.failure!=null)return deferReload("系统窗口线程异常，窗口资源尚未确认退出")
        if(networkHost?.blocksHotReload==true)return deferReload("SystemUI 网络库已初始化；共享 HTTP/2 worker 无公开卸载屏障，需正常重启进程后加载新模块")
        if(notificationRuntime?.idle==false)return rejectReload("通知操作尚未结束")
        if(wallpaperService?.isIdle()==false)return rejectReload("壁纸任务或完成确认尚未结束")
        if(networkBridge?.busy==true || networkHost?.busy==true)return rejectReload("网络动作尚未退出")
        if(screenshotBridge?.isIdle()==false || screenshotHost?.isIdle()==false)return rejectReload("截图尚未结束")
        if(screenTools?.isIdle()==false)return rejectReload("屏幕工具或其资源尚未退出")
        if(dialogs?.isIdle()==false || dialogHost?.isIdle()==false)return rejectReload("对话框尚未结束")
        try { nativeReloadDirectory() } catch (failure: Exception) {
            return deferReload(failure.message ?: "原生库重载条件不满足")
        }
        try { deviceServices?.prepareReload() } catch(e:Exception) {
            return deferReload("息屏实例尚未安全解除：${e.message}")
        }
        if(!generationGate.pause()){
            deviceServices?.cancelReload();logReloadRefusal("模块已暂停准入或正在退出");return false
        }
        // Freeze direct app-to-SystemUI admission as well as the rule engine. A request that
        // won the race before this barrier rejects reload before any irreversible cleanup.
        if(networkHost?.prepareReload()==false)return rejectReload("SystemUI 网络后端正在使用或已初始化共享网络资源")
        screenSources?.observationGap()
        touchIdleSources?.observationGap()
        reloadState="CHECKING";reloadReason=""
        if(screenSources?.idle()==false)return rejectReload("屏幕解锁记录尚未处理完成")
        if(keySources?.idle()==false || keyQueueDelegate.isInitialized() && !keyQueue.idle())return rejectReload("按键手势或派发尚未结束")
        if(timeSources?.isIdle()==false)return rejectReload("时间任务或资源清理尚未结束")
        if(generationGate.active!=0L)return rejectReload("方法回调或后台操作尚未结束")
        if(externalCallbacks.isNotEmpty() || externalQueueDelegate.isInitialized()&&!externalQueue.idle())return rejectReload("外部事件或资源尚未退出")
        if(nativeQueueDelegate.isInitialized()&&!nativeQueue.isIdle())return rejectReload("系统事件队列尚未处理完成")
        if(capabilityCaptures?.idle()==false)return rejectReload("临时采集尚未结束")
        if(nfcSource?.idle()==false)return rejectReload("NFC 事件尚未处理完成")
        if(callSources?.idle()==false||smsSources?.idle()==false||smsQueueDelegate.isInitialized()&&!smsQueue.idle())return rejectReload("电话或短信事件尚未处理完成")
        if(eventQueueDelegate.isInitialized()&&!eventQueue.isIdleForReload())return rejectReload("事件队列尚未处理完成")
        if(connecting.get())return rejectReload("连接正在建立")
        if(panelHost?.idle==false)return rejectReload("通知面板操作或恢复通知的防重复提醒状态仍有效")
        if(systemBarHost?.idle==false)return rejectReload("系统栏宿主尚未退出")
        if(contextMenuPreparing.get() || synchronized(contextMenuLock){contextMenuHooks?.idle==false} || retiringContextMenus.isNotEmpty())return rejectReload("上下文菜单回调尚未退出")
        if(clipboardSheet?.isIdle()==false)return rejectReload("剪贴板面板尚未退出")
        if(clipboardHistory?.isIdle()==false)return rejectReload("剪贴板历史仍在写入或处理捕获")
        if(controlServices?.isIdle()==false)return rejectReload("系统动作、通知隐藏状态、常亮或资源清理尚未结束")
        if(connectivityServices?.isIdle()==false)return rejectReload("系统连接请求尚未结束")
        if(deviceServices?.isIdle()==false)return rejectReload("设备原生查询尚未结束")
        if(inputPicker?.isIdle()==false)return rejectReload("屏幕拾取尚未结束")
        if(gestureRuntime?.isIdle()==false)return rejectReload("手势录制或资源清理尚未结束")
        if(inputRuntime?.isIdle()==false)return rejectReload("输入动作尚未结束")
        if(applicationScreen?.isInputIdle()==false || retiringApplicationScreens.any { !it.isInputIdle() } || screenEnhancementsDelegate.isInitialized() && !screenEnhancements.isInputIdle())return rejectReload("跨进程输入尚未退出")
        if(screenContent?.isIdle()==false)return rejectReload("屏幕内容采集尚未结束")
        if(!RemoteVariablesApi.canReload())return rejectReload("仍有跨进程变量请求未完成")
        if(systemVariables?.hasObjects()==true)return rejectReload("仍有保存的对象实例或清理任务，请主动释放后更新")
        if(engine?.isIdleForReload()==false)return rejectReload("脚本仍在运行或停止中")
        if(storeEndpoint?.canReload()==false)return rejectReload("存储传输尚未完成")
        if(systemUiShellDelegate.isInitialized()&&!systemUiShell.isIdleForReload())return rejectReload("Shell 请求尚未结束")
        if(peerHubDelegate.isInitialized()&&!peerHub.canReload())return rejectReload("目标进程需先加载支持 v5 的模块")
        if(remote!=null&&backendProtocol<5)return rejectReload("系统后端需先加载支持 v5 的模块")
        try {
            // Recheck after admission is paused and active work has drained: a last preparation
            // could have loaded JNI after the earlier, non-destructive preflight.
            val nextNativeDirectory = nativeReloadDirectory()
            // Resolve the replacement's bootstrap inputs before any irreversible cleanup.
            val state=Bundle().apply{
                putInt("schema",1);putString("package",pkg);putString("process",process);putInt("user",activeUser)
                nextNativeDirectory?.let { putString("nativeDirectory", it) }
                if(pkg!="android")putByteArray("peerPlan",PeerReloadState.encode(activeOwners,activeUser))
                screenSources?.let { putBundle("screenState",it.save()) }
            }
            check(loader!=null){"classloader_not_ready"}
            if(pkg=="android")check(systemContext!=null){"system_boot_not_finished"}
            val classes=observedClasses.values.flatMap{it.toList()}.toTypedArray()
            param.setSavedInstanceState(arrayOf(state,loader,systemContext,classes))
            if(systemContext!=null){
                flushHistory()
                val n=lifecycleListeners.beginBroadcast()
                try{repeat(n){
                    val ready=try{lifecycleListeners.getBroadcastItem(it).onRuntimeRetiring(runtimeGeneration)}catch(_:DeadObjectException){true}
                    check(ready){"client_retirement_refused"}
                }}
                finally{lifecycleListeners.finishBroadcast()}
                if(peerHubDelegate.isInitialized())peerHub.notifyRetiring()
                val ctx=systemContext!!
                // Package replacement may have stopped the manager. The Provider can start
                // its new process and explicitly retire cached references without an old listener.
                val ack=ctx.contentResolver.call(Uri.parse("content://${Wire.AUTHORITY}"),Protocol.RETIRE,null,Bundle().apply{putBinder(Protocol.BINDER,runtime)})
                check(ack?.getBoolean(Protocol.RETIRE_ACK)==true){"manager_retirement_not_acknowledged"}
                check(ServiceDiscovery.retire(ServiceDiscovery.RUNTIME,runtime)){"runtime_service_retirement_failed"}
                storeEndpoint?.let{check(ServiceDiscovery.retire(ServiceDiscovery.STORE,it)){"store_service_retirement_failed"}}
            } else disconnectPeer(true)
        } catch(e:Throwable){
            // Reopen admission before clients receive the old endpoints again. Their hello
            // and listener registration may run immediately on a different Binder thread.
            val result=rejectReload(e.message ?: "重载交接未完成")
            if(systemContext!=null){ServiceDiscovery.publish(ServiceDiscovery.RUNTIME,runtime);storeEndpoint?.let{ServiceDiscovery.publish(ServiceDiscovery.STORE,it)};requestManagerRegistration()}
            else mainHandler.post{connectPeer()}
            return result
        }
        reloadState="RETIRING"
        return try {
            closeOwnedResources()
            // Hooks remain inert until the new generation replaces them atomically.
            methodOwners=emptyMap();plans=emptyMap();mutations.values.forEach{it.close()};mutations.clear();resolved.clear();observedClasses.clear();loadingNotifications.clear()
            HukoriNativeMethodLibrary.releasePreparation()
            true
        }catch(e:Throwable){reloadState="RESTART_REQUIRED";reloadReason="清理未完成，需正常重新启动目标进程：${e.message.orEmpty()}";logReloadRefusal(reloadReason);report(e);false}
    }
    private fun closeOwnedResources() {
        variableTriggerSubscription?.close();variableTriggerSubscription=null
        engine?.recheckVariableTriggers()
        var failure:Throwable?=null
        fun attempt(action:()->Unit){try{action()}catch(e:Throwable){if(failure==null)failure=e else if(failure!==e)failure!!.addSuppressed(e)}}
        attempt { if(managerRegistrationDelegate.isInitialized()) {
            managerRegistration.close();check(managerRegistration.awaitClosed(2000)) { "manager_registration_busy" }
        } }
        attempt { networkBridge?.let { it.close();check(it.awaitClosed(2000)) { "network_bridge_busy" } };networkBridge=null }
        attempt { networkHost?.let { it.close();check(it.awaitClosed(2000)) { "network_host_busy" } };networkHost=null }
        attempt { notificationRuntime?.let { it.close();check(it.awaitClosed(2000)) { "notification_worker_busy" } };notificationRuntime=null }
        attempt { notificationBridge?.close();notificationBridge=null }
        attempt { notificationHost?.close();notificationHost=null }
        attempt { panelHost?.let { it.close();check(it.awaitClosed(2000)) { "panel_host_busy" } };panelHost=null }
        attempt { systemBarHost?.let { it.close();check(it.awaitClosed(2000)) { "system_bar_host_busy" } };systemBarHost=null }
        attempt { screenTools?.let { it.close();check(it.awaitClosed(2000)) { "screen_tools_busy" } };screenTools=null }
        attempt { screenshotBridge?.let { it.close();check(it.awaitClosed(2000)) { "screenshot_bridge_busy" } };screenshotBridge=null }
        attempt { screenshotHost?.let { it.close();check(it.awaitClosed(2000)) { "screenshot_host_busy" } };screenshotHost=null }
        attempt { gestureRuntime?.let { it.close();check(it.awaitClosed(2000)) { "gesture_runtime_busy" } };gestureRuntime=null }
        attempt { inputPicker?.let { it.close();check(it.awaitClosed(2000)) { "input_picker_worker_busy" } };inputPicker=null }
        attempt { clipboardSheet?.let { it.close(); check(it.awaitClosed(2000)) { "clipboard_panel_busy" } }; clipboardSheet = null; clipboardPanel = null }
        attempt { dialogs?.let { it.close();check(it.awaitClosed(2000)) { "dialog_worker_busy" } };dialogs=null }
        attempt { dialogHost?.let { it.close();check(it.isIdle()) { "dialog_windows_busy" } };dialogHost=null }
        attempt {
            check(clipboardSheet==null && inputPicker==null && dialogHost==null && screenshotBridge==null && screenTools==null && gestureRuntime==null) { "runtime_windows_busy" }
            val ui=runtimeUi
            if(ui!=null) {
                val finished=java.util.concurrent.CompletableFuture<Unit>()
                check(ui.handler.post { try { windowAccess?.close();finished.complete(Unit) } catch(t:Throwable) { finished.completeExceptionally(t) } })
                finished.get(2000,TimeUnit.MILLISECONDS);windowAccess=null
                ui.close();check(ui.awaitClosed(2000)) { "runtime_ui_thread_busy" };runtimeUi=null
            }
        }
        attempt { mainHandler.removeCallbacksAndMessages(null) }
        attempt { keySources?.close();keySources=null }
        attempt { if(keyQueueDelegate.isInitialized()){keyQueue.close();check(keyQueue.awaitClosed(2000)){"key_event_worker_busy"}} }
        attempt { timeSources?.close();timeSources=null }
        attempt { screenSources?.close();screenSources=null }
        attempt { touchIdleSources?.close();touchIdleSources=null }
        attempt { synchronized(applicationScreenLock) { applicationScreen.also { applicationScreen=null } }?.let(::retireApplicationScreen) }
        retiringApplicationScreens.toList().forEach { capture -> attempt {
            capture.close();check(capture.awaitInputClosed(2000)) { "application_input_worker_busy" };retiringApplicationScreens.remove(capture)
        } }
        attempt { check(screenTools==null) { "screen_tools_input_still_owned" };inputRuntime?.let { it.close();check(it.awaitClosed(2000)) { "input_runtime_worker_busy" } };inputRuntime=null }
        attempt { screenSubscriptions?.close();screenSubscriptions=null }
        attempt { check(screenTools==null) { "screen_tools_content_still_owned" };screenContent?.close();screenContent=null }
        attempt { if(screenEnhancementsDelegate.isInitialized()){screenEnhancements.close();check(screenEnhancements.awaitInputClosed(2000)) { "input_peer_worker_busy" }} }
        attempt { wallpaperService?.let { it.close();check(it.awaitClosed(2000)) { "wallpaper_service_busy" } };wallpaperService=null }
        attempt { waitEvents?.close();waitEvents=null;waitStates.invalidate() }
        attempt { waitConditions?.let { it.close();check(it.awaitClosed(2000)) { "wait_condition_sources_busy" } };waitConditions=null }
        attempt { waitClock?.close();waitClock=null }
        attempt { connectivityServices?.close();connectivityServices=null }
        attempt { deviceServices?.close();deviceServices=null }
        attempt { screenshotSources?.close();screenshotSources=null;nativePeerOwners=emptyMap();screenshotPeerOwners=emptyMap();screenshotHostContexts=null }
        attempt { fileSources?.close();fileSources=null }
        attempt { fileMediaSources?.close();fileMediaSources=null;fileMediaPeerOwners=emptyMap() }
        attempt { callSources?.close();callSources=null }
        attempt { smsSources?.close();smsSources=null;smsPeerOwners=emptyMap() }
        attempt {
            synchronized(contextMenuLock) { contextMenuHooks.also { contextMenuHooks=null } }?.let(retiringContextMenus::add)
            retiringContextMenus.toList().forEach { retireContextMenus(it) }
            check(retiringContextMenus.isEmpty()) { "context_menu_retirement_pending" }
        }
        attempt { pinShortcutSource?.close();pinShortcutSource=null }
        attempt { capabilityCaptures?.let{it.close();check(it.awaitClosed(2000)){"capture_callbacks_busy"}};capabilityCaptures=null }
        attempt { shortcutService=null }
        attempt { nfcSource?.close();nfcSource=null }
        attempt { nfcReadiness?.close();nfcReadiness=null }
        attempt { nfcAttach?.close();nfcAttach=null }
        attempt { phoneReadiness?.close();phoneReadiness=null }
        attempt { phoneAttach?.close();phoneAttach=null }
        attempt { if(smsQueueDelegate.isInitialized()){smsQueue.close();check(smsQueue.awaitClosed(2000)){"sms_delivery_worker_busy"}} }
        attempt { if(externalQueueDelegate.isInitialized()){externalQueue.close();check(externalQueue.awaitClosed(2000)){"external_worker_busy"}} }
        attempt { systemSources?.close();systemSources=null }
        attempt { if(nativeQueueDelegate.isInitialized()){nativeQueue.close();check(nativeQueue.awaitClosed(2000)){"native_event_worker_busy"}} }
        systemContext?.let{ctx->receivers.toList().forEach{receiver->attempt{ctx.unregisterReceiver(receiver);receivers.remove(receiver)}}}
        attempt { shellDeath?.let{shellProxy?.asBinder()?.unlinkToDeath(it,0)};shellDeath=null;shellProxy=null }
        attempt { injectedDeath?.let{injectedShell?.asBinder()?.unlinkToDeath(it,0)};injectedDeath=null;injectedShell=null }
        attempt { executionListeners.kill();lifecycleListeners.kill() }
        attempt { if(eventQueueDelegate.isInitialized()){eventQueue.close();check(eventQueue.awaitClosed(2000)){"event_worker_busy"}} }
        attempt { engine?.let{it.close();check(it.awaitClosed(2000)){"engine_worker_busy"}} }
        attempt { controlServices?.let{it.close();check(it.awaitClosed(2000)){"system_controls_cleanup_busy"}};controlServices=null }
        attempt {
            check(systemSources == null) { "clipboard_sources_still_owned" }
            check(clipboardSheet == null) { "clipboard_panel_still_owned" }
            check(controlServices == null) { "clipboard_controls_still_owned" }
            clipboardHistory?.let { it.close();check(it.awaitClosed(2000)) { "clipboard_history_busy" } };clipboardHistory=null
        }
        attempt { runtimeHost?.let{it.close();check(it.awaitClosed(2000)){"script_dispatcher_busy"}} }
        attempt { directorySessions?.close(); directorySessions = null }
        attempt { data?.close();data=null }
        attempt { if(systemUiShellDelegate.isInitialized()){systemUiShell.close();check(systemUiShell.awaitClosed(2000)){"shell_worker_busy"}} }
        attempt { if(peerHubDelegate.isInitialized()){peerHub.close();check(peerHub.awaitClosed(2000)){"peer_worker_busy"}} }
        attempt { systemVariables?.close();systemVariables=null }
        attempt { storeEndpoint?.let{it.close();check(it.awaitClosed(2000)){"store_worker_busy"}} }
        executors.forEach{executor->attempt{executor.shutdownNow()}}
        executors.forEach{executor->attempt{check(executor.awaitTermination(2,TimeUnit.SECONDS)){"module_worker_busy"}}}
        attempt { RemoteVariablesApi.closeTransport() }
        attempt { if(usersDelegate.isInitialized())users.close() }
        failure?.let{throw it}
        HukoriFileWorkers.releasePrepared()
    }
    override fun onHotReloaded(param:HotReloadedParam) {
        generationGate.pause()
        // onSystemServerStarting is not replayed on reload. Keep HookSpec process routing
        // identical to a cold system-server start even when the framework reports an alias.
        process=if(param.isSystemServer) "system_server" else param.processName
        replacement.inherit(param.oldHookHandles)
        try {
            val saved=param.savedInstanceState as? Array<*> ?: error("reload_state_missing")
            val state=saved.getOrNull(0) as? Bundle ?: error("reload_state_invalid")
            check(state.getInt("schema")==1){"reload_state_version"}
            state.getString("nativeDirectory")?.let { expected ->
                check(java.io.File(moduleApplicationInfo.nativeLibraryDir).canonicalPath == expected) { "native_installation_changed_during_reload" }
            }
            configureNativeLibrary(param.isSystemServer)
            pkg=state.getString("package").orEmpty();activeUser=state.getInt("user")
            loader=saved.getOrNull(1) as? ClassLoader ?: error("target_classloader_missing")
            (saved.getOrNull(3) as? Array<*>)?.filterIsInstance<Class<*>>()?.forEach{cls->observedClasses.getOrPut(cls.name){HashSet()}.add(cls)}
            if(param.isSystemServer){
                check(pkg=="android");startSystem(saved.getOrNull(2) as? Context ?: error("system_context_missing"),restoring=true,screenState=state.getBundle("screenState"))
            }else{
                check(pkg.isNotBlank())
                val savedPlan=state.getByteArray("peerPlan")
                if(savedPlan!=null){
                    // Restore local hooks without calling a backend that may be reloading at
                    // the same time. Fetch its latest revisions after reopening admission.
                    val owners=PeerReloadState.decode(savedPlan,pkg,process,activeUser)
                    check(applyHooks(owners).isEmpty()){"hook_restore_failed"}
                    planRevision=0
                }else{
                    // A 0.6.0 generation did not save a peer plan.
                    refreshPeer(synchronous=true)
                    check(remote!=null){"system_backend_unavailable_after_reload"}
                }
            }
            replacement.removeRemaining()
            reloadState="RUNNING"
            generationGate.resume()
            touchIdleSources?.resume()
            if(systemContext!=null)requestManagerRegistration()
            else mainHandler.post{if(phonePeer)preparePhoneReadiness()else if(nfcPeer)prepareNfcReadiness()else connectPeer()}
        }catch(e:Throwable){
            runCatching{replacement.cleanup()}.onFailure { if (it !== e) e.addSuppressed(it) }
            installed.entries.toList().forEach { (key, value) ->
                runCatching { value.handle.unhook();installed.remove(key) }.onFailure { if (it !== e) e.addSuppressed(it) }
            }
            loaderHooks.toList().forEach { handle ->
                runCatching { handle.unhook();loaderHooks.remove(handle) }.onFailure { if (it !== e) e.addSuppressed(it) }
            }
            val cleanup=runCatching{closeOwnedResources()}.onFailure{e.addSuppressed(it)}
            if(cleanup.isSuccess && replacement.retainedHandles==0 && installed.isEmpty() && loaderHooks.isEmpty())
                HukoriNativeMethodLibrary.releasePreparation()
            reloadState="RESTART_REQUIRED";reloadReason="恢复失败，需正常重新启动目标进程：${e.message.orEmpty()}";throw e
        }
    }
    @Volatile private var observedBootPhase = 0
    private val earlyScreenQueued = java.util.concurrent.atomic.AtomicBoolean()
    override fun onSystemServerStarting(param:SystemServerStartingParam) {
        if(apiVersion<102)return
        pkg="android";process="system_server";loader=param.classLoader
        try {
            val method=SystemSourceMethods(requireNotNull(loader)).serviceVariant("system.boot-phase/1", SystemSourceContracts.bootPhases)
            val service=method.declaringClass
            check(method.returnType == Void.TYPE && !java.lang.reflect.Modifier.isStatic(method.modifiers)) { "unsupported_boot_phase_contract" }
            val contextField=service.getDeclaredField("mContext").apply {
                check(type==Context::class.java){"unsupported_boot_context_contract"};isAccessible=true
            }
            bootstrap=hook(method).setId("hukori.bootstrap").intercept { chain ->
                val phase = chain.args.last() as Int
                observedBootPhase = maxOf(observedBootPhase, phase)
                val context = contextField.get(chain.thisObject) as Context
                if (phase >= 500 && earlyScreenQueued.compareAndSet(false, true)) enqueue {
                    // Read saved demand asynchronously. Missing the pre-app window cannot become FIRST_BOOT.
                    activeUser = Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null) as Int
                    runCatching { prepareScreenSources(context, freshBoot = true) }.onFailure(::report)
                    runCatching { restoreEarlyUnlockDemand() }.onFailure { failure ->
                        sourceProblem(ScreenTriggers.UNLOCK, "启动早期解锁需求恢复失败：${failure.message?.take(256)}")
                        report(failure)
                    }
                }
                val result = chain.proceed()
                if (phase == 1000) {
                    val bootNanos = System.nanoTime()
                    enqueue {
                        runCatching {
                            if (screenSources == null) prepareScreenSources(context, freshBoot = true)
                            screenSources?.bootReady()
                        }.onFailure(::report)
                        startSystem(context, bootNanos = bootNanos)
                    }
                }
                result
            }
        } catch(e:Throwable) { report(e) }
    }
    override fun onPackageReady(param:PackageReadyParam) {
        if(apiVersion<102 || !param.isFirstPackage || param.packageName in setOf("android","com.hewei.hukori"))return
        pkg=param.packageName;loader=param.classLoader
        // No periodic thread in inactive target processes. A bounded startup lookup registers a Binder listener.
        if(phonePeer)preparePhoneReadiness()else if(nfcPeer)prepareNfcReadiness()else mainHandler.post{connectPeer()}
    }
    private fun preparePhoneReadiness() {
        if(phoneReadiness!=null)return
        fun ready(ctx:Context) {
            if(!generationGate.accepting)return
            if(phoneReadiness==null) {
                val owner=PhonePeerReadiness(ctx,mainHandler){if(generationGate.accepting)connectPeer()}
                phoneReadiness=owner
                try { owner.start() } catch(error:Throwable) {
                    try { owner.close();phoneReadiness=null } catch(cleanup:Throwable) { if(cleanup!==error)error.addSuppressed(cleanup) }
                    throw error
                }
            }
        }
        if(phoneAttach==null) {
            val attach=android.app.Application::class.java.getDeclaredMethod("attach",Context::class.java).apply{isAccessible=true}
            phoneAttach=observeTelephony(attach,"sms:phone-context-ready",object:SystemEventSources.Observer {
                override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                    val ctx=receiver as? Context ?: return
                    if(error==null&&phonePeer)enqueue{runCatching{ready(ctx)}.onFailure{smsProblem("短信通道就绪监听失败：${it.javaClass.simpleName}")}}
                }
            })
        }
        val ctx=Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as? Context
        if(ctx!=null)enqueue{runCatching{ready(ctx)}.onFailure{smsProblem("短信通道就绪监听失败：${it.javaClass.simpleName}")}}
    }
    private fun prepareNfcReadiness() {
        if(nfcReadiness!=null)return
        fun ready(ctx:Context) {
            if(!generationGate.accepting || nfcReadiness!=null)return
            val owner=PhonePeerReadiness(ctx,mainHandler){if(generationGate.accepting)connectPeer()}
            nfcReadiness=owner
            try { owner.start();nfcAttach?.close();nfcAttach=null } catch(error:Throwable) {
                try { owner.close();nfcReadiness=null } catch(cleanup:Throwable) { error.addSuppressed(cleanup) }
                throw error
            }
        }
        if(nfcAttach==null) {
            val attach=android.app.Application::class.java.getDeclaredMethod("attach",Context::class.java).apply{isAccessible=true}
            nfcAttach=observeTelephony(attach,"nfc:context-ready",object:SystemEventSources.Observer {
                override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                    val ctx=receiver as? Context ?: return
                    if(error==null && nfcPeer)enqueue{runCatching{ready(ctx)}.onFailure{nfcProblem("NFC 就绪监听失败：${it.javaClass.simpleName}")}}
                }
            })
        }
        val ctx=Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as? Context
        if(ctx!=null)enqueue{runCatching{ready(ctx)}.onFailure{nfcProblem("NFC 就绪监听失败：${it.javaClass.simpleName}")}}
    }
    private fun connectPeer(){
        if(!generationGate.accepting)return
        refreshRequested.set(true)
        if(!connecting.compareAndSet(false,true))return
        try{peerConnector.execute {
            if(!generationGate.enter()){connecting.set(false);return@execute}
            try {runCatching{refreshPeer()}.onFailure{disconnectPeer(false);errors["peer"]=it.message.orEmpty()}}
            finally {
                generationGate.leave()
                connecting.set(false)
                if(refreshRequested.get())mainHandler.post{connectPeer()}
                else if(remote==null&&!eventReadyPeer){
                    peerAttempts=(peerAttempts+1).coerceAtMost(10)
                    val delay=if(peerAttempts<10)1000L else 30000L
                    mainHandler.postDelayed({connectPeer()},delay)
                }
            }
        }}catch(_:RejectedExecutionException){connecting.set(false)}
    }
    private fun deviceService(ctx: Context): SystemDeviceService {
        deviceServices?.let { return it }
        return SystemDeviceService(ctx,requireNotNull(loader),{activeUser},
            { method,id,hooker ->
                val handle=install(method,id,XposedInterface.Hooker { chain ->
                    if(!generationGate.enter()) chain.proceed() else try { hooker.intercept(chain) } finally { generationGate.leave() }
                })
                AutoCloseable { handle.unhook() }
            },::enqueue).also { deviceServices=it }
    }
    private fun prepareScreenSources(ctx: Context, freshBoot: Boolean) {
        if (screenSources != null) return
        val source = ScreenEventSources(ctx,requireNotNull(loader),
            {activeUser},{triggerRouter.plan},deviceService(ctx).panel,freshBoot,
            {event, rev -> queueNative(event,rev)},
            {id,message -> sourceProblem(id,message)},
            { enqueue { if (engine != null && systemContext != null) screenSources?.update() } }, generationGate)
        try { source.start(); screenSources=source }
        catch(t: Throwable) { screenSources=null; runCatching { source.close() }; errors[ScreenTriggers.STATE]="屏幕事件初始化失败：${t.message}"; throw t }
    }
    private fun restoreEarlyUnlockDemand() {
        val selected = activeUser
        val rules = users.withUser(selected) {
            val opened = users.get(selected)
            check(!opened.readOnly) { opened.problem }
            val store = opened.store
            val result = ArrayList<RuleDefinition>()
            var query = P.Query.newBuilder().setKind(2).setEnabledOnly(true).setLimit(200).build()
            do {
                val page = store.query(query)
                page.cardsList.forEach { card ->
                    val raw = store.rule(card.id)?.let(RuleCodec::decode) ?: return@forEach
                    if (!raw.enabled || raw.isCommand) return@forEach
                    val resolved = CapabilityRules.resolveForRuntime(raw) { CapabilityCatalog.definition(store, it) }
                    if (resolved.triggerInstances().any { it.enabled && it.spec.provider == ScreenTriggers.UNLOCK }) result += resolved
                }
                query = query.toBuilder().setCursor(page.nextCursor).build()
            } while (!query.cursor.isEmpty)
            result
        }
        if (selected != activeUser || rules.isEmpty()) return
        val early = TriggerRouter().apply { replace(rules, 0) }.plan
        screenSources?.restoreEarlyUnlock(early) { observedBootPhase < 550 }
    }
    private fun startSystem(ctx:Context,restoring:Boolean=false,bootNanos:Long?=null,screenState:Bundle?=null) {
        if(systemContext!=null)return
        systemContext=ctx
        activeUser=runCatching { Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null) as Int }.getOrElse { throw IllegalStateException("current_user_unavailable",it) }
        val directoryProfiles = SystemDirectoryProfiles(ctx)
        shortcutService=SystemShortcutService(ctx,requireNotNull(loader),directoryProfiles){activeUser}
        capabilityCaptures=CapabilityCaptures(control, validate = { request, owner ->
            requireNotNull(shortcutService).captureRequest(request, owner)
        }) { enqueue {
            runCatching {
                updateTemporaryNfcInterest()
                updatePinShortcutCapture()
            }.onFailure { error ->
                errors[ShortcutCapabilities.PINNED]="临时采集准备失败：${error.message?.take(256)}"
                capabilityCaptures?.let{it.complete(it.owned("PIN",activeUser),CapabilityCaptureResult("FAILED",error=errors[ShortcutCapabilities.PINNED].orEmpty()))}
            }
        } }
        val variableService=SystemVariables(users) { user,commit -> storeEndpoint?.notifyVariableCommit(user,commit) };systemVariables=variableService
        val applicationDirectory=SystemApplicationDirectory(ctx) { user, snapshot ->
            when {
                snapshot.ready -> directorySessions?.invalidate(user, snapshot.rows.publicationId)
                snapshot.failure == null -> directorySessions?.invalidate(user)
            }
            enqueue {
                if(user==activeUser || triggerRouter.acceptsApplicationUser(activeUser, user)) refreshApplicationSetTargets()
            }
        }
        directorySessions = SystemDirectorySessions(directoryProfiles, applicationDirectory, generationGate) { activeUser }
        val runtimeData=SystemRuntimeData(users,{activeUser},variableService,
            { user,commit ->
                val endpoint=storeEndpoint
                if(endpoint!=null)endpoint.notifyExternalCommit(user,commit)
                else if(user==activeUser) {
                    refreshApplicationSetSettings(user)
                    enqueue { applyChanges(commit.affectedIdsList) }
                }
            },applicationDirectory, directoryProfiles).also { data=it }
        val screenSource=SystemScreenContent(ctx,requireNotNull(loader),{activeUser},screenEnhancements,{ method,id,hooker ->
            val handle=install(method,id,XposedInterface.Hooker { chain ->
                if(!generationGate.enter())chain.proceed() else try { hooker.intercept(chain) } finally { generationGate.leave() }
            });AutoCloseable {handle.unhook()}
        });val screenEngine=ScreenContentEngine(screenSource);screenContent=screenEngine
        val ui=HukoriRuntimeUi().also { runtimeUi=it }
        val windows=SystemWindowAccess(ctx,ctx.createPackageContext("com.hewei.hukori",Context.CONTEXT_IGNORE_SECURITY),requireNotNull(loader),ui.handler).also { windowAccess=it }
        val localDialogs=com.hewei.hukori.dialog.SystemDialogHost(ctx,ui.handler,windows,{activeUser},ui::composeStarting,ui.surfaceIo).also { dialogHost=it }
        inputPicker=SystemInputPicker({activeUser},screenEngine,localDialogs,windows,ui,runtimeData::appearance)
        screenSubscriptions=ScreenContentSubscriptions(screenEngine, errors, ::queueScreenEvent)
        val host=AndroidRuntimeHost(ctx,{snapshot},{ error("whole_snapshot_mutation_disabled") },::runShell,runtimeData,{activeUser},reloadable=true,screenContent=screenEngine);runtimeHost=host
        lateinit var ownSystemEngine:RuleEngine
        val inputs=InputRuntime(SystemInputPort(ctx,requireNotNull(loader),{activeUser},screenEngine,screenSource,screenEnhancements,
            { snapshot,spec,token -> ownSystemEngine.selectInputTarget(snapshot,spec,token) })){token->host.checkScope(token.executionScope)};inputRuntime=inputs
        val gestures=GestureRuntime(inputs,SystemGesturePlatform(ctx,requireNotNull(loader),ui.handler,windows,ui::composeStarting,runtimeData::appearance),
            SystemGestureLibrary(users) { user,commit->storeEndpoint?.notifyExternalCommit(user,commit) },{activeUser}).also { gestureRuntime=it }
        val devices=deviceService(ctx)
        val history = SystemClipboardHistoryService(ctx, requireNotNull(loader), users::directory, { activeUser },
            { user, generation -> storeEndpoint?.notifyClipboard(user, generation) },
            { enqueue { if (systemContext != null) applyChanges(emptyList()) } },
            { ids, user, max, checkActive -> runtimeData.applicationSetPackages(user, ids, checkActive, max) }, ::report).also { clipboardHistory = it }
        val controls=SystemControlService(ctx,requireNotNull(loader),{ user,token->
            notificationBridge?.floatingReady(user,token) ?: throw CapabilityUnavailable("SystemUI 通知桥接尚未就绪")
        },{ method,id,hooker ->
            val handle=install(method,id,XposedInterface.Hooker { chain ->
                if(!generationGate.enter())chain.proceed() else try { hooker.intercept(chain) } finally { generationGate.leave() }
            });AutoCloseable {handle.unhook()}
        },{activeUser},NotificationHideStore(users),java.io.File("/proc/sys/kernel/random/boot_id").readText().trim(),
            devices::mainPanelOverride,{screenSources},{ ids,userId,maxPackages,checkActive -> runtimeData.applicationSetPackages(userId,ids,checkActive,maxPackages) }, runtimeData::executableRule, directoryProfiles, applicationDirectory, history, inputs, { plan, token -> requireNotNull(clipboardPanel) { "剪贴板窗口尚未就绪" }(plan, token) },
            { plan, texts, token -> ownSystemEngine.matchClipboardTexts(plan, texts, token) }).also { controlServices=it;it.restoreHiddenOnStart() }
        val clipboardHost = com.hewei.hukori.dialog.SystemClipboardSheetHost(ui.handler, windows, { activeUser }, ui::composeStarting, ::report)
        clipboardSheet = SystemClipboardSheetBridge({ activeUser }, runtimeData::appearance, history, controls,
            clipboardHost, windows, ui, requireNotNull(loader), ::report)
        clipboardPanel = { plan, token -> requireNotNull(clipboardSheet).show(plan, token) }
        val connectivity=SystemConnectivityService(ctx,requireNotNull(loader)){activeUser}.also { connectivityServices=it }
        val waiting = WaitEventSubscriptions({ activeUser }) {
            enqueue { if (systemContext != null && engine != null) try { applyChanges(emptyList(), refreshWait = true) }
                catch(t:Throwable) { waitEvents?.unavailable(CapabilityUnavailable("等待事件准备失败：${t.message}"));throw t } }
        }.also { waitEvents = it }
        val observations = SystemConditionObservations(ctx, requireNotNull(loader), { activeUser }, connectivity.sources,
            waiting, waitStates, devices.panel, { method, id, observer -> observeTelephony(method, id, observer) }).also { waitConditions = it }
        host.conditionObservations = observations
        host.waitClock = AndroidWaitClock(ctx, mainHandler).also { waitClock = it }
        val screenshotPlatform=runCatching { ScreenshotPlatformAccess(requireNotNull(loader)) }
        val screenshotActions=SystemScreenshotBridge({activeUser},{ display->screenshotPlatform.getOrThrow().token(display) },ctx,windows,ui)
        screenshotPlatform.getOrNull()?.let(screenshotActions::configurePlatform);screenshotBridge=screenshotActions
        val toolActions=SystemScreenToolBridge(ctx,requireNotNull(loader),{activeUser},windows,ui,screenEngine,inputs,
            { screenshotPlatform.getOrThrow() },{ token->host.checkScope(token.executionScope) },::report,runtimeData::appearance).also { screenTools=it }
        val networkActions=HukoriSystemNetworkBridge(ctx){activeUser}.also { networkBridge=it }
        val dialogBridge=SystemDialogBridge({activeUser},runtimeData::appearance,localDialogs,windows,ui);dialogs=dialogBridge
        if (screenSources == null) runCatching { prepareScreenSources(ctx, freshBoot=false) }.onFailure(::report)
        if (restoring) screenSources?.restore(screenState)
        val noticeBridge=SystemNotificationBridge(ctx,SystemControlAccess(requireNotNull(loader))).also { notificationBridge=it }
        val wallpaper = SystemWallpaperService(ctx, requireNotNull(loader), {activeUser}, requireNotNull(waitClock)).also { wallpaperService = it }
        host.imageAssets = wallpaper::retainImages
        val notices=NotificationRuntime(host,noticeBridge,SystemNotificationPersistence(users,wallpaper::notificationOwner),{ value,steps,reply,lease->requireNotNull(engine).runNotificationCallbacks(value,steps,reply,lease) },::report).also { notificationRuntime=it }
        ownSystemEngine=RuleEngine("system_server",ctx,host=host,configureHandlers={ handlers -> ShortcutRuntime.register(handlers,host,requireNotNull(shortcutService));WallpaperRuntime.register(handlers,host,wallpaper);HukoriNetworkRuntime.register(handlers,host,networkActions);inputs.register(handlers,host);gestures.register(handlers,host);controls.register(handlers,host,notices);connectivity.register(handlers,host);devices.register(handlers);DialogRuntime.register(handlers,host,dialogBridge);ScreenshotRuntime.register(handlers,host,screenshotActions);ScreenToolRuntime.register(handlers,host,toolActions);ScreenContentRuntime.register(handlers,screenEngine){token -> if(token.executionScope>=0)host.checkScope(token.executionScope)};ToastRuntime.register(handlers,host,AndroidToastPort(ctx,host){activeUser}) },changed={ record->
            recordsUser.putIfAbsent(record.id,activeUser);pendingHistory[record.id]=record;externalOccurrences.changed(record);notifyExecutions()
        },detailChanged={record,detail -> synchronized(pendingDetails) {
            if (pendingDetails.size >= 64) {
                pendingDetails.remove(pendingDetails.keys.first())
                errors["historyDetail"] = "详情写入积压；较早记录仅保留摘要"
            }
            pendingDetails[record.id]=detail
        } })
        engine=ownSystemEngine
        storeEndpoint=StoreEndpoint(users,::managerUser,parallel=true,gate=generationGate,variableRequest={user,q->variableService.request(user,q)},variableCommit=variableService::commit,flushVariables=variableService::flush,resetVariables=variableService::reset, clipboardRequest={ user, request ->
            controls.clipboardRequest(user, request, RunToken.forScope(user.toLong()))
        }, clipboardFile=history::open) { user,commit -> if(user==activeUser) {
            refreshApplicationSetSettings(user,commit.generation==0L || commit.id=="restore")
            enqueue { if(commit.generation==0L)deviceServices?.resetUser();applyChanges(commit.affectedIdsList,commit.generation==0L || commit.id=="restore" || plans.isEmpty()) }
        } }
        history.start(activeUser)
        val managerReady=object:BroadcastReceiver(){override fun onReceive(context:Context,intent:Intent){
            requestManagerRegistration()
        }}
        receivers.add(managerReady)
        PlatformReceiverRegistration.register(ctx,managerReady,IntentFilter(Protocol.MANAGER_READY),Protocol.CONNECT_PERMISSION,null)
        val directoryLifecycle = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                clipboardHistory?.invalidatePackages()
                triggerRouter.updateApplicationSets(ApplicationSetTargetIndex.EMPTY)
                directorySessions?.invalidate()
                // Retire old catalog receivers and release their workers outside the broadcast callback.
                enqueue {
                    try { capabilityCaptures?.revalidate(); applicationDirectory.invalidateUser(); refreshApplicationSetTargets() }
                    catch (failure: Exception) { errors["applicationDirectory"] = failure.message.orEmpty() }
                }
            }
        }
        PlatformReceiverRegistration.register(ctx, directoryLifecycle, IntentFilter().apply {
            addAction(Intent.ACTION_MANAGED_PROFILE_ADDED); addAction(Intent.ACTION_MANAGED_PROFILE_REMOVED)
            addAction(Intent.ACTION_MANAGED_PROFILE_AVAILABLE); addAction(Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE)
            addAction(Intent.ACTION_MANAGED_PROFILE_UNLOCKED); addAction(Intent.ACTION_USER_UNLOCKED)
            addAction("android.intent.action.PROFILE_ACCESSIBLE"); addAction("android.intent.action.PROFILE_INACCESSIBLE")
            addAction("android.intent.action.USER_REMOVED"); addAction("android.intent.action.USER_STOPPED")
            addAction("android.app.action.DEVICE_POLICY_MANAGER_STATE_CHANGED")
        }, null, null)
        receivers.add(directoryLifecycle)
        val userSwitched=object:BroadcastReceiver() {
            override fun onReceive(context:Context,intent:Intent) {
                val next=intent.getIntExtra("android.intent.extra.user_handle",-1)
                if(next>=0) { directorySessions?.invalidate(); keySources?.invalidateUser() }
                if(next>=0)enqueue {
                    runCatching { data?.invalidateApplicationUser() }.onFailure { errors["applicationDirectory"]="旧用户应用目录尚未释放：${it.message}" }
                    capabilityCaptures?.cancelUser(activeUser)
                    // Retire the old user's routes before publishing a different execution user.
                    synchronized(timeUserLock) {
                        plans=emptyMap();planRevision=revision.incrementAndGet()
                        variableTriggerSubscription?.close();variableTriggerSubscription=null;engine?.recheckVariableTriggers()
                        triggerRouter.replace(emptyList(),planRevision)
                        clipboardHistory?.invalidatePackages()
                        triggerRouter.updateApplicationSets(ApplicationSetTargetIndex.EMPTY)
                        // Reject snapshots from before/during the switch, preserving old-user progress.
                        timeSources?.invalidateUser(planRevision + 1)
                    }
                    waitEvents?.reset();waitStates.invalidate();waitConditions?.reset()
                    engine?.running()?.forEach { engine?.cancel(it) }
                    notificationRuntime?.reset()
                    dialogs?.reset()
                    wallpaperService?.reset()
                    screenshotBridge?.reset()
                    screenTools?.reset()
                    networkBridge?.reset()
                    connectivityServices?.reset()
                    controlServices?.reset()
                    clipboardSheet?.reset()
                    clipboardHistory?.userChanged(activeUser, next)
                    flushHistory();preparedRules.keys.forEach { engine?.forgetRule(it) };preparedRules=emptyMap();plans=emptyMap();applyHooks(emptyList())
                    gestureRuntime?.reset();inputRuntime?.cancelAll();inputPicker?.reset();screenSubscriptions?.close();screenContent?.reset()
                    runCatching { deviceServices?.switchUser { synchronized(timeUserLock) { activeUser=next } } ?: synchronized(timeUserLock) { activeUser=next } }
                        .onFailure { errors["deviceCleanup"]="旧用户显示控制尚未解除：${it.message}" }
                    runtimeUi?.handler?.post { runCatching { windowAccess?.invalidateUser(activeUser) }
                        .onFailure { errors["windowCleanup"]="旧用户窗口上下文尚未释放：${it.message}" } }
                    runCatching { keySources?.close();keySources=null }.onFailure {errors[KeyTriggers.SOURCE_ERROR]="按键来源退出失败：${it.message}"}
                    runCatching { touchIdleSources?.close();touchIdleSources=null }.onFailure { errors[TouchIdleTriggers.ID]="旧用户触摸来源退出失败：${it.message}" }
                    systemSources?.userChanged()
                    shellProxy=null;applyChanges(emptyList(),true);requestManagerRegistration()
                }
            }
        }
        receivers.add(userSwitched);ctx.registerReceiver(userSwitched,IntentFilter("android.intent.action.USER_SWITCHED"))
        bootstrap?.unhook();bootstrap=null
        if(restoring)applyChanges(emptyList(),true,strict=true)
        val storePublished=ServiceDiscovery.publish(ServiceDiscovery.STORE,storeEndpoint!!)
        ServiceDiscovery.publish(ServiceDiscovery.RUNTIME,runtime)
        if(!storePublished)errors["discovery"]="专用服务发布受限，使用 Provider 发现通道"
        requestManagerRegistration()
        control.scheduleWithFixedDelay({ owned{runCatching { flushHistory() }.onFailure { errors["history"]=it.message.orEmpty() }} },1,1,TimeUnit.SECONDS)
        maintenance.scheduleWithFixedDelay({ owned{runCatching { if(users.selection()!=null)users.backup(activeUser) }.onFailure { errors["backup"]=it.message.orEmpty() }} },60,300,TimeUnit.SECONDS)
        if(!restoring)runCatching { applyChanges(emptyList(),true) }.onFailure { errors["store"]=it.message.orEmpty() }
        if (!restoring && bootNanos != null) runCatching {
            val bootId = java.io.File("/proc/sys/kernel/random/boot_id").readText().trim()
            if (BootOccurrenceGate(java.io.File("/data/system/hukori/device/boot-events/last-boot")).claim(bootId))
                systemSources?.bootCompleted(bootId, bootNanos)
        }.onFailure { errors[DeviceTriggers.BOOT] = "开机事件无法确认：${it.message.orEmpty()}" }

    }
    private fun registerWithApp() {
        val ctx=systemContext ?: return
        val userContext=runCatching { Context::class.java.getMethod("createContextAsUser",UserHandle::class.java,Int::class.javaPrimitiveType)
            .invoke(ctx,UserHandle::class.java.getMethod("of",Int::class.javaPrimitiveType).invoke(null,activeUser),0) as Context }.getOrDefault(ctx)
        ManagerProviderRegistration.register(userContext.contentResolver,runtime,storeEndpoint)
        errors.remove("bridge")
    }
    private fun sources(context:Context?=systemContext):SystemEventSources = systemSources ?: SystemEventSources(process,requireNotNull(loader),context,{activeUser},{triggerRouter.plan},
        { method,id,observer ->
            val handle=install(method,"hukori.source.$id.${method.name}",XposedInterface.Hooker { chain ->
                if(!generationGate.enter()) chain.proceed() else try {
                    val args=chain.args.toTypedArray()
                    val state=runCatching { observer.before(chain.thisObject,args) }.getOrElse { sourceProblem(id,"采集失败：${it.javaClass.simpleName}");null }
                    var result:Any?=null;var failure:Throwable?=null
                    try { result=chain.proceed();result } catch(e:Throwable){failure=e;throw e}
                    finally { runCatching { observer.after(chain.thisObject,args,state,result,failure) }.onFailure { sourceProblem(id,"采集失败：${it.javaClass.simpleName}") } }
                } finally { generationGate.leave() }
            })
            AutoCloseable { handle.unhook() }
        },screenSources,{event, revision -> queueNative(event,revision) },
        {id,message -> sourceProblem(id,message) },waitStates, { id, provider -> id == activeUser || triggerRouter.acceptsApplicationEvent(activeUser, id, provider) }, { method, id, observer ->
            val handle = install(method, "hukori.source.$id.${method.name}",
                BroadcastHookCallback(generationGate, observer) { failure -> sourceProblem(id, "采集失败：${failure.javaClass.simpleName}") })
            AutoCloseable { handle.unhook() }
        }, generationGate, clipboardHistory).also { systemSources=it }
    private fun updateTouchIdleSource() {
        if(TouchIdleTriggers.ID !in triggerRouter.plan.providers) {
            touchIdleSources?.close(); touchIdleSources=null; errors.remove(TouchIdleTriggers.ID); return
        }
        if(touchIdleSources?.isClosed == true) { touchIdleSources?.close(); touchIdleSources=null }
        if(touchIdleSources == null) {
            val platform = SystemTouchIdlePlatform(requireNotNull(systemContext), requireNotNull(loader)) { method, capture, failure ->
                val handle = install(method,"hukori.source.touch-idle.pointer",TouchIdleHookCallback(generationGate,capture,failure))
                AutoCloseable { handle.unhook() }
            }
            val source = TouchIdleEventSource(platform,generationGate,{activeUser},
                { synchronized(timeUserLock) { activeUser to triggerRouter.plan } },
                { event, revision -> queueNative(event,revision) },
                { message -> sourceProblem(TouchIdleTriggers.ID,message) })
            touchIdleSources=source
            try { source.start() } catch(failure: Throwable) {
                try { source.close(); touchIdleSources=null } catch(cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        } else touchIdleSources?.update()
    }
    private fun nativeMarker(provider:String,rev:Long):HookOwner = if(provider==NfcTriggers.ID)
        HookOwner("builtin:nfc:discovery",rev,HookSpec(packageName=NfcTriggers.PACKAGE,processName=NfcTriggers.PACKAGE,
            className="com.android.nfc.NfcService",methodName="tagDiscovery",returnType="void"),provider)
        else if(provider == Providers.AUTHENTICATION)
        HookOwner("builtin:lockscreen-authentication",rev,HookSpec(packageName="com.android.systemui",processName="com.android.systemui",
            className="com.android.keyguard.KeyguardSecurityContainerController",
            methodName=if(authenticationCounting()) AuthenticationSpec.COUNT_SOURCE_METHOD else "lockscreenAuthentication",returnType="void"),provider)
        else HookOwner("builtin:screenshot:$rev",rev,HookSpec(packageName="com.android.systemui",processName="com.android.systemui",
            className="com.android.systemui.screenshot.TakeScreenshotService",methodName="screenshot",returnType="void"),provider)
    private fun smsMarker(host:String,rev:Long,normal:Boolean,blocked:Boolean)=HookOwner("builtin:sms:$host",rev,
        HookSpec(packageName=host,processName=host,className="com.android.internal.telephony.InboundSmsHandler",methodName="smsReception",returnType="void"),
        TelephonyTriggers.SMS,smsNormal=normal,smsBlocked=blocked)
    private fun observeTelephony(member:java.lang.reflect.Executable,id:String,observer:SystemEventSources.Observer):AutoCloseable {
        val callback=XposedInterface.Hooker{chain->
            if(!generationGate.enter())chain.proceed()else try {
                val args=chain.args.toTypedArray()
                val frame=runCatching{observer.before(chain.thisObject,args)}.getOrElse{telephonyFailure(id,it);null}
                var result:Any?=null;var failure:Throwable?=null
                try{result=chain.proceed();result}catch(t:Throwable){failure=t;throw t}
                finally{runCatching{observer.after(chain.thisObject,args,frame,result,failure)}.onFailure{telephonyFailure(id,it)}}
            }finally{generationGate.leave()}
        }
        val handle=when(member){is Method->install(member,id,callback);is java.lang.reflect.Constructor<*>->replacement.installConstructor(member,id,callback);else->error("telephony_executable")}
        return AutoCloseable{handle.unhook()}
    }
    private fun telephonyFailure(id:String,error:Throwable) {
        if(id.startsWith("shortcut:"))errors[ShortcutCapabilities.PINNED]="快捷方式采集失败：${error.javaClass.simpleName}"
        else if(id.startsWith("nfc:"))nfcProblem("NFC 采集失败：${error.javaClass.simpleName}")
        if(id.startsWith("hukori.wait.application.")) {
            val user=id.substringAfterLast('.').toLongOrNull() ?: return
            val prefix=WaitStateBus.key(user,"app:")
            waitStates.failMatching({ it.startsWith(prefix) }, CapabilityUnavailable("应用状态采集失败：${error.javaClass.simpleName}"))
        }
        else if(id.startsWith("sms:"))smsProblem("短信采集失败：${error.javaClass.simpleName}")
        else callProblem("电话采集失败：${error.javaClass.simpleName}")
    }
    private fun callProblem(message:String?) { TelephonyTriggers.calls.forEach { sourceProblem(it,message) } }
    private val smsProblemPending=java.util.concurrent.atomic.AtomicBoolean()
    private fun smsProblem(message:String?) {
        sourceProblem(TelephonyTriggers.SMS,message)
        if(systemContext==null&&smsProblemPending.compareAndSet(false,true))enqueue {
            smsProblemPending.set(false)
            if(TelephonyTriggers.SMS in nativePeerOwners) {
                reportPeerSources()
            }
        }
    }
    private fun updateCalls() {
        if(triggerRouter.plan.providers.none{it in TelephonyTriggers.calls}){callSources?.close();callSources=null;callProblem(null);return}
        if(callSources?.ready()==false){callSources?.close();callSources=null}
        val old=callSources
        val source=old ?: CallEventSources(requireNotNull(systemContext),requireNotNull(loader),::observeTelephony,
            {work->enqueue{runCatching(work).onFailure{callProblem("电话来源不可用：${it.message?.take(256)}")}}},
            {event,rev->queueNative(event,rev);Unit},::callProblem).also{callSources=it}
        try {
            source.update(activeUser,triggerRouter.plan)
            source.start()
        } catch(error:Throwable) {
            try { source.close();callSources=null } catch(cleanup:Throwable){if(cleanup!==error)error.addSuppressed(cleanup)}
            throw error
        }
    }
    private fun updatePinShortcutCapture() {
        if(capabilityCaptures?.has("PIN",activeUser)!=true) {pinShortcutSource?.close();pinShortcutSource=null;errors.remove(ShortcutCapabilities.PINNED);return}
        if(pinShortcutSource?.ready()==false){pinShortcutSource?.close();pinShortcutSource=null}
        if(pinShortcutSource!=null)return
        val source=PinShortcutSource(requireNotNull(loader),requireNotNull(capabilityCaptures),requireNotNull(shortcutService),{activeUser},::observeTelephony)
        pinShortcutSource=source
        try{source.start();errors.remove(ShortcutCapabilities.PINNED)}catch(error:Throwable){try{source.close();pinShortcutSource=null}catch(cleanup:Throwable){error.addSuppressed(cleanup)};throw error}
    }
    private val nfcProblemPending=java.util.concurrent.atomic.AtomicBoolean()
    private fun nfcProblem(message:String?) {
        if(message==null)errors.remove(NfcTriggers.ID)else errors[NfcTriggers.ID]=message.take(512)
        if(systemContext==null && nfcProblemPending.compareAndSet(false,true))enqueue {
            nfcProblemPending.set(false)
            if(NfcTriggers.ID in nativePeerOwners) {
                reportPeerSources()
            }
        }
    }
    private fun updateNfcSource() {
        val owner=nativePeerOwners[NfcTriggers.ID]
        if(owner==null) { nfcSource?.close();nfcSource=null;nfcProblem(null);return }
        check(nfcPeer && backendProtocol>=NfcNativeEvents.MIN_RUNTIME_VERSION){"NFC 需要新版 NFC 进程与系统后端"}
        if(nfcSource?.ready()==false){nfcSource?.close();nfcSource=null}
        nfcSource?.let { it.update(activeUser,owner.revision);return }
        val ctx=Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as Context
        val source=NfcEventSource(ctx,requireNotNull(loader),::observeTelephony,
            {event,rev->if(!nativeQueue.offer(NativeItem(event,rev)))nfcProblem("NFC 交付队列已满")},::nfcProblem)
        nfcSource=source
        try { source.update(activeUser,owner.revision);source.start() }
        catch(error:Throwable) { try { source.close();nfcSource=null } catch(cleanup:Throwable){error.addSuppressed(cleanup)};throw error }
    }
    private fun updateSmsSource() {
        val owner=nativePeerOwners[TelephonyTriggers.SMS]
        if(owner==null){smsSources?.close();smsSources=null;smsProblem(null);return}
        check(phonePeer && backendProtocol>=TelephonyTriggers.MIN_RUNTIME_VERSION){"短信需要新版电话进程与系统后端"}
        if(smsSources?.ready()==false){smsSources?.close();smsSources=null}
        val old=smsSources
        val source=old ?: run {
            val ctx=Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as Context
            SmsEventSources(ctx,requireNotNull(loader),::observeTelephony,::queueSms,::smsProblem).also{smsSources=it}
        }
        try {
            source.update(activeUser,owner.revision,owner.smsNormal,owner.smsBlocked)
            source.start()
        } catch(error:Throwable) {
            try { source.close();smsSources=null } catch(cleanup:Throwable){if(cleanup!==error)error.addSuppressed(cleanup)}
            throw error
        }
    }
    private val screenshotProblemPending=java.util.concurrent.atomic.AtomicBoolean()
    private fun reportMenuFailure(channel:IHukoriHookPeer,plan:ContextMenuPeerPlan,message:String) {
        if(backendProtocol<ControlCapabilities.MIN_RUNTIME_VERSION)return
        val catalogRevision=plan.revision
        val user=plan.userId
        synchronized(contextMenuLock) {
            if(peerChannel!==channel || !generationGate.accepting)return
            val previous=reportedMenuFailure
            if(previous?.channel===channel && previous.revision>=catalogRevision)return
            reportedMenuFailure=MenuFailureIdentity(channel,catalogRevision)
        }
        // At most one report per connection/catalog; no Binder I/O or growing failure queue
        // on a repeatedly failing ActionMode callback, and no captured menu credentials.
        enqueue {
            if(peerChannel===channel)channel.reportContextMenuFailure(catalogRevision,user,message.take(512))
        }
    }
    private fun authenticationCounting() = triggerRouter.plan.byKey[Providers.AUTHENTICATION].orEmpty().any {
        it.trigger.spec.authentication.failureThreshold != null && "FAILURE" in it.trigger.spec.authentication.results
    }
    private fun refreshAuthenticationObservation() {
        if (!authenticationCounting()) { errors.remove("authenticationCounting"); triggerRouter.authenticationObservation(true); return }
        val marker = nativePeerOwners[Providers.AUTHENTICATION]
        val ready = marker?.let { peerHub.sourceReadiness(setOf(it.id)) }
        val countError = ready?.errors?.values?.firstOrNull()
        if (countError == null) errors.remove("authenticationCounting") else errors["authenticationCounting"] = countError
        triggerRouter.authenticationObservation(ready != null && ready.pending.isEmpty() && ready.errors.isEmpty() &&
            errors[Providers.AUTHENTICATION] == null && errors[ScreenTriggers.UNLOCK] == null)
    }
    private val sourceProblemPending=java.util.concurrent.atomic.AtomicBoolean()
    private fun sourceProblem(id:String,message:String?) {
        if(message==null) {
            errors.remove(id)
            if (systemContext != null && (id == Providers.AUTHENTICATION || id == ScreenTriggers.UNLOCK)) refreshAuthenticationObservation()
            return
        }
        if (id == Providers.AUTHENTICATION || id == ScreenTriggers.UNLOCK) triggerRouter.authenticationObservationGap()
        val bounded=message.take(512)
        val changed=errors.put(id,bounded)!=bounded
        waitEvents?.problem(id,bounded)
        if(systemContext==null && changed && sourceProblemPending.compareAndSet(false,true))enqueue {
            sourceProblemPending.set(false);reportPeerSources()
        }
    }
    private fun peerSourceReports():List<Pair<HookOwner,String>> =
        (nativePeerOwners.values + activeOwners).map { owner ->
            owner to errors[owner.provider.ifEmpty{owner.id}].orEmpty()
        }.distinctBy{it.first.id}
    private fun reportPeerSources() {
        val channel=peerChannel ?: return
        peerSourceReports().chunked(32).forEach { reports ->
            val ids=reports.map{it.first.id}.toTypedArray();val messages=reports.map{it.second}.toTypedArray()
            if(backendProtocol>=ControlCapabilities.MIN_RUNTIME_VERSION)
                channel.reportSources(planRevision,activeUser,ids,reports.map{it.first.revision}.toLongArray(),messages)
            else channel.reportErrors(ids,messages)
        }
    }
    private fun prepareWaitEvents() {
        val waiting=waitEvents ?: return
        val requirements=waiting.rules().associate { rule -> rule.id to buildList<Set<String>> {
            rule.triggerInstances().forEach { trigger -> when(trigger.spec.provider) {
                Providers.HOOK -> trigger.spec.hook?.let { spec -> if(spec.packageName!=pkg || spec.processName!=process)add(setOf("${rule.id}:${trigger.id}")) }
                Providers.AUTHENTICATION -> if(trigger.spec.authentication.failureThreshold != null || trigger.spec.authentication.methods.any { it in setOf("PASSWORD","PIN","PATTERN") })
                    add(nativePeerOwners[Providers.AUTHENTICATION]?.let { setOf(it.id) }.orEmpty())
                ScreenshotTriggers.ID -> if(screenshotPeerOwners.isEmpty())add(emptySet()) else screenshotPeerOwners.values.forEach { add(setOf(it.id)) }
                NfcTriggers.ID -> add(nativePeerOwners[NfcTriggers.ID]?.let { setOf(it.id) }.orEmpty())
                TelephonyTriggers.SMS -> add(smsPeerOwners.values.map { it.id }.toSet())
                in FileMediaTriggers.peers -> add(fileMediaPeerOwners[trigger.spec.provider]?.let { setOf(it.id) }.orEmpty())
            } }
        } }
        val state=peerHub.sourceReadiness(requirements.values.flatten().flatten().toSet())
        val problems=HashMap(errors);val pending=LinkedHashSet<String>()
        requirements.forEach { (rule,groups) -> groups.forEach { alternatives ->
            if(alternatives.isEmpty())problems[rule]="等待事件缺少已准备的来源"
            else if(alternatives.none { it !in state.pending && it !in state.errors }) {
                val error=alternatives.firstNotNullOfOrNull { state.errors[it] }
                if(error!=null)problems[rule]=error else pending+=rule
            }
        } }
        waiting.rules().filter { rule -> rule.triggerInstances().any { it.spec.provider in FileMediaTriggers.files } }.forEach { rule ->
            if(fileSources?.ready(activeUser,triggerRouter.plan)!=true)pending+=rule.id
        }
        waiting.prepared(problems,pending)
    }
    private fun screenshotProblem(message:String?) {
        if(message==null) { errors.remove(ScreenshotTriggers.ID);return }
        val bounded=message.take(512)
        waitEvents?.problem(ScreenshotTriggers.ID,bounded)
        if(errors.put(ScreenshotTriggers.ID,bounded)==bounded || !screenshotProblemPending.compareAndSet(false,true))return
        // Event-driven, coalesced reporting. Never perform Binder I/O from a screenshot callback.
        enqueue {
            screenshotProblemPending.set(false)
            if(ScreenshotTriggers.ID in nativePeerOwners) {
                reportPeerSources()
            }
        }
    }
    private fun fileMediaProblem(provider:String,message:String?) {
        sourceProblem(provider,message)
        if(systemContext!=null)enqueue { prepareWaitEvents() }
    }
    private fun updateFileSources() {
        if(triggerRouter.plan.providers.none { it in FileMediaTriggers.files }){fileSources?.update(activeUser,triggerRouter.plan);FileMediaTriggers.files.forEach{errors.remove(it)};return}
        val source=fileSources ?: FileEventSources({snapshot.runtime.customSu},
            {event,rev->queueNative(event,rev);Unit},::fileMediaProblem).also { fileSources=it }
        source.update(activeUser,triggerRouter.plan)
    }
    private fun updateFileMediaSources() {
        val providers=nativePeerOwners.keys.intersect(FileMediaTriggers.peers)
        if(providers.isEmpty()){fileMediaSources?.close();fileMediaSources=null;return}
        if(backendProtocol<FileMediaTriggers.MIN_RUNTIME_VERSION){providers.forEach{fileMediaProblem(it,"需要加载新版系统后端")};return}
        val source=fileMediaSources ?: run {
            val ctx=Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as Context
            FileMediaPeerSources(ctx,requireNotNull(loader),{member,id,observer->
                val callback=XposedInterface.Hooker { chain ->
                    if(!generationGate.enter())chain.proceed()else try {
                        val args=chain.args.toTypedArray()
                        val state=runCatching{observer.before(chain.thisObject,args)}.getOrElse{t->nativePeerOwners.keys.intersect(FileMediaTriggers.peers).forEach{fileMediaProblem(it,"事件快照失败：${t.javaClass.simpleName}")};null}
                        var result:Any?=null;var failure:Throwable?=null
                        try { result=chain.proceed();result }catch(t:Throwable){failure=t;throw t}
                        finally {runCatching{observer.after(chain.thisObject,args,state,result,failure)}.onFailure{t->nativePeerOwners.keys.intersect(FileMediaTriggers.peers).forEach{fileMediaProblem(it,"事件提交判断失败：${t.javaClass.simpleName}")}}}
                    }finally{generationGate.leave()}
                }
                val handle=when(member){is Method->install(member,id,callback);is java.lang.reflect.Constructor<*>->replacement.installConstructor(member,id,callback);else->error("unknown_executable")}
                AutoCloseable{handle.unhook()}
            },{event,rev->queueNative(event,rev);Unit},::fileMediaProblem).also{fileMediaSources=it}
        }
        source.update(providers,activeUser,planRevision)
    }
    private fun updateScreenshotSource(enabled:Boolean) {
        if(!enabled) { screenshotSources?.close();screenshotSources=null;errors.remove(ScreenshotTriggers.ID);return }
        val owner=requireNotNull(nativePeerOwners[ScreenshotTriggers.ID])
        check(owner.spec.packageName==pkg && ScreenshotNativeEvents.accepts(process,setOf(pkg),owner.spec.processName) && backendProtocol>=ScreenshotTriggers.MIN_RUNTIME_VERSION) { "截图需要新版 SystemUI 和系统后端" }
        val source=screenshotSources ?: run {
            val ctx=Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as Context
            val factory = if(screenshotVendorPeer) ::VendorScreenshotEventSources else ::ScreenshotEventSources
            factory(ctx,requireNotNull(loader),{member,id,observer ->
                val callback=XposedInterface.Hooker { chain ->
                    if(!generationGate.enter())chain.proceed()else try {
                        val args=chain.args.toTypedArray()
                        val state=runCatching{observer.before(chain.thisObject,args)}.getOrElse{screenshotProblem("截图采集失败：${it.javaClass.simpleName}");null}
                        var result:Any?=null;var failure:Throwable?=null
                        try {result=chain.proceed();result} catch(t:Throwable){failure=t;throw t}
                        finally {runCatching{observer.after(chain.thisObject,args,state,result,failure)}.onFailure{screenshotProblem("截图采集失败：${it.javaClass.simpleName}")}}
                    } finally {generationGate.leave()}
                }
                val handle=when(member){is Method -> install(member,id,callback);is java.lang.reflect.Constructor<*> -> replacement.installConstructor(member,id,callback);else -> error("unknown_executable")}
                AutoCloseable{handle.unhook()}
            },{delay,work->val future=control.schedule({owned{work()}},delay,TimeUnit.MILLISECONDS);AutoCloseable{future.cancel(false)}},
                {event,rev->queueNative(event,rev);Unit},
                ::screenshotProblem).also{screenshotSources=it}
        }
        source.update(ScreenshotRequirements(owner.screenshotRequested,owner.screenshotSaved),activeUser,planRevision)
    }
    private fun refreshApplicationSetSettings(user:Int,reset:Boolean=false) {
        val runtime=data ?: return
        runCatching { runtime.applicationSetTargetSettings(user) }
            .onSuccess { (generation,settings) -> synchronized(timeUserLock) {
                if(user==activeUser) {
                    if(reset)triggerRouter.updateApplicationSets(ApplicationSetTargetIndex.EMPTY)
                    triggerRouter.updateApplicationSetSettings(user,settings,generation)
                }
            } }
            .onFailure { failure -> synchronized(timeUserLock) {
                if(user==activeUser) {
                    clipboardHistory?.invalidatePackages()
                    triggerRouter.updateApplicationSets(ApplicationSetTargetIndex.EMPTY)
                    errors["applicationSets"]="应用集提交后筛选准备失败：${failure.message}"
                }
            } }
    }
    private fun refreshApplicationSetTargets() {
        val runtime=data ?: return
        val epoch=triggerRouter.applicationSetPreparationEpoch()
        val user=activeUser
        val (generation,settings)=runCatching { runtime.applicationSetTargetSettings(user) }.getOrElse { failure ->
            synchronized(timeUserLock) {
                if(user==activeUser && epoch==triggerRouter.applicationSetPreparationEpoch()) {
                    clipboardHistory?.invalidatePackages()
                    triggerRouter.updateApplicationSets(ApplicationSetTargetIndex.EMPTY)
                    errors["applicationSets"]="应用集筛选准备失败：${failure.message}"
                }
            }
            return
        }
        synchronized(timeUserLock) {
            if(user!=activeUser || epoch!=triggerRouter.applicationSetPreparationEpoch()) return
            // Custom sets are independent of directory readiness, including initial load and user switches.
            triggerRouter.updateApplicationSetSettings(user,settings,generation)
        }
        val required=ApplicationSetTargetIndex.requiredSets(preparedRules.values)
        runCatching { runtime.prepareApplicationSetIndex(user,required,settings,generation) }
            .onSuccess { index ->
                synchronized(timeUserLock) {
                    if(user==activeUser && epoch==triggerRouter.applicationSetPreparationEpoch()) {
                        triggerRouter.updateApplicationSets(index,epoch)
                        errors.remove("applicationSets")
                    }
                }
            }
            .onFailure { failure ->
                synchronized(timeUserLock) {
                    if(user==activeUser && epoch==triggerRouter.applicationSetPreparationEpoch()) {
                        triggerRouter.invalidateApplicationSetDirectory(user)
                        errors["applicationSets"]="应用目录准备失败：${failure.message}"
                    }
                }
            }
    }

    private fun applyChanges(ids:List<String>,reload:Boolean=false,strict:Boolean=false,refreshWait:Boolean=false) {
        val store=users.get(activeUser)
        if(store.readOnly) {errors["store"]=store.problem;check(!strict){"store_restore_failed: ${store.problem}"};return}
        snapshot=data!!.configuration()
        notificationRuntime?.rulesChanged(ids)
        controlServices?.rulesChanged(ids, reload)
        if(ids.isEmpty()&&!reload&&!refreshWait) { refreshApplicationSetTargets();publishContextMenus();return }
        val wanted=if(reload) {
            val list=ArrayList<String>();var q=P.Query.newBuilder().setKind(2).setEnabledOnly(true).setLimit(200).build()
            do {val page=store.store.query(q);list+=page.cardsList.map {it.id};q=q.toBuilder().setCursor(page.nextCursor).build()}while(!q.cursor.isEmpty)
            (list+preparedRules.keys).distinct()
        }else ids
        val previous=preparedRules
        val next=previous.toMutableMap()
        wanted.forEach { id ->
            val raw=data!!.rule(id)
            if(raw==null||raw.isCommand||!raw.enabled) {
                next.remove(id)
                // Disabling changes admission only. Existing runs retain their prepared plan.
                engine?.forgetRule(id, cancelRunning = raw == null || raw.isCommand)
                errors.remove(id)
            }
            else runCatching {
                val rule=CapabilityRules.resolveForRuntime(raw){CapabilityCatalog.definition(store.store,it)}
                // Open durable parameters on the preparation worker, before any synchronous callback.
                systemVariables?.registry(activeUser)?.command(rule)
                require(rule.triggerInstances().all{it.spec.provider in Providers.triggers}){"触发来源未安装"}
                if(next[id]!=rule){engine!!.prepareRule(rule);next[id]=rule}
                errors.remove(id)
            }.onFailure {errors[id]=(it.message ?: "prepare_failed").take(512);if(strict)throw it}
        }
        fun owners(rules:Map<String,RuleDefinition>):Map<String,Pair<HookOwner,RuleDefinition>> = buildMap {
            rules.values.forEach { rule -> rule.triggerInstances().filter {it.enabled&&it.spec.provider==Providers.HOOK}.forEach { trigger ->
                val key=if(trigger.id=="legacy-hook")rule.id else "${rule.id}:${trigger.id}"
                val spec=requireNotNull(trigger.spec.hook)
                val old=plans[key]?.takeIf {it.first.spec==spec&&it.second==rule}?.first
                put(key,(old ?: HookOwner(key,revision.incrementAndGet(),spec,commandId=rule.id)) to rule)
            } }
        }
        var selected=owners(next + waitEvents?.rules().orEmpty().associateBy { it.id })
        val failed=applyHooks(selected.values.map{it.first})
        failed.mapNotNull {selected[it]?.second?.id}.distinct().forEach {id->
            val old=previous[id]
            if(old==null){next.remove(id);engine?.forgetRule(id)}else {next[id]=old;engine?.prepareRule(old)}
            errors[id]="触发器安装失败，保留此前可用计划"
        }
        if(failed.isNotEmpty()){selected=owners(next + waitEvents?.rules().orEmpty().associateBy { it.id });applyHooks(selected.values.map{it.first})}
        preparedRules=next.toMap()
        refreshApplicationSetTargets()
        synchronized(timeUserLock) {
            plans=selected;planRevision=revision.incrementAndGet()
            triggerRouter.replace(next.values + waitEvents?.rules().orEmpty(),planRevision)
        }
        updateVariableTriggerSource()
        sources().update(triggerRouter.plan.providers - VariableTriggers.ID - NfcTriggers.ID - TimeTriggers.ids - ScreenContent.WATCH - ScreenshotTriggers.ID - TelephonyTriggers.ids - KeyTriggers.ids - TouchIdleTriggers.ID - FileMediaTriggers.ids)
        runCatching { updateFileSources() }.onFailure { failure -> FileMediaTriggers.files.forEach { errors[it]="文件监听准备失败：${failure.message}".take(512) } }
        runCatching{updateTouchIdleSource()}.onFailure { errors[TouchIdleTriggers.ID]="触摸来源不可用：${it.message}" }
        runCatching{updateCalls()}.onFailure{callProblem("电话来源不可用：${it.message?.take(256)}")}
        updateKeySources()
        screenSubscriptions?.update(triggerRouter.plan)
        if(timeSources == null && triggerRouter.plan.providers.any { it in TimeTriggers.ids }) runCatching {
            timeSources = TimeEventSources(requireNotNull(systemContext),generationGate,{synchronized(timeUserLock) {activeUser to triggerRouter.plan}},{ event, stillOwned ->
                // Platform wake calls must not hold the user/plan publication lock.
                val wake = requireNotNull(systemContext).getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Hukori:time-execution").apply { setReferenceCounted(false) }
                try { wake.acquire(10_000) } catch(t:Throwable) { runCatching { if(wake.isHeld)wake.release() };throw t }
                val lease = TimeExecutionLease { runCatching { if(wake.isHeld)wake.release() } }
                var handedOff=false
                try {
                    synchronized(timeUserLock) { if(event.userId == activeUser && stillOwned()) triggerRouter.dispatch(event) { rule, matched ->
                        if (waitEvents?.deliver(rule,matched) == true) return@dispatch
                        val body=Wire.json.encodeToJsonElement(TriggerEvent.serializer(),matched)
                        engine?.let { target ->
                            target.run(rule,mapOf("__hukori_event" to CapabilityRules.plain(body),"__hukori_event_json" to body.toString()) + EventContextBindings.from(matched),lease,triggerEvent=matched)
                            handedOff=true
                        }
                    } }
                } finally {
                    if(!handedOff)lease.close()
                    lease.admissionFinished()
                }
                handedOff
            },{ message -> sourceProblem("time",message) })
        }.onFailure { errors["time"] = "时间调度初始化失败：${it.message}" }
        timeSources?.update()
        val retainedNative = nativePeerOwners.takeIf { nativePeerOwnerUser==activeUser }.orEmpty()
        val retainedScreenshots = screenshotPeerOwners.takeIf { nativePeerOwnerUser==activeUser }.orEmpty()
        val retainedFiles = fileMediaPeerOwners.takeIf { nativePeerOwnerUser==activeUser }.orEmpty()
        fileMediaPeerOwners=FileMediaTriggers.peers.intersect(triggerRouter.plan.providers).mapNotNull { provider ->
            runCatching {
                val ctx=(screenshotHostContexts ?: com.hewei.hukori.runtime.HukoriUserContext(requireNotNull(systemContext)).also { screenshotHostContexts=it }).forUser(activeUser)
                val host=FileMediaNativeHosts.select(ctx,provider)
                provider to (retainedFiles[provider]?.takeIf { it.spec.packageName==host.packageName && it.spec.processName==host.process } ?: HookOwner("builtin:file-media:$provider:$planRevision",planRevision,HookSpec(packageName=host.packageName,processName=host.process,
                    className="com.hewei.hukori.files.EventSource",methodName="event",returnType="void"),provider))
            }.onSuccess { errors.remove(provider) }.getOrElse { errors[provider]="来源选择失败：${it.message}".take(512);null }
        }.toMap()
        nativePeerOwners=(((SystemUiNativeEvents.providers - ScreenshotTriggers.ID)+NfcTriggers.ID).intersect(triggerRouter.plan.providers) +
            if(capabilityCaptures?.has("NFC",activeUser)==true)setOf(NfcTriggers.ID)else emptySet()).associateWith { provider ->
                retainedNative[provider]?.takeIf {
                    provider != Providers.AUTHENTICATION || (it.spec.methodName == AuthenticationSpec.COUNT_SOURCE_METHOD) == authenticationCounting()
                } ?: nativeMarker(provider,planRevision)
            }
        val screenshotStages=triggerRouter.plan.byKey[ScreenshotTriggers.ID].orEmpty().map { ScreenshotTriggers.stage(it.trigger.spec) }.toSet()
        screenshotPeerOwners=if(screenshotStages.isEmpty()) { errors.remove(ScreenshotTriggers.ID); emptyMap() } else runCatching {
            ScreenshotNativeHosts.select((screenshotHostContexts ?: com.hewei.hukori.runtime.HukoriUserContext(requireNotNull(systemContext)).also { screenshotHostContexts=it }).forUser(activeUser),ScreenshotRequirements("REQUESTED" in screenshotStages,"SAVED" in screenshotStages)).associate { host ->
            host.process to (retainedScreenshots[host.process]?.takeIf {
                it.screenshotRequested==host.requested && it.screenshotSaved==host.saved
            } ?: HookOwner("builtin:screenshot:${host.process}:$planRevision",planRevision,HookSpec(packageName=host.process.substringBefore(':'),processName=host.process,
                className="com.hewei.hukori.screenshot.Source",methodName="screenshot",returnType="void"),ScreenshotTriggers.ID,
                screenshotRequested=host.requested,screenshotSaved=host.saved))
            }
        }.onSuccess { errors.remove(ScreenshotTriggers.ID) }.getOrElse {
            errors[ScreenshotTriggers.ID]="截图来源准备失败：${it.message?.take(256)}"
            emptyMap()
        }
        nativePeerOwnerUser=activeUser
        synchronized(timeUserLock) {
            val smsRows=triggerRouter.plan.byKey[TelephonyTriggers.SMS].orEmpty()
            val smsScopes=smsRows.map{TelephonyTriggers.scope(it.trigger.spec)}.toSet()
            val keys=smsRows.map{it.telephonyKey}.toSet()
            val smsRevision=if(keys==smsSubscriptionKeys&&activeUser==smsSubscriptionUser)
                smsPeerOwners.values.firstOrNull()?.revision ?: planRevision else planRevision
            smsSubscriptionKeys=keys;smsSubscriptionUser=activeUser
            smsPeerOwners=if(smsScopes.isEmpty())emptyMap()else PhoneNativeEvents.hosts.associateWith{smsMarker(it,smsRevision,"NORMAL" in smsScopes,"INCLUDE_BLOCKED" in smsScopes)}
        }
        publishContextMenus()
        publishPeerPlan(planRevision)
        refreshAuthenticationObservation()
        check(!strict||failed.isEmpty()){ "hook_restore_failed: $failed" }
        errors.remove("store")
    }
    /** Only the peer projection changes. Existing rule queues and source fences stay intact. */
    private fun updateTemporaryNfcInterest() {
        val needs=NfcTriggers.ID in triggerRouter.plan.providers || capabilityCaptures?.has("NFC",activeUser)==true
        if(needs==nativePeerOwners.containsKey(NfcTriggers.ID))return
        val peerRevision=revision.incrementAndGet()
        synchronized(timeUserLock) {
            nativePeerOwners=if(needs)nativePeerOwners+(NfcTriggers.ID to nativeMarker(NfcTriggers.ID,peerRevision))
                else nativePeerOwners-NfcTriggers.ID
        }
        publishPeerPlan(peerRevision)
    }
    private fun publishPeerPlan(peerRevision:Long) {
        val published=plans.values.map{(owner,_)->HookPlanOwner(owner.id,owner.revision,owner.spec,commandId=owner.commandId)} +
            nativePeerOwners.values.map{HookPlanOwner(it.id,it.revision,it.spec,it.provider)} +
            fileMediaPeerOwners.values.map{HookPlanOwner(it.id,it.revision,it.spec,it.provider)} +
            screenshotPeerOwners.values.map{HookPlanOwner(it.id,it.revision,it.spec,it.provider,screenshotRequested=it.screenshotRequested,screenshotSaved=it.screenshotSaved)} +
            smsPeerOwners.values.map{HookPlanOwner(it.id,it.revision,it.spec,it.provider,smsNormal=it.smsNormal,smsBlocked=it.smsBlocked)}
        peerHub.publish(peerRevision,activeUser,published)
        prepareWaitEvents()
    }

    private fun updateKeySources() {
        try {
            val view=triggerRouter.plan
            val selectedUser=activeUser
            val rows=view.byKey.values.flatten().filter {it.trigger.spec.provider in KeyTriggers.ids}.map {row->
                KeyGestureMachine.Subscription(row.rule.id,row.trigger.id,row.trigger.spec.provider,KeyTriggers.parse(row.trigger.spec))
            }
            if(rows.isNotEmpty() && keySources?.canUpdate(rows)==true) {keySources!!.update(rows,view.revision);return}
            keySources?.close();keySources=null
            if(rows.isEmpty()) {errors.remove(KeyTriggers.SOURCE_ERROR);return}
            val source=KeyEventSources(requireNotNull(systemContext),requireNotNull(loader),this,{method,id,callback->replacement.installAtPriority(method,id,KeyInputContracts.HOOK_PRIORITY,callback)},selectedUser,view.revision,
                {user,rev->generationGate.accepting && activeUser==user && triggerRouter.plan.revision==rev},{user->activeUser==user},rows,
                {match,intercepted,user,rev->
                    // Admission accounts for the owned match snapshot; compiled subscriptions
                    // are shared immutable plan data. The bounded worker retires its idle thread.
                    val bytes=512L+match.strokes.size*8L+match.deviceIds.size*4L+match.triggerIds.sumOf{it.length*2L}
                    keyQueue.offer(KeyItem(match,intercepted,user,rev),bytes).also { if(!it)sourceProblem(KeyTriggers.SOURCE_ERROR,"按键事件队列已满") }
                },
                {message->sourceProblem(KeyTriggers.SOURCE_ERROR,message)})
            keySources=source
            source.start()
        } catch(pending:KeyInputDrainPending) {
            errors[KeyTriggers.SOURCE_ERROR]="按键配置正在切换，等待已按下的按键释放"
            val source=keySources
            if(source!=null && retiringKeys!==source){
                retiringKeys=source
                pending.ready.whenComplete {_,error->
                    enqueue {
                        if(retiringKeys===source)retiringKeys=null
                        if(keySources===source){
                            if(error==null)updateKeySources()
                            else errors[KeyTriggers.SOURCE_ERROR]="按键来源退出失败：${error.message}"
                        }
                    }
                }
            }
        } catch(t:Throwable) { errors[KeyTriggers.SOURCE_ERROR]="按键事件不可用：${t.message ?: t.javaClass.simpleName}" }
    }
    private fun applyHooks(owners:List<HookOwner>):Set<String> {
        activeOwners=owners
        watchedClassNames=owners.filter{it.spec.packageName==pkg&&it.spec.processName==process}.map{it.spec.className}.toSet()
        observedClasses.keys.retainAll(watchedClassNames)
        loadingNotifications.removeAll{it.name !in watchedClassNames}
        configureLoaderWatcher()
        val failed=HashSet<String>()
        val desired=HashMap<HookMethodKey,MutableList<HookOwner>>()
        owners.filter { it.spec.packageName==pkg && it.spec.processName==process }.forEach { owner ->
            val methods=LinkedHashSet<HookMethodKey>()
            val primary=runCatching{HookMethodKey.of(resolved.getOrPut(owner.spec){ExactHookResolver().resolve(owner.spec,loader!!)})}
            primary.onSuccess{methods.add(it)}
            observedClasses[owner.spec.className].orEmpty().forEach{cls->runCatching{HookMethodKey.of(ExactHookResolver().resolveClass(owner.spec,cls))}.onSuccess{methods.add(it)}}
            if(methods.isEmpty()){errors[owner.id]=primary.exceptionOrNull()?.message ?: "method_not_found";failed.add(owner.id)}
            else {methods.forEach{desired.getOrPut(it){ArrayList()}.add(owner)};errors.remove(owner.id)}
        }
        val next=methodOwners.toMutableMap()
        for((key,list) in desired) {
            val method=key.method
            val staged=ArrayList<PreparedHookMutation>()
            val prepared=try {
                val sorted=list.sortedWith(compareByDescending<HookOwner>{it.spec.priority}.thenBy{it.id})
                val methodLoader=method.declaringClass.classLoader ?: loader!!
                fun weight(owner:HookOwner)=owner.spec.expressions.sumOf{it.expressionMVEL.length.toLong()*2}*9
                var budget=mutations.values.sumOf{weight(it.owner)}
                val changed=sorted.filter{it.spec.mode==HookMode.MUTATE}.associate{owner->
                    val cached=mutations[owner.id to methodLoader]
                    val value=cached?.takeIf{it.owner==owner} ?: run{
                        budget+=weight(owner)-(cached?.let{weight(it.owner)} ?: 0)
                        check(budget<=8*1024*1024){"hook_expression_budget_exceeded"}
                        PreparedHookMutation(owner,methodLoader,::hookError,api={token ->
                            if(systemContext!=null) {
                                val h=requireNotNull(runtimeHost);val registry=requireNotNull(systemVariables).registry(activeUser)
                                val scope=registry.findCommand(owner.commandId) ?: error("指令参数尚未准备好")
                                HukoriScriptApi(token,{},variables=ScriptVariables(registry,scope,h),compatibility=ShortXBridge(h){engine!!.run(it)},
                                    applicationData=runtimeHost?.data,checkScope={
                                        if(token.executionScope>=0)(runtimeHost ?: error("运行时已结束")).checkScope(token.executionScope)
                                    })
                            }else RemoteVariablesApi(owner.commandId,owner.id,{activeUser.toLong()},protocol={peerChannel?.protocolVersion ?: 0}) { bytes -> requireNotNull(peerChannel){"系统变量服务未连接"}.variables(bytes) }
                        },user={activeUser.toLong()}).also{staged.add(it)}
                    }
                    owner.id to value
                }
                changed.forEach{(id,plan)->mutations.put(id to methodLoader,plan)?.takeIf{it!==plan}?.close()}
                MethodOwners(sorted,sorted.filter{it.spec.phase==Phase.BEFORE},sorted.filter{it.spec.phase==Phase.AFTER}.reversed(),
                    sorted.filter{it.spec.phase==Phase.BEFORE}.mapNotNull{changed[it.id]},sorted.filter{it.spec.phase==Phase.AFTER}.reversed().mapNotNull{changed[it.id]})
            }catch(e:Throwable){staged.forEach{it.close()};list.forEach{hookError(it.id,e);failed.add(it.id)};continue}
            if(installed[key]==null) try {
                installed[key]=Installed(install(method,"hukori.${System.identityHashCode(method.declaringClass.classLoader)}.${key.installationId}",observer(key)))
            } catch(e:Throwable) { list.forEach { errors[it.id]=e.message.orEmpty();failed.add(it.id) };continue }
            next[key]=prepared
        }
        (next.keys-desired.keys).forEach { next.remove(it) }
        methodOwners=next.toMap()
        (installed.keys-desired.keys).toList().forEach { key ->runCatching { installed.getValue(key).handle.unhook();installed.remove(key) }.onFailure { errors[key.toString()]="uninstall_failed" } }
        visibleHookCount=installed.size
        resolved.keys.retainAll(owners.map{it.spec}.toSet())
        val retained=next.values.flatMap{it.beforeMutations+it.afterMutations}.toSet()
        mutations.entries.removeAll{entry->if(entry.value !in retained){entry.value.close();true}else false}
        return failed
    }
    private fun configureLoaderWatcher(){
        if(pkg=="android")return
        if(watchedClassNames.isEmpty()){
            loaderHooks.toList().forEach { handle -> runCatching { handle.unhook();loaderHooks.remove(handle) }.onFailure(::report) }
            loadingNotifications.clear();return
        }
        for(method in ClassLoader::class.java.declaredMethods.filter{it.name=="loadClass"&&it.parameterTypes.firstOrNull()==String::class.java}){
            if(loaderHooks.any { it.executable == method })continue
            runCatching{install(method,"hukori.classloader.${method.parameterCount}",XposedInterface.Hooker{chain->
                if((chain.getArg(0) as? String) !in watchedClassNames||!generationGate.enter())return@Hooker chain.proceed()
                try {
                val result=chain.proceed()
                val cls=result as? Class<*>
                if(cls!=null&&cls.name in watchedClassNames&&loadingNotifications.add(cls))enqueue{
                    if(cls.name in watchedClassNames&&observedClasses.getOrPut(cls.name){HashSet()}.add(cls)) { applyHooks(activeOwners);reportPeerSources() }
                }
                result
                }finally{generationGate.leave()}
            })}.onSuccess{loaderHooks.add(it)}.onFailure(::report)
        }
    }
    private fun hookError(id:String,error:Throwable){sourceProblem(id,error.message ?: error.javaClass.simpleName)}
    private fun observer(key:HookMethodKey):XposedInterface.Hooker {
        val callback=MethodHookCallback(key.method,{methodOwners[key]},{activeUser},eventQueue,guard,{hookHelper},::hookError)
        return XposedInterface.Hooker{chain->
            if(!generationGate.enter())chain.proceed()
            else try{callback.invoke(chain.thisObject,{chain.args.toTypedArray()}){args->if(args==null)chain.proceed()else chain.proceed(args)}}finally{generationGate.leave()}
        }
    }
    private fun decode(value:String?,type:String):Any?=when(type) {
        "null"->null;"java.lang.Boolean"->value?.toBooleanStrictOrNull();"java.lang.Byte"->value?.toByteOrNull()
        "java.lang.Short"->value?.toShortOrNull();"java.lang.Integer"->value?.toIntOrNull();"java.lang.Long"->value?.toLongOrNull()
        "java.lang.Float"->value?.toFloatOrNull();"java.lang.Double"->value?.toDoubleOrNull();"java.lang.Character"->value?.singleOrNull();else->value
    }
    private fun dispatch(event:MethodEvent) = synchronized(timeUserLock) {
        if(event.user!=activeUser)return@synchronized
        if(systemContext!=null) {
            val dispatched=HashSet<String>()
            event.owners.forEach { owner ->
                val plan=plans[owner.id]?.takeIf { it.first.revision==owner.revision } ?: return@forEach
                if(!dispatched.add(plan.second.id))return@forEach
                val occurrence="${event.user}:${plan.second.id}:${event.occurrenceId}"
                if(deliveredHookEvents.put(occurrence,true)!=null)return@forEach
                if(engine?.isRuleRunning(plan.second.id)==true){dropped.incrementAndGet();return@forEach}
                val triggerIds=event.owners.filter{plans[it.id]?.let { current -> current.first.revision==it.revision && current.second.id==plan.second.id }==true}.map { if(it.id==plan.second.id)"legacy-hook" else it.id.removePrefix("${plan.second.id}:") }
                val normalized=TriggerTags.matched(plan.second,TriggerEvent(id=event.occurrenceId,provider=Providers.HOOK,userId=event.user,capturedNanos=event.capturedNanos,triggerIds=triggerIds,
                    values=mapOf("packageName" to JsonPrimitive(owner.spec.packageName),"processName" to JsonPrimitive(owner.spec.processName),"method" to JsonPrimitive(owner.spec.methodName),"phase" to JsonPrimitive(event.phase.name),
                        "args" to JsonArray(event.args.map{it?.let(::JsonPrimitive) ?: JsonNull}),"result" to (event.result?.let(::JsonPrimitive) ?: JsonNull))))
                if (waitEvents?.deliver(plan.second,normalized) == true) return@forEach
                val normalizedJson=Wire.json.encodeToJsonElement(TriggerEvent.serializer(),normalized)
                engine?.run(plan.second,mapOf("result" to decode(event.result,event.resultType),"args" to event.args.mapIndexed { i,v->decode(v,event.types[i]) },
                    "packageName" to owner.spec.packageName,"processName" to owner.spec.processName,"method" to owner.spec.methodName,"phase" to event.phase.name,"throwable" to event.failure,
                    "__hukori_event" to CapabilityRules.plain(normalizedJson),"__hukori_event_json" to normalizedJson.toString(),
                    "__hukori_context_producers" to event.owners.filter { candidate -> plans[candidate.id]?.let { it.first.revision==candidate.revision && it.second.id==plan.second.id }==true }.associate { matched ->
                        (if(matched.id==plan.second.id) "legacy-hook" else matched.id.removePrefix("${plan.second.id}:")) to event.contexts[matched.id].orEmpty()
                    }) + EventContextBindings.from(normalized) + event.contexts[owner.id].orEmpty(),triggerEvent=normalized)
            }
        } else {
            val batch=P.Events.newBuilder()
            event.owners.forEach { owner ->
                val e=P.Event.newBuilder().setRuleId(owner.id).setRevision(owner.revision).setUserId(event.user)
                    .setPackageName(pkg).setProcessName(process).setMethod(owner.spec.methodName).setPhase(event.phase.ordinal).setFailure(event.failure.orEmpty()).setOccurrenceId(event.occurrenceId).setCapturedNanos(event.capturedNanos)
                    .putAllContext(event.contexts[owner.id].orEmpty())
                event.args.forEachIndexed { i,v->e.addArgs(P.Scalar.newBuilder().setType(event.types[i]).setIsNull(v==null).setValue(v.orEmpty())) }
                e.result=P.Scalar.newBuilder().setType(event.resultType).setIsNull(event.result==null).setValue(event.result.orEmpty()).build()
                val encoded=e.build()
                if(batch.eventsCount>0 && (batch.build().serializedSize+encoded.serializedSize+8>128*1024 || batch.eventsCount>=32)) {peerChannel?.submit(batch.build().toByteArray()) ?: dropped.incrementAndGet();batch.clear()}
                if(encoded.serializedSize<=128*1024)batch.addEvents(encoded) else dropped.incrementAndGet()
            }
            if(batch.eventsCount>0)peerChannel?.submit(batch.build().toByteArray()) ?: dropped.incrementAndGet()
        }
    }
    private fun refreshPeer(synchronous:Boolean=false) {
        refreshRequested.set(false)
        if(remote?.asBinder()?.isBinderAlive!=true) {
            val binder=ServiceDiscovery.find(ServiceDiscovery.RUNTIME) ?: run {
                val ctx=Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as? Context ?: return
                ctx.contentResolver.call(Uri.parse("content://${Wire.AUTHORITY}"),Protocol.CONNECT_PEER,null,null)?.getBinder(Protocol.BINDER)
            }
            remote=IHukoriRuntime.Stub.asInterface(binder)
            peerChannel=remote?.connectHookPeer(peerLifetime)
            backendProtocol=runCatching{peerChannel?.protocolVersion ?: 0}.getOrDefault(0)
            if(backendProtocol>=5)peerChannel?.registerLifecycleListener(peerLifecycle)
            peerChannel?.registerListener(hookListener)
            if(!eventReadyPeer && !screenshotVendorPeer && backendProtocol>=ScreenContent.MIN_RUNTIME_VERSION && applicationScreen==null) runCatching {
                check(retiringApplicationScreens.size<4) { "application_input_retirement_budget" }
                val app=Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as? android.app.Application
                if(app!=null) {
                    val capture=ApplicationScreenCapture(app,requireNotNull(loader),{method,id,hooker->
                        val handle=install(method,id,XposedInterface.Hooker {chain->if(!generationGate.enter())chain.proceed()else try{hooker.intercept(chain)}finally{generationGate.leave()}});AutoCloseable{handle.unhook()}
                    }){display,window,source,text->runCatching{peerChannel?.screenChanged(display,window,source,text)}}
                    val channel=requireNotNull(peerChannel)
                    try {
                        channel.attachScreen(capture)
                        val published=synchronized(applicationScreenLock) {
                            if(peerChannel!==channel || applicationScreen!=null)false else { applicationScreen=capture;true }
                        }
                        if(!published)retireApplicationScreen(capture)
                    } catch(t:Throwable) { retireApplicationScreen(capture);throw t }
                }
            }.onFailure { errors[ScreenContent.WATCH]="应用屏幕通道不可用：${it.message}" }
            val death=IBinder.DeathRecipient{if(peerBinder==binder){disconnectPeer(false);peerAttempts=0;if(generationGate.accepting)mainHandler.post{connectPeer()}}}
            binder?.linkToDeath(death,0);peerDeath=death;peerBinder=binder
        }
        val r=remote ?: return
        if(phonePeer && backendProtocol>=Protocol.TILE_MOBILE_VERSION)runCatching {
            val endpoint=tileTelephonyHost ?: QuickSettingsTileTelephonyHost(requireNotNull(loader),generationGate).also { tileTelephonyHost=it }
            requireNotNull(peerChannel).attachTileTelephony(endpoint)
        }.onSuccess { errors.remove("tileTelephony") }
            .onFailure { errors["tileTelephony"]=it.message.orEmpty() }
        runCatching { prepareContextMenus() }.onFailure { errors[ExternalTriggers.MENU]="上下文菜单不可用：${it.message?.take(256)}" }
        if(pkg=="com.android.systemui"&&process==pkg){r.systemUiHeartbeat();r.attachInjectedShell(systemUiShell)
            if(backendProtocol>=NotificationPanels.MIN_RUNTIME_VERSION)runCatching {
                val ctx=Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as Context
                val endpoint=panelHost ?: NotificationPanelHost(ctx,requireNotNull(loader),generationGate,
                    notificationRetirementTasks(control), networkRead = {
                        val selected = remote ?: throw CapabilityUnavailable("系统磁贴网络通道尚未连接")
                        check(backendProtocol >= Protocol.TILE_NETWORK_VERSION) { "系统磁贴网络通道需要新版运行时" }
                        val read: (Int) -> Any? = { user ->
                            check(remote === selected && selected.asBinder().isBinderAlive) { "系统磁贴网络通道已变化" }
                            val network = selected.getTileDefaultNetwork(user)
                            check(remote === selected && selected.asBinder().isBinderAlive) { "系统磁贴网络通道在读取期间已变化" }
                            network
                        }
                        read
                    }, subscriptionRead = {
                        val selected = remote ?: throw CapabilityUnavailable("系统磁贴电话通道尚未连接")
                        check(backendProtocol >= Protocol.TILE_ACTIVE_SUBSCRIPTION_VERSION) { "系统磁贴订阅通道需要新版运行时" }
                        val read: (Int) -> Int = { user ->
                            check(remote === selected && selected.asBinder().isBinderAlive) { "系统磁贴电话通道已变化" }
                            val sub = selected.getTileActiveSubscription(user)
                            check(remote === selected && selected.asBinder().isBinderAlive) { "系统磁贴电话通道在读取期间已变化" }
                            sub
                        }
                        read
                    }, mobileRead = {
                        val selected = remote ?: throw CapabilityUnavailable("系统磁贴电话通道尚未连接")
                        check(backendProtocol >= Protocol.TILE_MOBILE_VERSION) { "系统磁贴电话通道需要新版运行时" }
                        val read: (Int) -> IntArray = { user ->
                            check(remote === selected && selected.asBinder().isBinderAlive) { "系统磁贴电话通道已变化" }
                            val data = selected.getTileMobileData(user)
                            check(remote === selected && selected.asBinder().isBinderAlive) { "系统磁贴电话通道在读取期间已变化" }
                            data
                        }
                        read
                    }, colorRead = {
                        val selected = remote ?: throw CapabilityUnavailable("系统磁贴颜色通道尚未连接")
                        check(backendProtocol >= Protocol.TILE_COLOR_VERSION) { "系统磁贴颜色通道需要新版运行时" }
                        val read: (Int, Boolean) -> Boolean = { user, reduced ->
                            check(remote === selected && selected.asBinder().isBinderAlive) { "系统磁贴颜色通道已变化" }
                            val active = selected.getTileColorActivated(user, reduced)
                            check(remote === selected && selected.asBinder().isBinderAlive) { "系统磁贴颜色通道在读取期间变化" }
                            active
                        }
                        read
                    }, sensorRead = {
                        val selected = remote ?: throw CapabilityUnavailable("系统磁贴隐私通道尚未连接")
                        check(backendProtocol >= Protocol.TILE_SENSOR_VERSION) { "系统磁贴隐私通道需要新版运行时" }
                        val read: (Int, Int) -> Boolean = { user, sensor ->
                            check(remote === selected && selected.asBinder().isBinderAlive) { "系统磁贴隐私通道已变化" }
                            val blocked = selected.getTileSensorBlocked(user, sensor)
                            check(remote === selected && selected.asBinder().isBinderAlive) { "系统磁贴隐私通道在读取期间已变化" }
                            blocked
                        }
                        read
                    }) { method,id,hooker ->
                    val handle=install(method,id,XposedInterface.Hooker { chain ->
                        if(!generationGate.enter())chain.proceed() else try { hooker.intercept(chain) } finally { generationGate.leave() }
                    });AutoCloseable { handle.unhook() }
                }.also { panelHost=it }
                r.attachPanelHost(endpoint)
            }.onFailure { errors["panelHost"]=it.message.orEmpty() }
            if(backendProtocol>=SystemBars.MIN_RUNTIME_VERSION)runCatching {
                val ctx=Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as Context
                val endpoint=systemBarHost ?: SystemBarUiHost(ctx,requireNotNull(loader),generationGate) { method,id,hooker ->
                    val handle=install(method,id,XposedInterface.Hooker { chain ->
                        if(!generationGate.enter())chain.proceed() else try { hooker.intercept(chain) } finally { generationGate.leave() }
                    });AutoCloseable { handle.unhook() }
                }.also { systemBarHost=it }
                r.attachSystemBarHost(endpoint)
            }.onFailure { errors["systemBarHost"]=it.message.orEmpty() }
            if(backendProtocol>=NotificationSpecs.MIN_RUNTIME_VERSION)runCatching {
                val ctx=Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as Context
                val endpoint=notificationHost ?: SystemUiNotificationHost(ctx,generationGate){remote}.also { notificationHost=it }
                r.attachNotificationHost(endpoint)
            }.onFailure { errors["notificationHost"]=it.message.orEmpty() }
            if(backendProtocol>=RuntimeWindows.MIN_RUNTIME_VERSION)runCatching {
                val ctx=Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as Context
                val endpoint=screenshotHost ?: com.hewei.hukori.screenshot.ScreenshotHost(ctx,ctx.createPackageContext("com.hewei.hukori",Context.CONTEXT_IGNORE_SECURITY),true) {
                    DialogCaller.enforceUid(Process.SYSTEM_UID)
                }.also { screenshotHost=it }
                r.attachScreenshotHost(endpoint,false)
            }.onFailure { errors["screenshotHost"]=it.message.orEmpty() }
            if(backendProtocol>=HukoriNetworkActions.MIN_RUNTIME_VERSION)runCatching {
                val ctx=Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as Context
                val applicationUid=ctx.packageManager.getApplicationInfo("com.hewei.hukori",0).uid
                val endpoint=networkHost ?: com.hewei.hukori.network.HukoriNetworkEndpoint(ctx,HukoriNetworkIdentity.SYSTEM_UI,{
                    val caller=Binder.getCallingUid()
                    check(caller==Process.SYSTEM_UID || caller==applicationUid) { "网络后端调用身份无效" }
                },{
                    runCatching { peerConnector.execute { runCatching { remote?.networkBackendChanged() } } }
                }).also { networkHost=it }
                r.attachNetworkPeer(endpoint)
            }.onFailure { errors["networkHost"]=it.javaClass.simpleName }
            if(!systemUiHeartbeatTask){systemUiHeartbeatTask=true;control.scheduleWithFixedDelay({owned{runCatching{remote?.systemUiHeartbeat()}}},15,15,TimeUnit.SECONDS)}
        }
        var key="";val owners=ArrayList<HookOwner>();var expected=0L;var nextUser=activeUser
        do {
            val page=P.HookPlan.parseFrom(requireNotNull(peerChannel).getPlan(P.Request.newBuilder().setVersion(1).setOperation("hook-plan:${Protocol.RUNTIME_VERSION}").setKey(key).setGeneration(expected).build().toByteArray()))
            if(key.isEmpty() && page.revision==planRevision && page.userId==activeUser)return
            expected=page.revision;nextUser=page.userId
            owners+=page.ownersList.map { HookOwner(it.id,it.revision,RuleCodec.hook(it.spec),it.provider,it.commandId.ifEmpty{it.id},it.smsNormal,it.smsBlocked,it.screenshotRequested,it.screenshotSaved) };key=page.next
        }while(key.isNotEmpty())
        if(owners.isNotEmpty()||methodOwners.isNotEmpty()||nativePeerOwners.isNotEmpty()){
            val apply={
            synchronized(timeUserLock) {
                nativePeerOwners=emptyMap();activeUser=nextUser;planRevision=expected
                variableTriggerSubscription?.close();variableTriggerSubscription=null;engine?.recheckVariableTriggers()
                        triggerRouter.replace(emptyList(),expected)
            }
            val failed=applyHooks(owners.filter{it.provider.isEmpty()})
            synchronized(timeUserLock) { nativePeerOwners=owners.filter{it.provider in SystemUiNativeEvents.providers || it.provider in FileMediaTriggers.peers || phonePeer&&it.provider==TelephonyTriggers.SMS || nfcPeer&&it.provider==NfcTriggers.ID}.associateBy{it.provider} }
            if(!eventReadyPeer && !screenshotVendorPeer)sources().update(nativePeerOwners.keys - ScreenshotTriggers.ID - TelephonyTriggers.SMS - NfcTriggers.ID - FileMediaTriggers.peers)
            updateFileMediaSources()
            runCatching{updateScreenshotSource(ScreenshotTriggers.ID in nativePeerOwners)}.onFailure{errors[ScreenshotTriggers.ID]="截图来源不可用：${it.message}"}
            if(nfcPeer)runCatching{updateNfcSource()}.onFailure{nfcProblem("NFC 来源不可用：${it.message?.take(256)}")}
            if(phonePeer)runCatching{updateSmsSource()}.onFailure{smsProblem("短信来源不可用：${it.message?.take(256)}")}
            val failures=peerSourceReports()
            reportPeerSources()
            if(synchronous)check(failed.isEmpty()&&failures.none{it.second.isNotEmpty()}){"hook_restore_failed: $failures"}
            Unit
            }
            if(synchronous)apply()else enqueue(apply)
        }
        else synchronized(timeUserLock) {
            capabilityCaptures?.cancelUser(activeUser);activeUser=nextUser;planRevision=expected;variableTriggerSubscription?.close();variableTriggerSubscription=null;engine?.recheckVariableTriggers()
                        triggerRouter.replace(emptyList(),expected)
        }
    }
    private fun managerUser():Int {
        val ctx=systemContext ?: error("runtime_unavailable");val uid=Binder.getCallingUid()
        require(ctx.packageManager.getPackagesForUid(uid).orEmpty().contains("com.hewei.hukori")) { "manager_uid_required" }
        val expected=com.hewei.hukori.hook.xposed.BuildConfig.MANAGER_CERT
        require(expected.isNotEmpty()) { "manager_certificate_unconfigured" }
        @Suppress("DEPRECATION") val info=ctx.packageManager.getPackageInfo("com.hewei.hukori",android.content.pm.PackageManager.GET_SIGNATURES)
        @Suppress("DEPRECATION") val certificates=info.signatures.orEmpty()
        require(certificates.any { java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString(""){b->"%02x".format(b)}==expected }) { "manager_certificate_mismatch" }
        return uid/100000
    }
    private fun managerOnly() { check(managerUser()==activeUser) { "inactive_user" } }
    private fun systemUiCaller() {
        val ctx=systemContext ?: error("runtime_unavailable")
        require(ctx.packageManager.getPackagesForUid(Binder.getCallingUid()).orEmpty().contains("com.android.systemui"))
        require(java.io.File("/proc/${Binder.getCallingPid()}/cmdline").readText().substringBefore('\u0000')=="com.android.systemui")
    }
    private fun peerCaller():HookPeerIdentity {
        val ctx=systemContext ?: error("runtime_unavailable");val uid=Binder.getCallingUid();val pid=Binder.getCallingPid()
        val packages=ctx.packageManager.getPackagesForUid(uid).orEmpty().toSet();require(packages.isNotEmpty()){"unknown_peer"}
        val name=java.io.File("/proc/$pid/cmdline").readText().substringBefore('\u0000');require(name.isNotBlank())
        val owner=java.io.File("/proc/$pid/status").useLines{lines->lines.first{it.startsWith("Uid:")}.split(Regex("\\s+")).drop(1).first().toInt()}
        require(owner==uid){"peer_uid_mismatch"}
        val user=if(name=="com.android.systemui"&&name in packages)activeUser else uid/100000
        return HookPeerIdentity(uid,pid,user,name,packages)
    }
    private fun receiveEvents(peer:HookPeerIdentity,bytes:ByteArray) {
        try {
            require(bytes.size<=TelephonyTriggers.MAX_SMS_BATCH_BYTES);val events=P.Events.parseFrom(bytes);require(events.eventsCount<=32)
            require(bytes.size<=256*1024 || events.eventsCount==1&&PhoneNativeEvents.accepts(peer.uid,peer.process,peer.packages))
            for(e in events.eventsList){
                if(!e.triggerEvent.isEmpty){
                    val phone=PhoneNativeEvents.accepts(peer.uid,peer.process,peer.packages)
                    if(phone) {
                        val marker=smsPeerOwners[peer.process] ?: continue
                        require(events.eventsCount==1)
                        val sms=PhoneSmsEvents.decode(peer,e,marker.id,marker.revision,activeUser,marker.smsNormal,marker.smsBlocked)
                        queueSms(sms,marker.revision);continue
                    }
                    if(NfcNativeEvents.accepts(peer.uid,peer.process,peer.packages)) {
                        require(e.triggerEvent.size()<=2048)
                        val event=Wire.json.decodeFromString<TriggerEvent>(e.triggerEvent.toStringUtf8())
                        val marker=nativePeerOwners[NfcTriggers.ID] ?: continue
                        require(e.userId==activeUser && event.userId==activeUser && NfcNativeEvents.valid(event))
                        require(e.ruleId==marker.id && e.revision==marker.revision && e.packageName==NfcTriggers.PACKAGE && e.processName==peer.process)
                        require(e.method==marker.spec.methodName && e.phase==marker.spec.phase.ordinal)
                        require(e.nativePlanRevision==marker.revision && e.nativePlanRevision>0) { "nfc_capture_owner_changed" }
                        if(!nativeQueue.offer(NativeItem(event,marker.revision)))nfcProblem("NFC 交付队列已满")
                        continue
                    }
                    require(e.triggerEvent.size()<=64*1024)
                    val json=e.triggerEvent.toStringUtf8()
                    DictionaryValues.checkJsonDepth(json)
                    val event=Wire.json.decodeFromString<TriggerEvent>(json)
                    val marker=(if(event.provider==ScreenshotTriggers.ID) screenshotPeerOwners[peer.process] else if(event.provider in FileMediaTriggers.peers)fileMediaPeerOwners[event.provider] else nativePeerOwners[event.provider]) ?: continue
                    val screenshotUser=event.provider==ScreenshotTriggers.ID && ScreenshotNativeEvents.usesActiveUser(peer.process,peer.packages,marker.spec.processName) || event.provider==FileMediaTriggers.SCREEN_RECORD && marker.spec.packageName=="com.android.systemui" && marker.spec.packageName in peer.packages
                    require(e.ruleId==marker.id&&e.revision==marker.revision&&(peer.user==activeUser||screenshotUser)&&marker.spec.processName==peer.process&&marker.spec.packageName in peer.packages)
                    if(event.provider==ScreenshotTriggers.ID) require(ScreenshotNativeEvents.accepts(peer.process,peer.packages,marker.spec.processName) &&
                        ScreenshotNativeEvents.allowsStage(marker.screenshotRequested,marker.screenshotSaved,(event.values["stage"] as? JsonPrimitive)?.contentOrNull))
                    else if(event.provider !in FileMediaTriggers.peers) require(peer.process=="com.android.systemui"&&peer.process in peer.packages)
                    require(event.userId==activeUser && if(event.provider in FileMediaTriggers.peers) FileMediaTriggers.validEvent(event) else SystemUiNativeEvents.validPayload(event))
                    require(e.nativePlanRevision==0L || e.nativePlanRevision in 1..planRevision)
                    queueNative(event,e.nativePlanRevision.takeIf { it>0 } ?: planRevision);continue
                }
                val owner=plans[e.ruleId]?.first ?: continue
                require(e.userId==activeUser&&owner.revision==e.revision&&e.argsCount<=16&&e.phase in 0..1)
                require(peer.user==activeUser&&e.packageName in peer.packages&&e.processName==peer.process)
                require(owner.spec.packageName==e.packageName&&owner.spec.processName==e.processName&&owner.spec.methodName==e.method&&owner.spec.phase.ordinal==e.phase)
                require(e.argsList.all{it.value.length<=2048&&it.type.length<=256}&&e.result.value.length<=2048)
                require(e.occurrenceId.length<=128)
                require(e.contextCount<=32&&e.contextMap.all{it.key.length<=128&&it.value.length<=2048})
                val capture={MethodEvent(listOf(owner),Phase.entries[e.phase],e.argsList.map{if(it.isNull)null else it.value},e.argsList.map{it.type},if(e.result.isNull)null else e.result.value,e.result.type,e.failure.takeIf{it.isNotEmpty()},e.userId,mapOf(owner.id to e.contextMap),e.capturedNanos.takeIf{it>0} ?: System.nanoTime(),e.occurrenceId.ifBlank{java.util.UUID.randomUUID().toString()} )}
                val accepted=if(owner.commandId.startsWith("hukori.wait."))eventQueue.offerOccurrence(capture)
                    else eventQueue.offer("${e.userId}:${owner.id}:${e.phase}",capture)
                if(!accepted)hookError(owner.id,CapabilityUnavailable("方法事件队列已满，事件未交付"))
            }
        }catch(_:Exception){dropped.incrementAndGet()}
    }
    private val executionNotifications by lazy {
        com.hewei.hukori.runtime.ConflatedNotification(notifications) {
            owned {
                val count = executionListeners.beginBroadcast()
                try { repeat(count) { runCatching { executionListeners.getBroadcastItem(it).onExecutionsChanged() } } }
                finally { executionListeners.finishBroadcast() }
            }
        }
    }
    private fun notifyExecutions() = executionNotifications.signal()
    private val pendingDetails = java.util.Collections.synchronizedMap(LinkedHashMap<String, ExecutionDetail>())
    private fun flushHistory() {
        if(recordsUser.size>4096){val keep=engine?.records().orEmpty().map{it.id}.toSet()+pendingHistory.keys;recordsUser.keys.removeIf{it !in keep}}
        if(pendingHistory.isEmpty() || users.selection()==null)return
        pendingHistory.entries.toTypedArray().forEach { (id, record) ->
            val user = recordsUser[id] ?: activeUser
            val detail = pendingDetails[id]
            val mutation = P.Mutation.newBuilder().addPuts(P.Entry.newBuilder().setDomain("history")
                .setKey("${SearchIndex.signed(record.startedAt.inv())}:$id").setValue(ByteString.copyFromUtf8(Wire.json.encodeToString(record))))
            if (detail != null && record.status != RunStatus.RUNNING) {
                mutation.addPuts(P.Entry.newBuilder().setDomain("execution-output").setKey(id).setValue(ByteString.copyFromUtf8(Wire.json.encodeToString(detail))))
                mutation.addPuts(P.Entry.newBuilder().setDomain("execution-output-index").setKey("${SearchIndex.signed(record.startedAt.inv())}:$id").setValue(ByteString.copyFromUtf8(id)))
            }
            users.get(user).store.commit(mutation.build())
            pendingHistory.remove(id, record)
            if (detail != null && record.status != RunStatus.RUNNING) pendingDetails.remove(id, detail)
        }
        // Keep the latest 100 detailed executions per user; history summaries remain independent.
        val store = users.get(activeUser).store
        val expired = store.entries("execution-output-index", limit = 200).drop(100)
        if (expired.isNotEmpty()) {
            val cleanup = P.Mutation.newBuilder()
            expired.forEach { index ->
                cleanup.addRemoves(index.toBuilder().clearValue())
                cleanup.addRemoves(P.Entry.newBuilder().setDomain("execution-output").setKey(index.value.toStringUtf8()))
            }
            store.commit(cleanup.build())
        }
    }

    private fun runShell(node:ScriptNode,token:RunToken):ShellResult {
        val proxy=(if(node.shellChannel==ShellChannel.INJECTED)injectedShell else shellProxy) ?: error("Shell通道未连接")
        val id=proxy.start(node.source,snapshot.runtime.customSu,node.singleShot,node.timeoutMs)
        try {
            while(true) {
                token.check();val reply=Wire.json.decodeFromString<ShellReply>(proxy.poll(id))
                if(reply.done) { when(reply.failure){RunStatus.TIMED_OUT->throw DeadlineExceeded();RunStatus.CANCELLED->throw CancellationException(reply.error);else->reply.error?.let { error(it) }};return ShellResult(reply.code,reply.out,reply.err,reply.truncated,reply.launchProcess,reply.launchUid,reply.executionDurationNs,reply.executionUid) }
                Thread.sleep(25)
            }
        }catch(e:Throwable){runCatching{proxy.cancel(id)};throw e}
    }
    private val tileDefaultNetwork by lazy {
        val context = systemContext ?: error("runtime_unavailable")
        val members = SystemBarMembers(requireNotNull(context.classLoader))
        val currentUser = members.method("android.app.ActivityManager", "getCurrentUser", "int")
        QuickSettingsDefaultNetworkAccess(members,
            requireNotNull(context.getSystemService(Context.CONNECTIVITY_SERVICE)), ::systemUiCaller,
            { expected ->
                check(expected == activeUser && currentUser.invoke(null) == expected) { "磁贴用户已切换" }
            }, Binder::getCallingUid, Binder::clearCallingIdentity, Binder::restoreCallingIdentity,
            { check(generationGate.enter()) { "runtime_reloading" }; AutoCloseable { generationGate.leave() } })
    }
    private val tileSensorPrivacy by lazy {
        val members = SystemBarMembers(requireNotNull(loader))
        val getService = members.method("android.os.ServiceManager", "getService", "android.os.IBinder", "java.lang.String")
        val user = members.method("android.app.ActivityManager", "getCurrentUser", "int")
        val source = QuickSettingsSensorPrivacyAccess(members) { getService.invoke(null, "sensor_privacy") }
        val read: (Int, Int) -> Boolean = { expected, sensor ->
            check(expected >= 0 && expected == activeUser && user.invoke(null) == expected) { "磁贴用户已切换" }
            val result = source.read(expected, sensor)
            check(expected == activeUser && user.invoke(null) == expected) { "磁贴用户在读取期间切换" }
            result
        }
        read
    }
    private val tileColorDisplay by lazy {
        val members = SystemBarMembers(requireNotNull(loader))
        val getService = members.method("android.os.ServiceManager", "getService", "android.os.IBinder", "java.lang.String")
        val user = members.method("android.app.ActivityManager", "getCurrentUser", "int")
        QuickSettingsColorDisplayAccess(members, { getService.invoke(null, "color_display") },
            { expected -> check(expected == activeUser && user.invoke(null) == expected) { "磁贴用户已切换" } },
            { check(generationGate.enter()) { "runtime_reloading" }; AutoCloseable { generationGate.leave() } })
    }
    private val tileMobileAccess by lazy {
        val user=SystemBarMembers(requireNotNull(loader)).method("android.app.ActivityManager", "getCurrentUser", "int")
        QuickSettingsMobileRuntimeAccess(::systemUiCaller,
            { expected -> check(expected==activeUser && user.invoke(null)==expected) { "磁贴用户已切换" } },
            Binder::clearCallingIdentity, Binder::restoreCallingIdentity,
            { check(generationGate.enter()) { "runtime_reloading" }; AutoCloseable { generationGate.leave() } },
            { peerHub.readTileTelephony() })
    }
    private val tileActiveSubscriptionAccess by lazy {
        val user=SystemBarMembers(requireNotNull(loader)).method("android.app.ActivityManager", "getCurrentUser", "int")
        QuickSettingsMobileRuntimeAccess(::systemUiCaller,
            { expected -> check(expected==activeUser && user.invoke(null)==expected) { "磁贴用户已切换" } },
            Binder::clearCallingIdentity, Binder::restoreCallingIdentity,
            { check(generationGate.enter()) { "runtime_reloading" }; AutoCloseable { generationGate.leave() } },
            { peerHub.readTileActiveSubscription() })
    }
    private val runtime=object:IHukoriRuntime.Stub() {
        override fun openApplicationDirectory(observer: IHukoriDirectoryObserver): IHukoriApplicationDirectory {
            val user = managerUser()
            val uid = Binder.getCallingUid()
            return generationGate.withLease { checkNotNull(directorySessions).open(uid, user, observer) }
        }

        override fun getTileActiveSubscription(userId:Int):Int = QuickSettingsTileRpc.serve {
            generationGate.withLease { tileActiveSubscriptionAccess.read(userId) }
        }

        override fun getTileMobileData(userId:Int):IntArray = QuickSettingsTileRpc.serve {
            systemUiCaller()
            generationGate.withLease { tileMobileAccess.read(userId) }
        }

        override fun getTileColorActivated(userId:Int, reduceBrightColors:Boolean):Boolean = QuickSettingsTileRpc.serve {
            systemUiCaller()
            generationGate.withLease {
                val identity = Binder.clearCallingIdentity()
                try { tileColorDisplay.read(userId, reduceBrightColors) } finally { Binder.restoreCallingIdentity(identity) }
            }
        }

        override fun getTileSensorBlocked(userId:Int, sensorId:Int):Boolean = QuickSettingsTileRpc.serve {
            systemUiCaller()
            generationGate.withLease {
                val identity = Binder.clearCallingIdentity()
                try { tileSensorPrivacy(userId, sensorId) } finally { Binder.restoreCallingIdentity(identity) }
            }
        }

        override fun getTileDefaultNetwork(userId:Int):android.net.Network? = QuickSettingsTileRpc.serve {
            // Authenticate before lazy preparation as well as within the bound reader.
            systemUiCaller()
            generationGate.withLease { tileDefaultNetwork.read(userId) as android.net.Network? }
        }

        override fun gestureControl(request:String):String {
            managerOnly();require(request.length<=4096);DictionaryValues.checkJsonDepth(request,8)
            val controller=requireNotNull(gestureRuntime) { "手势运行时尚未就绪" }
            if(request=="state")return Wire.json.encodeToString(controller.state())
            val node=Wire.json.decodeFromString<ScriptNode>(request)
            require(node.provider in setOf(GestureCapabilities.START,GestureCapabilities.STOP,GestureCapabilities.TOGGLE))
            val token=RunToken()
            val action=controller.execute(GestureCapabilities.parse(node),token,armed=true)
            try { action.future.get(30,TimeUnit.SECONDS) } catch(t:Throwable) { token.cancelled=true;throw t }
            return Wire.json.encodeToString(controller.state())
        }

        override fun attachPanelHost(host:IHukoriPanelHost) { systemUiCaller();requireNotNull(controlServices).attachPanels(host) }
        override fun detachPanelHost(host:IHukoriPanelHost) { systemUiCaller();controlServices?.detachPanels(host) }
        override fun getNotificationHideRules():String { managerOnly();return requireNotNull(controlServices).hiddenRules(activeUser) }
        override fun restoreNotificationHideRules(hideId:String,all:Boolean):String {
            managerOnly();require(hideId.length<=256);return requireNotNull(controlServices).restoreHidden(activeUser,hideId,all)
        }
        override fun attachSystemBarHost(host:IHukoriSystemBarHost) {
            systemUiCaller(); requireNotNull(controlServices).attachBars(host,Binder.getCallingUid(),Binder.getCallingPid())
        }
        override fun detachSystemBarHost(host:IHukoriSystemBarHost) { systemUiCaller(); controlServices?.detachBars(host) }
        override fun attachNotificationHost(host:IHukoriNotificationHost) {
            systemUiCaller();if(requireNotNull(notificationBridge).attach(host))notificationRuntime?.restore(NotificationPublisher.SYSTEM_UI)
        }
        override fun detachNotificationHost(host:IHukoriNotificationHost) { systemUiCaller();notificationBridge?.detach(host) }
        override fun notificationAppReady() { managerOnly();notificationRuntime?.restore(NotificationPublisher.APP) }
        override fun notificationCallback(key:String,token:String,action:String,reply:String):String {
            val ctx=requireNotNull(systemContext)
            val systemUi=ctx.packageManager.getPackagesForUid(Binder.getCallingUid()).orEmpty().contains("com.android.systemui") &&
                java.io.File("/proc/${Binder.getCallingPid()}/cmdline").readText().substringBefore('\u0000')=="com.android.systemui"
            if(systemUi)systemUiCaller() else managerOnly()
            return requireNotNull(notificationRuntime).callback(activeUser,if(systemUi)NotificationPublisher.SYSTEM_UI else NotificationPublisher.APP,key,token,action,reply).get(5,TimeUnit.SECONDS)
        }

        // Legacy transaction slots stay authenticated, but no SystemUI display endpoint is retained.
        override fun attachDialogHost(host:IHukoriDialogHost) { systemUiCaller() }
        override fun detachDialogHost(host:IHukoriDialogHost) { systemUiCaller() }
        override fun getRuntimeWindowState(query:String):String {
            managerOnly();require(query.length<=4096);DictionaryValues.checkJsonDepth(query,4)
            val value=Wire.json.decodeFromString<RuntimeWindowQuery>(query)
            val result=if(value.purpose in setOf(RuntimeWindowPurpose.SCREEN_COPY,RuntimeWindowPurpose.SCREEN_DRAWBOARD))
                requireNotNull(screenTools).windowState(value)
            else {
                val appReady=if(value.application)screenshotBridge?.state(true)?.let { it.connected && it.levels.any { row->row.type==2038 && row.available } }==true else false
                requireNotNull(windowAccess).state(value,appReady)
            }
            return Wire.json.encodeToString(if(runtimeUi?.failure!=null)result.copy(error="本地窗口线程不可用")else result)
        }
        override fun startInputPick(request:String,callback:IHukoriPickResult):String {managerOnly();return requireNotNull(inputPicker).start(request,callback)}
        override fun cancelInputPick(requestId:String){managerOnly();inputPicker?.cancel(requestId)}
        override fun attachNetworkPeer(host:IHukoriNetworkHost) { systemUiCaller();requireNotNull(networkBridge).attach(host,Binder.getCallingUid()) }
        override fun detachNetworkPeer(host:IHukoriNetworkHost) { systemUiCaller();networkBridge?.detach(host,Binder.getCallingUid()) }
        override fun getNetworkPeer():IHukoriNetworkHost? { managerOnly();return networkBridge?.peerFor(Binder.getCallingUid()) }
        override fun networkBackendChanged() { systemUiCaller();networkBridge?.available(Binder.getCallingUid()) }
        override fun attachScreenshotHost(host:IHukoriScreenshotHost,application:Boolean) {
            if(application)managerOnly() else systemUiCaller()
            requireNotNull(screenshotBridge).attach(host,Binder.getCallingUid(),application)
        }
        override fun detachScreenshotHost(host:IHukoriScreenshotHost,application:Boolean) {
            if(application)managerOnly() else systemUiCaller()
            screenshotBridge?.detach(host,application)
        }
        override fun getScreenshotHostState(application:Boolean):String { managerOnly();return Wire.json.encodeToString(screenshotBridge?.state(application) ?: ScreenshotHostState()) }
        override fun selectScreenshotArea(configuration:String,callback:IHukoriScreenshotResult):String {
            managerOnly();require(configuration.toByteArray().size<=ScreenshotAction.MAX_PAYLOAD_BYTES)
            DictionaryValues.checkJsonDepth(configuration,8)
            val spec=Wire.json.decodeFromString<ScreenshotSpec>(configuration)
            val ready=java.util.concurrent.CompletableFuture<String>()
            val handle=java.util.concurrent.atomic.AtomicReference<AutoCloseable?>()
            val gone=java.util.concurrent.atomic.AtomicBoolean()
            val death=IBinder.DeathRecipient { gone.set(true);handle.get()?.close() }
            callback.asBinder().linkToDeath(death,0)
            try {
                val selected=requireNotNull(screenshotBridge).select(spec) { result ->
                    runCatching { callback.asBinder().unlinkToDeath(death,0) }
                    ready.thenAccept { requestId ->
                        val reply=result.getOrElse { ScreenshotReply("cancelled",error=it.message.orEmpty()) }
                        runCatching { callback.complete(requestId,Wire.json.encodeToString(reply)) }
                    }
                }
                handle.set(selected.second)
                if(gone.get())selected.second.close()
                ready.complete(selected.first)
                return selected.first
            } catch(t:Throwable) { runCatching { callback.asBinder().unlinkToDeath(death,0) };throw t }
        }
        override fun cancelScreenshotSelection(requestId:String) { managerOnly();screenshotBridge?.cancelSelection(requestId) }
        override fun openScreenshotArtifact(requestId:String):ParcelFileDescriptor { managerOnly();return requireNotNull(screenshotBridge).open(requestId) }
        override fun getDialogHostState():String { managerOnly();return Wire.json.encodeToString(dialogs?.state() ?: DialogHostState()) }
        override fun onTransact(code:Int,data:Parcel,reply:Parcel?,flags:Int):Boolean =
            if(code in IBinder.FIRST_CALL_TRANSACTION..IBinder.LAST_CALL_TRANSACTION)generationGate.withLease{super.onTransact(code,data,reply,flags)}
            else super.onTransact(code,data,reply,flags)
        override fun getSavedWifiNetworks():String {
            managerOnly()
            val identity = Binder.clearCallingIdentity()
            try { return Wire.json.encodeToString(requireNotNull(controlServices).savedWifiNetworks()) }
            finally { Binder.restoreCallingIdentity(identity) }
        }
        override fun getDeviceCapabilityState():String { managerOnly();return Wire.json.encodeToString(requireNotNull(deviceServices).state()) }
        override fun queryShortcuts(packageName:String,userId:Int,pinnedOnly:Boolean):String {
            managerOnly();return generationGate.withLease {
                val result=try{requireNotNull(shortcutService).query(packageName,userId,pinnedOnly)}
                    catch(error:Exception){ShortcutList(error=(error.message ?: error.javaClass.simpleName).take(512))}
                Wire.json.encodeToString(result)
            }
        }
        override fun startCapabilityCapture(request:String,callback:IHukoriPickResult):String {
            managerOnly();require(request.length<=2048);DictionaryValues.checkJsonDepth(request,16)
            return generationGate.withLease {
                val captures=requireNotNull(capabilityCaptures)
                val owner=activeUser
                val value=requireNotNull(shortcutService).captureRequest(Wire.json.decodeFromString<CapabilityCaptureRequest>(request), owner)
                val id=java.util.UUID.randomUUID().toString();val binder=callback.asBinder()
                val alive=java.util.concurrent.atomic.AtomicBoolean(true)
                val death=IBinder.DeathRecipient{alive.set(false);captures.cancel(id)}
                // Link first. An event may complete before start returns; that is success, not a lost owner.
                binder.linkToDeath(death,0)
                try {
                    check(alive.get() && binder.isBinderAlive){"采集草稿已结束"}
                    captures.start(id,value,owner,{result->
                        if(alive.get())callback.complete(id,Wire.json.encodeToString(result))
                    },{runCatching{binder.unlinkToDeath(death,0)}})
                    check(alive.get() && binder.isBinderAlive){"采集草稿已结束"}
                } catch(error:Throwable){captures.cancel(id);runCatching{binder.unlinkToDeath(death,0)};throw error}
                id
            }
        }
        override fun cancelCapabilityCapture(requestId:String) {managerOnly();require(requestId.length<=128);capabilityCaptures?.cancel(requestId)}
        override fun getProtocolVersion():Int {managerOnly();return Protocol.RUNTIME_VERSION}
        override fun registerLifecycleListener(listener:IHukoriRuntimeLifecycle){managerOnly();lifecycleListeners.register(listener)}
        override fun unregisterLifecycleListener(listener:IHukoriRuntimeLifecycle){managerOnly();lifecycleListeners.unregister(listener)}
        override fun detachInjectedShell(shell:IHukoriShell){systemUiCaller();if(injectedShell?.asBinder()==shell.asBinder()){injectedDeath?.let{shell.asBinder().unlinkToDeath(it,0)};injectedDeath=null;injectedShell=null}}

        override fun getState():String {managerOnly();return Wire.json.encodeToString(RuntimeState(true,apiVersion,"system_server",this@HukoriModule.snapshot.generation,visibleHookCount,
            dropped.get()+eventQueue.dropped.get()+peerHub.rejected.get()+(engine?.dropped?.get() ?: 0),errors.toMap()+peerHub.diagnostics()+systemVariables?.occurrenceErrors().orEmpty()+
                engine?.variableTriggerError()?.takeIf(String::isNotEmpty)?.let{mapOf("variableRules" to it)}.orEmpty(),engine?.running().orEmpty(),engine?.faulted?.get() ?: false,
            SystemClock.elapsedRealtime()-systemUiSeen<45000 && systemUiSeen!=0L,shellProxy?.asBinder()?.isBinderAlive==true,injectedShell?.asBinder()?.isBinderAlive==true,
            runtimeGeneration=runtimeGeneration,reloadState=reloadState,reloadReason=reloadReason,eventCounters=mapOf(
                "屏幕输出队列字节" to queuedScreenBytes.get(),
                "屏幕输出队列溢出" to screenDeliveryOverflows.get(),
                "系统事件已接收" to if(nativeQueueDelegate.isInitialized())nativeQueue.accepted.get() else 0L,
                "系统队列溢出" to if(nativeQueueDelegate.isInitialized())nativeQueue.overflow.get() else 0L,
                "系统事件处理失败" to if(nativeQueueDelegate.isInitialized())nativeQueue.failed.get() else 0L,
                "过期系统事件" to nativeStale.get(),"执行忙碌或队列满" to (engine?.dropped?.get() ?: 0L)) + systemVariables?.occurrenceCounters().orEmpty() + engine?.variableTriggerCounters().orEmpty() + systemSources?.diagnostics().orEmpty() + timeSources?.diagnostics().orEmpty() + keySources?.counters().orEmpty() + screenContent?.counters().orEmpty().mapKeys { "屏幕:${it.key}" }))}
        override fun submitExternal(payload:String,receipt:IHukoriExternalReceipt) {
            managerOnly()
            this@HukoriModule.submitExternal(payload,receipt)
        }
        override fun getActiveExternalOccurrences():String { managerOnly();return Wire.json.encodeToString(externalOccurrences.state(Binder.getCallingUid()/100000)) }
        override fun getRecords():String {managerOnly();val list=engine?.records().orEmpty().filter { recordsUser[it.id]==activeUser }.take(20).toMutableList();while(list.isNotEmpty()&&Wire.json.encodeToString(list).toByteArray().size>Wire.MAX_BYTES)list.removeAt(list.lastIndex);return Wire.json.encodeToString(list)}
        override fun getExecutionRecords(ids:Array<out String>):String {managerOnly();require(ids.size<=100);val values=engine?.executionRecords(ids.toList()).orEmpty().filter { recordsUser[it.id]==activeUser };val full=Wire.json.encodeToString(values);return if(full.toByteArray().size<=Wire.MAX_BYTES)full else Wire.json.encodeToString(values.map { it.copy(steps=emptyList(),logs=emptyList()) })}
        override fun getExecutionOutput(id: String, offset: Int): String {
            managerOnly(); require(id.length <= 128 && offset >= 0)
            val live = if (recordsUser[id] == activeUser) engine?.executionOutput(id, offset) else null
            val page = live?.takeIf { it.available } ?: outputPage(users.get(activeUser).store.entry("execution-output", id)?.value?.toStringUtf8(), offset)
            return Wire.json.encodeToString(page)
        }
        override fun registerExecutionListener(l:IHukoriExecutionListener){managerOnly();executionListeners.register(l)}
        override fun unregisterExecutionListener(l:IHukoriExecutionListener){managerOnly();executionListeners.unregister(l)}
        override fun updateRules(payload:String){managerOnly();error("整包配置已停用，请使用系统存储接口")}
        override fun getSnapshot():String{managerOnly();return Wire.json.encodeToString(this@HukoriModule.snapshot)}
        override fun run(id:String):String {
            managerOnly();val token=Binder.clearCallingIdentity()
            try {val rule=CapabilityRules.resolveForRuntime(data!!.rule(id) ?: error("规则不存在")){CapabilityCatalog.definition(users.get(activeUser).store,it)};check(rule.isCommand);engine!!.prepareRule(rule);return engine!!.run(rule)}finally{Binder.restoreCallingIdentity(token)}
        }
        override fun executeDraft(definition:String):String {managerOnly();require(definition.toByteArray().size<=Wire.MAX_BYTES);val rule=CapabilityRules.resolveForRuntime(Wire.json.decodeFromString<RuleDefinition>(definition)){CapabilityCatalog.definition(users.get(activeUser).store,it)};Wire.validateRuleForRuntime(rule);return engine!!.runTransient(rule.copy(hook=null,triggers=emptyList(),automatic=false))}
        override fun executeStoredDraft(id:String):String {
            managerOnly();require(id.length<=128);val identity=Binder.clearCallingIdentity()
            try {
                val bytes=users.get(activeUser).store.entry("execution-draft",id)?.value ?: error("draft_missing")
                val rule=CapabilityRules.resolveForRuntime(RuleCodec.decode(P.Rule.parseFrom(bytes)).copy(hook=null,triggers=emptyList(),automatic=false)){CapabilityCatalog.definition(users.get(activeUser).store,it)};return engine!!.runTransient(rule)
            }finally{Binder.restoreCallingIdentity(identity)}
        }
        override fun cancel(id:String){managerOnly();engine?.cancel(id)}
        override fun attachShell(shell:IHukoriShell){managerOnly();shellDeath?.let{old->shellProxy?.asBinder()?.unlinkToDeath(old,0)};shellProxy=shell
            val death=IBinder.DeathRecipient{if(shellProxy===shell)shellProxy=null};shellDeath=death;shell.asBinder().linkToDeath(death,0)}
        override fun systemUiHeartbeat(){systemUiCaller();systemUiSeen=SystemClock.elapsedRealtime()}
        override fun attachInjectedShell(shell:IHukoriShell){systemUiCaller();if(injectedShell?.asBinder()==shell.asBinder())return
            injectedDeath?.let{old->injectedShell?.asBinder()?.unlinkToDeath(old,0)};injectedShell=shell
            val death=IBinder.DeathRecipient{if(injectedShell?.asBinder()==shell.asBinder())injectedShell=null};injectedDeath=death;shell.asBinder().linkToDeath(death,0)}
        override fun submit(payload:String){systemUiCaller();dropped.incrementAndGet()}
        override fun getHookPage(bytes:ByteArray):ByteArray=peerHub.page(peerCaller(),bytes)
        override fun submitBatch(bytes:ByteArray) { dropped.incrementAndGet() } // v4 uses a per-process endpoint
        override fun connectHookPeer(lifetime:IBinder):IHukoriHookPeer=peerHub.connect(lifetime)
        override fun registerHookListener(listener:IHukoriStoreListener){throw UnsupportedOperationException("use_process_peer")}
        override fun unregisterHookListener(listener:IHukoriStoreListener){throw UnsupportedOperationException("use_process_peer")}

    }
}
