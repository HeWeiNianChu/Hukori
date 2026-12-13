package com.hewei.hukori.runtime
import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RuntimeContractTest {
    private fun run(rule: RuleDefinition): ExecutionRecord {
        val latch = CountDownLatch(1)
        var result: ExecutionRecord? = null
        RuleEngine("JVM test", shell = ShellExecutor("/bin/sh"), changed = { if (it.status != RunStatus.RUNNING) { result = it; latch.countDown() } }).use {
            it.run(rule)
            assertTrue("runtime did not finish", latch.await(5, TimeUnit.SECONDS))
        }
        return result!!
    }
    @Test fun threeLanguageChainPreservesOutputs() {
        val result = run(Samples.command())
        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(3, result.steps.size)
        assertFalse(result.steps.any { it.condition })
        val steps=result.steps.associateBy { it.nodeId }
        assertEquals("3", steps.getValue("sample-js").output["jsRet"])
        assertEquals("4", steps.getValue("sample-mvel").output["mvelRet"])
        assertEquals("hukori-ok", steps.getValue("sample-shell").output["shellOut"])
        assertEquals("0", steps.getValue("sample-shell").output["shellCode"])
    }
    @Test fun rhinoJavaImportsAndScopeIsolation() {
        val js = RhinoEngine(); val token = RunToken()
        assertEquals("6", js.evaluate("importClass(java.lang.Integer); Integer.parseInt('6');", emptyMap(), token))
        js.evaluate("var privateValue = 9;", emptyMap(), token)
        assertEquals("undefined", js.evaluate("typeof privateValue", emptyMap(), token))
        assertEquals("a\"b", js.evaluate("inputValue;", mapOf("inputValue" to "a\"b"), token))
    }
    @Test fun mvelKeepsBooleanAndIntegerTypes() {
        val engine = MvelEngine(); val token = RunToken()
        assertEquals(4, engine.evaluate("Integer.parseInt(jsRet) + 1", mapOf("jsRet" to "3"), token))
        assertEquals(true, engine.evaluate("value == 4", mapOf("value" to 4), token))
    }
    @Test fun javascriptOneIsNotTruthyCondition() {
        val result = run(Samples.command().copy(conditions = listOf(ScriptNode(source = "1"))))
        assertEquals(RunStatus.NOT_MATCHED, result.status)
        assertEquals(1, result.steps.size)
    }
    @Test fun mvelStringIsConditionTypeError() {
        val result = run(Samples.command().copy(conditions = listOf(ScriptNode(language = Language.MVEL, source = "'true'"))))
        assertEquals(RunStatus.FAILED, result.status)
        assertTrue(result.steps.single().error!!.contains("Boolean"))
    }
    @Test fun anyConditionsShortCircuit() {
        val result = run(Samples.command().copy(conditionMode = ConditionMode.ANY, conditions = listOf(ScriptNode(source = "true"), ScriptNode(source = "throw Error('must not execute')"))))
        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(4, result.steps.size)
    }
    @Test fun falseConditionCanBeInverted() {
        assertEquals(RunStatus.SUCCESS, run(Samples.command().copy(conditions = listOf(ScriptNode(source = "false", invert = true)))).status)
    }
    @Test fun shellSeparatesStderrAndPreservesExit() {
        val result = ShellExecutor("/bin/sh").execute("printf out; printf err >&2; exit 7", false, RunToken())
        assertEquals(7, result.code); assertEquals("out", result.out); assertEquals("err", result.err)
    }
    @Test fun shellNonzeroIsConditionMiss() {
        assertEquals(RunStatus.NOT_MATCHED, run(Samples.command().copy(conditions = listOf(ScriptNode(language = Language.SHELL, source = "exit 7")))).status)
    }
    @Test fun errorContinueRetainsFailure() {
        val r = run(Samples.command().copy(conditions = emptyList(), actions = listOf(ScriptNode(source = "throw Error('test')", continueOnError = true), ScriptNode(source = "3"))))
        assertEquals(RunStatus.FAILED, r.status); assertEquals(2, r.steps.size); assertEquals("3", r.steps.last().output["jsRet"])
    }
    @Test fun infiniteRhinoLoopStopsAtDeadline() {
        val r = run(Samples.command().copy(conditions = emptyList(), actions = listOf(ScriptNode(source = "while (true) {}", timeoutMs = 80))))
        assertEquals(RunStatus.TIMED_OUT, r.status)
    }
    @Test fun customKeyFlowsToNextAction() {
        val r = run(Samples.command().copy(conditions = emptyList(), actions = listOf(ScriptNode(source = "3", outputKey = "answer"), ScriptNode(source = "Number(answer) + 1"))))
        assertEquals("4", r.steps.last().output["jsRet"])
    }
    @Test fun invalidWireDoesNotPublish() {
        try { Wire.validate(RuleSnapshot(rules = listOf(Samples.command().copy(actions = listOf(ScriptNode(outputKey = "context")))))); fail() }
        catch (_: IllegalArgumentException) { }
    }
    @Test fun nullAndUndefinedRemainExplicit() {
        val js = RhinoEngine()
        assertEquals("null", js.evaluate("null", emptyMap(), RunToken()))
        assertEquals("undefined", js.evaluate("undefined", emptyMap(), RunToken()))
    }
    @Test fun duplicateRunIsSkippedAndCancellationCannotBecomeSuccess() {
        val records = java.util.concurrent.ConcurrentHashMap<String, ExecutionRecord>()
        RuleEngine("JVM", shell = ShellExecutor("/bin/sh"), changed = { records[it.id] = it }).use { engine ->
            val rule = Samples.command().copy(conditions = emptyList(), actions = listOf(ScriptNode(source = "java.lang.Thread.sleep(500); 'late'", timeoutMs = 3000)))
            val first = engine.run(rule)
            val second = engine.run(rule)
            assertEquals(RunStatus.SKIPPED, records[second]?.status)
            engine.cancel(first)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (records[first]?.status == RunStatus.RUNNING && System.nanoTime() < deadline) Thread.yield()
            assertEquals(RunStatus.CANCELLED, records[first]?.status)
        }
    }
    @Test fun scriptLogsAreBoundedAndVisible() {
        val r = run(Samples.command().copy(conditions = emptyList(), actions = listOf(ScriptNode(source = "console.log('hello'); hukori.log('world'); 3"))))
        assertEquals(listOf("hello", "world"), r.logs)
    }
    @Test fun hookSnapshotRemainsTyped() {
        val value = RhinoEngine().evaluate("hook.result === true", mapOf("hook" to java.util.Collections.unmodifiableMap(mapOf("result" to true))), RunToken())
        assertEquals("true", value)
    }
    @Test fun shellOutputLimitIsExplicit() {
        val r = ShellExecutor("/bin/sh").execute("head -c 40000 /dev/zero", false, RunToken())
        assertEquals(32768, r.out.length); assertTrue(r.truncated)
    }

    class Overloads {
        fun sample(value: Int): Int = value + 1
        fun sample(value: Array<String>): Boolean = value.isNotEmpty()
    }
    @Test fun exactHookResolutionHandlesOverloadsAndArrays() {
        val resolver = ExactHookResolver()
        val spec = HookSpec(className = Overloads::class.java.name, methodName = "sample", parameterTypes = listOf("java.lang.String[]"), returnType = "boolean")
        val method = resolver.resolve(spec, javaClass.classLoader!!)
        assertEquals(true, method.invoke(Overloads(), arrayOf("value")))
        try { resolver.resolve(spec.copy(parameterTypes = listOf("long")), javaClass.classLoader!!); fail() }
        catch (e: IllegalStateException) { assertTrue(e.message!!.startsWith("method_not_found")) }
    }

}
