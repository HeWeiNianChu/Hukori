package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ApplicationServiceRuntimeTest {
    private fun plan(id: String, vararg values: Pair<String,String>) = ApplicationServices.parse(ScriptNode(provider=id,configuration=values.associate { it.first to JsonPrimitive(it.second) }))
    @Test fun memoryKeepsBytesForEveryOperator() {
        for((op,match) in mapOf("GT" to true,"GE" to true,"EQ" to false,"NE" to true,"LT" to false,"LE" to false))
            assertEquals(op,match,ApplicationServiceRuntime.matches(plan(ApplicationServices.MEMORY,"value" to "1","compare" to op),0,1048577L))
        assertTrue(ApplicationServiceRuntime.matches(plan(ApplicationServices.MEMORY,"value" to "1.5","compare" to "EQ"),0,1572864L))
        assertThrows(CapabilityUnavailable::class.java) { ApplicationServiceRuntime.matches(plan(ApplicationServices.MEMORY),0,-1L) }
    }
    @Test fun serviceNeedsLiveIdentityAndDoesNotConfuseRestartWithBoundService() {
        val component=ApplicationServices.component("com.test.app/.Service")
        val plan=plan(ApplicationServices.SERVICE_RUNNING,"components" to component.flattened)
        val service=ApplicationServiceRuntime.Service(component,10001,44,false)
        val live=ApplicationServiceRuntime.Process("com.test.app:worker",10001,44)
        fun match(s:ApplicationServiceRuntime.Service=service,p:ApplicationServiceRuntime.Process=live)=ApplicationServiceRuntime.matches(plan,0,ApplicationServiceRuntime.Services(listOf(s),listOf(p)))
        assertTrue(match());assertFalse(match(service.copy(restarting=true)));assertFalse(match(p=live.copy(uid=110001)));assertFalse(match(p=live.copy(pid=45)))
        assertThrows(CapabilityUnavailable::class.java) { ApplicationServiceRuntime.matches(plan,0,ApplicationServiceRuntime.Services(emptyList(),emptyList(),false)) }
    }
    @Test fun focusAbsenceDiffersFromAnotherUserAndVisibleSplitScreenSupportsAll() {
        val focus=plan(ApplicationServices.WINDOW_FOCUS,"packages" to "com.test.app")
        assertFalse(ApplicationServiceRuntime.matches(focus,0,ApplicationServiceRuntime.Window(null,null,3)))
        assertFalse(ApplicationServiceRuntime.matches(focus,0,ApplicationServiceRuntime.Window(10,"com.test.app",3)))
        assertTrue(ApplicationServiceRuntime.matches(focus,0,ApplicationServiceRuntime.Window(0,"com.test.app",3)))
        val a=ApplicationServices.component("com.test.app/.A");val b=ApplicationServices.component("com.test.app/.B")
        val visible=plan(ApplicationServices.ACTIVITY_VISIBLE,"components" to "${a.flattened}\n${b.flattened}","combination" to "ALL")
        val rows=listOf(a,b).map { ApplicationServiceRuntime.Activity(it,0,3,true) }
        assertTrue(ApplicationServiceRuntime.matches(visible,0,ApplicationServiceRuntime.Activities(3,rows)))
        assertFalse(ApplicationServiceRuntime.matches(visible,0,ApplicationServiceRuntime.Activities(4,rows)))
        assertFalse(ApplicationServiceRuntime.matches(visible,0,ApplicationServiceRuntime.Activities(3,rows.map { it.copy(user=10) })))
    }
    @Test fun focusSharesPlatformRequestAndReleasesOnlyLastOwner() {
        var acquired=0;var released=0
        val owners=AudioFocusOwners { acquired++;AutoCloseable { released++ } }
        val a=owners.request("one",false,Any(),"a")!!
        val identity=Any();val b=owners.request("two",false,identity,"b")!!
        assertNull(owners.request("two",false,identity,"b"));assertEquals(1,acquired)
        a.close();assertEquals(0,released);b.close();assertEquals(1,released);b.close();assertEquals(1,released)
        assertTrue(owners.empty)
    }
    @Test fun persistentFocusIsIdempotentAndCommandReplacementCleansOnlyItsOwners() {
        var release=0; val owners=AudioFocusOwners { AutoCloseable { release++ } }
        owners.request("named",true,Any(),"a");assertNull(owners.request("named",true,Any(),"a"))
        assertNull(owners.request("named",true,Any(),"b"));assertEquals(1,owners.size)
        owners.changed(setOf("b"));assertEquals(1,owners.size)
        owners.request("other",true,Any(),"b")
        owners.changed(setOf("a"));assertEquals(1,owners.size);assertEquals(0,release)
        assertEquals(1,owners.release("other",true,Any()));assertEquals(1,release)
        assertEquals(0,owners.release("missing",true,Any()))
    }
    @Test fun deniedFocusHasNoOwnerAndPermanentLossDoesNotReacquire() {
        val denied=AudioFocusOwners { null }
        assertThrows(CapabilityUnavailable::class.java) { denied.request("id",false,Any(),"cmd") };assertTrue(denied.empty)
        var loss:(()->Unit)?=null;var acquired=0;var release=0
        val owners=AudioFocusOwners { callback -> loss=callback;acquired++;AutoCloseable { release++ } }
        owners.request("id",true,Any(),"cmd");loss!!();assertTrue(owners.empty);assertEquals(1,acquired);assertEquals(1,release)
    }
    @Test fun releaseFailureRetainsOwnerAndExecutionResourceCancelsLateAcquisition() {
        var fail=true;val owners=AudioFocusOwners { AutoCloseable { check(!fail) { "abandon failed" } } }
        val lease=owners.request("id",false,Any(),"cmd")!!
        assertThrows(IllegalStateException::class.java) { lease.close() };assertEquals(1,owners.size);assertFalse(owners.empty)
        fail=false;lease.close();assertTrue(owners.empty)
        val resources=ExecutionResources();val token=RunToken(executionResources=resources);resources.close()
        var cleaned=false;token.ownUntilExecutionEnds(AutoCloseable { cleaned=true });assertTrue(cleaned)
    }
    @Test fun failedLossCleanupCannotBeReusedAsGrantedFocus() {
        var acquired=0; var fail=true; var loss:(()->Unit)?=null
        val owners=AudioFocusOwners { callback -> acquired++;loss=callback;AutoCloseable { check(!fail) } }
        owners.request("old",true,Any(),"a")
        assertThrows(IllegalStateException::class.java) { loss!!() }
        assertEquals(0,owners.size);assertFalse(owners.empty)
        assertThrows(IllegalStateException::class.java) { owners.request("new",true,Any(),"b") }
        assertEquals(1,acquired)
        fail=false; owners.request("new",true,Any(),"b")
        assertEquals(2,acquired);assertEquals(1,owners.size);owners.close();assertTrue(owners.empty)
    }
    @Test fun staleExecutionLeaseAndStalePlatformLossCannotReleaseANewGrant() {
        var released=0;val callbacks=ArrayList<()->Unit>()
        val owners=AudioFocusOwners { callback -> callbacks+=callback;AutoCloseable { released++ } }
        val identity=Any();val old=owners.request("id",false,identity,"cmd")!!
        owners.release("id",false,identity)
        val fresh=owners.request("id",false,identity,"cmd")!!
        old.close()
        val stalePlatformLoss: () -> Unit = callbacks[0]
        stalePlatformLoss.invoke()
        assertEquals(1,owners.size);assertEquals(1,released)
        fresh.close();assertTrue(owners.empty);assertEquals(2,released)
    }
    @Test fun persistentOriginRequiresExactPublishedDefinition() {
        val rule=RuleDefinition(name="original",hook=null,automatic=false,enabled=true)
        val token=RunToken().apply { commandOwner=rule.id;commandDefinition=rule }
        assertTrue(token.matchesCommand(rule))
        assertFalse(token.matchesCommand(null));assertFalse(token.matchesCommand(rule.copy(enabled=false)))
        assertFalse(token.matchesCommand(rule.copy(name="replacement")))
    }

    @Test fun originChangeEventDoesNotReleaseARequestFromTheNewDefinition() {
        var released=0;val owners=AudioFocusOwners { AutoCloseable { released++ } }
        owners.request("old",true,Any(),"a","revision1")
        owners.request("new",true,Any(),"b","revision2")
        owners.invalidateChanged { "revision2" }
        assertEquals(1,owners.size);assertEquals(0,released)
        owners.invalidateChanged { null };assertTrue(owners.empty);assertEquals(1,released)
    }

    @Test fun enginePropagatesOriginThroughFlowsAndRunsResourceCleanupAtCommandEnd() {
        val seen=java.util.concurrent.atomic.AtomicReference<RuleDefinition>()
        val cleaned=java.util.concurrent.CountDownLatch(1)
        val completed=java.util.concurrent.LinkedBlockingQueue<ExecutionRecord>()
        val action=ScriptNode(provider=ApplicationServices.FOCUS)
        val flow=ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=listOf(
            FlowBranch(condition=FlowCondition(node=ScriptNode(language=Language.MVEL,source="true")),block=FlowBlock(listOf(action)))))))
        val rule=RuleDefinition(hook=null,actions=listOf(flow))
        RuleEngine("focus-origin",changed={ if(it.status!=RunStatus.RUNNING) completed.offer(it) },configureHandlers={ handlers ->
            handlers.register(ApplicationServices.FOCUS,ActionHandler { _,_,token ->
                seen.set(token.commandOrigin);token.ownUntilExecutionEnds(AutoCloseable { cleaned.countDown() });true
            },ConditionHandler { false })
        }).use { engine ->
            engine.prepareRule(rule);engine.run(rule)
            val result=requireNotNull(completed.poll(10,java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(result.error,RunStatus.SUCCESS,result.status)
            assertEquals(rule,seen.get());assertTrue(cleaned.await(3,java.util.concurrent.TimeUnit.SECONDS))
        }
    }

    @Test fun explicitDomainsKeepCommandOriginAndExecutionResourceOwnership() {
        for (mode in FlowExecution.entries) {
            val done = java.util.concurrent.CompletableFuture<ExecutionRecord>()
            val seen = java.util.concurrent.ConcurrentHashMap<String, RuleDefinition>()
            val released = java.util.concurrent.atomic.AtomicInteger()
            val actions = listOf("first", "second").map { ScriptNode(id=it, provider=ApplicationServices.FOCUS) }
            val domain = ScriptNode(provider=ExecutionDomains.ACTION,
                configuration=ExecutionDomains.config(ExecutionDomainSpec(execution=mode, actions=actions)))
            val rule = RuleDefinition(hook=null, actions=listOf(domain))
            val engine = RuleEngine("domain-focus-origin", changed={ if(it.status!=RunStatus.RUNNING)done.complete(it) }, configureHandlers={ handlers ->
                handlers.register(ApplicationServices.FOCUS, ActionHandler { node, _, token ->
                    seen[node.id]=requireNotNull(token.commandOrigin)
                    token.ownUntilExecutionEnds(AutoCloseable { released.incrementAndGet() })
                    true
                }, ConditionHandler { false })
            })
            try {
                engine.prepareRule(rule); engine.run(rule)
                val result=done.get(8, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(result.error, RunStatus.SUCCESS, result.status)
                assertEquals(mapOf("first" to rule, "second" to rule), seen)
            } finally { engine.close(); assertTrue(engine.awaitClosed(5000)) }
            assertEquals(2, released.get())
        }
    }

    @Test fun executionEndReleasesAllItsIdsButKeepsOtherRunsAndPersistentOwners() {
        var released = 0
        val owners = AudioFocusOwners { AutoCloseable { released++ } }
        val execution = Any(); val other = Any()
        owners.request("one", false, execution, "a")
        owners.request("two", false, execution, "a")
        owners.request("one", false, other, "a")
        owners.request("one", true, execution, "a")
        owners.executionEnded(execution); assertEquals(2, owners.size); assertEquals(0, released)
        owners.executionEnded(execution); assertEquals(2, owners.size)
        owners.executionEnded(other); assertEquals(1, owners.size)
        owners.changed(setOf("a")); assertTrue(owners.empty); assertEquals(1, released)
    }
    @Test fun repeatedExecutionResourcesRetainOnlyOneCleanupAndRefuseLateAcquire() {
        val resources = ExecutionResources(); val token = RunToken(executionResources=resources)
        val key = Any(); var creates = 0; var closes = 0
        repeat(300) { token.retainUntilExecutionEnds(key) { creates++; AutoCloseable { closes++ } } }
        assertEquals(1, creates); resources.close(); assertEquals(1, closes)
        assertThrows(IllegalStateException::class.java) { token.retainUntilExecutionEnds(key) { creates++; AutoCloseable { closes++ } } }
        assertEquals(1, creates)
    }

    @Test fun persistentSameIdentifierKeepsFirstOriginAndReplacementCannotReuseStaleLease() {
        var acquired=0; var released=0
        val owners=AudioFocusOwners { acquired++; AutoCloseable { released++ } }
        val old=owners.request("id",true,Any(),"first","revision1")!!
        assertNull(owners.request("id",true,Any(),"second","revision2"))
        assertEquals(1,acquired);assertEquals(1,owners.size)
        owners.changed(setOf("second"));assertEquals(1,owners.size)
        val fresh=owners.request("id",true,Any(),"first","revision2")!!
        assertEquals(2,acquired);assertEquals(1,released)
        old.close();assertEquals(1,owners.size)
        fresh.close();assertTrue(owners.empty);assertEquals(2,released)
    }

    @Test fun notificationAndCalledCommandKeepFocusOriginAcrossStopBoundariesAndReleaseResources() {
        fun focus(id:String)=ScriptNode(id=id,provider=ApplicationServices.FOCUS)
        fun stop(scope:StopScope)=ScriptNode(provider=ControlCapabilities.STOP,configuration=mapOf("scope" to JsonPrimitive(scope.name)))
        val branch=ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=listOf(
            FlowBranch(condition=FlowCondition(node=ScriptNode(language=Language.MVEL,source="true")),
                block=FlowBlock(listOf(focus("nested"),stop(StopScope.CURRENT),focus("skipped-branch"))))))))
        val called=RuleDefinition(id="called",hook=null,automatic=false,actions=listOf(branch,focus("called-tail")))
        val owner=RuleDefinition(id="publisher",hook=null,automatic=false,actions=listOf(ScriptNode(language=Language.MVEL,source="true")))
        val image="hukori-image:"+"a".repeat(64)
        val wallpaper=WallpaperAction.withSpec(ScriptNode(provider=WallpaperAction.PROVIDER),WallpaperSpec(image))
        val seen=java.util.concurrent.ConcurrentHashMap<String,RuleDefinition>()
        val imageOwners=java.util.concurrent.atomic.AtomicInteger()
        val closed=java.util.concurrent.atomic.AtomicInteger()
        val clickClosed=java.util.concurrent.atomic.AtomicInteger()
        val done=java.util.concurrent.CompletableFuture<ExecutionRecord>()
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { local ->
            local.update { it.copy(rules=listOf(owner,called)) }
            val host=object:RuntimeHost by local {
                override fun retainImageAssets(ids:Set<String>):AutoCloseable {
                    if(ids.isEmpty())return AutoCloseable { }
                    assertEquals(setOf(WallpaperAction.assetId(image)),ids);imageOwners.incrementAndGet()
                    return AutoCloseable { imageOwners.decrementAndGet() }
                }
            }
            val engine=RuleEngine("focus-integration",host=host,changed={if(it.status!=RunStatus.RUNNING)done.complete(it)},configureHandlers={ handlers ->
                handlers.register(ApplicationServices.FOCUS,ActionHandler { node,_,token ->
                    seen[node.id]=requireNotNull(token.commandOrigin)
                    token.ownUntilExecutionEnds(AutoCloseable { closed.incrementAndGet() });true
                },ConditionHandler { false })
                handlers.register(WallpaperAction.PROVIDER,ActionHandler { _,_,_ -> assertEquals(1,imageOwners.get());true },ConditionHandler { false })
            })
            try {
                val publication=NotificationPublication(NotificationHandle(0,owner.id,"node","key",NotificationPublisher.APP),NotificationSpec())
                engine.runNotificationCallbacks(publication,listOf(DialogActionStep(commandId=called.id),
                    DialogActionStep(node=focus("publisher")),DialogActionStep(node=wallpaper),
                    DialogActionStep(node=stop(StopScope.ROOT)),DialogActionStep(node=focus("skipped-root"))),"",AutoCloseable { clickClosed.incrementAndGet() })
                val result=done.get(8,java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(result.error,RunStatus.SUCCESS,result.status)
                assertEquals(mapOf("nested" to called,"called-tail" to called,"publisher" to owner),seen)
            } finally { engine.close();assertTrue(engine.awaitClosed(5000)) }
        }
        assertEquals(3,closed.get());assertEquals(1,clickClosed.get());assertEquals(0,imageOwners.get())
    }

    @Test fun unavailableApplicationConditionsRemainUnavailableWhenInvertedThroughTheRealController() {
        val configurations = linkedMapOf(
            ApplicationServices.SERVICE_RUNNING to mapOf("components" to JsonPrimitive("com.test.app/.Service")),
            ApplicationServices.WINDOW_FOCUS to mapOf("packages" to JsonPrimitive("com.test.app")),
            ApplicationServices.MEMORY to mapOf("value" to JsonPrimitive("1")),
            ApplicationServices.ACTIVITY_VISIBLE to mapOf("components" to JsonPrimitive("com.test.app/.Screen")))
        for((provider, configuration) in configurations) {
            val reads = java.util.concurrent.atomic.AtomicInteger()
            val matches = java.util.concurrent.atomic.AtomicInteger()
            val actions = java.util.concurrent.atomic.AtomicInteger()
            val releases = java.util.concurrent.atomic.AtomicInteger()
            val binding = object : SystemControlBinding {
                override val valid = true
                override fun execute(plan: SystemControlPlan, token: RunToken): Any = error("Condition must read")
                override fun read(plan: SystemControlPlan, token: RunToken): Any {
                    reads.incrementAndGet()
                    throw CapabilityUnavailable("fixture-read-unavailable:$provider")
                }
                override fun matches(plan: SystemControlPlan, value: Any): Boolean {
                    matches.incrementAndGet()
                    return ApplicationServiceRuntime.matches(plan, 0, value)
                }
                override fun close() { releases.incrementAndGet() }
            }
            val controller = SystemControlController(SystemControlBackend { _, _ -> binding }, { 0 })
            val ended = java.util.concurrent.CompletableFuture<ExecutionRecord>()
            LocalRuntimeHost(null, ShellExecutor("/bin/sh")).use { host ->
                val engine = RuleEngine("unavailable-inverted-condition", host = host,
                    changed = { if(it.status != RunStatus.RUNNING) ended.complete(it) }, configureHandlers = { handlers ->
                        SystemControlRuntime.register(handlers, host, controller)
                        handlers.register("fixture.after-condition", ActionHandler { _, _, _ -> actions.incrementAndGet() }, ConditionHandler { false })
                    })
                try {
                    val rule = RuleDefinition(hook = null,
                        conditions = listOf(ScriptNode(provider = provider, configuration = configuration, invert = true)),
                        actions = listOf(ScriptNode(provider = "fixture.after-condition")))
                    engine.prepareRule(rule); engine.run(rule)
                    val result = ended.get(10, java.util.concurrent.TimeUnit.SECONDS)
                    assertEquals(provider, RunStatus.UNAVAILABLE, result.status)
                    assertTrue(result.error.orEmpty().contains("fixture-read-unavailable:$provider"))
                    assertEquals(provider, 1, reads.get()); assertEquals(provider, 0, matches.get())
                    assertEquals(provider, 0, actions.get())
                } finally {
                    try { engine.close(); assertTrue(engine.awaitClosed(3000)) }
                    finally { controller.close(); assertTrue(controller.awaitClosed(3000)) }
                }
                assertEquals(provider, 1, releases.get())
            }
        }
    }

}
