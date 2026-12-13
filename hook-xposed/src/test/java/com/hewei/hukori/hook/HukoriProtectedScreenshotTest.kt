package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/** Production CaptureBackend bytecode with controlled Android boundaries, not a model of the retry. */
class HukoriProtectedScreenshotTest {
    private class Capture(val decoder:Executor=Executor { it.run() }, synchronous:Boolean=false, policies:Boolean=false):AutoCloseable {
        val fixture=HukoriScreenshotPlatformFixture(31,modernCapture=true,synchronousCapture=synchronous,policyCapture=policies)
        private val platform=fixture.type("android.window.ScreenCapture")
        private val api=fixture.type("com.hewei.hukori.screenshot.CaptureBackend")
        private val companion=fixture.companion(api.name)
        val backend=fixture.call(companion,"prepare",fixture.loader,decoder)!!
        val target=fixture.new("com.hewei.hukori.screenshot.ScreenshotCaptureTarget",fixture.new("android.os.Binder",73L),
            null,emptyList<Any>(),null,0,0,0,0,0,0)
        val rect=ScreenshotRect(10,20,74,68)
        val replies=ArrayList<Result<Any>>()
        var checks=0
        fun set(name:String,value:Any?) { platform.getField(name).set(null,value) }
        fun get(name:String):Any?=platform.getField(name).get(null)
        @Suppress("UNCHECKED_CAST") fun attempts()=get("attempts") as List<Any>
        @Suppress("UNCHECKED_CAST") fun buffers()=get("buffers") as List<Any>
        fun policies()=attempts().map { fixture.get(it,"protectedPolicy") }
        fun capture(spec:ScreenshotSpec=ScreenshotSpec(),active:()->Unit={}) {
            val before:()->Unit={ checks++;active() }
            val complete:(Result<Any>)->Unit={ replies.add(it) }
            val method=api.methods.single { it.name=="capture" && it.parameterCount==5 && it.parameterTypes[0].name.endsWith("ScreenshotCaptureTarget") }
            method.invoke(backend,target,rect,spec,before,complete)
        }
        fun checkReleased() { buffers().forEach { assertEquals(1,fixture.get(it,"closes")) } }
        override fun close() { fixture.call(target,"close");fixture.close() }
    }
    @Test fun supportedContentIsCapturedOnceWithTheOriginalCrop() = Capture().use { run ->
        run.capture()
        assertTrue(run.replies.single().isSuccess);assertEquals(listOf(1),run.policies());assertEquals(1,run.checks)
        val args=run.attempts().single()
        assertEquals(1,run.fixture.get(args,"secure"));assertEquals(64,run.fixture.get(args,"width"))
        assertEquals(10,run.fixture.get(run.fixture.get(args,"crop")!!,"left"));run.checkReleased()
    }
    @Test fun protectedBuffersAndCompletedErrorsRetryExactlyOnceAfterRelease() {
        for(failure in listOf("protected","callback","readback","rejection"))Capture().use { run ->
            run.set("failure",failure)
            run.capture(active={ if(run.checks==2)run.checkReleased() })
            assertTrue(failure,run.replies.single().isSuccess)
            assertEquals(failure,listOf(1,0),run.policies());assertEquals(2,run.checks);run.checkReleased()
            for(args in run.attempts()) {
                assertEquals(1,run.fixture.get(args,"secure"));assertEquals(64,run.fixture.get(args,"width"))
                assertEquals(20,run.fixture.get(run.fixture.get(args,"crop")!!,"top"))
            }
        }
    }
    @Test fun unsupportedProtectedSetterFallsBackBeforeSubmitting() = Capture().use { run ->
        run.set("failure","setter");run.capture()
        assertTrue(run.replies.single().isSuccess);assertEquals(listOf(0),run.policies())
        assertEquals(2,run.get("setters"));run.checkReleased()
    }
    @Test fun failedRedactionStopsAndPreservesBothFailureCauses() = Capture().use { run ->
        run.set("failure","callback");run.set("failRedaction",true);run.capture()
        assertEquals(listOf(1,0),run.policies())
        val error=run.replies.single().exceptionOrNull()!!
        assertEquals(1,error.suppressed.size);assertTrue(error.message!!.contains("状态 5"));run.checkReleased()
    }
    @Test fun explicitlyRedactedAndLegacyPoliciesNeverAttemptProtectedCapture() {
        for(policy in listOf(ScreenshotProtection.REDACT,ScreenshotProtection.DEFAULT))Capture().use { run ->
            run.set("failure","callback");run.set("failRedaction",true)
            run.capture(ScreenshotSpec(protectedContent=policy))
            assertEquals(listOf(0),run.policies());assertTrue(run.replies.single().isFailure);run.checkReleased()
        }
    }
    @Test fun cancellationAndChangedSourceBeforeTheRetryDoNotCaptureAgain() {
        for(error in listOf(CancellationException("cancelled"),IllegalStateException("display changed")))Capture().use { run ->
            run.set("failure","protected")
            var stopped=false
            run.set("afterCallback",Runnable { stopped=true;assertTrue(run.replies.isEmpty()) })
            run.capture(active={ if(stopped)throw error })
            assertSame(error,run.replies.single().exceptionOrNull());assertEquals(listOf(1),run.policies());run.checkReleased()
        }
    }
    @Test fun unknownSubmissionAndItsLateFailedCallbackNeverRetry() = Capture().use { run ->
        run.set("failure","unknown");run.capture()
        assertEquals("CaptureSubmissionUnknown",run.replies.single().exceptionOrNull()!!.javaClass.simpleName)
        assertEquals(0,run.fixture.get(run.buffers().single(),"closes"))
        (run.get("late") as Runnable).run()
        assertEquals(2,run.replies.size);assertTrue(run.replies.last().isFailure)
        assertEquals(listOf(1),run.policies());run.checkReleased()
    }
    @Test fun queueRejectionAndInvalidOtherOptionsDoNotUseTheFallback() {
        Capture(Executor { throw RejectedExecutionException("queue full") }).use { run ->
            run.capture();assertTrue(run.replies.single().exceptionOrNull() is RejectedExecutionException)
            assertEquals(listOf(1),run.policies());run.checkReleased()
        }
        Capture().use { run ->
            run.capture(ScreenshotSpec(grayscale=true))
            assertTrue(run.replies.single().isFailure);assertTrue(run.attempts().isEmpty())
        }
    }

