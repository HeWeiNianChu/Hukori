package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.decodeFromString
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.json.*
import java.util.concurrent.CancellationException
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class RuleEngine(private val environment: String, private val context: Any? = null,
    private val shell: ShellExecutor = ShellExecutor(), private val host: RuntimeHost = LocalRuntimeHost(context, shell), private val changed: (ExecutionRecord) -> Unit = {},
    private val detailChanged: (ExecutionRecord, ExecutionDetail) -> Unit = { _, _ -> },
    private val executionClock: () -> Long = System::nanoTime,
    configureHandlers: (CapabilityHandlers) -> Unit = {}) : AutoCloseable {
    private val ownedThreads = CopyOnWriteArrayList<Thread>()
    private val threads = java.util.concurrent.ThreadFactory { job -> Thread(job, "hukori-worker").apply {
        ownedThreads.removeAll { it.state==Thread.State.TERMINATED }
        ownedThreads.add(this)
        isDaemon = true; uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, _ ->
            synchronized(lifecycle) { workerFailed = true; faulted.set(true) }
        }
    } }
    private val pool = ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(32), threads)
    private val resumed = LinkedBlockingQueue<Runnable>(32 * 512)
    private val admitted = java.util.concurrent.atomic.AtomicInteger()
    private val jobs = SupervisorJob()
    private val timer = ScheduledThreadPoolExecutor(1, threads).apply { removeOnCancelPolicy = true }
    private val js = RhinoEngine(files=host.files())
    private val mvel = MvelEngine()
    private val textWorker = (host.context as? android.content.Context)?.let(::TextWorkerClient)
    private val inputTargetSelection = InputTargetSelection { user, raw, token ->
        requireNotNull(textWorker) { "输入目标正则隔离服务不可用" }
            .executeRaw(user, InputTargetMatchProtocol.PROVIDER, raw, token)
    }
    private val clipboardRegex = ClipboardRegexMatching { user, raw, token ->
        requireNotNull(textWorker) { "剪贴板正则隔离服务不可用" }
            .executeRaw(user, InputTargetMatchProtocol.PROVIDER, raw, token)
    }
    fun matchClipboardTexts(plan: SystemControlPlan, texts: List<String>, token: RunToken): Set<Int> {
        host.checkScope(token.executionScope)
        return clipboardRegex.match(plan, texts, token).also { host.checkScope(token.executionScope) }
    }
    /** Shares this engine's bounded regex pool and real retirement gate with text actions. */
    fun selectInputTarget(snapshot: ScreenSnapshot, spec: InputActionSpec, token: RunToken): ScreenNode? {
        host.checkScope(token.executionScope)
        return inputTargetSelection.select(snapshot, spec.target, spec.provider == InputActions.TEXT,
            spec.provider in InputActions.editors, token).also { host.checkScope(token.executionScope) }
    }
    private val handlers = CapabilityHandlers().apply {
        register(Providers.script(Language.JS), ActionHandler { n,b,t -> js.evaluate(n.source,b,t) }, ConditionHandler { (it as String).trim().equals("true", ignoreCase = true) })
        register(Providers.script(Language.MVEL), ActionHandler { n,b,t -> mvel.evaluate(n.source,b,t) }, ConditionHandler { it as? Boolean ?: error("MVEL 条件必须返回 Boolean") })
        register(Providers.script(Language.SHELL), ActionHandler { n,_,t -> host.shell(n,t) }, ConditionHandler { (it as ShellResult).code == 0 })
        VariableHandlers.register(this,host)
        CommandControlRuntime.register(this,host,::cancelSnapshot)
        TextCapabilityRuntime.register(this,host,textWorker)
        ApplicationSetRuntime.register(this,host)
        registerPrepared(TriggerTags.CONDITION, { node ->
            TriggerTags.validate(node)
            val tag=((node.configuration+node.boundParameters)["tag"] as JsonPrimitive).content
            PreparedScript { bindings, token ->
                token.check()
                val expected=InputReferences.resolve(tag,RuntimeInputReferences(host,bindings)).value as? String
                expected!=null && token.triggerSource?.triggerTags?.contains(expected)==true
            }
        }, ConditionHandler { it as? Boolean ?: false })
        RuleStateConditions.register(this, host)
        SqlActionRuntime.register(this,host)
        configureHandlers(this)
        (host.context as? android.content.Context)?.takeIf { !contains(ToastCapability.SHOW) }?.let { ctx ->
            ToastRuntime.register(this,host,AndroidToastPort(ctx,host){ android.os.Process.myUid() / 100000 })
        }
    }
    private val retiringPlans=ConcurrentHashMap.newKeySet<PreparedRule>()
    private inner class PreparedRule(val rule: RuleDefinition, val scripts: Map<String,PreparedScript>, val flows:Map<String,PreparedFlow>, val domains:Map<String,ExecutionDomainSpec>, val hasJs:Boolean, val images:AutoCloseable?=null) {
        private val references=java.util.concurrent.atomic.AtomicInteger(1)
        private val cleanupLock=Any()
        private var remaining:List<AutoCloseable>?=null
        @Volatile var cleanupFailure:Throwable?=null
            private set
        fun retain():PreparedRule { references.incrementAndGet();return this }
        fun release() {
            if(references.decrementAndGet()==0) {
                retiringPlans+=this
                synchronized(cleanupLock) { remaining=if(images==null)scripts.values.toList()else scripts.values.toList()+images }
                retryClose()
            }
        }
        fun retryClose() = synchronized(cleanupLock) {
            val pending=remaining ?: return@synchronized
            var failure:Throwable?=null
            val failed=ArrayList<AutoCloseable>()
            pending.forEach { script ->
                try { script.close() } catch(t:Throwable) {
                    failed+=script
                    if(failure==null)failure=t else if(failure!==t)failure!!.addSuppressed(t)
                }
            }
            remaining=failed.takeIf { it.isNotEmpty() }
            cleanupFailure=failure
            if(failure!=null) {
                retiringPlans+=this
                throw failure!!
            }
            retiringPlans.remove(this)
        }
    }
    private fun releaseUnpublishedScripts(rule:RuleDefinition,scripts:Map<String,PreparedScript>,failure:Throwable) {
        try { PreparedRule(rule,scripts,emptyMap(),emptyMap(),false).release() }
        catch(cleanup:Throwable) { if(cleanup!==failure)failure.addSuppressed(cleanup) }
    }
    private val scriptPool=PreparedScriptPool(8*1024*1024){language,source->if(language==Language.JS)js.prepare(source)else mvel.prepare(source)}
    private val variableAliases=Regex("localVarOf\\$[\\p{L}\\p{N}_]+|globalVarOf\\$[\\p{L}\\p{N}_]+|argOf\\$[\\p{L}\\p{N}_]+")
    private val dynamicTemplate=Regex("\\{[a-zA-Z_][a-zA-Z0-9_.\\[\\]]*\\}")
    private val prepared = ConcurrentHashMap<String,PreparedRule>()
    private val feedbackEpochs=ConcurrentHashMap<String,AtomicLong>()
    private val manualPrepared = LinkedHashSet<String>()
    private val preparing = HashMap<String, Any>()
    fun prepareRule(rule: RuleDefinition) = planWork {
        val ticket = Any()
        synchronized(this) {
            check(!closed.get()) { "运行时已关闭" }
            if(prepared[rule.id]?.rule == rule) {
                if(rule.isCommand) { manualPrepared.remove(rule.id);manualPrepared.add(rule.id) }
                return@planWork
            }
            feedbackEpochs.putIfAbsent(rule.id,AtomicLong())
            preparing[rule.id] = ticket
        }
        // Prepared providers may acquire services/files. Never hold the engine cache monitor.
        val next = try { createPrepared(rule) } catch(t:Throwable) {
            synchronized(this) { preparing.remove(rule.id,ticket) };throw t
        }
        val release = ArrayList<PreparedRule>()
        synchronized(this) {
            if(closed.get() || preparing[rule.id] !== ticket) release += next
            else {
                preparing.remove(rule.id)
                prepared.put(rule.id,next)?.let(release::add)
                if(rule.isCommand) { manualPrepared.remove(rule.id);manualPrepared.add(rule.id) } else manualPrepared.remove(rule.id)
                while(manualPrepared.size > 16) {
                    val oldest=manualPrepared.first();manualPrepared.remove(oldest)
                    prepared.remove(oldest)?.let(release::add)
                    if (!busy.containsKey(oldest)) feedbackEpochs.remove(oldest)
                }
            }
        }
        releasePlans(release)
    }
    private fun createPrepared(rule: RuleDefinition): PreparedRule {
        Wire.validateRuleForRuntime(rule)
        val nodes=NodeTree.executable(rule.conditions+rule.actions)
        nodes.forEach{require(it.provider in FlowCapabilities.providers || it.provider in ControlCapabilities.actions || it.provider in ExecutionDomains.providers || handlers.contains(it.handlerId)){"处理器不可用：${it.handlerId}"}}
        val scripts = LinkedHashMap<String,PreparedScript>()
        try {
            nodes.filter { it.provider.isNotEmpty() && it.provider !in FlowCapabilities.providers && it.provider !in ControlCapabilities.actions && it.provider !in ExecutionDomains.providers }.forEach { node ->
                handlers.prepare(node)?.let { scripts.put(node.id, it)?.close() }
            }
            nodes.filter { it.provider.isEmpty() && it.language != Language.SHELL && !dynamicTemplate.containsMatchIn(it.source) }.forEach {
                scripts.put(it.id,scriptPool.acquire(it.language,it.source))?.close()
            }
        } catch (error:Throwable) { releaseUnpublishedScripts(rule,scripts,error); throw error }
        val flows=try { nodes.filter { it.enabled && it.provider in FlowCapabilities.providers }.associate { it.id to PreparedFlow(it) } }
            catch(error:Throwable) { releaseUnpublishedScripts(rule,scripts,error);throw error }
        val domains=try { nodes.filter { it.enabled && it.provider in ExecutionDomains.providers }.associate { it.id to ExecutionDomains.parse(it) } }
            catch(error:Throwable) { releaseUnpublishedScripts(rule,scripts,error);throw error }
        val images = try {
            val imageIds=nodes.mapNotNull(WallpaperAction::reference).toSet()
            if(imageIds.isEmpty())null else host.retainImageAssets(imageIds)
        }
            catch(error:Throwable) { releaseUnpublishedScripts(rule,scripts,error);throw error }
        return PreparedRule(rule,scripts,flows,domains,nodes.any { it.enabled && it.provider.isEmpty() && it.language==Language.JS },images)
    }
    fun forgetRule(id: String, cancelRunning: Boolean = true) = planWork {
        val old=synchronized(this) { preparing.remove(id);manualPrepared.remove(id);prepared.remove(id) }
        try { releasePlans(listOfNotNull(old)) } finally {
            if (cancelRunning) cancelRule(id)
            forgetFeedbackIfUnused(id)
        }
    }
    fun scriptPerformance():List<ScriptPerformance> = js.diagnostics()+mvel.diagnostics()
    private val records = LinkedHashMap<String, ExecutionRecord>()
    private val details = LinkedHashMap<String, ExecutionDetail>()
    private val encodedDetails = ResultEncodingCache(4L * 1024 * 1024)
    // Terminal summaries are independent of the visible log window. Active jobs are never evicted.
    private val completed = LinkedHashMap<String, ExecutionRecord>()
    private val active = ConcurrentHashMap<String, Control>()
    private val busy = ConcurrentHashMap<String, String>()
    private val lifecycle = java.lang.Object()
    private val executing = ThreadLocal<Boolean>()
    private inline fun <T> inExecution(block: () -> T): T {
        val previous = executing.get()
        executing.set(true)
        return try { block() } finally { if (previous == null) executing.remove() else executing.set(previous) }
    }
    // Keep cancelled work here until BOTH the waiter and the dispatched script have exited.
    // Cancellation alone does not prove that an uninterruptible Java call has stopped.
    private val stopping = HashMap<String, Control>()
    private val retiringRuns = HashMap<String, Control>()
    private data class FailedCleanup(val retained: List<Any>, val errors: List<Throwable>)
    private val failedCleanup = HashMap<String, FailedCleanup>()
    private class UnstartedCleanup(val initial: ExecutionRecord, val plan: PreparedRule?,
        var executionLease: AutoCloseable?, var retirementLease: AutoCloseable?,
        val admissionKey: String, val admittedRun: Boolean) {
        val cleanupClaimed = AtomicBoolean()
        var planReleaseStarted = false
        var planReleaseFailure: Throwable? = null
    }
    // Rejected and partly prepared runs still own cleanup work, even without a Control.
    private val unstartedCleanups = HashMap<String, UnstartedCleanup>()
    private var workerFailed = false
    private var planWorkers = 0
    private class PendingAdmission(val ruleId: String, var cancelled: Boolean = false, var feedback: VariableFeedback? = null)
    // A run owns its slot before resource preparation; stop snapshots include that interval.
    private val pendingAdmissions = HashMap<String, PendingAdmission>()
    private val closed = AtomicBoolean()
    private val enginesRetired = CountDownLatch(1)
    private val retireEngines = AtomicBoolean()
    private val retirementFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
    @Volatile private var preparedReleased = false
    val faulted = AtomicBoolean(false)
    val dropped = AtomicLong()
    private val variableQueue=VariableTriggerQueue({rule->
        synchronized(lifecycle) {
            if(closed.get() || faulted.get() || admitted.get()>=32 || busy.containsKey(rule)) null
            else java.util.UUID.randomUUID().toString().also {
                busy[rule]=it;admitted.incrementAndGet();pendingAdmissions[it]=PendingAdmission(rule)
            }
        }
    },{rule,event,cause,id->
        val body=Wire.json.encodeToJsonElement(TriggerEvent.serializer(),event)
        runPrepared(rule,mapOf("__hukori_event" to CapabilityRules.plain(body),"__hukori_event_json" to body.toString())+EventContextBindings.from(event),
            null,false,triggerEvent=event,reservation=id,feedback=cause)
    },::releaseVariableReservation)
    fun enqueueVariableTrigger(rule:RuleDefinition,event:TriggerEvent,cause:VariableFeedback,valid:()->Boolean):Boolean =
        cause.let { it.join(rule.id,feedbackEpochs[rule.id]);variableQueue.offer(rule,event,it,valid) }
    fun recheckVariableTriggers()=variableQueue.wake()
    fun variableTriggerCounters():Map<String,Long> = mapOf("变量规则队列溢出" to variableQueue.overflow.get(),"过期变量事件" to variableQueue.stale.get(),"变量规则派发失败" to variableQueue.failed.get())
    fun variableTriggerError():String=variableQueue.lastError
    private fun releaseVariableReservation(rule:String,id:String) {
        synchronized(lifecycle) {
            // A started Control or retained failed cleanup owns its own final decrement.
            if (!unstartedCleanups.containsKey(id) && pendingAdmissions.containsKey(id) && busy.remove(rule,id)) {
                pendingAdmissions.remove(id);admitted.decrementAndGet();lifecycle.notifyAll()
            }
        }
        forgetFeedbackIfUnused(rule)
        variableQueue.wake()
        retireEnginesIfIdle()
    }
    private fun forgetFeedbackIfUnused(rule:String) = synchronized(this) {
        if (!prepared.containsKey(rule) && !busy.containsKey(rule)) feedbackEpochs.remove(rule)
    }
    private inline fun <T> planWork(block: () -> T): T {
        synchronized(lifecycle) { check(!closed.get()) { "运行时已关闭" };planWorkers++ }
        try { return block() }
        finally { synchronized(lifecycle) { planWorkers--; lifecycle.notifyAll() };retireEnginesIfIdle() }
    }
    private fun releasePlans(values: Collection<PreparedRule>) {
        var failure: Throwable? = null
        values.forEach { plan -> try { plan.release() } catch(t:Throwable) {
            if(failure==null)failure=t else if(failure!==t)failure!!.addSuppressed(t)
        } }
        failure?.let { synchronized(lifecycle) { faulted.set(true);lifecycle.notifyAll() };throw it }
    }
    init {
        // Engine class loading is initialization work, outside per-node execution deadlines.
        val warmup = RunToken().apply { deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(10) }
        js.evaluate("0;", emptyMap(), warmup)
        mvel.evaluate("0", emptyMap(), warmup)
    }
    private class ActionBoundary(val parent: ActionBoundary?)
    private class ActionStop(val boundary: ActionBoundary) : RuntimeException(null, null, false, false)
    private class Frame(val token:RunToken,var owner:String,val callStack:ArrayList<String>,var callbackDepth:Int=0,val path:List<String> = emptyList(), var strategy:FlowExecution?=null,val boundary:ActionBoundary=ActionBoundary(null),var definition:RuleDefinition?=null) {
        fun child(path:List<String> = this.path)=Frame(RunToken(token.jsAccelerationEnabled,token.executionResources).also { it.executionScope=token.executionScope;it.deadlineNanos=token.deadlineNanos;it.applicationSamples=token.applicationSamples;it.triggerSource=token.triggerSource;it.variableFeedback=token.variableFeedback },owner,ArrayList(callStack),callbackDepth,path,strategy,boundary,definition)
    }
    private class Control(val initial: ExecutionRecord, val plan: PreparedRule?, val scope:Long, jsAccelerationEnabled:Boolean,
        val admissionKey:String=initial.ruleId) {
        var executionLease: AutoCloseable? = null
        var retirementLease: AutoCloseable? = null
        val scripts=plan?.scripts.orEmpty()
        val cleanupClaimed=AtomicBoolean()
        var cleanupFailure:Throwable?=null // lifecycle monitor; retained until explicit close retry
        var planReleaseStarted=false
        var planReleaseFailure:Throwable?=null
        var outcome:Pair<RunStatus,String?>?=null
        val token = RunToken(jsAccelerationEnabled).apply { executionScope = scope;triggerSource=initial.triggerEvent }; val finished = AtomicBoolean(); val terminalPublished = AtomicBoolean(); val segments = java.util.concurrent.atomic.AtomicInteger()
        val activeScripts = java.util.concurrent.atomic.AtomicInteger()
        val steps = CopyOnWriteArrayList<StepRecord>()
        val logs = CopyOnWriteArrayList<String>()
        val detail = ExecutionDetailBuffer()
        val submittedAt = System.nanoTime()
        @Volatile var queueDurationNs:Long?=null
        @Volatile var firstActionStartedAt:Long?=null
        val queued = ConcurrentHashMap.newKeySet<Runnable>()
        @Volatile var started = false
        val runners = ConcurrentHashMap.newKeySet<Thread>()
        lateinit var job: Job
        lateinit var dispatcher: CoroutineDispatcher
        @Volatile var hadError = false
        val frame=Frame(token,initial.ruleId,arrayListOf(initial.ruleId))
        val leafPermits=Semaphore(4)
        val temporaryFlows=ConcurrentHashMap<String,PreparedFlow>()
        val domains=ConcurrentHashMap<String,ExecutionDomainSpec>()
        val snapshotBudget=FlowSnapshot.Budget()
    }
    fun records(): List<ExecutionRecord> = synchronized(records) { records.values.toList().asReversed() }
    fun executionRecords(ids: Collection<String>): List<ExecutionRecord> = synchronized(records) {
        if (ids.isEmpty()) records.values.filter { it.status == RunStatus.RUNNING }
        else ids.mapNotNull { records[it] ?: completed[it] }
    }
    fun executionOutput(id: String, offset: Int): ExecutionOutputPage {
        val terminal = synchronized(records) { details[id] }
        val encoded = terminal?.let { encodedDetails.get(id) { Wire.json.encodeToString(it) } }
            ?: active[id]?.detail?.snapshot()?.let { Wire.json.encodeToString(it) }
        return outputPage(encoded, offset)
    }
    fun running(): List<String> = active.keys.toTypedArray().toList()
    fun isRuleRunning(ruleId: String): Boolean = busy.containsKey(ruleId)
    fun isIdleForReload(): Boolean = synchronized(lifecycle) { admitted.get()==0 && pendingAdmissions.isEmpty() && unstartedCleanups.isEmpty() && failedCleanup.isEmpty() && textWorker?.idle != false && planWorkers==0 && active.isEmpty() && busy.isEmpty() && stopping.isEmpty() && !workerFailed && retiringPlans.isEmpty() && retirementFailure.get()==null } && variableQueue.idle()
    fun awaitClosed(timeoutMs: Long): Boolean {
        require(timeoutMs >= 0)
        if(executing.get() == true || Thread.currentThread() in ownedThreads)return false
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        return enginesRetired.await(timeoutMs, TimeUnit.MILLISECONDS) &&
            pool.awaitTermination((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS) &&
            timer.awaitTermination((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS) &&
            ownedThreads.toList().all { thread ->
                if(thread.isAlive)TimeUnit.NANOSECONDS.timedJoin(thread,(deadline-System.nanoTime()).coerceAtLeast(0))
                !thread.isAlive
            } && retirementFailure.get()==null && awaitRetirement(null,deadline) &&
            (textWorker?.awaitClosed(TimeUnit.NANOSECONDS.toMillis((deadline-System.nanoTime()).coerceAtLeast(0))) != false) &&
            variableQueue.awaitClosed(TimeUnit.NANOSECONDS.toMillis((deadline-System.nanoTime()).coerceAtLeast(0)))
    }
    /** Terminal records announce logical completion; this waits for the owned work and cleanup. */
    internal fun awaitRetired(id: String, timeoutMs: Long): Boolean {
        require(timeoutMs >= 0)
        if (executing.get() == true) return false
        return awaitRetirement(id, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs))
    }
    private fun awaitRetirement(id: String?, deadline: Long): Boolean = synchronized(lifecycle) {
        while (if (id == null) planWorkers != 0 || retiringPlans.isNotEmpty() || pendingAdmissions.isNotEmpty() || unstartedCleanups.isNotEmpty() || busy.isNotEmpty() || active.isNotEmpty() || stopping.isNotEmpty() || failedCleanup.isNotEmpty() || (closed.get() && enginesRetired.count != 0L)
            else pendingAdmissions.containsKey(id) || unstartedCleanups.containsKey(id) || retiringRuns.containsKey(id) || busy.containsValue(id) || active.containsKey(id) || stopping.containsKey(id) || failedCleanup.containsKey(id)) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) return false
            // Woken by actual release/removal, never a recurring status check.
            TimeUnit.NANOSECONDS.timedWait(lifecycle, remaining)
        }
        true
    }
    private fun store(input: ExecutionRecord) {
        val record = synchronized(lifecycle) {
            val failure = failedCleanup[input.id]?.errors?.joinToString("；") { it.message ?: it.javaClass.name }
            val record = if (failure != null && input.status != RunStatus.RUNNING) input.copy(
                status = if (input.status == RunStatus.SUCCESS) RunStatus.FAILED else input.status,
                error = listOfNotNull(input.error?.takeUnless { it.contains("资源清理失败：") }, "资源清理失败：$failure").joinToString("；").take(512)
            ) else input
            synchronized(records) {
                if (record.status == RunStatus.RUNNING && records[record.id]?.status?.let { it != RunStatus.RUNNING } == true) return
                records[record.id] = record
                if (record.status != RunStatus.RUNNING) {
                    completed[record.id] = record.copy(steps = emptyList(), logs = emptyList())
                    while (completed.size > 1024) completed.remove(completed.keys.first())
                }
                while (records.size > 50) {
                    val oldestFinished = records.entries.firstOrNull { it.value.status != RunStatus.RUNNING }?.key ?: break
                    records.remove(oldestFinished); details.remove(oldestFinished); encodedDetails.remove(oldestFinished)
                }
            }
            record
        }
        runCatching { changed(record) }
    }
    private fun finish(c: Control, status: RunStatus, error: String? = null, interrupt: Boolean = false) {
        if (synchronized(lifecycle) {
            c.finished.compareAndSet(false, true).also { first ->
                if(first && interrupt) { stopping[c.initial.id]=c;faulted.set(true) }
            }
        }) {
            if(c.admissionKey==c.initial.ruleId) {
                try { inExecution { c.executionLease?.close();c.executionLease=null } }
                catch(t:Throwable) { synchronized(lifecycle) {
                    c.cleanupFailure=t;stopping[c.initial.id]=c;failedCleanup[c.initial.id]=FailedCleanup(listOf(c),listOf(t));faulted.set(true);lifecycle.notifyAll()
                } }
            }
            if (interrupt) {
                c.token.cancelled = true
                c.job.cancel()
                c.queued.toTypedArray().forEach { task -> if(pool.remove(task) || resumed.remove(task)) { if(!c.started)task.run()else Dispatchers.IO.dispatch(EmptyCoroutineContext,task) } }
                c.runners.toTypedArray().forEach { it.interrupt() }
                releaseIfStopped(c)
            }
            if (interrupt) c.detail.sealInterruptedBatches()
            if (error != null) c.detail.append("错误", error, kind = "error")
            val detail = c.detail.snapshot()
            val terminal = c.initial.copy(status = status, steps = c.steps.toList(), logs = c.logs.toList(),
                error = error?.take(512), detailAvailable = true, queueDurationNs=c.queueDurationNs, runtimeDurationNs = (System.nanoTime() - c.submittedAt).coerceAtLeast(0), firstActionStartedAt=c.firstActionStartedAt)
            synchronized(records) { details[c.initial.id] = detail }
            runCatching { detailChanged(terminal, detail) }
            releaseIfStopped(c)
            store(terminal)
            synchronized(lifecycle) { active.remove(c.initial.id); lifecycle.notifyAll() }
            c.terminalPublished.set(true)
            releaseIfStopped(c)
        }
        // Completion may arrive after logical cancellation with no dispatcher segment left.
        releaseIfStopped(c)
    }
    private fun releaseIfStopped(c: Control, retryCleanup:Boolean=false) {
        val release = synchronized(lifecycle) {
            val stopped = c.finished.get() && c.terminalPublished.get() && c.segments.get()==0 && c.job.isCompleted && c.activeScripts.get()==0
            (stopped && (c.cleanupFailure==null || retryCleanup) && c.cleanupClaimed.compareAndSet(false,true)).also {
                if(it) retiringRuns[c.initial.id]=c
            }
        }
        if(!release)return
        // Initializers admitted before exit own this completion. Neither a dispatcher nor
        // the owner monitor waits for them; dependencies survive until their actual release.
        inExecution { c.token.executionResources.closeCompletion(retryFailed=retryCleanup) }.whenComplete { _, resourceFailure -> inExecution {
            try {
                if(resourceFailure!=null) throw resourceFailure
                if(!c.planReleaseStarted) {
                    c.planReleaseStarted=true
                    try { c.plan?.release() } catch(t:Throwable) { c.planReleaseFailure=t;throw t }
                } else if(c.planReleaseFailure!=null) {
                    c.plan?.retryClose();c.planReleaseFailure=null
                }
                c.executionLease?.close();c.executionLease=null
                // A retirement callback can immediately submit the same command. The
                // old run remains counted/in retiringRuns while its callback is executing.
                synchronized(lifecycle) {
                    busy.remove(c.admissionKey,c.initial.id);stopping.remove(c.initial.id);failedCleanup.remove(c.initial.id)
                    faulted.set(workerFailed || stopping.isNotEmpty() || failedCleanup.isNotEmpty())
                }
                c.retirementLease?.close();c.retirementLease=null
            } catch(t:Throwable) {
                synchronized(lifecycle) {
                    c.cleanupFailure=t;c.cleanupClaimed.set(false);stopping[c.initial.id]=c
                    failedCleanup[c.initial.id]=FailedCleanup(listOf(c),listOf(t))
                    faulted.set(true);lifecycle.notifyAll()
                }
                c.detail.append("资源清理失败",t.message ?: t.javaClass.name,kind="error")
                val detail=c.detail.snapshot()
                val terminal=synchronized(records) {
                    details[c.initial.id]=detail;encodedDetails.remove(c.initial.id)
                    records[c.initial.id]?.takeIf { it.status!=RunStatus.RUNNING }
                }
                terminal?.let(::store)
                return@inExecution
            }
            synchronized(lifecycle) {
                c.cleanupFailure=null;stopping.remove(c.initial.id);failedCleanup.remove(c.initial.id)
                retiringRuns.remove(c.initial.id);admitted.decrementAndGet()
                faulted.set(workerFailed || stopping.isNotEmpty() || failedCleanup.isNotEmpty());lifecycle.notifyAll()
            }
            forgetFeedbackIfUnused(c.initial.ruleId)
            variableQueue.wake()
            retireEnginesIfIdle()
        } }
    }
    internal fun cleanupErrors(id: String): List<Throwable> = synchronized(lifecycle) { failedCleanup[id]?.errors.orEmpty().toList() }
    private fun releaseUnstarted(initial: ExecutionRecord, plan: PreparedRule?, executionLease: AutoCloseable?, retirementLease: AutoCloseable?, admissionKey:String=initial.ruleId, admittedRun:Boolean=false) {
        val cleanup = UnstartedCleanup(initial, plan, executionLease, retirementLease, admissionKey, admittedRun)
        synchronized(lifecycle) { unstartedCleanups[initial.id] = cleanup }
        releaseUnstarted(cleanup)
    }
    private fun releaseUnstarted(cleanup: UnstartedCleanup) = inExecution {
        val claimed = synchronized(lifecycle) {
            unstartedCleanups[cleanup.initial.id] === cleanup && cleanup.cleanupClaimed.compareAndSet(false, true)
        }
        if (!claimed) return@inExecution
        val errors = ArrayList<Throwable>()
        fun attempt(block: () -> Unit) { try { block() } catch (error: Throwable) { errors += error } }
        attempt {
            if (!cleanup.planReleaseStarted) {
                cleanup.planReleaseStarted = true
                try { cleanup.plan?.release() } catch (error: Throwable) { cleanup.planReleaseFailure = error; throw error }
            } else if (cleanup.planReleaseFailure != null) {
                cleanup.plan?.retryClose()
                cleanup.planReleaseFailure = null
            }
        }
        attempt { cleanup.executionLease?.close(); cleanup.executionLease = null }
        if (errors.isEmpty()) attempt { cleanup.retirementLease?.close(); cleanup.retirementLease = null }
        synchronized(lifecycle) {
            if (errors.isNotEmpty()) {
                failedCleanup[cleanup.initial.id] = FailedCleanup(listOf(cleanup), errors)
                cleanup.cleanupClaimed.set(false)
            } else {
                failedCleanup.remove(cleanup.initial.id)
                unstartedCleanups.remove(cleanup.initial.id)
                busy.remove(cleanup.admissionKey, cleanup.initial.id)
                if (cleanup.admittedRun) {
                    pendingAdmissions.remove(cleanup.initial.id)
                    admitted.decrementAndGet()
                }
            }
            faulted.set(workerFailed || stopping.isNotEmpty() || failedCleanup.isNotEmpty())
            lifecycle.notifyAll()
        }
        forgetFeedbackIfUnused(cleanup.initial.ruleId)
        variableQueue.wake()
        retireEnginesIfIdle()
    }
    private fun retireEnginesIfIdle() {
        val retire=synchronized(lifecycle) { closed.get() && preparedReleased && planWorkers==0 && admitted.get()==0 && pendingAdmissions.isEmpty() && unstartedCleanups.isEmpty() && failedCleanup.isEmpty() && retiringPlans.isEmpty() && retireEngines.compareAndSet(false,true) }
        if(retire) try {
            listOf<AutoCloseable>(scriptPool,js,mvel).forEach { resource ->
                try { resource.close() } catch(t:Throwable) { retirementFailure.compareAndSet(null,t) }
            }
        } finally { enginesRetired.countDown();synchronized(lifecycle) {lifecycle.notifyAll()} }
    }
    private fun cancelFeedback(causes:Set<VariableFeedback>) {
        causes.forEach(VariableFeedback::cancel)
        variableQueue.discard(causes)
        val targets = synchronized(lifecycle) {
            pendingAdmissions.values.filter { it.feedback in causes }.forEach { it.cancelled = true }
            active.values.filter { it.token.variableFeedback in causes }.toList()
        }
        targets.forEach { finish(it,RunStatus.CANCELLED,interrupt=true) }
    }
    fun cancel(id: String) {
        val cause = synchronized(lifecycle) {
            val pending = pendingAdmissions[id]
            pending?.cancelled = true
            active[id]?.token?.variableFeedback ?: pending?.feedback
        }
        cause?.let { cancelFeedback(setOf(it)) }
    }
    /** Lifecycle cancellation also ends the existing variable feedback chain. */
    fun cancelRule(id: String) {
        feedbackEpochs[id]?.incrementAndGet()
        val causes = synchronized(lifecycle) {
            pendingAdmissions.values.filter { it.ruleId == id }.forEach { it.cancelled = true }
            pendingAdmissions.values.filter { it.ruleId == id || it.feedback?.includes(id) == true }.mapNotNull { it.feedback } +
                active.values.filter { it.initial.ruleId == id || it.token.variableFeedback.includes(id) }.map { it.token.variableFeedback }
        }
        // Queue reserve takes queue -> lifecycle; never acquire the queue under lifecycle.
        cancelFeedback(variableQueue.causes(id) + causes)
    }
    /** User stop actions cancel only the current admitted runs, not later feedback events. */
    fun cancelSnapshot(ruleId:String?=null):Int {
        val (targets, preparingCount) = synchronized(lifecycle) {
            val pending = pendingAdmissions.values.filter { !it.cancelled && (ruleId == null || it.ruleId == ruleId) }
            pending.forEach { it.cancelled = true }
            active.values.filter { !it.finished.get() && (ruleId==null || it.initial.ruleId==ruleId) }.toList() to pending.size
        }
        targets.forEach { finish(it,RunStatus.CANCELLED,interrupt=true) }
        return targets.size + preparingCount
    }
    private fun unavailableReason(): String? = synchronized(lifecycle) {
        when {
            closed.get() -> "运行时已关闭"
            workerFailed -> "执行线程异常；重新加载运行时后恢复"
            failedCleanup.isNotEmpty() -> "执行资源清理失败；保留未释放资源，需要核对具体失败后恢复"
            retiringPlans.any { it.cleanupFailure!=null } -> "预编译计划资源释放失败；等待显式关闭恢复"
            stopping.values.any { it.cleanupFailure!=null } -> "上一项执行资源释放失败：${stopping.values.firstNotNullOf { it.cleanupFailure }.let { it.message ?: it.javaClass.simpleName }.take(256)}"
            stopping.isNotEmpty() -> "上一项执行正在停止；结束后将自动恢复"
            else -> null
        }
    }
    fun run(rule: RuleDefinition, hook: Map<String, Any?> = emptyMap(), executionLease: AutoCloseable? = null, retirementLease: AutoCloseable? = null, triggerEvent: TriggerEvent? = null): String =
        runPrepared(rule, hook, executionLease, false, retirementLease=retirementLease, triggerEvent=triggerEvent)
    /** Notification clicks own a fresh run and reuse the ordinary follow-up/condition/depth engine. */
    fun runNotificationCallbacks(value:NotificationPublication,steps:List<DialogActionStep>,reply:String,lease:AutoCloseable):String {
        val (owner,rule,bindings)=try {
            val owner=host.data?.executableRule(value.handle.owner) ?: host.snapshot().rules.find { it.id==value.handle.owner } ?: error("来源指令已删除")
            val rule=owner.copy(conditions=emptyList(),actions=steps.mapNotNull { it.node },locals=value.locals,parameters=emptyMap())
            val bindings=value.context.mapValues { CapabilityRules.plain(it.value) }+mapOf(
                "__hukori_notification_steps" to steps,"__hukori_notification_arguments" to value.arguments.mapValues { CapabilityRules.plain(it.value) },
                "notificationReply" to reply,"notificationKey" to value.handle.key)
            Triple(owner,rule,bindings)
        } catch(t:Throwable) { try { lease.close() } catch(cleanup:Throwable) { t.addSuppressed(cleanup) };throw t }
        return runPrepared(rule,bindings,lease,true,"notification:${value.handle.key}",originRule=owner)
    }
    /** Draft resources are owned only by this run, never inserted into the stored-rule cache. */
    fun runTransient(rule: RuleDefinition): String = runPrepared(rule, emptyMap(), null, true)
    private fun runPrepared(rule: RuleDefinition, hook: Map<String, Any?>, executionLease: AutoCloseable?, transient: Boolean,admissionKey:String=rule.id, retirementLease:AutoCloseable?=null, triggerEvent:TriggerEvent?=null,reservation:String?=null,feedback:VariableFeedback?=null,originRule:RuleDefinition=rule): String {
        val source=triggerEvent?.let { TriggerTags.matched(rule,it) }?.let { it.copy(
            triggerIds=java.util.Collections.unmodifiableList(ArrayList(it.triggerIds)),
            triggerTags=java.util.Collections.unmodifiableList(ArrayList(it.triggerTags))) }
        val initial = ExecutionRecord(id=reservation ?: java.util.UUID.randomUUID().toString(),ruleId = rule.id, ruleName = rule.name, environment = environment, actualProcess = host.process, uid = host.uid, triggerEvent=source)
        fun reject(status:RunStatus, error:String?):String {
            val reserved = synchronized(lifecycle) {
                reservation != null && busy[admissionKey] == initial.id && pendingAdmissions.containsKey(initial.id)
            }
            releaseUnstarted(initial, null, executionLease, retirementLease, admissionKey, admittedRun=reserved)
            if(status==RunStatus.SKIPPED)dropped.incrementAndGet()
            store(initial.copy(status=status,error=error));return initial.id
        }
        val unavailable = unavailableReason()
        if (unavailable != null) return reject(RunStatus.UNAVAILABLE,unavailable)
        val jsAccelerationEnabled = try { host.snapshot().runtime.jsAccelerationEnabled } catch (error:Exception) {
            return reject(RunStatus.UNAVAILABLE,error.message)
        }
        val admission=synchronized(lifecycle) {
            val reason = unavailableReason()
            when {
                reason != null -> RunStatus.UNAVAILABLE to reason
                feedback?.cancelled==true -> RunStatus.CANCELLED to "变量反馈已取消"
                reservation!=null -> {
                    val pending=pendingAdmissions[reservation]
                    if(busy[admissionKey]!=reservation || pending==null || pending.cancelled) RunStatus.CANCELLED to "变量事件执行占位已取消或失效"
                    else { pending.feedback=feedback;null }
                }
                busy.containsKey(admissionKey) -> RunStatus.SKIPPED to "SkipNew：已有执行"
                admitted.get()>=32 -> RunStatus.SKIPPED to "引擎已有 32 个在途执行"
                else -> { busy[admissionKey]=initial.id;admitted.incrementAndGet();pendingAdmissions[initial.id]=PendingAdmission(rule.id,feedback=feedback);null }
            }
        }
        if(admission!=null)return reject(admission.first,admission.second)
        var ownedPlan:PreparedRule?=null
        val c = try {
            if(!transient)ownedPlan=synchronized(this){prepared[rule.id]?.takeIf { it.rule == rule }?.retain()}
            if(ownedPlan==null && (transient || WallpaperAction.references(listOf(rule)).isNotEmpty())) ownedPlan=planWork { createPrepared(rule) }
            val scope=host.executionScope()
            require(source==null || scope<0 || source.userId.toLong()==scope){"触发事件所属用户已失效"}
            Control(initial,ownedPlan,scope,jsAccelerationEnabled,admissionKey)
        } catch(error:Throwable) {
            val pending = synchronized(lifecycle) { pendingAdmissions[initial.id] }
            releaseUnstarted(initial, ownedPlan, executionLease, retirementLease, admissionKey, admittedRun=true)
            val cancelled = synchronized(lifecycle) { pending?.cancelled == true || feedback?.cancelled == true || closed.get() }
            retireEnginesIfIdle()
            store(initial.copy(status=if(cancelled)RunStatus.CANCELLED else RunStatus.UNAVAILABLE,error=error.message));return initial.id
        }
        if(feedback!=null)c.token.variableFeedback=feedback
        c.token.variableFeedback.join(rule.id,feedbackEpochs[rule.id])
        c.frame.definition = originRule
        c.executionLease = executionLease
        c.retirementLease = retirementLease
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                lateinit var task:Runnable
                task = Runnable { inExecution {
                    c.queued.remove(task);c.started=true
                    c.segments.incrementAndGet(); c.runners.add(Thread.currentThread())
                    if(c.queueDurationNs == null)c.queueDurationNs=(System.nanoTime()-c.submittedAt).coerceAtLeast(0)
                    try { block.run() }
                    finally {
                        c.runners.remove(Thread.currentThread()); c.segments.decrementAndGet()
                        c.outcome?.let { finish(c,it.first,it.second) }
                        releaseIfStopped(c); Thread.interrupted()
                        while(true) {
                            val next=resumed.poll() ?: break
                            try { pool.execute(next) } catch(_:RejectedExecutionException) { if(pool.isShutdown)Dispatchers.IO.dispatch(EmptyCoroutineContext,next)else if(!resumed.offer(next))Dispatchers.IO.dispatch(EmptyCoroutineContext,next);break }
                        }
                    }
                } }
                c.queued.add(task)
                try { pool.execute(task) }
                catch(_: RejectedExecutionException) {
                    if(c.started && !pool.isShutdown && resumed.offer(task)) return
                    if(!c.started && !c.finished.get()) { dropped.incrementAndGet();c.outcome=RunStatus.SKIPPED to "执行队列已满" }
                    // A cancelled continuation must still run its finally blocks if the pool is closed/full.
                    c.token.cancelled = true
                    context[Job]?.cancel()
                    Dispatchers.IO.dispatch(context,task)
                }
            }
        }
        c.dispatcher = dispatcher
        c.job = CoroutineScope(jobs + dispatcher + ScriptOrigin.coroutineContext()).launch(start = CoroutineStart.LAZY) {
            try {
                c.token.check()
                val reason=unavailableReason()
                if(reason != null) c.outcome=RunStatus.UNAVAILABLE to reason
                else execute(c,rule,hook)
            } catch(e:Throwable) { c.outcome=(if(e is CancellationException || e is InterruptedException) RunStatus.CANCELLED else RunStatus.FAILED) to e.message }
        }
        val accepted = synchronized(lifecycle) {
            val pending = pendingAdmissions.remove(initial.id)
            if (closed.get() || pending?.cancelled == true || c.token.variableFeedback.cancelled) false else { active[initial.id] = c; true }
        }
        if (!accepted) {
            finish(c, RunStatus.CANCELLED, interrupt = true)
            return initial.id
        }
        store(initial)
        c.job.invokeOnCompletion { cause ->
            val outcome=c.outcome ?: (if(cause is CancellationException)RunStatus.CANCELLED else if(cause!=null)RunStatus.FAILED else RunStatus.SUCCESS) to cause?.message
            finish(c,outcome.first,outcome.second)
        }
        c.job.start()
        return initial.id
    }
    private suspend fun execute(c: Control, rule: RuleDefinition, hook: Map<String, Any?>) {
        host.checkScope(c.scope)
        val bindings = HashMap<String, Any?>()
        val log: (String) -> Unit = { if (!c.finished.get()) {
            if (c.logs.size < 16) c.logs.add(it.take(512))
            c.detail.append("日志", it, kind = "log")
        } }
        bindings["context"] = host.context
        // Callback steps are engine-owned execution metadata, not script input. Keep them
        // out of both the top-level bindings and the nested hook snapshot. User data still
        // passes through FlowSnapshot's data-only isolation checks.
        val executionValues = if(hook.containsKey("__hukori_notification_steps")) hook - "__hukori_notification_steps" else hook
        val executionHook = EventContextBindings.forExecution(rule, c.initial.triggerEvent, executionValues)
        bindings.putAll(executionHook)
        if(hook.containsKey("__hukori_notification_steps")) {
            bindings["__hukori_arguments"]=hook["__hukori_notification_arguments"]
            @Suppress("UNCHECKED_CAST") (hook["__hukori_notification_arguments"] as? Map<String,Any?>)?.forEach { (key,value)->bindings["argOf$$key"]=value }
        }
        val localRegistry=VariableRegistry()
        rule.locals.forEach { (name,value)->localRegistry.define(localRegistry.global,name,value) }
        bindings["__hukori_locals"]=localRegistry
        rule.locals.forEach { (name, value) -> bindings["localVarOf$$name"] = value.value() }
        rule.parameters.forEach { (name, value) -> bindings["argOf$$name"] = value }
        val compatibility = ShortXBridge(host) { run(it) }
        val variables=host.variables?.let{ScriptVariables(it,it.command(rule),host,c.scope)}
        bindings["hook"] = java.util.Collections.unmodifiableMap(HashMap(executionHook))
        val api = HukoriScriptApi(c.token, log, hook["__hukori_event"] as? Map<String, Any?> ?: emptyMap(),variables=variables,
            compatibility=compatibility,applicationData=host.data,checkScope={ if(c.scope>=0)host.checkScope(c.scope) })
        bindings["hukori"] = api
        bindings["shortx"] = api
        bindings["console"] = HukoriConsole(log)
        try {
            @Suppress("UNCHECKED_CAST") val notificationSteps=hook["__hukori_notification_steps"] as? List<DialogActionStep>
            if(notificationSteps!=null) {
                actionBoundary(c.frame, nested = false) { root -> executeCallbackList(c, notificationSteps, bindings, root, true) }
                c.outcome=(if(c.hadError)RunStatus.FAILED else RunStatus.SUCCESS) to null
                return
            }
            // Prepare shared builtins before starting any node deadline or performance sample.
            if (c.plan?.hasJs ?: NodeTree.executable(rule.conditions + rule.actions).any { it.enabled && it.provider.isEmpty() && it.language == Language.JS }) js.prepareEnvironment(c.token)
            val matched=conditionList(c,rule.conditions,rule.conditionMode,bindings,c.frame,emptyMatches=true)
            if (!matched) { c.outcome=RunStatus.NOT_MATCHED to null;return }
            c.hadError = false
            actionBoundary(c.frame, nested = false) { frame ->
                executeBlockContents(c,FlowBlock(rule.actions),bindings,frame)
            }
            c.token.check()
            c.outcome=(if(c.hadError)RunStatus.FAILED else RunStatus.SUCCESS) to if(c.hadError)"部分动作失败，已继续后续动作" else null
        } catch (e: Throwable) {
            c.outcome=when(e) { is DeadlineExceeded -> RunStatus.TIMED_OUT; is CapabilityUnavailable -> RunStatus.UNAVAILABLE; is CancellationException, is InterruptedException -> RunStatus.CANCELLED; else -> RunStatus.FAILED } to (e.message ?: e.javaClass.name)
        } finally { try { localRegistry.close() } finally { api.detach();(bindings["console"] as? HukoriConsole)?.detach();bindings.clear();c.frame.token.nativeSamples.clear();c.temporaryFlows.clear();c.domains.clear() } }
    }
    @OptIn(InternalCoroutinesApi::class)
    private suspend fun step(c: Control, node: ScriptNode, condition: Boolean, bindings: MutableMap<String, Any?>, parent:Frame=c.frame): Any? {
        val frame=parent.child()
        frame.token.commandOwner=frame.owner
        frame.token.commandDefinition=frame.definition
        val previousDeadline=frame.token.deadlineNanos
        host.checkScope(c.scope)
        frame.token.check(); if (c.finished.get()) throw CancellationException()
        bindVariableAliases(node,bindings,frame)
        val start = System.nanoTime()
        val recording = bindings["__hukori_wait_evaluation"] != true
        frame.token.deadlineNanos = minOf(previousDeadline,if (node.timeoutMs > 0) start + TimeUnit.MILLISECONDS.toNanos(node.timeoutMs) else Long.MAX_VALUE)
        val parentCancellation=parent.token.onCancellation { frame.token.cancelled=true }
        val invocationJob=currentCoroutineContext().job
        val jobCancellation=invocationJob.invokeOnCompletion(onCancelling=true,invokeImmediately=true) { if(it!=null)frame.token.cancelled=true }
        val expired=AtomicBoolean()
        val complete = AtomicBoolean()
        val watchdog = if(frame.token.deadlineNanos < previousDeadline) timer.schedule({
            if(complete.compareAndSet(false,true) && !c.finished.get()) {
                expired.set(true)
                c.steps.add(StepRecord(node.id,node.language,condition,RunStatus.TIMED_OUT,TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start),error="执行超时",branchPath=frame.path))
                finish(c,RunStatus.TIMED_OUT,"节点执行超时",interrupt=true)
            }
        },(frame.token.deadlineNanos-System.nanoTime()).coerceAtLeast(0),TimeUnit.NANOSECONDS) else null
        var permit=false
        var diagnosticSource = node.source
        var executionDuration: Long? = null
        var executionThread = ""
        var stopTarget: ActionBoundary? = null
        val receipt = if (recording && node.provider in DeviceAppControls.batchActions) {
            val label = ContextOutputNames.effective(node.outputKey.ifBlank { "result" }, node.contextKeyOverrides)
            c.detail.beginBatch(label, node.id)
        } else null
        frame.token.applicationBatchReceipt = receipt
        var batchOutputRecorded = false
        try {
            if(!condition) { parent.token.applicationSamples=ConcurrentHashMap();frame.token.applicationSamples=parent.token.applicationSamples }
            frame.token.nativeCondition = condition && node.provider.isNotEmpty()
            if(frame.token.nativeCondition)frame.token.nativeSamples.putAll(parent.token.nativeSamples)
            else parent.token.nativeSamples.clear()
            val container=node.provider in FlowCapabilities.providers || node.provider in ExecutionDomains.providers || node.provider == ControlCapabilities.WAIT
            if(!container) { c.leafPermits.acquire();permit=true }
            @Suppress("UNCHECKED_CAST")
            val observed = if (condition) (bindings[EventConditionWaiter.SAMPLES] as? Map<String, ObservedCondition>)?.get(node.id) else null
            val value = if (observed != null) {
                observed.matches(node, RuntimeInputReferences(host, bindings, frame.owner))
            } else if(node.provider in ExecutionDomains.providers) {
                val spec=(if(frame.owner==c.initial.ruleId)c.plan?.domains?.get(node.id)else null) ?: c.domains.computeIfAbsent("${frame.owner}:${node.id}") { ExecutionDomains.parse(node).also { ExecutionDomains.validate(node,it) } }
                frame.strategy=spec.execution
                if(node.provider==ExecutionDomains.ACTION) {
                    executeBlock(c,FlowBlock(spec.actions),bindings,frame)
                    mapOf("execution" to spec.execution.name,"count" to spec.actions.count { it.enabled })
                } else domainCondition(c,spec.condition,bindings,frame)
            } else if (node.provider == ControlCapabilities.STOP) {
                require(!condition)
                val scope = ControlCapabilities.stopScope(node)
                stopTarget = when (scope) {
                    StopScope.CURRENT -> frame.boundary
                    StopScope.PARENT -> frame.boundary.parent ?: frame.boundary
                    StopScope.ROOT -> generateSequence(frame.boundary) { it.parent }.last()
                }
                mapOf("scope" to scope.name, "reason" to "STOPPED")
            } else if (node.provider == ControlCapabilities.WAIT) {
                require(!condition)
                executeWait(c, node, bindings, frame)
            } else if(container) {
                if(c.firstActionStartedAt==null)c.firstActionStartedAt=System.currentTimeMillis()
                val began=executionClock()
                val plan=if(frame.owner==c.initial.ruleId)c.plan?.flows?.get(node.id) else null
                val flow=plan ?: c.temporaryFlows.computeIfAbsent("${frame.owner}:${node.id}") { PreparedFlow(node) }
                executeFlow(c,node,flow,bindings,frame).also { executionDuration=(executionClock()-began).coerceAtLeast(0);executionThread=Thread.currentThread().name }
            } else if (node.provider.isNotEmpty()) {
                frame.token.check()
                executionThread = Thread.currentThread().name
                if(!condition && c.firstActionStartedAt == null) c.firstActionStartedAt = System.currentTimeMillis()
                val began = executionClock()
                val dispatched = interruptible(frame.token) { VariableInvocation.enter(VariableInvocation.Frame(frame.owner,c.scope,frame.token,node.language)) {
                    val compiled = c.scripts[node.id]
                    if(compiled != null && frame.owner == c.initial.ruleId) compiled.execute(bindings,frame.token) else handlers.execute(node.handlerId,node,bindings,frame.token)
                } }
                executionDuration = (executionClock() - began).coerceAtLeast(0)
                // Suspending releases the worker, not the in-flight leaf budget.
                // Event waits are containers and already skip leaf acquisition above.
                if(dispatched is PendingAction) dispatched.await() else dispatched
            } else {
            val settings = host.snapshot().runtime
            check(if (node.language == Language.SHELL) settings.shellEnabled else settings.scriptsEnabled) { "脚本引擎未启用" }
            // Preserve the selected coroutine dispatcher and wait for its real execution.
            // Token cancellation must target the thread executing the script, not its waiter.
            val value = host.onThreadSuspending(node.thread, frame.token) { inExecution { interruptible(frame.token) {
                c.activeScripts.incrementAndGet()
                try { ScriptOrigin.run {
                    frame.token.check()
                    executionThread = Thread.currentThread().name
                    val environmentBindings = HashMap(bindings)
                    if (node.language == Language.MVEL) host.handles().forEach { (name, handle) ->
                        check(environmentBindings[name] == null) { "Dup handle name: $name" }
                        environmentBindings[name] = handle
                    }
                    val inputSource=RuntimeInputReferences(host,bindings,frame.owner)
                    val parameters = node.boundParameters.mapValues { (_,value) ->
                        if(value is kotlinx.serialization.json.JsonPrimitive && value.isString) InputReferences.resolve(value.content,inputSource).value else CapabilityRules.plain(value)
                    }
                    val event = (bindings["hukori"] as? HukoriScriptApi)?.event.orEmpty()
                    environmentBindings["hukori"] = (bindings["hukori"] as HukoriScriptApi).withParameters(parameters)
                    environmentBindings["shortx"] = environmentBindings["hukori"]
                    val expanded=ContextTemplates.inflate(node.source,environmentBindings,node.language!=Language.SHELL)
                    val source=if(node.language == Language.SHELL && (parameters.isNotEmpty() || event.isNotEmpty())) {
                        fun quote(v:String) = "'" + v.replace("'", "'\"'\"'") + "'"
                        // A subshell gives each invocation its own environment, including pooled/root sessions.
                        "( export HUKORI_PARAMS_JSON=" + quote(ShellInputParameters.encode(parameters)) +
                            " HUKORI_EVENT_JSON=" + quote(bindings["__hukori_event_json"] as? String ?: "{}") + ";\n" + expanded + "\n)"
                    } else expanded
                    diagnosticSource = source
                    val compiled=c.scripts[node.id]?.takeIf { source==node.source && frame.owner==c.initial.ruleId }
                    if(!condition && c.firstActionStartedAt == null) c.firstActionStartedAt = System.currentTimeMillis()
                val began = executionClock()
                    try {
                        VariableInvocation.enter(VariableInvocation.Frame(frame.owner,c.scope,frame.token,node.language)) {
                            if(compiled != null && node.language != Language.SHELL) compiled.execute(environmentBindings,frame.token)
                            else handlers.execute(node.handlerId,node.copy(source=source),environmentBindings,frame.token)
                        }
                    } finally {
                        // Shell measures in its own executor, after remote/session queues.
                        if (node.language != Language.SHELL) executionDuration = (executionClock() - began).coerceAtLeast(0)
                    }
                } } finally { c.activeScripts.decrementAndGet(); releaseIfStopped(c) }
            } } }
            value
            }
            if (value is ShellResult) executionDuration = value.executionDurationNs
            if(permit){c.leafPermits.release();permit=false}
            frame.token.check()
            completeStep(c,node,condition,bindings,frame,value,container,start,executionDuration,executionThread,complete,recording)
            batchOutputRecorded = true
            if(value is DialogResult) {
                if(permit){c.leafPermits.release();permit=false}
                frame.callbackDepth++
                try {
                    // A script may return DialogResult while already on its selected worker.
                    // Callback preparation and native children belong to the engine dispatcher.
                    if(currentCoroutineContext()[ContinuationInterceptor]===c.dispatcher)
                        executeCallbacks(c,value.callbacks,bindings,frame)
                    else withContext(c.dispatcher) { executeCallbacks(c,value.callbacks,bindings,frame) }
                } finally { frame.callbackDepth-- }
            }
            stopTarget?.let { throw ActionStop(it) }
            return value
        } catch (caught: Throwable) {
            if (caught is ActionStop) throw caught
            val e=if(expired.get()) DeadlineExceeded() else caught
            if (!c.finished.get() && e is ApplicationActionFailure) {
                val partial = ContextOutputNames.project(mapOf(node.outputKey.ifBlank { "result" } to e.output), node.contextKeyOverrides)
                bindings.putAll(partial)
                partial.forEach { (key, value) -> c.detail.append(key, ApplicationActionResults.display(value), node.id, "output") }
                batchOutputRecorded = true
            }
            recordStepFailure(c,node,condition,frame,e,start,diagnosticSource,executionDuration,executionThread,complete)
            throw e
        } finally {
            if (receipt != null) {
                c.detail.endBatch(receipt, keepPartial = !batchOutputRecorded)
                frame.token.applicationBatchReceipt = null
            }
            (bindings["hukori"] as? HukoriScriptApi)?.releaseSql(frame.token);if(permit)c.leafPermits.release();watchdog?.cancel(false);jobCancellation.dispose();parentCancellation.close();if(frame.token.nativeCondition && !frame.token.cancelled){parent.token.nativeSamples.clear();parent.token.nativeSamples.putAll(frame.token.nativeSamples)};frame.token.nativeSamples.clear() }
    }
    // Keep non-suspending presentation work outside the coroutine state machine.
    // Completion, cancellation and output publication retain their original ordering.
    private fun bindVariableAliases(node:ScriptNode,bindings:MutableMap<String,Any?>,frame:Frame) {
        variableAliases.findAll(node.source).forEach { match ->
            val key=match.value;val name=key.substringAfter('$')
            val registry=host.variables
            val value=when {
                key.startsWith("globalVarOf")->if(registry!=null)ObservedCells.cell(registry,registry.global,name,bindings)?.definition else host.snapshot().globals[name]
                key.startsWith("localVarOf")->(bindings["__hukori_locals"] as? VariableRegistry)?.let{ObservedCells.cell(it,it.global,name,bindings)?.definition}
                else->registry?.let { ObservedCells.cell(it,it.space(frame.owner),name,bindings)?.definition }
            }
            val arguments=bindings["__hukori_arguments"] as? Map<*,*>
            if(key.startsWith("argOf$") && arguments?.containsKey(name)==true)bindings[key]=arguments[name]
            else if(value!=null)bindings[key]=value.value()else bindings.remove(key)
        }
    }
    private fun completeStep(c:Control,node:ScriptNode,condition:Boolean,bindings:MutableMap<String,Any?>,
        frame:Frame,value:Any?,container:Boolean,start:Long,executionDuration:Long?,executionThread:String,complete:AtomicBoolean,recording:Boolean) {
        val originalOutput: Map<String, Any?> = if(value is HukoriNetworkActionResult)value.outputs(node.outputKey) else if(value is DialogResult)value.outputs(node.outputKey) else if(node.provider.isNotEmpty())mapOf(node.outputKey.ifBlank{if(node.provider in ExecutionDomains.providers)"scopeResult" else if(node.provider in FlowCapabilities.providers)"flowResult" else if(node.provider in InputActions.providers || node.provider == KeyChordAction.PROVIDER)"inputResult" else if(node.provider in GestureCapabilities.actions)"gestureResult" else if(node.provider in SensorCapabilities.actions)"sensorResult" else "result"} to value) else when(node.language) {
            Language.JS -> mapOf(node.outputKey.ifBlank { "jsRet" } to value)
            Language.MVEL -> mapOf(node.outputKey.ifBlank { "mvelRet" } to value)
            Language.SHELL -> (value as ShellResult).let { mapOf("shellCode" to it.code, node.outputKey.ifBlank { "shellOut" } to it.out, "shellErr" to it.err, "shellTruncated" to it.truncated) }
        }
        val output = ContextOutputNames.project(originalOutput, node.contextKeyOverrides)
        if (condition && node.provider.isEmpty() && node.language == Language.MVEL && value !is Boolean) error("MVEL 条件必须返回 Boolean")
        if (complete.compareAndSet(false, true)) {
            bindings.putAll(output)
            val loggedOutput = if(value is HukoriNetworkActionResult)ContextOutputNames.project(value.redacted(originalOutput),node.contextKeyOverrides)else if(value is DialogResult)ContextOutputNames.project(value.redacted(originalOutput), node.contextKeyOverrides)else output
            val truncatedKey = ContextOutputNames.effective("shellTruncated", node.contextKeyOverrides)
            val errorKey = ContextOutputNames.effective("shellErr", node.contextKeyOverrides)
            if(recording)loggedOutput.filterKeys { value !is ShellResult || it != truncatedKey }.forEach { (key, v) ->
                c.detail.append(key, if(node.provider in ApplicationActions.providers || node.provider in DeviceAppControls.actions)ApplicationActionResults.display(v) else if(value is DialogResult)InputReferences.render(v) else if (v is String) v else safeDisplay(v), node.id, if (value is ShellResult && key == errorKey) "error" else "output")
            }
            if (value is ShellResult && value.truncated) c.detail.markTruncated()
            if(recording)c.steps.add(StepRecord(node.id, node.language, condition, RunStatus.SUCCESS,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), loggedOutput.mapValues { (if(node.provider in ApplicationActions.providers || node.provider in DeviceAppControls.actions)ApplicationActionResults.display(it.value)else if(value is DialogResult)InputReferences.render(it.value)else safeDisplay(it.value)).take(384) }, executionThread = executionThread, channel = (if(node.provider.isNotEmpty()) "原生 · ${node.provider}" else host.executionChannel(node)) + if(value is ShellResult && value.launchProcess.isNotEmpty()) " · ${value.launchProcess} UID ${value.launchUid}" else "", executionDurationNs = executionDuration, componentId = node.component?.id.orEmpty(), componentVersion = node.component?.version ?: 0, sourceDigest = ScriptDiagnostics.fingerprint(node.source),
                actualProcess = if (value is ShellResult) value.launchProcess else host.process,
                actualUid = if (value is ShellResult) value.executionUid else host.uid, branchPath=frame.path))
            if(recording)store(c.initial.copy(steps = c.steps.toList(), logs = c.logs.toList(), detailAvailable = true, firstActionStartedAt=c.firstActionStartedAt))
        } else throw CancellationException()
    }
    private fun recordStepFailure(c:Control,node:ScriptNode,condition:Boolean,frame:Frame,error:Throwable,start:Long,
        diagnosticSource:String,executionDuration:Long?,executionThread:String,complete:AtomicBoolean) {
        val e=error
        if (!c.finished.get()) c.detail.append("错误", e.message ?: e.javaClass.name, node.id, "error")
        if (complete.compareAndSet(false, true)) c.steps.add(StepRecord(node.id, node.language, condition,
            when(e) { is DeadlineExceeded -> RunStatus.TIMED_OUT; is CapabilityUnavailable -> RunStatus.UNAVAILABLE; is CancellationException, is InterruptedException -> RunStatus.CANCELLED; else -> RunStatus.FAILED },
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), error = (e.message ?: e.javaClass.name).take(512),
            componentId = node.component?.id.orEmpty(), componentVersion = node.component?.version ?: 0, sourceDigest = ScriptDiagnostics.fingerprint(node.source), diagnostic = if (diagnosticSource == node.source) ScriptDiagnostics.runtime(e) else null,
            executionThread = executionThread, executionDurationNs = executionDuration, actualProcess = host.process, actualUid = if (node.provider.isEmpty() && node.language == Language.SHELL) -1 else host.uid, branchPath=frame.path))
    }
    private suspend fun executeWait(c: Control, node: ScriptNode, bindings: MutableMap<String, Any?>, frame: Frame): Any {
        ControlCapabilities.validate(node, template = false)
        val clock = host.waitClock ?: object : WaitClock {
            override fun elapsedMillis() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
            override fun at(elapsedMillis: Long, callback: () -> Unit): AutoCloseable {
                val task = timer.schedule(callback, (elapsedMillis - this.elapsedMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                return AutoCloseable { task.cancel(false) }
            }
        }
        val local = HashMap(bindings)
        local["__hukori_wait_evaluation"] = true
        val began = clock.elapsedMillis()
        try {
            return EventConditionWaiter(host, clock, frame.owner, "${c.initial.id}:${node.id}", frame.token, local, idle = {
                // A suspended wait must not retain the trigger's admission wake lease.
                c.executionLease?.close()
            }) {
                if (!c.finished.get()) {
                    c.steps.add(StepRecord(node.id, node.language, false, RunStatus.TIMED_OUT, clock.elapsedMillis() - began,
                        error = "等待条件超时", branchPath = frame.path))
                    finish(c, RunStatus.TIMED_OUT, "等待条件超时", interrupt = true)
                }
            }.await(ControlCapabilities.parseWait(node)) { group ->
                frame.token.nativeSamples.clear();frame.token.applicationSamples=ConcurrentHashMap()
                flowCondition(c, group, local, frame)
            }
        } finally { local.clear(); frame.token.nativeSamples.clear() }
    }
    private suspend fun actionBoundary(parent: Frame, nested: Boolean = true, block: suspend (Frame) -> Unit) {
        val boundary = if (nested) ActionBoundary(parent.boundary) else parent.boundary
        val frame = Frame(parent.token, parent.owner, ArrayList(parent.callStack), parent.callbackDepth, parent.path, parent.strategy, boundary, parent.definition)
        try { coroutineScope { block(frame) } }
        catch (signal: ActionStop) { if (signal.boundary !== boundary) throw signal }
    }
    @Suppress("UNCHECKED_CAST") private fun hookEvent(bindings:Map<String,Any?>) = bindings["__hukori_event"] as? Map<String,Any?> ?: emptyMap()
    private suspend fun executeCallbacks(c: Control, callbacks: List<DialogActionStep>, bindings: MutableMap<String,Any?>, frame:Frame=c.frame,strictArguments:Boolean=false) {
        require(frame.callStack.size + frame.callbackDepth + frame.path.size/2 <= DialogCapabilities.MAX_DEPTH) { "指令嵌套超过 16 层" }
        actionBoundary(frame) { callbackFrame -> executeCallbackList(c, callbacks, bindings, callbackFrame, strictArguments) }
    }
    private suspend fun executeCallbackList(c: Control, callbacks: List<DialogActionStep>, bindings: MutableMap<String,Any?>, frame:Frame, strictArguments:Boolean) {
        if(frame.strategy==FlowExecution.PARALLEL && callbacks.size>1) {
            isolated(c,callbacks,bindings,frame,{ it.node?.id ?: it.commandId },{ null }) { callback,child,childFrame ->
                executeCallback(c,callback,child,childFrame,strictArguments)
            }
        } else for(callback in callbacks) executeCallback(c,callback,bindings,frame,strictArguments)
    }
    private suspend fun executeCallback(c:Control,callback:DialogActionStep,bindings:MutableMap<String,Any?>,frame:Frame,strictArguments:Boolean) {
            frame.token.check(); host.checkScope(c.scope)
            callback.node?.let { node ->
                if(node.enabled) try { step(c,node,false,bindings,frame) }
                catch(e:Throwable) {
                    if(e is ActionStop || e is CancellationException || e is DeadlineExceeded || c.finished.get() || !node.continueOnError)throw e
                    c.hadError=true
                    c.detail.append("子动作失败",e.message ?: e.javaClass.name,node.id,"error")
                }
            } ?: run {
                require(callback.commandId !in frame.callStack) { "不允许循环调用指令" }
                val command = host.data?.executableRule(callback.commandId) ?: host.snapshot().rules.find { it.id == callback.commandId } ?: error("绑定指令不存在")
                require(command.isCommand) { "只能绑定一键指令" }; Wire.validateRuleForRuntime(command)
                val targetParameters=command.parameters.keys+command.commandParameters.keys
                require(!strictArguments || callback.arguments.keys.all { it in targetParameters }) { "绑定指令的参数已修改或删除" }
                val child = HashMap(bindings)
                child.keys.filter { it.startsWith("localVarOf$") || it.startsWith("argOf$") || it.startsWith("__hukori_") }.toList().forEach(child::remove)
                val registry=VariableRegistry()
                command.locals.forEach { (name,value) -> registry.define(registry.global,name,value);child["localVarOf$$name"]=value.value() }
                child["__hukori_locals"]=registry
                val source=RuntimeInputReferences(host,bindings,frame.owner)
                command.parameters.forEach { (name,value) -> child["argOf$$name"]=value }
                command.commandParameters.forEach { (name,value) -> child["argOf$$name"]=value.value() }
                callback.arguments.forEach { (name,value) -> child["argOf$$name"]=if(value is kotlinx.serialization.json.JsonPrimitive && value.isString)InputReferences.resolve(value.content,source).value else CapabilityRules.plain(value) }
                if(strictArguments)callback.arguments.keys.forEach { name->
                    val argument=child["argOf$$name"]
                    val expected=command.commandParameters[name]
                    if(expected!=null)VariableValues.encode(VariableKind.of(expected),argument)
                    else require(argument is String) { "指令参数 $name 需要文本" }
                }
                child["__hukori_arguments"] = child.filterKeys { it.startsWith("argOf$") }.mapKeys { it.key.substringAfter('$') }
                val childApi=HukoriScriptApi(frame.token,{ text -> c.detail.append("子指令日志",text,kind="log") },
                    hookEvent(bindings),variables=host.variables?.let { ScriptVariables(it,it.command(command),host,c.scope) },
                    compatibility=ShortXBridge(host){run(it)},applicationData=host.data,checkScope={ if(c.scope>=0)host.checkScope(c.scope) })
                child["hukori"]=childApi;child["shortx"]=childApi
                val parent=frame.owner;val parentDefinition=frame.definition;frame.owner=command.id;frame.definition=command;frame.callStack.add(command.id)
                try {
                    val images=NodeTree.executable(command.conditions+command.actions).mapNotNull(WallpaperAction::reference).toSet()
                    if(images.isNotEmpty()) frame.token.ownUntilExecutionEnds(interruptible(frame.token) { host.retainImageAssets(images) })
                    frame.token.nativeSamples.clear()
                    frame.token.applicationSamples=ConcurrentHashMap()
                    val matched=conditionList(c,command.conditions,command.conditionMode,child,frame,emptyMatches=true)
                    if(matched) executeBlock(c,FlowBlock(command.actions),child,frame)
                    callback.returns.forEach { (from,to) -> bindings[to]=ReferencePaths.binding(child,from)?.value }
                } finally { frame.callStack.removeAt(frame.callStack.lastIndex);frame.owner=parent;frame.definition=parentDefinition;childApi.detach();registry.close();child.clear() }
            }
    }
    private fun <T> interruptible(token:RunToken,block:()->T):T {
        val gate=Any()
        var runner:Thread?=Thread.currentThread()
        val lease=token.onCancellation { synchronized(gate) { runner?.interrupt() } }
        try { token.check();return block() }
        finally { synchronized(gate){runner=null};lease.close() }
    }
    private fun matches(node:ScriptNode,value:Any?):Boolean =
        if(node.provider==ExecutionDomains.CONDITION)value as? Boolean ?: error("执行域条件必须返回 Boolean")
        else handlers.matches(node.handlerId,value)

    private suspend fun conditionList(c:Control,nodes:List<ScriptNode>,mode:ConditionMode,bindings:MutableMap<String,Any?>,frame:Frame,emptyMatches:Boolean=false):Boolean {
        val active=nodes.filter { it.enabled }
        if(active.isEmpty())return emptyMatches || mode==ConditionMode.ALL
        suspend fun evaluate(node:ScriptNode,values:MutableMap<String,Any?>,context:Frame)=
            matches(node,step(c,node,true,values,context)).let { if(node.invert)!it else it }
        if(frame.strategy==FlowExecution.PARALLEL) {
            val results=isolated(c,active,bindings,frame,{it.id},{it}) { node,values,context -> evaluate(node,values,context) }
            return if(mode==ConditionMode.ALL)results.all{it}else results.any{it}
        }
        var result=mode==ConditionMode.ALL
        sequential(active) { node ->
            result=evaluate(node,bindings,frame)
            if(mode==ConditionMode.ALL)result else !result
        }
        return result
    }
    private fun activeCondition(g:FlowCondition):Boolean=g.node?.enabled ?: g.children.any(::activeCondition)
    private suspend fun domainCondition(c:Control,g:FlowCondition,bindings:MutableMap<String,Any?>,frame:Frame):Boolean {
        // Preserve ordinary flow's disabled-root identity, including legacy leaf roots.
        if(g.node?.enabled==false)return g.mode==ConditionMode.ALL
        val value=g.node?.let { node ->
            matches(node,step(c,node,true,bindings,frame)).let { if(node.invert)!it else it }
        } ?: run {
            val active=g.children.filter(::activeCondition)
            if(frame.strategy==FlowExecution.PARALLEL) {
                val results=isolated(c,active,bindings,frame,{it.id},{it.node}) { child,values,context -> domainCondition(c,child,values,context) }
                if(g.mode==ConditionMode.ALL)results.all{it}else results.any{it}
            } else {
                var result=g.mode==ConditionMode.ALL
                for(child in active) {
                    frame.token.check();result=domainCondition(c,child,bindings,frame)
                    if(g.mode==ConditionMode.ALL && !result || g.mode==ConditionMode.ANY && result)break
                }
                result
            }
        }
        return if(g.invert)!value else value
    }
    private suspend fun flowCondition(c:Control,g:FlowCondition,bindings:MutableMap<String,Any?>,frame:Frame,flow:PreparedFlow?=null):Boolean =
        domainCondition(c,g,bindings,frame)
    private fun flowValue(value:JsonElement,bindings:Map<String,Any?>,owner:String):Any? = when(value) {
        is JsonArray -> value.map { flowValue(it,bindings,owner) }
        is JsonPrimitive -> if(!value.isString) CapabilityRules.plain(value) else {
            val text=value.content
            val result=InputReferences.resolve(text,RuntimeInputReferences(host,bindings,owner))
            if(InputReferences.mayReference(text) && !result.wholeReference && result.value==text &&
                (text.startsWith("{") && text.endsWith("}") || InputReferences.Kind.entries.drop(1).any { text.startsWith(it.prefix) })) error("未找到分支输入引用：$text")
            result.value
        }
        else -> CapabilityRules.plain(value)
    }
    private suspend fun executeFlow(c:Control,node:ScriptNode,flow:PreparedFlow,bindings:MutableMap<String,Any?>,frame:Frame):Any {
        require(frame.path.size/2 + frame.callStack.size + frame.callbackDepth<=16) { "指令嵌套超过 16 层" }
        if(flow.isApplicationSet) {
            val data=host.data ?: throw CapabilityUnavailable("当前运行环境不支持应用集遍历")
            val id=flow.spec.applicationSetId
            val applications=interruptible(frame.token) {
                data.applicationSetMembers(id) { frame.token.check();if(frame.token.executionScope>=0)host.checkScope(frame.token.executionScope) }.also {
                    require(it.size<=ApplicationSetCapabilities.MAX_INSTALLED_APPLICATIONS) { "应用集成员超过遍历上限" }
                }
            }
            val body=flow.spec.branches.single().block
            val keys=listOf("applicationSetId","applicationPackage","applicationLabel","applicationUserId","applicationIndex","applicationCount","applicationUserSerial","applicationTarget")
            val previous=keys.associateWith { key -> (key in bindings) to bindings[key] }
            try {
                applications.forEachIndexed { index,application ->
                    frame.token.check()
                    if(frame.token.executionScope>=0)host.checkScope(frame.token.executionScope)
                    bindings["applicationSetId"]=id
                    bindings["applicationPackage"]=application.packageName
                    bindings["applicationLabel"]=application.label
                    bindings["applicationUserId"]=application.userId
                    bindings["applicationUserSerial"]=application.profile?.serial
                    bindings["applicationTarget"]=application.profile?.qualify(application.packageName) ?: application.packageName
                    bindings["applicationIndex"]=index
                    bindings["applicationCount"]=applications.size
                    // The fixed member body stays sequential, while retaining its command and stop ancestry.
                    executeBlock(c,body,bindings,Frame(frame.token,frame.owner,ArrayList(frame.callStack),frame.callbackDepth,
                        frame.path+listOf(node.id,"applications:$index"),boundary=frame.boundary,definition=frame.definition))
                    frame.token.check()
                }
            } finally {
                previous.forEach { (key,state) -> if(state.first)bindings[key]=state.second else bindings.remove(key) }
            }
            return mapOf("applicationSetId" to id,"applicationCount" to applications.size)
        }
        val value=if(!flow.isIf && flow.spec.mode==FlowMode.VALUE) flowValue(flow.spec.selector,bindings,frame.owner) else null
        fun branchFrame(id:String)=Frame(frame.token,frame.owner,ArrayList(frame.callStack),frame.callbackDepth,frame.path+listOf(node.id,id),frame.strategy,frame.boundary,frame.definition)
        return flow.dispatch(value,condition={branch ->
            frame.token.nativeSamples.clear();frame.token.applicationSamples=ConcurrentHashMap();flowCondition(c,branch.condition,bindings,branchFrame(branch.id),flow)
        },match={branch,actual ->
            FlowValues.matches(actual,branch.match,flowValue(branch.match.value,bindings,frame.owner),flowValue(branch.match.upper,bindings,frame.owner),flow.patterns[branch.id])
        },block={block,id->executeBlock(c,block,bindings,branchFrame(id))},check=frame.token::check)
    }

    private suspend fun blockStep(c:Control,node:ScriptNode,bindings:MutableMap<String,Any?>,frame:Frame) {
        try { step(c,node,false,bindings,frame) } catch(e:Throwable) {
            if(c.finished.get() || e is ActionStop || e is CancellationException || e is DeadlineExceeded || !node.continueOnError)throw e
            c.hadError=true
        }
    }
    /** Batch only adjacent script leaves with the same affinity. Containers and native
     * actions stay on the engine dispatcher; permits/deadlines remain per leaf. */
    private suspend fun sequential(nodes:List<ScriptNode>,operation:suspend (ScriptNode)->Boolean) {
        var index=0
        while(index<nodes.size) {
            val first=nodes[index]
            var end=index+1
            if(first.provider.isEmpty()) {
                while(end<nodes.size && nodes[end].provider.isEmpty() && nodes[end].thread==first.thread)end++
            }
            if(end-index>1) {
                val proceed=host.scriptSequence(first.thread) {
                    var keepGoing=true
                    while(index<end && keepGoing)keepGoing=operation(nodes[index++])
                    keepGoing
                }
                if(!proceed)return
            } else if(!operation(nodes[index++]))return
        }
    }
    private suspend fun executeBlock(c:Control,block:FlowBlock,bindings:MutableMap<String,Any?>,frame:Frame) {
        actionBoundary(frame) { group -> executeBlockContents(c, block, bindings, group) }
    }
    private suspend fun executeBlockContents(c:Control,block:FlowBlock,bindings:MutableMap<String,Any?>,frame:Frame) {
        val nodes=block.actions.filter { it.enabled }
        if((frame.strategy ?: block.execution)==FlowExecution.SEQUENTIAL) {
            sequential(nodes) { node -> blockStep(c,node,bindings,frame);true };return
        }
        isolated(c,nodes,bindings,frame,{it.id},{it}) { node,child,childFrame -> blockStep(c,node,child,childFrame) }
    }
    private suspend fun <T,R> isolated(c:Control,items:List<T>,bindings:MutableMap<String,Any?>,frame:Frame,label:(T)->String,script:(T)->ScriptNode?,
        operation:suspend (T,MutableMap<String,Any?>,Frame)->R):List<R> {
        if(items.isEmpty())return emptyList()
        val data=FlowSnapshot.data(bindings + ("__hukori_event" to (bindings["hukori"] as? HukoriScriptApi)?.event.orEmpty()),c.snapshotBudget)
        val locals=bindings["__hukori_locals"] as VariableRegistry
        val waiting=bindings["__hukori_wait_evaluation"] == true
        val initialLocals=FlowSnapshot.locals(locals, if(waiting)ObservedCells.localDefinitions(locals,bindings) else emptyMap())
        // Immutable entry bindings are shared, but every branch owns a decoded local
        // registry. Reserve those copies before admitting any child side effect.
        FlowSnapshot.data(initialLocals.mapValues { it.value.value() },c.snapshotBudget,retainedCopies=items.size+1)
        data class ChildResult<R>(val result:R,val output:Map<String,Any?>,val locals:Map<String,VariableValue>,val localWrites:Set<String>)
        suspend fun childResult(item:T):ChildResult<R> {
                val child=FlowBindings().apply { putAll(data) }
                val registry=VariableRegistry()
                val childFrame=frame.child()
                val parentCancellation=frame.token.onCancellation { childFrame.token.cancelled=true }
                @Suppress("UNCHECKED_CAST")
                val event=(data["__hukori_event"] as? Map<String,Any?>).orEmpty()
                val api=HukoriScriptApi(childFrame.token,{ text->c.detail.append("日志",text,label(item),"log") },event,
                    variables=host.variables?.let { ScriptVariables(it,it.space(frame.owner),host,c.scope) },
                    compatibility=ShortXBridge(host){run(it)},applicationData=host.data,checkScope={ if(c.scope>=0)host.checkScope(c.scope) })
                val console=HukoriConsole { text->c.detail.append("日志",text,label(item),"log") }
                try {
                    initialLocals.forEach { (name,v)->registry.define(registry.global,name,v);child["localVarOf$"+name]=v.value() }
                    child["__hukori_locals"]=registry;child["context"]=host.context
                    // All siblings evaluate the same committed event snapshot. These are
                    // engine-owned, immutable per evaluation and never user output data.
                    if(waiting) {
                        child["__hukori_wait_evaluation"]=true
                        child[EventConditionWaiter.SAMPLES]=bindings[EventConditionWaiter.SAMPLES]
                        child[ObservedCells.KEY]=ObservedCells.rebindLocals(locals,registry,bindings)
                    }
                    child["hukori"]=api;child["shortx"]=api;child["console"]=console
                    val localRevisions=registry.snapshot(registry.global).mapValues { it.value.revision }
                    child.tracking=true
                    val result=operation(item,child,childFrame)
                    val localWrites=(localRevisions.keys+registry.names(registry.global)).filter { name->localRevisions[name]!=registry.cell(registry.global,name)?.revision }.toSet()
                    val localOutput=FlowSnapshot.locals(registry).filterKeys { it in localWrites }
                    FlowSnapshot.data(localOutput.mapValues { it.value.value() },c.snapshotBudget)
                    return ChildResult(result,FlowSnapshot.data(child.filterKeys { it in child.writes },c.snapshotBudget),localOutput,localWrites)
                } finally { parentCancellation.close();api.detach();console.detach();child.clear();registry.close();childFrame.token.nativeSamples.clear() }
        }
        // A sole child still owns its snapshot/local registry and publishes only after success.
        // It needs no sibling coroutine. Multiple script leaves start directly on their real
        // dispatcher; native handlers/containers retain the engine dispatcher.
        val results=if(items.size==1)listOf(childResult(items.single())) else coroutineScope {
            items.map { item ->
                val dispatcher=script(item)?.takeIf { it.provider.isEmpty() }?.let { host.scriptDispatcher(it.thread) }
                async(dispatcher ?: EmptyCoroutineContext) { childResult(item) }
            }.awaitAll()
        }
        frame.token.check()
        // Publication happens only after all children succeed, in declaration order.
        results.forEach { result ->
            result.output.forEach { (key,value)->bindings[key]=value }
            result.localWrites.forEach { name ->
                val after=result.locals[name]
                run { if(after==null) {locals.delete(locals.global,name);bindings.remove("localVarOf$"+name)}
                    else {locals.define(locals.global,name,after);bindings["localVarOf$"+name]=after.value()} }
            }
        }
        return results.map { it.result }
    }
    override fun close() {
        val first=synchronized(lifecycle) {
            if(closed.compareAndSet(false,true)) { planWorkers++;true } else false
        }
        if(first) try {
            variableQueue.close()
            val causes = synchronized(lifecycle) {
                active.values.map { it.token.variableFeedback } + pendingAdmissions.values.mapNotNull { it.feedback }
            }
            cancelFeedback(causes.toSet())
            cancelSnapshot()
            textWorker?.close()
            jobs.cancel();pool.shutdown();timer.shutdownNow()
            val plans=synchronized(this) { preparing.clear();prepared.values.toList().also { prepared.clear();manualPrepared.clear() } }
            feedbackEpochs.clear()
            try { releasePlans(plans) } catch(_:Throwable) { /* Retiring plans retain failed script/image leases. */ }
        } finally { synchronized(lifecycle) { preparedReleased=true;planWorkers--;lifecycle.notifyAll() } }
        val (failures, unstarted) = synchronized(lifecycle) {
            stopping.values.filter { it.cleanupFailure != null } to unstartedCleanups.values.toList()
        }
        val rejectedFailures = synchronized(lifecycle) { unstarted.filter { failedCleanup.containsKey(it.initial.id) } }
        if(failures.isNotEmpty() || rejectedFailures.isNotEmpty() || retiringPlans.isNotEmpty())Dispatchers.IO.dispatch(EmptyCoroutineContext,Runnable {
            val runOwned = (failures.mapNotNull { it.plan } + unstarted.mapNotNull { it.plan }).toSet()
            retiringPlans.toList().filter { it !in runOwned }.forEach { plan -> runCatching { plan.retryClose() } }
            failures.forEach { releaseIfStopped(it,retryCleanup=true) }
            rejectedFailures.forEach(::releaseUnstarted)
            retireEnginesIfIdle()
        })
        // Actual preparation, cleanup and execution owners must all retire first.
        retireEnginesIfIdle()
    }
}
