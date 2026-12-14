package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.*

class ScreenshotRuntimeTest {
    private fun image()=ScreenshotResult("content://fixture/image",width=20,height=30,displayId=0,capturedAt=100,rectangle=ScreenshotRect(0,0,20,30),mimeType="image/png",temporary=true)
    @Test fun outputRemainsReadableInLaterNodesAndReleasesOnActualRunExit() {
        val alive=AtomicBoolean();val released=CountDownLatch(1);val ended=CountDownLatch(1);val terminal=AtomicReference<ExecutionRecord>()
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val port=object:ScreenshotPort {
                override fun capture(spec:ScreenshotSpec,token:RunToken,complete:(Result<ScreenshotResult>)->Unit):AutoCloseable {
                    alive.set(true);token.ownUntilExecutionEnds(AutoCloseable { alive.set(false);released.countDown() })
                    complete(Result.success(image()));return AutoCloseable {}
                }
            }
            RuleEngine("owned-screenshot",host=host,configureHandlers={ handlers ->
                ScreenshotRuntime.register(handlers,host,port)
                handlers.register("fixture.read",ActionHandler { _,bindings,_ ->
                    assertTrue(alive.get());assertEquals(20,(bindings["image"] as Map<*,*>)["width"]);true
                },ConditionHandler { it as Boolean })
            },changed={ if(it.status!=RunStatus.RUNNING) { terminal.set(it);ended.countDown() } }).use { engine ->
                engine.run(RuleDefinition(hook=null,actions=listOf(ScriptNode(provider=ScreenshotAction.PROVIDER,outputKey="image"),ScriptNode(provider="fixture.read"))))
                assertTrue(ended.await(5,TimeUnit.SECONDS));assertEquals(terminal.get().error,RunStatus.SUCCESS,terminal.get().status)
                assertTrue("actual execution exit releases the image",released.await(5,TimeUnit.SECONDS));assertFalse(alive.get())
            }
        }
    }
    @Test fun pendingSelectionDoesNotOccupyEngineWorkersAndLateResultDoesNotRunTail() {
        val started=CountDownLatch(1);val cancelled=CountDownLatch(1);val fastEnded=CountDownLatch(1)
        val callback=AtomicReference<(Result<ScreenshotResult>)->Unit>();val tails=AtomicInteger()
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val port=object:ScreenshotPort {
                override fun capture(spec:ScreenshotSpec,token:RunToken,complete:(Result<ScreenshotResult>)->Unit):AutoCloseable {
                    callback.set(complete);started.countDown();return AutoCloseable { cancelled.countDown() }
                }
            }
            RuleEngine("owned-screenshot",host=host,configureHandlers={ handlers ->
                ScreenshotRuntime.register(handlers,host,port)
                handlers.register("fixture.tail",ActionHandler { _,_,_->tails.incrementAndGet() },ConditionHandler {true})
            },changed={ if(it.ruleId=="fast" && it.status==RunStatus.SUCCESS)fastEnded.countDown() }).use { engine ->
                val pending=engine.run(RuleDefinition(id="pending",hook=null,actions=listOf(ScriptNode(provider=ScreenshotAction.PROVIDER),ScriptNode(provider="fixture.tail"))))
                assertTrue(started.await(3,TimeUnit.SECONDS))
                engine.run(RuleDefinition(id="fast",hook=null,actions=listOf(ScriptNode(source="42"))))
                assertTrue(fastEnded.await(3,TimeUnit.SECONDS))
                engine.cancel(pending);assertTrue(cancelled.await(3,TimeUnit.SECONDS))
                callback.get()(Result.success(image()));assertEquals(0,tails.get())
                assertEquals(RunStatus.CANCELLED,engine.records().first { it.id==pending }.status)
            }
        }
    }
    @Test fun parallelBranchImagesSurviveUntilTheParentExecutionExits() {
        val alive=AtomicInteger();val released=CountDownLatch(2);val ended=CountDownLatch(1)
        val terminal=AtomicReference<ExecutionRecord>()
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val port=object:ScreenshotPort {
                override fun capture(spec:ScreenshotSpec,token:RunToken,complete:(Result<ScreenshotResult>)->Unit):AutoCloseable {
                    alive.incrementAndGet();token.ownUntilExecutionEnds(AutoCloseable { alive.decrementAndGet();released.countDown() })
                    complete(Result.success(image()));return AutoCloseable {}
                }
            }
            RuleEngine("screenshot-branches",host=host,configureHandlers={ handlers ->
                ScreenshotRuntime.register(handlers,host,port)
                handlers.register("fixture.read",ActionHandler { _,bindings,_ ->
                    assertEquals(2,alive.get());assertEquals(20,(bindings["first"] as Map<*,*>)["width"])
                    assertEquals(20,(bindings["second"] as Map<*,*>)["width"]);true
                },ConditionHandler { it as Boolean })
            },changed={if(it.status!=RunStatus.RUNNING){terminal.set(it);ended.countDown()}}).use { engine ->
                val branch=FlowBranch(condition=FlowCondition(node=ScriptNode(language=Language.MVEL,source="true")),
                    block=FlowBlock(listOf(ScriptNode(provider=ScreenshotAction.PROVIDER,outputKey="first"),
                        ScriptNode(provider=ScreenshotAction.PROVIDER,outputKey="second")),FlowExecution.PARALLEL))
                engine.run(RuleDefinition(hook=null,actions=listOf(ScriptNode(provider=FlowCapabilities.IF,
                    configuration=FlowCapabilities.config(FlowSpec(branches=listOf(branch)))),ScriptNode(provider="fixture.read"))))
                assertTrue(ended.await(5,TimeUnit.SECONDS));assertEquals(terminal.get().error,RunStatus.SUCCESS,terminal.get().status)
                assertTrue(released.await(5,TimeUnit.SECONDS));assertEquals(0,alive.get())
            }
        }
    }
    @Test fun cancellationDoesNotReleaseAnImageWhileAChildStillUsesIt() {
        val alive = AtomicBoolean()
        val entered = CountDownLatch(1)
        val exit = CompletableFuture<Unit>()
        val aliveAtExit = CompletableFuture<Boolean>()
        val released = CountDownLatch(1)
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val port=object:ScreenshotPort {
                override fun capture(spec:ScreenshotSpec,token:RunToken,complete:(Result<ScreenshotResult>)->Unit):AutoCloseable {
                    alive.set(true);token.ownUntilExecutionEnds(AutoCloseable { alive.set(false);released.countDown() })
                    complete(Result.success(image()));return AutoCloseable {}
                }
            }
            RuleEngine("screenshot-cancel",host=host,configureHandlers={ handlers ->
                ScreenshotRuntime.register(handlers,host,port)
                handlers.register("fixture.using",ActionHandler { _,_,_ ->
                    entered.countDown()
                    // Cancellation can interrupt both the token handler and the runner. Hold the
                    // image until the test releases this child, regardless of either interrupt.
                    exit.join()
                    aliveAtExit.complete(alive.get())
                    true
                },ConditionHandler {true})
            }).use { engine ->
                val id=engine.run(RuleDefinition(hook=null,actions=listOf(ScriptNode(provider=ScreenshotAction.PROVIDER),ScriptNode(provider="fixture.using"))))
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    engine.cancel(id)
                    assertTrue("Child still holds the image after cancellation", alive.get())
                } finally {
                    exit.complete(Unit)
                }
                assertTrue("Image must survive the child's last read", aliveAtExit.get(5, TimeUnit.SECONDS))
                assertTrue(released.await(5, TimeUnit.SECONDS))
                assertFalse(alive.get())
            }
        }
    }

}
