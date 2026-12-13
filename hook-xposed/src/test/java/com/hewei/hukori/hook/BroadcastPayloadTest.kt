package com.hewei.hukori.hook

import android.content.Intent
import com.hewei.hukori.model.BroadcastMode
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class BroadcastPayloadTest {
    @Test fun noRequestedExtrasAndUnknownSenderStayEmpty() {
        val captured = BroadcastPayload.capture(Intent("a").putExtra("unused", "value"), "a", emptySet(),
            BroadcastMode.RECEIVER, -1, null)
        assertFalse(captured.truncated)
        assertEquals(JsonNull, captured.values["senderUid"])
        assertEquals(JsonNull, captured.values["senderPackage"])
        assertTrue((captured.values.getValue("extras") as JsonObject).isEmpty())
    }
    @Test fun aggregatePayloadIsBoundedWithoutTreatingPartialExtrasAsComplete() {
        val intent = Intent("a")
        val keys = (0 until 100).map { "k$it" }.toSet()
        keys.forEach { intent.putExtra(it, "x".repeat(2048)) }
        val captured = BroadcastPayload.capture(intent, "a", keys, BroadcastMode.PRIVILEGED, 1000, "android")
        assertTrue(captured.truncated)
        val extras = captured.values.getValue("extras") as JsonObject
        assertTrue(extras.size < keys.size)
        assertTrue(extras.toString().toByteArray().size <= 128 * 1024)
    }
    @Test fun nonFiniteNumbersCannotEscapeIntoEventSerialization() {
        val captured = BroadcastPayload.capture(Intent("a").putExtra("number", Double.NaN), "a", setOf("number"),
            BroadcastMode.RECEIVER, null, null)
        assertTrue(captured.truncated)
        assertEquals(JsonNull, (captured.values.getValue("extras") as JsonObject)["number"])
    }
    @Test fun unsupportedValuesAreNeverStringified() {
        val captured = BroadcastPayload.capture(Intent("a").putExtra("array", intArrayOf(1, 2)), "a", setOf("array"),
            BroadcastMode.RECEIVER, null, null)
        assertTrue(captured.truncated)
        assertEquals(JsonNull, (captured.values.getValue("extras") as JsonObject)["array"])
    }
}
