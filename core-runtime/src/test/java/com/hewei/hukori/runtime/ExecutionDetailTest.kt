package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class ExecutionDetailTest {
    @Test fun actualThreadClockExcludesQueueTimeAndDetailIsNotTheSummary() {
        val time = AtomicLong(0)
        val host = object : RuntimeHost {
            override val context: Any? = null
            override val process = "owned-clock-test"
            override val uid = 12345
            override fun snapshot() = RuleSnapshot()
            override fun update(change: (RuleSnapshot) -> RuleSnapshot) {}
            override fun workingDirectory() = "/tmp"
            override fun shell(node: ScriptNode, token: RunToken) = error("unused")
            override fun onThread(thread: ScriptThread, token: RunToken, block: () -> Any?): Any? {
                time.addAndGet(9_000_000) // Queue/dispatch must precede the measured interval.
                val value = block()
                time.addAndGet(8_000_000) // Delivery must follow the measured interval.
                return value
            }
        }
        val done = CountDownLatch(1)
        var result: ExecutionRecord? = null
        var persisted: ExecutionDetail? = null
        RuleEngine("owned", host = host, executionClock = { time.getAndAdd(12_345) }, changed = {
            if (it.status != RunStatus.RUNNING) { result = it; done.countDown() }
        }, detailChanged = { _, detail -> persisted = detail }).use { engine ->
            val id = engine.run(RuleDefinition(hook = null, actions = listOf(ScriptNode(source = "var value = Array(5001).join('x'); console.log(value); value"))))
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(12_345L, result!!.steps.single().executionDurationNs)
            assertEquals(12345, result!!.steps.single().actualUid)
            assertEquals(384, result!!.steps.single().output.getValue("jsRet").length)
            assertEquals(5000, persisted!!.sections.first { it.label == "jsRet" }.text.length)
            assertEquals(5000, persisted!!.sections.first { it.kind == "log" }.text.length)
            var cursor = 0
            val encoded = StringBuilder()
            do {
                val page = engine.executionOutput(id, cursor)
                assertTrue(page.available)
                assertTrue(Wire.json.encodeToString(page).toByteArray().size <= 32768)
                encoded.append(page.data)
                cursor = page.nextOffset ?: break
            } while (true)
            assertEquals(persisted, Wire.json.decodeFromString<ExecutionDetail>(encoded.toString()))
        }
    }
    @Test fun byteBudgetPreservesUnicodeAndReportsTruncation() {
        val buffer = ExecutionDetailBuffer(9)
        buffer.append("值", "中😀文")
        assertEquals("中😀", buffer.snapshot().sections.single().text)
        assertTrue(buffer.snapshot().truncated)
        assertTrue(buffer.snapshot().sections.single().text.toByteArray().size <= 9)
    }
    @Test fun pagesRoundTripSurrogatePairsAndControlCharacters() {
        val encoded = Wire.json.encodeToString(ExecutionDetail(listOf(ResultSection("结果", "a".repeat(4060) + "😀\n\u0000".repeat(5000)))))
        val out = StringBuilder(); var offset = 0
        do {
            val page = outputPage(encoded, offset)
            assertTrue(Wire.json.encodeToString(page).toByteArray().size <= 32768)
            assertFalse(page.data.lastOrNull()?.isHighSurrogate() ?: false)
            out.append(page.data); offset = page.nextOffset ?: break
        } while (true)
        assertEquals(encoded, out.toString())
    }
    @Test fun shellUsesExecutorMeasurementInsteadOfCallerRoundTrip() {
        val done = CountDownLatch(1); var result: ExecutionRecord? = null
        val host = object : RuntimeHost {
            override val context: Any? = null
            override val process = "caller"
            override val uid = 123
            override fun snapshot() = RuleSnapshot()
            override fun update(change: (RuleSnapshot) -> RuleSnapshot) {}
            override fun workingDirectory() = "/tmp"
            override fun shell(node: ScriptNode, token: RunToken) = ShellResult(0, "ok", "", false, "shell-service", 2000, 123_456, 0)
        }
        RuleEngine("owned", host = host, changed = { if (it.status != RunStatus.RUNNING) { result = it; done.countDown() } }).use {
            it.run(RuleDefinition(hook = null, actions = listOf(ScriptNode(language = Language.SHELL, source = "true"))))
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(123_456L, result!!.steps.single().executionDurationNs)
            assertEquals(0, result!!.steps.single().actualUid)
        }
    }
    @Test fun oldRecordsDecodeWithUnavailablePrecisionAndDetails() {
        val record = Wire.json.decodeFromString<ExecutionRecord>("""{"id":"old","ruleId":"r","ruleName":"legacy","environment":"test","steps":[{"nodeId":"n","language":"JS","condition":false,"status":"SUCCESS","durationMs":0}]}""")
        assertNull(record.steps.single().executionDurationNs)
        assertFalse(record.detailAvailable)
    }
}
