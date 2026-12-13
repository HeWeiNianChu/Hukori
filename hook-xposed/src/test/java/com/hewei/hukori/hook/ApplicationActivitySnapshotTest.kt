package com.hewei.hukori.hook

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import com.hewei.hukori.model.ApplicationTriggers as A
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ApplicationActivitySnapshotTest {
    private enum class State { INITIALIZING, RESUMED, STOPPED }
    private class Record {
        var state: Any? = null
        var visible = false
        val info = ActivityInfo().apply {
            packageName = "test.owned"
            name = "test.owned.Main"
            applicationInfo = ApplicationInfo().apply { uid = 10001 }
        }
        val intent = Intent().setComponent(ComponentName("test.owned", "test.owned.Main"))
        var identityReads = 0
        var otherReads = 0
    }
    private fun snapshot(record: Record): ApplicationObservations.Activity? = ApplicationSourceSnapshots.activity(
        record,
        get = { value, name ->
            assertSame(record, value)
            if (name == "mState") record.state else {
                record.otherReads++
                when (name) { "info" -> record.info; "intent" -> record.intent; else -> error(name) }
            }
        },
        call = { value, name ->
            assertSame(record, value)
            record.otherReads++
            when (name) { "getTask" -> null; "getDisplayId" -> 0; "isVisible" -> record.visible; else -> error(name) }
        },
        identity = { value -> assertSame(record, value); record.identityReads++; 1L }
    )

    @Test fun constructorBeforeSnapshotDoesNotFailSourceOrSuppressLaterResumeAndVisibility() {
        val record = Record()
        val events = mutableListOf<Pair<String, String>>()
        val failures = mutableListOf<String>()
        val stream = ApplicationEventStream({ 0 }, { 1L },
            { provider, _, values, _, _, _ -> events += provider to values.getValue("event").toString() },
            { _, message -> if (message != null) failures += message },
            postForTest = { work -> work(); true })
        stream.configure(setOf(A.ACTIVITY, A.VISIBILITY)); stream.begin(A.ACTIVITY)
        fun observe(acknowledged: Boolean = false) {
            try {
                val row = snapshot(record) ?: return
                stream.send(stream.stamp(A.ACTIVITY)) { activity(row, acknowledged) }
            } catch (failure: Throwable) {
                stream.captureFailed(A.ACTIVITY, failure.javaClass.simpleName)
            }
        }
        try {
            observe() // Constructor's setState before: the real field is still null.
            assertTrue(failures.toString(), failures.isEmpty())
            assertEquals(0, record.otherReads); assertEquals(0, record.identityReads)
            assertTrue(stream.healthy(A.ACTIVITY)); assertTrue(stream.healthy(A.VISIBILITY))
            record.state = State.INITIALIZING; observe()
            assertTrue(events.isEmpty())
            record.state = State.RESUMED; record.visible = true; observe()
            assertTrue(events.isEmpty()) // State assignment is not the resume acknowledgement.
            observe(acknowledged = true); observe(acknowledged = true)
            stream.send(stream.stamp(A.ACTIVITY)) { visibilityCommitted() }
            assertEquals(listOf(A.ACTIVITY to "\"RESUMED\"", A.VISIBILITY to "\"FOREGROUND\""), events)
            assertTrue(failures.toString(), failures.isEmpty())
            stream.retire(A.ACTIVITY)
            assertTrue(stream.healthy(A.ACTIVITY))
        } finally { stream.close() }
        assertFalse(stream.healthy(A.ACTIVITY))
    }

    @Test fun invalidStateTypeStillFailsAndInitializedSnapshotKeepsIdentity() {
        val record = Record()
        record.state = "RESUMED"
        assertThrows(ClassCastException::class.java) { snapshot(record) }
        record.state = State.RESUMED; record.visible = true
        val row = requireNotNull(snapshot(record))
        assertEquals(ApplicationObservations.Owner("test.owned", 0), row.owner)
        assertEquals("test.owned/.Main", row.component)
        assertEquals("RESUMED", row.state); assertTrue(row.visible)
        assertEquals(0, row.display); assertEquals(-1, row.task)
        assertEquals(1L, row.token)
        assertFalse(requireNotNull(row.intentUri).contains("extras"))
    }
}
