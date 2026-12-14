package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*

/** These are blocking service domains, not one executor per provider or rule. */
enum class ControlDomain {
    NOTIFICATION_POST, NOTIFICATIONS, DND, SMS_QUERY, SMS_SEND, DISPLAY, AUDIO, POWER, LOCK, AWAKE, BARS, SENSOR_PRIVACY, SENSOR_UID, NOTIFICATION_HIDE, PANELS, CLIPBOARD, CLIPBOARD_HISTORY, LINK, KEYS, VIBRATION, SPEECH, MEDIA, BATTERY, CALL_STATE, IME_STATE, SCREEN_STATE, PACKAGE_STATE, APP_CONTROL, APP_SWITCH, APP_STORAGE, APP_INFO, APP_INFO_INDEX, APP_INFO_DETAILS, APP_INFO_STORAGE, DELAY, APP_SERVICES, APP_PROCESS, APP_SUSPEND, APP_STATE, SIM_CONTROL, AUDIO_FOCUS, APPEARANCE, ROTATION, APP_AUDIO, WIFI_NETWORK, DATA_SIM, RECENTS, PROCESS_STATE, BATTERY_PLUGGED, APPLICATION_PROCESS, APPLICATION_ACTIVITY,
    NFC_ADAPTER, POWER_MENU, PHONE_RINGING, WIRED_AUDIO, WIFI_SIGNAL, VPN_STATE, PACKAGE_ENABLEMENT, PACKAGE_STANDBY, RECENT_CARDS;
    companion object {
        fun of(plan: SystemControlPlan): ControlDomain {
            if(plan.provider != AppInfoAction.PROVIDER) return of(plan.provider)
            val spec = AppInfoAction.spec(plan)
            return when {
                AppInfoFieldGroup.STORAGE in spec.groups -> APP_INFO_STORAGE
                // Optional platform work must not occupy the cheap package/name lanes.
                spec.groups.any { it != AppInfoFieldGroup.BASIC } || spec.target == AppInfoTarget.FOREGROUND -> APP_INFO_DETAILS
                spec.target == AppInfoTarget.APP_NAME -> APP_INFO_INDEX
                else -> APP_INFO
            }
        }
        fun of(id:String):ControlDomain=when(id) {
            DeviceAppControls.NFC, DeviceAppControls.NFC_ON -> NFC_ADAPTER
            DeviceAppControls.POWER_MENU -> POWER_MENU
            DeviceAppControls.RINGING -> PHONE_RINGING
            DeviceAppControls.WIRED -> WIRED_AUDIO
            DeviceAppControls.WIFI -> WIFI_SIGNAL
            DeviceAppControls.VPN -> VPN_STATE
            DeviceAppControls.FREEZE, DeviceAppControls.UNFREEZE, DeviceAppControls.FROZEN -> PACKAGE_ENABLEMENT
            DeviceAppControls.STANDBY, DeviceAppControls.INACTIVE -> PACKAGE_STANDBY
            DeviceAppControls.REMOVE_TASKS, DeviceAppControls.HAS_TASK -> RECENT_CARDS
            AppInfoAction.PROVIDER -> APP_INFO
            in ApplicationServices.packageActions -> if(id == ApplicationServices.START_PROCESS) APP_PROCESS else APP_SUSPEND
            ApplicationServices.KILL -> APP_PROCESS
            in ApplicationServices.intentActions, ApplicationServices.STOP_SERVICE -> APP_SERVICES
            in ApplicationServices.conditions -> APP_STATE
            ApplicationServices.SIM -> SIM_CONTROL
            ApplicationServices.FOCUS -> AUDIO_FOCUS
            SystemStateCapabilities.DARK, SystemStateCapabilities.DARK_MATCH -> APPEARANCE
            SystemStateCapabilities.ROTATION, SystemStateCapabilities.ORIENTATION -> ROTATION
            SystemStateCapabilities.FOCUS, SystemStateCapabilities.PLAYING -> APP_AUDIO
            SystemStateCapabilities.CONNECT, SystemStateCapabilities.DISCONNECT -> WIFI_NETWORK
            SystemStateCapabilities.DATA_SIM -> DATA_SIM
            SystemStateCapabilities.RECENTS -> RECENTS
            SystemStateCapabilities.RUNNING -> PROCESS_STATE
            SystemStateCapabilities.PLUGGED -> BATTERY_PLUGGED
            SystemStateCapabilities.STOP -> APP_CONTROL
            ApplicationActions.DELAY -> DELAY
            in ApplicationActions.switching -> APP_SWITCH
            ApplicationActions.CLEAR_DATA, ApplicationActions.CLEAR_CACHE -> APP_STORAGE
            in ApplicationActions.providers -> APP_CONTROL
            GlobalClipboardCapabilities.CLEAR -> CLIPBOARD
            in GlobalClipboardCapabilities.providers -> CLIPBOARD_HISTORY
            in DeviceInteractions.clipboard -> CLIPBOARD
            DeviceInteractions.OPEN, ShareContent.ID -> LINK
            DeviceInteractions.KEY -> KEYS
            DeviceInteractions.VIBRATE -> VIBRATION
            DeviceInteractions.SPEAK -> SPEECH
            DeviceInteractions.MEDIA -> MEDIA
            StateConditions.BATTERY_LEVEL, StateConditions.CHARGING -> BATTERY
            StateConditions.CALL -> CALL_STATE
            StateConditions.IME -> IME_STATE
            StateConditions.SCREEN_ON, in ScreenTimeControls.providers -> SCREEN_STATE
            StateConditions.APP -> PACKAGE_STATE
            ApplicationCapabilities.START_PROCESS, ApplicationCapabilities.PROCESS_RUNNING, ApplicationCapabilities.RUNNING -> APPLICATION_PROCESS
            ApplicationCapabilities.LAUNCH, ApplicationCapabilities.FOREGROUND -> APPLICATION_ACTIVITY
            in NotificationHiding.providers -> NOTIFICATION_HIDE
            in NotificationPanels.providers, in QuickSettingsTiles.providers -> PANELS
            in SystemBars.providers -> BARS
            in SensorCapabilities.providers -> if (SensorCapabilities.sensor(id) == SensorCapabilities.Sensor.APP) SENSOR_UID else SENSOR_PRIVACY
            SystemControls.POST, SystemControls.UPDATE, SystemControls.FINISH -> NOTIFICATION_POST
            in SystemControls.notificationFilters -> NOTIFICATIONS
            SystemControls.DND, SystemControls.DND_MATCH -> DND
            SystemControls.SEND_SMS -> SMS_SEND
            in SystemControls.smsQueries -> SMS_QUERY
            SystemControls.BRIGHTNESS, SystemControls.BRIGHTNESS_MATCH, SystemControls.AUTO, SystemControls.AUTO_MATCH,
            SystemControls.TIMEOUT, SystemControls.TIMEOUT_MATCH -> DISPLAY
            SystemControls.VOLUME, SystemControls.ADJUST, SystemControls.MUTE, SystemControls.RINGER,
            SystemControls.VOLUME_MATCH, SystemControls.MUTE_MATCH, SystemControls.RINGER_MATCH -> AUDIO
            SystemControls.LOCK, SystemControls.LOCK_MATCH -> LOCK
            SystemControls.AWAKE, SystemControls.AWAKE_MATCH -> AWAKE
            else -> POWER
        }
    }
}
interface SystemControlBinding : AutoCloseable {
    val valid:Boolean get()=true
    /** Pure memory; retained listener cleanup must keep module retirement busy. */
    val quiescent:Boolean get()=true
    fun execute(plan:SystemControlPlan, token:RunToken):Any?
    fun read(plan:SystemControlPlan, token:RunToken):Any
    fun matches(plan:SystemControlPlan, value:Any):Boolean
    fun sampleKey(plan:SystemControlPlan):Any = plan.provider to plan.values
    /** Only valid, event-maintained or controller-owned state belongs here. No platform calls. */
    fun fastSample(plan:SystemControlPlan):Any? = null
    override fun close() {}
}
fun interface SystemControlBackend {
    fun bind(domain:ControlDomain,user:Int):SystemControlBinding
    /** Pure memory, including the cold disabled state. Must not prepare any platform service. */
    fun awakeSnapshot(user:Int):AwakeSnapshot? = null
}
/** An asynchronous platform operation retains its execution lease until cleanup has completed. */
class ControlPending(val future:CompletableFuture<Any?>, val cancel:()->Unit)

