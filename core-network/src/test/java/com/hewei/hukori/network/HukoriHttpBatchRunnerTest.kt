package com.hewei.hukori.network

import com.hewei.hukori.model.*
import org.junit.*
import org.junit.Assert.*
import java.io.Closeable
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class HukoriHttpBatchRunnerTest {
    private val control = Executors.newSingleThreadExecutor()
    @After fun stop() { control.shutdown(); assertTrue(control.awaitTermination(5, TimeUnit.SECONDS)) }
    private fun request(n: Int) = HukoriHttpRequestSpec(id = "r$n", url = "https://example.org/$n",
        outputs = listOf(HukoriHttpOutput(field = HukoriHttpOutputField.BODY, name = "body$n")))
    private class Port : HukoriHttpPort {
        val calls = LinkedBlockingQueue<Pair<HukoriHttpRequestSpec, (HukoriHttpOutcome) -> Unit>>()
        val ended = AtomicInteger()
        override fun request(spec: HukoriHttpRequestSpec, session: String, complete: (HukoriHttpOutcome) -> Unit): Closeable {
            calls.put(spec to complete)
            return Closeable { complete(HukoriHttpOutcome(spec.id, state = HukoriHttpState.CANCELLED, error = HukoriNetworkError("CANCELLED", "cancelled"))) }
        }
        override fun endSession(session: String) { ended.incrementAndGet() }
    }
    @Test fun parallelIsBoundedAndResultsFollowConfigurationOrder() {
        val port = Port(); val result = CompletableFuture<HukoriNetworkActionResult>()
        HukoriHttpBatchRunner(port, control).run(HukoriHttpBatchSpec(mode = HukoriHttpBatchMode.PARALLEL, concurrency = 2,
            requests = (1..4).map(::request)), { value, previous -> assertTrue(previous.isEmpty()); value }) { result.complete(it.getOrThrow()) }
        val first = port.calls.poll(5, TimeUnit.SECONDS)!!; val second = port.calls.poll(5, TimeUnit.SECONDS)!!
        assertTrue(port.calls.isEmpty())
        second.second(HukoriHttpOutcome(second.first.id, body = "second", success = true))
        val third = port.calls.poll(5, TimeUnit.SECONDS)!!; assertTrue(port.calls.isEmpty())
        third.second(HukoriHttpOutcome(third.first.id, body = "third", success = true))
        val fourth = port.calls.poll(5, TimeUnit.SECONDS)!!
        fourth.second(HukoriHttpOutcome(fourth.first.id, body = "fourth", success = true))
        first.second(HukoriHttpOutcome(first.first.id, body = "first", success = true))
        assertEquals(listOf("body1", "body2", "body3", "body4"), result.get(5, TimeUnit.SECONDS).values.keys.toList())
        assertEquals(1, port.ended.get())
    }
    @Test fun sequentialCanResolveAPriorTypedOutput() {
        val port = Port(); val result = CompletableFuture<HukoriNetworkActionResult>()
        HukoriHttpBatchRunner(port, control).run(HukoriHttpBatchSpec(requests = listOf(request(1), request(2))), { value, outputs ->
            if (value.id == "r2") assertEquals("from-first", outputs["body1"])
            value
        }) { result.complete(it.getOrThrow()) }
        val first = port.calls.poll(5, TimeUnit.SECONDS)!!; assertTrue(port.calls.isEmpty())
        first.second(HukoriHttpOutcome("r1", body = "from-first", success = true))
        port.calls.poll(5, TimeUnit.SECONDS)!!.second(HukoriHttpOutcome("r2", success = true))
        assertEquals("from-first", result.get(5, TimeUnit.SECONDS).values["body1"])
    }
    @Test fun stopCancelsInFlightAndMarksUnstartedWithoutStaleOutputs() {
        val port = Port(); val result = CompletableFuture<HukoriNetworkActionResult>()
        HukoriHttpBatchRunner(port, control).run(HukoriHttpBatchSpec(mode = HukoriHttpBatchMode.PARALLEL, concurrency = 2,
            failureMode = HukoriHttpFailureMode.STOP, requests = (1..3).map(::request)), { r, _ -> r }) { result.complete(it.getOrThrow()) }
        val first = port.calls.poll(5, TimeUnit.SECONDS)!!; port.calls.poll(5, TimeUnit.SECONDS)!!
        first.second(HukoriHttpOutcome("r1", status = 500, success = false))
        val values = result.get(5, TimeUnit.SECONDS)
        assertNull(values.values["body3"]); assertTrue(port.calls.isEmpty())
        val outcomes = values.summary as List<*>
        assertEquals("CANCELLED", (outcomes[1] as Map<*, *>)["state"])
        assertEquals("NOT_STARTED", (outcomes[2] as Map<*, *>)["state"])
        assertEquals(1, port.ended.get())
    }
    @Test fun collectAllContinuesAfterHttpFailure() {
        val port = Port(); val result = CompletableFuture<HukoriNetworkActionResult>()
        HukoriHttpBatchRunner(port, control).run(HukoriHttpBatchSpec(requests = listOf(request(1), request(2))), { r, _ -> r }) { result.complete(it.getOrThrow()) }
        port.calls.poll(5, TimeUnit.SECONDS)!!.second(HukoriHttpOutcome("r1", status = 401))
        port.calls.poll(5, TimeUnit.SECONDS)!!.second(HukoriHttpOutcome("r2", body = "ok", success = true))
        assertEquals("ok", result.get(5, TimeUnit.SECONDS).values["body2"])
    }
}
