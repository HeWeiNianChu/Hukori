package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import org.mozilla.javascript.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class FrozenRhinoScopesTest {
    private fun RhinoEngine.eval(source: String, accelerated: Boolean = true, bindings: Map<String, Any?> = emptyMap()) =
        evaluate(source, bindings, RunToken(accelerated))

    @Test fun oldSettingsStayCompatibleAndNewSettingRoundTrips() {
        assertFalse(RuntimePreferences().jsAccelerationEnabled)
        assertFalse(Wire.json.decodeFromString<RuntimePreferences>("""{"scriptsEnabled":true,"customSu":"custom"}""").jsAccelerationEnabled)
        val original = RuntimePreferences(customSu = "custom", jsAccelerationEnabled = true)
        assertEquals(original, Wire.json.decodeFromString<RuntimePreferences>(Wire.json.encodeToString(original)))
        val snapshot = RuleSnapshot(runtime = original)
        assertEquals(original, Wire.decodeSnapshot(Wire.json.encodeToString(snapshot)).runtime)
    }

    @Test fun defaultAndPreparedExecutionKeepIndependentMutableBuiltins() {
        RhinoEngine().use { engine ->
            val source = "Array.prototype.testValue=9;Math.random=function(){return .25};[1].testValue+Math.random()"
            assertEquals("9.25", engine.evaluate(source, emptyMap(), RunToken()))
            assertEquals("undefined", engine.eval("typeof Array.prototype.testValue", false))
            engine.prepare("String(Object.isFrozen(Array.prototype))").use { script ->
                assertEquals("false", script.execute(emptyMap(), RunToken()))
                assertEquals("true", script.execute(emptyMap(), RunToken(true)))
                assertEquals("false", script.execute(emptyMap(), RunToken()))
            }
            assertEquals("9.25", engine.eval(source, false))
        }
    }

    @Test fun builtinsAndReachableFunctionsAreProtected() {
        RhinoEngine().use { engine ->
            assertEquals("true", engine.eval("[Object,Array,Array.prototype,Math,JSON,parseInt,Reflect,Symbol,Promise].every(Object.isFrozen)"))
            val mutations = listOf(
                "Array.prototype.extra=function(){}", "Object.prototype.cache={}",
                "String.prototype.format=function(){}", "Function.prototype.before=function(){}",
                "Array.prototype.map=function(){}", "delete Array.prototype.filter",
                "Object.defineProperty(Array.prototype,'last',{get:function(){return 1}})",
                "Date.now=function(){return 0}", "Math.random=function(){return 0}",
                "JSON.stringify=function(){return 'x'}", "parseInt.extra=7",
                "Object.getPrototypeOf(this).Array=7", "Object.setPrototypeOf(Array.prototype,{})"
            )
            for (source in mutations) assertThrows(source, RhinoException::class.java) { engine.eval("'use strict';$source") }
            assertEquals("2:3", engine.eval("[1,2].map(function(v){return v+1}).join(':')"))
        }
    }

    @Test fun dateInternalSlotCannotPolluteOtherCallsAndInstancesRemainMutable() {
        RhinoEngine().use { engine ->
            assertThrows(RhinoException::class.java) { engine.eval("Date.prototype.setTime(123)") }
            assertThrows(RhinoException::class.java) { engine.eval("Date.prototype.setFullYear.call(Date.prototype,2020)") }
            assertEquals("true", engine.eval("isNaN(Date.prototype.getTime())"))
            assertEquals("123:2020", engine.eval("var d=new Date(0);d.setTime(123);var n=d.getTime();d.setUTCFullYear(2020);n+':'+d.getUTCFullYear()"))
            assertEquals("123", engine.eval("Date.prototype.setTime(123);Date.prototype.getTime()", false))
            assertEquals("true", engine.eval("isNaN(Date.prototype.getTime())"))
        }
    }

    @Test fun iteratorPrototypesCannotPolluteLaterExecutions() {
        RhinoEngine().use { engine ->
            val sources = listOf("[][Symbol.iterator]()", "''[Symbol.iterator]()", "new Map().entries()", "new Set().values()", "new Int8Array(1).values()", "Object.getPrototypeOf((function*(){yield 1})())")
            for (source in sources) {
                assertEquals(source,"true",engine.eval("Object.isFrozen(Object.getPrototypeOf($source))"))
                assertThrows(source,RhinoException::class.java) { engine.eval("'use strict';Object.getPrototypeOf($source).extra=7") }
                assertEquals("undefined",engine.eval("typeof Object.getPrototypeOf($source).extra"))
            }
        }
    }

    @Test fun variablesGlobalsImportsAndJavaAdaptersBelongToEachCall() {
        RhinoEngine().use { engine ->
            assertEquals("true:6:1", engine.eval("importClass(java.lang.Integer);importPackage(java.util);var local=6;global.extra=7;var list=new ArrayList();list.add('x');(global===this&&globalThis===this)+':'+Integer.parseInt('6')+':'+list.size()"))
            assertEquals("undefined:undefined:undefined:undefined", engine.eval("typeof local+':'+typeof global.extra+':'+typeof Integer+':'+typeof ArrayList"))
            assertEquals("ok", engine.eval("var r=new JavaAdapter(java.lang.Runnable,{run:function(){}});r.run();'ok'"))
            assertEquals("2", engine.eval("with(new JavaImporter(java.util)){var l=new ArrayList();l.add('a');l.add('b');l.size()}"))
            assertEquals("7", engine.eval("var perRun=7;Function('return perRun')()"))
            assertEquals("undefined", engine.eval("Function('return typeof perRun')()"))
            assertEquals("8", engine.eval("var perRun=8;var f=(function(){}).constructor('return perRun');f()"))
            assertEquals("9", engine.eval("var perRun=9;(0,eval)('perRun')"))
            assertEquals("3", engine.eval("function* f(){yield 1;yield 2};var i=f();i.next().value+i.next().value"))
            assertEquals("7", engine.eval("function* f(){yield 1};f.prototype.extra=7;f().extra"))
            assertEquals("9", engine.eval("value", bindings = mapOf("value" to 9)))
            assertEquals("undefined", engine.eval("typeof value"))
        }
    }

    @Test fun ordinaryObjectsAndDictionaryWorkaroundRemainUsable() {
        RhinoEngine().use { engine ->
            assertEquals("9,2,3:2:4", engine.eval("var a=[3,1];a.push(2);a.sort();a[0]=9;var o={n:1};o.n=2;function T(){}T.prototype.test=function(){return 4};a.join(',')+':'+o.n+':'+new T().test()"))
            assertEquals("function", engine.eval("var map={};map.toString='pkg';typeof map.toString"))
            assertEquals("pkg", engine.eval("var map=Object.create(null);map.toString='pkg';map.toString"))
            assertThrows(RhinoException::class.java) { engine.eval("Object.assign({},JSON.parse('{\"toString\":\"pkg\"}'))") }
            assertEquals("pkg", engine.eval("Object.assign(Object.create(null),JSON.parse('{\"toString\":\"pkg\"}')).toString"))
        }
    }

    @Test fun concurrentFirstUseAndSubsequentCallsKeepScopesSeparate() {
        RhinoEngine().use { engine ->
            val pool = Executors.newFixedThreadPool(8)
            try {
                val start = CountDownLatch(1)
                val jobs = (0 until 8).map { n -> pool.submit<String> {
                    start.await()
                    repeat(20) {
                        assertEquals("undefined:$n", engine.eval("var before=typeof privateValue;var privateValue=input;importPackage(java.util);before+':'+privateValue", bindings = mapOf("input" to n)))
                        assertEquals("true", engine.eval("isNaN(Date.prototype.getTime())"))
                    }
                    "ok"
                } }
                start.countDown()
                jobs.forEach { assertEquals("ok", it.get(15, TimeUnit.SECONDS)) }
            } finally { pool.shutdownNow() }
        }
    }

    @Test fun cancellationTimeoutAndFailureNeverReplayUserCode() {
        RhinoEngine().use { engine ->
            val cancelled = RunToken(true).apply { cancelled = true }
            assertThrows(CancellationException::class.java) { engine.prepareEnvironment(cancelled) }
            engine.prepareEnvironment(RunToken(true))
            val timeout = RunToken(true).apply { deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100) }
            assertThrows(DeadlineExceeded::class.java) { engine.evaluate("while(true){}", emptyMap(), timeout) }
            val count = Effects()
            assertThrows(RhinoException::class.java) { engine.eval("counter.touch();throw Error('failed');", bindings = mapOf("counter" to count)) }
            assertEquals(1, count.get())
            assertEquals("3", engine.eval("1+2"))
        }
    }

    @Test fun sameSourceHasSeparateAdaptiveProfilesForEachMode() {
        RhinoEngine(ScriptOptimization.SAFE).use { engine ->
            repeat(4) { engine.eval("1+2", it % 2 == 0) }
            assertEquals(2, engine.diagnostics().size)
            assertTrue(engine.diagnostics().all { it.executions == 2L })
        }
    }

    @Test fun automaticCompilationPreservesFrozenSemanticsAndSingleEffects() {
        RhinoEngine().use { engine ->
            engine.prepareEnvironment(RunToken(true))
            val count = Effects()
            val source = "counter.touch();var sum=0;for(var i=0;i<4000;i++)sum+=i;sum+':'+Object.isFrozen(Array.prototype)"
            var calls = 0
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (calls < 800 && System.nanoTime() < until) {
                assertEquals("7998000:true", engine.eval(source, bindings = mapOf("counter" to count)))
                calls++
                if (calls >= 64 && engine.diagnostics().single().optimizedNanos > 0) break
            }
            assertEquals(calls, count.get())
            assertTrue("compiled candidate must execute", engine.diagnostics().single().optimizedNanos > 0)
        }
    }

    class Effects {
        private val value = AtomicInteger()
        fun touch() { value.incrementAndGet() }
        fun get() = value.get()
    }

    class Gate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fun await() { entered.countDown();check(release.await(5, TimeUnit.SECONDS)) }
    }
    private fun await(engine: RuleEngine, id: String): ExecutionRecord {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < until) {
            val r = engine.executionRecords(listOf(id)).single()
            // Terminal records can precede the worker releasing this rule's SkipNew admission.
            if (r.status != RunStatus.RUNNING && !engine.isRuleRunning(r.ruleId)) return r
            Thread.sleep(5)
        }
        error("execution timed out")
    }

    @Test fun settingChangesAffectNewRunsAndAllEntryPoints() {
        val shell = ShellExecutor("/bin/sh")
        LocalRuntimeHost(null, shell).use { host ->
            RuleEngine("test", shell = shell, host = host).use { engine ->
                val gate = Gate()
                val rule = RuleDefinition(name = "snapshot", actions = listOf(
                    ScriptNode(id = "gate", source = "gate.await();String(Object.isFrozen(Array.prototype))"),
                    ScriptNode(id = "mode", source = "String(Object.isFrozen(Array.prototype))")))
                engine.prepareRule(rule)
                val first = engine.run(rule, mapOf("gate" to gate))
                try {
                    assertTrue(gate.entered.await(5, TimeUnit.SECONDS))
                    host.update { it.copy(runtime = it.runtime.copy(jsAccelerationEnabled = true)) }
                } finally { gate.release.countDown() }
                val before = await(engine, first)
                assertEquals(RunStatus.SUCCESS, before.status)
                assertEquals(listOf("false", "false"), before.steps.map { it.output["jsRet"] })
                val after = await(engine, engine.run(rule, mapOf("gate" to gate)))
                assertEquals(after.error, RunStatus.SUCCESS, after.status)
                assertEquals(listOf("true", "true"), after.steps.map { it.output["jsRet"] })
                val dynamic = RuleDefinition(name = "template", conditions = listOf(ScriptNode(source = "Object.isFrozen(Array.prototype)")), actions = listOf(
                    ScriptNode(source = "4"), ScriptNode(source = "Number({jsRet})+1")))
                engine.prepareRule(dynamic)
                val result = await(engine, engine.run(dynamic))
                assertEquals(RunStatus.SUCCESS, result.status)
                assertEquals("5", result.steps.last().output["jsRet"])
            }
        }
    }
}
