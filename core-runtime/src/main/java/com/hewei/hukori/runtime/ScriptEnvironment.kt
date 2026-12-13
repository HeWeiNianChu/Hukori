package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.util.concurrent.ConcurrentHashMap

interface RuntimeHost {
    fun files():com.hewei.hukori.files.FileManager? = null
    val context: Any?
    val screenContent: ScreenContentEngine? get() = null
    val process: String
    val uid: Int
    val data: RuntimeData? get() = null
    val variables: VariableRegistry? get() = data?.variables
    val conditionObservations: ConditionObservationPort? get() = null
    val waitClock: WaitClock? get() = null
    fun retainImageAssets(ids: Set<String>): AutoCloseable {
        require(ids.isEmpty()) { "当前执行环境没有原图资源服务" }
        return AutoCloseable { }
    }
    fun observeRuleStates(ids: Set<String>, callback: (RuleSwitchSnapshot) -> Unit): AutoCloseable =
        data?.observeRuleStates(ids, callback) ?: throw CapabilityUnavailable("当前执行环境没有自动指令状态源")
    fun executionScope(): Long = 0
    fun checkScope(scope:Long) { check(scope==executionScope()) { "execution_scope_changed" } }
    fun snapshot(): RuleSnapshot
    fun update(change: (RuleSnapshot) -> RuleSnapshot)
    fun workingDirectory(): String
    fun handles(): Map<String, Any> = emptyMap()
    fun executionChannel(node: ScriptNode): String = if(node.language == Language.SHELL) node.shellChannel.name else node.thread.name
    fun shell(node: ScriptNode, token: RunToken): ShellResult
    fun onThread(thread: ScriptThread, token: RunToken, block: () -> Any?): Any? = block()
    /** Optional actual script dispatcher for starting an isolated leaf without an engine hop.
     * Only a dispatcher is exposed: the parent Job and ScriptOrigin remain inherited. */
    fun scriptDispatcher(thread: ScriptThread): kotlinx.coroutines.CoroutineDispatcher? = null
    /** Keep adjacent scripts on their selected dispatcher; each leaf still owns cancellation. */
    suspend fun <T> scriptSequence(thread: ScriptThread, block: suspend () -> T): T = block()
    suspend fun onThreadSuspending(thread:ScriptThread,token:RunToken,block:()->Any?):Any? =
        onScriptDispatcherSuspending(kotlinx.coroutines.Dispatchers.IO,token) { onThread(thread,token,block) }
}
class LocalRuntimeHost(override val context: Any?, private val shell: ShellExecutor) : RuntimeHost, AutoCloseable {
    private val sessions = ShellSessions()
    override val variables = VariableRegistry()
    @Volatile private var value = RuleSnapshot()
    private val ruleSwitches = RuleSwitchEvents()
    override fun observeRuleStates(ids: Set<String>, callback: (RuleSwitchSnapshot) -> Unit) = ruleSwitches.subscribe(ids, {
        ids.associateWith { id -> value.rules.find { it.id == id }?.let { RuleSwitchState(!it.isCommand, it.enabled) } }
    }, callback)
    private val androidRuntime = System.getProperty("java.vm.name", "")?.contains("Dalvik", true) == true
    override val process = if(androidRuntime) runCatching { java.io.File("/proc/self/cmdline").readText().substringBefore('\u0000') }.getOrDefault("owned-test") else "JVM test"
    override val uid = if(androidRuntime) android.os.Process.myUid() else -1
    private val dispatchers by lazy { AndroidScriptDispatchers() }
    override fun onThread(thread: ScriptThread, token: RunToken, block: () -> Any?): Any? = if(androidRuntime) dispatchers.execute(thread,token,block) else block()
    override fun scriptDispatcher(thread: ScriptThread): kotlinx.coroutines.CoroutineDispatcher? =
        if(androidRuntime)dispatchers.dispatcher(thread) else null
    override suspend fun onThreadSuspending(thread:ScriptThread,token:RunToken,block:()->Any?):Any? =
        if(androidRuntime)dispatchers.executeSuspending(thread,token,block)
        // The JVM host has always executed on its caller. Preserve that contract while
        // retaining the current Job cancellation/interruption scope and physical exit.
        else kotlinx.coroutines.runInterruptible { token.check(); onThread(thread,token,block) }
    override suspend fun <T> scriptSequence(thread: ScriptThread, block: suspend () -> T): T =
        if(androidRuntime)dispatchers.sequence(thread,block)
        else block()
    override fun snapshot() = value.copy(globals=variables.values(variables.global))
    @Synchronized override fun update(change: (RuleSnapshot) -> RuleSnapshot) {
        val old=value;value = change(value)
        val previous = old.rules.associateBy { it.id }; val current = value.rules.associateBy { it.id }
        val switches = (previous.keys + current.keys).filter { id -> previous[id]?.let { RuleSwitchState(!it.isCommand, it.enabled) } != current[id]?.let { RuleSwitchState(!it.isCommand, it.enabled) } }
        if (switches.isNotEmpty()) ruleSwitches.committed(switches.associateWith { id -> current[id]?.let { RuleSwitchState(!it.isCommand, it.enabled) } })
        (old.globals.keys-value.globals.keys).forEach { variables.delete(variables.global,it) }
        value.globals.forEach { (name,next) -> if(old.globals[name]!=next || variables.cell(variables.global,name)==null)variables.define(variables.global,name,next) }
    }
    override fun workingDirectory() = System.getProperty("java.io.tmpdir") ?: "/data/local/tmp"
    override fun executionChannel(node: ScriptNode) = if(node.language == Language.SHELL) "OWNED_UID_SH_TEST" else "OWNED_UID_TEST"
    override fun shell(node: ScriptNode, token: RunToken) = if(node.singleShot || node.shellChannel == ShellChannel.LEGACY_PROCESS)
        shell.execute(node.source, node.root, token) else sessions.execute(node.source, if(System.getProperty("java.vm.name", "")?.contains("Dalvik", true) == true) "/system/bin/sh" else "/bin/sh", false, token)
    override fun close() { ruleSwitches.close();variables.close();sessions.close(); if(androidRuntime) dispatchers.close() }
}
/** Compatibility surface; exposes only implemented public ShortX bridge contracts. */
class ShortXBridge(private val host: RuntimeHost, private val launch: (RuleDefinition) -> String) {
    private val scope = host.executionScope()
    private val checkedHost:RuntimeHost get() { host.checkScope(scope);return host }
    fun getShortXDir(): String = checkedHost.workingDirectory()
    fun getSql(token:RunToken, alive:()->Unit):com.hewei.hukori.sql.SqlApi {
        val h=checkedHost;val ctx=h.context as? android.content.Context ?: error("数据库需要 Android 执行环境")
        val origin=VariableInvocation.current()
        val packageName=if(ctx.packageName=="android") "com.hewei.hukori" else ctx.packageName
        return com.hewei.hukori.sql.SqlApi(ctx,scope.toInt(),packageName,h.snapshot().runtime.customSu,
            object:com.hewei.hukori.sql.SqlCancellation {
                override fun check()=token.check()
                override fun deadlineNanos()=token.deadlineNanos
                override fun onCancel(callback:Runnable)=token.onCancellation { callback.run() }
            }, {
                alive();checkedHost.checkScope(scope)
                val caller=VariableInvocation.current()
                if(origin!=null)check(caller!=null && caller.token===token && caller.owner==origin.owner && caller.user==origin.user){"数据库会话仅属于当前执行"}
            }, { SqlInputs.normalize(it) })
    }
    fun readGlobalVar(name: String): Any? { val h=checkedHost;h.variables?.let { val c=it.cell(it.global,name) ?: error("Global variable not found: $name");return if(c.definition.type==VariableType.DICTIONARY)if(VariableInvocation.current()?.language==Language.JS)c.javascriptValue()else c.value else if(c.definition.type==VariableType.OBJECT)c.value else c.definition.value() };val value=if(h.data!=null)h.data!!.variable(name) else h.snapshot().globals[name];return value?.value() ?: error("Global variable not found: $name") }
    fun writeGlobalVar(name: String, value: String) = writeGlobalVarWithOp(name, value, 3)
    fun writeGlobalVarWithOp(name: String, value: String, op: Int) {
        fun transform(snapshot: RuleSnapshot): RuleSnapshot {
            val existing = snapshot.globals[name]
            val before = existing ?: when(op) {
                10,11,13,14 -> VariableValue(type = VariableType.INT64, isSet = false)
                5,6,8,9,15 -> VariableValue(items = emptyList())
                12 -> VariableValue(type = VariableType.BOOLEAN, isSet = false)
                else -> VariableValue(isSet = false)
            }
            val list = before.items
            val scalar = if(before.isSet) before.scalar else "NO VALUE"
            fun scalarValue(text: String) = before.copy(scalar = before.normalizedValue(text), isSet = true)
            fun element():List<String> = if(before.type==VariableType.INT64)listOfNotNull(value.toLongOrNull()?.toString())else listOf(before.normalizedValue(value))
            fun listValue(items: List<String>) = before.copy(items = items, isSet = true)
            val next = when(op) {
                0 -> if(list != null) listValue(list + element()) else scalarValue(value)
                1 -> if(list != null) listValue(list + element()) else scalarValue(scalar + value)
                2 -> if(list != null) listValue(element() + list) else scalarValue(value + scalar)
                3 -> if(list != null) listValue(element()) else scalarValue(value)
                4 -> if(list != null) listValue(list.toMutableList().apply { remove(value) }) else scalarValue(scalar.replace(value, ""))
                5 -> listValue(requireNotNull(list) { "操作要求列表变量" }.dropLast(1))
                6 -> listValue(requireNotNull(list) { "操作要求列表变量" }.drop(1))
                7 -> if(list != null) listValue(emptyList()) else before.copy(scalar = "", isSet = false)
                8 -> listValue(requireNotNull(list) { "操作要求列表变量" }.reversed())
                9 -> listValue(requireNotNull(list) { "操作要求列表变量" }.shuffled())
                10 -> { require(list == null); scalarValue((scalar.toLong() + 1).toString()) }
                11 -> { require(list == null); scalarValue((scalar.toLong() - 1).toString()) }
                12 -> if(list != null) listValue(list.reversed()) else if(before.type == VariableType.BOOLEAN) scalarValue((!scalar.toBoolean()).toString()) else before
                13,14 -> {
                    require(list == null && before.type == VariableType.INT64) { "Delta 操作要求 Int64 变量" }
                    val delta = value.trim().toLong()
                    scalarValue((if(op == 13) scalar.toLong() + delta else scalar.toLong() - delta).toString())
                }
                15 -> listValue(requireNotNull(list) { "操作要求列表变量" }.toMutableList().apply { removeAt(value.toInt()) })
                else -> error("Unsupported WriteGlobalVarOp: $op")
            }
            return snapshot.copy(globals = snapshot.globals + (name to next))
        }
        checkedHost.variables?.let { variables ->
            variables.transform(variables.global,name) { before -> transform(RuleSnapshot(globals=before?.let{mapOf(name to it)} ?: emptyMap())).globals.getValue(name) }
            return
        }
        val data = checkedHost.data
        if(data != null) data.updateVariables { transform(RuleSnapshot(globals=it)).globals } else checkedHost.update(::transform)
    }
    fun queryDAIdByTitle(title: String): List<String> = query(true, title, null)
    fun queryDAIdByTitleAndDescription(title: String, description: String): List<String> = query(true, title, description)
    fun queryRuleIdByTitle(title: String): List<String> = query(false, title, null)
    fun queryRuleIdByTitleAndDescription(title: String, description: String): List<String> = query(false, title, description)
    private fun query(command: Boolean, title: String, description: String?) = checkedHost.data?.query(command,title,description) ?: checkedHost.snapshot().rules.filter {
        (it.hook == null) == command && it.name.contains(title) && (description == null || it.description.contains(description))
    }.map { it.id }
    fun executeDAById(id: String) {
        val rule = checkedHost.data?.rule(id)?.takeIf { it.hook == null } ?: checkedHost.snapshot().rules.firstOrNull { it.id == id && it.hook == null } ?: error("Direct action not found: $id")
        launch(rule)
    }
    fun enableDisableRuleById(id: String, enabled: Boolean) {
        checkedHost.data?.let { it.setEnabled(id,enabled);return }
        checkedHost.update { s ->
            require(s.rules.any { it.id == id && it.hook != null }) { "Rule not found: $id" }
            s.copy(rules = s.rules.map { if (it.id == id) it.copy(enabled = enabled) else it })
        }
    }
    fun executeAction(action: Any?): Nothing = error("完整 Proto executeAction 不在当前兼容范围")
    fun executeActions(actions: Any?): Nothing = error("完整 Proto executeActions 不在当前兼容范围")
    fun getScreen(token: RunToken, alive: () -> Unit): ScreenApi = ScreenApi(requireNotNull(checkedHost.screenContent) { "屏幕内容服务不可用" }, token) { alive(); checkedHost.checkScope(scope) }
    fun getUiAutomation(): Nothing = error("完整 UiAutomation API 不在当前兼容范围")
}
