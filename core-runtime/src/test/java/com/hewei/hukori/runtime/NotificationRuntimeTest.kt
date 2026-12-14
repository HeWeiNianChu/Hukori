package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.*

class NotificationRuntimeTest {
    private class Store:NotificationPersistence {
        val values=ConcurrentHashMap<String,NotificationPublication>()
        override fun load(user:Int)=values.values.filter { it.handle.user==user }
        override fun save(value:NotificationPublication) { values[value.handle.key+value.token]=value }
        override fun remove(value:NotificationPublication) { values.remove(value.handle.key+value.token) }
    }
    private class Port:NotificationPort {
        val active=ConcurrentHashMap<String,NotificationPublication>()
        val changes=LinkedBlockingQueue<NotificationPublication>()
        val calls=AtomicInteger()
        var removed:((NotificationPublisher,String,String)->Unit)?=null
        var observed=0
        override fun observe(user:Int,removed:(NotificationPublisher,String,String)->Unit,disconnected:()->Unit):AutoCloseable {
            observed++;this.removed=removed
            return AutoCloseable { observed--;this.removed=null }
        }
        var afterSubmit: (() -> Unit)?=null
        var afterSubmitReply:NotificationHostReply?=null
        var beforeExchange: ((NotificationHostRequest)->Unit)?=null
        override fun exchange(user:Int,publisher:NotificationPublisher,request:NotificationHostRequest,token:RunToken?):NotificationHostReply {
            token?.check();calls.incrementAndGet();beforeExchange?.invoke(request)
            val v=request.publication
            return when(request.operation) {
                "LIST"->NotificationHostReply("SUBMITTED",active.values.filter { it.handle.publisher==publisher && it.handle.user==user }.associate { it.handle.key to it.token })
                "REMOVE"->{val old=active[request.key];if(old?.token==request.token)active.remove(request.key);NotificationHostReply(if(old==null)"ABSENT" else "SUBMITTED")}
                else->{ requireNotNull(v);if(request.operation=="UPDATE" && !active.containsKey(v.handle.key))NotificationHostReply("ABSENT") else {
                    active[v.handle.key]=v;changes.add(v);afterSubmit?.invoke();afterSubmitReply ?: NotificationHostReply("SUBMITTED")
                } }
            }
        }
        var diagnostics:()->String={""}
        fun next()=requireNotNull(changes.poll(5,TimeUnit.SECONDS)) { "No notification update; calls=${calls.get()}; active=${active.values.map { it.spec.title }}; ${diagnostics()}" }
    }
    private class Fixture:AutoCloseable {
        val host=LocalRuntimeHost(null,ShellExecutor());val port=Port();val store=Store();val records=LinkedBlockingQueue<ExecutionRecord>();val failures=LinkedBlockingQueue<Throwable>()
        init { port.diagnostics={ "failures=${failures.map { it.stackTraceToString() }}" } }
        val engineRef=AtomicReference<RuleEngine>()
        val notices=NotificationRuntime(host,port,store,{p,steps,reply,lease->engineRef.get().runNotificationCallbacks(p,steps,reply,lease)},failures::add)
        private fun newEngine()=RuleEngine("notification-test",host=host,changed={if(it.status!=RunStatus.RUNNING)records.add(it)},configureHandlers={notices.register(it)}).also(engineRef::set)
        var engine=newEngine()
        fun rule(spec:NotificationSpec,provider:String=SystemControls.POST)=RuleDefinition(id="owner",hook=null,actions=listOf(ScriptNode(id="notice",provider=provider,outputKey="notificationResult",configuration=NotificationSpecs.config(spec))))
        fun run(rule:RuleDefinition):ExecutionRecord {
            host.update { it.copy(rules=it.rules.filterNot { r->r.id==rule.id }+rule) };engine.run(rule)
            val result=requireNotNull(records.poll(5,TimeUnit.SECONDS))
            // Terminal records precede final worker retirement. Wait on executor completion,
            // never a sleep/state poll, before the next independent publication.
            engine.close();assertTrue(engine.awaitClosed(3000));engine=newEngine()
            return result
        }
        override fun close() { notices.close();assertTrue(notices.awaitClosed(3000));engine.close();assertTrue(engine.awaitClosed(3000));host.close() }
    }
    @Test fun alertOptionsRequireNewHostsAndSurviveFinishing() {
        Fixture().use { f->
            val spec=NotificationSpec(channel="IMPORTANT",sound=NotificationAlert.OFF,vibration=NotificationAlert.ON,
                publisher=NotificationPublisher.SYSTEM_UI,publisherName="任务来源",live=true,autoCancel=false)
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(spec)).status)
            val posted=f.port.next();assertEquals(2,posted.spec.version);assertEquals(2,posted.source.version)
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(NotificationSpec(publisher=NotificationPublisher.SYSTEM_UI,title="完成"),SystemControls.FINISH)).status)
            val finished=f.port.next()
            assertFalse(finished.spec.live);assertEquals("完成",finished.spec.title)
            assertEquals(spec.sound,finished.spec.sound);assertEquals(spec.vibration,finished.spec.vibration)
            assertEquals(spec.channel,finished.spec.channel);assertEquals(spec.publisherName,finished.spec.publisherName)
            assertEquals(posted.token,finished.token);assertEquals(2,finished.spec.version)
        }
    }
    @Test fun everyTemplateAndPublisherPreservesOwnershipAcrossUpdateAndFinish() {
        for(publisher in NotificationPublisher.entries) for(template in NotificationTemplate.entries) Fixture().use { f ->
            val spec=NotificationSpec(publisher=publisher,template=template,title="original",text="body",autoCancel=false,
                image=if(template==NotificationTemplate.IMAGE)"builtin:image" else "",
                progress="25",progressMax="100",segments=listOf(NotificationSegment(40),NotificationSegment(60)),
                timerEndMillis=(System.currentTimeMillis()+60_000).toString(),
                messages=if(template==NotificationTemplate.MESSAGING)listOf(NotificationMessage("hello","sender",1)) else emptyList())
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(spec)).status)
            val posted=f.port.next()
            assertEquals(template,posted.spec.template);assertEquals(publisher,posted.handle.publisher)
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(spec.copy(title="updated"),SystemControls.UPDATE)).status)
            val updated=f.port.next()
            assertEquals(posted.handle,updated.handle);assertEquals(posted.token,updated.token)
            assertEquals(template,updated.spec.template);assertEquals("updated",updated.spec.title)
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(spec.copy(title="finished"),SystemControls.FINISH)).status)
            val finished=f.port.next()
            assertEquals(posted.handle,finished.handle);assertEquals(posted.token,finished.token)
            assertEquals(NotificationTemplate.TEXT,finished.spec.template);assertFalse(finished.spec.live)
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(spec.copy(finishRemove=true),SystemControls.FINISH)).status)
            assertTrue(f.port.active.isEmpty());assertTrue(f.store.values.isEmpty());assertEquals(0,f.port.observed)
        }
    }

    @Test fun contentUpdatePreservesCallbacksAndRebindingRevokesOldToken() {
        Fixture().use { f->
            val action=DialogActionStep(node=ScriptNode(source="notificationReply",outputKey="answer"))
            val spec=NotificationSpec(title="one",autoCancel=false,bodyActions=listOf(action))
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(spec)).status);val one=f.port.next()
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(spec.copy(title="two"))).status);val two=f.port.next()
            assertEquals(one.token,two.token)
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(spec.copy(bodyActions=listOf(action.copy(node=action.node!!.copy(source="'new'")))))).status);val three=f.port.next()
            assertNotEquals(two.token,three.token)
            assertThrows(ExecutionException::class.java) { f.notices.callback(0,NotificationPublisher.APP,one.handle.key,one.token,"body","").get(3,TimeUnit.SECONDS) }
            f.notices.callback(0,NotificationPublisher.APP,three.handle.key,three.token,"body","text").get(3,TimeUnit.SECONDS)
            val clicked=f.records.poll(5,TimeUnit.SECONDS)!!;assertEquals(clicked.error,RunStatus.SUCCESS,clicked.status)
            assertTrue(clicked.steps.last().output.values.contains("new"))
        }
    }
    @Test fun globalEventsUpdateOnlyTheirNotificationAndDismissalPreventsResurrection() {
        Fixture().use { f->
            f.host.variables.define(f.host.variables.global,"job",VariableValue("one"))
            f.host.variables.define(f.host.variables.global,"job2",VariableValue("other"))
            val spec=NotificationSpec(title="globalVarOf\$job",watchGlobals=true,autoCancel=false)
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(spec)).status);val one=f.port.next()
            assertEquals(setOf("job"),one.dependencies)
            f.host.variables.set(f.host.variables.global,"job","two")
            val two=f.port.next();assertEquals("two",two.spec.title);assertEquals(one.token,two.token)
            f.host.variables.delete(f.host.variables.global,"job")
            assertTrue(f.port.next().spec.title.contains("变量不可用"))
            f.host.variables.define(f.host.variables.global,"job",VariableValue("three"))
            assertEquals("three",f.port.next().spec.title)
            f.port.active.clear()
            assertEquals("DISMISSED",f.notices.callback(0,NotificationPublisher.APP,one.handle.key,one.token,"dismiss","").get(3,TimeUnit.SECONDS))
            f.host.variables.set(f.host.variables.global,"job","four")
            assertTrue(f.store.values.isEmpty());assertTrue(f.port.active.isEmpty())
        }
    }
    @Test fun latestCommandAndTypedArgumentsAreValidatedAtClick() {
        Fixture().use { f->
            val child=RuleDefinition(id="child",hook=null,commandParameters=mapOf("count" to VariableValue("1",type=VariableType.INT64)),actions=listOf(ScriptNode(source="Number(argOf\$count)+1",outputKey="answer")))
            f.host.update { it.copy(rules=listOf(child)) }
            val spec=NotificationSpec(autoCancel=false,bodyActions=listOf(DialogActionStep(commandId="child",arguments=mapOf("count" to JsonPrimitive(41)))))
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(spec)).status);val p=f.port.next()
            val latest=child.copy(actions=listOf(ScriptNode(source="Number(argOf\$count)+2",outputKey="answer")))
            f.host.update { it.copy(rules=it.rules.filterNot { r->r.id==child.id }+latest) }
            val first = f.notices.callback(0,NotificationPublisher.APP,p.handle.key,p.token,"body","").get(3,TimeUnit.SECONDS)
            val record = requireNotNull(f.records.poll(5,TimeUnit.SECONDS))
            assertEquals(first, record.id)
            assertEquals(record.error,RunStatus.SUCCESS,record.status)
            assertTrue(record.steps.last().output.values.any { it=="43" || it=="43.0" })
            // The first click still owns the notification lease when the terminal record arrives.
            assertTrue(f.engine.awaitRetired(first, 3000))
            f.host.update { it.copy(rules=it.rules.filterNot { r->r.id==child.id }+latest.copy(commandParameters=emptyMap())) }
            val second = f.notices.callback(0,NotificationPublisher.APP,p.handle.key,p.token,"body","").get(3,TimeUnit.SECONDS)
            assertNotEquals("IN_FLIGHT", second)
            val rejected = requireNotNull(f.records.poll(5,TimeUnit.SECONDS))
            assertEquals(second, rejected.id)
            assertEquals(RunStatus.FAILED,rejected.status)
        }
    }
    @Test fun restoreReconcilesPublisherTokensWithoutRepostingMissingRecords() {
        Fixture().use { f->
            val spec=NotificationSpec(autoCancel=false)
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(spec)).status);val p=f.port.next()
            val absent=p.copy(handle=p.handle.copy(key="f".repeat(64)),token="absent")
            f.store.save(absent)
            f.notices.restore(NotificationPublisher.APP)
            // The callback is a barrier behind the one-time restore, not a sleep-based state poll.
            assertEquals("DISMISSED",f.notices.callback(0,NotificationPublisher.APP,p.handle.key,p.token,"dismiss","").get(3,TimeUnit.SECONDS))
            assertFalse(f.store.values.containsValue(absent));assertTrue(f.port.changes.isEmpty())
        }
    }
    @Test fun uncertainSubmissionIsReconciledWithoutResendingAndOldCallbacksAreRevoked() {
        Fixture().use { f->
            val first=NotificationSpec(autoCancel=false,bodyActions=listOf(DialogActionStep(node=ScriptNode(source="'old'"))))
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(first)).status);val old=f.port.next()
            f.port.afterSubmit={throw IllegalStateException("transport lost after submission")}
            val result=f.run(f.rule(first.copy(bodyActions=listOf(DialogActionStep(node=ScriptNode(source="'new'"))))))
            assertEquals(RunStatus.SUCCESS,result.status)
            assertEquals("transport lost after submission",f.failures.poll(3,TimeUnit.SECONDS)?.message)
            val fresh=f.port.next();assertNotEquals(old.token,fresh.token)
            f.port.afterSubmit=null
            f.notices.restore(NotificationPublisher.APP)
            assertThrows(ExecutionException::class.java) { f.notices.callback(0,NotificationPublisher.APP,old.handle.key,old.token,"body","").get(3,TimeUnit.SECONDS) }
            f.notices.callback(0,NotificationPublisher.APP,fresh.handle.key,fresh.token,"body","").get(3,TimeUnit.SECONDS)
            assertEquals(RunStatus.SUCCESS,f.records.poll(3,TimeUnit.SECONDS)!!.status)
            assertEquals(1,f.store.values.size);assertTrue(f.port.changes.isEmpty())
        }
    }
    @Test fun externalRemovalRejectsOldPendingIntentAndReleasesSavedLease() {
        Fixture().use { f->
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(NotificationSpec(autoCancel=false,bodyActions=listOf(DialogActionStep(node=ScriptNode(source="'clicked'")))))).status)
            val p=f.port.next();f.port.active.clear()
            assertThrows(ExecutionException::class.java) { f.notices.callback(0,NotificationPublisher.APP,p.handle.key,p.token,"body","").get(3,TimeUnit.SECONDS) }
            assertTrue(f.store.values.isEmpty());assertTrue(f.records.isEmpty())
        }
    }
    @Test fun ownerDeletionPreventsRestartRestoration() {
        Fixture().use { f->
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(NotificationSpec())).status);val p=f.port.next()
            f.host.update { it.copy(rules=emptyList()) }
            f.notices.rulesChanged(listOf("owner"));f.notices.restore(NotificationPublisher.APP)
            assertThrows(ExecutionException::class.java) { f.notices.callback(0,NotificationPublisher.APP,p.handle.key,p.token,"body","").get(3,TimeUnit.SECONDS) }
            assertTrue(f.store.values.isEmpty())
        }
    }
    @Test fun countdownValidationHappensBeforeHostSubmissionAndResetCancelsIt() {
        Fixture().use { f->
            val timer=NotificationSpec(live=true,template=NotificationTemplate.TIMER,timerEndMillis=(System.currentTimeMillis()+40_000_000_000L).toString())
            assertEquals(RunStatus.FAILED,f.run(f.rule(timer)).status);assertEquals(0,f.port.calls.get());assertTrue(f.store.values.isEmpty())
        }
    }
    @Test fun relativeCountdownResolvesAtRunTimeAndDoesNotResetOnGlobalRefresh() {
        Fixture().use { f->
            f.host.variables.define(f.host.variables.global,"status",VariableValue("step1"))
            val spec=NotificationSpec(live=true,template=NotificationTemplate.TIMER,title="globalVarOf\$status",
                timerEndMillis="+300000",watchGlobals=true,autoCancel=false)
            val before=System.currentTimeMillis()
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(spec)).status)
            val after=System.currentTimeMillis()
            val posted=f.port.next()
            val deadline=requireNotNull(posted.spec.timerEndMillis.toLongOrNull())
            assertTrue("Expected resolved deadline near now+300000, got $deadline", deadline in (before+299_000L)..(after+301_000L))
            assertEquals(posted.spec.timerEndMillis,posted.source.timerEndMillis)
            f.host.variables.set(f.host.variables.global,"status","step2")
            val updated=f.port.next()
            assertEquals("step2",updated.spec.title)
            assertEquals("Global refresh must keep original frozen deadline",posted.spec.timerEndMillis,updated.spec.timerEndMillis)
            // Invalid relative duration (+0 or >1 year) is rejected before host submission.
            val invalidZero=NotificationSpec(live=true,template=NotificationTemplate.TIMER,timerEndMillis="+0")
            assertEquals(RunStatus.FAILED,f.run(f.rule(invalidZero)).status)
            val invalidTooLong=NotificationSpec(live=true,template=NotificationTemplate.TIMER,timerEndMillis="+40000000000")
            assertEquals(RunStatus.FAILED,f.run(f.rule(invalidTooLong)).status)
        }
    }

    @Test fun externalRemovalEventCancelsRacingUpdateAndReleasesSharedObserver() {
        Fixture().use { f->
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(NotificationSpec(autoCancel=false))).status);val p=f.port.next()
            assertEquals(1,f.port.observed)
            f.port.removed!!(NotificationPublisher.APP,p.handle.key,p.token)
            assertThrows(ExecutionException::class.java) { f.notices.callback(0,NotificationPublisher.APP,p.handle.key,p.token,"body","").get(3,TimeUnit.SECONDS) }
            assertTrue(f.port.active.isEmpty());assertTrue(f.store.values.isEmpty());assertEquals(0,f.port.observed)
        }
    }


    @Test fun invalidLiveNumbersShowUnavailableAndRecoverOnTheNextEvent() {
        for(template in listOf(NotificationTemplate.PROGRESS,NotificationTemplate.TIMER))Fixture().use { f->
            val initial=if(template==NotificationTemplate.PROGRESS)"5" else (System.currentTimeMillis()+60_000).toString()
            f.host.variables.define(f.host.variables.global,"value",VariableValue(initial))
            val spec=NotificationSpec(template=template,live=true,watchGlobals=true,autoCancel=false,
                progress=if(template==NotificationTemplate.PROGRESS)"globalVarOf\$value" else "0",
                timerEndMillis=if(template==NotificationTemplate.TIMER)"globalVarOf\$value" else "")
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(spec)).status);assertEquals(template,f.port.next().spec.template)
            f.host.variables.set(f.host.variables.global,"value",if(template==NotificationTemplate.PROGRESS)"101" else "0")
            val invalid=f.port.next();assertEquals(NotificationTemplate.TEXT,invalid.spec.template);assertFalse(invalid.spec.live)
            assertEquals("通知数据暂不可用",invalid.spec.text)
            f.host.variables.set(f.host.variables.global,"value",initial)
            assertEquals(template,f.port.next().spec.template)
        }
    }
    @Test fun uncertainAutomaticUpdatesPauseUntilExplicitRecoveryWithoutResending() {
        // Exercise both uncertain completion forms repeatedly to expose subscription races.
        for(throws in List(12) { it%2==0 })Fixture().use { f->
            f.host.variables.define(f.host.variables.global,"job",VariableValue("one"))
            val spec=NotificationSpec(title="globalVarOf\$job",watchGlobals=true,autoCancel=false)
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(spec)).status);val first=f.port.next()
            assertEquals(RunStatus.SUCCESS,f.run(f.rule(NotificationSpec(businessKey="barrier",autoCancel=false))).status)
            val barrier=f.port.next()
            if(throws)f.port.afterSubmit={throw IllegalStateException("update uncertain")}
            else f.port.afterSubmitReply=NotificationHostReply("UNKNOWN",detail="update uncertain")
            f.host.variables.set(f.host.variables.global,"job","two");assertEquals("two",f.port.next().spec.title)
            assertEquals("update uncertain",f.failures.poll(3,TimeUnit.SECONDS)?.message)
            val delivered=CountDownLatch(1)
            f.host.variables.subscribe("",setOf("job")) { delivered.countDown() }.use {
                f.host.variables.set(f.host.variables.global,"job","three");assertTrue(delivered.await(3,TimeUnit.SECONDS))
            }
            // A second owned entry provides a serial-lane barrier without reconciling the uncertain key.
            assertEquals("DISMISSED",f.notices.callback(0,NotificationPublisher.APP,barrier.handle.key,barrier.token,"dismiss","").get(3,TimeUnit.SECONDS))
            assertTrue(f.port.changes.isEmpty())
            f.port.afterSubmit=null;f.port.afterSubmitReply=null
            f.notices.restore(NotificationPublisher.APP)
            val recovered=f.port.next();assertEquals("three",recovered.spec.title);assertEquals(first.token,recovered.token)
        }
    }


    @Test fun deletingThePublishingNodeRetiresItsCallbacksAndSubscriptions() {
        for(signal in listOf("rulesChanged","restore","callback"))Fixture().use { f->
            f.host.variables.define(f.host.variables.global,"job",VariableValue("one"))
            val spec=NotificationSpec(title="globalVarOf\$job",watchGlobals=true,autoCancel=false,
                bodyActions=listOf(DialogActionStep(node=ScriptNode(source="'must not execute'"))))
            val rule=f.rule(spec)
            assertEquals(RunStatus.SUCCESS,f.run(rule).status);val p=f.port.next()
            f.host.update { it.copy(rules=listOf(rule.copy(actions=listOf(ScriptNode(id="another",source="1"))))) }
            when(signal) { "rulesChanged"->f.notices.rulesChanged(listOf(rule.id));"restore"->f.notices.restore(NotificationPublisher.APP) }
            assertThrows(ExecutionException::class.java) { f.notices.callback(0,NotificationPublisher.APP,p.handle.key,p.token,"body","").get(3,TimeUnit.SECONDS) }
            assertTrue(f.store.values.isEmpty());assertEquals(0,f.port.observed);assertTrue(f.records.isEmpty())
            val delivered=CountDownLatch(1)
            f.host.variables.subscribe("",setOf("job")) { delivered.countDown() }.use {
                f.host.variables.set(f.host.variables.global,"job","two");assertTrue(delivered.await(3,TimeUnit.SECONDS))
            }
            assertTrue(f.port.changes.isEmpty())
        }
    }
    @Test fun fullRuleReloadRevokesAReplacedNotificationNode() {
        Fixture().use { f->
            val rule=f.rule(NotificationSpec(autoCancel=false))
            assertEquals(RunStatus.SUCCESS,f.run(rule).status);val p=f.port.next()
            f.host.update { it.copy(rules=listOf(rule.copy(actions=listOf(ScriptNode(id="notice",source="1"))))) }
            f.notices.rulesChanged(emptyList())
            assertThrows(ExecutionException::class.java) { f.notices.callback(0,NotificationPublisher.APP,p.handle.key,p.token,"body","").get(3,TimeUnit.SECONDS) }
            assertTrue(f.store.values.isEmpty());assertEquals(0,f.port.observed)
        }
    }

    @Test fun thousandPublicationLifecyclesReleaseSubscriptionsAndRejectLateCallbacks() {
        Fixture().use { f ->
            f.host.variables.define(f.host.variables.global,"cycle",VariableValue("initial"))
            val spec=NotificationSpec(title="globalVarOf\$cycle",watchGlobals=true,autoCancel=false,
                bodyActions=listOf(DialogActionStep(node=ScriptNode(source="'owned callback'"))))
            repeat(1000) { index ->
                assertEquals(RunStatus.SUCCESS,f.run(f.rule(spec)).status)
                val posted=f.port.next()
                assertEquals(1,f.port.observed)
                f.host.variables.set(f.host.variables.global,"cycle","cycle-$index")
                val updated=f.port.next()
                assertEquals("cycle-$index",updated.spec.title)
                assertEquals(posted.token,updated.token)
                if(index%2==0) {
                    assertEquals(RunStatus.SUCCESS,f.run(f.rule(spec.copy(finishRemove=true),SystemControls.FINISH)).status)
                } else {
                    f.port.active.clear()
                    assertEquals("DISMISSED",f.notices.callback(0,NotificationPublisher.APP,posted.handle.key,posted.token,"dismiss","").get(3,TimeUnit.SECONDS))
                }
                assertThrows(ExecutionException::class.java) {
                    f.notices.callback(0,NotificationPublisher.APP,posted.handle.key,posted.token,"body","").get(3,TimeUnit.SECONDS)
                }
                assertTrue(f.store.values.isEmpty());assertTrue(f.port.active.isEmpty())
                assertEquals(0,f.port.observed);assertTrue(f.port.changes.isEmpty())
                assertTrue(f.failures.isEmpty());assertTrue(f.records.isEmpty())
            }
        }
    }

}