    @Test fun delayedFailureRetriesOnlyAfterTheActualCallback() {
        for(policies in listOf(false,true))Capture(policies=policies).use { run ->
            run.set("failure","deferred");run.capture(active={ if(run.checks==2)run.checkReleased() })
            assertTrue(run.replies.isEmpty());assertEquals(listOf(1),run.policies())
            assertEquals(0,run.fixture.get(run.buffers().single(),"closes"))
            (run.get("late") as Runnable).run()
            assertTrue(run.replies.single().isSuccess);assertEquals(listOf(1,0),run.policies())
            assertEquals(2,run.checks);run.checkReleased()
            run.attempts().forEach { args ->
                assertEquals(1,run.fixture.get(args,"secure"));assertEquals(64,run.fixture.get(args,"width"))
                assertEquals(10,run.fixture.get(run.fixture.get(args,"crop")!!,"left"))
            }
        }
    }
    @Test fun cancellationWhileWaitingForTheCallbackDoesNotRetry() {
        for(policies in listOf(false,true))Capture(policies=policies).use { run ->
            var cancelled=false
            run.set("failure","deferred");run.capture(active={ if(cancelled)throw CancellationException("cancelled") })
            assertTrue(run.replies.isEmpty());cancelled=true
            (run.get("late") as Runnable).run()
            assertTrue(run.replies.single().exceptionOrNull() is CancellationException)
            assertEquals(listOf(1),run.policies());run.checkReleased()
        }
    }
    @Test fun unknownSubmissionCanReturnALateImageWithoutAnotherCapture() {
        for(policies in listOf(false,true))Capture(policies=policies).use { run ->
            run.set("failure","unknown-success");run.capture()
            assertEquals("CaptureSubmissionUnknown",run.replies.single().exceptionOrNull()!!.javaClass.simpleName)
            assertEquals(0,run.fixture.get(run.buffers().single(),"closes"))
            (run.get("late") as Runnable).run()
            assertEquals(2,run.replies.size);assertTrue(run.replies.last().isSuccess)
            assertEquals(listOf(1),run.policies());run.checkReleased()
            // The host has cancelled the request on the first response; the late image is cleanup.
            run.fixture.call(run.replies.last().getOrThrow(),"recycle")
        }
    }
    @Test fun synchronousReadbackFailureUsesOneRedactedCaptureAfterRelease() {
        for(policies in listOf(false,true))for(failure in listOf("protected","readback"))
            Capture(synchronous=true,policies=policies).use { run ->
                run.set("failure",failure);run.capture(active={ if(run.checks==2)run.checkReleased() })
                assertTrue(run.replies.single().isSuccess);assertEquals(listOf(1,0),run.policies())
                assertEquals(2,run.checks);run.checkReleased()
                run.attempts().forEach { assertEquals(1,run.fixture.get(it,"secure")) }
            }
    }
    @Test fun synchronousNullOrThrownSubmissionNeverRetries() {
        for(policies in listOf(false,true))for(failure in listOf("null","throw"))
            Capture(synchronous=true,policies=policies).use { run ->
                run.set("failure",failure);run.capture()
                assertTrue(run.replies.single().isFailure);assertEquals(listOf(1),run.policies())
                assertEquals(1,run.checks);assertTrue(run.buffers().isEmpty())
            }
    }
}
