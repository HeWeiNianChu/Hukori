package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import kotlin.coroutines.ContinuationInterceptor

class IsolatedScriptDispatchTest {
    private fun domain(nodes:List<ScriptNode>,condition:Boolean=false)=ScriptNode(
        provider=if(condition)ExecutionDomains.CONDITION else ExecutionDomains.ACTION,
        configuration=ExecutionDomains.config(ExecutionDomainSpec(
            actions=if(condition)emptyList()else nodes,
            condition=if(condition)FlowCondition(children=nodes.map {FlowCondition(node=it)})else FlowCondition())))

    @Test fun parallelScriptLeavesStartOnTheirSelectedDispatcherAndNativeKeepsEngineContext() {
        val workers=ConcurrentHashMap<ScriptThread,Thread>()
        val dispatchers=ScriptThread.entries.associateWith { affinity ->
            Executors.newSingleThreadExecutor { task -> Thread(task,"owned-domain-$affinity").also {workers[affinity]=it} }.asCoroutineDispatcher()
        }
        try {
            for(condition in listOf(false,true)) {
                LocalRuntimeHost(null,ShellExecutor()).use { base ->
                    val calls=ConcurrentHashMap.newKeySet<ScriptThread>()
                    val host=object:RuntimeHost by base {
                        override fun scriptDispatcher(thread:ScriptThread)=dispatchers.getValue(thread)
                        override suspend fun onThreadSuspending(thread:ScriptThread,token:RunToken,block:()->Any?):Any? {
                            val selected=dispatchers.getValue(thread)
                            assertSame("child must start on its actual script dispatcher",selected,currentCoroutineContext()[ContinuationInterceptor])
                            return onScriptDispatcherSuspending(selected,token) {
                                assertSame(workers[thread],Thread.currentThread())
                                assertTrue(ScriptOrigin.active());calls.add(thread);block()
                            }
                        }
                    }
                    val done=LinkedBlockingQueue<ExecutionRecord>();val retired=CountDownLatch(1)
                    var nativeCalls=0
                    RuleEngine("isolated-dispatch",host=host,changed={if(it.status!=RunStatus.RUNNING)done.offer(it)},configureHandlers={handlers ->
                        handlers.register("test.native",ActionHandler{_,_,_->
                            assertFalse("native handler moved onto a script worker",Thread.currentThread() in workers.values)
                            nativeCalls++;true
                        },ConditionHandler{it==true})
                    }).use { engine ->
                        val nodes=ScriptThread.entries.map {ScriptNode(language=Language.MVEL,source="true",thread=it)}+ScriptNode(provider="test.native")
                        val scope=domain(nodes,condition)
                        val rule=RuleDefinition(hook=null,conditions=if(condition)listOf(scope)else emptyList(),actions=if(condition)emptyList()else listOf(scope))
                        engine.prepareRule(rule);engine.run(rule,retirementLease=AutoCloseable{retired.countDown()})
                        val record=requireNotNull(done.poll(10,TimeUnit.SECONDS))
                        assertEquals(record.error,RunStatus.SUCCESS,record.status)
                        assertEquals(ScriptThread.entries.toSet(),calls)
                        assertEquals(1,nativeCalls)
                        assertEquals(nodes.size,record.steps.count {step->nodes.any{it.id==step.nodeId}})
                        assertTrue(retired.await(5,TimeUnit.SECONDS))
                        engine.close();assertTrue(engine.awaitClosed(5000))
                    }
                }
            }
        } finally {dispatchers.values.forEach{it.close()}}
    }

    @Test fun scriptReturnedDialogCallbacksReturnToEngineForBothDomainStrategies() {
        val scriptThread=java.util.concurrent.atomic.AtomicReference<Thread>()
        Executors.newSingleThreadExecutor { task -> Thread(task,"owned-returned-dialog").also(scriptThread::set) }.asCoroutineDispatcher().use { selected ->
            for(mode in FlowExecution.entries) {
                LocalRuntimeHost(null,ShellExecutor()).use { base ->
                    val callback=ScriptNode(provider="test.dialog.callback")
                    val reply=DialogResult(DialogSpec(),DialogReply("confirmed","ok"),emptyMap(),listOf(DialogActionStep(node=callback)))
                    val host=object:RuntimeHost by base {
                        override fun handles()=mapOf("providedDialog" to reply)
                        override fun scriptDispatcher(thread:ScriptThread)=selected
                        override suspend fun <T> scriptSequence(thread:ScriptThread,block:suspend ()->T):T = withContext(selected) { block() }
                        override suspend fun onThreadSuspending(thread:ScriptThread,token:RunToken,block:()->Any?):Any? =
                            onScriptDispatcherSuspending(selected,token,block)
                    }
                    val done=LinkedBlockingQueue<ExecutionRecord>();val retired=CountDownLatch(1)
                    val calls=java.util.concurrent.atomic.AtomicInteger()
                    RuleEngine("script-dialog-callback",host=host,changed={if(it.status!=RunStatus.RUNNING)done.offer(it)},configureHandlers={handlers ->
                        handlers.register("test.dialog.callback",ActionHandler { _,_,_ ->
                            assertNotSame("native callback inherited script worker ($mode)",scriptThread.get(),Thread.currentThread())
                            calls.incrementAndGet();true
                        },ConditionHandler { it==true })
                    }).use { engine ->
                        val scope=domain(listOf(ScriptNode(language=Language.MVEL,source="providedDialog"),ScriptNode(language=Language.MVEL,source="true")))
                        val configured=ExecutionDomains.withSpec(scope,ExecutionDomains.parse(scope).copy(execution=mode))
                        val rule=RuleDefinition(hook=null,actions=listOf(configured))
                        engine.prepareRule(rule);engine.run(rule,retirementLease=AutoCloseable {retired.countDown()})
                        val record=requireNotNull(done.poll(10,TimeUnit.SECONDS))
                        assertEquals("$mode: ${record.error}",RunStatus.SUCCESS,record.status)
                        assertEquals(1,calls.get())
                        assertEquals(1,record.steps.count {it.nodeId==callback.id && it.status==RunStatus.SUCCESS})
                        assertTrue(retired.await(5,TimeUnit.SECONDS))
                        engine.close();assertTrue(engine.awaitClosed(5000))
                    }
                }
            }
        }
    }

