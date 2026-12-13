package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern

class InputPreparationBoundaryTest {
    @Test fun invalidSelectorReachesTheInputWorkerWithoutRunningDuringEnginePreparation() {
        val entered=AtomicInteger()
        val input=InputRuntime(object: InputPort {
            override fun open(spec: InputActionSpec,token: RunToken): InputSession {
                entered.incrementAndGet()
                // Safe host fixture for the isolated-worker error boundary, not a device/process test.
                Pattern.compile(spec.target.text.patterns.single())
                error("invalid pattern unexpectedly compiled")
            }
        })
        val host=LocalRuntimeHost(null,ShellExecutor())
        val completed=CountDownLatch(1);val result=AtomicReference<ExecutionRecord>()
        val engine=RuleEngine("input-prepare-boundary",host=host,
            changed={ record -> if(record.status!=RunStatus.RUNNING) { result.set(record);completed.countDown() } },
            configureHandlers={ input.register(it,host) })
        try {
            val node=ScriptNode(provider=InputActions.EDIT_NODE,configuration=mapOf("editAction" to JsonPrimitive("COPY"),
                "matchText" to JsonPrimitive("["),"matchTextMode" to JsonPrimitive("REGEX_FULL")))
            val rule=RuleDefinition(hook=null,automatic=false,actions=listOf(node))
            engine.prepareRule(rule)
            assertEquals(0,entered.get())
            engine.runTransient(rule)
            assertTrue(completed.await(5,TimeUnit.SECONDS))
            assertEquals(1,entered.get())
            assertEquals(RunStatus.FAILED,result.get().status)
            assertFalse(result.get().error.isNullOrBlank())
        } finally {
            engine.close();input.close();host.close()
            assertTrue(engine.awaitClosed(5000));assertTrue(input.awaitClosed(5000))
        }
    }
}
