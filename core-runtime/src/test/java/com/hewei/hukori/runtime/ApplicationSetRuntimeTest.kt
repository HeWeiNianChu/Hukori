package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class ApplicationSetRuntimeTest {
    private class Data : RuntimeData {
        @Volatile private var settings = ApplicationSetsSettings()
        var memberReads=0
        override fun configuration() = RuleSnapshot()
        override fun rule(id: String): RuleDefinition? = null
        override fun query(command: Boolean, title: String, description: String?) = emptyList<String>()
        override fun setEnabled(id: String, enabled: Boolean) = Unit
        override fun updateVariables(change: (Map<String, VariableValue>) -> Map<String, VariableValue>) = Unit
        override fun applicationSetSettings() = settings
        @Synchronized override fun mutateApplicationSets(change: (ApplicationSetsSettings) -> ApplicationSetsSettings): ApplicationSetsSettings {
            settings = change(settings).validate()
            return settings
        }
        override fun installedApplications(checkActive:()->Unit) = listOf(
            InstalledApplication("a.one", "One", isSystem = false, userId = 10),
            InstalledApplication("b.two", "Two", isSystem = true, isXposedModule = true, userId = 10),
        )
        override fun applicationSetMembers(id:String,checkActive:()->Unit):List<InstalledApplication> {
            checkActive()
            memberReads++
            require(ApplicationSetCapabilities.name(applicationSetSettings(),id)!=null)
            return ApplicationSetCapabilities.members(applicationSetSettings(),id,installedApplications(),10)
        }
    }

    private class Host(private val base: LocalRuntimeHost, override val data: RuntimeData) : RuntimeHost by base, AutoCloseable {
        override fun close() = base.close()
    }

    private fun action(handlers: CapabilityHandlers, provider: String, vararg values: Pair<String, String>): Any? {
        val node = ScriptNode(provider = provider, configuration = values.associate { it.first to JsonPrimitive(it.second) })
        return handlers.execute(provider, node, emptyMap(), RunToken())
    }

    @Test fun setMutationsAndConditionsUseTheCurrentRuntimeData() {
        val data = Data()
        Host(LocalRuntimeHost(null, ShellExecutor("/bin/sh")), data).use { host ->
            val handlers = CapabilityHandlers().also { ApplicationSetRuntime.register(it, host) }
            val created = action(handlers, ApplicationSetCapabilities.CREATE, "name" to "Work", "description" to "Work apps", "packageNames" to "a.one") as Map<*, *>
            val id = created["applicationSetId"] as String
            assertEquals("Work apps", data.applicationSetSettings().find(id)!!.description)
            assertTrue(handlers.matches(ApplicationSetCapabilities.EXISTS,
                action(handlers, ApplicationSetCapabilities.EXISTS, "setId" to id)))
            action(handlers,ApplicationSetCapabilities.RENAME,"setId" to id,"name" to "Office")
            assertEquals("Office",data.applicationSetSettings().find(id)!!.name)
            assertTrue(handlers.matches(ApplicationSetCapabilities.CONTAINS,
                action(handlers, ApplicationSetCapabilities.CONTAINS, "setId" to id, "packageName" to "a.one")))
            assertTrue(handlers.matches(ApplicationSetCapabilities.INSTALLED,
                action(handlers, ApplicationSetCapabilities.INSTALLED, "packageName" to "b.two")))

            action(handlers, ApplicationSetCapabilities.ADD, "setId" to id, "packageNames" to "b.two")
            assertEquals(listOf("a.one", "b.two"), data.applicationSetPackages(id))
            action(handlers, ApplicationSetCapabilities.REMOVE, "setId" to id, "packageNames" to "a.one")
            assertEquals(listOf("b.two"), data.applicationSetPackages(id))
            action(handlers, ApplicationSetCapabilities.DELETE, "setId" to id)
            assertFalse(handlers.matches(ApplicationSetCapabilities.EXISTS,
                action(handlers, ApplicationSetCapabilities.EXISTS, "setId" to id)))
            assertThrows(IllegalArgumentException::class.java) {
                action(handlers, ApplicationSetCapabilities.ADD, "setId" to ApplicationSetCapabilities.ALL, "packageNames" to "a.one")
            }
        }
    }

    @Test fun applicationSetFlowIteratesOneSnapshotInOrderAndPublishesScopedContext() {
        val data = Data().apply {
            mutateApplicationSets { ApplicationSetCapabilities.create(it, "Work", listOf("b.two", "a.one", "missing.pkg"), "work") }
        }
        val seen = Collections.synchronizedList(mutableListOf<List<Any?>>())
        val completed = CompletableFuture<ExecutionRecord>()
        val host = Host(LocalRuntimeHost(null, ShellExecutor("/bin/sh")), data)
        try {
            RuleEngine("application-set-flow", host = host, changed = { record ->
                if (record.status != RunStatus.RUNNING) completed.complete(record)
            }, configureHandlers = { handlers ->
                handlers.register("test.application-set-context", ActionHandler { _, bindings, _ ->
                    seen += listOf(
                        bindings["applicationSetId"], bindings["applicationPackage"], bindings["applicationLabel"],
                        bindings["applicationUserId"], bindings["applicationIndex"], bindings["applicationCount"],
                    )
                    true
                }, ConditionHandler { it == true })
            }).use { engine ->
                val body = ScriptNode(provider = "test.application-set-context")
                val spec = FlowSpec(
                    mode = FlowMode.APPLICATION_SET,
                    applicationSetId = "work",
                    branches = listOf(FlowBranch(id = "applications", block = FlowBlock(actions = listOf(body)))),
                )
                val flow = ScriptNode(provider = FlowCapabilities.APPLICATION_SET, configuration = FlowCapabilities.config(spec))
                val outside=listOf("outer-set","outer-package","Outer",11,99,100)
                val outsideBody=ScriptNode(provider="test.application-set-context")
                val id = engine.run(RuleDefinition(hook = null, actions = listOf(flow,outsideBody)),hook=mapOf(
                    "applicationSetId" to outside[0],"applicationPackage" to outside[1],"applicationLabel" to outside[2],
                    "applicationUserId" to outside[3],"applicationIndex" to outside[4],"applicationCount" to outside[5]))
                val result = completed.get(10, TimeUnit.SECONDS)
                assertEquals(id, result.id)
                assertEquals(RunStatus.SUCCESS, result.status)
            }
        } finally {
            host.close()
        }

        assertEquals(
            listOf(
                listOf("work", "b.two", "Two", 10, 0, 3),
                listOf("work", "a.one", "One", 10, 1, 3),
                listOf("work", "missing.pkg", "missing.pkg", 10, 2, 3),
                listOf("outer-set","outer-package","Outer",11,99,100),
            ),
            seen,
        )
        assertEquals(1,data.memberReads)
    }

    @Test fun applicationSetSnapshotWaitIsCancelledAndItsWorkerActuallyExits() {
        val entered=java.util.concurrent.CountDownLatch(1)
        val exited=java.util.concurrent.CountDownLatch(1)
        val blocking=object:RuntimeData by Data() {
            override fun applicationSetMembers(id:String,checkActive:()->Unit):List<InstalledApplication> {
                entered.countDown()
                try { java.util.concurrent.CountDownLatch(1).await();return emptyList() }
                finally { exited.countDown() }
            }
        }
        val completed=CompletableFuture<ExecutionRecord>()
        Host(LocalRuntimeHost(null,ShellExecutor("/bin/sh")),blocking).use { host ->
            RuleEngine("application-set-cancel",host=host,changed={ if(it.status!=RunStatus.RUNNING)completed.complete(it) }).use { engine ->
                val flow=ScriptNode(provider=FlowCapabilities.APPLICATION_SET,configuration=FlowCapabilities.config(FlowSpec(
                    mode=FlowMode.APPLICATION_SET,applicationSetId="work",branches=listOf(FlowBranch(id="applications")))))
                val id=engine.run(RuleDefinition(hook=null,actions=listOf(flow)))
                assertTrue(entered.await(5,TimeUnit.SECONDS))
                engine.cancel(id)
                assertTrue("snapshot waiter retained its execution thread",exited.await(5,TimeUnit.SECONDS))
                assertEquals(RunStatus.CANCELLED,completed.get(5,TimeUnit.SECONDS).status)
            }
        }
    }

    @Test fun applicationSetBodyFailureStopsLaterMembers() {
        val data=Data().apply { mutateApplicationSets { ApplicationSetCapabilities.create(it,"Work",listOf("a.one","b.two"),"work") } }
        val seen=java.util.concurrent.atomic.AtomicInteger()
        val completed=CompletableFuture<ExecutionRecord>()
        Host(LocalRuntimeHost(null,ShellExecutor("/bin/sh")),data).use { host ->
            RuleEngine("application-set-failure",host=host,changed={ if(it.status!=RunStatus.RUNNING)completed.complete(it) },
                configureHandlers={it.register("test.fail-member",ActionHandler{_,_,_ -> seen.incrementAndGet();error("member failed")},ConditionHandler{false})}).use { engine ->
                val flow=ScriptNode(provider=FlowCapabilities.APPLICATION_SET,configuration=FlowCapabilities.config(FlowSpec(
                    mode=FlowMode.APPLICATION_SET,applicationSetId="work",branches=listOf(FlowBranch(id="applications",block=FlowBlock(listOf(ScriptNode(provider="test.fail-member"))))))))
                engine.run(RuleDefinition(hook=null,actions=listOf(flow)))
                assertEquals(RunStatus.FAILED,completed.get(5,TimeUnit.SECONDS).status)
                assertEquals(1,seen.get())
            }
        }
    }

    @Test fun emptyApplicationSetFlowDoesNotRunItsBodyAndRestoresOuterBindings() {
        val data=Data().apply { mutateApplicationSets { ApplicationSetCapabilities.create(it,"Empty",emptyList(),"empty") } }
        val seen=Collections.synchronizedList(mutableListOf<Any?>())
        val completed=CompletableFuture<ExecutionRecord>()
        val host=Host(LocalRuntimeHost(null,ShellExecutor("/bin/sh")),data)
        try {
            RuleEngine("empty-application-set-flow",host=host,changed={record->
                if(record.status!=RunStatus.RUNNING)completed.complete(record)
            },configureHandlers={handlers->handlers.register("test.application-set-package",ActionHandler{_,bindings,_ ->
                seen+=bindings["applicationPackage"];true
            },ConditionHandler{it==true})}).use { engine ->
                val body=ScriptNode(provider="test.application-set-package")
                val flow=ScriptNode(provider=FlowCapabilities.APPLICATION_SET,configuration=FlowCapabilities.config(FlowSpec(
                    mode=FlowMode.APPLICATION_SET,applicationSetId="empty",
                    branches=listOf(FlowBranch(id="applications",block=FlowBlock(actions=listOf(body)))))))
                val outsideBody=ScriptNode(provider="test.application-set-package")
                val id=engine.run(RuleDefinition(hook=null,actions=listOf(flow,outsideBody)),hook=mapOf("applicationPackage" to "outer"))
                assertEquals(id,completed.get(10,TimeUnit.SECONDS).id)
            }
        } finally { host.close() }
        assertEquals(listOf("outer"),seen)
        assertEquals(1,data.memberReads)
    }
    @Test fun nestedIterationRestoresEachOuterMemberAndDoesNotReReadAMutatedSnapshot() {
        val data=Data().apply { mutateApplicationSets {
            ApplicationSetCapabilities.create(ApplicationSetCapabilities.create(it,"Outer",listOf("a.one","b.two"),"outer"),"Inner",listOf("missing.pkg"),"inner")
        } }
        val seen=Collections.synchronizedList(mutableListOf<Pair<String,String>>())
        val completed=CompletableFuture<ExecutionRecord>()
        fun loop(id:String,body:List<ScriptNode>)=ScriptNode(provider=FlowCapabilities.APPLICATION_SET,
            configuration=FlowCapabilities.config(FlowSpec(mode=FlowMode.APPLICATION_SET,applicationSetId=id,
                branches=listOf(FlowBranch(id="applications",block=FlowBlock(body))))))
        Host(LocalRuntimeHost(null,ShellExecutor("/bin/sh")),data).use { host ->
            RuleEngine("application-set-nested",host=host,changed={if(it.status!=RunStatus.RUNNING)completed.complete(it)},configureHandlers={ handlers ->
                handlers.register("test.member",ActionHandler { _,bindings,_ ->
                    seen += bindings.getValue("applicationSetId").toString() to bindings.getValue("applicationPackage").toString()
                    data.mutateApplicationSets { ApplicationSetCapabilities.remove(it,"outer",setOf("b.two")) }
                    true
                },ConditionHandler { it==true })
            }).use { engine ->
                val observe=ScriptNode(provider="test.member")
                engine.run(RuleDefinition(hook=null,actions=listOf(loop("outer",listOf(observe,loop("inner",listOf(observe.copy(id="inner-observe"))),observe.copy(id="after-inner"))))))
                val result=completed.get(10,TimeUnit.SECONDS)
                assertEquals(result.error,RunStatus.SUCCESS,result.status)
            }
        }
        assertEquals(listOf("outer" to "a.one","inner" to "missing.pkg","outer" to "a.one",
            "outer" to "b.two","inner" to "missing.pkg","outer" to "b.two"),seen)
        assertEquals(3,data.memberReads)
    }

    @Test fun realScriptsReceiveApplicationSetApisInRootParallelCallbackAndChildCommand() {
        for (language in listOf(Language.JS,Language.MVEL)) {
            val sets=Data().apply { mutateApplicationSets { ApplicationSetCapabilities.create(it,"Work",id="work") } }
            fun add(pkg:String)=ScriptNode(language=language,source="hukori.addApplicationToSet('work','$pkg')")
            val retained=Collections.synchronizedList(mutableListOf<HukoriScriptApi>())
            val capture=ScriptNode(provider="test.capture-api")
            val child=RuleDefinition(id="child-command",automatic=false,hook=null,actions=listOf(add("child.app"),capture.copy(id="child-capture")))
            val data=object:RuntimeData by sets {
                override fun rule(id:String)=child.takeIf { it.id==id }
                override fun executableRule(id:String)=rule(id)
            }
            val completed=CompletableFuture<ExecutionRecord>()
            Host(LocalRuntimeHost(null,ShellExecutor("/bin/sh")),data).use { host ->
                RuleEngine("application-set-apis",host=host,changed={if(it.status!=RunStatus.RUNNING)completed.complete(it)},configureHandlers={ handlers ->
                    handlers.register("test.capture-api",ActionHandler { _,bindings,_ -> retained+=bindings["hukori"] as HukoriScriptApi;true },ConditionHandler { it==true })
                    handlers.register("test.callback",ActionHandler { _,_,_ -> DialogResult(DialogSpec(),DialogReply("confirmed"),emptyMap(),listOf(
                        DialogActionStep(node=add("callback.app")),DialogActionStep(commandId=child.id))) },ConditionHandler { it==true })
                }).use { engine ->
                    val parallel=ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=listOf(
                        FlowBranch(condition=FlowCondition(node=ScriptNode(language=Language.MVEL,source="true")),
                            block=FlowBlock(listOf(add("parallel.app"),capture.copy(id="parallel-capture")),FlowExecution.PARALLEL))))))
                    engine.run(RuleDefinition(hook=null,actions=listOf(add("root.app"),capture,parallel,ScriptNode(provider="test.callback"))))
                    val result=completed.get(10,TimeUnit.SECONDS)
                    assertEquals(result.error,RunStatus.SUCCESS,result.status)
                }
            }
            assertEquals(setOf("root.app","parallel.app","callback.app","child.app"),sets.applicationSetPackages("work").toSet())
            assertEquals(3,retained.size)
            retained.forEach { api -> assertThrows(IllegalStateException::class.java) { api.applicationSetExists("work") } }
        }
    }

    @Test fun applicationSetBodyKeepsCommandOriginAndAllThreeStopAncestors() {
        for (stopScope in StopScope.entries) {
            val data=Data().apply { mutateApplicationSets {
                ApplicationSetCapabilities.create(it,"Work",listOf("a.one","b.two"),"work")
            } }
            val seen=Collections.synchronizedList(mutableListOf<String>())
            val completed=CompletableFuture<ExecutionRecord>()
            fun mark(id:String)=ScriptNode(id=id,provider="test.set-boundary-mark")
            val stop=ScriptNode(provider=ControlCapabilities.STOP,configuration=mapOf("scope" to JsonPrimitive(stopScope.name)))
            val loop=ScriptNode(provider=FlowCapabilities.APPLICATION_SET,configuration=FlowCapabilities.config(FlowSpec(
                mode=FlowMode.APPLICATION_SET,applicationSetId="work",branches=listOf(FlowBranch(id="members",
                    block=FlowBlock(listOf(mark("member"),stop,mark("skipped-member"))))))))
            val group=ScriptNode(provider=ExecutionDomains.ACTION,configuration=ExecutionDomains.config(ExecutionDomainSpec(
                execution=FlowExecution.SEQUENTIAL,actions=listOf(loop,mark("domain-tail")))))
            val rule=RuleDefinition(hook=null,actions=listOf(group,mark("root-tail")))
            Host(LocalRuntimeHost(null,ShellExecutor("/bin/sh")),data).use { host ->
                val engine=RuleEngine("application-set-stop-$stopScope",host=host,
                    changed={if(it.status!=RunStatus.RUNNING)completed.complete(it)},configureHandlers={ handlers ->
                        handlers.register("test.set-boundary-mark",ActionHandler { node,bindings,token ->
                            assertEquals(rule.id,token.commandId)
                            assertEquals("Iteration discarded the executing command snapshot",rule,token.commandOrigin)
                            seen.add(if(node.id=="member")bindings.getValue("applicationPackage").toString() else node.id)
                            true
                        },ConditionHandler {it==true})
                    })
                try {
                    engine.prepareRule(rule);engine.run(rule)
                    val result=completed.get(10,TimeUnit.SECONDS)
                    assertEquals("$stopScope: ${result.error}",RunStatus.SUCCESS,result.status)
                } finally {engine.close();assertTrue(engine.awaitClosed(5000))}
            }
            val expected=when(stopScope) {
                StopScope.CURRENT -> listOf("a.one","b.two","domain-tail","root-tail")
                StopScope.PARENT -> listOf("a.one","root-tail")
                StopScope.ROOT -> listOf("a.one")
            }
            assertEquals(stopScope.name,expected,seen)
            assertEquals(1,data.memberReads)
        }
    }

    @Test fun fixedApplicationSetBodyRemainsSequentialInsideAParallelDomain() {
        val data=Data().apply { mutateApplicationSets {
            ApplicationSetCapabilities.create(it,"Work",listOf("a.one","b.two"),"work")
        } }
        val completed=CompletableFuture<ExecutionRecord>()
        val seen=Collections.synchronizedList(mutableListOf<String>())
        val first=ScriptNode(language=Language.MVEL,source="applicationPackage",outputKey="memberValue")
        val second=ScriptNode(provider="test.set-sequential-body")
        val loop=ScriptNode(provider=FlowCapabilities.APPLICATION_SET,configuration=FlowCapabilities.config(FlowSpec(
            mode=FlowMode.APPLICATION_SET,applicationSetId="work",branches=listOf(FlowBranch(id="members",block=FlowBlock(listOf(first,second)))))))
        val outer=ScriptNode(provider=ExecutionDomains.ACTION,configuration=ExecutionDomains.config(ExecutionDomainSpec(
            execution=FlowExecution.PARALLEL,actions=listOf(loop))))
        Host(LocalRuntimeHost(null,ShellExecutor("/bin/sh")),data).use { host ->
            val engine=RuleEngine("application-set-sequential-body",host=host,
                changed={if(it.status!=RunStatus.RUNNING)completed.complete(it)},configureHandlers={ handlers ->
                    handlers.register("test.set-sequential-body",ActionHandler { _,bindings,_ ->
                        assertEquals(bindings["applicationPackage"],bindings["memberValue"])
                        seen.add(bindings.getValue("memberValue").toString());true
                    },ConditionHandler {it==true})
                })
            try {
                val rule=RuleDefinition(hook=null,actions=listOf(outer));engine.prepareRule(rule);engine.run(rule)
                val result=completed.get(10,TimeUnit.SECONDS)
                assertEquals(result.error,RunStatus.SUCCESS,result.status)
            } finally {engine.close();assertTrue(engine.awaitClosed(5000))}
        }
        assertEquals(listOf("a.one","b.two"),seen)
        assertEquals(1,data.memberReads)
    }

    @Test fun commandCancellationInsideApplicationSetStopsRemainingMembersAndAllowsLaterInstances() {
        for (provider in listOf(CommandControls.STOP_ALL, CommandControls.STOP_RULE)) {
            val data=Data().apply { mutateApplicationSets {
                ApplicationSetCapabilities.create(it,"Work",listOf("a.one","b.two"),"work")
            } }
            val completed=java.util.concurrent.LinkedBlockingQueue<ExecutionRecord>()
            val seen=Collections.synchronizedList(mutableListOf<String>())
            val released=java.util.concurrent.atomic.AtomicInteger()
            val mark=ScriptNode(provider="test.set-command-resource")
            val stop=ScriptNode(provider=provider,configuration=mapOf("ruleId" to JsonPrimitive("set-owner")))
            val tail=ScriptNode(provider="test.set-command-tail")
            val loop=ScriptNode(provider=FlowCapabilities.APPLICATION_SET,configuration=FlowCapabilities.config(FlowSpec(
                mode=FlowMode.APPLICATION_SET,applicationSetId="work",branches=listOf(FlowBranch(id="members",
                    block=FlowBlock(listOf(mark,stop,tail)))))))
            Host(LocalRuntimeHost(null,ShellExecutor("/bin/sh")),data).use { host ->
                val engine=RuleEngine("set-command-cancel-$provider",host=host,
                    changed={ if(it.status!=RunStatus.RUNNING)completed.offer(it) },configureHandlers={ handlers ->
                        handlers.register("test.set-command-resource",ActionHandler { _,bindings,token ->
                            assertEquals("set-owner",token.commandId)
                            token.ownUntilExecutionEnds(AutoCloseable { released.incrementAndGet() })
                            seen.add(bindings["applicationPackage"]?.toString() ?: "later")
                            true
                        },ConditionHandler {it==true})
                        handlers.register("test.set-command-tail",ActionHandler { _,_,_ ->
                            seen.add("unexpected-tail");true
                        },ConditionHandler {it==true})
                    })
                try {
                    val rule=Samples.command().copy(id="set-owner",actions=listOf(loop,tail))
                    val stopped=engine.run(rule)
                    val result=requireNotNull(completed.poll(10,TimeUnit.SECONDS))
                    assertEquals(stopped,result.id)
                    assertEquals("$provider: ${result.error}",RunStatus.CANCELLED,result.status)
                    assertTrue(engine.awaitRetired(stopped,5000))
                    assertEquals(listOf("a.one"),seen)
                    assertEquals(1,released.get())
                    // An instance of the same stable ID admitted after the stop snapshot is valid.
                    val later=engine.run(rule.copy(actions=listOf(mark)))
                    val next=requireNotNull(completed.poll(10,TimeUnit.SECONDS))
                    assertEquals(later,next.id)
                    assertEquals(next.error,RunStatus.SUCCESS,next.status)
                    assertTrue(engine.awaitRetired(later,5000))
                    assertEquals(listOf("a.one","later"),seen)
                    assertEquals(2,released.get())
                    assertEquals(1,data.memberReads)
                } finally { engine.close();assertTrue(engine.awaitClosed(5000)) }
            }
        }
    }

}
