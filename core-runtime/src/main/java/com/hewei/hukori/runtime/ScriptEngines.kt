package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.util.concurrent.CancellationException
import kotlinx.coroutines.asContextElement

class DeadlineExceeded : RuntimeException("执行超时")
class RunToken @JvmOverloads constructor(val jsAccelerationEnabled: Boolean = false, internal val executionResources: ExecutionResources = ExecutionResources()) {
    companion object {
        /** An independently owned operation, bound to the already authorized execution scope. */
        fun forScope(scope: Long): RunToken {
            require(scope >= 0) { "执行域无效" }
            return RunToken().apply { executionScope = scope }
        }
    }
    fun ownUntilExecutionEnds(resource: AutoCloseable) = executionResources.own(resource)
    fun retainUntilExecutionEnds(key: Any, create: () -> AutoCloseable) = executionResources.retain(key, this, create)
    internal var commandOwner: String = ""
    internal var triggerSource: com.hewei.hukori.model.TriggerEvent? = null
    internal var variableFeedback = VariableFeedback()
    val commandId: String get() = commandOwner
    internal var commandDefinition: RuleDefinition? = null
    val commandOrigin: RuleDefinition? get() = commandDefinition
    fun matchesCommand(current: RuleDefinition?): Boolean = current != null && current.enabled && current == commandDefinition
    val executionIdentity: Any get() = executionResources
    var executionScope: Long = -1
        internal set
    internal val nativeSamples = HashMap<Any, Any>()
    // Only detached immutable application samples are shared within one decision.
    var applicationSamples = java.util.concurrent.ConcurrentHashMap<Any, Any>()
        internal set
    internal var nativeCondition = false
    internal var applicationBatchReceipt: ApplicationBatchReceipt? = null
    fun applicationBatchSubmitting(user: Int, identity: Map<String, Any?>) {
        applicationBatchReceipt?.submitting(user, identity)
    }
    fun applicationBatchCompleted(user: Int, row: Map<String, Any?>) {
        applicationBatchReceipt?.completed(user, row)
    }
    private class CancellationListener(callback: () -> Unit) {
        private val callback = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(callback)
        fun notifyCancellation() { callback.getAndSet(null)?.invoke() }
        fun clear() { callback.set(null) }
    }
    // Allocated only for an event wait. Ordinary execution tokens retain no listener collection.
    private var cancellationListeners: MutableSet<CancellationListener>? = null
    @Volatile var cancelled = false
        set(value) {
            val listeners = synchronized(this) {
                field = value
                if(value) cancellationListeners?.toList().also { cancellationListeners = null } else null
            }
            listeners?.forEach { runCatching { it.notifyCancellation() } }
        }
    fun onCancellation(callback: () -> Unit): AutoCloseable {
        val listener = CancellationListener(callback)
        val notify = synchronized(this) {
            if(cancelled) true else {
                val listeners = cancellationListeners ?: LinkedHashSet<CancellationListener>().also { cancellationListeners = it }
                listeners += listener; false
            }
        }
        if(notify) listener.notifyCancellation()
        return AutoCloseable {
            listener.clear()
            synchronized(this) {
                cancellationListeners?.let { it.remove(listener); if(it.isEmpty()) cancellationListeners = null }
            }
        }
    }
    @Volatile var deadlineNanos = Long.MAX_VALUE
    fun check() {
        if (cancelled || variableFeedback.cancelled || Thread.currentThread().isInterrupted) throw CancellationException("执行已取消")
        if (System.nanoTime() >= deadlineNanos) throw DeadlineExceeded()
    }
}
fun interface PreparedScript : AutoCloseable {
    fun execute(bindings: Map<String, Any?>, token: RunToken): Any?
    override fun close() {}
}
interface ScriptEngine { fun evaluate(source: String, bindings: Map<String, Any?>, token: RunToken): Any? }
/** Public reflective API; retained by the library consumer R8 rules. */
class HukoriScriptApi private constructor(private val invocation:Invocation,
    val params:Map<String,Any?>,private val variables:ScriptVariables?,private val compatibility:ShortXBridge?) : HukoriVariablesApi(variables) {
    private class Invocation(@Volatile var token:RunToken?,var log:((String)->Unit)?,var event:Map<String,Any?>,@Volatile var applicationData:RuntimeData?,@Volatile var checkScope:(()->Unit)?) {
        val sql=java.util.IdentityHashMap<RunToken,com.hewei.hukori.sql.SqlApi>()
    }
    @JvmOverloads constructor(token:RunToken,logSink:(String)->Unit,event:Map<String,Any?> = emptyMap(),params:Map<String,Any?> = emptyMap(),
        variables:ScriptVariables? = null,compatibility:ShortXBridge? = null,applicationData:RuntimeData? = null,checkScope:(()->Unit)? = null):
        this(Invocation(token,logSink,event,applicationData,checkScope),params,variables,compatibility)
    val event:Map<String,Any?> get()=invocation.event
    fun withParameters(values:Map<String,Any?>)=HukoriScriptApi(invocation,java.util.Collections.unmodifiableMap(values),variables,compatibility)
    internal fun detach(){ synchronized(invocation) {
        invocation.sql.values.forEach{it.close()};invocation.sql.clear();invocation.token=null;invocation.log=null
        invocation.event=emptyMap();invocation.applicationData=null;invocation.checkScope=null
    } }
    private fun checkApplicationActive() {
        val root = invocation.token ?: error("原执行已结束")
        root.check()
        (VariableInvocation.current()?.token ?: root).check()
        invocation.checkScope?.invoke()
    }
    private fun applicationData():RuntimeData {
        checkApplicationActive()
        return invocation.applicationData ?: error("应用集接口不可用或原执行已结束")
    }
    private fun applicationPackages(value:Any?):List<String> {
        applicationData()
        val raw=DictionaryInputs.unwrap(value)
        if(raw is String) return ApplicationSetCapabilities.packages(raw,allowEmpty=true)
        val rows=when(raw) {
            null -> emptyList()
            is String -> error("unreachable")
            is org.mozilla.javascript.NativeArray -> {
                require(raw.length<=ApplicationSetCapabilities.MAX_ACTION_PACKAGES) { "单次最多处理 ${ApplicationSetCapabilities.MAX_ACTION_PACKAGES} 个应用" }
                (0 until raw.length.toInt()).map { index ->
                    val item=DictionaryInputs.unwrap(raw.get(index,raw))
                    item as? String ?: error("应用包名列表只能包含文本")
                }
            }
            is Iterable<*> -> raw.take(ApplicationSetCapabilities.MAX_ACTION_PACKAGES+1).map { item ->
                DictionaryInputs.unwrap(item) as? String ?: error("应用包名列表只能包含文本")
            }
            is Array<*> -> {
                require(raw.size<=ApplicationSetCapabilities.MAX_ACTION_PACKAGES) { "单次最多处理 ${ApplicationSetCapabilities.MAX_ACTION_PACKAGES} 个应用" }
                raw.map { item -> DictionaryInputs.unwrap(item) as? String ?: error("应用包名列表只能包含文本") }
            }
            else -> error("应用包名需要文本或文本列表")
        }
        return ApplicationSetCapabilities.packages(rows,allowEmpty=true)
    }
    private fun checkedApplicationSetId(id:String):String {
        require(ApplicationReference.set(id) != null) { "应用集 ID 无效" }
        return id
    }
    private fun checkedApplicationPackage(packageName:String):String {
        require(ApplicationReference.validApplication(packageName)) { "应用包名无效" }
        return packageName
    }
    fun getInstalledApplications():List<Map<String,Any?>> = applicationData().installedApplications(::checkApplicationActive).map { app ->
        checkApplicationActive()
        mapOf("packageName" to app.packageName,"label" to app.label,"isSystem" to app.isSystem,"isXposedModule" to app.isXposedModule,"userId" to app.userId,"isInstalled" to app.isInstalled,
            "userSerial" to app.profile?.serial, "applicationTarget" to (app.profile?.qualify(app.packageName) ?: app.packageName))
    }
    fun applicationSets(): List<Map<String, Any?>> {
        val data = applicationData()
        val settings = data.applicationSetSettings(::checkApplicationActive).validate()
        val applications = data.installedApplications(::checkApplicationActive)
        return (ApplicationSetCapabilities.builtins.map { preset ->
            checkApplicationActive()
            mapOf("id" to preset.id, "name" to preset.name, "description" to "",
                "builtIn" to true, "memberCount" to ApplicationSetCapabilities.packageNames(settings, preset.id, applications).size)
        } + settings.sets.map { set ->
            checkApplicationActive()
            mapOf("id" to set.id, "name" to set.name, "description" to set.description,
                "builtIn" to false, "memberCount" to set.packages.size)
        }).also { checkApplicationActive() }
    }
    fun getApplicationSets(): List<Map<String, Any?>> = applicationSets()
    fun applicationSetPackages(id: String): List<String> = getApplicationSetPackages(id)
    fun getApplicationSetPackages(id:String):List<String> = applicationData().applicationSetPackages(checkedApplicationSetId(id),::checkApplicationActive).toList()
    fun getApplicationSetMembers(id:String):List<Map<String,Any?>> = applicationData().applicationSetMembers(checkedApplicationSetId(id),::checkApplicationActive).map { app ->
        checkApplicationActive()
        mapOf("packageName" to app.packageName,"label" to app.label,"isSystem" to app.isSystem,"isXposedModule" to app.isXposedModule,"userId" to app.userId,"isInstalled" to app.isInstalled,
            "userSerial" to app.profile?.serial, "applicationTarget" to (app.profile?.qualify(app.packageName) ?: app.packageName))
    }
    fun applicationSetExists(id:String):Boolean = applicationData().applicationSetExists(checkedApplicationSetId(id),::checkApplicationActive)
    fun applicationSetContains(id:String,packageName:String):Boolean = applicationData().applicationSetContains(checkedApplicationSetId(id),checkedApplicationPackage(packageName),::checkApplicationActive)
    fun applicationInstalled(packageName:String):Boolean = applicationData().applicationInstalled(checkedApplicationPackage(packageName),::checkApplicationActive)
    @JvmOverloads fun createApplicationSet(name: String, description: String = ""): String =
        createApplicationSetWithPackages(name, emptyList<String>(), description)
    @JvmOverloads fun createApplicationSetWithPackages(name: String, packages: Any?, description: String = ""): String {
        require(name.length <= ApplicationSetCapabilities.MAX_NAME_LENGTH) { "应用集名称过长" }
        require(description.length <= ApplicationSetCapabilities.MAX_DESCRIPTION_LENGTH) { "应用集描述过长" }
        val members = applicationPackages(packages)
        val id = java.util.UUID.randomUUID().toString()
        applicationData().mutateApplicationMembers { settings, owner ->
            checkApplicationActive()
            ApplicationSetCapabilities.create(settings, name, members, id, description, owner)
        }
        return id
    }
    fun addApplicationToSet(id: String, packageName: String): Boolean =
        addApplicationsToSet(id, listOf(checkedApplicationPackage(packageName))) > 0
    fun removeApplicationFromSet(id: String, packageName: String): Boolean =
        removeApplicationsFromSet(id, listOf(checkedApplicationPackage(packageName))) > 0
    fun renameApplicationSet(id:String,name:String):Boolean {
        checkedApplicationSetId(id)
        require(name.length<=ApplicationSetCapabilities.MAX_NAME_LENGTH) { "应用集名称过长" }
        applicationData().mutateApplicationSets { checkApplicationActive();ApplicationSetCapabilities.rename(it,id,name) }
        return true
    }
    fun addApplicationsToSet(id:String,packages:Any?):Int {
        checkedApplicationSetId(id)
        val members=applicationPackages(packages)
        var added=0
        applicationData().mutateApplicationMembers { before, owner ->
            checkApplicationActive()
            val previous=before.find(id)?.packages?.size ?: error("应用集不存在：$id")
            ApplicationSetCapabilities.add(before,id,members,owner).also { added=(it.find(id)?.packages?.size ?: 0)-previous }
        }
        return added
    }
    fun removeApplicationsFromSet(id:String,packages:Any?):Int {
        checkedApplicationSetId(id)
        val members=applicationPackages(packages).toSet()
        var removed=0
        applicationData().mutateApplicationMembers { before, owner ->
            checkApplicationActive()
            val previous=before.find(id)?.packages?.size ?: error("应用集不存在：$id")
            ApplicationSetCapabilities.remove(before,id,members,owner).also { removed=previous-(it.find(id)?.packages?.size ?: 0) }
        }
        return removed
    }
    fun deleteApplicationSet(id:String):Boolean {
        applicationData().mutateApplicationSets { checkApplicationActive();ApplicationSetCapabilities.delete(it,checkedApplicationSetId(id)) }
        return true
    }
    fun isCancelled()=(VariableInvocation.current()?.token ?: invocation.token)?.cancelled ?: true
    fun checkCancelled(){ (VariableInvocation.current()?.token ?: invocation.token ?: error("原执行已结束")).check() }
    fun log(value:Any?){invocation.log?.invoke(detailDisplay(value))}
    fun readGlobalVar(name:String):Any?=requireNotNull(compatibility){"兼容接口不可用"}.readGlobalVar(name)
    fun writeGlobalVar(name:String,value:String)=requireNotNull(compatibility).writeGlobalVar(name,value)
    fun writeGlobalVarWithOp(name:String,value:String,op:Int)=requireNotNull(compatibility).writeGlobalVarWithOp(name,value,op)
    fun getShortXDir()=requireNotNull(compatibility).getShortXDir()
    fun getSql():com.hewei.hukori.sql.SqlApi = synchronized(invocation) {
        val root=invocation.token ?: error("原执行已结束")
        val token=VariableInvocation.current()?.token ?: root
        token.check()
        invocation.sql[token] ?: requireNotNull(compatibility){"数据库接口不可用"}.getSql(token) {
            check(invocation.token!=null){"原执行已结束"};token.check()
        }.also { invocation.sql[token]=it }
    }
    internal fun releaseSql(token:RunToken) { synchronized(invocation) { invocation.sql.remove(token)?.close() } }
    fun queryDAIdByTitle(title:String)=requireNotNull(compatibility).queryDAIdByTitle(title)
    fun queryDAIdByTitleAndDescription(title:String,description:String)=requireNotNull(compatibility).queryDAIdByTitleAndDescription(title,description)
    fun queryRuleIdByTitle(title:String)=requireNotNull(compatibility).queryRuleIdByTitle(title)
    fun queryRuleIdByTitleAndDescription(title:String,description:String)=requireNotNull(compatibility).queryRuleIdByTitleAndDescription(title,description)
    fun executeDAById(id:String)=requireNotNull(compatibility).executeDAById(id)
    fun enableDisableRuleById(id:String,enabled:Boolean)=requireNotNull(compatibility).enableDisableRuleById(id,enabled)
    fun executeAction(action:Any?):Nothing=requireNotNull(compatibility).executeAction(action)
    fun executeActions(actions:Any?):Nothing=requireNotNull(compatibility).executeActions(actions)
    fun getScreen(): ScreenApi { checkCancelled(); return requireNotNull(compatibility).getScreen(VariableInvocation.current()?.token ?: invocation.token ?: error("原执行已结束")) { check(invocation.token != null) { "原执行已结束" };checkCancelled() } }
    fun getUiAutomation():Nothing=requireNotNull(compatibility).getUiAutomation()
}
class HukoriConsole(private var logSink: ((String) -> Unit)?) {
    private val timers = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val counters = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private var depth = 0
    internal fun detach(){logSink=null;timers.clear();counters.clear()}
    @Synchronized private fun emit(value: String) = logSink?.invoke("  ".repeat(depth.coerceAtMost(16)) + value)
    fun log(value: Any?) = emit(detailDisplay(value))
    fun println(value: Any?) = log(value)
    fun info(value: Any?) = emit("INFO: " + (detailDisplay(value)))
    fun warn(value: Any?) = emit("WARN: " + (detailDisplay(value)))
    fun error(value: Any?) = emit("ERROR: " + (detailDisplay(value)))
    @Synchronized fun group(label: String) { emit("GROUP: $label"); depth=(depth+1).coerceAtMost(16) }
    @Synchronized fun groupEnd() { depth=(depth-1).coerceAtLeast(0) }
    fun count(label: String) { check(counters.size<128 || counters.containsKey(label)); emit("COUNT [$label]: ${counters.merge(label,1,Int::plus)}") }
    fun countReset(label: String) { counters.remove(label); emit("COUNT [$label] reset to 0") }
    fun time(label: String) { check(timers.size<128 || timers.containsKey(label)); timers[label]=System.nanoTime() }
    fun timeEnd(label: String) { val start=timers.remove(label); emit(if(start==null) "TIMER [$label] not started." else "TIMER [$label]: ${(System.nanoTime()-start)/1000000}ms") }
}
private fun detailDisplay(value: Any?): String = if (value is String) value.take(256 * 1024 + 1) else safeDisplay(value)
fun safeDisplay(value: Any?): String = when (value) {
    null -> "null"
    is String -> value.take(4096)
    is Boolean, is Number, is Char -> value.toString().take(128)
    else -> "<${value.javaClass.name}>"
}
object ScriptOrigin {
    private val depth = ThreadLocal.withInitial { 0 }
    fun coroutineContext() = depth.asContextElement(1)
    fun active() = (depth.get() ?: 0) > 0
    fun <T> run(block: () -> T): T {
        depth.set((depth.get() ?: 0) + 1)
        try { return block() } finally { depth.set((depth.get() ?: 1) - 1) }
    }
}
