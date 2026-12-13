package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ShortcutRuntimeTest {
    @Test fun submissionFalseAndUnknownFailureAreNeverRetried() {
        for(mode in listOf("accepted","refused","unknown")) {
            val calls=AtomicInteger();val finished=LinkedBlockingQueue<ExecutionRecord>()
            val host=LocalRuntimeHost(null,ShellExecutor("/bin/sh"))
            val target=ShortcutTarget(packageName="owned.example",id="x",userId=0)
            val rule=RuleDefinition(hook=null,actions=listOf(ScriptNode(provider=ShortcutCapabilities.APP,configuration=ShortcutCapabilities.configuration(target)),ScriptNode(provider="owned.check")))
            val engine=RuleEngine("shortcuts",host=host,changed={if(it.status!=RunStatus.RUNNING)finished.add(it)},configureHandlers={
                ShortcutRuntime.register(it,host,ShortcutPort { actual,token ->
                    assertEquals(target,actual);token.check();calls.incrementAndGet()
                    if(mode=="unknown")error("submitted outcome unknown")
                    mode=="accepted"
                })
                it.register("owned.check",ActionHandler { _,bindings,_ ->
                    assertEquals("SUBMITTED",(bindings["result"] as Map<*,*>)["status"]);true
                },ConditionHandler { it==true })
            })
            try {
                engine.prepareRule(rule);engine.run(rule)
                val result=requireNotNull(finished.poll(10,TimeUnit.SECONDS))
                assertEquals(1,calls.get())
                if(mode=="accepted") {assertEquals(result.error,RunStatus.SUCCESS,result.status);assertEquals(2,result.steps.size)}
                else assertNotEquals(RunStatus.SUCCESS,result.status)
            } finally {engine.close();assertTrue(engine.awaitClosed(3000));host.close();assertTrue(host.variables.awaitClosed(3000))}
        }
    }
}
