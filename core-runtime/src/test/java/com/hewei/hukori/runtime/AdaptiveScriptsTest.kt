package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.mozilla.javascript.*
import org.mvel2.optimizers.OptimizerFactory
import org.mvel2.optimizers.impl.refl.ReflectiveAccessorOptimizer

class AdaptiveScriptsTest {
    @Test fun fasterVariantPromotesWithoutReplayingInvocations() {
        val time=AtomicLong(1);val compiled=CountDownLatch(1);var sideEffects=0
        AdaptiveScheduler(AdaptivePolicy(hotCount=2,samples=2,amortizationRuns=16)).use { scheduler->
            fun variant(cost:Long,mode:String)=object:ScriptVariant {
                override val mode=mode
                override fun execute(bindings:Map<String,Any?>,token:RunToken):Any? {sideEffects++;time.addAndGet(cost);return null}
            }
            val script=AdaptiveScript("test",variant(1000,"safe"),scheduler,{
                compiled.countDown();variant(10,"fast")
            },time::get)
            repeat(2){script.execute(emptyMap(),RunToken())}
            assertTrue(compiled.await(2,TimeUnit.SECONDS))
            val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
            while(script.snapshot().mode=="safe"&&System.nanoTime()<until)Thread.yield()
            repeat(100){script.execute(emptyMap(),RunToken())}
            assertEquals(102,sideEffects);assertEquals(ScriptTier.OPTIMIZED,script.snapshot().state)
            script.close()
        }
    }
    @Test fun failedCandidateDoesNotReplaySideEffects() {
        val compiled=CountDownLatch(1);val time=AtomicLong(1);var effects=0
        AdaptiveScheduler(AdaptivePolicy(hotCount=2,samples=2)).use { scheduler->
            val safe=object:ScriptVariant {override val mode="safe";override fun execute(bindings:Map<String,Any?>,token:RunToken):Any {effects++;time.incrementAndGet();return 1}}
            val script=AdaptiveScript("failure",safe,scheduler,{
                compiled.countDown();object:ScriptVariant{override val mode="bad";override fun execute(bindings:Map<String,Any?>,token:RunToken):Any{effects++;throw IllegalStateException("after effect")}}
            },time::get)
            repeat(2){script.execute(emptyMap(),RunToken())};assertTrue(compiled.await(2,TimeUnit.SECONDS))
            val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
            while(script.snapshot().mode=="safe"&&System.nanoTime()<until)Thread.yield()
            var calls=2
            while(script.snapshot().state!=ScriptTier.QUARANTINED&&calls<10){calls++;runCatching{script.execute(emptyMap(),RunToken())}}
            assertEquals(calls,effects);assertEquals(ScriptTier.QUARANTINED,script.snapshot().state)
            assertEquals(1,script.execute(emptyMap(),RunToken()));assertEquals(calls+1,effects);script.close()
        }
    }
    @Test fun slowerCandidateIsRetestedWithoutRecompilationOrReplay() {
        val time=AtomicLong(1);val cost=AtomicLong(2000);val compilations=java.util.concurrent.atomic.AtomicInteger()
        AdaptiveScheduler(AdaptivePolicy(hotCount=2,samples=2,amortizationRuns=16)).use { scheduler ->
            var effects=0
            fun variant(mode:String,elapsed:()->Long)=object:ScriptVariant {
                override val mode=mode
                override fun execute(bindings:Map<String,Any?>,token:RunToken):Any {effects++;time.addAndGet(elapsed());return 1}
            }
            val script=AdaptiveScript("retest",variant("safe"){1000},scheduler,{
                compilations.incrementAndGet();variant("fast"){cost.get()}
            },time::get)
            repeat(2){script.execute(emptyMap(),RunToken())}
            val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
            while(script.snapshot().mode=="safe"&&System.nanoTime()<until)Thread.yield()
            repeat(40){script.execute(emptyMap(),RunToken())}
            assertEquals(ScriptTier.QUARANTINED,script.snapshot().state)
            cost.set(10)
            repeat(400){script.execute(emptyMap(),RunToken())}
            assertEquals(ScriptTier.OPTIMIZED,script.snapshot().state)
            assertEquals(1,compilations.get());assertEquals(442,effects)
            script.close()
        }
    }
    @Test fun cpuSavingsCannotPromoteAConsistentWallLatencyRegression() {
        val wall = AtomicLong(1);val cpu = AtomicLong(1);val fastWall = AtomicLong(3000)
        val compilations = java.util.concurrent.atomic.AtomicInteger();var effects = 0
        AdaptiveScheduler(AdaptivePolicy(hotCount=2,samples=2,amortizationRuns=16)).use { scheduler ->
            fun variant(mode:String,cpuCost:Long,wallCost:()->Long) = object : ScriptVariant {
                override val mode = mode
                override fun execute(bindings:Map<String,Any?>,token:RunToken):Any {
                    effects++;cpu.addAndGet(cpuCost);wall.addAndGet(wallCost());return 1
                }
            }
            val script = AdaptiveScript("wall-latency",variant("safe",1000){1000},scheduler,{
                compilations.incrementAndGet();variant("fast",10){fastWall.get()}
            },wall::get,cpuClock=cpu::get)
            repeat(2) { script.execute(emptyMap(),RunToken()) }
            val until = System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
            while(script.snapshot().mode=="safe" && System.nanoTime()<until)Thread.yield()
            repeat(60) { script.execute(emptyMap(),RunToken()) }
            assertEquals(ScriptTier.QUARANTINED,script.snapshot().state)
            assertEquals("latency_regression",script.snapshot().reason)
            fastWall.set(10)
            repeat(400) { script.execute(emptyMap(),RunToken()) }
            assertEquals(ScriptTier.OPTIMIZED,script.snapshot().state)
            assertEquals(1,compilations.get());assertEquals(462,effects)
            assertTrue(script.snapshot().pairedSamples > 0)
            script.close()
        }
    }
    @Test fun memberSitesBindOnceAndNestedProgramsKeepTheirOwnProvider() {
        val method = String::class.java.getMethod("length")
        val resolutions = java.util.concurrent.atomic.AtomicInteger()
        fun provider(offset: Int) = object : org.mvel2.optimizers.HukoriMemberAccess.Provider {
            override fun invoke(method: java.lang.reflect.Method, receiver: Any?, args: Array<Any?>): Any =
                (org.mvel2.optimizers.HukoriMemberAccess.reflectInvoke(method, receiver, args) as Int) + offset
            override fun get(field: java.lang.reflect.Field, receiver: Any?): Any? = field.get(receiver)
            override fun method(method: java.lang.reflect.Method): org.mvel2.optimizers.HukoriMemberAccess.Invocation {
                resolutions.incrementAndGet()
                return org.mvel2.optimizers.HukoriMemberAccess.Invocation { receiver, args -> invoke(method, receiver, args) }
            }
        }
        val outer = org.mvel2.optimizers.HukoriMemberAccess.enter(provider(10)).use {
            org.mvel2.optimizers.HukoriMemberAccess.Site()
        }
        org.mvel2.optimizers.HukoriMemberAccess.enter(provider(100)).use {
            val inner = org.mvel2.optimizers.HukoriMemberAccess.Site()
            repeat(100) {
                assertEquals(13, outer.invoke(method, "abc", emptyArray()))
                assertEquals(103, inner.invoke(method, "abc", emptyArray()))
            }
        }
        assertEquals(13, outer.invoke(method, "abc", emptyArray()))
        assertEquals(2, resolutions.get())
    }
    class RecursiveMvel {
        lateinit var script: PreparedScript
        fun descend(depth: Int): Any? = script.execute(mapOf("depth" to depth, "callback" to this), RunToken())
    }
    @Test fun reentrantMvelCallsBeyondThePoolSizeKeepIndependentAstState() {
        MvelEngine().use { engine ->
            val callback = RecursiveMvel()
            callback.script = engine.prepare("depth == 0 ? 0 : callback.descend(depth - 1) + 1")
            repeat(3) { assertEquals(12, callback.descend(12)) }
            callback.script.close()
        }
    }
    @Test fun concurrentMvelFieldsRemainLiveAcrossGeneratedAndReflectivePrograms() {
        MvelEngine().use { engine ->
            val pool = java.util.concurrent.Executors.newFixedThreadPool(12)
            val start = CountDownLatch(12)
            try {
                val jobs = (1..12).map { value -> pool.submit {
                    val bean = Fields()
                    start.countDown();assertTrue(start.await(3, TimeUnit.SECONDS))
                    repeat(200) { invocation ->
                        bean.value = value + invocation
                        assertEquals((value + invocation) * 100, engine.evaluate(
                            "int s=0;for(i=0;i<100;i++){s+=bean.value;}s;", mapOf("bean" to bean), RunToken()))
                    }
                } }
                jobs.forEach { it.get(20, TimeUnit.SECONDS) }
            } finally { pool.shutdownNow() }
        }
    }
    @Test fun loopLocalResolversPreserveOuterWritesScopesReturnAndFunctions() {
        val examples=mapOf(
            "int s=0;for(i=0;i<5;i++){s+=i;}s;" to 10,
            "int s=0;int i=0;for(i=0;i<5;i++){s+=i;}s+i;" to 15,
            "int s=0;for(i=0;i<4;i++){for(j=0;j<3;j++){s+=i+j;}}s;" to 30,
            "for(i=0;i<10;i++){if(i==4){return i;}}-1;" to 4,
            "def f(n){int s=0;for(i=0;i<n;i++){s+=i;}return s;}f(6);" to 15,
            "int s=0;for(int i=0;i<4;i++){s+=i;}s;" to 6
        )
        MvelEngine().use { engine ->
            for((source,expected) in examples)repeat(3){assertEquals(source,expected,engine.evaluate(source,emptyMap(),RunToken()))}
            val values=hashMapOf<String,Any?>("outer" to 0)
            engine.prepareShared("for(i=0;i<4;i++){outer+=i;}").use { it.execute(values,RunToken()) }
            assertEquals(6,values["outer"]);assertFalse(values.containsKey("i"))
            val parent=org.mvel2.integration.impl.CachingMapVariableResolverFactory(hashMapOf("parent" to 1))
            val local=org.mvel2.integration.impl.HukoriLoopResolverFactory(parent)
            val counter=local.createVariable("counter",2)
            assertEquals("counter",counter.name);assertEquals(0,counter.flags)
            counter.setValue(3);assertEquals(3,counter.value);assertEquals(0,counter.flags)
            assertTrue(local.knownVariables.containsAll(listOf("parent","counter")))
        }
    }
    @Test fun localResolverDeclarationsPreserveTypedErrorsNullBindingsAndExternalization() {
        val values=hashMapOf<String,Any?>("nullable" to null,"value" to 2)
        val factory=org.mvel2.integration.impl.CachingMapVariableResolverFactory(values)
        factory.createVariable("local",3)
        factory.createVariable("nullable",4)
        factory.createVariable("typed","5",java.lang.Integer::class.java)
        assertEquals(5,factory.getVariableResolver("typed").value)
        assertThrows(RuntimeException::class.java) { factory.createVariable("typed",6,java.lang.Integer::class.java) }
        factory.externalize()
        assertEquals(mapOf("nullable" to 4,"value" to 2,"local" to 3,"typed" to 5),values)
        val parent=org.mvel2.integration.impl.CachingMapVariableResolverFactory(hashMapOf<String,Any?>("outer" to 7))
        factory.nextFactory=parent
        factory.createVariable("outer",8);parent.externalize()
        assertEquals(8,parent.getVariableResolver("outer").value)
        var resolved=0
        val custom=object:org.mvel2.integration.impl.CachingMapVariableResolverFactory(hashMapOf<String,Any?>()) {
            override fun getVariableResolver(name:String):org.mvel2.integration.VariableResolver { resolved++;return super.getVariableResolver(name) }
        }
        custom.createVariable("new",1)
        assertEquals(1,resolved)
        val rejectedParent=object:org.mvel2.integration.impl.CachingMapVariableResolverFactory(hashMapOf<String,Any?>()) {
            override fun getVariableResolver(name:String):org.mvel2.integration.VariableResolver =
                object:org.mvel2.integration.impl.SimpleSTValueResolver(null,null) {
                    override fun setValue(value:Any?) { throw org.mvel2.UnresolveablePropertyException("setter_absent") }
                }
        }
        val child=org.mvel2.integration.impl.CachingMapVariableResolverFactory(hashMapOf<String,Any?>())
        child.nextFactory=rejectedParent
        assertEquals(9,child.createVariable("fresh",9).value)
        MvelEngine().use { engine ->
            val shared=hashMapOf<String,Any?>()
            engine.prepareShared("int local=3;local+=4;").use { it.execute(shared,RunToken()) }
            assertEquals(7,shared["local"])
        }
    }
    @Test fun immutableMvelLiteralsSkipOptimizationButMutableLiteralsStayFresh() {
        MvelEngine().use { engine ->
            repeat(40) {
                assertEquals(3,engine.evaluate("1+2",emptyMap(),RunToken()))
                assertNull(engine.evaluate("null",emptyMap(),RunToken()))
            }
            assertTrue(engine.diagnostics().all { it.compileNanos == 0L && it.generatedBytes == 0L })
            val list=engine.evaluate("[1,2]",emptyMap(),RunToken()) as MutableList<Any?>
            list[0]=99
            assertEquals(listOf(1,2),engine.evaluate("[1,2]",emptyMap(),RunToken()))
            val token=RunToken().apply { cancelled=true }
            assertThrows(java.util.concurrent.CancellationException::class.java) { engine.evaluate("1+2",emptyMap(),token) }
        }
    }
    @Test fun mvelOptimizerScopeSurvivesInternalClearsAndRestoresOuterChoice() {
        val original=OptimizerFactory.getDefaultAccessorCompiler().javaClass
        MvelEngine().use { engine->
            assertEquals(original,OptimizerFactory.getDefaultAccessorCompiler().javaClass)
            OptimizerFactory.withOptimizer(ReflectiveAccessorOptimizer::class.java).use {
                assertEquals(4,engine.evaluate("Integer.parseInt(value)+1",mapOf("value" to "3"),RunToken()))
                OptimizerFactory.clearThreadAccessorOptimizer()
                assertEquals(ReflectiveAccessorOptimizer::class.java,OptimizerFactory.getDefaultAccessorCompiler().javaClass)
            }
            assertEquals(original,OptimizerFactory.getDefaultAccessorCompiler().javaClass)
        }
    }
    class Fields { @JvmField var value:Int=7;@JvmField var nullable:String?=null }
    @Test fun generatedMvelMembersMatchReflectionWithoutExecutingDuringCompilation() {
        val members=MvelMembers(javaClass.classLoader!!)
        val field=Fields::class.java.getField("value");val nullable=Fields::class.java.getField("nullable")
        val parse=Integer::class.java.getMethod("parseInt",String::class.java)
        val bean=Fields()
        assertEquals(7,members.get(field,bean));assertNull(members.get(nullable,bean))
        assertEquals(9,members.invoke(parse,null,arrayOf("9")))
        val fast=members.compile()!!
        bean.value=11;assertEquals(11,fast.get(field,bean));assertNull(fast.get(nullable,bean))
        assertEquals(10,fast.invoke(parse,null,arrayOf("10")))
        assertThrows(java.lang.reflect.InvocationTargetException::class.java){fast.invoke(parse,null,arrayOf("bad"))}
    }
    class ThrowingComparable : Comparable<Any> {
        var effects = 0
        override fun compareTo(other: Any): Int { effects++;throw ClassCastException("target failure") }
    }
    @Test fun generatedMethodsPreserveWideningAndNeverRetryTargetExceptions() {
        val members = MvelMembers(javaClass.classLoader!!)
        val max = Math::class.java.getMethod("max", java.lang.Long.TYPE, java.lang.Long.TYPE)
        val compare = Comparable::class.java.getMethod("compareTo", Any::class.java)
        val target = ThrowingComparable()
        assertEquals(7L, members.invoke(max, null, arrayOf(7, 2.toByte())))
        assertThrows(java.lang.reflect.InvocationTargetException::class.java) { members.invoke(compare, target, arrayOf(1)) }
        val compiled = members.compile()!!
        assertEquals(1, target.effects) // Compilation only reads metadata.
        assertEquals(9L, compiled.invoke(max, null, arrayOf(9, 3.toShort())))
        assertEquals(11L, compiled.invoke(max, null, arrayOf(11L, 4L)))
        assertThrows(IllegalArgumentException::class.java) { compiled.invoke(max, null, arrayOf(null, 1L)) }
        val failure = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
            compiled.invoke(compare, target, arrayOf(1))
        }
        assertTrue(failure.targetException is ClassCastException)
        assertEquals(2, target.effects)
    }
    @Test fun generatedFieldReaderPreservesNullWrongReceiverStaticAndVolatileSemantics() {
        val members = MvelMembers(javaClass.classLoader!!)
        val value = Fields::class.java.getField("value")
        val volatile = LiveFields::class.java.getField("changing")
        val static = LiveFields::class.java.getField("global")
        val bean = Fields();val live = LiveFields()
        members.get(value, bean);members.get(volatile, live);members.get(static, null)
        val compiled = members.compile()!!
        assertNotNull(compiled.field(value))
        assertThrows(IllegalArgumentException::class.java) { compiled.get(value, "wrong") }
        assertThrows(NullPointerException::class.java) { compiled.get(value, null) }
        repeat(100) { i ->
            bean.value = i;live.changing = i;LiveFields.global = i
            assertEquals(i, compiled.get(value, bean))
            assertEquals(i, compiled.get(volatile, live))
            assertEquals(i, compiled.get(static, "ignored static receiver"))
        }
    }
    class LiveFields {
        @JvmField @Volatile var changing = 0
        companion object { @JvmField var global = 0 }
    }
    @Test fun generatedMembersWorkWithAnIsolatedHookTargetLoader() {
        val members=MvelMembers(object:ClassLoader(null){})
        val length=String::class.java.getMethod("length")
        assertEquals(3,members.invoke(length,"abc",emptyArray()))
        assertEquals(4,members.compile()!!.invoke(length,"abcd",emptyArray()))
        val widened=CharSequence::class.java.getMethod("length")
        val sequence=MvelMembers(javaClass.classLoader!!)
        assertEquals(3,sequence.invoke(widened,"abc",emptyArray()))
        assertEquals(4,sequence.compile()!!.invoke(widened,"abcd",emptyArray()))
    }
    @Test fun inaccessibleBindingLoaderKeepsReflectionWithoutAnExecutionFailure() {
        val writer=org.mvel2.asm.ClassWriter(org.mvel2.asm.ClassWriter.COMPUTE_MAXS)
        val name="com/hewei/hukori/foreign/Fields"
        writer.visit(org.mvel2.asm.Opcodes.V1_8,org.mvel2.asm.Opcodes.ACC_PUBLIC,name,null,"java/lang/Object",null)
        writer.visitField(org.mvel2.asm.Opcodes.ACC_PUBLIC or org.mvel2.asm.Opcodes.ACC_STATIC,"value","I",null,null).visitEnd()
        writer.visitEnd()
        val child=DefiningClassLoader(javaClass.classLoader)
        val foreign=child.defineClass(name.replace('/','.'),writer.toByteArray())
        val field=foreign.getField("value");field.setInt(null,7)
        val members=MvelMembers(javaClass.classLoader!!)
        assertEquals(7,members.get(field,null))
        assertNull(members.compile())
        assertEquals(7,members.get(field,null))
    }
    @Test fun preparedMvelIsolatesTypesAndDoesNotReplayNullResults() {
        MvelEngine().use { engine ->
            val prepared=engine.prepare("value + 1")
            val pool=java.util.concurrent.Executors.newFixedThreadPool(8)
            try {
                val jobs=(0 until 8).map { lane -> pool.submit {
                    repeat(100) {
                        val value:Any=if(lane%2==0)lane else "v$lane"
                        assertEquals(if(lane%2==0)lane+1 else "v${lane}1",prepared.execute(mapOf("value" to value),RunToken()))
                    }
                } }
                jobs.forEach { it.get(10,TimeUnit.SECONDS) }
                assertEquals(2,engine.diagnostics().size)
                prepared.close()
                assertTrue(engine.diagnostics().isEmpty())
                assertEquals("late1",prepared.execute(mapOf("value" to "late"),RunToken()))
                assertTrue(engine.diagnostics().isEmpty())
                val effects=java.util.concurrent.atomic.AtomicInteger()
                val sideEffect=engine.prepare("counter.incrementAndGet(); null")
                repeat(40) { assertNull(sideEffect.execute(mapOf("counter" to effects),RunToken())) }
                sideEffect.close()
                assertNull(sideEffect.execute(mapOf("counter" to effects),RunToken()))
                assertEquals(41,effects.get())
            } finally { pool.shutdownNow();prepared.close() }
        }
    }
    @Test fun engineProfilesStayBoundedAcrossPreparedAndDynamicSources() {
        MvelEngine(ScriptOptimization.SAFE).use { engine ->
            val prepared=(0..270).map { engine.prepare("$it + value") }
            prepared.forEach { it.execute(mapOf("value" to 1),RunToken()) }
            repeat(20) { engine.evaluate("$it + 1000",emptyMap(),RunToken()) }
            assertEquals(256,engine.diagnostics().size)
            prepared.forEach { it.close() }
            assertEquals(20,engine.diagnostics().size)
        }
    }
    @Test fun evictedCandidateRetainsCodeBudgetUntilItsActiveCallFinishes() {
        val time=AtomicLong(1);val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val pool=java.util.concurrent.Executors.newSingleThreadExecutor()
        AdaptiveScheduler(AdaptivePolicy(hotCount=2,samples=2,amortizationRuns=16)).use { scheduler ->
            var block=false
            val safe=object:ScriptVariant {
                override val mode="safe"
                override fun execute(bindings:Map<String,Any?>,token:RunToken):Any {time.addAndGet(1000);return 7}
            }
            val script=AdaptiveScript("active",safe,scheduler,{
                object:ScriptVariant {
                    override val mode="fast"
                    override val bytes=128L
                    override fun execute(bindings:Map<String,Any?>,token:RunToken):Any {
                        time.incrementAndGet()
                        if(block){entered.countDown();check(release.await(5,TimeUnit.SECONDS))}
                        return 7
                    }
                }
            },time::get)
            try {
                repeat(2){script.execute(emptyMap(),RunToken())}
                val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
                while(script.snapshot().mode=="safe"&&System.nanoTime()<until)Thread.yield()
                repeat(31){script.execute(emptyMap(),RunToken())}
                assertEquals(ScriptTier.OPTIMIZED,script.snapshot().state)
                block=true
                val job=pool.submit<Any?> {
                    var result: Any?
                    do { result = script.execute(emptyMap(),RunToken()) } while (entered.count > 0)
                    result
                }
                assertTrue(entered.await(2,TimeUnit.SECONDS))
                script.close()
                assertEquals(128L,scheduler.reservedBytes())
                release.countDown();assertEquals(7,job.get(2,TimeUnit.SECONDS))
                assertEquals(0L,scheduler.reservedBytes())
            } finally { release.countDown();script.close();pool.shutdownNow() }
        }
    }
    @Test fun mvelSleepLoopsDoNotDependOnOptimizerTiming() {
        MvelEngine().use { engine->
            for(delay in listOf(0,1,3)){
                assertEquals(72,engine.evaluate("int delay=$delay; int n=0; for(i=0;i<72;i++){Thread.sleep(delay);n++;} n;",emptyMap(),RunToken()))
            }
        }
    }
    class Effects {
        private val count=java.util.concurrent.atomic.AtomicInteger()
        fun touch(){count.incrementAndGet()}
        fun get()=count.get()
    }
    @Test fun automaticRhinoExecutesGeneratedCodeWithOneSideEffectPerInvocation() {
        val effects=Effects()
        val source="counter.touch();var s=0;for(var i=0;i<4000;i++)s+=i;s;"
        RhinoEngine().use { engine ->
            var calls=0
            val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(8)
            while (calls<600 && System.nanoTime()<until) {
                assertEquals("7998000",engine.evaluate(source,mapOf("counter" to effects),RunToken()))
                calls++
                if(calls>=64&&engine.diagnostics().single().optimizedNanos>0)break
            }
            assertEquals(calls,effects.get())
            assertTrue(engine.diagnostics().single().optimizedNanos>0)
        }
    }
    @Test fun compiledRhinoMatchesInterpreterForRuntimeOperationsAndIsolation() {
        val examples=listOf(
            "var a=[1,2,3];var s=0;for(var i=0;i<a.length;i++)s+=a[i];s;",
            "var obj={n:1};obj.n+=2;obj['n']=obj.n+4;obj.n;",
            "var x='5'; (+x)+(x==5?2:0)+(x===5?0:3);",
            "function f(a){return a>2?a*3:a+1;} f(4);",
            "var s=0;for(var i=0;i<10;i++){try{if(i==3)throw Error('x');s+=i;}catch(e){s++;}}s;",
            "importClass(java.lang.Integer);Integer.parseInt('11');",
            "Array.prototype.hukori=9;[1].hukori;",
            "var x={a:()=>7};x.a?.();",
            "function* f(){yield 1;yield 2;}var it=f();it.next().value+it.next().value;",
            "var r=new JavaAdapter(java.lang.Runnable,{run:function(){}});r.run();'ok';",
            "const n=7;let s=0;for(let i=0;i<n;i++)s+=i;s;"
        )
        fun run(source:String,compiled:Boolean):String {
            val cx=Context.enter()
            try{cx.setInterpretedMode(true);cx.maximumInterpreterStackDepth=128;cx.setInterpretedMode(!compiled)
                cx.languageVersion=Context.VERSION_ES6;cx.instructionObserverThreshold=1000
                return Context.toString(cx.evaluateString(ImporterTopLevel(cx),source,"operations.js",1,null))
            }finally{Context.exit()}
        }
        examples.forEach{assertEquals(it,run(it,false),run(it,true))}
        assertEquals("undefined",run("typeof Array.prototype.hukori;",true))
    }
    @Test fun compiledRhinoKeepsCancellationAndRecursionBound() {
        val factory=object:ContextFactory(){
            override fun makeContext()=super.makeContext().apply{setInterpretedMode(true);maximumInterpreterStackDepth=128;setInterpretedMode(false);instructionObserverThreshold=1000}
            override fun observeInstructionCount(cx:Context,count:Int){throw DeadlineExceeded()}
        }
        val cx=factory.enterContext()
        try{assertThrows(DeadlineExceeded::class.java){cx.evaluateString(ImporterTopLevel(cx),"while(true){}","deadline.js",1,null)}}finally{Context.exit()}
        val bounded=Context.enter()
        try{
            bounded.setInterpretedMode(true);bounded.maximumInterpreterStackDepth=16;bounded.setInterpretedMode(false)
            assertThrows(EvaluatorException::class.java){bounded.evaluateString(ImporterTopLevel(bounded),"function f(){f();} f();","depth.js",1,null)}
            assertEquals("3",Context.toString(bounded.evaluateString(ImporterTopLevel(bounded),"1+2","after.js",1,null)))
        }finally{Context.exit()}
    }
}
