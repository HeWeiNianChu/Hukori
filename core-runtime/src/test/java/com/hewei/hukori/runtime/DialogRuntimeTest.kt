package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class DialogRuntimeTest {
    private fun await(engine:RuleEngine,id:String):ExecutionRecord {
        val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10)
        while(System.nanoTime()<deadline) { engine.executionRecords(listOf(id)).firstOrNull()?.takeIf {it.status!=RunStatus.RUNNING}?.let{return it};Thread.sleep(5) }
        error("execution did not finish")
    }
    private fun node(spec:DialogSpec)=ScriptNode(provider=DialogCapabilities.provider(spec.kind),configuration=DialogCapabilities.config(spec))
    @Test fun pendingDialogsReleaseBothEngineWorkersAndResumeWithTypedOutput() {
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val callbacks=LinkedBlockingQueue<Pair<String,(Result<DialogReply>)->Unit>>();val closed=AtomicInteger()
            RuleEngine("dialogs",host=host,configureHandlers={DialogRuntime.register(it,host,DialogPort{shown,_,callback->callbacks.add(shown.title to callback);AutoCloseable{closed.incrementAndGet()}})}).use { engine->
                val spec=DialogSpec(kind=DialogKind.LIST,items=listOf(DialogItem("a","A",value=JsonPrimitive(16))))
                val first=engine.run(RuleDefinition(hook=null,actions=listOf(node(spec.copy(title="first")),ScriptNode(source="selectedItems[0] + 1"))))
                val second=engine.run(RuleDefinition(hook=null,actions=listOf(node(spec.copy(title="second")))))
                val arrivals=List(2){callbacks.poll(5,TimeUnit.SECONDS)!!}.toMap()
                val a=requireNotNull(arrivals["first"])
                val independent=await(engine,engine.run(RuleDefinition(hook=null,actions=listOf(ScriptNode(source="40+2")))))
                assertEquals(independent.error,RunStatus.SUCCESS,independent.status)
                a(Result.success(DialogReply("confirmed","ok",listOf(0))))
                val result=await(engine,first);assertEquals(result.error,RunStatus.SUCCESS,result.status)
                assertTrue(result.steps.last().output.values.any { it=="17" || it=="17.0" })
                engine.cancel(second);assertEquals(RunStatus.CANCELLED,await(engine,second).status)
                val limit=System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
                while(closed.get()==0 && System.nanoTime()<limit)Thread.sleep(5)
                assertEquals(1,closed.get())
            }
        }
    }
    @Test fun queueCountsWaitingAndWaitsForDismissAcknowledgement() {
        val callbacks=ArrayList<(Result<DialogReply>)->Unit>();val cancelled=AtomicInteger();val replies=ArrayList<String>()
        val queue=DialogQueue({_,_,done->callbacks+=done;AutoCloseable{cancelled.incrementAndGet()}},3)
        val first=queue.submit(DialogSpec()){replies+="first"};queue.submit(DialogSpec()){replies+="second"}
        assertEquals(1,callbacks.size);first.close();assertEquals(1,cancelled.get());assertEquals(1,callbacks.size)
        callbacks[0](Result.success(DialogReply("back")));assertEquals(2,callbacks.size);assertTrue(replies.isEmpty())
        callbacks[0](Result.success(DialogReply("back")));assertEquals(2,callbacks.size)
        callbacks[1](Result.success(DialogReply("back")));assertEquals(listOf("second"),replies);assertEquals(0,queue.size());queue.close()
    }
    @Test fun deadlinesStartAtPresentationAndIdleUpdatesDoNotAffectFixedMode() {
        val fixed=DialogDeadline(DialogTimeoutMode.FIXED,60000);val idle=DialogDeadline(DialogTimeoutMode.IDLE,60000)
        assertNull(fixed.remaining(100000));fixed.show(100000);idle.show(100000)
        fixed.activity(150000);idle.activity(150000)
        assertEquals(0L,fixed.remaining(160000));assertEquals(50000L,idle.remaining(160000));assertEquals(0L,idle.remaining(210000))
    }
    @Test fun inlineActionExecutesAfterDismissAndCancelContinuesParent() {
        LocalRuntimeHost(null,ShellExecutor()).use {host->
            RuleEngine("callbacks",host=host,configureHandlers={DialogRuntime.register(it,host,DialogPort{_,_,done->done(Result.success(DialogReply("confirmed","ok")));AutoCloseable{}})}).use {engine->
                val spec=DialogSpec(buttons=listOf(DialogButton(actions=listOf(DialogActionStep(node=ScriptNode(source="21*2",outputKey="answer"))))))
                val result=await(engine,engine.run(RuleDefinition(hook=null,actions=listOf(node(spec),ScriptNode(source="Number(answer) + 1")))))
                assertEquals(result.error,RunStatus.SUCCESS,result.status);assertEquals(3,result.steps.size)
                assertTrue(result.steps.last().output.values.any {it=="43"||it=="43.0"})
            }
        }
    }
    @Test fun boundCommandUsesMappedParametersAndIndependentLocals() {
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val child=RuleDefinition(id="child",hook=null,locals=mapOf("x" to VariableValue("child")),actions=listOf(ScriptNode(source="Number(argOf\$count) + 1",outputKey="answer")))
            host.update { it.copy(rules=listOf(child)) }
            RuleEngine("command-callback",host=host,configureHandlers={DialogRuntime.register(it,host,DialogPort{_,_,done->done(Result.success(DialogReply("confirmed","ok")));AutoCloseable{}})}).use {engine->
                val spec=DialogSpec(buttons=listOf(DialogButton(actions=listOf(DialogActionStep(commandId="child",arguments=mapOf("count" to JsonPrimitive(41)),returns=mapOf("answer" to "childAnswer"))))))
                val rule=RuleDefinition(hook=null,locals=mapOf("x" to VariableValue("parent")),actions=listOf(node(spec),ScriptNode(source="childAnswer + ':' + localVarOf\$x")))
                val record=await(engine,engine.run(rule));assertEquals(record.error,RunStatus.SUCCESS,record.status)
                assertEquals("42:parent",record.steps.last().output["jsRet"])
            }
        }
    }
    @Test fun nodeDeadlineCancelsPendingWindowAndNeverExecutesTail() {
        LocalRuntimeHost(null,ShellExecutor()).use {host->
            val removed=CountDownLatch(1)
            RuleEngine("deadline",host=host,configureHandlers={DialogRuntime.register(it,host,DialogPort{_,_,_->AutoCloseable{removed.countDown()}})}).use { engine->
                val record=await(engine,engine.run(RuleDefinition(hook=null,actions=listOf(node(DialogSpec()).copy(timeoutMs=100),ScriptNode(source="'unexpected'")))))
                assertEquals(RunStatus.TIMED_OUT,record.status);assertTrue(removed.await(2,TimeUnit.SECONDS));assertEquals(1,record.steps.size)
            }
        }
    }

    @Test fun everyNonSubmittingDismissalClearsFieldsAndContinuesTheParent() {
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val reason=java.util.concurrent.atomic.AtomicReference("back")
            RuleEngine("dismissals",host=host,configureHandlers={ handlers ->
                DialogRuntime.register(handlers,host,DialogPort { _,_,done ->
                    done(Result.success(DialogReply(reason.get(),if(reason.get()=="cancelled")"cancel" else "",fields=mapOf("answer" to JsonPrimitive("draft")))))
                    AutoCloseable { }
                })
            }).use { engine ->
                val spec=DialogSpec(kind=DialogKind.INPUT,timeoutMode=DialogTimeoutMode.FIXED,timeoutMs=1000,
                    fields=listOf(DialogField("answer",initial=JsonPrimitive("old"))))
                for(status in listOf("cancelled","back","outside","timeout")) {
                    reason.set(status)
                    val result=await(engine,engine.run(RuleDefinition(hook=null,actions=listOf(node(spec),ScriptNode(source="dialogResult.status + ':' + String(answer)")))))
                    assertEquals(result.error,RunStatus.SUCCESS,result.status)
                    assertEquals("$status:null",result.steps.last().output["jsRet"])
                }
            }
        }
    }
    @Test fun jsAndMvelCanReadNativeListAndOriginalJsonPaths() {
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            RuleEngine("typed-paths",host=host,configureHandlers={ handlers ->
                DialogRuntime.register(handlers,host,DialogPort { _,_,done ->
                    done(Result.success(DialogReply("confirmed","ok",listOf(0))))
                    AutoCloseable { }
                })
            }).use { engine ->
                val spec=DialogSpec(kind=DialogKind.LIST,items=listOf(DialogItem("android","Android",value=JsonPrimitive("android"),raw=buildJsonObject { put("version",16) })))
                for(language in listOf(Language.JS,Language.MVEL)) {
                    val result=await(engine,engine.run(RuleDefinition(hook=null,actions=listOf(node(spec),ScriptNode(language=language,source="selectedItems[0] + ':' + dialogResult.items[0].version")))))
                    assertEquals(result.error,RunStatus.SUCCESS,result.status)
                    assertEquals("android:16",result.steps.last().output[if(language==Language.JS)"jsRet" else "mvelRet"])
                }
            }
        }
    }

}