    @Test fun soleParallelChildCannotPublishBindingsWhenItFails() {
        val read=ScriptNode(provider="test.read")
        val scope=domain(listOf(ScriptNode(provider="test.fail",outputKey="unpublished"))).copy(continueOnError=true)
        val done=LinkedBlockingQueue<ExecutionRecord>();val retired=CountDownLatch(1)
        LocalRuntimeHost(null,ShellExecutor()).use {host->
            RuleEngine("single-isolation",host=host,changed={if(it.status!=RunStatus.RUNNING)done.offer(it)},configureHandlers={h->
                // Exercise the real partial-output failure path without mutating the read-only handler API.
                h.register("test.fail",ActionHandler{_,_,_->throw ApplicationActionFailure(mapOf("changed" to true))},ConditionHandler{true})
                h.register("test.read",ActionHandler{_,bindings,_->assertFalse(bindings.containsKey("unpublished"));"unchanged"},ConditionHandler{true})
            }).use {engine->
                engine.run(RuleDefinition(hook=null,actions=listOf(scope,read)),retirementLease=AutoCloseable{retired.countDown()})
                val record=requireNotNull(done.poll(10,TimeUnit.SECONDS))
                assertEquals(RunStatus.FAILED,record.status)
                assertEquals(RunStatus.SUCCESS,record.steps.first{it.nodeId==read.id}.status)
                assertTrue(retired.await(5,TimeUnit.SECONDS))
                engine.close();assertTrue(engine.awaitClosed(5000))
            }
        }
    }

    @Test fun directlyDispatchedChildKeepsResourcesUntilItsBlockingCallReallyReturns() {
        val selected=Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val entered=CountDownLatch(1);val release=CompletableFuture<Unit>();val retired=CountDownLatch(1)
        val done=LinkedBlockingQueue<ExecutionRecord>()
        LocalRuntimeHost(null,ShellExecutor()).use {base->
            val host=object:RuntimeHost by base {
                override fun scriptDispatcher(thread:ScriptThread)=selected
                override suspend fun onThreadSuspending(thread:ScriptThread,token:RunToken,block:()->Any?):Any? {
                    assertSame(selected,currentCoroutineContext()[ContinuationInterceptor])
                    return onScriptDispatcherSuspending(selected,token) {
                        entered.countDown();release.join();block()
                    }
                }
            }
            val engine=RuleEngine("direct-child-retirement",host=host,changed={if(it.status!=RunStatus.RUNNING)done.offer(it)})
            try {
                val rule=RuleDefinition(hook=null,actions=listOf(domain(List(2){ScriptNode(language=Language.MVEL,source="true")})))
                val id=engine.run(rule,retirementLease=AutoCloseable{retired.countDown()})
                assertTrue(entered.await(5,TimeUnit.SECONDS));engine.cancel(id)
                assertEquals(RunStatus.CANCELLED,done.poll(5,TimeUnit.SECONDS)?.status)
                assertEquals(1L,retired.count);assertFalse(engine.isIdleForReload())
                engine.close();assertFalse(engine.awaitClosed(50))
                release.complete(Unit);assertTrue(retired.await(5,TimeUnit.SECONDS));assertTrue(engine.awaitClosed(5000))
                val clean=CompletableFuture<Boolean>()
                selected.dispatch(kotlin.coroutines.EmptyCoroutineContext){clean.complete(!Thread.currentThread().isInterrupted && !ScriptOrigin.active())}
                assertTrue(clean.get(5,TimeUnit.SECONDS))
            } finally {release.complete(Unit);engine.close();selected.close()}
        }
    }
}