/** A partially constructed binding whose owned resources could not be released. */
class ControlBindingFailure(val retained:AutoCloseable, cause:Throwable):RuntimeException(cause)
private class FailedControlBinding(private val failure:ControlBindingFailure):SystemControlBinding {
    override val valid=false
    override fun execute(plan:SystemControlPlan,token:RunToken):Nothing=throw failure
    override fun read(plan:SystemControlPlan,token:RunToken):Nothing=throw failure
    override fun matches(plan:SystemControlPlan,value:Any):Boolean=false
    override fun close()=failure.retained.close()
}

class SystemControlController(private val backend:SystemControlBackend, private val user:()->Int,
    private val now:()->java.time.ZonedDateTime = { java.time.ZonedDateTime.now() },
    private val report:(Throwable)->Unit = {}) : AutoCloseable {
    private val lock=Any()
    private var generation=0L
    private var closed=false
    private data class Key(val user:Int,val domain:ControlDomain,val generation:Long, val owner:Int)
    private inner class Entry(val key:Key) {
        var owners=0
        @Volatile var cleanupFailed=false
        @Volatile var binding:SystemControlBinding?=null
        // Only touched on the domain lane. Failed preparations are not permanently cached.
    }
    private val entries=HashMap<Key,Entry>()
    private val requests=HashSet<Request>()
    private val failedCleanup=ConcurrentHashMap.newKeySet<Entry>()
    private val retiring=HashSet<Entry>()
    private var cleanupInFlight=0
    private var dispatchInFlight=0
    private var lifetimeOwners=0
    private val terminalEvents=HashMap<ControlDomain,LinkedHashMap<Any,()->Unit>>()
    // 64 admitted requests + cancellation/terminal deliveries; external callbacks are coalesced.
    // Reserve bounded room for cleanup-driving callbacks instead of dropping them behind work.
    private val workers=ControlDomain.entries.associateWith { domain ->
        object:ThreadPoolExecutor(0,1,10,TimeUnit.SECONDS,ArrayBlockingQueue<Runnable>(if(domain in setOf(ControlDomain.CLIPBOARD,ControlDomain.KEYS,ControlDomain.SPEECH,ControlDomain.WIFI_NETWORK,ControlDomain.DATA_SIM))256 else 64),factory("${domain.name.lowercase()}-work"),ThreadPoolExecutor.AbortPolicy()) {
            override fun afterExecute(task:Runnable?,failure:Throwable?) { try { drainTerminalEvents(domain) } finally { super.afterExecute(task,failure) } }
        }
    }
    private val cleaners=ControlDomain.entries.associateWith { worker("${it.name.lowercase()}-cleanup",256) }
    private val timer=ScheduledThreadPoolExecutor(1, factory("deadline")).apply { removeOnCancelPolicy=true;setKeepAliveTime(10,TimeUnit.SECONDS);allowCoreThreadTimeOut(true) }
    private fun factory(suffix:String)=ThreadFactory { task -> Thread(task,"HukoriControl-$suffix").apply { isDaemon=true } }
    private fun worker(name:String,capacity:Int=64)=ThreadPoolExecutor(0,1,10,TimeUnit.SECONDS,ArrayBlockingQueue(capacity),factory(name),ThreadPoolExecutor.AbortPolicy())
    val isIdle:Boolean get()=synchronized(lock) { requests.isEmpty() && retiring.isEmpty() && cleanupInFlight==0 && dispatchInFlight==0 && entries.values.none { it.binding is FailedControlBinding || it.cleanupFailed || it.binding?.quiescent == false } } && failedCleanup.isEmpty() &&
        (workers.values+cleaners.values).all { it.activeCount==0 && it.queue.isEmpty() }
    val cleanupFailures:Int get()=failedCleanup.size
    private fun acquire(domain:ControlDomain, target:Int? = null, expectedOwner:Int? = null):Entry = synchronized(lock) {
        check(!closed) { "系统能力已关闭" }
        val owner = user()
        check(expectedOwner == null || owner == expectedOwner) { "用户已切换" }
        val key=Key(target ?: owner,domain,generation,owner)
        require(entries.size+retiring.size+failedCleanup.size<32 || key in entries) { "系统能力绑定达到上限" }
        entries.getOrPut(key) { Entry(key) }.also { it.owners++ }
    }
    private fun retain(entry:Entry) = synchronized(lock) {
        check(!closed && entry.key.generation==generation && entry.key.owner==user()) { "系统能力上下文已失效" };entry.owners++
    }
    private fun checkEntry(entry:Entry) { synchronized(lock) { check(!closed && entry.key.generation==generation && entry.key.owner==user()) { "用户或系统能力已切换" } } }
    private fun release(entry:Entry) {
        val retire=synchronized(lock) { check(entry.owners>0);if(--entry.owners==0) { entries.remove(entry.key,entry);retiring+=entry;true } else false }
        if(retire) try { cleanup(entry.key.domain) {
            try { entry.binding?.close();entry.binding=null;failedCleanup.remove(entry) }
            catch(t:Throwable) { failedCleanup+=entry;report(t) }
            finally { synchronized(lock) { retiring.remove(entry) } }
        } } catch(t:RejectedExecutionException) {
            failedCleanup+=entry
            synchronized(lock) { retiring.remove(entry) }
        }
    }
    /** Cleanup can block and never executes on a deadline/cancellation or manager-lock thread. */
    fun cleanup(domain:ControlDomain, work:()->Unit) {
        synchronized(lock) { cleanupInFlight++ }
        try {
            cleaners.getValue(domain).execute {
                try { work() } catch(t:Throwable) { report(t) }
                finally { synchronized(lock) { cleanupInFlight-- };shutdownIfReleased() }
            }
        } catch(t:RejectedExecutionException) {
            synchronized(lock) { cleanupInFlight-- };report(t);throw t
        }
    }
    fun prepare(plan:SystemControlPlan):PreparedScript {
        if(plan.provider==SystemControls.SMS_TEXT || plan.provider in StateConditions.temporal) return PreparedScript { _,token -> token.check();pure(plan, token) }
        val entry=acquire(ControlDomain.of(plan));val released=AtomicBoolean()
        return object:PreparedScript {
            override fun execute(bindings:Map<String,Any?>,token:RunToken):Any? { check(!released.get());return execute(entry,plan,token) }
            override fun close() { if(released.compareAndSet(false,true)) release(entry) }
        }
    }
    private fun pure(plan: SystemControlPlan, token: RunToken): Boolean =
        if (plan.provider in StateConditions.temporal) StateConditionRuntime.temporal(plan, token, now) else matchSmsText(plan)
    // Only the invoking engine thread accesses RunToken.nativeSamples. Async readers fill a
    // detached bucket, never the token map that the engine may clear on cancellation.
    private class Samples:ConcurrentHashMap<Any,Any>()
    private fun execute(entry:Entry,plan:SystemControlPlan,token:RunToken):Any? {
        token.check();checkEntry(entry)
        val samples=if(token.nativeCondition) token.nativeSamples.getOrPut(entry) { Samples() } as Samples else null
        if(plan.provider==SystemControls.AWAKE_MATCH) {
            val key=SystemControls.AWAKE_MATCH
            val value=(samples?.get(key) as? AwakeSnapshot) ?: backend.awakeSnapshot(entry.key.user)
            if(value!=null) { samples?.set(key,value);return value.matches(plan) }
        }
        val bound=entry.binding
        if(plan.content !is ScopedApplicationTargets && plan.provider in SystemControls.conditions && bound!=null && bound.valid) {
            val key=bound.sampleKey(plan)
            val sample=samples?.get(key)
            if(sample!=null) return bound.matches(plan,sample)
            bound.fastSample(plan)?.let { value -> samples?.set(key,value);return bound.matches(plan,value) }
        }
        retain(entry)
        val request=Request(entry,plan,token,samples)
        try {
            synchronized(lock) { check(!closed);require(requests.size<64) { "系统能力请求过多" };requests+=request }
            request.start()
        } catch(t:Throwable) { request.reject(t) }
        return PendingAction(request.future) { request.cancel(CancellationException("执行已取消")) }
    }
    /** Useful for dynamically resolved parameters without reacquiring services on every call. */
    fun prepareNode(node:ScriptNode,host:RuntimeHost):PreparedScript {
        val fixed=SystemControls.parse(node,deferred=true)
        val dynamic=node.provider in ApplicationServices.intentActions || SystemControls.values(node).values.any { it is kotlinx.serialization.json.JsonPrimitive && InputReferences.mayDeferValidation(it.content) }
        val entry=if(node.provider==SystemControls.SMS_TEXT || node.provider in StateConditions.temporal)null else acquire(ControlDomain.of(fixed))
        val released=AtomicBoolean()
        return object:PreparedScript {
            override fun execute(bindings:Map<String,Any?>,token:RunToken):Any? {
                check(!released.get());token.check();host.checkScope(token.executionScope)
                val input=if(dynamic)SystemControls.resolve(node,RuntimeInputReferences(host,bindings)) else fixed
                val plan=ApplicationPackageTargetRuntime.resolve(input,host,token,entry?.key?.owner)
                return if(entry==null) pure(plan, token) else execute(entry,plan,token)
            }
            override fun close() { if(released.compareAndSet(false,true))entry?.let(::release) }
        }
    }
    private inner class Request(val entry:Entry,val plan:SystemControlPlan,val parent:RunToken,private val samples:Samples?):Runnable {
        val future=CompletableFuture<Any?>()
        val token=RunToken(executionResources=parent.executionResources).also { it.executionScope=parent.executionScope;it.deadlineNanos=SystemStateRuntime.deadlineNanos(plan.provider,parent.deadlineNanos,System.nanoTime());it.commandOwner=parent.commandOwner;it.commandDefinition=parent.commandDefinition;it.applicationSamples=parent.applicationSamples;it.applicationBatchReceipt=parent.applicationBatchReceipt }
        private val state=AtomicInteger(0) // queued / actual work started / actual work exited
        private val done=AtomicBoolean()
        private val external=AtomicReference<ControlPending?>()
        private val externalCancelled=AtomicBoolean()
        private val completionLock=Any()
        private var cancellation:AutoCloseable?=null
        private var deadline:ScheduledFuture<*>?=null
        fun start() {
            cancellation=parent.onCancellation { cancel(CancellationException("执行已取消")) }
            val remaining=token.deadlineNanos-System.nanoTime()
            if(token.deadlineNanos!=Long.MAX_VALUE) deadline=timer.schedule({ cancel(DeadlineExceeded()) },maxOf(0,remaining),TimeUnit.NANOSECONDS)
            if(future.isDone) { finishActual();return }
            workers.getValue(entry.key.domain).execute(this)
            if(future.isDone && workers.getValue(entry.key.domain).remove(this)) finishActual()
        }
        override fun run() {
            if(!state.compareAndSet(0,1))return
            try {
                token.check();checkEntry(entry)
                val scoped = plan.content as? ScopedApplicationTargets
                val result = if (scoped == null) invoke(binding(entry), plan) else runScoped(scoped)
                if(result is ControlPending) {
                    external.set(result)
                    result.future.whenComplete { value,error -> complete(value,error);finishActual() }
                    if(token.cancelled) cancelExternal(result)
                } else { complete(result,null);finishActual() }
            } catch(t:Throwable) { complete(null,t);finishActual() }
        }
        private fun binding(target: Entry): SystemControlBinding {
            if (target.binding?.valid == false) {
                try { target.binding?.close(); target.binding = null; target.cleanupFailed = false; samples?.clear() }
                catch (failure: Throwable) { target.cleanupFailed = true; throw failure }
            }
            val binding = target.binding ?: try {
                backend.bind(target.key.domain, target.key.user).also { target.binding = it }
            } catch (failure: ControlBindingFailure) { target.binding = FailedControlBinding(failure); throw failure }
            token.check(); checkEntry(target)
            return binding
        }

        private fun invoke(binding: SystemControlBinding, input: SystemControlPlan): Any? {
            if (input.provider !in SystemControls.conditions) return binding.execute(input, token)
            val sample = binding.read(input, token)
            val match = binding.matches(input, sample)
            if (plan.content !is ScopedApplicationTargets) synchronized(completionLock) {
                if (!future.isDone && !parent.cancelled) samples?.set(binding.sampleKey(input), sample)
            }
            return match
        }

        private fun runScoped(targets: ScopedApplicationTargets): Any? {
            check(targets.owner == entry.key.owner)
            val groups = if (plan.provider == ApplicationActions.CLEAR_BACKGROUND)
                mapOf(targets.owner to targets.groups[targets.owner].orEmpty()) else targets.groups
            val leases = mutableListOf<Entry>()
            try {
                val bound = groups.mapValues { (user, _) ->
                    val lane = if (user == targets.owner) entry else acquire(entry.key.domain, user, targets.owner).also(leases::add)
                    binding(lane)
                }
                targets.validate()
                val conditions = ArrayList<Boolean>()
                val items = ArrayList<Map<String, Any?>>()
                for ((user, packages) in groups) {
                    token.check(); checkEntry(entry); targets.validate()
                    val input = targets.plans[user] ?: plan.copy(content = ResolvedApplicationPackages(packages))
                    val result = try { invoke(bound.getValue(user), input) }
                        catch (failure: ApplicationActionFailure) { if (groups.size == 1) throw failure else failure.output }
                    if (groups.size == 1) return result
                    if (result is Boolean) conditions.add(result) else {
                        val rows = (result as? Map<*, *>)?.get("items") as? List<*> ?: error("缺少逐应用结果")
                        for (row in rows) items.add((row as Map<*, *>).entries.associate { (k, v) -> (k as String) to v } + ("userId" to user))
                    }
                }
                if (conditions.isNotEmpty()) return if (plan.text("combination") == "ALL") conditions.all { it } else conditions.any { it }
                return ApplicationActionResults.finish(targets.owner, items)
            } finally { leases.forEach(::release) }
        }

        private fun complete(value:Any?,error:Throwable?) {
            val accepted = synchronized(completionLock) { if(error==null)future.complete(value) else future.completeExceptionally(error) }
            if(!accepted) (value as? ResumedActionResult)?.close()
            deadline?.cancel(false);cancellation?.close()
        }
        fun cancel(error:Throwable) {
            synchronized(completionLock) {
                if(future.isDone)return
                token.cancelled=true
                future.completeExceptionally(error)
            }
            deadline?.cancel(false);cancellation?.close()
            external.get()?.let(::cancelExternal)
            if(workers.getValue(entry.key.domain).remove(this))finishActual()
        }
        private fun cancelExternal(value:ControlPending) { if(externalCancelled.compareAndSet(false,true))cleanup(entry.key.domain) { value.cancel() } }
        fun reject(error:Throwable) { complete(null,error);if(state.get()==0)finishActual() }
        private fun finishActual() {
            if(!done.compareAndSet(false,true))return
            state.set(2);deadline?.cancel(false);cancellation?.close();external.set(null)
            synchronized(lock) { requests.remove(this) };release(entry);shutdownIfReleased()
        }
    }
    fun after(delay:Long,work:()->Unit):AutoCloseable { val task=timer.schedule({ work() },delay,TimeUnit.MILLISECONDS);return AutoCloseable { task.cancel(false) } }
    fun dispatch(domain:ControlDomain, work:()->Unit) {
        synchronized(lock) { dispatchInFlight++ }
        try { workers.getValue(domain).execute {
            try { work() } catch(t:Throwable) { report(t) }
            finally { synchronized(lock) { dispatchInFlight-- };shutdownIfReleased() }
        } } catch(t:RejectedExecutionException) { synchronized(lock) { dispatchInFlight-- };throw t }
    }
    /** Completion/loss events retain bounded space even when the ordinary request queue is full.
     * The same domain worker drains them after its current call; no Binder runs under this lock. */
    fun dispatchTerminal(domain:ControlDomain,key:Any,work:()->Unit) {
        val first=synchronized(lock) {
            val events=terminalEvents.getOrPut(domain){LinkedHashMap()}
            check(events.size<256 || key in events) { "系统资源结束事件达到上限" }
            val wasEmpty=events.isEmpty()
            if(events.put(key,work)==null)dispatchInFlight++
            wasEmpty
        }
        if(first) try { workers.getValue(domain).execute {} }
        catch(t:RejectedExecutionException) {
            // A full live worker drains in afterExecute, including cancelled/no-op requests.
            if(workers.getValue(domain).isShutdown) {
                synchronized(lock) { terminalEvents[domain]?.remove(key)?.let { dispatchInFlight-- } }
                throw t
            }
        }
    }
    private fun drainTerminalEvents(domain:ControlDomain) {
        val events=synchronized(lock) { terminalEvents.remove(domain)?.values?.toList().orEmpty() }
        events.forEach { work ->
            try { work() } catch(t:Throwable) { report(t) }
            finally { synchronized(lock) { dispatchInFlight-- } }
        }
        shutdownIfReleased()
    }
    /** A global owner outlives prepared rules. Release only after its actual cleanup succeeds. */
    fun retainLifetime():AutoCloseable {
        synchronized(lock) { check(!closed);lifetimeOwners++ }
        val released=AtomicBoolean()
        return AutoCloseable { if(released.compareAndSet(false,true)) {
            synchronized(lock) { lifetimeOwners-- };shutdownIfReleased()
        } }
    }
    fun retryFailedCleanup() {
        failedCleanup.toList().forEach { entry -> cleanup(entry.key.domain) {
            try { entry.binding?.close();entry.binding=null;failedCleanup.remove(entry) } catch(t:Throwable) { report(t) }
            shutdownIfReleased()
        } }
    }
    fun reset() {
        val active=synchronized(lock) { generation++;requests.toList() }
        active.forEach { it.cancel(CancellationException("用户已切换")) }
    }
    override fun close() {
        val active=synchronized(lock) { if(closed)return;closed=true;generation++;requests.toList() }
        active.forEach { it.cancel(CancellationException("系统能力已退出")) };shutdownIfReleased()
    }
    fun awaitClosed(timeoutMs:Long):Boolean {
        val end=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        return (workers.values+cleaners.values+timer).all { it.awaitTermination(maxOf(0,end-System.nanoTime()),TimeUnit.NANOSECONDS) } && failedCleanup.isEmpty()
    }
    private fun shutdownIfReleased() {
        val stop=synchronized(lock) { closed && entries.isEmpty() && requests.isEmpty() && retiring.isEmpty() && cleanupInFlight==0 && dispatchInFlight==0 && lifetimeOwners==0 && failedCleanup.isEmpty() }
        if(stop) { workers.values.forEach { it.shutdown() };cleaners.values.forEach { it.shutdown() };timer.shutdown() }
    }
    companion object {
        fun matchSmsText(plan:SystemControlPlan):Boolean {
            val input=plan.content ?: plan.text("content")
            var complete=true
            val raw=when(input) {
                is String -> listOf(input)
                is Map<*,*> -> if("items" in input) { complete=input["complete"]==true;input["items"] as? List<*> ?: error("查询结果 items 需要列表") } else listOf(input)
                is List<*> -> input
                else -> throw IllegalArgumentException("短信匹配内容需要文本或查询结果")
            }
            if(raw.size>1000)throw CapabilityUnavailable("短信匹配条数超过上限")
            var chars=0
            val texts=raw.map { value ->
                val text=when(value) { is String->value;is Map<*,*>->value["body"] as? String ?: error("短信条目缺少正文");else->error("短信条目需要文本或带 body 的对象") }
                chars+=text.length
                if(text.length>32768 || chars>262144)throw CapabilityUnavailable("短信匹配内容超过上限")
                text
            }
            if(texts.any { plan.matches("body",it) })return true
            if(!complete)throw CapabilityUnavailable("短信查询结果不完整，无法确认不匹配")
            return false
        }
    }
}
object SystemControlRuntime {
    fun register(handlers:CapabilityHandlers,host:RuntimeHost,controller:SystemControlController,notifications:NotificationRuntime?=null) {
        SystemControls.providers.filterNot { it in TextCapabilities.providers || it in CommandControls.providers || notifications!=null && it in NotificationSpecs.publishers }.forEach { id -> handlers.registerPrepared(id,{ controller.prepareNode(it,host) },ConditionHandler { it as? Boolean ?: error("系统条件必须返回 Boolean") }) }
        notifications?.register(handlers)
    }
}
