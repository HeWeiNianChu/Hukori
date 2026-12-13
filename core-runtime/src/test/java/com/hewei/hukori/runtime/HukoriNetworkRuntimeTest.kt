package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Test
import org.junit.Assert.*
import java.io.Closeable
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference

class HukoriNetworkRuntimeTest {
    @Test fun sequentialReferencesSeeEarlierOutputsAndLaterActionsSeeNativeTypes() {
        val lane=Executors.newSingleThreadExecutor()
        val ended=CountDownLatch(1);val record=AtomicReference<ExecutionRecord>()
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val port=object:HukoriNetworkPort {
                override val control:Executor=lane
                override fun request(spec:HukoriHttpRequestSpec,session:String,complete:(HukoriHttpOutcome)->Unit):Closeable {
                    if(spec.id=="second")assertEquals("https://example.invalid/201",spec.url)
                    complete(HukoriHttpOutcome(spec.id,status=201,success=true,body="private-content",state=HukoriHttpState.COMPLETED))
                    return Closeable {}
                }
                override fun endSession(session:String) {}
                override fun download(spec:HukoriDownloadSpec,complete:(Result<HukoriDownloadTaskSnapshot>)->Unit)=Closeable {}
            }
            RuleEngine("owned-network",host=host,configureHandlers={ handlers ->
                HukoriNetworkRuntime.register(handlers,host,port)
                handlers.register("fixture.read",ActionHandler { _,bindings,_ ->
                    assertEquals(201,bindings["code"]);assertEquals("private-content",bindings["text"]);true
                },ConditionHandler { true })
            },changed={ if(it.status!=RunStatus.RUNNING) { record.set(it);ended.countDown() } }).use { engine ->
                val first=HukoriHttpRequestSpec(id="first",url="https://example.invalid",outputs=listOf(HukoriHttpOutput(field=HukoriHttpOutputField.STATUS,name="code")))
                val second=HukoriHttpRequestSpec(id="second",url="https://example.invalid/{code}",outputs=listOf(HukoriHttpOutput(field=HukoriHttpOutputField.BODY,name="text")))
                engine.run(RuleDefinition(hook=null,actions=listOf(ScriptNode(provider=HukoriNetworkActions.HTTP,configuration=HukoriNetworkActions.configuration(HukoriHttpBatchSpec(requests=listOf(first,second)))),ScriptNode(provider="fixture.read"))))
                assertTrue(ended.await(5,TimeUnit.SECONDS));assertEquals(record.get().error,RunStatus.SUCCESS,record.get().status)
                assertFalse(Wire.json.encodeToString(record.get()).contains("private-content"))
            }
        }
        lane.shutdown();assertTrue(lane.awaitTermination(5,TimeUnit.SECONDS))
    }
    @Test fun mergedGestureAndNetworkHandlersKeepBothOutputContracts() {
        val ended=CountDownLatch(1);val record=AtomicReference<ExecutionRecord>()
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            RuleEngine("owned-network-gesture-integration",host=host,configureHandlers={ handlers ->
                handlers.register(HukoriNetworkActions.HTTP,ActionHandler { _,_,_ ->
                    HukoriNetworkActionResult(mapOf("httpCode" to 201),listOf(mapOf("success" to true)),"httpResults")
                },ConditionHandler { false })
                handlers.register(GestureCapabilities.STOP,ActionHandler { _,_,_ -> mapOf("status" to "STOPPED") },ConditionHandler { false })
                handlers.register("fixture.check-merged-outputs",ActionHandler { _,bindings,_ ->
                    assertEquals(201,bindings["httpCode"])
                    assertEquals(listOf(mapOf("success" to true)),bindings["httpResults"])
                    assertEquals(mapOf("status" to "STOPPED"),bindings["gestureResult"])
                    true
                },ConditionHandler { true })
            },changed={ if(it.status!=RunStatus.RUNNING) { record.set(it);ended.countDown() } }).use { engine ->
                engine.run(RuleDefinition(hook=null,actions=listOf(
                    ScriptNode(provider=HukoriNetworkActions.HTTP),ScriptNode(provider=GestureCapabilities.STOP),
                    ScriptNode(provider="fixture.check-merged-outputs"))))
                assertTrue(ended.await(5,TimeUnit.SECONDS));assertEquals(record.get().error,RunStatus.SUCCESS,record.get().status)
            }
        }
    }

    @Test fun asynchronousHttpResultsSurviveParallelDomainPublicationWithRedaction() {
        val lane=Executors.newSingleThreadExecutor()
        val callbacks=ConcurrentHashMap<String,(HukoriHttpOutcome)->Unit>()
        val entered=CountDownLatch(2);val sessions=CountDownLatch(2)
        val done=CompletableFuture<ExecutionRecord>();val retired=CountDownLatch(1)
        try { LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val port=object:HukoriNetworkPort {
                override val control:Executor=lane
                override fun request(spec:HukoriHttpRequestSpec,session:String,complete:(HukoriHttpOutcome)->Unit):Closeable {
                    callbacks[spec.id]=complete;entered.countDown();return Closeable {}
                }
                override fun endSession(session:String) { sessions.countDown() }
                override fun download(spec:HukoriDownloadSpec,complete:(Result<HukoriDownloadTaskSnapshot>)->Unit):Closeable=error("Not a download fixture")
            }
            RuleEngine("network-domain-integration",host=host,configureHandlers={ handlers ->
                HukoriNetworkRuntime.register(handlers,host,port)
                handlers.register("fixture.network-domain-results",ActionHandler { _,bindings,_ ->
                    for(name in listOf("first","second")) {
                        assertEquals(201,bindings["${name}Code"])
                        assertEquals("private-$name",bindings["${name}Body"])
                        val summary=bindings["${name}Summary"] as List<*>
                        assertEquals(name,(summary.single() as Map<*,*>)["requestId"])
                    }
                    true
                },ConditionHandler { false })
            },changed={ if(it.status!=RunStatus.RUNNING)done.complete(it) }).use { engine ->
                val children=listOf("first","second").map { name ->
                    val request=HukoriHttpRequestSpec(id=name,url="https://example.invalid/$name",outputs=listOf(
                        HukoriHttpOutput(field=HukoriHttpOutputField.STATUS,name="${name}Code"),
                        HukoriHttpOutput(field=HukoriHttpOutputField.BODY,name="${name}Body")))
                    ScriptNode(provider=HukoriNetworkActions.HTTP,outputKey="${name}Summary",
                        configuration=HukoriNetworkActions.configuration(HukoriHttpBatchSpec(requests=listOf(request))))
                }
                val scope=ScriptNode(provider=ExecutionDomains.ACTION,configuration=ExecutionDomains.config(ExecutionDomainSpec(actions=children)))
                engine.run(RuleDefinition(hook=null,actions=listOf(scope,ScriptNode(provider="fixture.network-domain-results"))),
                    retirementLease=AutoCloseable { retired.countDown() })
                assertTrue(entered.await(5,TimeUnit.SECONDS))
                for(name in listOf("second","first"))callbacks.getValue(name)(HukoriHttpOutcome(name,status=201,success=true,body="private-$name",state=HukoriHttpState.COMPLETED))
                val record=done.get(5,TimeUnit.SECONDS)
                assertEquals(record.error,RunStatus.SUCCESS,record.status)
                assertTrue(sessions.await(5,TimeUnit.SECONDS));assertTrue(retired.await(5,TimeUnit.SECONDS))
                assertFalse(Wire.json.encodeToString(record).contains("private-"))
                assertFalse(engine.executionOutput(record.id,0).data.contains("private-"))
                engine.close();assertTrue(engine.awaitClosed(5000))
            }
        } } finally { lane.shutdown();assertTrue(lane.awaitTermination(5,TimeUnit.SECONDS)) }
    }

    @Test fun cancelledDomainRejectsLateHttpResultAndRetiresSession() {
        val lane=Executors.newSingleThreadExecutor()
        val callback=CompletableFuture<(HukoriHttpOutcome)->Unit>()
        val cancelled=CountDownLatch(1);val sessionEnded=CountDownLatch(1)
        val done=CompletableFuture<ExecutionRecord>();val retired=CountDownLatch(1)
        val laterActions=java.util.concurrent.atomic.AtomicInteger()
        try { LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val port=object:HukoriNetworkPort {
                override val control:Executor=lane
                override fun request(spec:HukoriHttpRequestSpec,session:String,complete:(HukoriHttpOutcome)->Unit):Closeable {
                    callback.complete(complete);return Closeable { cancelled.countDown() }
                }
                override fun endSession(session:String) { sessionEnded.countDown() }
                override fun download(spec:HukoriDownloadSpec,complete:(Result<HukoriDownloadTaskSnapshot>)->Unit):Closeable=error("Not a download fixture")
            }
            RuleEngine("network-domain-cancellation",host=host,configureHandlers={ handlers ->
                HukoriNetworkRuntime.register(handlers,host,port)
                handlers.register("fixture.after-cancel",ActionHandler { _,_,_ -> laterActions.incrementAndGet() },ConditionHandler { false })
            },changed={ if(it.status!=RunStatus.RUNNING)done.complete(it) }).use { engine ->
                val request=HukoriHttpRequestSpec(id="late",url="https://example.invalid/late",outputs=listOf(HukoriHttpOutput(field=HukoriHttpOutputField.BODY,name="lateBody")))
                val action=ScriptNode(provider=HukoriNetworkActions.HTTP,configuration=HukoriNetworkActions.configuration(HukoriHttpBatchSpec(requests=listOf(request))))
                val scope=ScriptNode(provider=ExecutionDomains.ACTION,configuration=ExecutionDomains.config(ExecutionDomainSpec(actions=listOf(action))))
                val id=engine.run(RuleDefinition(hook=null,actions=listOf(scope,ScriptNode(provider="fixture.after-cancel"))),
                    retirementLease=AutoCloseable { retired.countDown() })
                val complete=callback.get(5,TimeUnit.SECONDS)
                lane.submit {}.get(5,TimeUnit.SECONDS) // The transport handle is installed before cancellation.
                engine.cancel(id);assertTrue(cancelled.await(5,TimeUnit.SECONDS))
                assertEquals(RunStatus.CANCELLED,done.get(5,TimeUnit.SECONDS).status)
                complete(HukoriHttpOutcome("late",status=200,success=true,body="private-late-body",state=HukoriHttpState.COMPLETED))
                assertTrue(sessionEnded.await(5,TimeUnit.SECONDS));assertTrue(retired.await(5,TimeUnit.SECONDS))
                lane.submit {}.get(5,TimeUnit.SECONDS)
                assertEquals(0,laterActions.get())
                assertFalse(Wire.json.encodeToString(engine.executionRecords(listOf(id)).single()).contains("private-late-body"))
                engine.close();assertTrue(engine.awaitClosed(5000))
            }
        } } finally { lane.shutdown();assertTrue(lane.awaitTermination(5,TimeUnit.SECONDS)) }
    }

}
