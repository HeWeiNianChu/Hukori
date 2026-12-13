package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

/** JSON boundary shared by the app's local preview and external owned-process validation. */
class RuntimeSession(context: Any?) : AutoCloseable {
    private val host = LocalRuntimeHost(context, ShellExecutor())
    private val engine = RuleEngine("本机测试 · 应用 UID", context, host = host)
    fun execute(ruleJson: String): String {
        require(ruleJson.toByteArray().size <= Wire.MAX_BYTES)
        val rule = Wire.json.decodeFromString<RuleDefinition>(ruleJson)
        Wire.validateForRuntime(RuleSnapshot(rules = listOf(rule)))
        return engine.run(rule.copy(hook = null), mapOf("result" to true, "phase" to "TEST"))
    }
    fun configure(snapshotJson: String) { val snapshot = Wire.decodeSnapshot(snapshotJson); Wire.validateForRuntime(snapshot); host.update { snapshot } }
    fun recordsJson(): String = Wire.json.encodeToString(engine.records())
    fun cancel(executionId: String) = engine.cancel(executionId)
    override fun close() { engine.close(); host.close() }
}
